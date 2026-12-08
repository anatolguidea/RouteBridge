"""Exercise polygon restrictions using RouteBridge, PostGIS and a deterministic OSRM HTTP fixture."""

import datetime as dt
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
import sys
import unittest
from urllib.parse import parse_qs, urlsplit

from test_pilot import BASE, Client, batch, row, unique


DEPOT = (28.83, 47.02)
STOP = (28.86, 47.02)
BLOCKED_STOP = (28.87, 47.02)
TRUCK_STOP = (28.85, 47.027)
SERVICE_AREA = {"type": "Polygon", "coordinates": [[
    [28.80, 47.01], [28.90, 47.01], [28.90, 47.04], [28.80, 47.04], [28.80, 47.01],
]]}
EXCLUSION = {"type": "Polygon", "coordinates": [[
    [28.838, 47.018], [28.843, 47.018], [28.843, 47.024], [28.838, 47.024], [28.838, 47.018],
]]}
GEOCODER_ADDRESS = {"locality": "or. Stăuceni", "district": "Chișinău", "street": "str. Exemplu", "house_number": "3"}


class OsrmFixture(BaseHTTPRequestHandler):
    def do_GET(self):
        parsed = urlsplit(self.path)
        params = parse_qs(parsed.query)
        if parsed.path in {'/primary/search', '/secondary/search'}:
            if params.get('street') != ['3 Exemplu'] or params.get('city') != ['Stăuceni'] or params.get('countrycodes') != ['md']:
                self.send_error(400, 'Expected the release address and a Moldova country filter')
                return
            candidates = [] if parsed.path == '/primary/search' else [{
                'lat': STOP[1], 'lon': STOP[0], 'display_name': 'Secondary release candidate',
                'address': {'town': 'Stăuceni', 'county': 'Chișinău', 'road': 'Strada Exemplu',
                            'house_number': '3', 'country_code': 'md'},
            }]
            self.respond(candidates)
            return
        truck = parsed.path.startswith('/truck/')
        path = parsed.path.removeprefix('/truck') if truck else parsed.path
        service, protocol, profile, locations = path.strip('/').split('/')
        baseline = os.environ.get('RB_TEST_OSRM_V33') == '1' and not truck and 'exclude' not in params
        if (protocol != 'v1' or profile != ('truck' if truck else 'driving')
                or not baseline and params.get('exclude') != ['low_bridge' if truck else 'motorway']):
            self.send_error(400, 'Missing routing profile or exclusion class')
            return
        points = [tuple(map(float, position.split(','))) for position in locations.split(';')]
        if truck and STOP in points:
            self.respond({'code': 'NoSegment'}, status=400)
            return
        if service == 'nearest' and truck:
            payload = {'code': 'Ok', 'waypoints': [{'location': points[0]}]}
        elif service == 'table':
            sources = [points[int(index)] for index in params['sources'][0].split(';')]
            targets = [points[int(index)] for index in params['destinations'][0].split(';')]
            duration, distance = (140, 800) if truck else (100, 900)
            payload = {'code': 'Ok', 'durations': [[0 if a == b else duration for b in targets] for a in sources],
                       'distances': [[0 if a == b else distance for b in targets] for a in sources]}
        elif service == 'route' and baseline and 'alternatives' not in params and params.get('geometries') == ['geojson']:
            coordinates = [points[0]]
            for start, end in zip(points, points[1:]):
                coordinates.extend([(start[0], 47.03), (end[0], 47.03), end])
            payload = {'code': 'Ok', 'routes': [{'geometry': {'type': 'LineString', 'coordinates': coordinates}}]}
        elif service == 'route' and params.get('alternatives') == ['3'] and len(points) == 2:
            start, end = points

            def route(geometry, seconds, meters):
                return {'duration': seconds, 'distance': meters, 'geometry': {'type': 'LineString', 'coordinates': geometry}}

            routes = [route(points, 100, 900)]
            if BLOCKED_STOP not in points:
                routes.append(route([start, (start[0], 47.05), (end[0], 47.05), end], 210, 1300))
                seconds, meters = (309.3, 2249.1) if start == DEPOT else (249.1, 1649.1)
                y = 47.035 if truck else 47.03
                if truck:
                    seconds, meters = (230, 1800) if start == DEPOT else (190, 1200)
                routes.append(route([start, (start[0], y), (end[0], y), end], seconds, meters))
            payload = {'code': 'Ok', 'routes': routes}
        else:
            self.send_error(400, 'Expected a directed request with alternatives')
            return
        self.respond(payload)

    def respond(self, payload, status=200):
        encoded = json.dumps(payload).encode()
        self.send_response(status)
        self.send_header('Content-Type', 'application/json')
        self.send_header('Content-Length', str(len(encoded)))
        self.end_headers()
        self.wfile.write(encoded)


