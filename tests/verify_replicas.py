"""Verify session and rate-limit continuity across two isolated API instances."""

import base64
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from hashlib import sha256
import http.client
import ipaddress
import json
import os
from http.cookies import SimpleCookie
from pathlib import Path
import subprocess
import sys
import time
from urllib.parse import urlencode, urlsplit
from uuid import uuid4

from test_mfa import totp

MFA = "/v1/session/mfa"
ROOT = Path(__file__).resolve().parent.parent


def call(base, path, method="GET", body=None, headers=None, *, timeout=8):
    target = urlsplit(base)
    address = ipaddress.ip_address(target.hostname)
    if target.scheme not in {"http", "https"} or target.username or target.path or target.query or target.fragment:
        raise ValueError("Replica probes require an isolated test endpoint")
    if not (address.is_loopback or address.is_private):
        raise ValueError("Replica probes require a private test network")
    headers = dict(headers or {})
    if isinstance(body, dict):
        body = json.dumps(body).encode()
        headers.setdefault("Content-Type", "application/json")
    connection_type = http.client.HTTPSConnection if target.scheme == "https" else http.client.HTTPConnection
    connection = connection_type(target.hostname, target.port, timeout=timeout)
    try:
        connection.request(method, path, body=body, headers=headers)
        result = connection.getresponse()
        payload = result.read()
        return result.status, json.loads(payload) if payload and "application/json" in result.getheader("Content-Type", "") else None, dict(result.getheaders())
    finally:
        connection.close()


class Browser:
    def __init__(self):
        self.session = ""
        self.csrf = {}

    def call(self, base, path, method="GET", body=None, *, expected=200, headers=None):
        headers = {**self.csrf, **(headers or {})}
        if self.session:
            headers["Cookie"] = "RB_SESSION=" + self.session
        status, payload, metadata = call(base, path, method, body, headers)
        assert status == expected, (method, path, status, expected, payload.get("code") if isinstance(payload, dict) else None)
        for name, value in metadata.items():
            if name.lower() == "set-cookie":
                cookies = SimpleCookie(value)
                if "RB_SESSION" in cookies:
                    cookie = cookies["RB_SESSION"]
                    assert cookie["secure"] and cookie["httponly"] and cookie["samesite"].lower() == "lax"
                    self.session = cookie.value
        return payload

    def get_csrf(self, base):
        token = self.call(base, "/v1/session/csrf")
        self.csrf = {token["header"]: token["token"]}

    def login(self, first, second, email, password):
        self.get_csrf(first)
        before = self.session
        self.call(second, "/v1/session/login", "POST", urlencode({"username": email, "password": password}).encode(),
                  expected=204, headers={"Content-Type": "application/x-www-form-urlencoded"})
        assert self.session and self.session != before, "Login should rotate the shared session ID"
        assert call(first, "/v1/session/mfa", headers={"Cookie": "RB_SESSION=" + before})[0] == 401
        self.get_csrf(first)


def issue(email, *, reset=False):
    command = [sys.executable, ROOT / "infra" / "issue-mfa-ticket.py", email, "--operator", "replica-test",
               "--reason", "isolated replica test", "--psql", os.environ["RB_RELEASE_TEST_PSQL"]]
    if reset:
        command.append("--reset")
    return subprocess.run(command, capture_output=True, text=True, timeout=20)


def check_limits(first, second, public):
    if time.time() % 60 >= 55:
        time.sleep(60 - time.time() % 60 + 0.2)
    address = ipaddress.IPv4Address(int(ipaddress.IPv4Address("198.18.0.0")) + (uuid4().int % 65534) + 1)
    headers = {"X-Forwarded-For": str(address)}
    def post_login(attempt):
        status, _, metadata = call((first, second)[attempt % 2], "/v1/session/login", "POST", b"", headers)
        assert all(name.lower() != "set-cookie" for name in metadata), "A denied request created an anonymous session"
        return status

    with ThreadPoolExecutor(max_workers=8) as requests:
        first_requests = list(requests.map(post_login, range(12)))
        assert first_requests == [403] * 12, first_requests
        statuses = first_requests + list(requests.map(post_login, range(12, 38)))
    assert statuses.count(403) == 30 and statuses.count(429) == 8, statuses
    for replica in (first, second):
        status, error, metadata = call(replica, "/v1/session/login", "POST", b"", headers)
        assert status == 429 and error["code"] == "RATE_LIMITED"
        assert 1 <= int(next(value for name, value in metadata.items() if name.lower() == "retry-after")) <= 60
    assert call(second, "/v1/session/login", "POST", b"", {"X-Forwarded-For": str(address + 1)})[0] == 403
    assert call(public, "/v1/session/login", "POST", b"", headers)[0] == 403

    # An existing cookie can be reused for token reads on either API without adding anonymous sessions.
    csrf_address = {"X-Forwarded-For": str(address + 2)}
    browser = Browser()
    browser.call(first, "/v1/session/csrf", headers=csrf_address)
    assert browser.session
    issued_session = browser.session
    browser.call(second, "/v1/session/csrf", headers=csrf_address)
    assert browser.session == issued_session
    csrf_address["Cookie"] = "RB_SESSION=" + browser.session
    # Seed one counter at the limit and verify both API instances read it.
    psql = os.environ["RB_RELEASE_TEST_PSQL"]
    fingerprint = sha256(str(address + 2).encode()).hexdigest()
    subprocess.run([psql, "-Xq", "-v", "ON_ERROR_STOP=1", "-v", "fingerprint=" + fingerprint],
                   input="""
        update request_address_windows set used=240 where scope='CSRF' and address_hash=:'fingerprint'
          and window_start=date_trunc('minute',statement_timestamp());
        """, text=True, check=True, timeout=20)
    for replica in (second, first):
        assert call(replica, "/v1/session/csrf", headers=csrf_address)[0] == 429


