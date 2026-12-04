"""End-to-end MFA tests against a separate synthetic deployment with MFA enforced."""

import base64
import concurrent.futures
import hashlib
import hmac
import http.cookiejar
import os
import subprocess
import sys
import time
import unittest
import urllib.error
import urllib.request
import uuid
from pathlib import Path

from test_pilot import Client


BASE = os.environ.get("RB_TEST_MFA_BASE")
PSQL = os.environ.get("RB_TEST_MFA_PSQL")
OWNER = "ops-integration@qa.routebridge.local"
PASSWORD = "Integration-RouteBridge-Only-2026"
ISSUER = Path(__file__).resolve().parents[1] / "infra" / "issue-mfa-ticket.py"
PATH = "/v1/session/mfa"


def totp(secret, step):
    digest = hmac.new(secret, step.to_bytes(8, "big"), hashlib.sha1).digest()
    offset = digest[-1] & 15
    number = int.from_bytes(digest[offset:offset + 4], "big") & 0x7fffffff
    return f"{number % 1_000_000:06d}"


def issue(reset=False):
    command = [sys.executable, str(ISSUER), OWNER, "--operator", "integration-test",
               "--reason", "synthetic MFA test", "--psql", PSQL]
    if reset:
        command.append("--reset")
    return subprocess.run(command, capture_output=True, text=True, timeout=25)


def session_id(client):
    jar = next(handler.cookiejar for handler in client.opener.handlers
               if isinstance(handler, urllib.request.HTTPCookieProcessor))
    return next(cookie.value for cookie in jar if cookie.name == "RB_SESSION")


@unittest.skipUnless(BASE and PSQL, "Set RB_TEST_MFA_BASE and RB_TEST_MFA_PSQL for the isolated strict deployment")
class AdminMfa(unittest.TestCase):
    def test_enrollment_challenge_replay_throttle_and_recovery(self):
        Client(base=BASE).call(PATH, expected=401)
        driver = Client("curier1@demo.routebridge.local", base=BASE)
        self.assertEqual(driver.call(PATH)["state"], "READY")
        self.assertEqual(driver.call("/v1/session")["role"], "DRIVER")
        owner = Client(OWNER, PASSWORD, base=BASE)
        self.assertEqual(owner.call(PATH)["state"], "ENROLL")
        self.assertEqual(owner.call("/v1/session", expected=403)["code"], "MFA_REQUIRED")
        self.assertEqual(owner.call("/v1/overview?date=2026-12-04", expected=403)["code"], "MFA_REQUIRED")
        self.assertEqual(owner.call("/v1/session/tenant", "POST", {}, expected=403)["code"], "MFA_REQUIRED")

        without_csrf = urllib.request.Request(BASE + PATH + "/setup", data=b"{}",
                                             headers={"Content-Type": "application/json"})
        with self.assertRaises(urllib.error.HTTPError) as invalid_request:
            owner.opener.open(without_csrf)
        self.assertEqual(invalid_request.exception.code, 403)
        self.assertEqual(owner.call(PATH + "/verify", "POST", {"code": "012345"}, expected=409)["code"], "MFA_SETUP_REQUIRED")
        self.assertEqual(owner.call(PATH + "/setup", "POST", {"ticket": "A" * 43}, expected=400)["code"], "INVALID_MFA_TICKET")

        enrollment = issue()
        if enrollment.returncode:
            enrollment = issue(reset=True)
        self.assertEqual(enrollment.returncode, 0, enrollment.stderr)
        ticket = enrollment.stdout.strip()
        provision = owner.call(PATH + "/setup", "POST", {"ticket": ticket})
        self.assertTrue(base64.b64decode(provision["qr_image"].split(",")[1]).startswith(b"\x89PNG\r\n\x1a\n"))
        self.assertEqual(owner.call(PATH + "/setup", "POST", {"ticket": ticket}), provision)
        secret = base64.b32decode(provision["secret"])
        first_code = totp(secret, int(time.time()) // 30)
        before = session_id(owner)
        owner.call(PATH + "/verify", "POST", {"code": first_code}, expected=204)
        self.assertNotEqual(session_id(owner), before)
        Client(base=BASE).call("/v1/session", headers={"Cookie": "RB_SESSION=" + before}, expected=401)
        self.assertEqual(owner.call("/v1/session")["role"], "OWNER")
        self.assertEqual(owner.call(PATH)["state"], "READY")
        self.assertNotEqual(issue().returncode, 0)

        invited_email = "admin-" + uuid.uuid4().hex[:10] + "@qa.routebridge.local"
        invited_password = "Synthetic-New-Admin-2026"
        invitation = owner.call("/v1/members/invitations", "POST", {"email": invited_email, "role": "ADMIN"})
        Client(base=BASE).call("/v1/invitations/accept", "POST", {
            "token": invitation["token"], "name": "Invited Admin", "password": invited_password,
        })
        invited = Client(invited_email, invited_password, base=BASE)
        self.assertEqual(invited.call("/v1/session", expected=403)["code"], "MFA_REQUIRED")
        self.assertEqual(invited.call(PATH)["state"], "ENROLL")

        left, right = Client(OWNER, PASSWORD, base=BASE), Client(OWNER, PASSWORD, base=BASE)
        self.assertEqual(left.call(PATH)["state"], "VERIFY")
        self.assertEqual(left.call(PATH + "/setup", "POST", {"ticket": ticket}, expected=400)["code"], "INVALID_MFA_TICKET")
        self.assertEqual(left.call(PATH + "/verify", "POST", {"code": first_code}, expected=400)["code"], "INVALID_MFA_CODE")
        step = int(time.time()) // 30
        new_code = totp(secret, step + 1)

        def try_confirmation(client):
            try:
                client.call(PATH + "/verify", "POST", {"code": new_code}, expected=204)
                return client
            except AssertionError as error:
                self.assertEqual(error.args[0][2], 400)
                return None

        with concurrent.futures.ThreadPoolExecutor(2) as pool:
            accepted = [client for client in pool.map(try_confirmation, (left, right)) if client]
        self.assertEqual(len(accepted), 1)
        unsettled = right if accepted[0] is left else left
        self.assertEqual(unsettled.call("/v1/session", expected=403)["code"], "MFA_REQUIRED")

        # The successful confirmation has reset any previous errors. The losing
        # request accounts for one failed attempt on the shared account.
        active_codes = {totp(secret, t) for t in range(step - 1, step + 4)}
        wrong = next(code for code in ("012345", "123450", "234501") if code not in active_codes)
        for _ in range(4):
            unsettled.call(PATH + "/verify", "POST", {"code": wrong}, expected=400)
        self.assertEqual(unsettled.call(PATH + "/verify", "POST", {"code": wrong}, expected=429)["code"], "MFA_RATE_LIMITED")
        fresh_login = Client(OWNER, PASSWORD, base=BASE)
        fresh_login.call(PATH + "/verify", "POST", {"code": wrong}, expected=429)
        self.assertEqual(issue(reset=True).returncode, 0)
        self.assertEqual(owner.call("/v1/session", expected=403)["code"], "MFA_REQUIRED")
        self.assertEqual(accepted[0].call("/v1/session", expected=403)["code"], "MFA_REQUIRED")
        self.assertEqual(owner.call(PATH)["state"], "PASSWORD_REQUIRED")
        self.assertEqual(fresh_login.call(PATH)["state"], "ENROLL")
