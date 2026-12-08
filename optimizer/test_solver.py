import unittest
from copy import deepcopy
from unittest.mock import patch
from solver import solve, unresolved_status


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
    def test_invalid_road_matrix_values_do_not_reach_native_routing(self):
        for invalid in (-1, 850.5, True, 2_147_483_648):
            with self.subTest(value=invalid), patch("solver.pywrapcp.RoutingIndexManager") as native:
                case = fixture()
                case["distances"][0][1] = invalid
                self.assertEqual(solve(case)["status"], "INVALID_INPUT")
                native.assert_not_called()

    def test_invalid_stop_or_vehicle_identity_is_not_used_to_build_routes(self):
        for identity in ("stop ID", "vehicle ID", "matrix node"):
            with self.subTest(identity=identity), patch("solver.pywrapcp.RoutingIndexManager") as native:
                case = fixture()
                if identity == "stop ID":
                    case["stops"][1]["id"] = case["stops"][0]["id"]
                elif identity == "vehicle ID":
                    case["vehicles"].append(case["vehicles"][0].copy())
                else:
                    case["stops"][0]["node"] = 2
                self.assertEqual(solve(case)["status"], "INVALID_INPUT")
                native.assert_not_called()

    def test_inconsistent_pickup_is_invalid_even_when_no_vehicle_can_visit(self):
        case = fixture()
        case["stops"][0].update(activity_type="pickup", paired_stop="missing", allowed=[])
        with patch("solver.pywrapcp.RoutingIndexManager") as native:
            self.assertEqual(solve(case)["status"], "INVALID_INPUT")
            native.assert_not_called()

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

    def test_proves_disconnected_stops_even_with_roads_between_them(self):
        f = fixture()
        f["durations"][0][1:] = [None, None]
        f["durations"][1][0] = None
        f["durations"][2][0] = None
        result = solve(f)
        self.assertEqual(result["status"], "INFEASIBLE_PROVEN")
        self.assertEqual(result["unassigned"], [{"id": "a", "reason": "NO_ROAD_LINK"}, {"id": "b", "reason": "NO_ROAD_LINK"}])

    def test_road_reachability_supports_indirect_legs_and_requires_a_return(self):
        f = fixture()
        f["durations"][0][2] = None
        f["durations"][1][0] = None
        self.assertEqual([visit["id"] for visit in solve(f)["routes"][0]["stops"]], ["a", "b"])
        f["durations"][2][0] = None
        result = solve(f)
        self.assertEqual(result["status"], "INFEASIBLE_PROVEN")
        self.assertEqual({row["reason"] for row in result["unassigned"]}, {"NO_ROAD_LINK"})

    def test_a_shift_must_be_both_road_compatible_and_within_the_time_window(self):
        f = fixture()
        van = {**f["vehicles"][0], "id": "van", "routing_profile": "van", "start": 2000, "break_seconds": 0}
        f["vehicles"].append(van)
        f["stops"][0]["allowed"].append(van["id"])
        van_matrix = {key: deepcopy(f[key]) for key in ("durations", "distances")}
        car_matrix = {key: f.pop(key) for key in ("durations", "distances")}
        car_matrix["durations"][1][0] = car_matrix["durations"][1][2] = None
        f["profile_matrices"] = {"default": car_matrix, "van": van_matrix}

        result = solve(f)
        self.assertEqual(result["status"], "INFEASIBLE_PROVEN")
        self.assertEqual(result["unassigned"], [{"id": "a", "reason": "SHIFT_WINDOW_INCOMPATIBLE"}])

    def test_service_window_shorter_than_service(self):
        f = fixture()
        f["stops"][0]["latest"] = 100
        result = solve(f)
        self.assertEqual(result["status"], "INFEASIBLE_PROVEN")
        self.assertEqual(result["unassigned"][0]["reason"], "SERVICE_WINDOW_TOO_SHORT")

    def test_impossible_total_capacity_is_proven_without_waiting_for_search(self):
        f = fixture()
        f["vehicles"][0]["capacity_grams"] = 4000
        result = solve(f)
        self.assertEqual(result["status"], "INFEASIBLE_PROVEN")
        self.assertEqual({entry["reason"] for entry in result["unassigned"]}, {"FLEET_CAPACITY_EXCEEDED"})

    def test_individual_volume_and_shift_windows_are_proven_separately(self):
        f = fixture()
        f["vehicles"][0]["capacity_cm3"] = 600
        self.assertEqual(solve(f)["unassigned"], [{"id": "b", "reason": "VEHICLE_CAPACITY_EXCEEDED"}])
        f = fixture()
        f["vehicles"][0]["start"] = 2000
        self.assertEqual(solve(f)["unassigned"], [{"id": "a", "reason": "SHIFT_WINDOW_INCOMPATIBLE"}])

    def test_no_solution_timeout_invalid_and_infeasible_are_distinct(self):
        self.assertEqual(unresolved_status("ROUTING_FAIL"), "NO_SOLUTION_FOUND")
        self.assertEqual(unresolved_status("ROUTING_FAIL_TIMEOUT"), "TIME_LIMIT_NO_SOLUTION")
        self.assertEqual(unresolved_status("ROUTING_INVALID"), "INVALID_INPUT")
        self.assertEqual(unresolved_status("ROUTING_INFEASIBLE"), "INFEASIBLE_PROVEN")

    def test_model_preparation_counts_toward_the_search_budget(self):
        for budget in (1, 5):
            with self.subTest(budget=budget), patch("solver.monotonic", side_effect=[0.0] + [budget + .1] * 6):
                problem = fixture()
                problem["search_budget_seconds"] = budget
                result = solve(problem)
                self.assertEqual(result["status"], "TIME_LIMIT_NO_SOLUTION")
                self.assertEqual(result["routes"], [])

    def test_matches_exhaustive_optimum_on_directional_matrix(self):
        from itertools import permutations

        f = fixture()
        vehicle = f["vehicles"][0]
        vehicle.update(break_start=0, break_seconds=0)
        for stop in f["stops"]:
            stop.update(earliest=0, latest=2200)
        f["search_budget_seconds"] = 3
        f["stops"].append({**f["stops"][0], "id": "c", "volume_cm3": 100})
        for row, value in zip(f["durations"], [90, 40, 100]):
            row.append(value)
        f["durations"].append([70, 230, 25, 0])
        for row, value in zip(f["distances"], [720, 300, 875]):
            row.append(value)
        f["distances"].append([610, 1800, 250, 0])

        def cost(order):
            path = [0, *order, 0]
            legs = list(zip(path, path[1:]))
            seconds = vehicle["loading_seconds"] + sum(s["service_seconds"] for s in f["stops"])
            seconds += sum(f["durations"][a][b] for a, b in legs)
            return (vehicle["fixed_cost_minor"] * 3000 + seconds * vehicle["cost_per_min_minor"] * 50
                    + sum(f["distances"][a][b] for a, b in legs) * vehicle["cost_per_km_minor"] * 3)

        self.assertEqual(solve(f)["objective_scaled"], min(map(cost, permutations(range(1, 4)))))

    def test_pickups_use_dynamic_capacity_and_share_the_vehicle(self):
        f = fixture()
        f["stops"][0].update(activity_type="pickup", paired_stop="b", grams=4000, volume_cm3=1000)
        f["stops"][1].update(activity_type="dropoff", paired_stop="a", grams=4000, volume_cm3=1000)
        f["vehicles"][0].update(capacity_grams=4000, capacity_cm3=1000, break_start=0, break_seconds=0)
        result = solve(f)
        self.assertEqual([visit["id"] for visit in result["routes"][0]["stops"]], ["a", "b"])
        f["stops"][1]["paired_stop"] = "missing"
        self.assertEqual(solve(f)["status"], "INVALID_INPUT")

    def test_proves_when_required_pickup_and_dropoff_have_no_common_shift(self):
        for restriction in ("assignments", "windows"):
            with self.subTest(restriction=restriction), patch("solver.pywrapcp.RoutingIndexManager") as native:
                case = fixture()
                pickup, dropoff = case["stops"]
                pickup.update(activity_type="pickup", paired_stop="b", grams=3000, volume_cm3=700)
                dropoff.update(activity_type="dropoff", paired_stop="a")
                first = case["vehicles"][0]
                second = {**first, "id": "second"}
                case["vehicles"].append(second)
                if restriction == "assignments":
                    dropoff["allowed"] = ["second"]
                else:
                    for stop in case["stops"]:
                        stop["allowed"] = ["shift", "second"]
                    first["end"] = 1200
                    second["start"] = 1500
                    pickup["latest"] = 1000
                    dropoff["earliest"] = 2000
                result = solve(case)
                self.assertEqual(result["status"], "INFEASIBLE_PROVEN")
                self.assertEqual(result["unassigned"], [
                    {"id": stop["id"], "reason": "PICKUP_PAIR_NO_COMMON_VEHICLE"} for stop in case["stops"]
                ])
                native.assert_not_called()

    def test_optional_pickup_pair_with_no_common_shift_can_be_omitted(self):
        case = fixture()
        pickup, dropoff = case["stops"]
        pickup.update(activity_type="pickup", paired_stop="b", grams=3000, volume_cm3=700, required=False)
        dropoff.update(activity_type="dropoff", paired_stop="a", required=False, allowed=["second"])
        case["vehicles"].append({**case["vehicles"][0], "id": "second"})

        result = solve(case)
        self.assertIn(result["status"], ("FEASIBLE", "FEASIBLE_TIME_LIMIT"))
        self.assertEqual(result["routes"], [])
        self.assertEqual(result["unassigned"], [
            {"id": stop["id"], "reason": "OPTIONAL_UNASSIGNED"} for stop in case["stops"]
        ])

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

    def test_identical_variable_costs_keep_distinct_fixed_vehicle_costs(self):
        f = fixture()
        expensive = f["vehicles"][0]
        cheaper = {**expensive, "id": "cheaper", "fixed_cost_minor": 5}
        f["vehicles"].append(cheaper)
        for stop in f["stops"]:
            stop["allowed"].append(cheaper["id"])

        result = solve(f)
        self.assertEqual([route["vehicle"] for route in result["routes"]], ["cheaper"])
        route = result["routes"][0]
        expected = (5 * 3000 + route["distance_meters"] * cheaper["cost_per_km_minor"] * 3
                    + route["duration_seconds"] * cheaper["cost_per_min_minor"] * 50)
        self.assertEqual(result["operating_cost_scaled"], expected)

    def test_mixed_profiles_use_the_assigned_vehicles_directional_arcs_and_costs(self):
        f = fixture()
        car = f["vehicles"][0]
        car.update(capacity_grams=3000, break_seconds=0)
        truck = {**car, "id": "truck-shift", "routing_profile": "truck", "fixed_cost_minor": 0,
                 "cost_per_km_minor": 0, "cost_per_min_minor": 0}
        f["vehicles"].append(truck)
        for stop in f["stops"]:
            stop["allowed"].append(truck["id"])
        f["profile_matrices"] = {
            "default": {"distances": f.pop("distances"), "durations": f.pop("durations")},
            "truck": {"distances": [[0, None, 1800], [None, None, None], [1100, None, 0]],
                      "durations": [[0, None, 200], [None, None, None], [100, None, 0]]},
        }
        result = solve(f)
        routes = {route["vehicle"]: route for route in result["routes"]}
        self.assertEqual([stop["id"] for stop in routes["shift"]["stops"]], ["a"])
        self.assertEqual([stop["id"] for stop in routes["truck-shift"]["stops"]], ["b"])
        self.assertEqual(routes["shift"]["distance_meters"], 1750)
        self.assertEqual(routes["truck-shift"]["distance_meters"], 2900)
        self.assertEqual(routes["truck-shift"]["duration_seconds"], 410)

        f["stops"][0]["allowed"] = [truck["id"]]
        result = solve(f)
        self.assertEqual(result["status"], "INFEASIBLE_PROVEN")
        self.assertEqual(result["unassigned"], [{"id": "a", "reason": "NO_ROAD_LINK"}])

        del f["profile_matrices"]["truck"]
        self.assertEqual(solve(f)["status"], "INVALID_INPUT")

