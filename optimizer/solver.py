from collections import Counter
from time import monotonic

import ortools
from ortools.constraint_solver import pywrapcp, routing_enums_pb2

HORIZON = 90_000
COST_SCALE = 3000
MAX_ROAD_VALUE = 2_147_483_647


def unresolved_status(status):
    return {
        "ROUTING_INFEASIBLE": "INFEASIBLE_PROVEN",
        "ROUTING_INVALID": "INVALID_INPUT",
        "ROUTING_FAIL_TIMEOUT": "TIME_LIMIT_NO_SOLUTION",
    }.get(status, "NO_SOLUTION_FOUND")


def connected(matrix, src, dst):
    return matrix["durations"][src][dst] is not None and matrix["distances"][src][dst] is not None


def valid_matrix(matrix, size):
    return isinstance(matrix, list) and len(matrix) == size and all(
        isinstance(row, list) and len(row) == size and all(
            value is None or type(value) is int and 0 <= value <= MAX_ROAD_VALUE for value in row
        ) for row in matrix
    )


def unique_ids(rows):
    return all(isinstance(row, dict) and isinstance(row.get("id"), str) and row["id"] for row in rows) and (
        len({row["id"] for row in rows}) == len(rows)
    )


def valid_activities(stops, nodes):
    for index, stop in enumerate(stops, 1):
        if "node" in stop and (type(stop["node"]) is not int or stop["node"] != index):
            return False
        activity = stop.get("activity_type")
        paired_id = stop.get("paired_stop")
        if activity is None and paired_id is None:
            continue
        if activity not in ("pickup", "dropoff") or not isinstance(paired_id, str) or paired_id not in nodes:
            return False
        paired = stops[nodes[paired_id] - 1]
        other_activity = "dropoff" if activity == "pickup" else "pickup"
        if (paired.get("paired_stop") != stop["id"] or paired.get("activity_type") != other_activity
                or paired["grams"] != stop["grams"] or paired.get("volume_cm3") != stop.get("volume_cm3")):
            return False
    return True


def reachable_stops(matrix):
    def reachable_from_depot(reversed_edges):
        remaining = set(range(1, len(matrix["durations"])))
        pending = [0]
        while pending and remaining:
            current = pending.pop()
            if reversed_edges:
                reached = {node for node in remaining if connected(matrix, node, current)}
            else:
                reached = {node for node in remaining if connected(matrix, current, node)}
            pending.extend(reached)
            remaining -= reached
        return set(range(1, len(matrix["durations"]))) - remaining

    return reachable_from_depot(False) & reachable_from_depot(True)


def proven_infeasibility(stops, vehicles, reachable, nodes):
    proven = []
    required = [stop for stop in stops if stop["required"] or (
        stop.get("paired_stop") and stops[nodes[stop["paired_stop"]] - 1]["required"])]
    available = {}
    for stop in required:
        node = nodes[stop["id"]]
        suitable = [vehicle for vehicle in vehicles if vehicle["id"] in stop["allowed"]]
        fitting = [vehicle for vehicle in suitable if stop["grams"] <= vehicle["capacity_grams"]
                   and (vehicle.get("capacity_cm3") is None
                        or (stop.get("volume_cm3") or 0) <= vehicle["capacity_cm3"])]
        drivable = [vehicle for vehicle in fitting if node in reachable[vehicle.get("routing_profile", "default")]]
        if not suitable:
            reason = "NO_COMPATIBLE_VEHICLE"
        elif not fitting:
            reason = "VEHICLE_CAPACITY_EXCEEDED"
        elif not drivable:
            reason = "NO_ROAD_LINK"
        elif stop["latest"] < stop["earliest"]:
            reason = "SERVICE_WINDOW_TOO_SHORT"
        else:
            shifts = {vehicle["id"] for vehicle in drivable
                      if max(stop["earliest"], vehicle["start"] + vehicle["loading_seconds"])
                      <= min(stop["latest"], vehicle["end"] - stop["service_seconds"])}
            if shifts:
                available[stop["id"]] = shifts
                continue
            reason = "SHIFT_WINDOW_INCOMPATIBLE"
        proven.append({"id": stop["id"], "reason": reason})
    if proven:
        return proven

    for stop in required:
        if stop.get("activity_type") != "pickup":
            continue
        pickup, dropoff = stop["id"], stop["paired_stop"]
        if available[pickup].isdisjoint(available[dropoff]):
            proven.extend({"id": stop_id, "reason": "PICKUP_PAIR_NO_COMMON_VEHICLE"} for stop_id in (pickup, dropoff))
    if proven:
        return proven

    # In the depot-delivery model each mandatory shipment starts on a vehicle.
    from_depot = [stop for stop in required if not stop.get("activity_type")]
    total_weight = sum(stop["grams"] for stop in from_depot)
    total_volume = sum(stop.get("volume_cm3") or 0 for stop in from_depot)
    volume_caps = [vehicle.get("capacity_cm3") for vehicle in vehicles]
    if (total_weight > sum(vehicle["capacity_grams"] for vehicle in vehicles)
            or None not in volume_caps and total_volume > sum(volume_caps)):
        return [{"id": stop["id"], "reason": "FLEET_CAPACITY_EXCEEDED"} for stop in required]
    return []


