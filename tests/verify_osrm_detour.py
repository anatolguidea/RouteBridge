"""Verify detour planning and publication on the private Moldova OSRM car graph."""

from datetime import date, timedelta
import json
from math import ceil
import os
from pathlib import Path
from urllib.request import urlopen

from test_pilot import Client, batch, row, unique
from verify_osrm import create_fleet, snap


EXCLUSION = Path(__file__).resolve().parents[1] / 'fixtures' / 'osrm-detour-exclusion.geojson'
DEPOT, STOP = (47.0166, 28.8534), (47.0285, 28.8253)
LOADING_SECONDS, SERVICE_SECONDS = 20, 120


def crosses_box(points, corners):
    lower, upper = corners[0], corners[2]
    for start, end in zip(points, points[1:]):
        enter, leave = 0, 1
        for origin, destination, low, high in zip(start, end, lower, upper, strict=True):
            if destination != origin:
                at_low, at_high = sorted(((low-origin)/(destination-origin), (high-origin)/(destination-origin)))
                enter, leave = max(enter, at_low), min(leave, at_high)
            elif not low <= origin <= high:
                enter, leave = 1, 0
        if enter <= leave:
            return True
    return False


def alternatives(base, start, end):
    points = f'{start["lon"]},{start["lat"]};{end["lon"]},{end["lat"]}'
    path = f'/route/v1/driving/{points}?alternatives=3&overview=full&steps=false&geometries=geojson&radiuses=150;150'
    with urlopen(base + path, timeout=10) as response:
        return json.load(response)['routes']


def setup_day(owner, producer, day, fleet, stop, **extra):
    driver, vehicle = fleet
    shift = owner.call('/v1/fleet/shifts', 'POST', {'shift_date': day, 'driver_id': driver, 'vehicle_id': vehicle,
                       'start_time': '08:00', 'end_time': '18:00'})
    imported = producer.job(producer.call('/v1/import-batches', 'POST',
        batch(row(unique(), day, service_seconds=SERVICE_SECONDS, **extra)), key=unique(), expected=202))
    delivery = imported['result']['items'][0]['delivery_id']
    owner.call(f'/v1/deliveries/{delivery}/address-confirmations', 'POST', stop, headers={'If-Match': '1'})
    return [{'vehicle': shift['id'], 'stop_ids': [delivery]}]


def main():
    road_service = os.environ['RB_OSRM_TEST_URL'].rstrip('/')
    depot, stop = snap(road_service, DEPOT), snap(road_service, STOP)
    box = json.loads(EXCLUSION.read_text(encoding='utf-8'))['coordinates'][0]
    outward, inward = alternatives(road_service, depot, stop), alternatives(road_service, stop, depot)
    primary = outward[0]
    assert crosses_box(primary['geometry']['coordinates'], box), 'The primary route must use the control closure'
    detour, returning = [next(route for route in routes if not crosses_box(route['geometry']['coordinates'], box))
                        for routes in (outward, inward)]
    path = detour['geometry']['coordinates'] + returning['geometry']['coordinates'][1:]
    meters = ceil(detour['distance']) + ceil(returning['distance'])
    duration = ceil(detour['duration']) + ceil(returning['duration']) + LOADING_SECONDS + SERVICE_SECONDS
    scaled_cost = meters * 550 * 3 + duration * 25 * 50 + 500 * 3000

    owner = Client(os.environ['RB_ROAD_OWNER'], os.environ['RB_ROAD_PASSWORD'])
    owner.complete_mfa()
    assert owner.call('/v1/session')['demo'] is False
    run_id = unique()[:10]
    depot_id = owner.call('/v1/fleet/depots', 'POST', {'name': f'OSRM detour {run_id}', 'address': 'QA depot',
                          'loading_seconds': LOADING_SECONDS, **depot})['id']
    day = date.today() + timedelta(days=30 + int(run_id[:4], 16) % 3650)
    fleet, = create_fleet(owner, run_id, day.isoformat(), 20_000, 1)
    connection = owner.call('/v1/connections', 'POST', {'provider': 'API', 'name': f'Detour QA {run_id}'})
    producer = Client(bearer=connection['api_key'])
    edits = setup_day(owner, producer, day.isoformat(), fleet, stop)
    request = {'date': day.isoformat(), 'depot_id': depot_id, 'search_budget_seconds': 5}

    def verify(plan):
        result = plan['result']
        route, = result['routes']
        assert result['status'] in {'FEASIBLE', 'FEASIBLE_TIME_LIMIT'}
        assert [visit['id'] for visit in route['stops']] == edits[0]['stop_ids']
        assert (route['distance_meters'], route['duration_seconds'], route['cost_scaled']) == (meters, duration, scaled_cost)
        assert route['geometry']['coordinates'] == path and path[0] == path[-1]
        return route['geometry']

    automatic = owner.job(owner.call('/v1/planning-jobs', 'POST', request, key=unique(), expected=202))
    geometry = verify(automatic)
    manual = owner.job(owner.call('/v1/planning-jobs', 'POST', {**request, 'manual_routes': edits},
                                  key=unique(), expected=202))
    assert manual['result']['solver_version'] == 'manual-1'
    verify(manual)
    plan = f'/v1/plans/{automatic["id"]}'
    edited = owner.call(plan + '/draft', 'PUT', {'routes': edits}, headers={'If-Match': str(automatic['draft_revision'])})
    verify(edited)
    published, = owner.call(plan + '/publish', 'POST', {'draft_revision': edited['draft_revision']},
                            key=unique())['routes']
    dispatch = owner.call(f'/v1/dispatch/routes?date={day}')['items']
    assert [(route['id'], route['geometry']) for route in dispatch] == [(published['id'], geometry)]

    # The ordinary route reaches the delivery window. The detour reaches it too late.
    assert LOADING_SECONDS + ceil(primary['duration']) < 480 < LOADING_SECONDS + ceil(detour['duration'])
    next_day = (day + timedelta(days=1)).isoformat()
    tight_edits = setup_day(owner, producer, next_day, fleet, stop, window={'start': '08:00', 'end': '08:08'})
    rejected = owner.call('/v1/planning-jobs', 'POST', {**request, 'date': next_day, 'manual_routes': tight_edits},
                          key=unique(), expected=202)
    try:
        owner.job(rejected)
    except AssertionError as failure:
        assert failure.args[0]['error_code'] == 'PLAN_CONSTRAINT_VIOLATION', failure
    else:
        raise AssertionError('A plan outside the delivery window was accepted.')
    owner.call(f'/v1/plans/{rejected["job_id"]}/publish', 'POST', {'draft_revision': 1}, key=unique(), expected=409)
    print(json.dumps({'primary_outbound_meters': primary['distance'], 'detour_outbound_meters': detour['distance'],
                      'route_meters': meters, 'route_seconds': duration, 'cost_scaled': scaled_cost,
                      'automatic_manual_draft_publish_match': True, 'tight_delivery_window_rejected': True}))


if __name__ == '__main__':
    main()
