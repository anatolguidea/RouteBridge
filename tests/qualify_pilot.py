"""Measure authorized staging CRM and geocoder data without printing source records."""

import argparse
from collections import Counter, defaultdict
import csv
from hashlib import sha256
import json
from math import asin, cos, isfinite, radians, sin, sqrt
import os
from pathlib import Path
import re
import time
from unicodedata import normalize
from urllib.error import HTTPError
from urllib.parse import urlencode, urlsplit
from urllib.request import Request, urlopen
from uuid import UUID

from test_pilot import Client, unique


def percentile95(values):
    return sorted(values)[(95 * len(values) + 99) // 100 - 1]


def crm_reference(expected_file):
    with expected_file.open(encoding='utf-8-sig', newline='') as source:
        reader = csv.DictReader(source)
        if not {'source_record_id', 'classification'} <= set(reader.fieldnames or ()):
            raise ValueError('Expected source_record_id and classification columns')
        expected = {}
        for row in reader:
            record = (row['source_record_id'] or '').strip()
            shipment = (row.get('delivery_key') or '').strip() or 'main'
            classification = (row['classification'] or '').strip()
            if not record or not classification or (record, shipment) in expected:
                raise ValueError('Expected a unique source_record_id and delivery_key with a classification for each row')
            expected[record, shipment] = classification
    if not expected:
        raise ValueError('Expected at least one CRM reference row')
    return expected


def crm_scan(client, connection_id, *, repeat_request=False, timeout=600):
    path = f'/v1/connections/{connection_id}/sync-jobs'
    key = unique()
    job = client.call(path, 'POST', key=key, expected=202)
    status_path = f"/v1/sync-jobs/{UUID(job['job_id'])}"
    if job['status_url'] != status_path:
        raise ValueError('The CRM sync job returned an invalid status URL')
    same_job = not repeat_request or client.call(path, 'POST', key=key, expected=202) == job
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        status = client.call(status_path)
        if status['state'] == 'DONE':
            if status['kind'] != 'CRM_SYNC' or not isinstance(status['result'], dict):
                raise ValueError('The completed job has no CRM scan report')
            return status['result'], job['job_id'], same_job
        if status['state'] in ('FAILED', 'CANCELLED', 'STALE'):
            raise SystemExit(f"CRM sync ended in {status['state']}. Check the staging sync journal.")
        time.sleep(1)
    raise SystemExit(f'CRM sync did not complete within {timeout} seconds. The job can continue in the sync journal.')


def crm_comparison(expected, result):
    rows = result['items']
    observed = {(row['source_record_id'], row.get('delivery_key', 'main')): row for row in rows}
    delivery_ids = [str(UUID(row['delivery_id'])) for row in rows if row.get('delivery_id')]
    return observed, {
        'duplicate_rows': len(rows) - len(observed),
        'duplicate_delivery_ids': len(delivery_ids) - len(set(delivery_ids)),
        'missing_delivery_ids': sum(row['classification'] in {'ready', 'blocked'} and not row.get('delivery_id')
                                    for row in rows),
        'missing': len(expected.keys() - observed.keys()),
        'extra': len(observed.keys() - expected.keys()),
        'classification_mismatch': sum(expected[key] != observed[key]['classification']
                                       for key in expected.keys() & observed.keys()),
        'incomplete_scan': result['scope'] != 'ACCESSIBLE_RECORDS' or result['total'] != len(rows),
    }


def crm_profile(client, connection_id):
    result = client.call(f'/v1/connections/{connection_id}/profile')
    if result['source_instance_id'] != str(connection_id) or not re.fullmatch('[a-f0-9]{64}', result['qualification_revision']):
        raise ValueError('The CRM profile returned an invalid identity or revision')
    version = {field: result[field] for field in ('profile', 'adapter_version', 'mapping_version', 'qualification_revision')}
    return version, result.get('qualification_blocker') is None


def crm(client, connection_id, expected_file, check_replay=False, write_job=None, sync_timeout=600):
    expected = crm_reference(expected_file)
    start = time.monotonic()
    version, eligible = crm_profile(client, connection_id)
    if not eligible:
        raise SystemExit('The CRM profile is blocked. Review the connection profile in RouteBridge.')
    result, job_id, same_job = crm_scan(client, connection_id, repeat_request=check_replay, timeout=sync_timeout)
    observed, problems = crm_comparison(expected, result)
    report = {'scope': result['scope'], 'expected': len(expected), 'observed': len(observed), **problems}
    for field in ('pages_scanned', 'objects_reconciled'):
        if field in result:
            report[field] = result[field]
    passed = not any(problems.values())
    if check_replay:
        report['same_job_for_repeated_request'] = same_job
        if passed and same_job:
            repeated, repeated_id, _ = crm_scan(client, connection_id, timeout=sync_timeout)
            repeated_rows, replay_problems = crm_comparison(expected, repeated)
            identity_changes = sum(observed[key].get('delivery_id') != repeated_rows[key].get('delivery_id')
                                   for key in observed.keys() & repeated_rows.keys()
                                   if expected.get(key) in {'ready', 'blocked'})
            report['replay'] = {'distinct_scan_job': job_id != repeated_id, 'delivery_identity_changes': identity_changes,
                                **replay_problems}
            for field in ('pages_scanned', 'objects_reconciled'):
                if field in repeated:
                    report['replay'][field] = repeated[field]
            passed = job_id != repeated_id and not identity_changes and not any(replay_problems.values())
        else:
            passed = False
    if write_job is not None:
        report['write_evidence'], outcome = crm_write_result(client, write_job)
        same_profile = (outcome.get('source_instance_id') == str(connection_id)
                        and outcome.get('qualification_revision') == version['qualification_revision'])
        report['write_evidence']['matches_profile_revision'] = same_profile
        passed = passed and same_profile and report['write_evidence']['provider_value_confirmed']
    current, still_eligible = crm_profile(client, connection_id)
    report['report_type'] = 'crm-qualification-v1'
    report['profile_version'] = version
    report['profile_unchanged'] = still_eligible and version == current
    report['passed'] = passed and report['profile_unchanged']
    report['seconds'] = round(time.monotonic() - start, 2)
    print(json.dumps(report, ensure_ascii=False))
    if not report['passed']:
        raise SystemExit(1)


def crm_write_result(client, job_id):
    status = client.call(f'/v1/sync-jobs/{job_id}')
    kind = status['kind']
    outcome = status.get('result') or {}
    if not isinstance(outcome, dict):
        raise ValueError('The CRM write returned an invalid outcome')
    applied = (kind == 'CRM_WRITE' and status['state'] == 'DONE' and status.get('outbox_state') == 'SENT'
               and outcome.get('applied') is True)
    return {'kind': kind, 'state': status['state'], 'outbox_state': status.get('outbox_state'),
            'provider_value_confirmed': applied}, outcome


def crm_write(client, job_id):
    counts, _ = crm_write_result(client, job_id)
    print(json.dumps(counts, ensure_ascii=False))
    if not counts['provider_value_confirmed']:
        raise SystemExit(1)


def crm_record(client, connection_id, report_file, state):
    content = report_file.read_bytes()
    report = json.loads(content)
    if (not isinstance(report, dict) or report.get('report_type') != 'crm-qualification-v1' or report.get('passed') is not True
            or report.get('same_job_for_repeated_request') is not True):
        raise SystemExit('Use a successful CRM qualification report that includes the replay check.')
    version, eligible = crm_profile(client, connection_id)
    if not eligible or report.get('profile_version') != version:
        raise SystemExit('The report belongs to a different or outdated CRM profile revision.')
    body = {'qualification': state, 'revision': version['qualification_revision'], 'evidence_sha256': sha256(content).hexdigest()}
    confirmed = client.call(f'/v1/connections/{connection_id}/qualification', 'PUT', body)
    if (confirmed['qualification'] != state or confirmed['qualification_revision'] != body['revision']
            or confirmed['qualification_evidence_sha256'] != body['evidence_sha256']):
        raise ValueError('RouteBridge did not confirm the submitted evidence')
    print(json.dumps(body, ensure_ascii=False))


def distance(lat_a, lon_a, lat_b, lon_b):
    dlat, dlon = radians(lat_b - lat_a), radians(lon_b - lon_a)
    haversine = sin(dlat / 2)**2 + cos(radians(lat_a)) * cos(radians(lat_b)) * sin(dlon / 2)**2
    return 12_742_000 * asin(sqrt(min(1, haversine)))


def address_reference(sample_file, minimum, *, paired=False):
    with sample_file.open(encoding='utf-8-sig', newline='') as source:
        reader = csv.DictReader(source)
        if not {'delivery_id', 'segment', 'lat', 'lon', 'radius_m'} <= set(reader.fieldnames or ()):
            raise ValueError('The address reference is missing required columns')
        fixtures = []
        for row in reader:
            delivery = str(UUID(row['delivery_id']))
            fixture = (delivery, row['segment'].strip(), float(row['lat']), float(row['lon']), float(row['radius_m']))
            if paired:
                candidate = (row.get('candidate_delivery_id') or '').strip() or delivery
                fixture += (str(UUID(candidate)),)
            fixtures.append(fixture)
    if len(fixtures) < minimum or len({row[0] for row in fixtures}) != len(fixtures):
        raise ValueError(f'Expected at least {minimum} distinct reference deliveries')
    if paired and len({row[5] for row in fixtures}) != len(fixtures):
        raise ValueError('Expected distinct candidate deliveries')
    if any(not segment or not (-90 <= lat <= 90 and -180 <= lon <= 180 and 0 < radius <= 500)
           for _, segment, lat, lon, radius, *_ in fixtures):
        raise ValueError('Invalid segment, coordinates or radius in the reference data')
    return fixtures


def address_observation(client, delivery, lat, lon, radius):
    start = time.monotonic()
    candidates = client.call(f'/v1/deliveries/{delivery}/address-candidates', expected={200, 400, 429, 503})
    elapsed = time.monotonic() - start
    if isinstance(candidates, dict):
        code = candidates['code']
        if code == 'STRUCTURED_ADDRESS_REQUIRED':
            return {'structured_address_required': 1}, elapsed, None
        return {'service_error': 1}, elapsed, code
    if not candidates:
        return {'no_candidate': 1}, elapsed, None
    matches = [item for item in candidates if distance(lat, lon, item['lat'], item['lon']) <= radius]
    top_in_radius = candidates[0] in matches
    precision = candidates[0]['precision']
    house_match = precision == 'house_number_match'
    return {
        'top_candidate_in_radius': int(top_in_radius),
        'any_candidate_in_radius': int(bool(matches)),
        'multiple_candidates_in_radius': int(len(matches) > 1),
        'top_house_number_match': int(house_match),
        'top_house_number_match_outside_radius': int(house_match and not top_in_radius),
        'top_previous_pin': int(precision == 'previously_confirmed'),
        'top_synthetic_pin': int(precision == 'synthetic_demo'),
    }, elapsed, None


def addresses(client, sample_file, minimum, interval):
    fixtures = address_reference(sample_file, minimum)
    counts, times = defaultdict(Counter), []
    errors = Counter()
    for delivery, segment, lat, lon, radius in fixtures:
        observation, elapsed, error = address_observation(client, delivery, lat, lon, radius)
        times.append(elapsed)
        tally = counts[segment]
        tally['total'] += 1
        observation.pop('top_synthetic_pin', None)
        tally.update(observation)
        if error:
            errors[error] += 1
        time.sleep(max(0, interval - elapsed))
    print(json.dumps({'total': len(fixtures), 'latency_ms_p95': round(1000 * percentile95(times), 1),
                      'service_errors': errors, 'segments': counts}, ensure_ascii=False))
    if errors:
        raise SystemExit(1)


def compare_addresses(baseline, candidate, sample_file, minimum, interval):
    fixtures = address_reference(sample_file, minimum, paired=True)
    counts = defaultdict(Counter)
    baseline_errors, candidate_errors = Counter(), Counter()
    baseline_times, candidate_times = [], []
    measured_addresses = set()
    for delivery, segment, lat, lon, radius, candidate_id in fixtures:
        start = time.monotonic()
        tally = counts[segment]
        tally['total'] += 1
        before_input = baseline.call(f'/v1/deliveries/{delivery}/detail')
        after_input = candidate.call(f'/v1/deliveries/{candidate_id}/detail')
        components = before_input['components']
        address_key = tuple(' '.join(normalize('NFC', components.get(key) or '').casefold().split())
                            for key in ('district', 'locality', 'street', 'house_number'))
        if (before_input['raw_text'], before_input['components']) != (after_input['raw_text'], after_input['components']):
            tally['address_mismatch'] += 1
        elif address_key in measured_addresses:
            tally['duplicate_address_pairs'] += 1
        else:
            before, before_elapsed, before_error = address_observation(baseline, delivery, lat, lon, radius)
            after, after_elapsed, after_error = address_observation(candidate, candidate_id, lat, lon, radius)
            if before_error:
                baseline_errors[before_error] += 1
            if after_error:
                candidate_errors[after_error] += 1
            if before_error or after_error:
                tally['service_error_pairs'] += 1
            elif any(result.get(key) for result in (before, after) for key in ('top_previous_pin', 'top_synthetic_pin')):
                tally['non_geocoder_pairs'] += 1
            elif before.get('structured_address_required') or after.get('structured_address_required'):
                tally['incomplete_address_pairs'] += 1
            else:
                measured_addresses.add(address_key)
                tally['compared'] += 1
                baseline_times.append(before_elapsed)
                candidate_times.append(after_elapsed)
                for metric in ('top_candidate_in_radius', 'any_candidate_in_radius',
                               'top_house_number_match_outside_radius', 'no_candidate'):
                    previous, current = before.get(metric, 0), after.get(metric, 0)
                    tally[f'baseline_{metric}'] += previous
                    tally[f'candidate_{metric}'] += current
                    tally[f'{metric}_added'] += int(current and not previous)
                    tally[f'{metric}_removed'] += int(previous and not current)
        time.sleep(max(0, interval - (time.monotonic() - start)))
    totals = Counter()
    for tally in counts.values():
        totals.update(tally)
    report = {'totals': totals, 'segments': counts,
              'baseline_service_errors': baseline_errors, 'candidate_service_errors': candidate_errors,
              'baseline_latency_ms_p95': round(1000 * percentile95(baseline_times), 1) if baseline_times else None,
              'candidate_latency_ms_p95': round(1000 * percentile95(candidate_times), 1) if candidate_times else None}
    print(json.dumps(report, ensure_ascii=False))
    if totals['compared'] < minimum or totals['address_mismatch'] or baseline_errors or candidate_errors:
        raise SystemExit(1)


def snap_addresses(base, sample_file, minimum, profile):
    fixtures = address_reference(sample_file, minimum)
    counts, distances = defaultdict(Counter), defaultdict(list)
    query = urlencode({'number': 1, 'radiuses': 150})
    for _, segment, lat, lon, _ in fixtures:
        tally = counts[segment]
        tally['total'] += 1
        request = Request(f'{base}/nearest/v1/{profile}/{lon},{lat}?{query}', headers={'User-Agent': 'RouteBridge qualification'})
        try:
            response = urlopen(request, timeout=15)
        except HTTPError as error:
            with error:
                if error.code == 400 and json.load(error).get('code') == 'NoSegment':
                    tally['no_road_within_150_m'] += 1
                    continue
            raise
        with response:
            result = json.load(response)
        if result['code'] != 'Ok' or len(result['waypoints']) != 1:
            raise ValueError('OSRM did not return one snapped waypoint')
        meters = result['waypoints'][0]['distance']
        if not 0 <= meters <= 150.1:
            raise ValueError('OSRM returned a waypoint beyond the requested snapping radius')
        distances[segment].append(meters)
        tally['snapped'] += 1
        tally['within_25_m'] += int(meters <= 25)
        tally['within_75_m'] += int(meters <= 75)
    for segment, values in distances.items():
        counts[segment]['distance_m_p95'] = round(percentile95(values), 1)
    print(json.dumps({'total': len(fixtures), 'profile': profile, 'snap_radius_m': 150, 'segments': counts}, ensure_ascii=False))


def staging_origin(prefix, parser):
    name = f'{prefix}_BASE'
    base = os.environ.get(name, '').rstrip('/')
    try:
        url = urlsplit(base)
        port = url.port
    except ValueError:
        parser.error(f'{name} must contain only the service origin')
    if url.scheme != 'https' and not (url.scheme == 'http' and url.hostname in {'localhost', '127.0.0.1', '::1'}):
        parser.error(f'{name} requires staging HTTPS or an isolated loopback test server')
    if not url.hostname or url.username is not None or url.path or url.query or url.fragment:
        parser.error(f'{name} must contain only the service origin')
    return base, (url.scheme, url.hostname.rstrip('.'), port or (443 if url.scheme == 'https' else 80))


def staging_client(base, prefix, parser):
    email, password = (os.environ.get(f'{prefix}_{name}') for name in ('EMAIL', 'PASSWORD'))
    if not email or not password:
        parser.error(f'Set {prefix}_EMAIL and {prefix}_PASSWORD in the authorized test environment')
    client = Client(email, password, base=base)
    client.complete_mfa()
    if client.call('/v1/session')['demo']:
        parser.error('Use a non-demo staging tenant')
    return client


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest='command', required=True)
    crm_parser = commands.add_parser('crm')
    crm_parser.add_argument('connection', type=UUID)
    crm_parser.add_argument('reference', type=Path)
    crm_parser.add_argument('--check-replay', action='store_true')
    crm_parser.add_argument('--write-job', type=UUID, help='Include a confirmed write from the same connection and profile revision')
    crm_parser.add_argument('--sync-timeout', type=int, default=600, metavar='SECONDS',
                            help='Wait this long for each full scan, including any replay')
    write_parser = commands.add_parser('crm-write')
    write_parser.add_argument('job', type=UUID)
    record_parser = commands.add_parser('crm-record')
    record_parser.add_argument('connection', type=UUID)
    record_parser.add_argument('report', type=Path)
    record_parser.add_argument('--state', required=True, choices=('fixture_verified', 'qualified'))
    address_parser = commands.add_parser('addresses')
    address_parser.add_argument('reference', type=Path)
    address_parser.add_argument('--minimum', type=int, default=500)
    address_parser.add_argument('--interval', type=float, default=1.1)
    comparison_parser = commands.add_parser('compare-addresses')
    comparison_parser.add_argument('reference', type=Path)
    comparison_parser.add_argument('--minimum', type=int, default=500)
    comparison_parser.add_argument('--interval', type=float, default=2.1)
    snap_parser = commands.add_parser('snap')
    snap_parser.add_argument('reference', type=Path)
    snap_parser.add_argument('--minimum', type=int, default=500)
    snap_parser.add_argument('--profile', default='driving')
    args = parser.parse_args()
    if args.command == 'crm' and args.sync_timeout < 1:
        parser.error('Expected a positive CRM synchronization timeout')
    if args.command == 'snap':
        base = os.environ['RB_OSRM_TEST_URL'].rstrip('/')
        url = urlsplit(base)
        if (args.minimum < 1 or not re.fullmatch(r'[A-Za-z0-9_-]+', args.profile) or not url.hostname
                or url.scheme not in {'http', 'https'} or url.username is not None or url.query or url.fragment):
            parser.error('Use a private OSRM URL, a valid profile and a positive minimum')
        snap_addresses(base, args.reference, args.minimum, args.profile)
        return
    if args.command in {'addresses', 'compare-addresses'} and (args.minimum < 1 or not isfinite(args.interval) or args.interval < 0):
        parser.error('Expected a positive minimum and a finite nonnegative interval')
    base, origin = staging_origin('RB_PILOT', parser)
    if args.command == 'compare-addresses':
        candidate_base, candidate_origin = staging_origin('RB_PILOT_CANDIDATE', parser)
        if candidate_origin == origin:
            parser.error('Use distinct staging origins for the baseline and the candidate')
    try:
        client = staging_client(base, 'RB_PILOT', parser)
        if args.command == 'crm':
            crm(client, args.connection, args.reference, args.check_replay, args.write_job, args.sync_timeout)
        elif args.command == 'crm-write':
            crm_write(client, args.job)
        elif args.command == 'crm-record':
            crm_record(client, args.connection, args.report, args.state)
        elif args.command == 'compare-addresses':
            candidate = staging_client(candidate_base, 'RB_PILOT_CANDIDATE', parser)
            compare_addresses(client, candidate, args.reference, args.minimum, args.interval)
        else:
            addresses(client, args.reference, args.minimum, args.interval)
    except (AssertionError, OSError, ValueError, KeyError, TypeError):
        raise SystemExit('Qualification request failed. Check the staging configuration and sync journal.') from None


if __name__ == '__main__':
    main()
