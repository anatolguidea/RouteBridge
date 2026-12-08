from concurrent.futures import ThreadPoolExecutor
from http.client import HTTPConnection
import json
from multiprocessing import active_children
from threading import Event, Thread
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, call, patch

from benchmark import build_case, use_mixed_profiles
import server


def unresponsive_plan(_, reply):
    with reply:
        Event().wait(30)


class SolverServerTest(unittest.TestCase):
    def test_body_deadline_applies_across_multiple_reads(self):
        for keep in (True, False):
            with self.subTest(keep=keep):
                connection = Mock()
                stream = Mock()
                stream.read1.side_effect = [b'{}', b'  ', b' ']
                handler = SimpleNamespace(timeout=12, connection=connection, rfile=stream)
                with patch.object(server, "monotonic", side_effect=[0, 0, 7, 13]):
                    with self.assertRaises(TimeoutError):
                        server.Handler.read_body(handler, 5, keep=keep)
                self.assertEqual(stream.read1.call_args_list, [call(5), call(3)])
                self.assertEqual(connection.settimeout.call_args_list, [call(12), call(5), call(12)])

    def test_health_and_busy_response_during_a_plan(self):
        entered = Event()
        release = Event()

        def solve(_):
            entered.set()
            self.assertTrue(release.wait(8), "Test did not release the active plan")
            return 200, {"status": "FEASIBLE"}

        def request(address, path, method="GET", token="local-solver-fixture", body=None):
            conn = HTTPConnection(*address, timeout=2)
            try:
                if method == "POST" and body is None:
                    body = '{"search_budget_seconds":30}'
                conn.request(method, path, body, {"Authorization": "Bearer " + token})
                response = conn.getresponse()
                return response.status, json.loads(response.read())
            finally:
                conn.close()

        with (server.SolverServer(("127.0.0.1", 0)) as service,
              ThreadPoolExecutor(max_workers=1) as pool,
              patch.object(server, "TOKEN", "local-solver-fixture"),
              patch.object(server, "AUTHORIZATION", b"Bearer local-solver-fixture"),
              patch.object(service, "solve", side_effect=solve) as solver):
            worker = Thread(target=service.serve_forever)
            worker.start()
            try:
                active = pool.submit(request, service.server_address, "/solve", "POST")
                self.assertTrue(entered.wait(3))
                self.assertEqual(request(service.server_address, "/health"), (200, {"status": "UP"}))
                self.assertEqual(request(service.server_address, "/solve", "POST", "wrong"),
                                 (403, {"code": "FORBIDDEN"}))
                case = build_case(200, 10)
                use_mixed_profiles(case)
                self.assertEqual(request(service.server_address, "/solve", "POST", body=json.dumps(case)),
                                 (503, {"code": "OPTIMIZER_BUSY"}))
                self.assertEqual(solver.call_count, 1)
                release.set()
                self.assertEqual(active.result(3), (200, {"status": "FEASIBLE"}))
                with patch.object(server.Handler, "read_body", side_effect=TimeoutError):
                    self.assertEqual(request(service.server_address, "/solve", "POST"),
                                     (400, {"code": "INVALID_INPUT"}))
                self.assertEqual(solver.call_count, 1)
                self.assertEqual(request(service.server_address, "/solve", "POST"), (200, {"status": "FEASIBLE"}))
                self.assertEqual(solver.call_count, 2)
            finally:
                release.set()
                service.shutdown()
                worker.join(3)

    def test_timed_out_worker_is_reaped_and_next_plan_can_run(self):
        with server.SolverServer(("127.0.0.1", 0)) as service:
            before = {child.pid for child in active_children()}
            with (patch.object(server, "evaluate_plan", unresponsive_plan),
                  patch.object(server, "PROCESS_GRACE_SECONDS", 0)):
                result = service.solve({"search_budget_seconds": 1})
            self.assertEqual(result, (503, {"code": "OPTIMIZER_UNAVAILABLE"}))
            self.assertEqual({child.pid for child in active_children()}, before)

            status, plan = service.solve(build_case(5, 2, budget=1))
            self.assertEqual(status, 200)
            self.assertEqual(plan["snapshot_id"], "bench-5")
            self.assertEqual({child.pid for child in active_children()}, before)
