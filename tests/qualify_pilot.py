"""Measure authorized staging CRM and geocoder data without printing source records."""

import argparse
from collections import Counter, defaultdict
import csv
import json
from math import asin, cos, radians, sin, sqrt
import os
from pathlib import Path
import time
from urllib.parse import urlsplit
from uuid import UUID

from test_pilot import Client, unique


def percentile95(values):
    return round(sorted(values)[(95 * len(values) + 99) // 100 - 1] * 1000, 1)


def crm(client, connection_id, expected_file):
    with expected_file.open(encoding='utf-8-sig', newline='') as source:
        rows = list(csv.DictReader(source))
    expected = {row['source_record_id'].strip(): row['classification'].strip() for row in rows}
    if not expected or len(expected) != len(rows) or '' in expected or '' in expected.values():
        raise ValueError('Expected one distinct ID and classification per row')

    start = time.monotonic()
    job = client.call(f'/v1/connections/{connection_id}/sync-jobs', 'POST', key=unique(), expected=202)
    for _ in range(600):
        status = client.call(job['status_url'])
        if status['state'] == 'DONE':
            break
        if status['state'] in ('FAILED', 'CANCELLED', 'STALE'):
            raise SystemExit(f"Sync {status['state']}: {status.get('error_code') or 'check staging logs'}")
        time.sleep(1)
    else:
        raise SystemExit('Sync still running after 10 minutes')

    result = status['result']
    observed = {row['source_record_id']: row['classification'] for row in result['items']}
    counts = {
        'scope': result['scope'], 'expected': len(expected), 'observed': len(observed),
        'duplicate_rows': len(result['items']) - len(observed),
        'missing': len(expected.keys() - observed.keys()), 'extra': len(observed.keys() - expected.keys()),
        'classification_mismatch': sum(expected[key] != observed[key] for key in expected.keys() & observed.keys()),
        'seconds': round(time.monotonic() - start, 2),
    }
    print(json.dumps(counts, ensure_ascii=False))
    if counts['scope'] != 'ACCESSIBLE_RECORDS' or any(counts[key] for key in (
        'missing', 'extra', 'duplicate_rows', 'classification_mismatch'
    )):
        raise SystemExit(1)


def distance(lat_a, lon_a, lat_b, lon_b):
    dlat, dlon = radians(lat_b - lat_a), radians(lon_b - lon_a)
    haversine = sin(dlat / 2)**2 + cos(radians(lat_a)) * cos(radians(lat_b)) * sin(dlon / 2)**2
    return 12_742_000 * asin(sqrt(min(1, haversine)))


def addresses(client, sample_file, minimum, interval):
    with sample_file.open(encoding='utf-8-sig', newline='') as source:
        fixtures = [
            (str(UUID(row['delivery_id'])), row['segment'].strip(), float(row['lat']),
             float(row['lon']), float(row['radius_m']))
            for row in csv.DictReader(source)
        ]
    if len(fixtures) < minimum or len({row[0] for row in fixtures}) != len(fixtures):
        raise ValueError(f'Expected at least {minimum} distinct reference deliveries')
    if any(not segment or not (-90 <= lat <= 90 and -180 <= lon <= 180 and 0 < radius <= 500)
           for _, segment, lat, lon, radius in fixtures):
        raise ValueError('Invalid segment, coordinates or radius in the reference data')

    counts, times = defaultdict(Counter), []
    for delivery, segment, lat, lon, radius in fixtures:
        start = time.monotonic()
        candidates = client.call(f'/v1/deliveries/{delivery}/address-candidates')
        elapsed = time.monotonic() - start
        times.append(elapsed)
        tally = counts[segment]
        tally['total'] += 1
        if not candidates:
            tally['no_candidate'] += 1
        else:
            matches = [item for item in candidates if distance(lat, lon, item['lat'], item['lon']) <= radius]
            tally['top_candidate_in_radius'] += int(bool(matches) and candidates[0] in matches)
            tally['any_candidate_in_radius'] += int(bool(matches))
            tally['multiple_candidates_in_radius'] += int(len(matches) > 1)
            tally['top_house_number_match'] += int(candidates[0]['precision'] == 'house_number_match')
            tally['top_previous_pin'] += int(candidates[0]['precision'] == 'previously_confirmed')
        time.sleep(max(0, interval - elapsed))
    print(json.dumps({'total': len(fixtures), 'latency_ms_p95': percentile95(times), 'segments': counts},
                     ensure_ascii=False))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest='command', required=True)
    crm_parser = commands.add_parser('crm')
    crm_parser.add_argument('connection', type=UUID)
    crm_parser.add_argument('reference', type=Path)
    address_parser = commands.add_parser('addresses')
    address_parser.add_argument('reference', type=Path)
    address_parser.add_argument('--minimum', type=int, default=500)
    address_parser.add_argument('--interval', type=float, default=1.1)
    args = parser.parse_args()
    base = os.environ['RB_PILOT_BASE'].rstrip('/')
    url = urlsplit(base)
    if url.scheme != 'https' and not (url.scheme == 'http' and url.hostname in {'localhost', '127.0.0.1', '::1'}):
        parser.error('Use staging HTTPS or an isolated loopback test server')
    if not url.hostname or url.username is not None or url.path or url.query or url.fragment:
        parser.error('RB_PILOT_BASE must contain only the service origin')
    client = Client(os.environ['RB_PILOT_EMAIL'], os.environ['RB_PILOT_PASSWORD'], base=base)
    client.complete_mfa()
    if client.call('/v1/session')['demo']:
        parser.error('Use a non-demo staging tenant')
    if args.command == 'crm':
        crm(client, args.connection, args.reference)
    else:
        if args.minimum < 1 or args.interval < 0:
            parser.error('Expected a positive minimum and a nonnegative interval')
        addresses(client, args.reference, args.minimum, args.interval)


if __name__ == '__main__':
    main()
