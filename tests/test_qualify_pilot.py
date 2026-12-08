import contextlib
from hashlib import sha256
import io
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import Mock, patch
from urllib.error import HTTPError
from uuid import uuid4

from qualify_pilot import addresses, compare_addresses, crm, crm_record, crm_scan, crm_write, snap_addresses


class CrmQualification(unittest.TestCase):
    def setUp(self):
        self.reference = Path(self.enterContext(TemporaryDirectory())) / 'crm.csv'
        self.output = self.enterContext(contextlib.redirect_stdout(io.StringIO()))
        self.client = Mock()
        self.connection = uuid4()
        self.profile = {'source_instance_id': str(self.connection), 'profile': 'bitrix-sale-orders', 'adapter_version': 1,
                        'mapping_version': 2, 'qualification_revision': 'a' * 64, 'qualification_blocker': None}

    def scan(self, rows, *, scope='ACCESSIBLE_RECORDS'):
        job = str(uuid4())
        return {'job_id': job, 'status_url': f'/v1/sync-jobs/{job}'}, {
            'state': 'DONE', 'kind': 'CRM_SYNC', 'result': {'scope': scope, 'total': len(rows), 'items': rows}
        }

    def test_replay_compares_shipments_without_disclosing_ids(self):
        self.reference.write_text('source_record_id,classification,delivery_key\n0042,ready,shipment:101\n'
                                  '0042,blocked,shipment:102\n0012,excluded,\n', encoding='utf-8')
        rows = [{'source_record_id': '0042', 'delivery_key': 'shipment:101', 'classification': 'ready',
                 'delivery_id': str(uuid4())},
                {'source_record_id': '0042', 'delivery_key': 'shipment:102', 'classification': 'blocked',
                 'delivery_id': str(uuid4())},
                {'source_record_id': '0012', 'classification': 'excluded'}]
        first, report = self.scan(rows)
        second, replay = self.scan(list(reversed(rows)))
        report['result']['pages_scanned'] = 410
        replay['result']['pages_scanned'] = 412
        report['result']['objects_reconciled'] = 2005
        replay['result']['objects_reconciled'] = 0
        self.client.call.side_effect = [self.profile, first, first, report, second, replay, self.profile]
        crm(self.client, self.connection, self.reference, check_replay=True)
        calls = self.client.call.call_args_list
        self.assertEqual(calls[1], calls[2])
        self.assertNotEqual(calls[1].kwargs['key'], calls[4].kwargs['key'])
        report = json.loads(self.output.getvalue())
        self.assertEqual(report['observed'], 3)
        self.assertEqual(report['pages_scanned'], 410)
        self.assertEqual(report['replay']['pages_scanned'], 412)
        self.assertEqual(report['objects_reconciled'], 2005)
        self.assertEqual(report['replay']['objects_reconciled'], 0)
        self.assertTrue(report['same_job_for_repeated_request'])
        self.assertTrue(report['replay']['distinct_scan_job'])
        self.assertEqual(report['replay']['delivery_identity_changes'], 0)
        self.assertTrue(report['profile_unchanged'])
        self.assertEqual(report['profile_version']['qualification_revision'], 'a' * 64)
        for fragment in ('0042', '0012', 'shipment:101', rows[0]['delivery_id'], first['job_id'], str(self.connection)):
            self.assertNotIn(fragment, self.output.getvalue())

    def test_stopping_the_qualification_wait_does_not_cancel_the_scan(self):
        job, _ = self.scan([])
        self.client.call.side_effect = [job, {'state': 'QUEUED'}]
        with patch('qualify_pilot.time.monotonic', side_effect=[0, 2, 12]), patch('qualify_pilot.time.sleep'):
            with self.assertRaisesRegex(SystemExit, 'within 12 seconds'):
                crm_scan(self.client, self.connection, timeout=12)
        self.assertEqual(self.client.call.call_count, 2)

    def test_legacy_reference_detects_duplicate_rows_and_delivery_ids(self):
        self.reference.write_text('source_record_id,classification\n0042,ready\n', encoding='utf-8')
        row = {'source_record_id': '0042', 'classification': 'ready', 'delivery_id': str(uuid4())}
        self.client.call.side_effect = [self.profile, *self.scan([row, row], scope='CHANGED_RECORDS'), self.profile]
        with self.assertRaisesRegex(SystemExit, '1'):
            crm(self.client, self.connection, self.reference)
        report = json.loads(self.output.getvalue())
        self.assertEqual(report['duplicate_rows'], 1)
        self.assertEqual(report['duplicate_delivery_ids'], 1)
        self.assertTrue(report['incomplete_scan'])

    def test_detects_delivery_recreated_between_full_scans(self):
        self.reference.write_text('source_record_id,classification\n0042,ready\n', encoding='utf-8')
        row = {'source_record_id': '0042', 'classification': 'ready', 'delivery_id': str(uuid4())}
        first, report = self.scan([row])
        replay, changed = self.scan([{**row, 'delivery_id': str(uuid4())}])
        self.client.call.side_effect = [self.profile, first, first, report, replay, changed, self.profile]
        with self.assertRaisesRegex(SystemExit, '1'):
            crm(self.client, self.connection, self.reference, check_replay=True)
        self.assertEqual(json.loads(self.output.getvalue())['replay']['delivery_identity_changes'], 1)

    def test_matching_scan_fails_if_the_profile_changes_during_qualification(self):
        self.reference.write_text('source_record_id,classification\n0042,ready\n', encoding='utf-8')
        row = {'source_record_id': '0042', 'classification': 'ready', 'delivery_id': str(uuid4())}
        remapped = {**self.profile, 'mapping_version': 3, 'qualification_revision': 'b' * 64}
        self.client.call.side_effect = [self.profile, *self.scan([row]), remapped]
        with self.assertRaisesRegex(SystemExit, '1'):
            crm(self.client, self.connection, self.reference)
        report = json.loads(self.output.getvalue())
        self.assertEqual(report['missing'], 0)
        self.assertFalse(report['profile_unchanged'])

    def test_write_evidence_must_match_both_connection_and_revision(self):
        self.reference.write_text('source_record_id,classification\n0042,ready\n', encoding='utf-8')
        row = {'source_record_id': '0042', 'classification': 'ready', 'delivery_id': str(uuid4())}
        job = uuid4()
        outcomes = (
            {'source_instance_id': str(self.connection), 'qualification_revision': 'a' * 64},
            {'source_instance_id': str(self.connection), 'qualification_revision': 'b' * 64},
            {'source_instance_id': str(uuid4()), 'qualification_revision': 'a' * 64},
            {},
        )
        for case, outcome in enumerate(outcomes):
            with self.subTest(case=case):
                self.output.truncate(0)
                self.output.seek(0)
                status = {'kind': 'CRM_WRITE', 'state': 'DONE', 'outbox_state': 'SENT', 'result': {'applied': True, **outcome}}
                self.client.call.side_effect = [self.profile, *self.scan([row]), status, self.profile]
                if case == 0:
                    crm(self.client, self.connection, self.reference, write_job=job)
                else:
                    with self.assertRaisesRegex(SystemExit, '1'):
                        crm(self.client, self.connection, self.reference, write_job=job)
                evidence = json.loads(self.output.getvalue())['write_evidence']
                self.assertTrue(evidence['provider_value_confirmed'])
                self.assertEqual(evidence['matches_profile_revision'], case == 0)
                self.assertNotIn(str(self.connection), self.output.getvalue())
                self.assertNotIn(str(job), self.output.getvalue())

    def test_record_uses_the_exact_report_bytes_and_reviewed_revision(self):
        self.reference.write_text('source_record_id,classification\n0042,ready\n', encoding='utf-8')
        row = {'source_record_id': '0042', 'classification': 'ready', 'delivery_id': str(uuid4())}
        first, observed = self.scan([row])
        replay, repeated = self.scan([row])
        self.client.call.side_effect = [self.profile, first, first, observed, replay, repeated, self.profile]
        crm(self.client, self.connection, self.reference, check_replay=True)
        report_file = self.reference.with_suffix('.json')
        report_file.write_bytes(self.output.getvalue().encode('utf-8'))
        digest = sha256(report_file.read_bytes()).hexdigest()
        self.client.reset_mock()
        self.output.truncate(0)
        self.output.seek(0)
        self.client.call.side_effect = [self.profile, {**self.profile, 'qualification': 'fixture_verified',
                                                       'qualification_evidence_sha256': digest}]
        crm_record(self.client, self.connection, report_file, 'fixture_verified')
        body = {'qualification': 'fixture_verified', 'revision': 'a' * 64, 'evidence_sha256': digest}
        self.client.call.assert_called_with(f'/v1/connections/{self.connection}/qualification', 'PUT', body)
        self.assertEqual(json.loads(self.output.getvalue()), body)

        self.client.reset_mock()
        self.client.call.side_effect = [{**self.profile, 'qualification_revision': 'b' * 64}]
        with self.assertRaisesRegex(SystemExit, 'outdated'):
            crm_record(self.client, self.connection, report_file, 'fixture_verified')
        self.client.call.assert_called_once_with(f'/v1/connections/{self.connection}/profile')

    def test_write_check_requires_provider_confirmation(self):
        job = uuid4()
        self.client.call.return_value = {'kind': 'CRM_WRITE', 'state': 'DONE', 'outbox_state': 'SUPERSEDED',
                                         'result': {'applied': False}}
        with self.assertRaisesRegex(SystemExit, '1'):
            crm_write(self.client, job)
        self.assertFalse(json.loads(self.output.getvalue())['provider_value_confirmed'])
        self.output.truncate(0)
        self.output.seek(0)
        self.client.call.return_value.update(outbox_state='SENT', result={'applied': True})
        crm_write(self.client, job)
        self.client.call.assert_called_with(f'/v1/sync-jobs/{job}')
        self.assertTrue(json.loads(self.output.getvalue())['provider_value_confirmed'])


