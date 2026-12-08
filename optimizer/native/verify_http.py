"""Probe the native HTTP service from an isolated loopback client."""

import argparse
import concurrent.futures
from http.client import HTTPConnection
import json
import os
from pathlib import Path
import sys
import time
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from benchmark import build_case, use_mixed_profiles, verify_routes


def request(path, body=None, *, token=None, method="GET", headers=None, timeout=15):
    connection = HTTPConnection("127.0.0.1", 8090, timeout=timeout)
    fields = {"Content-Type": "application/json", **(headers or {})}
    if token is not None:
        fields["Authorization"] = "Bearer " + token
    try:
        connection.request(method, path, body=body, headers=fields)
        response = connection.getresponse()
        payload = response.read()
        return response.status, json.loads(payload) if payload else None
    finally:
        connection.close()


class NativeService(unittest.TestCase):
    def setUp(self):
        self.token = os.environ["RB_OPTIMIZER_TEST_TOKEN"]

    def plan(self, case, *, token=None, timeout=15):
        return request("/solve", json.dumps(case), method="POST", timeout=timeout,
                       token=self.token if token is None else token)

    def test_health_authentication_and_invalid_input(self):
        self.assertEqual(request("/health"), (200, {"status": "UP"}))
        self.assertEqual(request("/health?other=1")[0], 404)
        self.assertEqual(self.plan({}, token="incorrect"), (403, {"code": "FORBIDDEN"}))
        self.assertEqual(self.plan([]), (400, {"code": "INVALID_INPUT"}))
        self.assertEqual(self.plan({"search_budget_seconds": True}), (400, {"code": "INVALID_SEARCH_BUDGET"}))
        self.assertEqual(request("/solve", b"{", token=self.token, method="POST"), (400, {"code": "INVALID_INPUT"}))
        self.assertEqual(request("/solve", b"", token=self.token, method="POST"), (413, {"code": "INVALID_SIZE"}))
        self.assertEqual(request("/solve", token=self.token, method="POST", headers={"Content-Length": "12582913"}),
                         (413, {"code": "INVALID_SIZE"}))

    def test_complete_plan_for_200_mixed_stops(self):
        case = build_case(200, 10, budget=8)
        use_mixed_profiles(case)
        status, result = self.plan(case)
        self.assertEqual(status, 200)
        self.assertEqual(result["solver_version"], "9.15.6755-native")
        self.assertEqual(result["snapshot_id"], case["snapshot_id"])
        verify_routes(case, result)

    def test_busy_health_and_recovery_with_timeout_fixture(self):
        case = build_case(5, 2, budget=1)
        blocked = {**case, "snapshot_id": "worker-timeout"}
        started = time.monotonic()
        with concurrent.futures.ThreadPoolExecutor(max_workers=2) as pool:
            attempts = [pool.submit(self.plan, blocked) for _ in range(2)]
            done, pending = concurrent.futures.wait(
                attempts, timeout=5, return_when=concurrent.futures.FIRST_COMPLETED,
            )
            self.assertEqual(len(done), 1, "Exactly one request should receive a prompt busy response")
            self.assertEqual(next(iter(done)).result(), (503, {"code": "OPTIMIZER_BUSY"}))
            self.assertEqual(request("/health"), (200, {"status": "UP"}))
            self.assertEqual(next(iter(pending)).result(timeout=15), (503, {"code": "OPTIMIZER_UNAVAILABLE"}))
        self.assertGreaterEqual(time.monotonic() - started, 8.5)
        status, result = self.plan(case)
        self.assertEqual(status, 200)
        verify_routes(case, result)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--timeout-fixture", action="store_true")
    options = parser.parse_args()
    selected = unittest.defaultTestLoader.getTestCaseNames(NativeService)
    suite = unittest.TestSuite(NativeService(name) for name in selected
                               if name.endswith("_with_timeout_fixture") == options.timeout_fixture)
    if not unittest.TextTestRunner(verbosity=2).run(suite).wasSuccessful():
        raise SystemExit(1)
