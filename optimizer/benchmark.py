"""Deterministic matrix and constraints for a repeatable 50/100/200-stop benchmark."""

from random import Random
from solver import solve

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


if __name__=="__main__":
    for count,vehicles in ((50,2),(100,5),(200,10)):
        result=solve(build_case(count,vehicles))
        distances=sum(route["distance_meters"] for route in result["routes"])
        visits=sum(len(route["stops"]) for route in result["routes"])
        print(f'{count} stops / {vehicles} vehicles: {result["status"]}, {visits} visited, {result["solver_ms"]} ms, {distances} m',
              flush=True)
        if visits!=count:
            raise SystemExit("Benchmark did not produce a complete plan")

