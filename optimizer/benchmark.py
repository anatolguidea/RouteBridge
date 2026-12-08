"""Deterministic matrix and constraints for a repeatable 50/100/200-stop benchmark."""

from argparse import ArgumentParser
from random import Random

def build_case(count, vehicles_count, budget=5):
    rng=Random(420+count)
    points=[(0,0)]+[(rng.randrange(0,31),rng.randrange(0,39)) for _ in range(count)]
    distances=[]
    for i,(x,y) in enumerate(points):
        distances.append([0 if i==j else 310*(abs(rx-x)+abs(ry-y))+25*((i*7+j)%8)
                          for j,(rx,ry) in enumerate(points)])
    durations=[[m//10 for m in line] for line in distances]
    ids=[f"shift-{i+1}" for i in range(vehicles_count)]
    vehicles=[{"id":key,"capacity_grams":int(count/vehicles_count*5_400),"capacity_cm3":None,
               "start":8*3600,"end":18*3600,"break_start":12*3600,"break_seconds":1800,"loading_seconds":600,
               "cost_per_km_minor":550,"cost_per_min_minor":120,"fixed_cost_minor":7000} for key in ids]
    stops=[]
    for i in range(count):
        starts=[8,10,12,13][i%4]
        stops.append({"id":f"stop-{i+1}","earliest":starts*3600,"latest":min(starts+6,17)*3600,
                      "service_seconds":180,"required":True,"allowed":ids,"grams":rng.randrange(1900,5900),
                      "volume_cm3":None,"skip_penalty_scaled":0})
    return {"snapshot_id":f"bench-{count}","input_hash":f"bench-{count}","matrix_version":"synthetic-grid-v1",
            "stops":stops,"vehicles":vehicles,"distances":distances,"durations":durations,"search_budget_seconds":budget}


def use_mixed_profiles(case):
    cars = {field: case.pop(field) for field in ("distances", "durations")}
    vehicles = case["vehicles"]
    for vehicle in vehicles[(len(vehicles) + 1) // 2:]:
        vehicle.update(routing_profile="truck", cost_per_km_minor=440)
    blocked = set(range(3, len(case["stops"]) + 1, 7))
    truck = {}
    for field, factor in (("durations", 11), ("distances", 13)):
        truck[field] = [
            [value * factor // 10 if src not in blocked and dst not in blocked else None
             for dst, value in enumerate(row)]
            for src, row in enumerate(cars[field])
        ]
    case.update(profile_matrices={"default": cars, "truck": truck}, matrix_version="synthetic-mixed-grid-v1")


def verify_routes(case, result):
    stops = {stop["id"]: stop for stop in case["stops"]}
    nodes = {stop["id"]: node for node, stop in enumerate(case["stops"], 1)}
    vehicles = {vehicle["id"]: vehicle for vehicle in case["vehicles"]}
    seen = set()
    used = set()
    total_cost = 0
    count_by_profile = {}
    for route in result["routes"]:
        vehicle = vehicles[route["vehicle"]]
        if vehicle["id"] in used:
            raise SystemExit("Benchmark assigned more than one route to the same shift")
        used.add(vehicle["id"])
        profile = vehicle.get("routing_profile", "default")
        count_by_profile[profile] = count_by_profile.get(profile, 0) + 1
        matrix = case.get("profile_matrices", {"default": case})[profile]["distances"]
        path = [0, *(nodes[stop["id"]] for stop in route["stops"]), 0]
        if not vehicle["start"] <= route["start"] <= route["end"] <= vehicle["end"]:
            raise SystemExit("Benchmark returned a route outside its shift")
        for visit in route["stops"]:
            stop = stops[visit["id"]]
            if (vehicle["id"] not in stop["allowed"] or not stop["earliest"] <= visit["eta"] <= stop["latest"]
                    or visit["service_end"] - visit["eta"] != stop["service_seconds"]):
                raise SystemExit("Benchmark returned a visit inconsistent with the stop constraints")
        for node in path[1:-1]:
            if node in seen:
                raise SystemExit("Benchmark returned a duplicate visit")
            seen.add(node)
        distances = [matrix[a][b] for a, b in zip(path, path[1:])]
        if None in distances or sum(distances) != route["distance_meters"]:
            raise SystemExit("Benchmark returned a route inconsistent with its road profile")
        elapsed = route["end"] - route["start"]
        cost = vehicle["fixed_cost_minor"] * 3000 + sum(distances) * vehicle["cost_per_km_minor"] * 3
        cost += elapsed * vehicle["cost_per_min_minor"] * 50
        if route["duration_seconds"] != elapsed or route["cost_scaled"] != cost:
            raise SystemExit("Benchmark returned a route with inconsistent operating cost")
        total_cost += cost
    if len(seen) != len(nodes) or result["unassigned"]:
        raise SystemExit("Benchmark did not produce a complete plan")
    if result["operating_cost_scaled"] != total_cost or result["objective_scaled"] != total_cost:
        raise SystemExit("Benchmark returned an inconsistent objective for a complete plan")
    return count_by_profile


if __name__=="__main__":
    from solver import solve

    parser = ArgumentParser(description=__doc__)
    parser.add_argument("--mixed", action="store_true", help="Use separate car and truck matrices with inaccessible truck stops")
    options = parser.parse_args()
    for count,vehicles in ((50,2),(100,5),(200,10)):
        case = build_case(count, vehicles, budget=8 if options.mixed else 5)
        if options.mixed:
            use_mixed_profiles(case)
        result=solve(case)
        distances=sum(route["distance_meters"] for route in result["routes"])
        visits=sum(len(route["stops"]) for route in result["routes"])
        profiles=verify_routes(case,result)
        print(f'{count} stops / {vehicles} vehicles: {result["status"]}, {visits} visited, {result["solver_ms"]} ms, '
              f'{distances} m, objective {result["objective_scaled"]}, {profiles}', flush=True)

