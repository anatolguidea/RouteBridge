"""Exercise the real OSRM path on a separate, non-demo RouteBridge tenant.

Uses a private OSRM service with the Moldova car graph. All order identities,
addresses and waypoints in this test are synthetic.
"""

import argparse
from datetime import date, timedelta
import json
from math import atan2, ceil, cos, radians
import os
from random import Random
import time
import urllib.request

from test_pilot import Client, batch, row, unique
from qualify_pilot import percentile95

POINTS = [(47.0166,28.8534),(47.0225,28.8379),(47.0285,28.8253),(47.0380,28.8247),
          (47.0454,28.8328),(47.0484,28.8541),(47.0528,28.8724),(47.0444,28.8912),
          (47.0330,28.8854),(47.0236,28.8793),(47.0137,28.8801),(47.0055,28.8668),
          (46.9991,28.8498)]


def snap(road_service, pin):
    with urllib.request.urlopen(f"{road_service}/nearest/v1/driving/{pin[1]},{pin[0]}?number=1", timeout=10) as reply:
        waypoint = json.load(reply)["waypoints"][0]["location"]
    return {"lat":waypoint[1], "lon":waypoint[0]}


def snapped_fixture(local, stops):
    centers=POINTS[1:]
    waypoints=[POINTS[0]]
    for index in range(stops):
        lat,lon=centers[index%len(centers)]
        ring=index//len(centers)
        waypoints.append((lat+.0016*(ring%5),lon+.0018*(ring//5)))
    return [snap(local,point) for point in waypoints]


def varied_first_stops(local, first, count, seed):
    random = Random(seed)
    pins = []
    for _ in range(count * 8):
        point = (first["lat"] + random.uniform(-.0015, .0015), first["lon"] + random.uniform(-.002, .002))
        candidate = snap(local, point)
        if candidate != first and candidate not in pins:
            pins.append(candidate)
            if len(pins) == count:
                return pins
    raise SystemExit("Could not prepare distinct road pins for the cold samples")


def create_fleet(owner, run_id, day, capacity, count):
    vehicle_ids=[]
    driver_names=[]
    for i in range(count):
        driver_name=f"OSRM QA {run_id} {i}"
        owner.call("/v1/members","POST",{"name":driver_name,"email":f"road-{run_id}-{i}@routebridge.local",
            "password":f"Qa!{unique()}","role":"DRIVER"})
        vehicle=owner.call("/v1/fleet/vehicles","POST",{"name":f"OSRM van {i}","plate":f"TEST {i}-{run_id}",
            "capacity_grams":capacity,"fixed_cost_minor":500,"cost_per_km_minor":550,"cost_per_min_minor":25})
        driver_names.append(driver_name)
        vehicle_ids.append(vehicle["id"])
    drivers={item["name"]:item["id"] for item in owner.call("/v1/fleet?date="+day)["drivers"]}
    return [(drivers[name],vehicle) for name,vehicle in zip(driver_names,vehicle_ids,strict=True)]


def compare_with_sector_routes(owner, plan, request, shifts, depot_pin, deliveries, windows):
    longitude_scale=cos(radians(depot_pin["lat"]))
    ordered=sorted(deliveries,key=lambda item: atan2(item["lat"]-depot_pin["lat"],
        (item["lon"]-depot_pin["lon"])*longitude_scale))
    groups=[[] for _ in shifts]
    for index,delivery in enumerate(ordered):
        groups[index*len(shifts)//len(ordered)].append(delivery["delivery_id"])
    manual_routes=[{"vehicle":shift,"stop_ids":sorted(group,key=windows.__getitem__)}
                   for shift,group in zip(shifts,groups,strict=True) if group]
    baseline=owner.job(owner.call("/v1/planning-jobs","POST",{**request,"manual_routes":manual_routes},
        key=unique(),expected=202),timeout=180)
    assert baseline["result"]["status"] in ("FEASIBLE","FEASIBLE_TIME_LIMIT"), baseline["result"]["status"]
    compared=owner.call(f"/v1/reports/plan-comparison?baseline={baseline['id']}&proposal={plan['id']}")
    reference,proposal=compared["baseline"],compared["proposal"]
    assert reference["stops"]==proposal["stops"]==len(deliveries)
    assert reference["cost_scaled"]==baseline["result"]["operating_cost_scaled"]
    assert proposal["cost_scaled"]==plan["result"]["operating_cost_scaled"]
    assert compared["cost_difference_scaled"]==reference["cost_scaled"]-proposal["cost_scaled"]
    assert compared["distance_difference_meters"]==reference["distance_meters"]-proposal["distance_meters"]
    return {"reference":"sector_then_window","reference_distance_meters":reference["distance_meters"],
            "reference_duration_seconds":reference["duration_seconds"],"reference_cost_scaled":reference["cost_scaled"],
            "proposal_duration_seconds":proposal["duration_seconds"],"distance_saved_meters":compared["distance_difference_meters"],
            "cost_saved_scaled":compared["cost_difference_scaled"],"cost_scale":compared["cost_scale"],"currency":compared["currency"]}


def calculate_plan(owner, request, expected, fleet_size):
    start = time.monotonic()
    plan = owner.job(owner.call("/v1/planning-jobs", "POST", request, key=unique(), expected=202), timeout=180)
    duration = time.monotonic() - start
    result = plan["result"]
    assert result["status"] in ("FEASIBLE", "FEASIBLE_TIME_LIMIT"), result["status"]
    assert 0 <= plan["queue_ms"] <= plan["proposal_ms"]
    assert 1 <= len(result["routes"]) <= fleet_size
    assert sorted(stop["id"] for route in result["routes"] for stop in route["stops"]) == expected
    assert all(len(route["geometry"]["coordinates"]) >= 2 for route in result["routes"])
    timings = result["proposal_timings"]
    assert all(isinstance(value, int) and value >= 0 for value in timings.values())
    return plan, {
        "status": result["status"], "matrix_version": result["matrix_version"], "solver_version": result["solver_version"],
        "routes": len(result["routes"]), "stops": len(expected), "vehicles_available": fleet_size,
        "proposal_seconds": round(duration, 3), "queue_ms": plan["queue_ms"], "proposal_ms": plan["proposal_ms"],
        "attempts": plan["attempts"], "distance_meters": sum(route["distance_meters"] for route in result["routes"]),
        "operating_cost_scaled": result["operating_cost_scaled"], "objective_scaled": result["objective_scaled"],
        "matrix_ms": result["matrix_ms"], "solver_ms": result["solver_ms"],
        "routing_validation_ms": result.get("routing_validation_ms"), **timings,
    }


def require_cache_sample(sample, hits, misses, label):
    if (sample["attempts"], sample["matrix_cache_hits"], sample["matrix_cache_misses"]) != (1, hits, misses):
        raise SystemExit(f'{label} sample had {sample["attempts"]} attempts, {sample["matrix_cache_hits"]} '
                         f'cache hits and {sample["matrix_cache_misses"]} misses')


def verify_sample(owner, client, run_id, day, depot, fleet, pins, solver_seconds, compare_baseline=False, cache_pairs=False):
    count=len(pins)-1
    shifts=[]
    for driver,vehicle in fleet:
        shift=owner.call("/v1/fleet/shifts","POST",{"shift_date":day,"driver_id":driver,"vehicle_id":vehicle,
            "start_time":"08:00","end_time":"18:00","break_start":"12:00","break_seconds":1800})
        shifts.append(shift["id"])
    items=[row(f"OSRM-{run_id}-{day}-{i}",day,weight_grams=10000,service_seconds=120 if count>12 else 480,
        address={"raw_text":f"Chișinău Synthetic Drop {i}","country_code":"MD"},
        window={"start":"09:00" if i%2 else "12:30","end":"16:30"}) for i in range(1,len(pins))]
    imported=client.job(client.call("/v1/import-batches","POST",batch(*items),key=unique(),expected=202))["result"]
    assert imported["total"]==count
    pins_by_id={item['source_record_id']:pin for item,pin in zip(items,pins[1:],strict=True)}
    confirmations=[{"delivery_id":item["delivery_id"],"version":1,**pins_by_id[item["source_record_id"]]}
                   for item in imported["items"]]
    for start in range(0,len(confirmations),20):
        owner.call("/v1/deliveries/address-confirmations","POST",{"items":confirmations[start:start+20]})
    expected=sorted(item["delivery_id"] for item in confirmations)
    assert len(expected)==count and len(set(expected))==count
    inputs = owner.call(f"/v1/planning-inputs?date={day}")
    request = {"date": day, "depot_id": depot, "search_budget_seconds": solver_seconds,
               "inputs_token": inputs["inputs_token"]}
    plan, sample = calculate_plan(owner, request, expected, len(fleet))
    if cache_pairs:
        cold = sample
        require_cache_sample(cold, 0, 1, "Cold")
        plan, sample = calculate_plan(owner, request, expected, len(fleet))
        require_cache_sample(sample, 1, 0, "Warm")
        assert sample["matrix_version"] == cold["matrix_version"]
    comparison={}
    if compare_baseline:
        windows_by_external_id={item["source_record_id"]:item["window"]["start"] for item in items}
        windows={item["delivery_id"]:windows_by_external_id[item["source_record_id"]] for item in imported["items"]}
        comparison={"comparison":compare_with_sector_routes(owner,plan,request,shifts,pins[0],confirmations,windows)}
    published=owner.call("/v1/plans/"+plan["id"]+"/publish","POST",{"draft_revision":plan["draft_revision"]},key=unique())
    routes=[route for route in owner.call(f"/v1/dispatch/routes?date={day}")["items"] if route["plan_id"]==plan["id"]]
    assert len(routes)==sample["routes"]
    assert {route["id"] for route in routes}=={route["id"] for route in published["routes"]}
    assert sorted(stop["delivery_id"] for route in routes for stop in route["stops"])==expected
    assert all(len(route["geometry"]["coordinates"])>=2 for route in routes)
    return {"cold": cold, "warm": sample, **comparison} if cache_pairs else {**sample, **comparison}


def sample_p95(samples):
    fields = ("queue_ms", "proposal_ms", "matrix_ms", "solver_ms", "validation_ms", "geometry_ms",
              "routing_validation_ms", "proposal_seconds")
    return {field: percentile95([sample[field] for sample in samples]) for field in fields
            if all(sample[field] is not None for sample in samples)}


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--stops',type=int,default=12)
    parser.add_argument('--vehicles',type=int,default=2)
    parser.add_argument('--solver-seconds',type=int,default=5)
    parser.add_argument('--samples',type=int,default=1)
    parser.add_argument('--proposal-p95-limit-seconds',type=int)
    parser.add_argument('--cache-pairs', action='store_true',
                        help='Calculate each workload twice and require an observed matrix miss followed by a hit')
    parser.add_argument('--fixture-seed', type=int, help='Repeat the paired road fixture in a fresh test tenant')
    parser.add_argument('--compare-baseline',action='store_true',
                        help='Compare with validated sector routes in time-window order on the same inputs')
    args=parser.parse_args()
    if not (1<=args.stops<=200 and 1<=args.vehicles<=10 and 1<=args.solver_seconds<=60 and 1<=args.samples<=30):
        parser.error('Use 1–200 stops, 1–10 vehicles, 1–60 solver seconds and 1–30 samples')
    if args.proposal_p95_limit_seconds is not None and args.proposal_p95_limit_seconds<1:
        parser.error('Use a positive limit for the proposal p95')
    if args.fixture_seed is not None and not args.cache_pairs:
        parser.error('--fixture-seed requires --cache-pairs')
    run_id=unique()[:10]
    first_day=date.today()+timedelta(days=30+int(run_id[:4],16)%3650)
    road_service = os.environ["RB_OSRM_TEST_URL"].rstrip("/")
    pins = snapped_fixture(road_service, args.stops)
    seed = args.fixture_seed if args.fixture_seed is not None else int(run_id, 16)
    first_stops = (varied_first_stops(road_service, pins[1], args.samples, seed)
                   if args.cache_pairs else [pins[1]] * args.samples)
    owner=Client(os.environ["RB_ROAD_OWNER"], os.environ["RB_ROAD_PASSWORD"])
    owner.complete_mfa()
    assert owner.call("/v1/session")["demo"] is False
    depot=owner.call("/v1/fleet/depots","POST",{"name":"OSRM control "+run_id,"address":"Synthetic Chișinău depot",
        "loading_seconds":300,**pins[0]})
    fleet=create_fleet(owner,run_id,first_day.isoformat(),10000*(ceil(args.stops/args.vehicles)+1),args.vehicles)
    connection=owner.call("/v1/connections","POST",{"provider":"API","name":"Road QA "+run_id})
    client=Client(bearer=connection["api_key"])
    samples=[verify_sample(owner,client,run_id,(first_day+timedelta(days=i)).isoformat(),
                            depot["id"],fleet,[pins[0],first_stop,*pins[2:]],args.solver_seconds,
                            args.compare_baseline,args.cache_pairs) for i,first_stop in enumerate(first_stops)]
    if args.cache_pairs:
        p95 = {label: sample_p95([sample[label] for sample in samples]) for label in ("cold", "warm")}
        proposal_p95 = max(stage["proposal_ms"] for stage in p95.values())
        report = {"samples": samples, "fixture_seed": seed}
    else:
        p95 = sample_p95(samples)
        proposal_p95 = p95["proposal_ms"]
        report = samples[0] if len(samples)==1 else {"samples":samples}
    print(json.dumps({**report,"sample_count":len(samples),"solver_budget_seconds":args.solver_seconds,"p95":p95},
                     ensure_ascii=False))
    if args.proposal_p95_limit_seconds is not None and proposal_p95>1000*args.proposal_p95_limit_seconds:
        raise SystemExit(1)


if __name__=="__main__":
    main()

