"""Run the shared routing scenarios against the native process."""

import argparse
import json
from pathlib import Path
import subprocess
import sys
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import test_solver
from benchmark import build_case, use_mixed_profiles, verify_routes


MAXIMUM_REQUEST_BYTES = 12_582_912
PYTHON_ONLY = {
    "test_no_solution_timeout_invalid_and_infeasible_are_distinct",
    "test_model_preparation_counts_toward_the_search_budget",
}


def verify(binary, benchmarks):
    def run(body, timeout=10):
        completed = subprocess.run([binary], input=body, capture_output=True, timeout=timeout)
        return completed.returncode, json.loads(completed.stdout)

    def solve(case):
        status, result = run(json.dumps(case).encode(), timeout=case["search_budget_seconds"] + 10)
        if status or "status" not in result:
            raise AssertionError((status, result))
        return result

    class NativeInputTests(unittest.TestCase):
        def test_malformed_or_oversized_request_returns_an_error(self):
            for body in (b"[]", b"{", b" " * (MAXIMUM_REQUEST_BYTES + 1)):
                with self.subTest(length=len(body)):
                    self.assertEqual(run(body), (2, {"code": "INVALID_INPUT"}))

        def test_deep_json_is_refused(self):
            self.assertEqual(run(b"[" * 64 + b"0" + b"]" * 64), (2, {"code": "INVALID_INPUT"}))

        def test_invalid_integers_are_refused_before_the_model_runs(self):
            for collection, field, value in (
                ("vehicles", "cost_per_km_minor", 2**63),
                ("vehicles", "capacity_grams", 1.5),
                ("stops", "grams", None),
                ("stops", "skip_penalty_scaled", 2**64 - 1),
            ):
                with self.subTest(field=field, value=value):
                    case = test_solver.fixture()
                    case[collection][0][field] = value
                    self.assertEqual(solve(case)["status"], "INVALID_INPUT")

        def test_unavailable_optional_pair_preserves_both_omission_penalties(self):
            case = test_solver.fixture()
            pickup, dropoff = case["stops"]
            pickup.update(activity_type="pickup", paired_stop="b", grams=3000, volume_cm3=700,
                          required=False, allowed=[], skip_penalty_scaled=800)
            dropoff.update(activity_type="dropoff", paired_stop="a", required=False, skip_penalty_scaled=200)
            result = solve(case)
            self.assertEqual(result["routes"], [])
            self.assertEqual(result["omission_penalty_scaled"], 1000)
            self.assertEqual(result["objective_scaled"], 1000)

    suite = unittest.TestSuite(
        test_solver.OptimizerTests(name)
        for name in unittest.defaultTestLoader.getTestCaseNames(test_solver.OptimizerTests)
        if name not in PYTHON_ONLY
    )
    suite.addTests(unittest.defaultTestLoader.loadTestsFromTestCase(NativeInputTests))
    with patch.object(test_solver, "solve", solve):
        if not unittest.TextTestRunner(verbosity=2).run(suite).wasSuccessful():
            return False
    if benchmarks:
        for mixed in (False, True):
            for stops, shifts in ((50, 2), (100, 5), (200, 10)):
                case = build_case(stops, shifts, budget=8 if mixed else 5)
                if mixed:
                    use_mixed_profiles(case)
                result = solve(case)
                profiles = verify_routes(case, result)
                distance = sum(route["distance_meters"] for route in result["routes"])
                print(f"{stops} stops / {shifts} vehicles: {result['status']}, {stops} visited, "
                      f"{result['solver_ms']} ms, {distance} m, objective {result['objective_scaled']}, {profiles}",
                      flush=True)
    return True


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("binary", type=lambda value: str(Path(value).resolve(strict=True)))
    parser.add_argument("--benchmarks", action="store_true")
    args = parser.parse_args()
    if not verify(args.binary, args.benchmarks):
        raise SystemExit(1)


if __name__ == "__main__":
    main()
