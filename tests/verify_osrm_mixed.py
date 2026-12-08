"""Qualify a mixed fleet on private OSRM car and HGV graphs using public road controls."""

from datetime import date, timedelta
import json
from math import ceil
import os
from urllib.error import HTTPError
from urllib.request import urlopen

from test_pilot import Client, batch, row, unique
from verify_osrm import create_fleet
from verify_osrm_detour import alternatives


# OSM Moldova extract dated 2026-12-04. The car-only point is on L459, way 34381208.
DEPOT = (28.860442, 47.132983)
STOPS = {'default': (28.853653, 47.129047), 'truck': (28.852067, 47.122236)}
SERVICE_SECONDS = 120


def pin(point):
    return {'lon': point[0], 'lat': point[1]}


def nearest(base, point):
    try:
        with urlopen(f'{base}/nearest/v1/driving/{point[0]},{point[1]}?number=1&radiuses=150', timeout=10) as response:
            return json.load(response)['code']
    except HTTPError as failure:
        with failure:
            if failure.code != 400:
                raise
            return json.load(failure)['code']


def expected_routes(bases):
    assert nearest(bases['default'], STOPS['default']) == 'Ok'
    assert nearest(bases['truck'], STOPS['default']) == 'NoSegment'
    assert all(nearest(base, STOPS['truck']) == 'Ok' for base in bases.values())
    routes = {}
    for profile, point in STOPS.items():
        out = alternatives(bases[profile], pin(DEPOT), pin(point))[0]
        returning = alternatives(bases[profile], pin(point), pin(DEPOT))[0]
        routes[profile] = (out, returning)
    car_on_shared_stop = alternatives(bases['default'], pin(DEPOT), pin(STOPS['truck']))[0]
    assert routes['truck'][0]['geometry'] != car_on_shared_stop['geometry']
    assert routes['truck'][0]['distance'] != routes['truck'][1]['distance']
    return routes


def main():
    bases = {'default': os.environ['RB_OSRM_TEST_URL'].rstrip('/'), 'truck': os.environ['RB_OSRM_TRUCK_TEST_URL'].rstrip('/')}
    expected = expected_routes(bases)
    owner = Client(os.environ['RB_ROAD_OWNER'], os.environ['RB_ROAD_PASSWORD'])
    owner.complete_mfa()
    assert owner.call('/v1/session')['demo'] is False
    run_id = unique()[:10]
    day = (date.today() + timedelta(days=30 + int(run_id[:4], 16) % 3650)).isoformat()
    depot = owner.call('/v1/fleet/depots', 'POST', {'name': f'Mixed OSRM {run_id}', 'address': 'QA depot',
                       'loading_seconds': 0, **pin(DEPOT)})['id']
    fleet = dict(zip(STOPS, create_fleet(owner, run_id, day, 5000, len(STOPS)), strict=True))
    owner.call(f'/v1/fleet/vehicles/{fleet["truck"][1]}/routing-profile', 'PATCH',
               {'routing_profile': 'truck'}, headers={'If-Match': '1'})
    shifts = {profile: owner.call('/v1/fleet/shifts', 'POST', {'shift_date': day, 'driver_id': driver,
              'vehicle_id': vehicle, 'start_time': '08:00', 'end_time': '18:00'})['id']
              for profile, (driver, vehicle) in fleet.items()}
    connection = owner.call('/v1/connections', 'POST', {'provider': 'API', 'name': f'Mixed OSRM QA {run_id}'})
    producer = Client(bearer=connection['api_key'])
    rows = [row(profile, day, weight_grams=4000, service_seconds=SERVICE_SECONDS) for profile in STOPS]
    imported = producer.job(producer.call('/v1/import-batches', 'POST', batch(*rows), key=unique(), expected=202))
    deliveries = {item['source_record_id']: item['delivery_id'] for item in imported['result']['items']}
    owner.call('/v1/deliveries/address-confirmations', 'POST', {'items': [
        {'delivery_id': delivery, 'version': 1, **pin(STOPS[profile])} for profile, delivery in deliveries.items()]})
    planned = owner.job(owner.call('/v1/planning-jobs', 'POST', {'date': day, 'depot_id': depot, 'search_budget_seconds': 7},
                                  key=unique(), expected=202))
    result = planned['result']
    assert result['status'] in {'FEASIBLE', 'FEASIBLE_TIME_LIMIT'} and result['matrix_version'].startswith('fleet-')
    plan = f'/v1/plans/{planned["id"]}'
    revision = str(planned['draft_revision'])
    swapped = [{'vehicle': shifts['truck'], 'stop_ids': [deliveries['default']]},
               {'vehicle': shifts['default'], 'stop_ids': [deliveries['truck']]}]
    rejected = owner.call(plan + '/draft', 'PUT', {'routes': swapped}, headers={'If-Match': revision}, expected=409)
    assert rejected['code'] == 'NO_ROAD_LINK'
    edits = [{'vehicle': shifts[profile], 'stop_ids': [deliveries[profile]]} for profile in STOPS]
    edited = owner.call(plan + '/draft', 'PUT', {'routes': edits}, headers={'If-Match': revision})
    owner.call(plan + '/publish', 'POST', {'draft_revision': edited['draft_revision']}, key=unique())
    dispatched = owner.call(f'/v1/dispatch/routes?date={day}')['items']
    assert len(dispatched) == len(STOPS)
    assert len({route['estimate']['routing_dataset_version'] for route in dispatched}) == len(STOPS)

    report = {}
    for profile, (out, returning) in expected.items():
        geometry = out['geometry']['coordinates'] + returning['geometry']['coordinates'][1:]
        meters = ceil(out['distance']) + ceil(returning['distance'])
        seconds = ceil(out['duration']) + ceil(returning['duration']) + SERVICE_SECONDS
        cost = meters * 550 * 3 + seconds * 25 * 50 + 500 * 3000
        for version in (planned, edited):
            route, = [route for route in version['result']['routes'] if route['vehicle'] == shifts[profile]]
            assert [stop['id'] for stop in route['stops']] == [deliveries[profile]]
            assert (route['distance_meters'], route['duration_seconds'], route['cost_scaled']) == (meters, seconds, cost)
            assert route['geometry']['coordinates'] == geometry and geometry[0] == geometry[-1]
        route, = [route for route in dispatched if route['estimate']['routing_profile'] == profile]
        assert route['geometry']['coordinates'] == geometry
        report[profile] = {'distance_meters': meters, 'duration_seconds': seconds, 'cost_scaled': cost,
                           'out_meters': out['distance'], 'return_meters': returning['distance']}
    print(json.dumps({'profiles': report, 'car_only_stop_confirmed': True, 'truck_reassignment_rejected': True}))


if __name__ == '__main__':
    main()