def solve(problem):
    started = monotonic()
    stops = problem["stops"]
    vehicles = problem["vehicles"]
    matrices = problem.get("profile_matrices", {"default": problem})

    def result(status, routes=None, unassigned=None):
        operating_cost = sum(r["cost_scaled"] for r in routes or [])
        omitted = {s["id"] for s in unassigned or [] if s["reason"] == "OPTIONAL_UNASSIGNED"}
        penalty = sum(s["skip_penalty_scaled"] for s in stops if s["id"] in omitted) if omitted else 0
        return {
            "status": status,
            "snapshot_id": problem["snapshot_id"],
            "input_hash": problem["input_hash"],
            "matrix_version": problem["matrix_version"],
            "solver_version": ortools.__version__,
            "solver_ms": round((monotonic() - started) * 1000),
            "routes": routes or [],
            "unassigned": unassigned or [],
            "objective_scaled": operating_cost + penalty,
            "operating_cost_scaled": operating_cost,
            "omission_penalty_scaled": penalty,
        }

    if (not isinstance(stops, list) or not 1 <= len(stops) <= 200 or not unique_ids(stops)
            or not isinstance(vehicles, list) or not 1 <= len(vehicles) <= 10 or not unique_ids(vehicles)):
        return result("INVALID_INPUT")
    vehicle_profiles = [vehicle.get("routing_profile", "default") for vehicle in vehicles]
    if any(not isinstance(profile, str) or not profile for profile in vehicle_profiles):
        return result("INVALID_INPUT")
    profiles = set(vehicle_profiles)
    if not isinstance(matrices, dict) or set(matrices) != profiles or any(
        not isinstance(matrix, dict) or not valid_matrix(matrix.get("durations"), len(stops) + 1)
        or not valid_matrix(matrix.get("distances"), len(stops) + 1) for matrix in matrices.values()
    ):
        return result("INVALID_INPUT")
    nodes = {stop["id"]: n for n, stop in enumerate(stops, 1)}
    if not valid_activities(stops, nodes):
        return result("INVALID_INPUT")
    paired = any(stop.get("activity_type") == "pickup" for stop in stops)

    reachable = {profile: reachable_stops(matrix) for profile, matrix in matrices.items()}
    proven = proven_infeasibility(stops, vehicles, reachable, nodes)
    if proven:
        return result("INFEASIBLE_PROVEN", unassigned=proven)

    manager = pywrapcp.RoutingIndexManager(len(stops) + 1, len(vehicles), 0)
    routing = pywrapcp.RoutingModel(manager)
    all_indices = list(range(routing.Size() + len(vehicles)))
    for source in range(routing.Size()):
        for target in all_indices:
            src = manager.IndexToNode(source)
            dst = manager.IndexToNode(target)
            if source != target and (src != 0 or dst != 0) and not any(
                    connected(matrix, src, dst) for matrix in matrices.values()):
                routing.NextVar(source).RemoveValue(target)

    def add_capacity(name, field, capacity_field):
        amounts = [stop.get(field) or 0 for stop in stops]
        changes = [0] + [amount if not paired or stop.get("activity_type") == "pickup" else -amount
                         for stop, amount in zip(stops, amounts)]
        total = sum(amounts)
        capacities = [v.get(capacity_field) if v.get(capacity_field) is not None else total for v in vehicles]
        routing.AddDimensionWithVehicleCapacity(routing.RegisterUnaryTransitVector(changes), 0, capacities, not paired, name)
        if not paired:
            return
        dimension = routing.GetDimensionOrDie(name)
        solver = routing.solver()
        loaded = [(n, stop.get(field) or 0) for n, stop in enumerate(stops, 1) if not stop.get("activity_type")]
        for i in range(len(vehicles)):
            assigned = [solver.IsEqualCstVar(routing.VehicleVar(manager.NodeToIndex(n)), i) for n, _ in loaded]
            initial = solver.ScalProd(assigned, [amount for _, amount in loaded]) if loaded else 0
            solver.Add(dimension.CumulVar(routing.Start(i)) == initial)
            dimension.CumulVar(routing.End(i)).SetValue(0)

    add_capacity("Weight", "grams", "capacity_grams")
    add_capacity("Volume", "volume_cm3", "capacity_cm3")

    vehicle_matrices = [matrices[vehicle.get("routing_profile", "default")] for vehicle in vehicles]
    # Search reads these tables in OR-Tools without crossing back into Python for each arc.
    time_by_profile = {}
    time_callbacks = []
    vehicle_times = []
    for vehicle, matrix in zip(vehicles, vehicle_matrices):
        key = (vehicle.get("routing_profile", "default"), vehicle["loading_seconds"])
        if key not in time_by_profile:
            service_times = [vehicle["loading_seconds"]] + [stop["service_seconds"] for stop in stops]
            # A missing road cannot fit within the time dimension, including on a free vehicle.
            transits = [[service + (travel if travel is not None and meters is not None else HORIZON + 1)
                         for travel, meters in zip(travel_row, distance_row)]
                        for service, travel_row, distance_row in zip(service_times, matrix["durations"], matrix["distances"])]
            transits[0][0] = 0
            time_by_profile[key] = routing.RegisterTransitMatrix(transits), transits
        callback, transits = time_by_profile[key]
        time_callbacks.append(callback)
        vehicle_times.append(transits)

    routing.AddDimensionWithVehicleTransits(time_callbacks, HORIZON, HORIZON, False, "Time")
    time = routing.GetDimensionOrDie("Time")
    for n, stop in enumerate(stops, 1):
        idx = manager.NodeToIndex(n)
        if not stop["required"]:
            routing.AddDisjunction([idx], stop["skip_penalty_scaled"])
        for i, vehicle in enumerate(vehicles):
            if (vehicle["id"] not in stop["allowed"]
                    or n not in reachable[vehicle.get("routing_profile", "default")]
                    or vehicle.get("capacity_cm3") is not None and stop.get("volume_cm3") is None):
                routing.VehicleVar(idx).RemoveValue(i)
        if stop["earliest"] <= stop["latest"]:
            time.CumulVar(idx).SetRange(stop["earliest"], stop["latest"])
        else:
            routing.ActiveVar(idx).SetValue(0)
        routing.AddVariableMinimizedByFinalizer(time.CumulVar(idx))

    if paired:
        solver = routing.solver()
        for n, stop in enumerate(stops, 1):
            if stop.get("activity_type") != "pickup":
                continue
            pickup, dropoff = manager.NodeToIndex(n), manager.NodeToIndex(nodes[stop["paired_stop"]])
            routing.AddPickupAndDelivery(pickup, dropoff)
            solver.Add(routing.VehicleVar(pickup) == routing.VehicleVar(dropoff))
            solver.Add(routing.ActiveVar(pickup) == routing.ActiveVar(dropoff))
            # OR-Tools applies the pickup ordering even when travelled time between two pins is zero.
            solver.Add(time.CumulVar(pickup) <= time.CumulVar(dropoff))

    cost_by_profile = {}
    for i, vehicle in enumerate(vehicles):
        distance_rate = vehicle["cost_per_km_minor"] * 3
        time_rate = vehicle["cost_per_min_minor"] * 50
        key = (time_callbacks[i], distance_rate, time_rate)
        if key not in cost_by_profile:
            costs = [[(meters if meters is not None else 10_000_000) * distance_rate + seconds * time_rate
                      for meters, seconds in zip(distance_row, time_row)]
                     for distance_row, time_row in zip(vehicle_matrices[i]["distances"], vehicle_times[i])]
            costs[0][0] = 0
            cost_by_profile[key] = routing.RegisterTransitMatrix(costs)
        routing.SetArcCostEvaluatorOfVehicle(cost_by_profile[key], i)
        routing.SetFixedCostOfVehicle(vehicle["fixed_cost_minor"] * COST_SCALE, i)
        # Transit cost guides the first insertion too. Slack accounts once for all waiting and breaks.
        time.SetSlackCostCoefficientForVehicle(time_rate, i)
        for index in (routing.Start(i), routing.End(i)):
            time.CumulVar(index).SetRange(vehicle["start"], vehicle["end"])
        routing.AddVariableMaximizedByFinalizer(time.CumulVar(routing.Start(i)))
        routing.AddVariableMinimizedByFinalizer(time.CumulVar(routing.End(i)))
        if vehicle["break_seconds"]:
            at = vehicle["break_start"]
            rest = routing.solver().FixedDurationIntervalVar(at, at, vehicle["break_seconds"], False, f"rest-{i}")
            pre = [stops[manager.IndexToNode(index) - 1]["service_seconds"]
                   if manager.IndexToNode(index) else vehicle["loading_seconds"]
                   for index in range(routing.Size())]
            time.SetBreakIntervalsOfVehicle([rest], i, pre)

    strategies = routing_enums_pb2.FirstSolutionStrategy
    meta = routing_enums_pb2.LocalSearchMetaheuristic
    budget = problem["search_budget_seconds"]
    deadline = started + budget

    def search(strategy, seconds=None, first_only=False, initial=None):
        available = deadline - monotonic()
        millis = int(1000 * (available if seconds is None else min(seconds, available)))
        if millis < 1:
            return None, "ROUTING_FAIL_TIMEOUT"
        params = pywrapcp.DefaultRoutingSearchParameters()
        params.first_solution_strategy = strategy
        params.local_search_metaheuristic = meta.AUTOMATIC if first_only else meta.GUIDED_LOCAL_SEARCH
        params.guided_local_search_penalize_with_vehicle_classes = True
        params.time_limit.FromMilliseconds(millis)
        if first_only:
            params.solution_limit = 1
        if initial is None:
            found = routing.SolveWithParameters(params)
        else:
            found = routing.SolveFromAssignmentWithParameters(initial, params)
        status = routing_enums_pb2.RoutingSearchStatus.DESCRIPTOR.enum_types_by_name["Value"].values_by_number[routing.status()].name
        return (routing.solver().Assignment(found) if found is not None else None), status

    if budget >= 3:
        initial, _ = search(strategies.LOCAL_CHEAPEST_INSERTION, min(1, budget / 8), first_only=True)
        remaining = deadline - monotonic()
        baseline, _ = search(strategies.PARALLEL_CHEAPEST_INSERTION, min(remaining / 3, 2), first_only=True)
        candidates = [value for value in (initial, baseline) if value is not None]
        if len(stops) >= 100 and len(profiles) == 1 and not paired:
            savings, _ = search(strategies.PARALLEL_SAVINGS, min(.25, budget / 20), first_only=True)
            if savings is not None:
                candidates.append(savings)
        incumbent = min(candidates, key=lambda value: value.ObjectiveValue()) if candidates else None
        improved, status = search(strategies.PARALLEL_CHEAPEST_INSERTION, initial=incumbent)
        assignment = min((value for value in (incumbent, improved) if value is not None),
                         key=lambda value: value.ObjectiveValue(), default=None)
    else:
        assignment, status = search(strategies.PARALLEL_CHEAPEST_INSERTION)

    if assignment is None:
        state = unresolved_status(status)
        return result(state, unassigned=[{"id": s["id"], "reason": state} for s in stops])

    seen = Counter()
    routes = []
    for i, vehicle in enumerate(vehicles):
        if not routing.IsVehicleUsed(assignment, i):
            continue
        idx = routing.Start(i)
        start = assignment.Value(time.CumulVar(idx))
        visits = []
        meters = 0
        distances = vehicle_matrices[i]["distances"]
        while not routing.IsEnd(idx):
            following = assignment.Value(routing.NextVar(idx))
            a, b = manager.IndexToNode(idx), manager.IndexToNode(following)
            meters += distances[a][b]
            if b:
                stop = stops[b - 1]
                eta = assignment.Value(time.CumulVar(following))
                visits.append({"id": stop["id"], "eta": eta, "service_end": eta + stop["service_seconds"]})
                seen[stop["id"]] += 1
            idx = following
        end = assignment.Value(time.CumulVar(idx))
        cost = (vehicle["fixed_cost_minor"] * COST_SCALE + meters * vehicle["cost_per_km_minor"] * 3
                + (end - start) * vehicle["cost_per_min_minor"] * 50)
        routes.append({"vehicle": vehicle["id"], "stops": visits, "start": start, "end": end,
                       "distance_meters": meters, "duration_seconds": end - start, "cost_scaled": cost})
    timed = status in ("ROUTING_PARTIAL_SUCCESS_LOCAL_OPTIMUM_NOT_REACHED", "ROUTING_FAIL_TIMEOUT") or (
        monotonic() - started >= problem["search_budget_seconds"] * 0.98)
    return result("FEASIBLE_TIME_LIMIT" if timed else "FEASIBLE", routes,
                  [{"id": stop["id"], "reason": "OPTIONAL_UNASSIGNED"} for stop in stops if not seen[stop["id"]]])
