"""Exercise manual routes, document capture and receipts on an isolated demo."""

import datetime as dt
import os
from urllib.parse import urlencode
import unittest

from test_pilot import BASE, Client, batch, object_id, row, signature_png, unique


@unittest.skipUnless(BASE, 'Set RB_TEST_BASE to an isolated RouteBridge demo')
class DeliveryWorkflow(unittest.TestCase):
    def test_manual_route_keeps_order_and_proofs_stay_with_the_assigned_courier(self):
        owner = Client('dispecer@demo.routebridge.local')
        driver = Client('curier1@demo.routebridge.local')
        other_driver = Client('curier2@demo.routebridge.local')
        token = unique()
        day = (dt.date(2065, 1, 1) + dt.timedelta(days=int(token[:6], 16) % 3650)).isoformat()
        connection = owner.call('/v1/connections', 'POST', {'provider': 'API', 'name': 'Delivery workflow ' + token})
        producer = Client(bearer=connection['api_key'])
        samples = [row(token + '-' + label, day, weight_grams=grams,
                       window={'start': '11:00', 'end': '16:00'})
                   for label, grams in [('a', 15000), ('b', 30000), ('c', 31000), ('unknown', None)]]
        imported = producer.job(producer.call('/v1/import-batches', 'POST', batch(*samples), key=unique(), expected=202))
        ids = [item['delivery_id'] for item in imported['result']['items']]
        points = [(47.0225, 28.8379), (47.0285, 28.8253), (47.0380, 28.8247)]
        for delivery, (lat, lon) in zip(ids[:3], points):
            owner.call(f'/v1/deliveries/{delivery}/address-confirmations', 'POST',
                       {'lat': lat, 'lon': lon}, headers={'If-Match': '1'})
        for size, expected in [('small', ids[:2]), ('large', ids[2:3]), ('unknown', ids[3:])]:
            query = urlencode({'date': day, 'size': size, 'size_threshold_grams': 30000})
            self.assertEqual({item['id'] for item in owner.call('/v1/deliveries?' + query)['items']}, set(expected))
        self.assertEqual(owner.call(f'/v1/deliveries?date={day}&size=large&size_threshold_grams=0', expected=400)['code'],
                         'INVALID_FILTER')

        fleet = owner.call(f'/v1/fleet?date={day}')
        shifts = []
        for index, driver_name in enumerate(('Mihai Rusu', 'Irina Munteanu')):
            courier = next(person for person in fleet['drivers'] if person['name'] == driver_name)
            shift = owner.call('/v1/fleet/shifts', 'POST', {'shift_date': day, 'vehicle_id': fleet['vehicles'][index]['id'],
                               'driver_id': courier['id'], 'start_time': '08:00', 'end_time': '18:00'})
            shifts.append(shift['id'])
        plan_request = {'date': day, 'depot_id': fleet['depots'][0]['id']}
        manual_routes = [{'vehicle': shifts[0], 'stop_ids': [ids[1], ids[0]]},
                         {'vehicle': shifts[1], 'stop_ids': ids[2:3]}]
        self.assertEqual(owner.call('/v1/planning-jobs', 'POST', {**plan_request, 'manual_routes': manual_routes[:1]},
                                   key=unique(), expected=400)['code'], 'MANUAL_REQUIRED_STOPS_UNASSIGNED')
        duplicate = [manual_routes[0], {'vehicle': shifts[1], 'stop_ids': [ids[1], ids[2]]}]
        self.assertEqual(owner.call('/v1/planning-jobs', 'POST', {**plan_request, 'manual_routes': duplicate},
                                   key=unique(), expected=400)['code'], 'INVALID_DRAFT_STOP')
        driver.call('/v1/planning-jobs', 'POST', {**plan_request, 'manual_routes': manual_routes}, key=unique(), expected=403)
        proposal = owner.job(owner.call('/v1/planning-jobs', 'POST', {**plan_request, 'manual_routes': manual_routes},
                                        key=unique(), expected=202))
        self.assertEqual(proposal['result']['solver_version'], 'manual-1')
        first = next(route for route in proposal['result']['routes'] if route['vehicle'] == shifts[0])
        self.assertEqual([visit['id'] for visit in first['stops']], [ids[1], ids[0]])
        self.assertGreater(first['start'], 8 * 3600)
        self.assertTrue(first['geometry']['coordinates'])
        owner.call(f"/v1/plans/{proposal['id']}/publish", 'POST', {'draft_revision': proposal['draft_revision']}, key=unique())
        mine = driver.call(f'/v1/driver/routes?date={day}')['items']
        theirs = other_driver.call(f'/v1/driver/routes?date={day}')['items']
        self.assertEqual((len(mine), len(theirs)), (1, 1))
        self.assertNotEqual(mine[0]['id'], theirs[0]['id'])
        self.assertEqual([stop['delivery_id'] for stop in mine[0]['stops']], [ids[1], ids[0]])
        route = mine[0]
        stop = route['stops'][0]
        attempt = object_id()
        upload_path = '/v1/proofs/upload-intents'
        png = signature_png(True)
        sample = {'kind': 'DOCUMENT', 'media_type': 'image/png', 'size_bytes': len(png)}
        loading = {**sample, 'loading_route_id': route['id'], 'proof_id': object_id()}
        driver.call(upload_path, 'POST', loading, expected=404)
        device = object_id()
        stamp = dt.datetime.now(dt.timezone.utc).isoformat()
        context = {'route_id': route['id'], 'route_version': route['version'], 'occurred_at': stamp}
        at_stop = {'stop_id': stop['id'], 'delivery_id': stop['delivery_id']}
        events = [{'event_id': object_id(), 'sequence': seq, **context, 'type': kind}
                  for seq, kind in enumerate(('ACCEPTED', 'LOADED', 'SERVICE_STARTED', 'DELIVERED'), 1)]
        events[2].update(at_stop)
        events[3].update(at_stop, attempt_id=attempt)
        applied = driver.call('/v1/driver/event-batches', 'POST', {'device_id': device, 'events': events}, key=unique())
        self.assertEqual([item['status'] for item in applied['items']], ['ACCEPTED'] * 4)

        def attach(metadata):
            intent = driver.call(upload_path, 'POST', metadata, expected=201)
            self.assertEqual(driver.call(upload_path, 'POST', metadata, expected=201), intent)
            driver.call(intent['upload_url'], 'PUT', png, headers={'Content-Type': 'image/png'}, expected=204)
            other_driver.call(intent['upload_url'], expected=404)
            self.assertEqual(owner.call(intent['upload_url'], raw=True), png)
            return intent

        attach(loading)
        self.assertEqual(owner.call('/v1/proofs?loading_route_id=' + route['id'])['items'][0]['kind'], 'DOCUMENT')
        other_driver.call('/v1/proofs?loading_route_id=' + route['id'], expected=404)
        other_driver.call(upload_path, 'POST', {**loading, 'proof_id': object_id()}, expected=404)
        attach({**sample, 'attempt_id': attempt, 'proof_id': object_id()})
        receipt = {**sample, 'kind': 'RECEIPT', 'attempt_id': attempt, 'proof_id': object_id(),
                   'signer_first_name': 'Ana-Maria', 'signer_last_name': 'Țurcanu'}
        incomplete = receipt.copy()
        incomplete.pop('signer_last_name')
        driver.call(upload_path, 'POST', incomplete, expected=400)
        proof = attach(receipt)
        self.assertEqual(driver.call(upload_path, 'POST', {**receipt, 'signer_last_name': 'Alt nume'}, expected=409)['code'],
                         'PROOF_ID_REUSED')
        proofs = owner.call('/v1/proofs?attempt_id=' + attempt)['items']
        self.assertEqual({item['kind'] for item in proofs}, {'DOCUMENT', 'RECEIPT'})
        recorded = next(item for item in proofs if item['id'] == proof['proof_id'])
        self.assertEqual((recorded['signer_first_name'], recorded['signer_last_name']), ('Ana-Maria', 'Țurcanu'))
        if os.environ.get('RB_SECOND_OWNER'):
            outsider = Client(os.environ['RB_SECOND_OWNER'], os.environ['RB_SECOND_PASSWORD'])
            outsider.call(proof['upload_url'], expected=404)
            outsider.call('/v1/proofs?loading_route_id=' + route['id'], expected=404)
        history = owner.call(f"/v1/deliveries/{stop['delivery_id']}/history")['items']
        entries = {entry['kind']: entry for entry in history}
        self.assertEqual(entries['DELIVERY_LOADED']['actor'], 'Mihai Rusu')
        self.assertEqual(entries['DELIVERY_SERVICE_STARTED']['event_id'], events[2]['event_id'])
        self.assertEqual(entries['DELIVERY_ATTEMPT']['details']['outcome'], 'delivered')
        export = owner.call('/v1/company/data/export', 'POST', {'from': day, 'through': day})
        self.assertEqual({item['kind'] for item in export['proofs']}, {'DOCUMENT', 'RECEIPT'})
        self.assertEqual(sum(item.get('loading_route_id') == route['id'] for item in export['proofs']), 1)