@unittest.skipUnless(BASE and os.environ.get('RB_TEST_ROAD_RESTRICTIONS'), 'Use QA with the isolated OSRM polygon fixture')
class PolygonPlanning(unittest.TestCase):
    def setup_delivery(self, point, **delivery_fields):
        owner = Client('dispecer@demo.routebridge.local')
        suffix = unique()
        day = (dt.date(2074, 1, 1) + dt.timedelta(days=int(suffix[:8], 16) % 3500)).isoformat()
        depot = owner.call('/v1/fleet/depots', 'POST', {
            'name': 'Polygon depot ' + suffix[:8], 'address': 'Synthetic', 'lat': DEPOT[1], 'lon': DEPOT[0],
            'loading_seconds': 0,
        })
        fleet = owner.call('/v1/fleet?date=' + day)
        driver = next(item for item in fleet['drivers'] if item['name'] == 'Mihai Rusu')
        vehicle = owner.call('/v1/fleet/vehicles', 'POST', {
            'name': 'Polygon vehicle ' + suffix[:8], 'plate': 'QA-' + suffix[:8], 'capacity_grams': 12000,
            'cost_per_km_minor': 100, 'cost_per_min_minor': 30, 'fixed_cost_minor': 50,
        })
        shift = owner.call('/v1/fleet/shifts', 'POST', {'shift_date': day, 'vehicle_id': vehicle['id'],
                           'driver_id': driver['id'], 'start_time': '08:00', 'end_time': '18:00'})
        connection = owner.call('/v1/connections', 'POST', {'provider': 'API', 'name': 'Polygon ' + suffix})
        source = Client(bearer=connection['api_key'])
        received = source.call('/v1/import-batches', 'POST', batch(row(suffix, day, service_seconds=120, **delivery_fields)),
                               key=unique(), expected=202)
        delivery = source.job(received)['result']['items'][0]['delivery_id']
        owner.call(f'/v1/deliveries/{delivery}/address-confirmations', 'POST', {'lat': point[1], 'lon': point[0]},
                   headers={'If-Match': '1'})
        request = {'date': day, 'depot_id': depot['id'], 'search_budget_seconds': 6}
        edits = [{'vehicle': shift['id'], 'stop_ids': [delivery]}]
        return owner, request, edits

    def test_auto_manual_edit_and_publish_use_the_same_permitted_detour(self):
        owner, request, edits = self.setup_delivery(STOP)

        def verify(result):
            route = result['routes'][0]
            self.assertEqual(route['distance_meters'], 3900)
            self.assertEqual(route['duration_seconds'], 680)
            self.assertEqual(route['cost_scaled'], 2_340_000)
            self.assertEqual(result['operating_cost_scaled'], route['cost_scaled'])
            self.assertGreaterEqual(result['routing_validation_ms'], 0)
            coordinates = route['geometry']['coordinates']
            self.assertEqual(coordinates[0], coordinates[-1])
            self.assertEqual(max(point[1] for point in coordinates), 47.03)
            return route

        auto = owner.job(owner.call('/v1/planning-jobs', 'POST', request, key=unique(), expected=202))
        self.assertNotEqual(auto['result']['solver_version'], 'manual-1')
        verify(auto['result'])
        timings = auto['result']['proposal_timings']
        self.assertGreaterEqual(timings['validation_ms'], auto['result']['routing_validation_ms'])
        self.assertGreaterEqual(timings['geometry_ms'], 0)
        self.assertEqual(timings['matrix_cache_hits'] + timings['matrix_cache_misses'], 1)
        manual = owner.job(owner.call('/v1/planning-jobs', 'POST', {**request, 'manual_routes': edits},
                                     key=unique(), expected=202))
        self.assertEqual(manual['result']['solver_version'], 'manual-1')
        verify(manual['result'])
        self.assertEqual(manual['result']['proposal_timings']['matrix_cache_hits'], 1)
        self.assertEqual(manual['result']['proposal_timings']['matrix_cache_misses'], 0)
        path = f"/v1/plans/{auto['id']}"
        updated = owner.call(path + '/draft', 'PUT', {'routes': edits}, headers={'If-Match': str(auto['draft_revision'])})
        route = verify(updated['result'])
        self.assertEqual(updated['result']['proposal_timings'], timings)
        self.assertEqual(updated['proposal_ms'], auto['proposal_ms'])
        owner.call(path + '/publish', 'POST', {'draft_revision': updated['draft_revision']}, key=unique())
        courier = Client('curier1@demo.routebridge.local')
        published = courier.call('/v1/driver/routes?date=' + request['date'])['items'][0]
        self.assertEqual(published['geometry'], route['geometry'])

    def test_blocks_publication_if_every_offered_route_crosses_the_exclusion(self):
        owner, request, _ = self.setup_delivery(BLOCKED_STOP)
        accepted = owner.call('/v1/planning-jobs', 'POST', request, key=unique(), expected=202)
        with self.assertRaises(AssertionError) as failed:
            owner.job(accepted)
        self.assertEqual(failed.exception.args[0]['error_code'], 'ROAD_RESTRICTIONS_NO_SOLUTION')
        owner.call(f"/v1/plans/{accepted['job_id']}/publish", 'POST', {'draft_revision': 1}, key=unique(), expected=409)

    def test_manual_plan_uses_detour_time_when_checking_the_delivery_window(self):
        owner, request, edits = self.setup_delivery(STOP, window={'start': '08:00', 'end': '08:04'})
        accepted = owner.call('/v1/planning-jobs', 'POST', {**request, 'manual_routes': edits}, key=unique(), expected=202)
        with self.assertRaises(AssertionError) as failed:
            owner.job(accepted)
        self.assertEqual(failed.exception.args[0]['error_code'], 'PLAN_CONSTRAINT_VIOLATION')
        owner.call(f"/v1/plans/{accepted['job_id']}/publish", 'POST', {'draft_revision': 1}, key=unique(), expected=409)

    @unittest.skipUnless(os.environ.get('RB_TEST_MIXED_ROUTING'), 'Configure the second OSRM dataset')
    def test_mixed_profiles_keep_access_cost_and_geometry_through_publication(self):
        owner = Client('dispecer@demo.routebridge.local')
        suffix = unique()[:8]
        day = (dt.date(2084, 1, 1) + dt.timedelta(days=int(suffix, 16) % 3500)).isoformat()
        fleet = owner.call('/v1/fleet?date=' + day)
        self.assertEqual(fleet['routing_profiles'], ['default', 'truck'])
        depot = owner.call('/v1/fleet/depots', 'POST', {
            'name': 'Mixed depot ' + suffix, 'address': 'Synthetic', 'lat': DEPOT[1], 'lon': DEPOT[0], 'loading_seconds': 0,
        })
        shifts, vehicles = {}, {}
        for profile, driver_name in [('default', 'Mihai Rusu'), ('truck', 'Irina Munteanu')]:
            driver = next(item for item in fleet['drivers'] if item['name'] == driver_name)
            body = {'name': f'{profile} {suffix}', 'plate': f'{profile}-{suffix}', 'routing_profile': profile,
                    'capacity_grams': 5000, 'cost_per_km_minor': 100, 'cost_per_min_minor': 30, 'fixed_cost_minor': 50}
            if profile == 'truck':
                owner.call('/v1/fleet/vehicles', 'POST', {**body, 'routing_profile': 'unspecified'}, expected=400)
            vehicles[profile] = owner.call('/v1/fleet/vehicles', 'POST', body)['id']
            shifts[profile] = owner.call('/v1/fleet/shifts', 'POST', {
                'shift_date': day, 'vehicle_id': vehicles[profile], 'driver_id': driver['id'],
                'start_time': '08:00', 'end_time': '18:00',
            })['id']
        connection = owner.call('/v1/connections', 'POST', {'provider': 'API', 'name': 'Mixed routing ' + suffix})
        source = Client(bearer=connection['api_key'])
        deliveries = {}
        for profile, point in [('default', STOP), ('truck', TRUCK_STOP)]:
            accepted = source.call('/v1/import-batches', 'POST', batch(row(f'{profile}-{suffix}', day, service_seconds=120)),
                                   key=unique(), expected=202)
            delivery = source.job(accepted)['result']['items'][0]['delivery_id']
            owner.call(f'/v1/deliveries/{delivery}/address-confirmations', 'POST', {'lat': point[1], 'lon': point[0]},
                       headers={'If-Match': '1'})
            deliveries[profile] = delivery
        request = {'date': day, 'depot_id': depot['id'], 'search_budget_seconds': 6}
        selections = [{'vehicle': shifts[profile], 'stop_ids': [deliveries[profile]]} for profile in shifts]

        def verify(result):
            self.assertTrue(result['matrix_version'].startswith('fleet-'))
            routes = {route['vehicle']: route for route in result['routes']}
            for profile, meters, seconds, max_lat in [('default', 3900, 680, 47.03), ('truck', 3000, 540, 47.035)]:
                route = routes[shifts[profile]]
                self.assertEqual([stop['id'] for stop in route['stops']], [deliveries[profile]])
                self.assertEqual((route['distance_meters'], route['duration_seconds']), (meters, seconds))
                self.assertEqual(route['cost_scaled'], meters * 300 + seconds * 1500 + 50 * 3000)
                self.assertEqual(max(point[1] for point in route['geometry']['coordinates']), max_lat)

        auto = owner.job(owner.call('/v1/planning-jobs', 'POST', request, key=unique(), expected=202))
        verify(auto['result'])
        plan = f"/v1/plans/{auto['id']}"
        swapped = [{**entry, 'stop_ids': selections[1-index]['stop_ids']} for index, entry in enumerate(selections)]
        invalid = owner.call(plan + '/draft', 'PUT', {'routes': swapped}, headers={'If-Match': '1'}, expected=409)
        self.assertEqual(invalid['code'], 'NO_ROAD_LINK')
        edited = owner.call(plan + '/draft', 'PUT', {'routes': selections}, headers={'If-Match': '1'})
        verify(edited['result'])

        vehicle = f"/v1/fleet/vehicles/{vehicles['default']}/routing-profile"
        owner.call(vehicle, 'PATCH', {'routing_profile': 'truck'}, headers={'If-Match': '1'})
        self.assertTrue(owner.call(f"/v1/planning-jobs/{auto['id']}")['changes']['fleet_changed'])
        stale = owner.call(plan + '/publish', 'POST', {'draft_revision': edited['draft_revision']}, key=unique(), expected=409)
        self.assertEqual(stale['code'], 'PLAN_STALE')
        owner.call(vehicle, 'PATCH', {'routing_profile': 'default'}, headers={'If-Match': '1'}, expected=412)
        owner.call(vehicle, 'PATCH', {'routing_profile': 'default'}, headers={'If-Match': '2'})

        manual = owner.job(owner.call('/v1/planning-jobs', 'POST', {**request, 'manual_routes': selections}, key=unique(), expected=202))
        verify(manual['result'])
        self.assertEqual(manual['result']['proposal_timings']['matrix_cache_hits'], 2)
        self.assertEqual(manual['result']['proposal_timings']['matrix_cache_misses'], 0)
        owner.call(f"/v1/plans/{manual['id']}/publish", 'POST', {'draft_revision': manual['draft_revision']}, key=unique())
        published = owner.call('/v1/dispatch/routes?date=' + day)['items']
        self.assertEqual({route['estimate']['routing_profile'] for route in published}, {'default', 'truck'})
        self.assertEqual(len({route['estimate']['routing_dataset_version'] for route in published}), 2)
        for route in published:
            profile = route['estimate']['routing_profile']
            planned = next(item for item in manual['result']['routes'] if item['vehicle'] == shifts[profile])
            self.assertEqual(route['geometry'], planned['geometry'])
        owner.call(vehicle, 'PATCH', {'routing_profile': 'truck'}, headers={'If-Match': '3'}, expected=409)


if __name__ == '__main__':
    if len(sys.argv) in (3, 4) and sys.argv[1] == 'serve':
        host = sys.argv[3] if len(sys.argv) == 4 else '127.0.0.1'
        ThreadingHTTPServer((host, int(sys.argv[2])), OsrmFixture).serve_forever()
    else:
        unittest.main()
