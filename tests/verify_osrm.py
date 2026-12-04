"""Exercise the real OSRM path on a separate, non-demo RouteBridge tenant.

Uses a private OSRM service with the Moldova car graph. All order identities,
addresses and waypoints in this test are synthetic.
"""

from datetime import date, timedelta
import json
import os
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
    run_id=unique()[:10]
    day=(date.today()+timedelta(days=30 + int(run_id[:4],16)%3650)).isoformat()
    local=os.environ["RB_OSRM_TEST_URL"].rstrip("/")
    pins=[snap(local,point) for point in POINTS]
    owner=Client(os.environ["RB_ROAD_OWNER"], os.environ["RB_ROAD_PASSWORD"])
    assert owner.call("/v1/session")["demo"] is False
    depot=owner.call("/v1/fleet/depots","POST",{"name":"OSRM control "+run_id,"address":"Synthetic Chișinău depot",
        "loading_seconds":300,**pins[0]})
    for i in range(2):
        owner.call("/v1/members","POST",{"name":f"OSRM QA {run_id} {i}","email":f"road-{run_id}-{i}@routebridge.local",
            "password":"RouteBridge!OSRMfixture","role":"DRIVER"})
        vehicle=owner.call("/v1/fleet/vehicles","POST",{"name":f"OSRM van {i}","plate":f"TEST {i}-{run_id}",
            "capacity_grams":70000,"fixed_cost_minor":500,"cost_per_km_minor":550,"cost_per_min_minor":25})
        driver=next(item for item in owner.call("/v1/fleet?date="+day)["drivers"] if item["name"]==f"OSRM QA {run_id} {i}")
        owner.call("/v1/fleet/shifts","POST",{"shift_date":day,"driver_id":driver["id"],"vehicle_id":vehicle["id"],
            "start_time":"08:00","end_time":"18:00","break_start":"12:00","break_seconds":1800})
    connection=owner.call("/v1/connections","POST",{"provider":"API","name":"Road QA "+run_id})
    client=Client(bearer=connection["api_key"])
    items=[row(f"OSRM-{run_id}-{i}",day,weight_grams=10000,service_seconds=480,
        address={"raw_text":f"Chișinău Synthetic Drop {i}","country_code":"MD"},
        window={"start":"09:00" if i%2 else "12:30","end":"16:30"}) for i in range(1,len(pins))]
    imported=client.job(client.call("/v1/import-batches","POST",batch(*items),key=unique(),expected=202))["result"]
    assert imported["total"]==12
    for i, item in enumerate(imported["items"],1):
        owner.call("/v1/deliveries/"+item["delivery_id"]+"/address-confirmations","POST",pins[i],headers={"If-Match":"1"})
    plan=owner.job(owner.call("/v1/planning-jobs","POST",{"date":day,"depot_id":depot["id"],
        "search_budget_seconds":5},key=unique(),expected=202))
    result=plan["result"]
    assert result["status"] in ("FEASIBLE","FEASIBLE_TIME_LIMIT"), result
    assert len(result["routes"])==2
    assert sum(len(route["stops"]) for route in result["routes"])==12
    assert all(len(route["geometry"]["coordinates"])>10 for route in result["routes"])
    routes=owner.call("/v1/plans/"+plan["id"]+"/publish","POST",{"draft_revision":plan["draft_revision"]},key=unique())
    assert len(routes["routes"])==2
    print(json.dumps({
        "status":result["status"],"matrix_version":result["matrix_version"],"routes":len(routes["routes"]),
        "stops":12,"distance_meters":sum(route["distance_meters"] for route in result["routes"]),
        "matrix_ms":result["matrix_ms"],"solver_ms":result["solver_ms"],
    },ensure_ascii=False))


if __name__=="__main__":
    main()

