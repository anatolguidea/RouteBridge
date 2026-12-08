"""Verify session gateway retries against the release web image on loopback."""

from collections import Counter
from contextlib import ExitStack
import http.client
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
from socket import socket
import subprocess
import time
from tempfile import TemporaryDirectory
from threading import Lock, Thread
from urllib.parse import urlsplit
from uuid import uuid4


ROOT = Path(__file__).resolve().parents[1]
COOKIE = "RB_SESSION=proxy-fixture"
IGNORED_PROXY_HEADERS = ("Forwarded", "X-Forwarded-Host", "X-Forwarded-Port", "X-Forwarded-Prefix", "X-Real-IP")


class Upstream(BaseHTTPRequestHandler):
    def respond(self):
        if self.path == "/actuator/health":
            return self.reply(200, {"status": "UP"})
        with self.server.lock:
            key = self.command, self.path
            self.server.calls[key] += 1
            attempt = self.server.calls[key]
        if self.command == "POST":
            self.rfile.read(int(self.headers.get("Content-Length", 0)))
        probe = urlsplit(self.path).query
        if probe == "structured":
            return self.reply(504, {"code": "UPSTREAM_APPLICATION_ERROR"})
        if probe == "always-closed" or (probe == "closed" and attempt == 1):
            self.close_connection = True
            return
        if probe == "timeout" and attempt == 1:
            time.sleep(.5)
            self.close_connection = True
            return
        self.reply(200, {"cookie": self.headers.get("Cookie"), "forwarded_for": self.headers.get("X-Forwarded-For"),
                         "scheme": self.headers.get("X-Forwarded-Proto"), "path": self.path,
                         "ignored_headers": [name for name in IGNORED_PROXY_HEADERS if name in self.headers]})

    do_GET = do_POST = respond

    def reply(self, status, payload):
        body = json.dumps(payload).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/problem+json" if status >= 400 else "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *_):
        pass


def request(port, path, method="GET", headers=None):
    conn = http.client.HTTPConnection("127.0.0.1", port, timeout=3)
    try:
        conn.request(method, path, b"{}" if method == "POST" else None, {"Cookie": COOKIE, **(headers or {})})
        reply = conn.getresponse()
        content = reply.read()
        return reply.status, json.loads(content) if "json" in reply.getheader("Content-Type", "") else None
    finally:
        conn.close()


def start_nginx(scratch, port, upstream_port, trusted_peer):
    image = os.environ.get("RB_WEB_IMAGE")
    if image:
        config = subprocess.check_output(["docker", "run", "--rm", "--pull", "never", "--network", "none",
                                          "--entrypoint", "cat", image, "/etc/nginx/templates/default.conf.template"],
                                         text=True, timeout=20)
    else:
        source = Path(os.environ.get("RB_PROXY_CONFIG", ROOT / "infra/nginx.conf"))
        config = source.read_text(encoding="utf-8")
    config = "\n".join(line for line in config.splitlines() if not line.strip().startswith("resolver "))
    config = config.replace("listen 8080;", f"listen 127.0.0.1:{port};")
    config = config.replace("server api:8080 resolve", f"server 127.0.0.1:{upstream_port}")
    config = config.replace("${RB_INGRESS_PROXY_IP}", trusted_peer)
    # Keep the forced delayed response short in this fixture.
    config = f"daemon off;\nerror_log stderr;\npid {scratch}/nginx.pid;\nevents {{}}\nhttp {{ proxy_read_timeout 200ms; {config} }}\n"
    (scratch / "nginx.conf").write_text(config, encoding="utf-8")
    if image:
        container = f"routebridge-proxy-check-{uuid4().hex[:10]}"
        command = ["docker", "run", "--rm", "--pull", "never", "--name", container, "--network", "host",
                   "--mount", f"type=bind,source={scratch},target={scratch}", "--entrypoint", "nginx",
                   image, "-e", "stderr", "-p", str(scratch) + "/", "-c", f"{scratch}/nginx.conf"]
    else:
        container = None
        command = [os.environ["RB_NGINX_BIN"], "-e", "stderr", "-p", str(scratch) + "/", "-c", f"{scratch}/nginx.conf"]
    log = scratch / "nginx.log"
    with log.open("wb") as output:
        process = subprocess.Popen(command, stdout=output, stderr=output)
    return process, container, log


def verify(port, calls):
    for path in ("/v1/session?timeout", "/v1/session/mfa?closed"):
        status, response = request(port, path)
        assert status == 200, (path, status)
        assert response == {"cookie": COOKIE, "forwarded_for": "127.0.0.1", "scheme": "http", "path": path,
                            "ignored_headers": []}
        assert calls["GET", path] == 2

    path = "/v1/session?structured"
    assert request(port, path) == (504, {"code": "UPSTREAM_APPLICATION_ERROR"})
    assert calls["GET", path] == 1

    path = "/v1/session?always-closed"
    assert request(port, path, "GET")[0] == 502
    assert calls["GET", path] == 2
    for path in ("/v1/session?always-closed", "/v1/session/login?closed", "/v1/session/mfa/verify?closed"):
        assert request(port, path, "POST")[0] == 502
        assert calls["POST", path] == 1


def verify_proxy_headers(port, trusted):
    headers = {"X-Forwarded-Proto": "https", "X-Real-IP": "192.0.2.20", "X-Forwarded-For": "192.0.2.25",
               "Forwarded": "proto=http", "X-Forwarded-Host": "example.test", "X-Forwarded-Port": "8081",
               "X-Forwarded-Prefix": "/fixture"}
    for path in ("/v1/session", "/callbacks/fixture"):
        status, response = request(port, path, headers=headers)
        assert status == 200
        assert response["forwarded_for"] == ("192.0.2.20" if trusted else "127.0.0.1")
        assert response["scheme"] == ("https" if trusted else "http")
        assert response["ignored_headers"] == []
    status, response = request(port, "/v1/session", headers={**headers, "X-Forwarded-Proto": "https, http"})
    assert status == 200 and response["scheme"] == "http"


def check_proxy(trusted_peer):
    with ExitStack() as cleanup:
        scratch = Path(cleanup.enter_context(TemporaryDirectory(prefix="rb-proxy-")))
        upstream = cleanup.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), Upstream))
        upstream.calls, upstream.lock = Counter(), Lock()
        Thread(target=upstream.serve_forever, daemon=True).start()
        cleanup.callback(upstream.shutdown)
        with socket() as temporary:
            temporary.bind(("127.0.0.1", 0))
            port = temporary.getsockname()[1]
        process, container, log = start_nginx(scratch, port, upstream.server_port, trusted_peer)
        try:
            deadline = time.monotonic() + 15
            while process.poll() is None and time.monotonic() < deadline:
                try:
                    if request(port, "/actuator/health")[0] == 200:
                        break
                except OSError:
                    pass
                time.sleep(.1)
            else:
                raise AssertionError("The isolated Nginx proxy did not start")
            trusted = trusted_peer == "127.0.0.1"
            verify_proxy_headers(port, trusted)
            if not trusted:
                verify(port, upstream.calls)
        except Exception:
            print(log.read_text(encoding="utf-8"))
            raise
        finally:
            if container:
                subprocess.run(["docker", "rm", "-f", container], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=10)
            if process.poll() is None:
                process.terminate()
            process.wait(timeout=10)


def main():
    for trusted_peer in ("192.0.2.10", "127.0.0.1"):
        check_proxy(trusted_peer)
    print("Verified forwarded HTTPS and client address from the trusted ingress, session retry and individual POST requests.")


if __name__ == "__main__":
    main()
