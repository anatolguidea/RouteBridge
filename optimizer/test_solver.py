import unittest
from copy import deepcopy
from solver import solve


def fixture():
    return {
        "snapshot_id": "synthetic", "input_hash": "synthetic", "matrix_version": "test",
        "search_budget_seconds": 1,
        "durations": [[0, 100, 80], [125, 0, 125], [115, 130, 0]],
        "distances": [[0, 850, 700], [900, 0, 1100], [920, 1050, 0]],
        "stops": [
            {"id": "a", "allowed": ["shift"], "required": True, "grams": 2000, "earliest": 400,
             "latest": 1900, "service_seconds": 40, "skip_penalty_scaled": 0, "volume_cm3": 500},
            {"id": "b", "allowed": ["shift"], "required": True, "grams": 3000, "earliest": 500,
             "latest": 2200, "service_seconds": 50, "skip_penalty_scaled": 0, "volume_cm3": 700},
        ],
        "vehicles": [
            {"id": "shift", "capacity_grams": 8000, "capacity_cm3": 1500, "start": 0, "end": 2800,
             "loading_seconds": 60, "break_start": 600, "break_seconds": 180, "fixed_cost_minor": 20,
             "cost_per_km_minor": 14, "cost_per_min_minor": 3},
        ],
    }


class OptimizerTests(unittest.TestCase):
    def test_directional_distance_and_break(self):
        f = fixture()
        result = solve(f)
        self.assertIn(result["status"], ("FEASIBLE", "FEASIBLE_TIME_LIMIT"))
        route = result["routes"][0]
        self.assertEqual({stop["id"] for stop in route["stops"]}, {"a", "b"})
        n = {"a": 1, "b": 2}
        indices = [0] + [n[stop["id"]] for stop in route["stops"]] + [0]
        expected = sum(f["distances"][i][j] for i, j in zip(indices, indices[1:]))
        self.assertEqual(expected, route["distance_meters"])
        self.assertFalse(any(stop["eta"] < 780 and stop["service_end"] > 600 for stop in route["stops"]))

    def test_independent_no_road_status(self):
        f = fixture()
        f["durations"][0][1] = f["durations"][2][1] = None
        self.assertEqual(solve(f)["unassigned"][0]["reason"], "NO_ROAD_LINK")

    def test_service_window_shorter_than_service(self):
        f = fixture()
        f["stops"][0]["latest"] = 100
        result = solve(f)
        self.assertEqual(result["status"], "INFEASIBLE_PROVEN")
        self.assertEqual(result["unassigned"][0]["reason"], "SERVICE_WINDOW_TOO_SHORT")

    def test_optional_without_a_vehicle(self):
        f = deepcopy(fixture())
        f["stops"][1].update(required=False, allowed=[])
        result = solve(f)
        self.assertIn(result["status"], ("FEASIBLE", "FEASIBLE_TIME_LIMIT"))
        self.assertEqual(result["unassigned"], [{"id": "b", "reason": "OPTIONAL_UNASSIGNED"}])

    def test_uses_total_operating_cost_to_choose_the_vehicle(self):
        f = fixture()
        for stop in f["stops"]:
            stop["allowed"] = ["shift", "low-time-rate"]
        slow_rate = f["vehicles"][0]
        slow_rate.update(cost_per_km_minor=0, cost_per_min_minor=90, fixed_cost_minor=1)
        low_time_rate = {**slow_rate, "id": "low-time-rate", "cost_per_km_minor": 25,
                         "cost_per_min_minor": 1, "fixed_cost_minor": 10}
        f["vehicles"].append(low_time_rate)
        result = solve(f)
        self.assertEqual([route["vehicle"] for route in result["routes"]], ["low-time-rate"])
        route = result["routes"][0]
        expected = (10 * 3000 + route["distance_meters"] * 25 * 3 + route["duration_seconds"] * 50)
        self.assertEqual(result["objective_scaled"], expected)
        self.assertEqual(result["operating_cost_scaled"], expected)

