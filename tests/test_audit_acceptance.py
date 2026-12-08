"""Regressions for the desired behavior identified in the RouteBridge audit."""
import datetime as dt
import hashlib
import json
import os
import subprocess
import time
import unittest
from types import SimpleNamespace
from unittest.mock import patch
from urllib.parse import urlencode

from infra.backup import replay_proof_erasures
from test_pilot import BASE, Client, batch, row, unique


@unittest.skipUnless(BASE, 'Set RB_TEST_BASE to an isolated seeded deployment')
class SourceIdentity(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.owner = Client('dispecer@demo.routebridge.local')
        cls.day = (dt.date(2076, 1, 1) + dt.timedelta(days=int(unique()[:6], 16) % 3650)).isoformat()

    def test_rotation_keeps_pending_import_and_revocation_is_explicit(self):
        connection = self.owner.call('/v1/connections', 'POST', {'provider': 'API', 'name': 'rotation ' + unique()})
        credentials = f"/v1/connections/{connection['id']}/api-credentials"
        producer = Client(bearer=connection['api_key'])
        payload = batch(row('0000-' + unique(), self.day))
        key = unique()
        first = producer.call('/v1/import-batches', 'POST', payload, key=key, expected=202)
        changed = self.owner.call(credentials + '/rotate', 'POST', {'grace_minutes': 30})
        self.assertEqual(changed['id'], connection['id'])
        self.assertEqual(changed['generation'], 2)
        updated = Client(bearer=changed['api_key'])
        self.assertEqual(updated.call('/v1/import-batches', 'POST', payload, key=key, expected=202), first)
        first_delivery = producer.job(first)['result']['items'][0]['delivery_id']
        changed_delivery = updated.job(updated.call('/v1/import-batches', 'POST', payload, key=unique(), expected=202))
        self.assertEqual(changed_delivery['result']['items'][0]['result'], 'unchanged')
        self.assertEqual(changed_delivery['result']['items'][0]['delivery_id'], first_delivery)
        lookup = self.owner.call(credentials)['items']
        self.assertEqual([(item['generation'], item['active']) for item in lookup], [(2, True), (1, True)])
        self.assertFalse(any('key_hash' in item or 'api_key' in item for item in lookup))
        self.owner.call(credentials + '/1', 'DELETE', expected=204)
        self.owner.call(credentials + '/1', 'DELETE', expected=204)
        producer.call(first['status_url'], expected=403)
        self.assertEqual(updated.job(first)['result']['items'][0]['delivery_id'], first_delivery)
        third = self.owner.call(credentials + '/rotate', 'POST', {'grace_minutes': 0})
        updated.call(first['status_url'], expected=403)
        self.assertEqual(Client(bearer=third['api_key']).job(first)['result']['items'][0]['delivery_id'], first_delivery)

    def test_same_origin_named_sources_keep_identical_external_ids_distinct(self):
        suffix = unique()[:10]
        origin = 'https://orders.example'
        sources = [self.owner.call('/v1/connections', 'POST', {
            'provider': 'FILE', 'name': key, 'source_instance_key': key, 'source_origin': origin,
        }) for key in ('book-a-' + suffix, 'book-b-' + suffix)]
        order = '000042-' + suffix
        boundary = 'routebridge-' + suffix
        rows = f'source_record_id,Destinatie,delivery_date,Kg\r\n{order},Adresa sintetică,{self.day},5\r\n'.encode()
        form = (f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="jobs.csv"\r\n\r\n'.encode()
                + rows + f'\r\n--{boundary}--\r\n'.encode())
        headers = {'Content-Type': 'multipart/form-data; boundary=' + boundary}

        def submit(source, using_origin=None):
            params = {'source_instance_id': source['id'], 'mapping': json.dumps({'address': 'Destinatie', 'weight_kg': 'Kg'})}
            if using_origin:
                params['extension_origin'] = using_origin
            accepted = self.owner.call('/v1/file-imports?' + urlencode(params), 'POST', form, headers=headers,
                                       key=unique(), expected=202)
            return self.owner.job(accepted)['result']['items'][0]

        different = [submit(source, origin) for source in sources]
        self.assertNotEqual(different[0]['delivery_id'], different[1]['delivery_id'])
        detail = self.owner.call(f"/v1/deliveries/{different[0]['delivery_id']}/detail")
        fields = detail['commercial']['provenance']['fields']
        self.assertEqual(fields['/address/raw_text'], {'origin': 'COLUMN', 'reference': 'Destinatie'})
        self.assertEqual(fields['/weight_grams'], {'origin': 'COLUMN', 'reference': 'Kg', 'unit': 'kg', 'multiplier': 1000})
        self.assertEqual(submit(sources[0])['result'], 'unchanged')
        self.assertEqual(submit(sources[1], origin)['result'], 'unchanged')
        params = urlencode({'source_instance_id': sources[0]['id'], 'extension_origin': 'https://other.example'})
        self.assertEqual(self.owner.call('/v1/file-imports/preview?' + params, 'POST', form, headers=headers,
                                         expected=400)['code'], 'SOURCE_ORIGIN_MISMATCH')
        if os.environ.get('RB_SECOND_OWNER'):
            other = Client(os.environ['RB_SECOND_OWNER'], os.environ['RB_SECOND_PASSWORD'])
            other.call('/v1/file-imports/preview?source_instance_id=' + sources[0]['id'], 'POST', form,
                       headers=headers, expected=404)


@unittest.skipUnless(BASE, 'Set RB_TEST_BASE to an isolated seeded deployment')
class UniversalHttpSource(unittest.TestCase):
    def test_qualification_is_scoped_to_reviewed_mapping_and_actor(self):
        owner = Client('dispecer@demo.routebridge.local')
        instance = 'qualification-' + unique()
        source = owner.call('/v1/connections', 'POST', {'provider': 'API', 'name': instance,
            'source_instance_key': instance, 'adapter_profile': 'generic-json-http-v1'})
        base = f"/v1/connections/{source['id']}"
        profile_path, qualification_path = base + '/profile', base + '/qualification'

        def record(profile, result, expected=200):
            command = {'revision': profile['qualification_revision'], 'qualification': result}
            if result != 'unqualified':
                command['evidence_sha256'] = hashlib.sha256(b'synthetic qualification evidence').hexdigest()
            return owner.call(qualification_path, 'PUT', command, expected=expected)

        original = owner.call(profile_path)
        self.assertEqual(original['qualification_blocker'], 'SOURCE_QUALIFICATION_MAPPING_REQUIRED')
        self.assertEqual(record(original, 'fixture_verified', 409)['code'], 'SOURCE_QUALIFICATION_MAPPING_REQUIRED')
        mapping = {'fields': {'source_record_id': '/id', 'source_revision': '/version', 'source_updated_at': '/updated',
                              'delivery_date': '/date', 'address': '/address'}}
        owner.call(base + '/http-mapping', 'PUT', {'mapping': mapping}, headers={'If-Match': '0'})
        active = owner.call(profile_path)
        self.assertEqual(active['mapping_version'], 1)
        self.assertIsNone(active['qualification_blocker'])
        self.assertEqual(record(active, 'qualified', 409)['code'], 'SOURCE_QUALIFICATION_DEMO_ONLY')
        self.assertEqual(record(original, 'fixture_verified', 409)['code'], 'SOURCE_QUALIFICATION_CHANGED')

        dispatcher_email = instance + '@routebridge.local'
        dispatcher_password = 'Qa!' + unique()
        owner.call('/v1/members', 'POST', {'role': 'DISPATCHER', 'name': instance,
            'email': dispatcher_email, 'password': dispatcher_password})
        dispatcher = Client(dispatcher_email, dispatcher_password)
        denied = {'revision': active['qualification_revision'], 'qualification': 'unqualified'}
        self.assertEqual(dispatcher.call(profile_path)['qualification'], 'unqualified')
        dispatcher.call(qualification_path, 'PUT', denied, expected=403)
        if os.environ.get('RB_SECOND_OWNER'):
            other = Client(os.environ['RB_SECOND_OWNER'], os.environ['RB_SECOND_PASSWORD'])
            other.call(profile_path, expected=404)
            other.call(qualification_path, 'PUT', denied, expected=404)
            if not other.call('/v1/session')['demo']:
                independent = other.call('/v1/connections', 'POST', {'provider': 'API', 'name': instance})
                other_base = f"/v1/connections/{independent['id']}"
                other_profile = other.call(other_base + '/profile')
                attestation = {'revision': other_profile['qualification_revision'], 'qualification': 'qualified',
                    'evidence_sha256': hashlib.sha256(b'non-demo attestation fixture').hexdigest()}
                live = other.call(other_base + '/qualification', 'PUT', attestation)
                self.assertEqual(live['qualification'], 'qualified')
                downgrade = other.call(other_base + '/qualification', 'PUT',
                    {**attestation, 'qualification': 'fixture_verified'}, expected=409)
                self.assertEqual(downgrade['code'], 'SOURCE_QUALIFICATION_ALREADY_LIVE')

        recorded = record(active, 'fixture_verified')
        self.assertEqual(recorded['qualification'], 'fixture_verified')
        self.assertEqual(recorded['qualification_evidence_sha256'], hashlib.sha256(b'synthetic qualification evidence').hexdigest())
        self.assertEqual(record(active, 'fixture_verified')['qualification_recorded_at'], recorded['qualification_recorded_at'])
        self.assertEqual(dispatcher.call(profile_path)['qualification'], 'fixture_verified')
        listed = next(item for item in owner.call('/v1/connections')['items'] if item['id'] == source['id'])
        self.assertEqual(listed['qualification'], 'fixture_verified')
        revoked = record(active, 'unqualified')
        self.assertEqual(revoked['qualification'], 'unqualified')
        self.assertIsNone(revoked['qualification_recorded_at'])
        record(active, 'fixture_verified')
        updated = {**mapping, 'fields': {**mapping['fields'], 'address': '/new_address'}}
        owner.call(base + '/http-mapping', 'PUT', {'mapping': updated}, headers={'If-Match': '1'})
        newer = owner.call(profile_path)
        self.assertEqual((newer['qualification'], newer['mapping_version']), ('unqualified', 2))
        self.assertIsNone(newer['qualification_evidence_sha256'])
        self.assertEqual(record(active, 'fixture_verified', 409)['code'], 'SOURCE_QUALIFICATION_CHANGED')

    def test_structured_address_dimensions_and_versioned_measurements(self):
        owner = Client('dispecer@demo.routebridge.local')
        instance = 'measurements-' + unique()
        day = (dt.date(2075, 1, 1) + dt.timedelta(days=int(instance[-8:], 16) % 3650)).isoformat()
        connection = owner.call('/v1/connections', 'POST', {'provider': 'API', 'name': instance,
            'source_instance_key': instance, 'adapter_profile': 'generic-json-http-v1'})
        producer = Client(bearer=connection['api_key'])
        path = f'/v1/connections/{connection["id"]}/http-mapping'
        axes = {'length_mm': '/package/length_cm', 'width_mm': '/package/width_cm', 'height_mm': '/package/height_cm'}
        line_axes = {field: pointer.removeprefix('/package') for field, pointer in axes.items()}
        mapping = {
            'fields': {'source_record_id': '/id', 'source_revision': '/revision', 'source_updated_at': '/changed',
                       'delivery_date': '/day', 'locality': '/address/locality', 'street': '/address/street',
                       'district': '/address/district', 'house_number': '/address/house', 'weight_grams': '/package/weight_kg', **axes},
            'multipliers': {**dict.fromkeys(axes, 10), 'weight_grams': 1000}, 'item_path': '/lines',
            'item_fields': {'line_id': '/id', 'name': '/name', 'quantity': '/amount', 'unit': '/unit',
                            'weight_grams': '/weight_kg', **line_axes},
            'item_multipliers': {**dict.fromkeys(axes, 10), 'weight_grams': 1000},
        }
        record = {'id': '000042', 'revision': 1, 'day': day, 'changed': '2026-12-06T09:00:00+02:00',
                  'address': {'locality': 'Stăuceni', 'district': 'Chișinău', 'street': 'str. Exemplu', 'house': '24B'},
                  'package': {'length_cm': '125.5', 'width_cm': 14, 'height_cm': 9, 'weight_kg': '1.250'},
                  'lines': [{'id': '01', 'name': 'Profil', 'amount': '1.25', 'unit': 'm', 'weight_kg': '0.765',
                             'length_cm': '14.2', 'width_cm': 4, 'height_cm': 1}]}
        unknown = {**record, 'id': '000043', 'package': None, 'lines': []}
        incomplete = {**record, 'id': '000044', 'package': {**record['package'], 'height_cm': None}}
        imprecise = {**record, 'id': '000045', 'lines': [{**record['lines'][0], 'length_cm': '14.25'}]}
        samples = owner.call(path + '/preview', 'POST', {'mapping': mapping,
                             'records': [record, unknown, incomplete, imprecise]})['samples']
        self.assertEqual(samples[0]['record']['address']['raw_text'], 'str. Exemplu 24B, Stăuceni, Chișinău')
        self.assertEqual(samples[0]['field_provenance']['/address/raw_text'], {'origin': 'GENERATED', 'reference': '/address'})
        self.assertEqual(samples[0]['field_provenance']['/dimensions_mm/length']['reference'], '/package/length_cm')
        self.assertEqual(samples[0]['field_provenance']['/items/*/dimensions_mm/length'],
                         {'origin': 'JSON_POINTER', 'reference': '/lines/*/length_cm', 'multiplier': 10})
        self.assertNotIn('dimensions_mm', samples[1]['record'])
        self.assertEqual(samples[2]['issues'], ['INVALID_HEIGHT'])
        self.assertEqual(samples[3]['issues'], ['INVALID_MAPPED_NUMBER'])
        self.assertEqual([sample['record']['_row'] for sample in samples], [1, 2, 3, 4])

        bad_fields = {field: pointer for field, pointer in mapping['fields'].items() if field != 'height_mm'}
        rejected = owner.call(path, 'PUT', {'mapping': {**mapping, 'fields': bad_fields}},
                              headers={'If-Match': '0'}, expected=400)
        self.assertEqual(rejected['code'], 'REQUIRED_MAPPING')
        self.assertEqual(owner.call(path, 'PUT', {'mapping': mapping}, headers={'If-Match': '0'})['version'], 1)

        def submit(*orders):
            payload = {'schema_version': 'mapped-1', 'mapping_version': 1, 'records': orders}
            job = producer.call('/v1/import-batches', 'POST', payload, key=unique(), expected=202)
            return producer.job(job)['result']['items']

        stored, unmeasured, bad, invalid = submit(record, unknown, incomplete, imprecise)
        self.assertEqual([item['result'] for item in (stored, unmeasured, bad, invalid)], ['created', 'created', 'rejected', 'rejected'])
        delivery_id = stored['delivery_id']
        detail = f'/v1/deliveries/{delivery_id}/detail'
        commercial = owner.call(detail)['commercial']
        self.assertEqual(commercial['dimensions_mm'], {'length': 1255, 'width': 140, 'height': 90})
        self.assertEqual((commercial['external_id'], commercial['items'][0]['quantity']), ('000042', '1.25'))
        self.assertEqual(commercial['items'][0]['weight_grams'], 765)
        self.assertEqual(commercial['items'][0]['dimensions_mm'], {'length': 142, 'width': 40, 'height': 10})
        self.assertEqual(commercial['provenance']['fields'], samples[0]['field_provenance'])
        endpoint = f'/v1/deliveries?date={day}&source_id={connection["id"]}'
        self.assertEqual([item['id'] for item in owner.call(endpoint + '&size=small&bulk=oversized')['items']], [delivery_id])
        self.assertEqual([item['id'] for item in owner.call(endpoint + '&size=unknown&bulk=unknown')['items']], [unmeasured['delivery_id']])

        changed = {**record, 'package': {**record['package'], 'length_cm': '119.0'}}
        self.assertEqual(submit(changed)[0]['code'], 'SOURCE_VERSION_CONFLICT')
        item, = submit({**changed, 'revision': 2, 'changed': '2026-12-06T10:00:00+02:00'})
        self.assertEqual((item['delivery_id'], item['result']), (delivery_id, 'updated'))
        self.assertEqual(submit(record)[0]['code'], 'STALE_SOURCE_REVISION')
        self.assertEqual(owner.call(detail)['commercial']['dimensions_mm']['length'], 1190)

    def test_versioned_mapping_import_and_source_isolation(self):
        owner = Client('dispecer@demo.routebridge.local')
        driver = Client('curier1@demo.routebridge.local')
        suffix = unique()
        day = (dt.date(2075, 1, 1) + dt.timedelta(days=int(suffix[:8], 16) % 3650)).isoformat()

        def create_source(alias):
            return owner.call('/v1/connections', 'POST', {
                'provider': 'API', 'name': alias, 'source_instance_key': alias,
                'adapter_profile': 'generic-json-http-v1',
            })

        source = create_source('http-a-' + suffix)
        producer = Client(bearer=source['api_key'])
        other = Client(bearer=create_source('http-b-' + suffix)['api_key'])
        connection_path = f"/v1/connections/{source['id']}"
        path = connection_path + '/http-mapping'
        self.assertEqual(owner.call(path), {'version': 0})
        profile = owner.call(connection_path + '/profile')
        self.assertEqual(profile['source_instance_key'], 'http-a-' + suffix)
        self.assertIsNone(profile['last_success_at'])
        self.assertEqual(profile['capabilities']['discover_schema'], 'unavailable')
        driver.call(path, expected=403)
        if os.environ.get('RB_SECOND_OWNER'):
            Client(os.environ['RB_SECOND_OWNER'], os.environ['RB_SECOND_PASSWORD']).call(path, expected=404)

        mapping = {
            'fields': {'source_record_id': '/document/id', 'source_revision': '/document/revision',
                       'source_updated_at': '/document/updated_at', 'delivery_date': '/document/delivery_date',
                       'address': '/customer/address', 'weight_grams': '/shipment/weight_kg',
                       'cod_minor': '/shipment/cash', 'operation': '/document/action'},
            'operations': {'Open': 'upsert', 'Removed': 'cancel'},
            'multipliers': {'weight_grams': 1000, 'cod_minor': 100},
            'item_path': '/lines',
            'item_fields': {'line_id': '/id', 'name': '/name', 'quantity': '/ordered',
                            'allocated_quantity': '/assigned', 'unit': '/unit'},
        }
        document = {'id': '000042-' + suffix, 'revision': 1, 'updated_at': '2026-12-06T09:00:00Z',
                    'delivery_date': day, 'action': 'Open'}
        order = {'document': document, 'customer': {'address': 'Adresă sintetică Chișinău'},
                 'shipment': {'weight_kg': 1.25, 'cash': '20.50'},
                 'lines': [{'id': '001', 'name': 'Profil', 'ordered': '2.75', 'assigned': '1.25', 'unit': 'm'}]}
        invalid = {**order, 'shipment': {'weight_kg': 'invalid'}}
        preview = owner.call(path + '/preview', 'POST', {'mapping': mapping, 'records': [order, invalid]})['samples']
        self.assertNotEqual(preview[0]['classification'], 'invalid')
        self.assertEqual(preview[0]['record']['weight_grams'], 1250)
        self.assertEqual(preview[0]['record']['cod']['amount_minor'], 2050)
        self.assertEqual(preview[0]['field_provenance']['/cod/amount_minor'],
                         {'origin': 'JSON_POINTER', 'reference': '/shipment/cash', 'multiplier': 100})
        self.assertEqual(preview[0]['field_provenance']['/items/*/allocated_quantity']['reference'], '/lines/*/assigned')
        self.assertEqual(preview[1]['classification'], 'invalid')
        self.assertEqual(owner.call(path), {'version': 0})
        self.assertEqual(owner.call('/v1/deliveries?date=' + day)['items'], [])

        def activate(rules, version, expected=200):
            return owner.call(path, 'PUT', {'mapping': rules}, headers={'If-Match': str(version)}, expected=expected)

        self.assertEqual(activate(mapping, 0)['version'], 1)
        batch_path = '/v1/import-batches'
        payload = {'schema_version': 'mapped-1', 'mapping_version': 1, 'records': [order, invalid]}
        key = unique()
        accepted = producer.call(batch_path, 'POST', payload, key=key, expected=202)
        result = producer.job(accepted)['result']['items']
        self.assertEqual([item['result'] for item in result], ['created', 'rejected'])
        other.call(accepted['status_url'], expected=404)
        profile = owner.call(connection_path + '/profile')
        self.assertIsNotNone(profile['last_success_at'])
        detail_path = f"/v1/deliveries/{result[0]['delivery_id']}/detail"
        commercial = owner.call(detail_path)['commercial']
        self.assertEqual(commercial['items'][0]['allocated_quantity'], '1.25')
        self.assertEqual(commercial['provenance']['mapping_version'], 1)
        self.assertEqual(commercial['provenance']['data_revision'], '1')
        self.assertEqual(commercial['provenance']['fields'], preview[0]['field_provenance'])

        rules_v2 = {**mapping, 'defaults': {'country_code': 'MD'}}
        self.assertEqual(activate(rules_v2, 1)['version'], 2)
        self.assertEqual(activate(mapping, 1, expected=412)['code'], 'VERSION_MISMATCH')
        self.assertEqual(producer.call(batch_path, 'POST', payload, key=unique(), expected=409)['code'],
                         'SOURCE_MAPPING_CHANGED')
        self.assertEqual(producer.call(batch_path, 'POST', payload, key=key, expected=202), accepted)
        producer.call(batch_path, 'POST', {**payload, 'records': [order]}, key=key, expected=409)

        cancelled = {'document': {**document, 'revision': 2, 'updated_at': '2026-12-06T10:00:00Z', 'action': 'Removed'}}
        accepted = producer.call(batch_path, 'POST', {**payload, 'mapping_version': 2, 'records': [cancelled]},
                                 key=unique(), expected=202)
        self.assertEqual(producer.job(accepted)['result']['items'][0]['classification'], 'cancelled')
        cancelled_origin = owner.call(detail_path)['commercial']['provenance']
        self.assertEqual(cancelled_origin['mapping_version'], 2)
        self.assertEqual(cancelled_origin['data_mapping_version'], 1)
        self.assertEqual(cancelled_origin['data_revision'], '1')

        fresh_order = {**order, 'document': {**document, 'id': '000043-' + suffix}}
        accepted = producer.call(batch_path, 'POST', {**payload, 'mapping_version': 2, 'records': [fresh_order]},
                                 key=unique(), expected=202)
        delivery = producer.job(accepted)['result']['items'][0]['delivery_id']
        assert_scoped_projection(self, owner, driver, producer, other, delivery, day, fresh_order['document']['id'])


@unittest.skipUnless(BASE, 'Set RB_TEST_BASE to an isolated seeded deployment')
class ShipmentOperations(unittest.TestCase):
    def test_published_commercial_snapshot_and_scoped_checkpoints(self):
        owner = Client('dispecer@demo.routebridge.local')
        driver = Client('curier1@demo.routebridge.local')
        other = Client('curier2@demo.routebridge.local')
        token = unique()
        day = (dt.date(2090, 1, 1) + dt.timedelta(days=int(token[:8], 16) % 3650)).isoformat()
        connection = owner.call('/v1/connections', 'POST', {'provider': 'API', 'name': 'Commercial ' + token})
        producer = Client(bearer=connection['api_key'])
        external = '00004-' + token
        line = {'line_id': '0001', 'sku': '0034', 'name': 'Profil', 'quantity': '2.75',
                'allocated_quantity': '1.25', 'unit': 'm'}
        accessory = {'line_id': '0002', 'sku': '0018', 'name': 'Accesoriu', 'quantity': '3.125', 'unit': 'kg',
                     'package_count': 2, 'weight_grams': 625, 'volume_cm3': 800,
                     'dimensions_mm': {'length': 200, 'width': 100, 'height': 40}}
        primary = row(external, day, delivery_key='ale-1', order_number='00004',
                      recipient={'name': 'Ion Rusu', 'company': 'Atelier Test', 'phone': '+37322300000'},
                      dimensions_mm={'length': 1250, 'width': 150, 'height': 100}, weight_grams=2000,
                      source_url='https://orders.example/desk/order/00004', items=[line, accessory],
                      _field_provenance={'/recipient/phone': {'origin': 'CRM_FIELD', 'reference': 'forged'}})
        secondary = {**primary, 'delivery_key': 'ale-2', 'items': [{**line, 'allocated_quantity': '1.5'}]}

        def submit(*samples):
            accepted = producer.call('/v1/import-batches', 'POST', {'schema_version': '1.1', 'items': list(samples)},
                                     key=unique(), expected=202)
            return producer.job(accepted)['result']['items']

        processed = submit(primary, secondary)
        ids = [value['delivery_id'] for value in processed]
        self.assertNotEqual(ids[0], ids[1])
        detail_path = f'/v1/deliveries/{ids[0]}/detail'
        lines = owner.call(detail_path)['commercial']['items']
        self.assertEqual([item['line_id'] for item in lines], ['0001', '0002'])
        self.assertEqual(lines[0]['allocated_quantity'], '1.25')
        self.assertEqual(lines[1], {**accessory, 'allocated_quantity': '3.125'})
        self.assertEqual(owner.call(f'/v1/deliveries/{ids[1]}/detail')['commercial']['items'][0]['allocated_quantity'], '1.5')
        self.assertEqual({i['id'] for i in owner.call(f'/v1/deliveries?date={day}&size=small&bulk=oversized')['items']}, set(ids))
        driver.call(detail_path, expected=403)
        for delivery, (lat, lon) in zip(ids, [(47.0225, 28.8379), (47.0285, 28.8253)]):
            owner.call(f'/v1/deliveries/{delivery}/address-confirmations', 'POST', {'lat': lat, 'lon': lon},
                       headers={'If-Match': '1'})
        fleet = owner.call(f'/v1/fleet?date={day}')
        courier = next(person for person in fleet['drivers'] if person['name'] == 'Mihai Rusu')
        shift = owner.call('/v1/fleet/shifts', 'POST', {'shift_date': day, 'vehicle_id': fleet['vehicles'][0]['id'],
                           'driver_id': courier['id'], 'start_time': '08:00', 'end_time': '18:00'})
        plan = owner.job(owner.call('/v1/planning-jobs', 'POST',
                                    {'date': day, 'depot_id': fleet['depots'][0]['id'],
                                     'manual_routes': [{'vehicle': shift['id'], 'stop_ids': ids}]},
                                    key=unique(), expected=202))
        owner.call(f"/v1/plans/{plan['id']}/publish", 'POST', {'draft_revision': plan['draft_revision']}, key=unique())
        route = driver.call(f'/v1/driver/routes?date={day}')['items'][0]
        stop = route['stops'][0]
        self.assertEqual(stop['commercial']['order_number'], '00004')
        self.assertEqual(stop['contact_name'], 'Ion Rusu')
        self.assertNotIn('source_url', stop['commercial'])
        self.assertNotIn('provenance', stop['commercial'])
        self.assertEqual(other.call(f'/v1/driver/routes?date={day}')['items'], [])
        self.assertEqual(stop['stage'], 'allocated')
        from test_pilot import object_id
        device = object_id()
        sequence = 0

        def event(kind, at_stop=False, **extra):
            nonlocal sequence
            sequence += 1
            element = {'event_id': object_id(), 'sequence': sequence, 'route_id': route['id'],
                       'route_version': route['version'], 'occurred_at': dt.datetime.now(dt.timezone.utc).isoformat(),
                       'type': kind, **extra}
            if at_stop:
                element.update(stop_id=stop['id'], delivery_id=ids[0])
            result = driver.call('/v1/driver/event-batches', 'POST',
                                 {'device_id': device, 'events': [element]}, key=unique())
            return result['items'][0]

        def assert_stage(stage, custody):
            view = owner.call(detail_path)
            self.assertEqual((view['stage'], view['custody']), (stage, custody))
            found = owner.call(f'/v1/deliveries?date={day}&stage={stage}')['items']
            self.assertIn(ids[0], [item['id'] for item in found])
            return next(item for item in found if item['id'] == ids[0])

        self.assertEqual(event('EN_ROUTE', True)['status'], 'RECONCILE')
        self.assertEqual(event('ACCEPTED')['status'], 'ACCEPTED')
        assert_stage('accepted', 'warehouse')
        self.assertEqual(event('LOADED')['status'], 'ACCEPTED')
        assert_stage('loaded', 'courier')
        self.assertEqual(event('EN_ROUTE', True)['status'], 'ACCEPTED')
        self.assertEqual(assert_stage('en_route', 'courier')['execution_state'], 'in_progress')
        self.assertEqual(event('SERVICE_STARTED', True)['status'], 'ACCEPTED')
        assert_stage('at_stop', 'courier')
        self.assertEqual(event('EN_ROUTE', True)['code'], 'SERVICE_ALREADY_STARTED')
        history = f'/v1/deliveries/{ids[0]}/history?route_id={route["id"]}'
        driver.call(f'/v1/deliveries/{ids[0]}/history', expected=403)
        other.call(history, expected=404)
        kinds = {item['kind'] for item in driver.call(history)['items']}
        self.assertEqual(kinds, {'DELIVERY_ROUTE_PUBLISHED', 'DELIVERY_ROUTE_ACCEPTED', 'DELIVERY_LOADED',
                                 'DELIVERY_EN_ROUTE', 'DELIVERY_SERVICE_STARTED'})

        newer = {**primary, 'source_revision': 2, 'recipient': {'name': 'Ana Ceban'}, 'phone': '+37322300000',
                 'items': [{**line, 'allocated_quantity': '0.5'}]}
        self.assertEqual(submit(newer)[0]['result'], 'updated')
        oversized = {**primary, 'delivery_key': 'ale-3', 'items': [{**line, 'allocated_quantity': '2.5'}]}
        rejected = producer.call('/v1/import-batches', 'POST', {'schema_version': '1.1', 'items': [oversized]},
                                 key=unique(), expected=202)
        with self.assertRaises(AssertionError) as conflict:
            producer.job(rejected)
        self.assertEqual(conflict.exception.args[0]['error_code'], 'ORDER_ALLOCATION_INCONSISTENT')
        self.assertEqual(len(owner.call(f'/v1/deliveries?date={day}')['items']), 2)
        updated = owner.call(detail_path)
        self.assertEqual(updated['commercial']['recipient']['name'], 'Ana Ceban')
        self.assertEqual([item['line_id'] for item in updated['commercial']['items']], ['0001'])
        self.assertEqual(updated['commercial']['items'][0]['allocated_quantity'], '0.5')
        self.assertEqual(updated['allocation']['commercial_snapshot']['items'][0]['allocated_quantity'], '1.25')
        current_origin = updated['commercial']['provenance']
        published_origin = updated['allocation']['commercial_snapshot']['provenance']
        self.assertEqual(current_origin['data_revision'], '2')
        self.assertEqual(current_origin['fields']['/recipient/phone'], {'origin': 'CANONICAL', 'reference': '/phone'})
        self.assertEqual(published_origin['data_revision'], '1')
        self.assertEqual(published_origin['fields']['/recipient/phone'], {'origin': 'CANONICAL', 'reference': '/recipient/phone'})
        reread = driver.call(f'/v1/driver/routes?date={day}')['items'][0]['stops'][0]
        self.assertEqual(reread['commercial']['recipient']['name'], 'Ion Rusu')
        self.assertEqual(reread['commercial']['items'][0]['allocated_quantity'], '1.25')
        self.assertEqual([item['line_id'] for item in reread['commercial']['items']], ['0001', '0002'])
        self.assertEqual(submit({**newer, 'source_revision': 3, 'items': []})[0]['result'], 'updated')
        self.assertEqual(owner.call(detail_path)['commercial']['items'], [])

    def test_required_confirmation_hash_and_individual_loading_documents(self):
        from test_pilot import object_id, signature_png

        owner = Client('dispecer@demo.routebridge.local')
        driver = Client('curier1@demo.routebridge.local')
        other = Client('curier2@demo.routebridge.local')
        settings_path = '/v1/company/settings'
        original = owner.call(settings_path)['settings']
        day = (dt.date(2020, 1, 1) + dt.timedelta(days=int(unique()[:8], 16) % 3650)).isoformat()
        connection = owner.call('/v1/connections', 'POST', {'provider': 'API', 'name': 'Documentation ' + unique()})
        producer = Client(bearer=connection['api_key'])
        deliveries = producer.job(producer.call('/v1/import-batches', 'POST',
                                  batch(*(row(unique(), day, weight_grams=2000) for _ in range(50))), key=unique(), expected=202))
        ids = [item['delivery_id'] for item in deliveries['result']['items']]
        owner.call('/v1/deliveries/address-confirmations', 'POST', {
            'items': [{'delivery_id': item, 'version': 1, 'lat': 47.0225, 'lon': 28.8379} for item in ids[:20]]
        })
        for offset in (20, 40):
            owner.call('/v1/deliveries/address-confirmations', 'POST', {
                'items': [{'delivery_id': item, 'version': 1, 'lat': 47.0225, 'lon': 28.8379} for item in ids[offset:offset + 20]]
            })
        fleet = owner.call(f'/v1/fleet?date={day}')
        courier = next(row for row in fleet['drivers'] if row['name'] == 'Mihai Rusu')
        shift = owner.call('/v1/fleet/shifts', 'POST', {'shift_date': day, 'vehicle_id': fleet['vehicles'][0]['id'],
                           'driver_id': courier['id'], 'start_time': '08:00', 'end_time': '19:00'})
        try:
            owner.call(settings_path, 'PUT', {**original, 'evidence_policy': 'receipt_and_document'},
                       headers={'If-Match': str(original['version'])})
            plan = owner.job(owner.call('/v1/planning-jobs', 'POST',
                          {'date': day, 'depot_id': fleet['depots'][0]['id'],
                           'manual_routes': [{'vehicle': shift['id'], 'stop_ids': ids}]}, key=unique(), expected=202))
            owner.call(f"/v1/plans/{plan['id']}/publish", 'POST', {'draft_revision': plan['draft_revision']}, key=unique())
        finally:
            current = owner.call(settings_path)['settings']
            owner.call(settings_path, 'PUT', original, headers={'If-Match': str(current['version'])})
        route = driver.call(f'/v1/driver/routes?date={day}')['items'][0]
        self.assertEqual(len(route['stops']), 50)
        self.assertEqual(route['stops'][0]['evidence_policy'], 'receipt_and_document')
        device, sequence = object_id(), 0

        def send(kind, stop=None, **details):
            nonlocal sequence
            sequence += 1
            item = {'event_id': object_id(), 'route_id': route['id'], 'route_version': route['version'],
                    'type': kind, 'occurred_at': dt.datetime.now(dt.timezone.utc).isoformat(), 'sequence': sequence, **details}
            if stop:
                item.update({'stop_id': stop['id'], 'delivery_id': stop['delivery_id']})
            return driver.call('/v1/driver/event-batches', 'POST',
                               {'device_id': device, 'events': [item]}, key=unique())['items'][0]

        ink = signature_png(True)
        plain = signature_png(False)
        media = {'media_type': 'image/png'}
        upload = '/v1/proofs/upload-intents'
        warehouse = {**media, 'kind': 'HANDOVER', 'proof_id': object_id(), 'loading_route_id': route['id'],
                     'size_bytes': len(ink), 'signer_first_name': 'Victor', 'signer_last_name': 'Morar'}
        self.assertEqual(send('ACCEPTED')['status'], 'ACCEPTED')
        driver.call(upload, 'POST', warehouse, expected=404)
        self.assertEqual(send('LOADED')['status'], 'ACCEPTED')

        def attach(intent, blob):
            return driver.call(intent['upload_url'], 'PUT', blob, headers={'Content-Type': 'image/png'}, expected=204)

        for _ in range(4):
            attach(driver.call(upload, 'POST', {**media, 'kind': 'DOCUMENT', 'size_bytes': len(ink),
                   'loading_route_id': route['id'], 'proof_id': object_id()}, expected=201), ink)
        other.call(upload, 'POST', warehouse, expected=404)
        loading_handover = driver.call(upload, 'POST', warehouse, expected=201)
        self.assertEqual(driver.call(upload, 'POST', warehouse, expected=201), loading_handover)
        driver.call(upload, 'POST', {**warehouse, 'signer_last_name': 'Alt nume'}, expected=409)
        self.assertEqual(driver.call(upload, 'POST', {**warehouse, 'proof_id': object_id()}, expected=409)['code'],
                         'LOADING_HANDOVER_EXISTS')
        attach(loading_handover, ink)
        attach(loading_handover, ink)
        listed = owner.call('/v1/proofs?loading_route_id=' + route['id'])['items']
        self.assertEqual(len(listed), 5)
        loading_signature = next(item for item in listed if item['kind'] == 'HANDOVER')
        self.assertEqual((loading_signature['signer_role'], loading_signature['signer_last_name']), ('warehouse_sender', 'Morar'))
        self.assertEqual(owner.call(loading_handover['upload_url'], raw=True), ink)
        other.call(loading_handover['upload_url'], expected=404)

        for stop in route['stops']:
            attached = driver.call(upload, 'POST', {**media, 'kind': 'DOCUMENT', 'size_bytes': len(ink),
                                   'loading_stop_id': stop['id'], 'proof_id': object_id()}, expected=201)
            attach(attached, ink)
        first, refused, missing_act, depot = route['stops'][:4]
        self.assertEqual(len(owner.call('/v1/proofs?loading_stop_id=' + first['id'])['items']), 1)
        other.call('/v1/proofs?loading_stop_id=' + first['id'], expected=404)
        attempt, receipt_id, document_id = object_id(), object_id(), object_id()
        self.assertEqual(send('DELIVERED', first, attempt_id=attempt)['code'], 'CONFIRMATION_REQUIRED')
        digest = hashlib.sha256(ink).hexdigest()
        signer_nonce = object_id()
        signer = hashlib.sha256(f'routebridge-receipt-signer-v1\n{signer_nonce}\nAna\nȚurcanu'.encode()).hexdigest()
        files = [{'proof_id': receipt_id, 'kind': 'RECEIPT', 'sha256': digest, 'signer_commitment': signer},
                 {'proof_id': document_id, 'kind': 'DOCUMENT', 'sha256': digest}]
        invalid = {'files': [files[0], {**files[1], 'signer_commitment': signer}]}
        self.assertEqual(send('DELIVERED', first, attempt_id=attempt, confirmation=invalid)['code'], 'INVALID_CONFIRMATION')
        self.assertEqual(send('DELIVERED', first, attempt_id=attempt, confirmation={'files': files})['status'], 'ACCEPTED')
        detail = '/v1/deliveries/' + first['delivery_id'] + '/detail'

        def status():
            return owner.call(detail)['allocation']['documentation_status']

        self.assertEqual(status(), 'pending')
        receipt = {**media, 'kind': 'RECEIPT', 'proof_id': receipt_id, 'attempt_id': attempt,
                   'size_bytes': len(ink), 'signer_first_name': 'Ana', 'signer_last_name': 'Țurcanu'}
        for mismatch in (receipt, {**receipt, 'signer_nonce': object_id()},
                         {**receipt, 'signer_nonce': signer_nonce, 'signer_last_name': 'Alt nume'}):
            rejected = driver.call(upload, 'POST', mismatch, expected=409)
            self.assertEqual(rejected['code'], 'PROOF_SIGNER_MISMATCH')
        self.assertEqual(owner.call('/v1/proofs?attempt_id=' + attempt)['items'], [])
        self.assertEqual(status(), 'pending')
        receipt['signer_nonce'] = signer_nonce
        intent = driver.call(upload, 'POST', receipt, expected=201)
        self.assertEqual(driver.call(upload, 'POST', {**receipt, 'signer_last_name': 'T\u0326urcanu'}, expected=201), intent)
        other.call(upload, 'POST', receipt, expected=404)
        attach(intent, ink)
        attach(intent, ink)
        self.assertEqual(status(), 'pending')
        document = {**media, 'kind': 'DOCUMENT', 'proof_id': document_id, 'attempt_id': attempt,
                    'size_bytes': len(ink)}
        planned = driver.call(upload, 'POST', document, expected=201)
        # Wrong but structurally valid PNG with the same length must fail before storing.
        wrong = plain if len(plain) == len(ink) else ink[:-9] + bytes([ink[-9] ^ 1]) + ink[-8:]
        mismatch = driver.call(planned['upload_url'], 'PUT', wrong, headers={'Content-Type': 'image/png'}, expected=400)
        self.assertEqual(mismatch['code'], 'PROOF_DIGEST_MISMATCH')
        attach(planned, ink)
        self.assertEqual(status(), 'complete')
        owner.call(f'/v1/proofs/{document_id}/erasure', 'POST', {'reason': 'WRONG_ATTACHMENT'}, expected=202)
        self.assertEqual(status(), 'exception')
        self.assertEqual(owner.call(detail)['allocation']['documentation_exception'], 'proof_erased')
        unsigned_id = object_id()
        self.assertEqual(send('DELIVERED', refused, attempt_id=object_id(), confirmation={'exception': 'signature_refused',
                         'files': [{'proof_id': unsigned_id, 'kind': 'DOCUMENT', 'sha256': digest}]})['status'], 'ACCEPTED')
        refusal = owner.call('/v1/deliveries/' + refused['delivery_id'] + '/detail')['allocation']
        self.assertEqual((refusal['documentation_status'], refusal['documentation_exception']), ('exception', 'signature_refused'))

        missing_attempt, missing_proof, missing_nonce = object_id(), object_id(), object_id()
        declaration = {'exception': 'document_unavailable', 'files': []}
        self.assertEqual(send('DELIVERED', missing_act, attempt_id=missing_attempt,
                              confirmation=declaration)['code'], 'CONFIRMATION_REQUIRED')
        missing_commitment = hashlib.sha256(f'routebridge-receipt-signer-v1\n{missing_nonce}\nAna\nȚurcanu'.encode()).hexdigest()
        declaration['files'].append({'proof_id': missing_proof, 'kind': 'RECEIPT', 'sha256': digest,
                                     'signer_commitment': missing_commitment})
        self.assertEqual(send('DELIVERED', missing_act, attempt_id=missing_attempt,
                              confirmation=declaration)['status'], 'ACCEPTED')
        missing_receipt = {**receipt, 'proof_id': missing_proof, 'attempt_id': missing_attempt, 'signer_nonce': missing_nonce}
        proof_intent = driver.call(upload, 'POST', missing_receipt, expected=201)
        attach(proof_intent, ink)
        attach(proof_intent, ink)
        proof, = owner.call('/v1/proofs?attempt_id=' + missing_attempt)['items']
        self.assertEqual((proof['kind'], proof['signer_first_name'], proof['signer_last_name']), ('RECEIPT', 'Ana', 'Țurcanu'))
        allocation = owner.call('/v1/deliveries/' + missing_act['delivery_id'] + '/detail')['allocation']
        self.assertEqual((allocation['documentation_status'], allocation['documentation_exception']), ('exception', 'document_unavailable'))

        request = {**media, 'kind': 'HANDOVER', 'proof_id': object_id(), 'handover_stop_id': depot['id'],
                   'size_bytes': len(ink), 'signer_first_name': 'Ion', 'signer_last_name': 'Bivol'}
        driver.call(upload, 'POST', request, expected=404)
        owner.call(f"/v1/dispatch/routes/{route['id']}/stops/{depot['id']}/return", 'POST',
                   {'reason': 'Retur la depozit'}, expected=204)
        attach(driver.call(upload, 'POST', request, expected=201), ink)
        handover = owner.call('/v1/proofs?handover_stop_id=' + depot['id'])['items'][0]
        self.assertEqual((handover['kind'], handover['signer_role']), ('HANDOVER', 'warehouse_receiver'))
        other.call('/v1/proofs?handover_stop_id=' + depot['id'], expected=404)
        exported = owner.call('/v1/company/data/export', 'POST', {'from': day, 'through': day})
        self.assertEqual(sum(bool(proof.get('loading_stop_id')) for proof in exported['proofs']), 50)
        self.assertEqual(next(proof for proof in exported['proofs'] if proof['id'] == warehouse['proof_id'])['loading_route_id'],
                         route['id'])

    def test_required_pickup_pair_cannot_use_two_different_shifts(self):
        operator = Client('dispecer@demo.routebridge.local')
        day = (dt.date(2052, 1, 1) + dt.timedelta(days=int(unique()[:8], 16) % 3650)).isoformat()
        source = operator.call('/v1/connections', 'POST', {'provider': 'API', 'name': 'Pickup pairing ' + unique()})
        producer = Client(bearer=source['api_key'])
        order = unique()
        shipments = [
            row(order, day, delivery_key='pickup', activity_type='pickup', window={'start': '09:00', 'end': '10:00'}),
            row(order, day, delivery_key='dropoff', activity_type='dropoff', pickup_delivery_key='pickup',
                window={'start': '14:00', 'end': '15:00'}),
        ]
        imported = producer.job(producer.call('/v1/import-batches', 'POST',
                                {'schema_version': '1.1', 'items': shipments}, key=unique(), expected=202))
        ids = [item['delivery_id'] for item in imported['result']['items']]
        operator.call('/v1/deliveries/address-confirmations', 'POST', {'items': [
            {'delivery_id': delivery, 'version': 1, 'lat': lat, 'lon': lon}
            for delivery, (lat, lon) in zip(ids, [(47.0225, 28.8379), (47.0285, 28.8253)])
        ]})
        fleet = operator.call(f'/v1/fleet?date={day}')
        courier = next(driver for driver in fleet['drivers'] if driver['name'] == 'Mihai Rusu')
        for start, end in [('08:00', '12:00'), ('13:00', '17:00')]:
            operator.call('/v1/fleet/shifts', 'POST', {'shift_date': day, 'vehicle_id': fleet['vehicles'][0]['id'],
                          'driver_id': courier['id'], 'start_time': start, 'end_time': end})
        plan = operator.job(operator.call('/v1/planning-jobs', 'POST', {
            'date': day, 'depot_id': fleet['depots'][0]['id'], 'search_budget_seconds': 5,
        }, key=unique(), expected=202))
        self.assertEqual(plan['result']['status'], 'INFEASIBLE_PROVEN')
        self.assertEqual(plan['result']['routes'], [])
        self.assertEqual({(stop['id'], stop['reason']) for stop in plan['result']['unassigned']},
                         {(delivery, 'PICKUP_PAIR_NO_COMMON_VEHICLE') for delivery in ids})

    def test_pickup_precedence_same_vehicle_and_two_non_overlapping_rounds(self):
        from test_pilot import object_id, signature_png

        operator = Client('dispecer@demo.routebridge.local')
        driver = Client('curier1@demo.routebridge.local')
        settings_path = '/v1/company/settings'
        original = operator.call(settings_path)['settings']
        day = (dt.date(2032, 1, 1) + dt.timedelta(days=int(unique()[:8], 16) % 3650)).isoformat()
        connection = operator.call('/v1/connections', 'POST', {'provider': 'API', 'name': 'Rounds ' + unique()})
        producer = Client(bearer=connection['api_key'])
        order = unique()
        pair = [
            row(order, day, delivery_key='pickup', activity_type='pickup', window={'start': '09:00', 'end': '10:00'}),
            row(order, day, delivery_key='dropoff', activity_type='dropoff', pickup_delivery_key='pickup',
                window={'start': '10:00', 'end': '12:00'}),
            row(unique(), day, window={'start': '15:00', 'end': '17:00'}),
        ]
        imports = producer.job(producer.call('/v1/import-batches', 'POST',
                               {'schema_version': '1.1', 'items': pair}, key=unique(), expected=202))
        ids = [row['delivery_id'] for row in imports['result']['items']]
        operator.call('/v1/deliveries/address-confirmations', 'POST', {'items': [
            {'delivery_id': delivery, 'version': 1, 'lat': lat, 'lon': lon}
            for delivery, (lat, lon) in zip(ids, [(47.0225, 28.8379), (47.0285, 28.8253), (47.038, 28.8247)])
        ]})
        fleet = operator.call(f'/v1/fleet?date={day}')
        courier = next(row for row in fleet['drivers'] if row['name'] == 'Mihai Rusu')
        shift = {'shift_date': day, 'vehicle_id': fleet['vehicles'][0]['id'], 'driver_id': courier['id']}
        first = operator.call('/v1/fleet/shifts', 'POST', {
            **shift, 'round_label': 'Dimineața', 'start_time': '08:00', 'end_time': '13:00',
        })
        rejected = operator.call('/v1/fleet/shifts', 'POST', {**shift, 'start_time': '12:00', 'end_time': '16:00'}, expected=409)
        self.assertEqual(rejected['code'], 'ROUND_OVERLAP')
        second = operator.call('/v1/fleet/shifts', 'POST', {
            **shift, 'round_label': 'După-amiaza', 'start_time': '14:00', 'end_time': '18:00',
        })
        plan = operator.job(operator.call('/v1/planning-jobs', 'POST',
                            {'date': day, 'depot_id': fleet['depots'][0]['id'], 'search_budget_seconds': 3},
                            key=unique(), expected=202))
        solution = {route['vehicle']: [visit['id'] for visit in route['stops']] for route in plan['result']['routes']}
        self.assertEqual(solution, {first['id']: ids[:2], second['id']: ids[2:]})
        try:
            invalid = operator.call(settings_path, 'PUT', {**original, 'pickup_evidence_policy': 'required'},
                                    headers={'If-Match': str(original['version'])}, expected=400)
            self.assertEqual(invalid['code'], 'INVALID_EVIDENCE_POLICY')
            configured = operator.call(settings_path, 'PUT',
                                       {**original, 'evidence_policy': 'optional', 'pickup_evidence_policy': 'signed_receipt'},
                                       headers={'If-Match': str(original['version'])})
            self.assertEqual(configured['planning_version'], original['planning_version'])
            self.assertEqual(configured['version'], original['version'] + 1)
            legacy = {key: value for key, value in configured.items() if key != 'pickup_evidence_policy'}
            self.assertEqual(operator.call(settings_path, 'PUT', legacy,
                                          headers={'If-Match': str(configured['version'])}), configured)
            operator.call(f"/v1/plans/{plan['id']}/publish", 'POST', {'draft_revision': plan['draft_revision']}, key=unique())
        finally:
            latest = operator.call(settings_path)['settings']
            restored = operator.call(settings_path, 'PUT', original, headers={'If-Match': str(latest['version'])})
            self.assertEqual(restored.get('pickup_evidence_policy'), original.get('pickup_evidence_policy'))
        routes = driver.call(f'/v1/driver/routes?date={day}')['items']
        self.assertEqual([route['round_label'] for route in routes], ['Dimineața', 'După-amiaza'])
        self.assertNotEqual(routes[0]['series_id'], routes[1]['series_id'])
        device = object_id()
        sequence = 0

        def send(route, kind, stop=None, **details):
            nonlocal sequence
            sequence += 1
            item = {'event_id': object_id(), 'route_id': route['id'], 'route_version': route['version'],
                    'type': kind, 'occurred_at': dt.datetime.now(dt.timezone.utc).isoformat(), 'sequence': sequence}
            if stop:
                item.update({'stop_id': stop['id'], 'delivery_id': stop['delivery_id']})
                if kind in ('DELIVERED', 'PICKED_UP'):
                    item['attempt_id'] = object_id()
            item.update(details)
            return driver.call('/v1/driver/event-batches', 'POST', {'device_id': device, 'events': [item]},
                               key=unique())['items'][0]

        def current():
            return driver.call(f'/v1/driver/routes?date={day}')['items'][0]

        morning, afternoon = routes
        pickup, dropoff = morning['stops']
        self.assertEqual(dropoff['pickup_stop_id'], pickup['id'])
        self.assertEqual((pickup['evidence_policy'], dropoff['evidence_policy'], afternoon['stops'][0]['evidence_policy']),
                         ('signed_receipt', 'optional', 'optional'))
        self.assertEqual(send(morning, 'ACCEPTED')['status'], 'ACCEPTED')
        self.assertEqual(send(morning, 'LOADED')['status'], 'ACCEPTED')
        self.assertEqual(current()['cargo']['onboard_stops'], 0)
        not_loaded_at_warehouse = driver.call('/v1/proofs/upload-intents', 'POST', {
            'kind': 'HANDOVER', 'loading_route_id': morning['id'], 'media_type': 'image/png',
            'size_bytes': len(signature_png(True)), 'signer_first_name': 'Victor', 'signer_last_name': 'Morar',
        }, expected=409)
        self.assertEqual(not_loaded_at_warehouse['code'], 'LOADING_HANDOVER_NO_CARGO')
        self.assertEqual(send(afternoon, 'ACCEPTED')['status'], 'ACCEPTED')
        self.assertEqual(send(afternoon, 'LOADED')['code'], 'PREVIOUS_ROUND_OPEN')
        self.assertEqual(send(morning, 'DELIVERED', dropoff)['code'], 'PICKUP_REQUIRED')
        self.assertEqual(send(morning, 'DELIVERED', pickup)['code'], 'INVALID_ACTIVITY_OUTCOME')
        self.assertEqual(send(morning, 'PICKED_UP', pickup)['code'], 'CONFIRMATION_REQUIRED')
        ink, attempt, proof = signature_png(True), object_id(), object_id()
        receipt = {'proof_id': proof, 'kind': 'RECEIPT', 'sha256': hashlib.sha256(ink).hexdigest()}
        self.assertEqual(send(morning, 'PICKED_UP', pickup, attempt_id=attempt,
                              confirmation={'files': [receipt]})['status'], 'ACCEPTED')
        self.assertEqual(current()['stops'][0]['documentation_status'], 'pending')
        intent = driver.call('/v1/proofs/upload-intents', 'POST', {
            'kind': 'RECEIPT', 'proof_id': proof, 'attempt_id': attempt, 'size_bytes': len(ink),
            'media_type': 'image/png', 'signer_first_name': 'Ana', 'signer_last_name': 'Țurcanu',
        }, expected=201)
        driver.call(intent['upload_url'], 'PUT', ink, headers={'Content-Type': 'image/png'}, expected=204)
        self.assertEqual(current()['stops'][0]['documentation_status'], 'complete')
        proofs = operator.call('/v1/proofs?attempt_id=' + attempt)['items']
        self.assertEqual([(entry['kind'], entry['signer_role']) for entry in proofs], [('RECEIPT', 'pickup_sender')])
        self.assertEqual(current()['cargo']['onboard_stops'], 1)
        self.assertEqual(send(morning, 'DELIVERED', dropoff)['status'], 'ACCEPTED')
        self.assertEqual(current()['cargo']['onboard_stops'], 0)
        operator.call(f"/v1/dispatch/routes/{morning['id']}/close", 'POST', {}, expected=204)
        self.assertEqual(send(afternoon, 'LOADED')['status'], 'ACCEPTED')

    def test_dropoff_waiting_for_pickup_keeps_both_proofs_for_review(self):
        from test_pilot import object_id, signature_png

        operator = Client('dispecer@demo.routebridge.local')
        driver = Client('curier1@demo.routebridge.local')
        other = Client('curier2@demo.routebridge.local')
        day = (dt.date(2060, 1, 1) + dt.timedelta(days=int(unique()[:8], 16) % 3650)).isoformat()
        connection = operator.call('/v1/connections', 'POST', {'provider': 'API', 'name': 'Pickup review ' + unique()})
        producer = Client(bearer=connection['api_key'])
        external = unique()

        def sync_source(*items):
            return producer.job(producer.call('/v1/import-batches', 'POST',
                                {'schema_version': '1.1', 'items': items}, key=unique(), expected=202))['result']['items']

        imported = sync_source(
            row(external, day, delivery_key='pickup', activity_type='pickup'),
            row(external, day, delivery_key='dropoff', activity_type='dropoff', pickup_delivery_key='pickup',
                cod={'amount_minor': 7500, 'currency': 'MDL'}),
        )
        ids = [item['delivery_id'] for item in imported]
        operator.call('/v1/deliveries/address-confirmations', 'POST', {'items': [
            {'delivery_id': delivery, 'version': 1, 'lat': lat, 'lon': lon}
            for delivery, (lat, lon) in zip(ids, ((47.0225, 28.8379), (47.0285, 28.8253)))
        ]})
        fleet = operator.call(f'/v1/fleet?date={day}')
        courier = next(item for item in fleet['drivers'] if item['name'] == 'Mihai Rusu')
        shift = operator.call('/v1/fleet/shifts', 'POST', {'shift_date': day, 'vehicle_id': fleet['vehicles'][0]['id'],
                              'driver_id': courier['id'], 'start_time': '08:00', 'end_time': '18:00'})
        plan = operator.job(operator.call('/v1/planning-jobs', 'POST',
                            {'date': day, 'depot_id': fleet['depots'][0]['id'],
                             'manual_routes': [{'vehicle': shift['id'], 'stop_ids': ids}]}, key=unique(), expected=202))
        operator.call(f"/v1/plans/{plan['id']}/publish", 'POST', {'draft_revision': plan['draft_revision']}, key=unique())

        def current_route():
            return driver.call(f'/v1/driver/routes?date={day}')['items'][0]

        route = current_route()
        pickup, dropoff = route['stops']
        self.assertEqual((dropoff['cod_minor'], dropoff['currency']), (7500, 'MDL'))
        device, sequence = object_id(), 0

        def event(kind, stop=None, **details):
            nonlocal sequence
            sequence += 1
            item = {'event_id': object_id(), 'route_id': route['id'], 'route_version': route['version'],
                    'type': kind, 'occurred_at': dt.datetime.now(dt.timezone.utc).isoformat(), 'sequence': sequence}
            if stop:
                item.update(stop_id=stop['id'], delivery_id=stop['delivery_id'], attempt_id=object_id())
            return {**item, **details}

        def send(*events, device_id=device, key=None):
            return driver.call('/v1/driver/event-batches', 'POST', {'device_id': device_id, 'events': events},
                               key=key or unique())['items']

        def review(item):
            return '/v1/dispatch/reconciliation/' + item['event_id'] + '/review'

        def decide(item, **details):
            return {'disposition': 'APPLIED', 'confirm_result': True, 'note': 'Verified the synthetic handoff',
                    'delivery_version': operator.call(review(item))['delivery_version'], **details}

        def collected():
            return operator.call(f'/v1/reports/delivery-costs?date={day}')['cash']

        self.assertEqual([item['status'] for item in send(event('ACCEPTED'), event('LOADED'))], ['ACCEPTED', 'ACCEPTED'])
        premature = event('DELIVERED', dropoff, cash_minor=7500, currency='MDL', payment_method='CASH')
        early = send(premature)[0]
        self.assertEqual((early['status'], early['code']), ('REJECTED', 'PICKUP_REQUIRED'))
        operator.call(review(premature), expected=404)

        ink = signature_png(True)
        digest = hashlib.sha256(ink).hexdigest()
        proofs = [{'proof_id': object_id(), 'kind': 'RECEIPT', 'sha256': digest} for _ in range(2)]
        lifted = event('PICKED_UP', pickup, confirmation={'files': [proofs[0]]})
        delivered = event('DELIVERED', dropoff, cash_minor=7500, currency='MDL', payment_method='CASH',
                          confirmation={'files': [proofs[1]]})
        self.assertEqual(sync_source(row(external, day, revision=2, operation='cancel',
                                       delivery_key='pickup'))[0]['classification'], 'cancelled')
        key = unique()
        results = send(lifted, delivered, key=key)
        self.assertEqual([(item['status'], item['code']) for item in results], [
            ('RECONCILE', 'DELIVERY_OR_ASSIGNMENT_CHANGED'), ('RECONCILE', 'PICKUP_AWAITING_RECONCILIATION'),
        ])
        self.assertEqual(send(lifted, delivered, key=key), results)
        self.assertEqual(send(lifted, delivered), results)
        self.assertEqual(send(event('DELIVERED', dropoff), device_id=object_id())[0]['code'], 'PICKUP_REQUIRED')
        self.assertEqual(send(event('DELIVERED', dropoff, sequence=lifted['sequence']))[0]['code'], 'PICKUP_REQUIRED')
        self.assertEqual(current_route()['cargo']['onboard_stops'], 0)
        self.assertEqual(collected(), [])

        for item, proof, signer_role in zip((lifted, delivered), proofs, ('pickup_sender', None)):
            target = {'reconciliation_event_id': item['event_id'], 'kind': 'RECEIPT', 'proof_id': proof['proof_id'],
                      'media_type': 'image/png', 'size_bytes': len(ink),
                      'signer_first_name': 'Ana', 'signer_last_name': 'Țurcanu'}
            other.call('/v1/proofs/upload-intents', 'POST', target, expected=404)
            intent = driver.call('/v1/proofs/upload-intents', 'POST', target, expected=201)
            driver.call(intent['upload_url'], 'PUT', ink, headers={'Content-Type': 'image/png'}, expected=204)
            evidence = operator.call('/v1/proofs?reconciliation_event_id=' + item['event_id'])['items']
            self.assertEqual([(entry['id'], entry.get('signer_role')) for entry in evidence], [(proof['proof_id'], signer_role)])

        decision = decide(delivered, cash_minor=7500, currency='MDL', payment_method='CASH')
        self.assertEqual(operator.call(review(delivered))['block_code'], 'PICKUP_REQUIRED')
        self.assertEqual(operator.call(review(delivered), 'POST', decision, expected=409)['code'], 'PICKUP_REQUIRED')
        self.assertEqual(collected(), [])
        self.assertEqual(operator.call(review(lifted), 'POST', decide(lifted)), {'disposition': 'APPLIED'})
        after_pickup = current_route()
        self.assertEqual(after_pickup['cargo']['onboard_stops'], 1)
        self.assertIsNone(after_pickup['stops'][0]['route_issue'])
        self.assertIsNone(operator.call(review(delivered))['block_code'])
        for _ in range(2):
            self.assertEqual(operator.call(review(delivered), 'POST', decision), {'disposition': 'APPLIED'})
        final = current_route()
        self.assertEqual(final['cargo']['onboard_stops'], 0)
        self.assertEqual([(item['attempt_outcome'], item['custody']) for item in final['stops']],
                         [('picked_up', 'recipient'), ('delivered', 'recipient')])
        self.assertEqual([(entry['type'], entry['amount_minor']) for entry in collected()], [('COLLECTED', 7500)])
        for item, proof in zip((lifted, delivered), proofs):
            evidence = operator.call('/v1/proofs?attempt_id=' + item['attempt_id'])['items']
            self.assertEqual([entry['id'] for entry in evidence], [proof['proof_id']])
        operator.call(f"/v1/dispatch/routes/{route['id']}/close", 'POST', {}, expected=204)


@unittest.skipUnless(BASE, 'Set RB_TEST_BASE to an isolated seeded deployment')
class ExchangeIdentity(unittest.TestCase):
    def test_withdrawal_and_return_publish_current_custody(self):
        from test_pilot import object_id, signature_png

        operator = Client('dispecer@demo.routebridge.local')
        driver = Client('curier1@demo.routebridge.local')
        key = unique()
        day = dt.date(2085, 1, 1) + dt.timedelta(days=int(key[:8], 16) % 1000)
        connection = operator.call('/v1/connections', 'POST', {'provider': 'API', 'name': 'Depot exchange ' + key,
            'adapter_profile': 'onec-http-exchange', 'source_instance_key': key})
        source = Client(bearer=connection['api_key'])
        fingerprint = 'c' * 64
        source.call('/v1/exchange/heartbeat', 'POST', {'protocol': '1', 'schema_fingerprint': fingerprint,
            'agent_version': '1.0.0', 'queued': 0, 'source_instance': key})
        imported = source.job(source.call('/v1/import-batches', 'POST', {'schema_version': '1.1',
            'items': [row('000046-' + key, day.isoformat())]}, key=unique(),
            headers={'X-RouteBridge-Source-Schema': fingerprint}, expected=202))
        delivery = imported['result']['items'][0]['delivery_id']
        operator.call(f'/v1/deliveries/{delivery}/address-confirmations', 'POST', {'lat': 47.0225, 'lon': 28.8379},
                      headers={'If-Match': '1'})
        fleet = operator.call(f'/v1/fleet?date={day}')
        courier = next(item for item in fleet['drivers'] if item['name'] == 'Mihai Rusu')
        def schedule(on_day):
            return operator.call('/v1/fleet/shifts', 'POST', {'shift_date': on_day.isoformat(),
                'vehicle_id': fleet['vehicles'][0]['id'], 'driver_id': courier['id'], 'start_time': '08:00', 'end_time': '18:00'})

        def publish(on_day, on_shift):
            plan = operator.job(operator.call('/v1/planning-jobs', 'POST', {'date': on_day.isoformat(),
                'depot_id': fleet['depots'][0]['id'], 'manual_routes': [{'vehicle': on_shift['id'], 'stop_ids': [delivery]}]},
                key=unique(), expected=202))
            return operator.call(f"/v1/plans/{plan['id']}/publish", 'POST', {'draft_revision': plan['draft_revision']},
                                 key=unique())['routes'][0]

        def confirm(revision, stage, custody):
            items = source.call('/v1/exchange/projections')['items']
            self.assertEqual(len(items), 1)
            item = items[0]
            self.assertEqual((item['revision'], item['payload']['stage']), (revision, stage))
            self.assertEqual([(row['stage'], row['custody']) for row in item['payload']['shipments']], [(stage, custody)])
            self.assertTrue(source.call(f"/v1/exchange/projections/{item['id']}/ack", 'PUT')['acknowledged'])
            return item['payload']

        shift = schedule(day)
        withdrawn = publish(day, shift)
        confirm(1, 'allocated', 'warehouse')
        operator.call(f"/v1/dispatch/routes/{withdrawn['id']}/withdraw", 'POST', {}, expected=204)
        confirm(2, 'ready', 'warehouse')
        route = publish(day, shift)
        confirm(3, 'allocated', 'warehouse')
        route_view = next(item for item in driver.call(f'/v1/driver/routes?date={day}')['items'] if item['id'] == route['id'])
        stop = route_view['stops'][0]
        context = {'route_id': route['id'], 'route_version': route['version'], 'occurred_at': dt.datetime.now(dt.timezone.utc).isoformat()}
        events = [{**context, 'event_id': object_id(), 'sequence': i, 'type': kind}
                  for i, kind in enumerate(('ACCEPTED', 'LOADED'), 1)]
        events.append({**context, 'event_id': object_id(), 'sequence': 3, 'type': 'FAILED', 'attempt_id': object_id(),
                       'delivery_id': delivery, 'stop_id': stop['id'], 'reason': 'Synthetic failed delivery'})
        reply = driver.call('/v1/driver/event-batches', 'POST', {'device_id': object_id(), 'events': events}, key=unique())
        self.assertEqual([event['status'] for event in reply['items']], ['ACCEPTED'] * 3)
        confirm(4, 'accepted', 'warehouse')
        confirm(5, 'loaded', 'courier')
        self.assertEqual(confirm(6, 'failed', 'courier')['history'][0]['outcome'], 'failed')
        return_url = f"/v1/dispatch/routes/{route['id']}/stops/{stop['id']}/return"
        for _ in range(2):
            operator.call(return_url, 'POST', {'reason': 'Synthetic warehouse custody'}, expected=204)
        confirm(7, 'failed', 'warehouse_returned')
        current = next(item for item in operator.call(f'/v1/deliveries?date={day}')['items'] if item['id'] == delivery)
        self.assertEqual((current['stage'], current['custody']), ('failed', 'warehouse_returned'))
        retry_day = day + dt.timedelta(days=1)
        operator.call(f'/v1/deliveries/{delivery}/reschedule', 'POST', {'date': retry_day.isoformat()},
                      headers={'If-Match': str(current['version'])})
        confirm(8, 'ready', 'warehouse_returned')
        png = signature_png(True)
        intent = driver.call('/v1/proofs/upload-intents', 'POST', {'proof_id': object_id(),
            'attempt_id': events[-1]['attempt_id'], 'kind': 'DOCUMENT', 'media_type': 'image/png', 'size_bytes': len(png)}, expected=201)
        driver.call(intent['upload_url'], 'PUT', png, headers={'Content-Type': 'image/png'}, expected=204)
        self.assertEqual(source.call('/v1/exchange/projections')['items'], [])

        next_route = publish(retry_day, schedule(retry_day))
        confirm(9, 'allocated', 'warehouse')
        retry_view = next(item for item in driver.call(f'/v1/driver/routes?date={retry_day}')['items']
                          if item['id'] == next_route['id'])
        previous_time = dt.datetime.fromisoformat(context['occurred_at'])
        reported = previous_time - dt.timedelta(minutes=20)
        retry_context = {'route_id': next_route['id'], 'route_version': next_route['version'],
                         'occurred_at': reported.isoformat()}
        retry_events = [{**retry_context, 'event_id': object_id(), 'sequence': i, 'type': kind}
                        for i, kind in enumerate(('ACCEPTED', 'LOADED'), 1)]
        retry_events.append({**retry_context, 'event_id': object_id(), 'sequence': 3, 'type': 'DELIVERED',
                             'attempt_id': object_id(), 'delivery_id': delivery, 'stop_id': retry_view['stops'][0]['id']})
        batch = {'device_id': object_id(), 'events': retry_events}
        reply = driver.call('/v1/driver/event-batches', 'POST', batch, key=unique())
        self.assertEqual([event['status'] for event in reply['items']], ['ACCEPTED'] * 3)
        confirm(10, 'accepted', 'warehouse')
        confirm(11, 'loaded', 'courier')
        result = confirm(12, 'delivered', 'recipient')
        self.assertEqual(len(result['history']), 1)
        self.assertEqual(result['history'][0]['outcome'], 'delivered')
        self.assertAlmostEqual(dt.datetime.fromisoformat(result['history'][0]['occurred_at']).timestamp(),
                               reported.timestamp(), places=5)
        self.assertEqual(driver.call('/v1/driver/event-batches', 'POST', batch, key=unique()), reply)
        self.assertEqual(source.call('/v1/exchange/projections')['items'], [])

    def test_same_ref_key_in_two_databases_schema_drift_and_reconnect(self):
        operator = Client('dispecer@demo.routebridge.local')
        key = unique()
        day = (dt.date(2082, 1, 1) + dt.timedelta(days=int(key[:8], 16) % 1400)).isoformat()
        client_by_profile = []
        external = '00000000-1111-4444-8888-' + key[:12]
        operator.call('/v1/exchange/status', expected=403)
        for index, profile in enumerate(('onec-odata3-agent', 'onec-http-exchange')):
            instance = str(index) + '-' + key
            request = {'provider': 'API', 'name': '1C exchange ' + instance, 'adapter_profile': profile,
                       'source_instance_key': instance}
            connection = operator.call('/v1/connections', 'POST', request)
            duplicate = operator.call('/v1/connections', 'POST', request, expected=409)
            self.assertEqual(duplicate['code'], 'SOURCE_INSTANCE_KEY_EXISTS')
            client = Client(bearer=connection['api_key'])
            exchange = client.call('/v1/exchange/status')
            self.assertEqual(exchange, {'id': connection['id'], 'external_account_id': 'onec:' + instance,
                                        'adapter_profile': profile, 'source_schema_hash': None, 'schema_ready': False})
            body = {'protocol': '1', 'schema_fingerprint': 'a' * 64, 'agent_version': '1.0.0', 'queued': 1, 'source_instance': instance}
            self.assertTrue(client.call('/v1/exchange/heartbeat', 'POST', body)['schema_ready'])
            path = f'/v1/connections/{connection["id"]}'
            metadata = operator.call(path + '/profile')
            self.assertEqual((metadata['profile'], metadata['qualification']), (profile, 'unqualified'))
            self.assertEqual(metadata['external_account_id'], 'onec:' + instance)
            attestation = {'revision': metadata['qualification_revision'], 'qualification': 'fixture_verified',
                           'evidence_sha256': hashlib.sha256(b'1C synthetic proof').hexdigest()}
            self.assertEqual(operator.call(path + '/qualification', 'PUT', attestation)['qualification'], 'fixture_verified')
            payload = {'schema_version': '1.1', 'items': [row(external, day)]}
            initial = client.call('/v1/import-batches', 'POST', payload, key=unique(), expected=409)
            self.assertEqual(initial['code'], 'SOURCE_SCHEMA_CHANGED')
            self.assertFalse(client.call('/v1/exchange/heartbeat', 'POST', {**body, 'schema_fingerprint': 'b' * 64})['schema_ready'])
            drifted = operator.call(path + '/profile')
            self.assertEqual(drifted['qualification'], 'unqualified')
            self.assertEqual(drifted['qualification_blocker'], 'SOURCE_QUALIFICATION_SCHEMA_REQUIRED')
            self.assertIsNone(drifted['qualification_evidence_sha256'])
            old = operator.call(path + '/qualification', 'PUT', attestation, expected=409)
            self.assertEqual(old['code'], 'SOURCE_QUALIFICATION_CHANGED')
            heartbeat = drifted['source_last_heartbeat']
            self.assertEqual(client.call('/v1/exchange/status'), {**exchange, 'source_schema_hash': 'a' * 64})
            self.assertEqual(operator.call(path + '/profile')['source_last_heartbeat'], heartbeat)
            request_headers = {'X-RouteBridge-Source-Schema': 'b' * 64}
            self.assertEqual(client.call('/v1/import-batches', 'POST', payload, key=unique(), headers=request_headers,
                                         expected=409)['code'], 'SOURCE_SCHEMA_CHANGED')
            self.assertEqual(operator.call(path + '/source-schema', 'PUT', {'schema_fingerprint': 'b' * 64},
                                           expected=409)['code'], 'SOURCE_SCHEMA_QUEUE_PENDING')
            self.assertFalse(client.call('/v1/exchange/heartbeat', 'POST',
                                         {**body, 'schema_fingerprint': 'b' * 64, 'queued': 0})['schema_ready'])
            operator.call(path + '/source-schema', 'PUT', {'schema_fingerprint': 'b' * 64})
            token = unique()
            received = client.call('/v1/import-batches', 'POST', payload, key=token, headers=request_headers, expected=202)
            imported = client.job(received)['result']['items'][0]['delivery_id']
            renewed = operator.call(path + '/api-credentials/rotate', 'POST', {'grace_minutes': 0})
            client.call(received['status_url'], expected=403)
            client.call('/v1/exchange/status', expected=403)
            client = Client(bearer=renewed['api_key'])
            self.assertEqual(client.call('/v1/exchange/status'),
                             {**exchange, 'source_schema_hash': 'b' * 64, 'schema_ready': True})
            self.assertEqual(client.call('/v1/import-batches', 'POST', payload, key=token, headers=request_headers,
                                         expected=202), received)
            self.assertEqual(client.call('/v1/exchange/projections')['items'], [])
            client_by_profile.append((client, imported))
        self.assertNotEqual(client_by_profile[0][1], client_by_profile[1][1])
        first, delivery = client_by_profile[0]
        second, _ = client_by_profile[1]
        assert_scoped_projection(self, operator, Client('curier1@demo.routebridge.local'), first, second, delivery, day,
                                 external, replay=True)


def assert_scoped_projection(test, operator, driver, source, other, delivery, day, external, *, replay=False):
    from test_pilot import object_id, signature_png

    operator.call(f'/v1/deliveries/{delivery}/address-confirmations', 'POST', {'lat': 47.0225, 'lon': 28.8379},
                  headers={'If-Match': '1'})
    fleet = operator.call(f'/v1/fleet?date={day}')
    courier = next(row for row in fleet['drivers'] if row['name'] == 'Mihai Rusu')
    shift = operator.call('/v1/fleet/shifts', 'POST', {'shift_date': day, 'vehicle_id': fleet['vehicles'][0]['id'],
                          'driver_id': courier['id'], 'start_time': '08:00', 'end_time': '18:00'})
    plan = operator.job(operator.call('/v1/planning-jobs', 'POST',
                        {'date': day, 'depot_id': fleet['depots'][0]['id'],
                         'manual_routes': [{'vehicle': shift['id'], 'stop_ids': [delivery]}]},
                        key=unique(), expected=202))
    operator.call(f"/v1/plans/{plan['id']}/publish", 'POST', {'draft_revision': plan['draft_revision']}, key=unique())
    route = driver.call(f'/v1/driver/routes?date={day}')['items'][0]
    stop = next(item for item in route['stops'] if item['delivery_id'] == delivery)
    context = {'route_id': route['id'], 'route_version': route['version'], 'occurred_at': dt.datetime.now(dt.timezone.utc).isoformat()}
    events = [{**context, 'event_id': object_id(), 'sequence': i, 'type': kind}
              for i, kind in enumerate(('ACCEPTED', 'LOADED'), 1)]
    events.extend({**context, 'event_id': object_id(), 'sequence': i, 'type': kind, 'delivery_id': delivery, 'stop_id': stop['id']}
                  for i, kind in enumerate(('EN_ROUTE', 'SERVICE_STARTED'), 3))
    device = object_id()

    def send(items):
        return driver.call('/v1/driver/event-batches', 'POST', {'device_id': device, 'events': items}, key=unique())

    reply = send(events)
    test.assertEqual([event['status'] for event in reply['items']], ['ACCEPTED'] * 4)
    feed = source.call('/v1/exchange/projections')['items']
    test.assertEqual([(item['revision'], item['payload']['stage']) for item in feed], [(1, 'allocated')])
    test.assertEqual(source.call('/v1/exchange/projections?limit=1')['items'], feed)
    test.assertEqual(other.call('/v1/exchange/projections')['items'], [])
    deferred = f"/v1/exchange/projections/{feed[0]['id']}/defer"
    other.call(deferred, 'PUT', {'retry_after_seconds': 300}, expected=404)
    operator.call(deferred, 'PUT', {'retry_after_seconds': 300}, expected=403)
    source.call(deferred, 'PUT', {'retry_after_seconds': 3601}, expected=400)
    test.assertTrue(source.call(deferred, 'PUT', {'retry_after_seconds': 300})['deferred'])
    test.assertEqual(source.call('/v1/exchange/projections?limit=1')['items'], [])
    first_ack = f"/v1/exchange/projections/{feed[0]['id']}/ack"
    test.assertTrue(source.call(first_ack, 'PUT')['acknowledged'])
    test.assertFalse(source.call(deferred, 'PUT', {'retry_after_seconds': 300})['deferred'])
    for revision, stage in enumerate(('accepted', 'loaded', 'en_route', 'at_stop'), 2):
        current = source.call('/v1/exchange/projections')['items']
        test.assertEqual([(item['revision'], item['payload']['stage']) for item in current], [(revision, stage)])
        item = current[0]
        test.assertEqual(item['external_id'], external)
        test.assertNotIn('history', item['payload'])
        path = f"/v1/exchange/projections/{item['id']}/ack"
        other.call(path, 'PUT', expected=404)
        test.assertTrue(source.call(path, 'PUT')['acknowledged'])
        test.assertTrue(source.call(path, 'PUT')['acknowledged'])
    test.assertEqual(source.call('/v1/exchange/projections')['items'], [])

    png = signature_png(True)
    digest = hashlib.sha256(png).hexdigest()
    attempt, receipt, document = object_id(), object_id(), object_id()
    delivered = {**context, 'event_id': object_id(), 'type': 'DELIVERED', 'sequence': 5, 'attempt_id': attempt,
                 'delivery_id': delivery, 'stop_id': stop['id'], 'confirmation': {'files': [
                     {'proof_id': receipt, 'kind': 'RECEIPT', 'sha256': digest},
                     {'proof_id': document, 'kind': 'DOCUMENT', 'sha256': digest},
                 ]}}
    confirmed = (stop.get('commercial') or {}).get('items') or []
    if confirmed:
        delivered['confirmed_items'] = [{'line_id': item['line_id'], 'quantity': item['allocated_quantity']} for item in confirmed]
    if stop['cod_minor']:
        delivered.update(cash_minor=stop['cod_minor'], currency=stop['currency'], payment_method='CASH')
    for _ in range(2):
        outcome = send([delivered])['items'][0]
        test.assertEqual(outcome['status'], 'ACCEPTED', outcome)

    def verify_result(revision, documentation, exception=None):
        results = source.call('/v1/exchange/projections')['items']
        test.assertEqual(len(results), 1)
        result = results[0]
        test.assertIsNotNone(dt.datetime.fromisoformat(result['created_at']).tzinfo)
        test.assertEqual((result['revision'], result['payload']['stage'], result['external_id']), (revision, 'delivered', external))
        payload = result['payload']
        test.assertEqual(set(payload), {'version', 'stage', 'shipments', 'history'})
        test.assertEqual(payload['version'], '1')
        test.assertEqual(len(payload['shipments']), 1)
        shipment = payload['shipments'][0]['key']
        test.assertEqual(payload['shipments'], [{'key': shipment, 'stage': 'delivered', 'custody': 'recipient'}])
        history = payload['history']
        test.assertEqual(len(history), 1)
        latest = history[0]
        test.assertEqual(dt.datetime.fromisoformat(latest['occurred_at']), dt.datetime.fromisoformat(context['occurred_at']))
        expected = {'shipment': shipment, 'outcome': 'delivered',
                    'occurred_at': latest['occurred_at'], 'documentation': documentation}
        if exception:
            expected['documentation_exception'] = exception
        test.assertEqual(latest, expected)
        test.assertEqual(other.call('/v1/exchange/projections')['items'], [])
        test.assertTrue(source.call(f"/v1/exchange/projections/{result['id']}/ack", 'PUT')['acknowledged'])

    verify_result(6, 'pending')

    def upload(proof_id, kind, **details):
        intent = driver.call('/v1/proofs/upload-intents', 'POST', {
            'proof_id': proof_id, 'attempt_id': attempt, 'kind': kind, 'media_type': 'image/png', 'size_bytes': len(png), **details,
        }, expected=201)
        driver.call(intent['upload_url'], 'PUT', png, headers={'Content-Type': 'image/png'}, expected=204)

    upload(receipt, 'RECEIPT', signer_first_name='Ana', signer_last_name='Țurcanu')
    test.assertEqual(source.call('/v1/exchange/projections')['items'], [])
    upload(document, 'DOCUMENT')
    verify_result(7, 'complete')
    psql = os.environ.get('RB_TEST_BILLING_PSQL')
    if psql and replay:
        replay_restored_erasure(test, operator, psql, document)
        operator.call(f'/v1/proofs/{document}/content', expected=404)
        deadline = time.monotonic() + 35
        while not source.call('/v1/exchange/projections')['items']:
            if time.monotonic() >= deadline:
                test.fail('Restored erasure did not refresh the pending source projection')
            time.sleep(.25)
    elif psql:
        expire_confirmation(test, operator, psql, receipt, document)
    else:
        operator.call(f'/v1/proofs/{document}/erasure', 'POST', {'reason': 'WRONG_ATTACHMENT'}, expected=202)
    verify_result(8, 'exception', 'proof_erased')
    test.assertEqual(source.call('/v1/exchange/projections')['items'], [])


def replay_restored_erasure(test, operator, psql, proof):
    tenant = operator.call('/v1/session')['tenant_id']
    catalog = {'proof_erasures': [{'tenant': tenant, 'id': proof}]}
    args = SimpleNamespace(database='routebridge')
    with patch('infra.backup.pg', side_effect=lambda args, tool, *options: [psql, *options]):
        test.assertEqual(replay_proof_erasures(args, catalog), 1)
        test.assertEqual(replay_proof_erasures(args, catalog), 0)


def expire_confirmation(test, operator, psql, receipt, document):
    tenant = operator.call('/v1/session')['tenant_id']
    subprocess.run([psql, '-XqAtw', '-v', 'ON_ERROR_STOP=1', '-f', '-', '--set=tenant=' + tenant,
                    '--set=receipt=' + receipt, '--set=document=' + document], input="""
        update proof_intents set uploaded_at=clock_timestamp()-interval '8 days'
        where tenant_id=:'tenant' and id in (:'receipt', :'document');
    """, text=True, capture_output=True, check=True, timeout=20)
    path = '/v1/company/data/proof-retention'
    previous = operator.call(path)
    active = operator.call(path, 'PUT', {'days': 7}, headers={'If-Match': str(previous['version'])})
    headers = {'If-Match': str(active['version'])}
    try:
        queued = operator.call(path + '/purge', 'POST', {}, headers=headers)
        test.assertEqual(queued['queued'], 2)
    finally:
        operator.call(path, 'PUT', {'days': previous['days']}, headers=headers)

