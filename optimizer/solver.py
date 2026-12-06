from collections import Counter
from time import monotonic

import ortools
from ortools.constraint_solver import pywrapcp, routing_enums_pb2

HORIZON = 90_000
COST_SCALE = 3000


def solve(problem):
    started = monotonic()
    stops = problem["stops"]
    vehicles = problem["vehicles"]
    durations = problem["durations"]
    distances = problem["distances"]

    def result(status, routes=None, unassigned=None):
        operating_cost = sum(r["cost_scaled"] for r in routes or [])
        omitted = {s["id"] for s in unassigned or [] if s["reason"] == "OPTIONAL_UNASSIGNED"}
        penalty = sum(s["skip_penalty_scaled"] for s in stops if s["id"] in omitted)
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

    if not stops or not vehicles or len(stops) > 200 or len(vehicles) > 10:
        return result("INVALID_INPUT")
    if any(len(m) != len(stops) + 1 or any(len(row) != len(m) for row in m)
           for m in (durations, distances)):
        return result("INVALID_INPUT")

    proven = []
    for n, stop in enumerate(stops, 1):
        suitable = [v for v in vehicles if v["id"] in stop["allowed"]]
        if stop["required"] and not suitable:
            proven.append({"id": stop["id"], "reason": "NO_COMPATIBLE_VEHICLE"})
        elif stop["required"] and (all(d is None for i, d in enumerate(durations[n]) if i != n)
                                   or all(row[n] is None for i, row in enumerate(durations) if i != n)):
            proven.append({"id": stop["id"], "reason": "NO_ROAD_LINK"})
        elif stop["required"] and stop["latest"] < stop["earliest"]:
            proven.append({"id": stop["id"], "reason": "SERVICE_WINDOW_TOO_SHORT"})
    if proven:
        return result("INFEASIBLE_PROVEN", unassigned=proven)

    manager = pywrapcp.RoutingIndexManager(len(stops) + 1, len(vehicles), 0)
    routing = pywrapcp.RoutingModel(manager)
    all_indices = list(range(routing.Size() + len(vehicles)))
    for source in range(routing.Size()):
        for target in all_indices:
            src = manager.IndexToNode(source)
            dst = manager.IndexToNode(target)
            if source != target and (durations[src][dst] is None or distances[src][dst] is None):
                routing.NextVar(source).RemoveValue(target)

    def grams(idx):
        node = manager.IndexToNode(idx)
        return stops[node - 1]["grams"] if node else 0

    def volume(idx):
        node = manager.IndexToNode(idx)
        return (stops[node - 1].get("volume_cm3") or 0) if node else 0

    routing.AddDimensionWithVehicleCapacity(routing.RegisterUnaryTransitCallback(grams), 0,
                                            [v["capacity_grams"] for v in vehicles], True, "Weight")
    total_volume = sum(s.get("volume_cm3") or 0 for s in stops)
    routing.AddDimensionWithVehicleCapacity(
        routing.RegisterUnaryTransitCallback(volume), 0,
        [v.get("capacity_cm3") if v.get("capacity_cm3") is not None else total_volume for v in vehicles],
        True, "Volume")

    def trip_seconds(src, dst, loading):
        if src == dst == 0:
            return 0
        service = stops[src - 1]["service_seconds"] if src else loading
        travel = durations[src][dst]
        return (HORIZON + 1 if travel is None else travel) + service

    time_callbacks = []
    for vehicle in vehicles:
        def time_arc(i, j, loading=vehicle["loading_seconds"]):
            return trip_seconds(manager.IndexToNode(i), manager.IndexToNode(j), loading)
        time_callbacks.append(routing.RegisterTransitCallback(time_arc))

    routing.AddDimensionWithVehicleTransits(time_callbacks, HORIZON, HORIZON, False, "Time")
    time = routing.GetDimensionOrDie("Time")
    for n, stop in enumerate(stops, 1):
        idx = manager.NodeToIndex(n)
        if not stop["required"]:
            routing.AddDisjunction([idx], stop["skip_penalty_scaled"])
        for i, vehicle in enumerate(vehicles):
            if vehicle["id"] not in stop["allowed"]:
                routing.VehicleVar(idx).RemoveValue(i)
        if stop["earliest"] <= stop["latest"]:
            time.CumulVar(idx).SetRange(stop["earliest"], stop["latest"])
        else:
            routing.ActiveVar(idx).SetValue(0)
        routing.AddVariableMinimizedByFinalizer(time.CumulVar(idx))

    for i, vehicle in enumerate(vehicles):
        distance_rate = vehicle["cost_per_km_minor"] * 3
        time_rate = vehicle["cost_per_min_minor"] * 50

        def cost_arc(source, target, per_meter=distance_rate, per_second=time_rate, loading=vehicle["loading_seconds"]):
            src, dst = manager.IndexToNode(source), manager.IndexToNode(target)
            meters = distances[src][dst]
            return (meters if meters is not None else 10_000_000) * per_meter + trip_seconds(src, dst, loading) * per_second

        routing.SetArcCostEvaluatorOfVehicle(routing.RegisterTransitCallback(cost_arc), i)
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

    params = pywrapcp.DefaultRoutingSearchParameters()
    params.first_solution_strategy = routing_enums_pb2.FirstSolutionStrategy.PARALLEL_CHEAPEST_INSERTION
    params.local_search_metaheuristic = routing_enums_pb2.LocalSearchMetaheuristic.GUIDED_LOCAL_SEARCH
    params.guided_local_search_penalize_with_vehicle_classes = True
    params.time_limit.seconds = problem["search_budget_seconds"]
    assignment = routing.SolveWithParameters(params)
    status = routing_enums_pb2.RoutingSearchStatus.DESCRIPTOR.enum_types_by_name["Value"].values_by_number[routing.status()].name
    if assignment is None:
        state = {"ROUTING_INFEASIBLE": "INFEASIBLE_PROVEN", "ROUTING_INVALID": "INVALID_INPUT"}.get(
            status, "TIME_LIMIT_NO_SOLUTION")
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