def wait_ready(base, timeout=20):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        try:
            if call(base, "/actuator/health")[0] == 200:
                return
        except (OSError, http.client.HTTPException):
            pass
        time.sleep(0.25)
    raise AssertionError(f"Replica {base} did not become ready within {timeout}s")


def verify_failover(base, browser, tenant, timeout=6):
    start = time.monotonic()
    headers = {"Cookie": "RB_SESSION=" + browser.session}
    consecutive = 0
    transient = Counter()
    while (remaining := start + timeout - time.monotonic()) > 0:
        try:
            status, payload, _ = call(base, "/v1/session", headers=headers, timeout=min(2, remaining))
        except (OSError, http.client.HTTPException) as error:
            status = None
            failure = type(error).__name__
        else:
            failure = f"HTTP {status}"
        if status == 200:
            assert payload["tenant_id"] == tenant, "Failover must preserve the authenticated tenant"
            consecutive += 1
            if consecutive == 3:
                details = dict(sorted(transient.items()))
                print(f"Verified authenticated proxy failover in {time.monotonic() - start:.2f}s "
                      f"with {sum(transient.values())} transient failures {details}.")
                return
        else:
            assert status in (None, 502, 503, 504), f"Unexpected authenticated failover response {status}"
            consecutive = 0
            transient[failure] += 1
        time.sleep(0.5)
    raise AssertionError(f"Authenticated proxy failover did not stabilize within {timeout}s: {dict(transient)}")


def main():
    first = os.environ["RB_REPLICA_PRIMARY_BASE"]
    second = os.environ["RB_REPLICA_PEER_BASE"]
    public = os.environ["RB_RELEASE_TEST_BASE"]
    assert len({first, second, public}) == 3
    wait_ready(first)
    wait_ready(second)
    email = os.environ["RB_BOOTSTRAP_EMAIL"]
    secret_password = os.environ["RB_BOOTSTRAP_PASSWORD"]
    other_tenant = str(uuid4())
    subprocess.run([os.environ["RB_RELEASE_TEST_PSQL"], "-Xq", "-v", "ON_ERROR_STOP=1", "-v", "email=" + email,
                    "-v", "tenant=" + other_tenant], input="""
        begin;
        insert into tenants(id,name) values (:'tenant','ZZZ Replica verification');
        insert into memberships(tenant_id,user_id,role)
          select :'tenant',id,'OWNER' from users where email=:'email';
        commit;
        """, text=True, check=True, timeout=20)
    enrollment = issue(email)
    if enrollment.returncode:
        enrollment = issue(email, reset=True)
    assert enrollment.returncode == 0, "Cannot prepare a synthetic MFA enrollment"

    browser = Browser()
    browser.login(first, second, email, secret_password)
    assert browser.call(first, "/v1/session", expected=403)["code"] == "MFA_REQUIRED"
    provision = browser.call(second, MFA + "/setup", "POST", {"ticket": enrollment.stdout.strip()})
    secret = base64.b32decode(provision["secret"])
    enrolled_step = int(time.time()) // 30
    before_mfa = browser.session
    browser.call(first, MFA + "/verify", "POST", {"code": totp(secret, enrolled_step)}, expected=204)
    assert browser.session != before_mfa
    assert call(second, "/v1/session", headers={"Cookie": "RB_SESSION=" + before_mfa})[0] == 401
    assert browser.call(second, "/v1/session")["role"] == "OWNER"
    source = browser.call(first, "/v1/connections", "POST", {"provider": "API", "name": "Replica scope fixture"})
    browser.call(second, "/v1/session/tenant", "POST", {"tenant_id": other_tenant}, expected=204)
    assert browser.call(first, "/v1/session")["tenant_id"] == other_tenant
    assert browser.call(second, f"/v1/connections/{source['id']}/profile", expected=404)["code"] == "RESOURCE_NOT_FOUND"

    check_limits(first, second, public)
    control = os.environ["RB_REPLICA_CONTROL"]
    subprocess.run([control, "stop"], check=True, timeout=25)
    try:
        verify_failover(public, browser, other_tenant)
    finally:
        restarted = subprocess.run([control, "start"], stdout=subprocess.PIPE, text=True, check=True, timeout=25)
        first = restarted.stdout.strip() or first
    wait_ready(first, timeout=60)
    assert browser.call(first, "/v1/session")["tenant_id"] == other_tenant
    revoked = browser.session
    browser.call(first, "/v1/session/logout", "POST", expected=204)
    assert call(second, "/v1/session", headers={"Cookie": "RB_SESSION=" + revoked})[0] == 401

    browser = Browser()
    browser.login(second, first, email, secret_password)
    step = max(enrolled_step + 1, int(time.time()) // 30)
    browser.call(second, MFA + "/verify", "POST", {"code": totp(secret, step)}, expected=204)
    browser.call(first, "/v1/session")
    assert issue(email, reset=True).returncode == 0
    for replica in (first, second):
        assert browser.call(replica, "/v1/session", expected=403)["code"] == "MFA_REQUIRED"
    subprocess.run([os.environ["RB_RELEASE_TEST_PSQL"], "-Xq", "-v", "ON_ERROR_STOP=1", "-v", "email=" + email],
                   input="""
        update spring_session set last_access_time=0,expiry_time=0
        where principal_name=(select id::text from users where email=:'email');
        """, text=True, check=True, timeout=20)
    assert call(second, "/v1/session", headers={"Cookie": "RB_SESSION=" + browser.session})[0] == 401
    print("Verified shared CSRF, session rotation, MFA, tenant isolation, rate limits, restart, logout and factor revocation.")


if __name__ == "__main__":
    main()
