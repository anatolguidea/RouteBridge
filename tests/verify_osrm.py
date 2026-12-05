"""Exercise the real OSRM path on a separate, non-demo RouteBridge tenant.

Uses a private OSRM service with the Moldova car graph. All order identities,
addresses and waypoints in this test are synthetic.
"""

import argparse
from datetime import date, timedelta
import json
from math import ceil
import os
import time
import urllib.request

from test_pilot import Client, batch, row, unique

POINTS = [(47.0166,28.8534),(47.0225,28.8379),(47.0285,28.8253),(47.0380,28.8247),
          (47.0454,28.8328),(47.0484,28.8541),(47.0528,28.8724),(47.0444,28.8912),
          (47.0330,28.8854),(47.0236,28.8793),(47.0137,28.8801),(47.0055,28.8668),
          (46.9991,28.8498)]


def snap(road_service, pin):
    with urllib.request.urlopen(f"{road_service}/nearest/v1/driving/{pin[1]},{pin[0]}?number=1", timeout=10) as reply:
        waypoint = json.load(reply)["waypoints"][0]["location"]
    return {"lat":waypoint[1], "lon":waypoint[0]}


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--stops',type=int,default=12)
    parser.add_argument('--vehicles',type=int,default=2)
    parser.add_argument('--solver-seconds',type=int,default=5)
    args=parser.parse_args()
    if not 1<=args.stops<=200 or not 1<=args.vehicles<=10 or not 1<=args.solver_seconds<=60:
        parser.error('Use 1–200 stops, 1–10 vehicles and a solver budget of 1–60 seconds')
    run_id=unique()[:10]
    day=(date.today()+timedelta(days=30 + int(run_id[:4],16)%3650)).isoformat()
    local=os.environ["RB_OSRM_TEST_URL"].rstrip("/")
    centers=POINTS[1:]
    waypoints=[POINTS[0]]
    for index in range(args.stops):
        lat,lon=centers[index%len(centers)]
        ring=index//len(centers)
        waypoints.append((lat+.0016*(ring%5),lon+.0018*(ring//5)))
    pins=[snap(local,point) for point in waypoints]
    owner=Client(os.environ["RB_ROAD_OWNER"], os.environ["RB_ROAD_PASSWORD"])
    owner.complete_mfa()
    assert owner.call("/v1/session")["demo"] is False
    depot=owner.call("/v1/fleet/depots","POST",{"name":"OSRM control "+run_id,"address":"Synthetic Chișinău depot",
        "loading_seconds":300,**pins[0]})
    for i in range(args.vehicles):
        owner.call("/v1/members","POST",{"name":f"OSRM QA {run_id} {i}","email":f"road-{run_id}-{i}@routebridge.local",
            "password":"RouteBridge!OSRMfixture","role":"DRIVER"})
        vehicle=owner.call("/v1/fleet/vehicles","POST",{"name":f"OSRM van {i}","plate":f"TEST {i}-{run_id}",
            "capacity_grams":10000*(ceil(args.stops/args.vehicles)+1),"fixed_cost_minor":500,"cost_per_km_minor":550,"cost_per_min_minor":25})
        driver=next(item for item in owner.call("/v1/fleet?date="+day)["drivers"] if item["name"]==f"OSRM QA {run_id} {i}")
        owner.call("/v1/fleet/shifts","POST",{"shift_date":day,"driver_id":driver["id"],"vehicle_id":vehicle["id"],
            "start_time":"08:00","end_time":"18:00","break_start":"12:00","break_seconds":1800})
    connection=owner.call("/v1/connections","POST",{"provider":"API","name":"Road QA "+run_id})
    client=Client(bearer=connection["api_key"])
    items=[row(f"OSRM-{run_id}-{i}",day,weight_grams=10000,service_seconds=120 if args.stops>12 else 480,
        address={"raw_text":f"Chișinău Synthetic Drop {i}","country_code":"MD"},
        window={"start":"09:00" if i%2 else "12:30","end":"16:30"}) for i in range(1,len(pins))]
    imported=client.job(client.call("/v1/import-batches","POST",batch(*items),key=unique(),expected=202))["result"]
    assert imported["total"]==args.stops
    confirmations=[{"delivery_id":item["delivery_id"],"version":1,**pins[i]}
                   for i,item in enumerate(imported["items"],1)]
    for start in range(0,len(confirmations),20):
        owner.call("/v1/deliveries/address-confirmations","POST",{"items":confirmations[start:start+20]})
    start=time.monotonic()
    plan=owner.job(owner.call("/v1/planning-jobs","POST",{"date":day,"depot_id":depot["id"],
        "search_budget_seconds":args.solver_seconds},key=unique(),expected=202),timeout=180)
    duration=time.monotonic()-start
    result=plan["result"]
    assert result["status"] in ("FEASIBLE","FEASIBLE_TIME_LIMIT"), result
    assert 1<=len(result["routes"])<=args.vehicles
    assert sum(len(route["stops"]) for route in result["routes"])==args.stops
    assert all(len(route["geometry"]["coordinates"])>=2 for route in result["routes"])
    routes=owner.call("/v1/plans/"+plan["id"]+"/publish","POST",{"draft_revision":plan["draft_revision"]},key=unique())
    assert len(routes["routes"])==len(result["routes"])
    print(json.dumps({
        "status":result["status"],"matrix_version":result["matrix_version"],"routes":len(routes["routes"]),
        "stops":args.stops,"vehicles_available":args.vehicles,"proposal_seconds":round(duration,3),
        "distance_meters":sum(route["distance_meters"] for route in result["routes"]),
        "matrix_ms":result["matrix_ms"],"solver_ms":result["solver_ms"],
    },ensure_ascii=False))


if __name__=="__main__":
    main()