class AddressQualification(unittest.TestCase):
    def setUp(self):
        folder = self.enterContext(TemporaryDirectory())
        self.reference = Path(folder) / 'reference.csv'
        self.reference.write_text(f'delivery_id,segment,lat,lon,radius_m\n{uuid4()},sate,47.3,27.9,75\n', encoding='utf-8')
        self.output = self.enterContext(contextlib.redirect_stdout(io.StringIO()))

    def paired_references(self, count):
        pairs = [(str(uuid4()), str(uuid4())) for _ in range(count)]
        self.reference.write_text('delivery_id,candidate_delivery_id,segment,lat,lon,radius_m\n' +
                                  ''.join(f'{a},{b},sate,47.3,27.9,75\n' for a, b in pairs), encoding='utf-8')
        return pairs

    @staticmethod
    def detail(house='42'):
        return {'raw_text': 'Test private point ' + house, 'components': {'locality': 'Example', 'street': 'Main', 'house_number': house}}

    def test_house_number_match_is_measured_separately_from_position(self):
        client = Mock()
        client.call.return_value = [
            {'lat': 47.31, 'lon': 27.9, 'precision': 'house_number_match'},
            {'lat': 47.3, 'lon': 27.9, 'precision': 'review_required'},
        ]
        addresses(client, self.reference, minimum=1, interval=0)
        counts = json.loads(self.output.getvalue())['segments']['sate']
        self.assertEqual(counts['top_house_number_match_outside_radius'], 1)
        self.assertEqual(counts['top_candidate_in_radius'], 0)
        self.assertEqual(counts['any_candidate_in_radius'], 1)

    def test_a_geocoder_error_does_not_look_like_missing_coverage(self):
        client = Mock()
        client.call.return_value = {'code': 'GEOCODER_UNAVAILABLE'}
        with self.assertRaisesRegex(SystemExit, '1'):
            addresses(client, self.reference, minimum=1, interval=0)
        report = json.loads(self.output.getvalue())
        self.assertEqual(report['service_errors'], {'GEOCODER_UNAVAILABLE': 1})
        self.assertNotIn('no_candidate', report['segments']['sate'])

    def test_address_comparison_reports_gains_and_losses_on_the_same_inputs(self):
        pairs = self.paired_references(2)
        hit = [{'lat': 47.3, 'lon': 27.9, 'precision': 'house_number_match', 'label': 'Private provider label'}]
        baseline = Mock()
        baseline.call.side_effect = [self.detail('1'), [], self.detail('2'), hit]
        candidate = Mock()
        candidate.call.side_effect = [self.detail('1'), hit, self.detail('2'), []]
        compare_addresses(baseline, candidate, self.reference, minimum=2, interval=0)

        self.assertEqual(baseline.call.call_args_list[0].args[0], f'/v1/deliveries/{pairs[0][0]}/detail')
        self.assertEqual(candidate.call.call_args_list[0].args[0], f'/v1/deliveries/{pairs[0][1]}/detail')
        report = json.loads(self.output.getvalue())
        self.assertEqual(report['totals']['compared'], 2)
        self.assertEqual(report['totals']['top_candidate_in_radius_added'], 1)
        self.assertEqual(report['totals']['top_candidate_in_radius_removed'], 1)
        self.assertEqual(report['totals']['any_candidate_in_radius_added'], 1)
        self.assertEqual(report['totals']['any_candidate_in_radius_removed'], 1)
        self.assertNotIn(pairs[0][0], self.output.getvalue())
        self.assertNotIn(pairs[0][1], self.output.getvalue())
        self.assertNotIn('Test private point', self.output.getvalue())
        self.assertNotIn('Private provider label', self.output.getvalue())

    def test_address_mismatch_is_excluded_before_sending_a_geocoder_request(self):
        self.paired_references(1)
        baseline, candidate = Mock(), Mock()
        baseline.call.return_value = self.detail('1')
        candidate.call.return_value = self.detail('2')
        with self.assertRaisesRegex(SystemExit, '1'):
            compare_addresses(baseline, candidate, self.reference, minimum=1, interval=0)
        report = json.loads(self.output.getvalue())
        self.assertEqual(report['totals']['address_mismatch'], 1)
        self.assertIsNone(report['baseline_latency_ms_p95'])
        self.assertEqual(baseline.call.call_count, 1)
        self.assertEqual(candidate.call.call_count, 1)

    def test_reused_pins_and_duplicate_structured_addresses_do_not_count_toward_the_minimum(self):
        self.paired_references(3)
        baseline, candidate = Mock(), Mock()
        pin = [{'lat': 47.3, 'lon': 27.9, 'precision': 'previously_confirmed'}]
        baseline.call.side_effect = [self.detail('1'), [], self.detail('1'), self.detail('2'), pin]
        candidate.call.side_effect = [self.detail('1'), [], self.detail('1'), self.detail('2'), []]
        with self.assertRaisesRegex(SystemExit, '1'):
            compare_addresses(baseline, candidate, self.reference, minimum=3, interval=0)
        counts = json.loads(self.output.getvalue())['totals']
        self.assertEqual(counts['compared'], 1)
        self.assertEqual(counts['duplicate_address_pairs'], 1)
        self.assertEqual(counts['non_geocoder_pairs'], 1)

    def test_service_error_in_the_baseline_is_not_reported_as_a_gain(self):
        self.paired_references(1)
        baseline, candidate = Mock(), Mock()
        baseline.call.side_effect = [self.detail(), {'code': 'GEOCODER_UNAVAILABLE'}]
        candidate.call.side_effect = [self.detail(), [{'lat': 47.3, 'lon': 27.9, 'precision': 'house_number_match'}]]
        with self.assertRaisesRegex(SystemExit, '1'):
            compare_addresses(baseline, candidate, self.reference, minimum=1, interval=0)
        report = json.loads(self.output.getvalue())
        self.assertEqual(report['baseline_service_errors'], {'GEOCODER_UNAVAILABLE': 1})
        self.assertEqual(report['totals']['service_error_pairs'], 1)
        self.assertNotIn('top_candidate_in_radius_added', report['totals'])

    def test_osrm_no_segment_is_counted_with_the_same_radius_used_in_planning(self):
        failure = HTTPError('http://osrm.invalid/nearest', 400, 'Bad Request', {}, io.BytesIO(b'{"code":"NoSegment"}'))
        with patch('qualify_pilot.urlopen', side_effect=failure) as request:
            snap_addresses('http://osrm.invalid', self.reference, minimum=1, profile='driving')
        self.assertIn('radiuses=150', request.call_args.args[0].full_url)
        counts = json.loads(self.output.getvalue())['segments']['sate']
        self.assertEqual(counts, {'total': 1, 'no_road_within_150_m': 1})
