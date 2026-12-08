"""End-to-end contract tests against an isolated RouteBridge demo deployment."""

import base64
import concurrent.futures
import csv
import datetime as dt
from getpass import getpass
import hashlib
import http.cookiejar
import json
import os
from pathlib import Path
import struct
import subprocess
import sys
import time
import unittest
import urllib.error
import urllib.parse
import urllib.request
import uuid
import zlib

BASE = os.environ.get("RB_TEST_BASE")
DEMO_PASSWORD = "RouteBridge!Demo2026"
PNG = base64.b64decode(
    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aYrkAAAAASUVORK5CYII="
)


def signature_png(mark):
    def chunk(name, data):
        return struct.pack('>I', len(data)) + name + data + struct.pack('>I', zlib.crc32(name + data))

    width, height = 24, 16
    rows = bytearray()
    for y in range(height):
        rows.append(0)
        rows.extend(30 if mark and (x == 6 + y or y == 10 and 3 <= x <= 15) else 255 for x in range(width))
    return (b'\x89PNG\r\n\x1a\n' + chunk(b'IHDR', struct.pack('>IIBBBBB', width, height, 8, 0, 0, 0, 0))
            + chunk(b'IDAT', zlib.compress(rows, level=0)) + chunk(b'IEND', b''))


class Client:
    def __init__(self, email=None, password=DEMO_PASSWORD, bearer=None, base=BASE):
        self.base = base
        self.bearer = bearer
        self.opener = urllib.request.build_opener(
            urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar())
        )
        self.csrf = None
        if email:
            for retry in range(2):
                response_headers = {}
                response = self.call("/v1/session/login", "POST", urllib.parse.urlencode({
                    "username": email, "password": password,
                }).encode(), headers={"Content-Type": "application/x-www-form-urlencoded"},
                    expected={204, 429}, response_headers=response_headers)
                if response is None:
                    break
                if retry or response.get("code") != "RATE_LIMITED":
                    raise AssertionError("Login rate limit persisted", response)
                delay = response_headers.get("retry-after", "60")
                time.sleep(min(60, max(1, int(delay))) if delay.isdecimal() else 60)
            self.csrf = None

    def complete_mfa(self):
        path = "/v1/session/mfa"
        state = self.call(path)["state"]
        if state == "READY":
            return
        if state != "VERIFY":
            raise SystemExit(f"MFA state {state}. Complete enrollment in RouteBridge and sign in again.")
        if not sys.stdin.isatty():
            raise SystemExit("Use an interactive terminal to enter the one-time authenticator code.")
        code = getpass("RouteBridge authenticator code: ").strip()
        if len(code) != 6 or not code.isascii() or not code.isdigit():
            raise SystemExit("Enter the six-digit code from the authenticator.")
        self.call(path + "/verify", "POST", {"code": code}, expected=204)
        self.csrf = None

    def call(self, path, method="GET", body=None, *, key=None, headers=None, expected=200, raw=False, response_headers=None):
        headers = dict(headers or {})
        if self.bearer:
            headers["Authorization"] = "Bearer " + self.bearer
        elif method not in ("GET", "HEAD"):
            if self.csrf is None:
                self.csrf = self.call("/v1/session/csrf")
            headers[self.csrf["header"]] = self.csrf["token"]
        if key:
            headers["Idempotency-Key"] = key
        if body is not None and not isinstance(body, bytes):
            body = json.dumps(body).encode()
            headers.setdefault("Content-Type", "application/json")
        request = urllib.request.Request(self.base + path, data=body, method=method, headers=headers)
        try:
            response = self.opener.open(request, timeout=40)
        except urllib.error.HTTPError as error:
            response = error
        with response:
            value = response.read()
            if response.status not in ({expected} if isinstance(expected, int) else expected):
                raise AssertionError((method, path, response.status, expected, value[:700]))
            if response_headers is not None:
                response_headers.update((name.lower(), value) for name, value in response.headers.items())
        return (value if raw else json.loads(value)) if value else None

    def job(self, response, timeout=35):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            result = self.call(response["status_url"])
            if result["state"] in ("DONE", "FAILED", "STALE", "CANCELLED"):
                if result["state"] != "DONE":
                    raise AssertionError(result)
                return result
            time.sleep(.25)
        raise AssertionError("Job did not finish " + repr(response))


def unique():
    return uuid.uuid4().hex


def object_id():
    return str(uuid.uuid4())


def row(external, day, revision=1, **extra):
    return {
        "source_record_id": external, "delivery_key": "main", "source_revision": revision,
        "source_updated_at": dt.datetime.now(dt.timezone.utc).isoformat(), "operation": "upsert",
        "mode": "full_snapshot", "delivery_date": day, "source_status": "ready_for_delivery",
        "address": {"raw_text": "Synthetic test address", "country_code": "MD"},
        "weight_grams": 5000, **extra,
    }


def batch(*items):
    return {"schema_version": "1.0", "items": items}


@unittest.skipUnless(BASE, "Set RB_TEST_BASE to an isolated seeded environment")
class Pilot(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.owner = Client("dispecer@demo.routebridge.local")
        cls.driver = Client("curier1@demo.routebridge.local")
        cls.other_driver = Client("curier2@demo.routebridge.local")
        cls.run_id = unique()[:10]
        cls.day = (dt.date.today() + dt.timedelta(days=30 + int(cls.run_id[:4], 16) % 3650)).isoformat()
        cls.connection = cls.owner.call("/v1/connections", "POST", {"provider": "API", "name": "IT " + cls.run_id})
        cls.source = Client(bearer=cls.connection["api_key"])

    def submit(self, *items):
        return self.source.job(self.source.call("/v1/import-batches", "POST", batch(*items), key=unique(), expected=202))

    def daily(self):
        return self.owner.call("/v1/deliveries?date=" + self.day + "&limit=200")["items"]

    def test_01_import_retries_versions_and_distinct_ids(self):
        first, second = "it-A-" + self.run_id, "it-B-" + self.run_id
        sample = row(first, self.day, 2, cod={"amount_minor": 45000, "currency": "MDL"},
                     window={"start":"10:00","end":"16:00"},window_rule="service_end")
        request = batch(sample, row(second, self.day), row("invalid-" + self.run_id, self.day, weight_grams=None))
        key = unique()
        accepted = self.source.call("/v1/import-batches", "POST", request, key=key, expected=202)
        replay = self.source.call("/v1/import-batches", "POST", request, key=key, expected=202)
        self.assertEqual(accepted, replay)
        error = self.source.call("/v1/import-batches", "POST", batch(sample), key=key, expected=409)
        self.assertEqual(error["code"], "IDEMPOTENCY_CONFLICT")
        imported = self.source.job(accepted)["result"]
        self.assertEqual(imported["total"], 3)
        self.assertEqual(imported["results"], {"created": 3})
        stale = self.submit(row(first, self.day, 1, weight_grams=9000))["result"]["items"][0]
        self.assertEqual(stale["code"], "STALE_SOURCE_REVISION")
        conflict = self.submit(row(first, self.day, 2, weight_grams=6000))["result"]["items"][0]
        self.assertEqual(conflict["code"], "SOURCE_VERSION_CONFLICT")
        daily = {item["external_id"]: item for item in self.daily()}
        self.assertNotEqual(daily[first]["id"], daily[second]["id"])
        self.assertIn("WEIGHT_REQUIRED", daily["invalid-" + self.run_id]["issues"])
        self.assertEqual(daily[first]["weight_grams"], 5000)
        for external, pin in [(first, (47.0225, 28.8379)), (second, (47.0285, 28.8253))]:
            item = daily[external]
            url = "/v1/deliveries/" + item["id"] + "/address-confirmations"
            invalid = self.owner.call(url, "POST", {"lat": pin[1], "lon": pin[0]},
                                      headers={"If-Match": str(item["version"])}, expected=400)
            self.assertEqual(invalid["code"], "OUT_OF_SERVICE_AREA")
            confirmed = self.owner.call(url, "POST", {"lat": pin[0], "lon": pin[1]},
                                         headers={"If-Match": str(item["version"])})
            self.assertEqual(confirmed["eligibility_state"], "ready")

    def test_02_planning_staleness_exclusivity_execution_and_cash(self):
        fleet = self.owner.call("/v1/fleet?date=" + self.day)
        driver = next(item for item in fleet["drivers"] if item["name"] == "Mihai Rusu")
        self.owner.call("/v1/fleet/shifts", "POST", {
            "shift_date": self.day, "driver_id": driver["id"], "vehicle_id": fleet["vehicles"][0]["id"],
            "start_time": "08:00", "end_time": "18:00", "break_start": "12:00", "break_seconds": 1800,
        })
        body = {"date": self.day, "depot_id": fleet["depots"][0]["id"], "search_budget_seconds": 1}
        inputs_path = '/v1/planning-inputs?date=' + self.day
        available = self.owner.call(inputs_path)
        self.assertEqual((available['stop_count'], available['shift_count']), (2,1))
        self.driver.call(inputs_path, expected=403)
        def calculate():
            latest = self.owner.call(inputs_path)
            return self.owner.job(self.owner.call("/v1/planning-jobs", "POST",
                {**body, 'inputs_token': latest['inputs_token']}, key=unique(), expected=202))

        observed = {**body, 'inputs_token': available['inputs_token']}
        start_key = unique()
        accepted = self.owner.call('/v1/planning-jobs', 'POST', observed, key=start_key, expected=202)
        stale = self.owner.job(accepted)
        self.assertEqual(self.owner.call(inputs_path)['inputs_token'], available['inputs_token'])
        self.submit(row('it-B-'+self.run_id,self.day,revision=2,
                        address={'raw_text':'Updated synthetic test address','country_code':'MD'}))
        sample = next(item for item in self.daily() if item["external_id"] == "it-B-" + self.run_id)
        self.owner.call("/v1/deliveries/" + sample["id"] + "/address-confirmations", "POST",
                        {"lat": 47.038, "lon": 28.8247}, headers={"If-Match": str(sample["version"])})
        latest = self.owner.call(inputs_path)
        self.assertNotEqual(latest['inputs_token'], available['inputs_token'])
        self.assertEqual((latest['stop_count'], latest['shift_count']), (2, 1))
        self.assertEqual(self.owner.call('/v1/planning-jobs', 'POST', observed, key=start_key, expected=202), accepted)
        rejected_key = unique()
        rejected = self.owner.call('/v1/planning-jobs', 'POST', observed, key=rejected_key, expected=409)
        self.assertEqual(rejected['code'], 'PLANNING_INPUTS_CHANGED')
        manual = {'date': self.day, 'depot_id': body['depot_id'], 'inputs_token': available['inputs_token'],
                  'manual_routes': [{'vehicle': available['shifts'][0]['id'],
                                     'stop_ids': [stop['id'] for stop in available['stops']]}]}
        rejected = self.owner.call('/v1/planning-jobs', 'POST', manual, key=rejected_key, expected=409)
        self.assertEqual(rejected['code'], 'PLANNING_INPUTS_CHANGED')
        rejected = self.owner.call('/v1/planning-jobs', 'POST', {**observed, 'inputs_token': 'x'},
                                   key=rejected_key, expected=400)
        self.assertEqual(rejected['code'], 'INVALID_INPUTS_TOKEN')
        jobs = self.owner.call('/v1/planning-jobs?date=' + self.day)['items']
        self.assertEqual([item['id'] for item in jobs], [stale['id']])
        stale_route = stale['result']['routes'][0]
        stale_edit = self.owner.call('/v1/plans/' + stale['id'] + '/draft', 'PUT', {'routes': [{
            'vehicle': stale_route['vehicle'], 'stop_ids': [visit['id'] for visit in stale_route['stops']],
        }]}, headers={'If-Match': str(stale['draft_revision'])}, expected=409)
        self.assertEqual(stale_edit['code'], 'PLAN_STALE')
        self.assertEqual(stale_edit['details']['changed_deliveries'], [sample['id']])
        current = self.owner.call('/v1/planning-jobs/' + stale['id'])
        self.assertEqual(current['draft_revision'], stale['draft_revision'])
        self.assertEqual(current['result'], stale['result'])
        denied = self.owner.call("/v1/plans/" + stale["id"] + "/publish", "POST", {}, key=unique(), expected=409)
        self.assertEqual(denied["code"], "PLAN_STALE")
        self.assertEqual(stale['snapshot']['review']['stops'][sample['id']]['raw_text'],'Synthetic test address')

        first, second = calculate(), calculate()
        self.assertEqual(len(first["result"]["routes"][0]["stops"]), 2)
        proposed = first["result"]["routes"][0]
        display = first['snapshot']['review']
        self.assertEqual(display['depot_name'], fleet['depots'][0]['name'])
        self.assertEqual(display['shifts'][proposed['vehicle']]['driver_name'], 'Mihai Rusu')
        self.assertEqual({data['external_id'] for data in display['stops'].values()},
                         {'it-A-'+self.run_id,'it-B-'+self.run_id})
        self.assertEqual(display['stops'][sample['id']]['raw_text'],'Updated synthetic test address')
        self.assertEqual(next(row['window_rule'] for row in display['stops'].values()
                              if row['external_id']=='it-A-'+self.run_id),'service_end')
        draft = self.owner.call("/v1/plans/" + first["id"] + "/draft", "PUT", {"routes": [{
            "vehicle": proposed["vehicle"], "stop_ids": [visit["id"] for visit in proposed["stops"]],
        }]}, headers={"If-Match": str(first["draft_revision"])})
        self.assertEqual(draft["draft_revision"], first["draft_revision"] + 1)
        self.assertEqual(draft['snapshot']['review'], display)
        conflict = self.owner.call('/v1/plans/' + first['id'] + '/draft', 'PUT', {'routes': [{
            'vehicle': proposed['vehicle'], 'stop_ids': [visit['id'] for visit in reversed(proposed['stops'])],
        }]}, headers={'If-Match': str(first['draft_revision'])}, expected=412)
        self.assertEqual(conflict['code'], 'VERSION_MISMATCH')
        self.assertEqual(conflict['details']['current_version'], draft['draft_revision'])
        self.assertEqual(self.owner.call('/v1/planning-jobs/' + first['id'])['result'], draft['result'])
        compared = self.owner.call("/v1/reports/plan-comparison?baseline=" + second["id"] + "&proposal=" + first["id"])
        self.assertEqual(compared["baseline"]["stops"], compared["proposal"]["stops"])
        self.owner.call("/v1/reports/plan-comparison?baseline=" + stale["id"] + "&proposal=" + first["id"], expected=409)
        def publish(plan):
            client = Client("dispecer@demo.routebridge.local")
            key = unique()
            route = "/v1/plans/" + plan["id"] + "/publish"
            body = {"draft_revision": plan["draft_revision"], "leave_new_in_backlog": True}
            try:
                response = client.call(route, "POST", body, key=key)
                self.assertEqual(client.call(route, "POST", body, key=key), response)
                return "PUBLISHED"
            except AssertionError as error:
                if "'PLAN_STALE'" in str(error) or "PLAN_STALE" in str(error):
                    return "PLAN_STALE"
                raise
        with concurrent.futures.ThreadPoolExecutor() as pool:
            statuses = list(pool.map(publish, [draft, second]))
        self.assertEqual(sorted(statuses), ["PLAN_STALE", "PUBLISHED"])
        allocated = self.owner.call(inputs_path)
        self.assertEqual((allocated['stop_count'], allocated['shift_count']), (0,0))

        original = self.driver.call("/v1/driver/routes?date=" + self.day)["items"][0]
        self.owner.call("/v1/dispatch/routes/" + original["id"] + "/withdraw", "POST", {}, expected=204)
        replacement = calculate()
        self.owner.call("/v1/plans/" + replacement["id"] + "/publish", "POST",
                        {"draft_revision": replacement["draft_revision"]}, key=unique())
        route = self.driver.call("/v1/driver/routes?date=" + self.day)["items"][0]
        self.assertEqual(original["series_id"], route["series_id"])
        self.assertGreater(route["version"], original["version"])
        self.assertEqual(route["plan_revision"], replacement["draft_revision"])
        self.assertEqual(self.other_driver.call("/v1/driver/routes?date=" + self.day)["items"], [])
        execution_path = "/v1/dispatch/execution?date=" + self.day
        headers = {}
        before = self.owner.call(execution_path, response_headers=headers)
        before_route = next(item for item in before["items"] if item["id"] == route["id"])
        self.assertIsNone(before_route["last_courier_event_at"])
        self.assertIn("no-store", {directive.strip() for directive in headers["cache-control"].split(",")})
        self.driver.call(execution_path, expected=403)
        stop = next(item for item in route["stops"] if item["cod_minor"])
        device = object_id()
        events = []
        for sequence, kind in enumerate(["DOWNLOADED", "ACCEPTED", "LOADED", "DELIVERED"], 1):
            info = {"event_id": object_id(), "type": kind, "route_id": route["id"], "route_version": route["version"],
                    "sequence": sequence, "occurred_at": dt.datetime.now(dt.timezone.utc).isoformat()}
            if kind == "DELIVERED":
                info.update(stop_id=stop["id"], delivery_id=stop["delivery_id"], attempt_id=object_id(),
                            cash_minor=45000, currency="MDL")
                info["occurred_at"] = (dt.datetime.now(dt.timezone.utc) - dt.timedelta(hours=2)).isoformat()
            events.append(info)
        key = unique()
        submitted = {"device_id": device, "events": events}
        result = self.driver.call("/v1/driver/event-batches", "POST", submitted, key=key)
        self.assertTrue(all(item["status"] == "ACCEPTED" for item in result["items"]), result)
        self.assertEqual(result, self.driver.call("/v1/driver/event-batches", "POST", submitted, key=key))
        self.assertEqual(result, self.driver.call("/v1/driver/event-batches", "POST", submitted, key=unique()))
        self.driver.call("/v1/driver/event-batches", "POST", {"device_id": device, "events": events[:1]}, key=key, expected=409)
        late = {**events[-1], "event_id": object_id(), "attempt_id": object_id(), "sequence": 5}
        conflict = self.driver.call("/v1/driver/event-batches", "POST", {"device_id": device, "events": [late]}, key=unique())
        self.assertEqual(conflict["items"][0]["status"], "RECONCILE")
        review = self.owner.call("/v1/dispatch/reconciliation/" + late["event_id"] + "/review", "POST",
                                 {"disposition": "DUPLICATE", "note": "Synthetic second attempt"})
        self.assertEqual(review["disposition"], "DUPLICATE")
        after = self.owner.call(execution_path)
        after_route = next(item for item in after["items"] if item["id"] == route["id"])
        last_event = dt.datetime.fromisoformat(after_route["last_courier_event_at"])
        self.assertGreater(last_event, dt.datetime.fromisoformat(events[-1]["occurred_at"]) + dt.timedelta(hours=1))
        self.assertGreaterEqual(last_event, dt.datetime.fromisoformat(before["checked_at"]))
        self.assertGreaterEqual(dt.datetime.fromisoformat(after["checked_at"]), last_event)
        self.assertTrue(any(row["id"] == stop["id"] and row["attempt_outcome"] == "delivered" for row in after_route["stops"]))
        self.assertTrue(any(row["event_id"] == late["event_id"] and row["disposition"] == "DUPLICATE"
                            for row in after["reconciliation"]))
        history = self.owner.call('/v1/deliveries/' + stop['delivery_id'] + '/history')['items']
        attempt = next(entry for entry in history if entry['kind'] == 'DELIVERY_ATTEMPT')
        self.assertEqual(attempt['details']['outcome'], 'delivered')
        self.assertTrue(attempt['actor'])
        self.assertLess(dt.datetime.fromisoformat(attempt['occurred_at']), dt.datetime.fromisoformat(attempt['registered_at']))
        self.assertIn('DELIVERY_ROUTE_PUBLISHED', {entry['kind'] for entry in history})
        self.assertGreaterEqual(self.owner.call("/v1/usage?month=" + self.day[:7])["deliveries_used"], 2)
        report = self.owner.call("/v1/reports/delivery-costs?date=" + self.day)
        self.assertEqual(sum(item["amount_minor"] for item in report["cash"] if item["type"] == "COLLECTED"), 45000)
        self.assertEqual(report["execution"]["delivered"], 1)
        self.assertIsNone(report["observed"]["distance_meters"])
        intent = self.driver.call("/v1/proofs/upload-intents", "POST", {
            "attempt_id": events[-1]["attempt_id"], "media_type": "image/png", "size_bytes": len(PNG),
        }, expected=201)
        self.driver.call(intent["upload_url"], "PUT", PNG, headers={"Content-Type":"image/png"}, expected=204)
        self.assertEqual(self.owner.call(intent["upload_url"], raw=True), PNG)
        self.other_driver.call(intent["upload_url"], expected=404)

        proof_path = '/v1/proofs/upload-intents'
        marked = signature_png(True)
        proof = {'proof_id': object_id(), 'attempt_id': events[-1]['attempt_id'], 'kind': 'SIGNATURE',
                 'media_type': 'image/png', 'size_bytes': len(marked)}
        self.assertEqual(self.driver.call(proof_path, 'POST', {**proof, 'media_type': 'image/jpeg'},
                                          expected=400)['code'], 'INVALID_PROOF_TYPE')
        self.other_driver.call(proof_path, 'POST', proof, expected=404)
        signature = self.driver.call(proof_path, 'POST', proof, expected=201)
        self.assertEqual(self.driver.call(proof_path, 'POST', proof, expected=201), signature)
        self.assertEqual(self.driver.call(proof_path, 'POST', {**proof, 'kind': 'PHOTO'},
                                          expected=409)['code'], 'PROOF_ID_REUSED')
        upload = signature['upload_url']
        media = {'Content-Type': 'image/png'}
        bad = self.driver.call(upload, 'PUT', signature_png(False), headers=media, expected=400)
        self.assertEqual(bad['code'], 'INVALID_SIGNATURE_IMAGE')
        self.driver.call(upload, 'PUT', marked, headers=media, expected=204)
        self.assertEqual(self.driver.call(proof_path, 'POST', proof, expected=201), signature)
        self.driver.call(upload, 'PUT', marked, headers=media, expected=204)
        self.assertEqual(self.driver.call(upload, 'PUT', signature_png(False), headers=media,
                                          expected=409)['code'], 'PROOF_ALREADY_UPLOADED')
        items = self.owner.call('/v1/proofs?attempt_id=' + proof['attempt_id'])['items']
        self.assertEqual(sorted(item['kind'] for item in items), ['PHOTO', 'SIGNATURE'])
        headers = {}
        self.assertEqual(self.owner.call(upload, raw=True, response_headers=headers), marked)
        self.assertIn('no-store', {directive.strip() for directive in headers['cache-control'].split(',')})
        self.assertTrue(headers['content-disposition'].startswith('attachment; filename=signature-'))
        self.other_driver.call(upload, expected=404)
        if os.environ.get('RB_TEST_PROOF_DIR'):
            tenant = self.owner.call('/v1/session')['tenant_id']
            signature_file = Path(os.environ['RB_TEST_PROOF_DIR']) / tenant / proof['proof_id']
            self.assertEqual(signature_file.read_bytes(), marked)
            parked = signature_file.with_name('qa-' + object_id())
            signature_file.rename(parked)
            try:
                self.owner.call(upload, expected=503)
                self.driver.call(upload, 'PUT', marked, headers=media, expected=204)
                self.assertEqual(self.owner.call(upload, raw=True), marked)
            finally:
                if signature_file.is_file() and signature_file.read_bytes() == marked:
                    parked.unlink()
                else:
                    parked.replace(signature_file)

        remaining = next(item for item in route["stops"] if item["id"] != stop["id"])
        self.submit({"source_record_id": "it-B-" + self.run_id, "delivery_key": "main", "source_revision": 3,
                     "source_updated_at": dt.datetime.now(dt.timezone.utc).isoformat(), "operation": "cancel"})
        active = self.owner.call("/v1/dispatch/routes?date=" + self.day)["items"][0]
        self.assertEqual(active["state"], "revision_required")
        self.assertTrue(any(row["id"] == remaining["id"] and row["route_issue"] == "SOURCE_CANCELLED" for row in active["stops"]))
        self.assertEqual(active["cargo"]["onboard_stops"],1)
        self.assertEqual(next(row for row in active["stops"] if row["id"] == remaining["id"])["cargo_status"],"ONBOARD")
        self.owner.call("/v1/dispatch/routes/" + route["id"] + "/withdraw", "POST", {}, expected=409)
        self.owner.call("/v1/dispatch/routes/" + route["id"] + "/stops/" + remaining["id"] + "/return",
                        "POST", {"reason":"Returned to depot in test"}, expected=204)
        returned_history = self.owner.call('/v1/deliveries/' + remaining['delivery_id'] + '/history')['items']
        self.assertTrue(any(entry['kind'] == 'STOP_RETURNED' and entry['details']['reason'] == 'Returned to depot in test'
                            for entry in returned_history))
        for client, path in ((self.owner, '/v1/dispatch/routes'), (self.driver, '/v1/driver/routes')):
            returned_route = client.call(path + '?date=' + self.day)['items'][0]
            returned_stop = next(row for row in returned_route['stops'] if row['id'] == remaining['id'])
            self.assertFalse(returned_stop['active'])
            self.assertIsNone(returned_stop['route_issue'])
            self.assertEqual(returned_stop['cargo_status'],'RETURNED')
            self.assertIsNotNone(returned_stop['returned_at'])
            self.assertEqual(returned_route['cargo']['onboard_stops'],0)
        self.owner.call("/v1/dispatch/routes/" + route["id"] + "/close", "POST", {}, expected=204)
        self.owner.call("/v1/dispatch/routes/" + route["id"] + "/measurement", "PUT",
                        {"source":"ODOMETER","reference":"Synthetic test measurement","distance_meters":10000,"duration_seconds":5000},
                        headers={"If-Match":"0"})
        self.assertEqual(self.owner.call("/v1/reports/delivery-costs?date=" + self.day)["observed"]["distance_meters"], 10000)

    def test_03_second_tenant_and_integration_key_isolation(self):
        address = os.environ.get("RB_SECOND_OWNER")
        if address:
            second = Client(address,os.environ["RB_SECOND_PASSWORD"])
            self.assertEqual(second.call("/v1/deliveries?date=" + self.day)["items"], [])
            second_execution = second.call("/v1/dispatch/execution?date=" + self.day)
            self.assertEqual(second_execution["items"], [])
            self.assertEqual(second_execution["reconciliation"], [])
            item = self.daily()[0]
            second.call("/v1/deliveries/"+item["id"]+"/address-confirmations","POST",
                        {"lat":47.0225,"lon":28.8379},headers={"If-Match": str(item["version"])},expected=404)
        other_key = self.owner.call("/v1/connections", "POST", {"provider": "API", "name": "Other key " + self.run_id})
        id = self.source.call("/v1/import-batches", "POST", batch(row("isolated-" + self.run_id, self.day)), key=unique(), expected=202)
        Client(bearer=other_key["api_key"]).call(id["status_url"], expected=404)
        self.driver.call("/v1/deliveries?date=" + self.day, expected=403)
        driver_profile = self.driver.call("/v1/session")
        different_driver = self.other_driver.call("/v1/session")["user"]["id"]
        driver_routes = "/v1/driver/routes?date=" + self.day
        same = {"X-RouteBridge-Scope": driver_profile["tenant_id"] + ":" + driver_profile["user"]["id"]}
        different = {"X-RouteBridge-Scope": driver_profile["tenant_id"] + ":" + different_driver}
        self.driver.call(driver_routes, headers=same)
        self.assertEqual(self.driver.call(driver_routes, headers=different, expected=409)["code"], "OFFLINE_SCOPE_CHANGED")

    def test_03b_confirmed_pin_suggestions_stay_in_the_same_company_and_require_review(self):
        day = (dt.date.fromisoformat(self.day) + dt.timedelta(days=1)).isoformat()
        refs = ["pin-review-" + unique() for _ in range(3)]
        address = {"raw_text": "Adresă sintetică " + self.run_id, "country_code": "MD",
                   "locality": "Chișinău", "street": "Strada de probă", "house_number": "23/1"}
        self.submit(*(row(ref, day, address=address) for ref in refs))
        deliveries = {item["external_id"]: item
                      for item in self.owner.call("/v1/deliveries?date=" + day + "&limit=200")["items"]}
        first, second, third = (deliveries[ref] for ref in refs)
        prefix = "/v1/deliveries/"
        confirm = "/address-confirmations"
        candidates = "/address-candidates"
        pin = {"lat": 47.0225, "lon": 28.8379}
        self.owner.call(prefix + first["id"] + confirm, "POST", pin, headers={"If-Match": str(first["version"])})
        result = self.owner.call(prefix + second["id"] + candidates)
        self.assertEqual(result, [pin | {"label": address["raw_text"], "precision": "previously_confirmed"}])
        refreshed = next(item for item in self.owner.call("/v1/deliveries?date=" + day + "&limit=200")["items"]
                         if item["id"] == second["id"])
        self.assertEqual(refreshed["eligibility_state"], "blocked")
        self.assertEqual(refreshed["version"], second["version"])

        owner_email = os.environ.get("RB_SECOND_OWNER")
        if owner_email:
            outside = Client(owner_email, os.environ["RB_SECOND_PASSWORD"])
            outside.call(prefix + second["id"] + candidates, expected=404)
            connection = outside.call("/v1/connections", "POST", {"provider": "API", "name": "Pin isolation QA"})
            source = Client(bearer=connection["api_key"])
            scratch = "outside-pin-" + unique()
            source.job(source.call("/v1/import-batches", "POST", batch(row(scratch, day, address=address)),
                                   key=unique(), expected=202))
            delivery = next(item for item in outside.call("/v1/deliveries?date=" + day + "&limit=200")["items"]
                            if item["external_id"] == scratch)
            outside_result = outside.call(prefix + delivery["id"] + candidates, expected={200, 400, 429, 503})
            if isinstance(outside_result, list):
                self.assertFalse(any(candidate["precision"] == "previously_confirmed" for candidate in outside_result))
            else:
                self.assertIn(outside_result["code"], {"GEOCODER_NOT_CONFIGURED", "GEOCODER_UNAVAILABLE",
                                                      "INVALID_GEOCODER_RESULT", "TECHNICAL_LIMIT_REACHED"})

        self.owner.call(prefix + second["id"] + confirm, "POST", {"lat": 47.038, "lon": 28.8247},
                        headers={"If-Match": str(second["version"])})
        ambiguous = self.owner.call(prefix + third["id"] + candidates, expected={200, 400, 429, 503})
        if isinstance(ambiguous, list):
            self.assertFalse(any(candidate["precision"] == "previously_confirmed" for candidate in ambiguous))
        else:
            self.assertIn(ambiguous["code"], {"GEOCODER_NOT_CONFIGURED", "GEOCODER_UNAVAILABLE",
                                              "INVALID_GEOCODER_RESULT", "TECHNICAL_LIMIT_REACHED"})

    def test_04_file_preview_and_xlsx_text_identifiers(self):
        import io
        import zipfile
        for extension in ('csv', 'xlsx'):
            identifier = '0007-' + extension + '-' + self.run_id
            header = ['source_record_id', 'address', 'delivery_date', 'weight_grams']
            record = [identifier, 'Adresă sintetică, cu diacritice', self.day, '9500']
            if extension == 'csv':
                import csv
                stream = io.StringIO()
                csv.writer(stream, delimiter=';').writerows([header, record])
                binary = stream.getvalue().encode('utf-8')
            else:
                from xml.sax.saxutils import escape
                stream = io.BytesIO()
                with zipfile.ZipFile(stream, 'w', zipfile.ZIP_DEFLATED) as excel:
                    excel.writestr('[Content_Types].xml', '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">'
                        '<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>'
                        '<Default Extension="xml" ContentType="application/xml"/>'
                        '<Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>'
                        '<Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/></Types>')
                    excel.writestr('_rels/.rels', '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">'
                        '<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/></Relationships>')
                    excel.writestr('xl/workbook.xml', '<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"'
                        ' xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">'
                        '<sheets><sheet name="Shipments" sheetId="1" r:id="rId1"/></sheets></workbook>')
                    excel.writestr('xl/_rels/workbook.xml.rels', '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">'
                        '<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/></Relationships>')
                    content = ''.join(f'<row r="{n}">' + ''.join(
                        f'<c r="{chr(65+i)}{n}" t="inlineStr"><is><t>{escape(value)}</t></is></c>'
                        for i, value in enumerate(row_values)) + '</row>' for n, row_values in enumerate([header, record], 1))
                    excel.writestr('xl/worksheets/sheet1.xml',
                        '<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData>'+content+'</sheetData></worksheet>')
                binary = stream.getvalue()
            boundary = 'RB-' + unique()
            filename = 'fixture.' + extension
            data = (f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="{filename}"\r\n'
                    'Content-Type: application/octet-stream\r\n\r\n').encode() + binary + f'\r\n--{boundary}--\r\n'.encode()
            headers = {'Content-Type': 'multipart/form-data; boundary=' + boundary}
            preview = self.owner.call('/v1/file-imports/preview', 'POST', data, headers=headers)
            self.assertEqual(preview['samples'][0]['source']['source_record_id'], identifier)
            imported = self.owner.job(self.owner.call('/v1/file-imports', 'POST', data, headers=headers, key=unique(), expected=202))
            self.assertEqual(imported['result']['items'][0]['source_record_id'], identifier)
            self.assertEqual(imported['result']['items'][0]['classification'], 'blocked')
            template_body = {
                'name': 'Shipments ' + extension + ' ' + self.run_id, 'format': extension,
                'mapping': {field: field for field in header},
                **({'delimiter': ';'} if extension == 'csv' else {'sheet_name': 'Shipments'}),
            }
            template = self.owner.call('/v1/file-imports/templates', 'POST', template_body)
            try:
                query = '?template_id=' + template['id'] + '&sheet=7&delimiter=tab'
                templated = self.owner.call('/v1/file-imports/preview' + query, 'POST', data, headers=headers)
                self.assertEqual(templated['samples'][0]['normalized']['source_record_id'], identifier)
                self.assertEqual(templated['mapping'], template_body['mapping'])
                if extension == 'xlsx':
                    wrong = self.owner.call('/v1/file-imports/templates', 'POST',
                                            {**template_body, 'name': 'Wrong sheet ' + self.run_id, 'sheet_name': 'Renamed'})
                    try:
                        error = self.owner.call('/v1/file-imports/preview?template_id=' + wrong['id'], 'POST', data,
                                                headers=headers, expected=400)
                        self.assertEqual(error['code'], 'FILE_TEMPLATE_MISMATCH')
                    finally:
                        self.owner.call('/v1/file-imports/templates/' + wrong['id'], 'DELETE', expected=204)
            finally:
                self.owner.call('/v1/file-imports/templates/' + template['id'], 'DELETE', expected=204)

    def test_extension_origins_scope_identical_order_ids(self):
        external = 'extension-' + self.run_id
        boundary = 'RB-' + unique()
        binary = ('source_record_id,address,delivery_date,weight_grams,phone\r\n'
                  f'{external},Adresa sintetică,{self.day},4000,+37300000000\r\n').encode()
        data = (f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="extension.csv"\r\n'
                'Content-Type: text/csv\r\n\r\n').encode() + binary + f'\r\n--{boundary}--\r\n'.encode()
        headers = {'Content-Type': 'multipart/form-data; boundary=' + boundary}

        def submit(origin, key):
            path = '/v1/file-imports?' + urllib.parse.urlencode({'extension_origin': origin})
            return self.owner.call(path, 'POST', data, headers=headers, key=key, expected=202)

        for invalid in ('https://crm.example/private', 'https://user@crm.example', 'file:///orders'):
            path = '/v1/file-imports/preview?' + urllib.parse.urlencode({'extension_origin': invalid})
            error = self.owner.call(path, 'POST', data, headers=headers, expected=400)
            self.assertEqual(error['code'], 'INVALID_EXTENSION_ORIGIN')

        first_origin, second_origin = 'https://crm-one.example', 'https://crm-two.example'
        key = unique()
        accepted = submit(first_origin, key)
        self.assertEqual(submit(first_origin, key), accepted)
        first = self.owner.job(accepted)['result']['items'][0]['delivery_id']
        second = self.owner.job(submit(second_origin, unique()))['result']['items'][0]['delivery_id']
        again = self.owner.job(submit(first_origin, unique()))['result']['items'][0]
        self.assertNotEqual(first, second)
        self.assertEqual(again['result'], 'unchanged')
        matching = {item['id'] for item in self.daily() if item['external_id'] == external}
        self.assertEqual(matching, {first, second})

    def test_05_source_freshness_is_tenant_scoped(self):
        Client().call("/v1/source-freshness", expected=401)
        self.driver.call("/v1/source-freshness", expected=403)
        result = self.owner.call("/v1/source-freshness")
        self.assertGreaterEqual(result["stale_after_minutes"], 1)
        self.assertTrue(all(item["provider"] in {"BITRIX24", "AMOCRM", "KOMMO"} for item in result["items"]))
        if not os.environ.get("RB_TEST_FRESHNESS_FIXTURES"):
            return

        expected = {
            "Current": "CURRENT", "Stale": "STALE", "Remapped": "AWAITING_SYNC",
            "First sync": "AWAITING_SYNC", "Degraded": "DEGRADED",
            "Reauthorize": "REAUTH_REQUIRED", "Permission lost": "PERMISSION_LOST",
            "Subscription expired": "SUBSCRIPTION_EXPIRED",
        }
        sources = [item for item in result["items"] if item["name"].startswith("QA freshness ")]
        self.assertEqual({item["name"].removeprefix("QA freshness "): item["state"] for item in sources}, expected)
        for item in sources:
            self.assertEqual(set(item), {"id", "name", "provider", "last_success_at", "state"})
            if item["name"].endswith("First sync"):
                self.assertEqual(item["provider"], "KOMMO")
                self.assertIsNone(item["last_success_at"])
            else:
                self.assertIsNotNone(dt.datetime.fromisoformat(item["last_success_at"]).tzinfo)

        other = Client(os.environ["RB_SECOND_OWNER"], os.environ["RB_SECOND_PASSWORD"])
        sources = other.call("/v1/source-freshness")["items"]
        self.assertEqual([item["name"] for item in sources], ["QA freshness Other tenant"])

    @unittest.skipUnless(os.environ.get("RB_TEST_METRICS_BASE"), "Set RB_TEST_METRICS_BASE to the private API")
    def test_06_private_monitoring_requires_scrape_token(self):
        private = os.environ["RB_TEST_METRICS_BASE"]
        path = "/actuator/prometheus"
        Client(base=private).call(path, expected=401)
        Client("dispecer@demo.routebridge.local", base=private).call(path, expected=403)
        Client(bearer="wrong-token", base=private).call(path, expected=401)

        scraper = Client(bearer=os.environ["RB_MONITORING_TOKEN"], base=private)
        for _ in range(18):
            series = scraper.call(path, raw=True).decode("utf-8")
            snapshot = next(line for line in series.splitlines()
                            if line.startswith("routebridge_ops_snapshot_age_seconds "))
            if float(snapshot.split()[-1]) < 60:
                break
            time.sleep(2)
        else:
            self.fail("Monitoring snapshot was not refreshed")
        self.assertIn('routebridge_jobs_ready{kind="CRM_SYNC"}', series)
        self.assertIn('routebridge_crm_sources{state="STALE"}', series)
        self.assertIn('routebridge_crm_sources{state="SUBSCRIPTION_EXPIRED"}', series)
        app_lines = [line for line in series.splitlines() if line.startswith("routebridge_")]
        for marker in ("tenant_id", "QA freshness", os.environ["RB_MONITORING_TOKEN"]):
            self.assertFalse(any(marker in line for line in app_lines))

    def test_07_invited_driver_revocation_invalidates_access_and_plan(self):
        invitation_url = "/v1/members/invitations"
        preview_url, accept_url = "/v1/invitations/preview", "/v1/invitations/accept"
        email = "driver-" + self.run_id + "@qa.routebridge.local"
        password = " Delivery-Integration-" + self.run_id
        payload = {"email": email, "role": "DRIVER"}
        self.driver.call(invitation_url, "POST", payload, expected=403)
        first = self.owner.call(invitation_url, "POST", payload)
        second = self.owner.call(invitation_url, "POST", payload)
        self.assertNotEqual(second["token"], first["token"])
        Client().call(preview_url, "POST", {"token": first["token"]}, expected=404)
        anonymous = Client()
        preview = anonymous.call(preview_url, "POST", {"token": second["token"]})
        self.assertEqual((preview["email"], preview["role"], preview["state"]), (email, "DRIVER", "REGISTER"))
        self.assertEqual(self.driver.call(preview_url, "POST", {"token": second["token"]})["state"], "SWITCH_ACCOUNT")
        signup = {"token": second["token"], "password": password, "name": "Invited driver " + self.run_id}
        self.driver.call(accept_url, "POST", signup, expected=409)
        no_csrf = urllib.request.Request(BASE + accept_url, data=json.dumps(signup).encode(),
                                         headers={"Content-Type": "application/json"})
        with self.assertRaises(urllib.error.HTTPError) as denied:
            anonymous.opener.open(no_csrf)
        self.assertEqual(denied.exception.code, 403)

        def accept_once(client):
            try:
                client.call(accept_url, "POST", signup)
                return 200
            except AssertionError as error:
                return error.args[0][2]

        with concurrent.futures.ThreadPoolExecutor(2) as pool:
            self.assertEqual(sorted(pool.map(accept_once, (anonymous, Client()))), [200, 404])
        Client().call(accept_url, "POST", signup, expected=404)
        invited = Client(email, password)
        profile = invited.call("/v1/session")
        self.assertEqual(profile["role"], "DRIVER")
        self.assertTrue(all("token" not in item and "token_hash" not in item
                            for item in self.owner.call(invitation_url)["items"]))

        membership = "/v1/members/" + profile["user"]["id"]
        day = (dt.date.fromisoformat(self.day) + dt.timedelta(days=1)).isoformat()
        fleet = self.owner.call("/v1/fleet?date=" + day)
        driver = next(item for item in fleet["drivers"] if item["name"] == signup["name"])
        self.assertTrue(driver["access_active"])
        shift = {"shift_date": day, "driver_id": driver["id"], "vehicle_id": fleet["vehicles"][0]["id"],
                 "start_time": "08:00", "end_time": "18:00"}
        self.owner.call("/v1/fleet/shifts", "POST", shift)
        order = self.submit(row("invited-" + self.run_id, day))["result"]["items"][0]
        deliver = next(item for item in self.owner.call("/v1/deliveries?date=" + day)["items"]
                       if item["id"] == order["delivery_id"])
        self.owner.call("/v1/deliveries/" + deliver["id"] + "/address-confirmations", "POST",
                        {"lat": 47.0225, "lon": 28.8379}, headers={"If-Match": str(deliver["version"])})
        plan_request = {"date": day, "depot_id": fleet["depots"][0]["id"], "search_budget_seconds": 1}
        plan = self.owner.job(self.owner.call("/v1/planning-jobs", "POST", plan_request, key=unique(), expected=202))

        disabled = {"role": "DRIVER", "active": False}
        suspension = self.owner.call(membership, "PATCH", disabled, headers={"If-Match": "1"})
        self.assertEqual(invited.call("/v1/driver/routes?date=" + day, expected=403)["code"], "TEAM_ACCESS_CHANGED")
        failure = self.owner.call("/v1/plans/" + plan["id"] + "/publish", "POST", {}, key=unique(), expected=409)
        self.assertEqual(failure["code"], "PLAN_STALE")
        failure = self.owner.call("/v1/fleet/shifts", "POST", {**shift, "shift_date": self.day}, expected=409)
        self.assertEqual(failure["code"], "DRIVER_ACCESS_UNAVAILABLE")
        failure = self.owner.call("/v1/planning-jobs", "POST", plan_request, key=unique(), expected=400)
        self.assertEqual(failure["code"], "NO_AVAILABLE_SHIFTS")
        self.owner.call(membership, "PATCH", {"role": "DRIVER", "active": True},
                        headers={"If-Match": "1"}, expected=412)
        enabled = self.owner.call(membership, "PATCH", {"role": "DRIVER", "active": True},
                                  headers={"If-Match": str(suspension["version"])})
        invited.call("/v1/session", expected=403)
        reauthenticated = Client(email, password)
        replanned = self.owner.job(self.owner.call("/v1/planning-jobs", "POST", plan_request, key=unique(), expected=202))
        self.owner.call("/v1/plans/" + replanned["id"] + "/publish", "POST",
                        {"draft_revision": replanned["draft_revision"]}, key=unique())
        self.assertEqual(len(reauthenticated.call("/v1/driver/routes?date=" + day)["items"]), 1)
        self.owner.call(membership, "PATCH", disabled, headers={"If-Match": str(enabled["version"])})
        reauthenticated.call("/v1/driver/routes?date=" + day, expected=403)
        self.assertFalse(self.owner.call("/v1/dispatch/routes?date=" + day)["items"][0]["driver_access"])

    def test_08_existing_account_invitation_and_cross_tenant_isolation(self):
        address = os.environ.get("RB_SECOND_OWNER")
        if not address:
            self.skipTest("Set RB_SECOND_OWNER to exercise two-tenant invitations")
        second = Client(address, os.environ["RB_SECOND_PASSWORD"])
        email = "finance-" + self.run_id + "@qa.routebridge.local"
        password = "Finance-Integration-" + self.run_id
        member = second.call("/v1/members", "POST",
                             {"role": "FINANCE", "email": email, "name": "Integration Finance", "password": password})
        invitation_url = "/v1/members/invitations"
        existing = Client(email, password)
        outside_tenant = existing.call("/v1/session")["tenant_id"]
        target = self.owner.call("/v1/session")["tenant_id"]
        self.assertNotEqual(outside_tenant, target)
        invitation = self.owner.call(invitation_url, "POST", {"email": email, "role": "FINANCE"})
        second.call(invitation_url + "/" + invitation["id"], "DELETE", expected=404)
        second.call("/v1/members/" + self.owner.call("/v1/session")["user"]["id"], "PATCH",
                    {"active": False, "role": "DISPATCHER"}, headers={"If-Match": "1"}, expected=404)

        request = {"token": invitation["token"], "name": "Ignored update", "password": "IgnoredPassword2026"}
        self.assertEqual(Client().call("/v1/invitations/preview", "POST", request)["state"], "SIGN_IN")
        self.assertEqual(Client().call("/v1/invitations/accept", "POST", request, expected=409)["code"],
                         "INVITATION_SIGN_IN_REQUIRED")
        self.assertEqual(self.driver.call("/v1/invitations/preview", "POST", request)["state"], "SIGN_IN")
        self.assertEqual(existing.call("/v1/invitations/preview", "POST", request)["state"], "JOIN")
        existing.call("/v1/invitations/accept", "POST", request)
        new_scope = existing.call("/v1/session")
        self.assertEqual(new_scope["user"]["id"], member["id"])
        self.assertEqual(new_scope["user"]["name"], "Integration Finance")
        self.assertEqual(new_scope["tenant_id"], target)
        self.assertEqual({item["id"] for item in new_scope["memberships"]}, {target, outside_tenant})
        scope_header = "X-RouteBridge-Scope"
        active = {scope_header: target + ":" + member["id"]}
        stale = {scope_header: outside_tenant + ":" + member["id"]}
        path = "/v1/reports/cash.csv?date=" + self.day
        existing.call(path, headers=active, raw=True)
        self.assertEqual(existing.call(path, headers=stale, expected=409)["code"], "OFFLINE_SCOPE_CHANGED")
        existing.call("/v1/session/tenant", "POST", {"tenant_id": outside_tenant}, expected=204)
        self.assertEqual(existing.call(path, headers=active, expected=409)["code"], "OFFLINE_SCOPE_CHANGED")
        existing.call(path, headers=stale, raw=True)
        Client(email, password)
        self.owner.call(invitation_url + "/" + invitation["id"], "DELETE", expected=409)
        issued = self.owner.call(invitation_url, "POST", {"email": "withdraw-" + email, "role": "ADMIN"})
        self.owner.call(invitation_url + "/" + issued["id"], "DELETE", expected=204)
        Client().call("/v1/invitations/preview", "POST", {"token": issued["token"]}, expected=404)

    def test_09_company_settings_guard_publication_and_preserve_route_timezone(self):
        settings_path = "/v1/company/settings"
        original = self.owner.call(settings_path)["settings"]
        self.driver.call(settings_path, expected=403)
        fields = ("timezone", "language", "allow_optional_omissions", "require_current_crm")

        def update(**changes):
            current = self.owner.call(settings_path)["settings"]
            body = {field: current[field] for field in fields} | changes
            return self.owner.call(settings_path, "PUT", body, headers={"If-Match": str(current["version"])})

        other = os.environ.get("RB_SECOND_OWNER")
        other_client = Client(other, os.environ["RB_SECOND_PASSWORD"]) if other else None
        other_settings = other_client.call(settings_path)["settings"] if other_client else None
        try:
            body = {field: original[field] for field in fields} | {"timezone": "+02:00"}
            result = self.owner.call(settings_path, "PUT", body, headers={"If-Match": str(original["version"])},
                                     expected=400)
            self.assertEqual(result["code"], "INVALID_COMPANY_TIMEZONE")
            initial = update(timezone="Europe/Chisinau", allow_optional_omissions=True, require_current_crm=False)
            day = (dt.date.fromisoformat(self.day) + dt.timedelta(days=2)).isoformat()
            fleet = self.owner.call("/v1/fleet?date=" + day)
            driver = next(item for item in fleet["drivers"] if item["name"] == "Mihai Rusu")
            self.owner.call("/v1/fleet/shifts", "POST", {
                "shift_date": day, "driver_id": driver["id"], "vehicle_id": fleet["vehicles"][0]["id"],
                "start_time": "08:00", "end_time": "18:00",
            })
            regular, optional = ("regular-" + self.run_id, "optional-" + self.run_id)
            self.submit(row(regular, day), row(optional, day, weight_grams=2_000_000, required=False))
            for item in self.owner.call("/v1/deliveries?date=" + day)["items"]:
                if item["external_id"] in (regular, optional):
                    self.owner.call("/v1/deliveries/" + item["id"] + "/address-confirmations", "POST",
                                    {"lat": 47.0225, "lon": 28.8379}, headers={"If-Match": str(item["version"])})

            plan_body = {"date": day, "depot_id": fleet["depots"][0]["id"], "search_budget_seconds": 1}

            def calculate():
                return self.owner.job(self.owner.call("/v1/planning-jobs", "POST", plan_body, key=unique(), expected=202))

            def publish(plan, key, expected=200):
                return self.owner.call("/v1/plans/" + plan["id"] + "/publish", "POST",
                                       {"draft_revision": plan["draft_revision"], "approve_optional_omissions": True},
                                       key=key, expected=expected)

            earlier = calculate()
            self.assertEqual(len(earlier["result"]["unassigned"]), 1)
            strict = update(timezone="UTC", allow_optional_omissions=False)
            self.assertGreater(strict["planning_version"], initial["planning_version"])
            self.assertEqual(self.owner.call("/v1/session")["timezone"], "UTC")
            if other_client:
                self.assertEqual(other_client.call(settings_path)["settings"], other_settings)
            self.owner.call(settings_path, "PUT", {field: strict[field] for field in fields},
                            headers={"If-Match": str(initial["version"])}, expected=412)
            self.assertTrue(publish(earlier, unique(), 409)["details"]["settings_changed"])
            mandatory = calculate()
            self.assertEqual(mandatory["result"]["status"], "INFEASIBLE_PROVEN")
            self.assertTrue(all(stop["required"] for stop in mandatory["snapshot"]["stops"]))

            configured = update(allow_optional_omissions=True, require_current_crm=True)
            current = calculate()
            self.assertEqual(current["snapshot"]["timezone"], "UTC")
            self.assertEqual(current["snapshot"]["horizon_start_utc"], day + "T00:00:00Z")
            language_only = update(language="ru" if configured["language"] == "ro" else "ro")
            self.assertEqual(language_only["planning_version"], configured["planning_version"])
            details = self.owner.call("/v1/planning-jobs/" + current["id"])
            self.assertFalse(details["changes"]["settings_changed"])

            if os.environ.get("RB_TEST_FRESHNESS_FIXTURES"):
                report = self.owner.call("/v1/source-freshness")
                self.assertTrue(report["publication_blocked"])
                self.assertEqual(publish(current, unique(), 409)["code"], "CRM_PUBLICATION_BLOCKED")
                for source in report["items"]:
                    if source["state"] != "CURRENT" and source["name"].startswith("QA freshness "):
                        self.owner.call("/v1/connections/" + source["id"] + "/disable", "PATCH", {}, expected=204)
                self.assertFalse(self.owner.call("/v1/source-freshness")["publication_blocked"])
            publication_key = unique()
            published = publish(current, publication_key)
            update(timezone="Europe/Chisinau")
            self.assertEqual(publish(current, publication_key), published)
            self.assertEqual(self.owner.call("/v1/dispatch/routes?date=" + day)["items"][0]["timezone"], "UTC")
            self.assertEqual(self.driver.call("/v1/driver/routes?date=" + day)["items"][0]["timezone"], "UTC")
        finally:
            update(**{field: original[field] for field in fields})

    def test_10_file_templates_ignore_unmapped_columns_and_isolate_companies(self):
        templates = '/v1/file-imports/templates'
        name = 'Fișier expediții ' + self.run_id
        template_body = {
            'name': name, 'format': 'csv', 'delimiter': ';',
            'mapping': {'source_record_id': 'Cod', 'delivery_date': 'Ziua', 'address': 'Adresă', 'weight_grams': 'Greutate'},
        }
        self.driver.call(templates, expected=403)
        self.owner.call(templates, 'POST', {**template_body, 'mapping': {}}, expected=400)
        template = self.owner.call(templates, 'POST', template_body)
        detail = templates + '/' + template['id']
        try:
            self.assertIn(template, self.owner.call(templates)['items'])
            duplicate = self.owner.call(templates, 'POST', {**template_body, 'name': name.upper()}, expected=409)
            self.assertEqual(duplicate['code'], 'FILE_TEMPLATE_NAME_EXISTS')
            query = '?template_id=' + template['id']
            identifier = '0008-' + self.run_id
            parts = {
                'Content-Type': 'multipart/form-data; boundary=routebridge-template',
            }

            def upload(address_column='Adresă'):
                return ('--routebridge-template\r\nContent-Disposition: form-data; name="file"; filename="test.csv"\r\n'
                        'Content-Type: text/csv\r\n\r\n'
                        f'Greutate;{address_column};Cod;cod_minor;Ziua\r\n'
                        f'9500;Adresă sintetică;{identifier};1000;{self.day}\r\n'
                        '--routebridge-template--\r\n').encode()

            preview_path = '/v1/file-imports/preview' + query
            if os.environ.get('RB_SECOND_OWNER'):
                other = Client(os.environ['RB_SECOND_OWNER'], os.environ['RB_SECOND_PASSWORD'])
                self.assertNotIn(template, other.call(templates)['items'])
                other.call(preview_path, 'POST', upload(), headers=parts, expected=404)
                other.call(detail, 'DELETE', expected=404)
            preview = self.owner.call(preview_path, 'POST', upload(), headers=parts)
            normalized = preview['samples'][0]['normalized']
            self.assertEqual(normalized['source_record_id'], identifier)
            self.assertEqual(normalized['weight_grams'], 9500)
            self.assertNotIn('cod', normalized)
            mismatch = self.owner.call(preview_path, 'POST', upload('Adresă alternativă'), headers=parts, expected=400)
            self.assertEqual(mismatch['code'], 'FILE_TEMPLATE_MISMATCH')
            self.owner.call('/v1/file-imports' + query, 'POST', upload('Adresă alternativă'), headers=parts, key=unique(), expected=400)
            key = unique()
            accepted = self.owner.call('/v1/file-imports' + query, 'POST', upload(), headers=parts, key=key, expected=202)
            self.assertEqual(self.owner.call('/v1/file-imports' + query, 'POST', upload(), headers=parts, key=key, expected=202), accepted)
            items = self.owner.job(accepted)['result']['items']
            self.assertEqual(items[0]['source_record_id'], identifier)
        finally:
            self.owner.call(detail, 'DELETE', expected=204)
        self.owner.call(preview_path, 'POST', upload(), headers=parts, expected=404)

    @unittest.skipUnless(os.environ.get('RB_TEST_BILLING_PSQL'), 'Set RB_TEST_BILLING_PSQL to the isolated database operator client')
    def test_11_manual_subscription_lifecycle_and_courier_continuity(self):
        psql = os.environ['RB_TEST_BILLING_PSQL']
        tenant = self.owner.call('/v1/session')['tenant_id']
        prefix = 'QA-billing-' + self.run_id + '-'
        operator = 'qa-billing'
        script = Path(__file__).resolve().parents[1] / 'infra' / 'manage-subscription.py'
        today = dt.date.today()

        def manage(action, suffix, *arguments, expected=0):
            result = subprocess.run([sys.executable, str(script), '--psql', psql, action,
                                     '--tenant', tenant, '--invoice', prefix + suffix, '--operator', operator,
                                     *arguments], capture_output=True, text=True, timeout=35)
            self.assertEqual(result.returncode, expected, result.stderr)
            return (result.stdout if expected == 0 else result.stderr).strip()

        def activate(suffix, start, end, vehicles, deliveries=1, expected=0):
            return manage('activate', suffix, '--plan', "Flotă d’urban", '--from', str(today + dt.timedelta(days=start)),
                          '--through', str(today + dt.timedelta(days=end)), '--vehicles', str(vehicles),
                          '--monthly-deliveries', str(deliveries), expected=expected)

        def usage(month=None):
            return self.owner.call('/v1/usage' + ('?month=' + month if month else ''))

        def publish(plan, expected=200):
            return self.owner.call('/v1/plans/' + plan['id'] + '/publish', 'POST',
                                   {'draft_revision': plan['draft_revision']}, key=unique(), expected=expected)

        self.driver.call('/v1/usage', expected=403)
        before = usage()
        self.assertEqual(before['subscription_status'], 'PILOT')
        vehicles = before['vehicles_used']
        self.assertGreater(vehicles, 0)
        second = os.environ.get('RB_SECOND_OWNER')
        other = Client(second, os.environ['RB_SECOND_PASSWORD']) if second else None
        other_status = other.call('/v1/usage')['subscription_status'] if other else None
        try:
            self.assertEqual(activate('past', -20, -8, vehicles), 'ACTIVATED')
            self.assertEqual(usage()['subscription_status'], 'EXPIRED')
            self.assertEqual(activate('future', 8, 26, vehicles + 1), 'ACTIVATED')
            self.assertEqual(usage()['subscription_status'], 'SCHEDULED')
            inactive = self.owner.call('/v1/fleet/vehicles', 'POST', {}, expected=409)
            self.assertEqual(inactive['code'], 'SUBSCRIPTION_NOT_ACTIVE')
            with concurrent.futures.ThreadPoolExecutor(max_workers=2) as executor:
                attempts = [executor.submit(activate, 'current', -5, 7, vehicles) for _ in range(2)]
                self.assertEqual(sorted(attempt.result() for attempt in attempts), ['ACTIVATED', 'UNCHANGED'])
            paid = usage()
            self.assertEqual(paid['subscription_status'], 'ACTIVE')
            self.assertEqual(paid['invoice_reference'], prefix + 'current')
            self.assertEqual(paid['expires_on'], str(today + dt.timedelta(days=7)))
            self.assertEqual(paid['plan_name'], "Flotă d’urban")
            self.assertEqual(activate('current', -5, 7, vehicles, deliveries=2, expected=1), 'INVOICE_CONFLICT')
            self.assertEqual(activate('overlap', 7, 9, vehicles, expected=1), 'PERIOD_OVERLAPS')
            if other:
                self.assertEqual(other.call('/v1/usage')['subscription_status'], other_status)
            vehicle_error = self.owner.call('/v1/fleet/vehicles', 'POST', {}, expected=409)
            self.assertEqual(vehicle_error['code'], 'ACTIVE_VEHICLE_LIMIT')
            self.assertEqual(vehicle_error['details'], {'used': vehicles, 'limit': vehicles})

            offset = int(self.run_id[:4], 16) % 120
            candidates = (f'{2070 + index // 12}-{index % 12 + 1:02}' for index in ((offset + n) % 120 for n in range(120)))
            month = next(value for value in candidates if usage(value)['deliveries_used'] == 0)
            dates = [month + '-10', month + '-11']
            self.submit(*(row(prefix + day, day) for day in dates))
            plans = []
            for day in dates:
                fleet = self.owner.call('/v1/fleet?date=' + day)
                driver = next(item for item in fleet['drivers'] if item['name'] == 'Mihai Rusu')
                self.owner.call('/v1/fleet/shifts', 'POST', {
                    'shift_date': day, 'driver_id': driver['id'], 'vehicle_id': fleet['vehicles'][0]['id'],
                    'start_time': '08:00', 'end_time': '18:00',
                })
                delivery = next(item for item in self.owner.call('/v1/deliveries?date=' + day)['items']
                                if item['external_id'] == prefix + day)
                self.owner.call('/v1/deliveries/' + delivery['id'] + '/address-confirmations', 'POST',
                                {'lat': 47.0225, 'lon': 28.8379}, headers={'If-Match': str(delivery['version'])})
                plans.append(self.owner.job(self.owner.call('/v1/planning-jobs', 'POST', {
                    'date': day, 'depot_id': fleet['depots'][0]['id'], 'search_budget_seconds': 1,
                }, key=unique(), expected=202)))
            publish(plans[0])
            self.assertEqual(usage(month)['deliveries_used'], 1)
            booked = self.driver.call('/v1/driver/routes?date=' + dates[0])['items'][0]
            self.owner.call('/v1/dispatch/routes/' + booked['id'] + '/withdraw', 'POST', {}, expected=204)
            repeated = self.owner.job(self.owner.call('/v1/planning-jobs', 'POST', {
                'date': dates[0], 'depot_id': fleet['depots'][0]['id'], 'search_budget_seconds': 1,
            }, key=unique(), expected=202))
            publish(repeated)
            self.assertEqual(usage(month)['deliveries_used'], 1)
            refused = publish(plans[1], 409)
            self.assertEqual(refused['code'], 'MONTHLY_DELIVERY_LIMIT')
            self.assertEqual(refused['details'], {'used': 1, 'limit': 1})

            for suffix in ('past', 'future', 'current'):
                self.assertEqual(manage('void', suffix, '--reason', 'Synthetic billing check'), 'VOIDED')
            self.assertEqual(usage()['subscription_status'], 'INACTIVE')
            self.assertEqual(publish(plans[1], 409)['code'], 'SUBSCRIPTION_NOT_ACTIVE')
            route = self.driver.call('/v1/driver/routes?date=' + dates[0])['items'][0]
            events = []
            for sequence, kind in enumerate(['DOWNLOADED', 'ACCEPTED', 'LOADED', 'DELIVERED'], 1):
                event = {'event_id': object_id(), 'type': kind, 'route_id': route['id'], 'route_version': route['version'],
                         'sequence': sequence, 'occurred_at': dt.datetime.now(dt.timezone.utc).isoformat()}
                if kind == 'DELIVERED':
                    stop = route['stops'][0]
                    event.update(stop_id=stop['id'], delivery_id=stop['delivery_id'], attempt_id=object_id())
                events.append(event)
            result = self.driver.call('/v1/driver/event-batches', 'POST', {'device_id': object_id(), 'events': events}, key=unique())
            self.assertTrue(all(item['status'] == 'ACCEPTED' for item in result['items']), result)
            audit_query = """
                select action from audit_log where tenant_id=:'tenant'::uuid and details->>'operator'=:'operator'
                  and details->>'invoice_reference'=:'invoice' order by created_at;
            """
            audit = subprocess.run([psql, '-XqAtw', '-v', 'ON_ERROR_STOP=1', '-f', '-',
                                    '--set=tenant=' + tenant, '--set=operator=' + operator, '--set=invoice=' + prefix + 'current'],
                                   input=audit_query, text=True, capture_output=True, timeout=20, check=True)
            self.assertEqual(audit.stdout.splitlines(), ['SUBSCRIPTION_ACTIVATED', 'SUBSCRIPTION_VOIDED'])
        finally:
            cleanup = "delete from subscriptions where tenant_id=:'tenant'::uuid and invoice_reference like :'pattern';"
            subprocess.run([psql, '-XqAtw', '-v', 'ON_ERROR_STOP=1', '-f', '-',
                            '--set=tenant=' + tenant, '--set=pattern=' + prefix + '%'],
                           input=cleanup, text=True, capture_output=True, timeout=20, check=True)

    def test_12_company_export_keeps_route_versions_and_isolates_tenants(self):
        path = '/v1/company/data/export'
        period = {'from': self.day, 'through': self.day}
        self.driver.call(path, 'POST', period, expected=403)
        too_long = {'from': self.day, 'through': str(dt.date.fromisoformat(self.day) + dt.timedelta(days=31))}
        self.assertEqual(self.owner.call(path, 'POST', too_long, expected=400)['code'], 'INVALID_EXPORT_PERIOD')
        headers = {}
        response = self.owner.call(path, 'POST', period, response_headers=headers)
        self.assertIn('no-store', {directive.strip() for directive in headers['cache-control'].split(',')})
        self.assertTrue(headers['content-disposition'].startswith('attachment;'))
        self.assertEqual(response['schema_version'], '1.0')
        self.assertEqual(response['tenant_id'], self.owner.call('/v1/session')['tenant_id'])
        identifiers = {delivery['external_id'] for delivery in response['deliveries']}
        self.assertIn('it-A-' + self.run_id, identifiers)
        self.assertIn('it-B-' + self.run_id, identifiers)
        self.assertGreaterEqual(len(response['routes']), 2)
        self.assertEqual(len({route['series_id'] for route in response['routes']}), 1)
        self.assertIn('withdrawn', {route['state'] for route in response['routes']})
        self.assertTrue(all(route['route_date'] == self.day and route['version'] > 0 for route in response['routes']))
        self.assertTrue(response['attempts'])
        self.assertTrue(response['cash'])
        self.assertTrue(response['measurements'])
        self.assertEqual(sorted(item['kind'] for item in response['proofs']), ['PHOTO', 'SIGNATURE'])
        self.assertNotIn(self.connection['api_key'], json.dumps(response))
        second = os.environ.get('RB_SECOND_OWNER')
        if second:
            outsider = Client(second, os.environ['RB_SECOND_PASSWORD'])
            other = outsider.call(path, 'POST', period)
            self.assertNotEqual(other['tenant_id'], response['tenant_id'])
            for field in ('deliveries', 'routes', 'stops', 'attempts', 'cash', 'measurements', 'proofs'):
                self.assertEqual(other[field], [])
            signature = next(item for item in response['proofs'] if item['kind'] == 'SIGNATURE')
            outsider.call('/v1/proofs/' + signature['id'] + '/content', expected=404)

    @unittest.skipUnless(os.environ.get('RB_TEST_BILLING_PSQL'), 'Set an isolated database client for retention fixtures')
    def test_13_import_retention_preserves_job_history_deduplication_and_other_tenants(self):
        path = '/v1/company/data/import-retention'
        psql = os.environ['RB_TEST_BILLING_PSQL']
        tenant = self.owner.call('/v1/session')['tenant_id']
        original = self.owner.call(path)
        self.assertIsNone(original['days'])
        old, recent, outside = object_id(), object_id(), object_id()
        key = unique()
        item = row('retention-' + self.run_id, self.day)
        payload = {'connection': self.connection['id'], 'file': False, 'items': [item]}
        canonical = json.dumps(payload, sort_keys=True, separators=(',', ':'), ensure_ascii=False)
        fingerprint = hashlib.sha256(canonical.encode('utf-8')).hexdigest()
        other = Client(os.environ['RB_SECOND_OWNER'], os.environ['RB_SECOND_PASSWORD']) if os.environ.get('RB_SECOND_OWNER') else None
        other_tenant = other.call('/v1/session')['tenant_id'] if other else tenant

        def sql(query, **parameters):
            cmd = [psql, '-XqAtw', '-v', 'ON_ERROR_STOP=1', '-f', '-']
            cmd.extend(f'--set={name}={value}' for name, value in parameters.items())
            return subprocess.run(cmd, input=query, text=True, capture_output=True, timeout=20, check=True).stdout.strip()

        def set_days(days, version, expected=200):
            return self.owner.call(path, 'PUT', {'days': days}, headers={'If-Match': str(version)}, expected=expected)

        def purge(version, expected=200):
            return self.owner.call(path+'/purge', 'POST', {}, headers={'If-Match': str(version)}, expected=expected)

        self.driver.call(path, expected=403)
        self.driver.call(path+'/purge', 'POST', {}, headers={'If-Match': str(original['version'])}, expected=403)
        self.assertEqual(purge(original['version'], 409)['code'], 'IMPORT_RETENTION_DISABLED')
        try:
            sql("""
                insert into jobs(tenant_id,id,kind,dedupe_key,request_hash,state,payload,error_code,updated_at)
                values (:'tenant',:'old','IMPORT',:'dedupe',:'fingerprint','FAILED',:'payload','QA_IMPORT_FAILURE',now()-interval '40 days'),
                    (:'tenant',:'recent','IMPORT',:'recent','fixture','FAILED','{"items":[1]}','QA_IMPORT_FAILURE',now()-interval '2 days'),
                    (:'outside_tenant',:'outside',:'outside_kind',:'outside','fixture','FAILED','{"items":[2]}','QA_IMPORT_FAILURE',now()-interval '40 days');
                """,tenant=tenant,old=old,recent=recent,outside_tenant=other_tenant,outside=outside,
                outside_kind='IMPORT' if other else 'CRM_SYNC',dedupe='api:'+self.connection['id']+':'+key,
                fingerprint=fingerprint,payload=canonical)
            self.assertGreaterEqual(self.owner.call(path+'?days=30')['eligible'], 1)
            self.assertEqual(self.owner.call(path)['eligible'], 0)
            set_days(6, original['version'], 400)
            policy = set_days(30, original['version'])
            self.assertEqual(policy['days'], 30)
            purge(original['version'], 412)
            self.assertGreaterEqual(purge(policy['version'])['purged'], 1)
            self.assertEqual(purge(policy['version'])['purged'], 0)
            job = self.owner.call('/v1/import-batches/'+old)
            self.assertEqual(job['state'], 'FAILED')
            self.assertEqual(job['error_code'], 'QA_IMPORT_FAILURE')
            self.assertIsNotNone(job['payload_purged_at'])
            blocked = self.owner.call('/v1/sync-jobs/'+old+'/retry', 'POST', {}, expected=409)
            self.assertEqual(blocked['code'], 'IMPORT_PAYLOAD_PURGED')
            replay = self.source.call('/v1/import-batches', 'POST', batch(item), key=key, expected=202)
            self.assertEqual(replay['job_id'], old)
            self.source.call('/v1/import-batches', 'POST', batch({**item, 'weight_grams': 7000}), key=key, expected=409)
            self.assertEqual(sql("select (payload='{}') from jobs where tenant_id=:'tenant' and id=:'id';",tenant=tenant,id=old), 't')
            self.assertEqual(sql("select count(*) from jobs where id in (:'recent',:'outside') and payload_purged_at is null;",
                                 recent=recent,outside=outside), '2')
        finally:
            current = self.owner.call(path)
            set_days(original['days'], current['version'])
            sql("delete from jobs where (tenant_id=:'tenant' and id in (:'old',:'recent')) or (tenant_id=:'outside_tenant' and id=:'outside');",
                tenant=tenant,old=old,recent=recent,outside_tenant=other_tenant,outside=outside)

    @unittest.skipUnless(os.environ.get('RB_TEST_BILLING_PSQL'), 'Set an isolated database client for quota fixtures')
    def test_14_technical_quotas_are_atomic_scoped_and_preserve_replays(self):
        tenant = self.owner.call('/v1/session')['tenant_id']
        psql = os.environ['RB_TEST_BILLING_PSQL']
        saved = {}
        windows = {'IMPORT_ROWS': 3600, 'FILE_PREVIEWS': 3600, 'PLANNING_REQUESTS': 600}

        def sql(query, **parameters):
            cmd = [psql, '-XqAtw', '-v', 'ON_ERROR_STOP=1', '-f', '-', '--set=tenant=' + tenant]
            cmd.extend(f'--set={name}={value}' for name, value in parameters.items())
            return subprocess.run(cmd, input=query, text=True, capture_output=True, timeout=20, check=True).stdout.strip()

        def states(client):
            return {item['resource']: item for item in client.call('/v1/technical-usage')['items']}

        def near_limit(resource):
            quota = states(self.owner)[resource]
            remaining = (dt.datetime.fromisoformat(quota['reset_at']) - dt.datetime.now(dt.timezone.utc)).total_seconds()
            if 0 < remaining < 5:
                time.sleep(remaining + .15)
                quota = states(self.owner)[resource]
            saved[resource] = sql("select to_jsonb(t) from technical_usage t where tenant_id=:'tenant' and resource=:'resource';",
                                  resource=resource)
            sql("""
                insert into technical_usage(tenant_id,resource,window_start,used)
                values(:'tenant',:'resource',date_bin(cast(:'seconds' as int)*interval '1 second',statement_timestamp(),
                    timestamptz '1970-01-01 00:00:00+00'),:'used')
                on conflict(tenant_id,resource) do update set window_start=excluded.window_start,used=excluded.used;
                """, resource=resource, seconds=windows[resource], used=quota['limit']-1)
            return quota['limit']

        def check_refused(response, headers, resource, limit):
            self.assertEqual(response['code'], 'TECHNICAL_LIMIT_REACHED')
            details = response['details']
            self.assertEqual(details['resource'], resource)
            self.assertEqual(details['used'], limit)
            self.assertEqual(details['limit'], limit)
            self.assertEqual(details['retry_after'], int(headers['retry-after']))
            self.assertGreaterEqual(details['retry_after'], 1)

        self.driver.call('/v1/technical-usage', expected=403)
        date = str(dt.date.fromisoformat(self.day) + dt.timedelta(days=5))
        token = 'quota-plan-'+self.run_id
        self.submit(row(token,date))
        deliveries = {item['external_id']: item for item in self.owner.call('/v1/deliveries?date='+date)['items']}
        confirmed = deliveries[token]
        self.owner.call('/v1/deliveries/'+confirmed['id']+'/address-confirmations', 'POST',
                        {'lat': 47.0225, 'lon': 28.8379}, headers={'If-Match': str(confirmed['version'])})
        fleet = self.owner.call('/v1/fleet?date='+date)
        driver = next(item for item in fleet['drivers'] if item['name'] == 'Mihai Rusu')
        self.owner.call('/v1/fleet/shifts', 'POST', {'shift_date': date, 'driver_id': driver['id'],
                         'vehicle_id': fleet['vehicles'][0]['id'], 'start_time': '08:00', 'end_time': '18:00'})
        other_email = os.environ.get('RB_SECOND_OWNER')
        other = Client(other_email, os.environ['RB_SECOND_PASSWORD']) if other_email else None
        if other:
            other_initial = states(other)['IMPORT_ROWS']['used']
        try:
            import_cap = near_limit('IMPORT_ROWS')
            requests = [(unique(), batch(row(token+'-parallel-'+str(index), date))) for index in range(2)]

            def upload(request):
                key, data = request
                headers = {}
                client = Client(bearer=self.connection['api_key'])
                response = client.call('/v1/import-batches', 'POST', data, key=key, expected={202, 429}, response_headers=headers)
                return key, data, response, headers

            with concurrent.futures.ThreadPoolExecutor(max_workers=2) as executor:
                replies = list(executor.map(upload, requests))
            admitted = [reply for reply in replies if 'job_id' in reply[2]]
            blocked = [reply for reply in replies if 'code' in reply[2]]
            self.assertEqual((len(admitted), len(blocked)), (1, 1))
            key, data, accepted, _ = admitted[0]
            self.assertEqual(self.source.call('/v1/import-batches','POST',data,key=key,expected=202), accepted)
            check_refused(blocked[0][2], blocked[0][3], 'IMPORT_ROWS', import_cap)
            self.assertEqual(states(self.owner)['IMPORT_ROWS']['used'], import_cap)
            if other:
                self.assertEqual(states(other)['IMPORT_ROWS']['used'], other_initial)

            preview_cap = near_limit('FILE_PREVIEWS')
            parts = {'Content-Type': 'multipart/form-data; boundary=routebridge-quota'}
            upload_data = ('--routebridge-quota\r\nContent-Disposition: form-data; name="file"; filename="test.csv"\r\n'
                           'Content-Type: text/csv\r\n\r\n'
                           f'source_record_id;address;delivery_date;weight_grams\r\nQA-{self.run_id};QA address;{date};5000\r\n'
                           '--routebridge-quota--\r\n').encode()
            path = '/v1/file-imports/preview'
            self.owner.call(path, 'POST', upload_data, headers=parts)
            headers = {}
            refused = self.owner.call(path, 'POST', upload_data, headers=parts, expected=429, response_headers=headers)
            check_refused(refused, headers, 'FILE_PREVIEWS', preview_cap)
            headers = {}
            refused = self.owner.call('/v1/file-imports', 'POST', upload_data, headers=parts, key=unique(),
                                      expected=429, response_headers=headers)
            check_refused(refused, headers, 'FILE_PREVIEWS', preview_cap)
            sql("""update technical_usage set window_start=window_start-interval '1 hour'
                    where tenant_id=:'tenant' and resource='FILE_PREVIEWS';""")
            self.owner.call(path, 'POST', upload_data, headers=parts)
            self.assertEqual(states(self.owner)['FILE_PREVIEWS']['used'], 1)

            plan_cap = near_limit('PLANNING_REQUESTS')
            plan_request = {'date': date, 'depot_id': fleet['depots'][0]['id'], 'search_budget_seconds': 1}
            self.owner.call('/v1/planning-jobs','POST',{**plan_request, 'date':'bad'},key=unique(),expected=400)
            self.assertEqual(states(self.owner)['PLANNING_REQUESTS']['used'], plan_cap-1)
            plan_key = unique()
            accepted_plan = self.owner.call('/v1/planning-jobs','POST',plan_request,key=plan_key,expected=202)
            self.assertEqual(self.owner.call('/v1/planning-jobs','POST',plan_request,key=plan_key,expected=202), accepted_plan)
            headers = {}
            refused = self.owner.call('/v1/planning-jobs','POST',plan_request,key=unique(),expected=429,response_headers=headers)
            check_refused(refused, headers, 'PLANNING_REQUESTS', plan_cap)
            plan = self.owner.job(accepted_plan)
            self.owner.call('/v1/plans/'+plan['id']+'/publish','POST',{'draft_revision':plan['draft_revision']},key=unique())
            route = self.driver.call('/v1/driver/routes?date='+date)['items'][0]
            self.assertEqual(route['plan_id'], plan['id'])
            event = {'event_id': object_id(), 'type': 'DOWNLOADED', 'route_id': route['id'], 'route_version': route['version'],
                     'sequence': 1, 'occurred_at': dt.datetime.now(dt.timezone.utc).isoformat()}
            result = self.driver.call('/v1/driver/event-batches','POST',{'device_id':object_id(),'events':[event]},key=unique())
            self.assertEqual(result['items'][0]['status'], 'ACCEPTED')

        finally:
            for resource, original in saved.items():
                if original:
                    counter = json.loads(original)
                    sql("update technical_usage set window_start=:'start',used=:'used' where tenant_id=:'tenant' and resource=:'resource';",
                        start=counter['window_start'],used=counter['used'],resource=resource)
                else:
                    sql("delete from technical_usage where tenant_id=:'tenant' and resource=:'resource';",resource=resource)

    def test_15_delivery_history_filters_and_atomic_pin_review(self):
        date = (dt.date.fromisoformat(self.day) + dt.timedelta(days=10)).isoformat()
        first, second = 'pin-A-' + self.run_id, 'pin-B-' + self.run_id
        self.submit(row(first,date),row(second,date))
        path = '/v1/deliveries?date='+date
        synthetic = self.owner.call(path+'&source_id='+self.connection['id']+'&status=blocked&execution_state=pending')
        items = {item['external_id']:item for item in synthetic['items']}
        self.assertEqual(set(items),{first,second})
        self.assertEqual(self.owner.call(path+'&source_id='+object_id())['items'],[])
        self.assertEqual(self.owner.call(path+'&execution_state=delivered')['items'],[])
        self.owner.call(path+'&execution_state=invalid',expected=400)
        first_id = items[first]['id']
        history_path = '/v1/deliveries/'+first_id+'/history'
        initial = self.owner.call(history_path)
        self.assertEqual([entry['kind'] for entry in initial['items']],['DELIVERY_IMPORTED'])
        self.driver.call(history_path,expected=403)
        second_owner = os.environ.get('RB_SECOND_OWNER')
        if second_owner:
            Client(second_owner,os.environ['RB_SECOND_PASSWORD']).call(history_path,expected=404)

        batch_path = '/v1/deliveries/address-confirmations'
        pins = [
            {'delivery_id':first_id,'version':items[first]['version'],'lat':47.0225,'lon':28.8379},
            {'delivery_id':items[second]['id'],'version':items[second]['version'],'lat':47.0285,'lon':28.8253},
        ]
        self.owner.call(batch_path,'POST',{'items':[pins[0],pins[0]]},expected=400)
        self.owner.call(batch_path,'POST',{'items':[pins[0],{**pins[1],'delivery_id':object_id()}]},expected=404)
        stale = self.owner.call(batch_path,'POST',{'items':[pins[0],{**pins[1],'version':pins[1]['version']+1}]},expected=412)
        self.assertEqual(stale['details']['delivery_id'],pins[1]['delivery_id'])
        unchanged = {item['external_id']:item for item in self.owner.call(path)['items']}
        self.assertEqual(unchanged[first]['version'],pins[0]['version'])
        self.assertIsNone(unchanged[first]['lat'])
        self.assertEqual(self.owner.call(history_path),initial)

        changed = self.owner.call(batch_path,'POST',{'items':pins})['items']
        self.assertEqual([item['eligibility_state'] for item in changed],['ready','ready'])
        self.owner.call(batch_path,'POST',{'items':pins},expected=412)
        confirmed = self.owner.call(history_path)['items']
        self.assertEqual([entry['kind'] for entry in confirmed],['ADDRESS_CONFIRMED','DELIVERY_IMPORTED'])
        self.assertTrue(confirmed[0]['actor'])

        self.submit(*(row(first,date,revision=revision,weight_grams=5000+revision) for revision in range(2,44)))
        latest = self.owner.call(history_path)
        self.assertEqual(latest['current_source_revision'],'43')
        self.assertEqual(len(latest['items']),40)
        tail = self.owner.call(history_path+'?cursor='+urllib.parse.quote(latest['next_cursor'],safe=''))
        history = latest['items']+tail['items']
        self.assertEqual(len({entry['event_id'] for entry in history}),44)
        revisions = [int(entry['details']['source_revision']) for entry in history if entry['kind']=='DELIVERY_SOURCE_UPDATED']
        self.assertEqual(revisions,list(range(43,1,-1)))
        self.assertEqual(history[-1]['kind'],'DELIVERY_IMPORTED')
        self.assertIsNone(tail['next_cursor'])
        self.owner.call(history_path+'?cursor=malformed',expected=400)

    def test_16_planning_input_counts_cover_all_eligible_deliveries(self):
        date = (dt.date.fromisoformat(self.day) + dt.timedelta(days=12)).isoformat()
        self.submit(*(row(f'planning-input-{self.run_id}-{n}',date) for n in range(205)))
        inputs_path = '/v1/planning-inputs?date='+date
        initial = self.owner.call(inputs_path)
        self.assertEqual(initial['stop_count'],0)
        self.assertEqual(initial['stops'],[])
        deliveries_path = '/v1/deliveries?date='+date+'&limit=200'
        page = self.owner.call(deliveries_path)
        tail = self.owner.call(deliveries_path+'&cursor='+urllib.parse.quote(page['next_cursor'],safe=''))
        self.assertEqual(len(page['items'])+len(tail['items']),205)
        all_rows = page['items']+tail['items']
        for start in range(0,len(all_rows),20):
            points = [{'delivery_id':item['id'],'version':item['version'],'lat':47.0225,'lon':28.8379}
                      for item in all_rows[start:start+20]]
            self.owner.call('/v1/deliveries/address-confirmations','POST',{'items':points})
        available = self.owner.call(inputs_path)
        self.assertEqual((available['stop_count'],len(available['stops']),available['max_stops']),(205,200,200))
        self.assertEqual(available['shift_count'],0)
        error = self.owner.call('/v1/planning-jobs','POST',{
            'date':date,'depot_id':available['depots'][0]['id'],'search_budget_seconds':1
        },key=unique(),expected=400)
        self.assertEqual(error['code'],'STOP_LIMIT_200')
        second_owner = os.environ.get('RB_SECOND_OWNER')
        if second_owner:
            other = Client(second_owner,os.environ['RB_SECOND_PASSWORD']).call(inputs_path)
            self.assertEqual((other['stop_count'], other['stops']), (0,[]))

    def test_17_failed_delivery_keeps_its_custody_until_confirmed_return(self):
        date = (dt.date.fromisoformat(self.day)+dt.timedelta(days=14)).isoformat()
        new_date = (dt.date.fromisoformat(date)+dt.timedelta(days=1)).isoformat()
        failed_id, delivered_id = 'cargo-F-'+self.run_id, 'cargo-D-'+self.run_id
        self.submit(row(failed_id,date,weight_grams=7000),row(delivered_id,date,weight_grams=4000))
        list_path = '/v1/deliveries?date='+date
        deliveries = {item['external_id']:item for item in self.owner.call(list_path)['items']}
        self.owner.call('/v1/deliveries/address-confirmations','POST',{'items':[
            {'delivery_id':item['id'],'version':item['version'],'lat':47.0225,'lon':28.8379}
            for item in deliveries.values()
        ]})
        fleet = self.owner.call('/v1/fleet?date='+date)
        driver = next(item for item in fleet['drivers'] if item['name']=='Mihai Rusu')
        self.owner.call('/v1/fleet/shifts','POST',{'shift_date':date,'driver_id':driver['id'],
            'vehicle_id':fleet['vehicles'][0]['id'],'start_time':'08:00','end_time':'18:00'})
        plan = self.owner.job(self.owner.call('/v1/planning-jobs','POST',
            {'date':date,'depot_id':fleet['depots'][0]['id'],'search_budget_seconds':1},key=unique(),expected=202))
        self.owner.call('/v1/plans/'+plan['id']+'/publish','POST',{'draft_revision':plan['draft_revision']},key=unique())
        route_path = '/v1/driver/routes?date='+date
        route = self.driver.call(route_path)['items'][0]
        self.assertIsNone(route['cargo'])
        failed = next(stop for stop in route['stops'] if stop['delivery_id']==deliveries[failed_id]['id'])
        delivered = next(stop for stop in route['stops'] if stop['delivery_id']==deliveries[delivered_id]['id'])
        dispatch_path = '/v1/dispatch/routes/'+route['id']
        device = object_id()
        def courier(kind, sequence, **fields):
            return {'event_id':object_id(),'route_id':route['id'],'route_version':route['version'],
                    'occurred_at':dt.datetime.now(dt.timezone.utc).isoformat(),'type':kind,'sequence':sequence,**fields}
        def report(*events):
            result = self.driver.call('/v1/driver/event-batches','POST',{'device_id':device,'events':events},key=unique())
            self.assertEqual([item['status'] for item in result['items']],['ACCEPTED']*len(events))
        report(courier('ACCEPTED',1),courier('LOADED',2))
        loaded = self.driver.call(route_path)['items'][0]
        self.assertEqual(loaded['cargo']['onboard_stops'],2)
        self.assertEqual(loaded['cargo']['known_weight_grams'],11000)
        report(courier('FAILED',3,stop_id=failed['id'],delivery_id=failed['delivery_id'],attempt_id=object_id(),reason='Unavailable'),
               courier('DELIVERED',4,stop_id=delivered['id'],delivery_id=delivered['delivery_id'],attempt_id=object_id()))
        self.submit(row(failed_id,date,revision=2,weight_grams=9000))
        outstanding = self.owner.call('/v1/dispatch/routes?date='+date)['items'][0]
        self.assertEqual(outstanding['cargo']['onboard_stops'],1)
        loaded_revision = self.owner.call('/v1/planning-inputs?date='+date+'&replaces_route_id='+route['id']
            +'&replaces_route_version='+str(route['version']),expected=409)
        self.assertEqual(loaded_revision['code'],'ROUTE_ALREADY_LOADED')
        self.assertEqual(outstanding['cargo']['known_weight_grams'],7000)
        self.assertEqual({stop['id']:stop['cargo_status'] for stop in outstanding['stops']},
                         {failed['id']:'ONBOARD',delivered['id']:'DELIVERED'})
        close = self.owner.call(dispatch_path+'/close','POST',{},expected=409)
        self.assertEqual((close['code'],close['details']['onboard_stops']),('ROUTE_CARGO_ONBOARD',1))
        reschedule = '/v1/deliveries/'+failed['delivery_id']+'/reschedule'
        version = next(item['version'] for item in self.owner.call(list_path)['items'] if item['id']==failed['delivery_id'])
        refused = self.owner.call(reschedule,'POST',{'date':new_date},headers={'If-Match':str(version)},expected=409)
        self.assertEqual(refused['code'],'ROUTE_RETURN_REQUIRED')
        self.owner.call(dispatch_path+'/stops/'+delivered['id']+'/return','POST',{'reason':'Synthetic receipt'},expected=409)
        returned_path = dispatch_path+'/stops/'+failed['id']+'/return'
        self.owner.call(returned_path,'POST',{'reason':'Synthetic depot receipt'},expected=204)
        receipt = self.driver.call(route_path)['items'][0]
        self.assertEqual(receipt['cargo']['onboard_stops'],0)
        self.assertEqual(receipt['cargo']['known_weight_grams'],0)
        self.owner.call(returned_path,'POST',{'reason':'Retried receipt'},expected=204)
        self.assertEqual(self.driver.call(route_path)['items'][0]['stops'],receipt['stops'])
        history = self.owner.call('/v1/deliveries/'+failed['delivery_id']+'/history')['items']
        self.assertEqual([item['details']['reason'] for item in history if item['kind']=='STOP_RETURNED'],['Synthetic depot receipt'])
        self.owner.call(reschedule,'POST',{'date':new_date},headers={'If-Match':str(version+1)})
        self.assertEqual(self.owner.call('/v1/planning-inputs?date='+new_date)['stop_count'],1)
        self.owner.call(dispatch_path+'/close','POST',{},expected=204)
        self.assertEqual(self.driver.call(route_path)['items'][0]['state'],'completed')

    def test_18_revision_keeps_the_route_until_atomic_replacement(self):
        date = (dt.date.fromisoformat(self.day)+dt.timedelta(days=16)).isoformat()
        updated_id, cancelled_id = 'rev-A-'+self.run_id,'rev-B-'+self.run_id
        self.submit(row(updated_id,date),row(cancelled_id,date))
        list_path = '/v1/deliveries?date='+date
        dispatch_path = '/v1/dispatch/routes?date='+date
        input_path = '/v1/planning-inputs?date='+date
        items = {item['external_id']:item for item in self.owner.call(list_path)['items']}
        self.owner.call('/v1/deliveries/address-confirmations','POST',{'items':[
            {'delivery_id':item['id'],'version':item['version'],'lat':47.0225,'lon':28.8379}
            for item in items.values()
        ]})
        fleet = self.owner.call('/v1/fleet?date='+date)
        driver = next(item for item in fleet['drivers'] if item['name']=='Mihai Rusu')
        self.owner.call('/v1/fleet/shifts','POST',{'shift_date':date,'driver_id':driver['id'],
            'vehicle_id':fleet['vehicles'][0]['id'],'start_time':'08:00','end_time':'18:00'})
        base = {'date':date,'depot_id':fleet['depots'][0]['id'],'search_budget_seconds':1}
        def calculate(body):
            return self.owner.job(self.owner.call('/v1/planning-jobs','POST',body,key=unique(),expected=202))
        initial = calculate(base)
        self.owner.call('/v1/plans/'+initial['id']+'/publish','POST',{'draft_revision':initial['draft_revision']},key=unique())
        route_path='/v1/driver/routes?date='+date
        old = self.driver.call(route_path)['items'][0]
        device = object_id()
        def courier(route,kind,sequence):
            event = {'event_id':object_id(),'route_id':route['id'],'route_version':route['version'],
                     'occurred_at':dt.datetime.now(dt.timezone.utc).isoformat(),'type':kind,'sequence':sequence}
            outcome = self.driver.call('/v1/driver/event-batches','POST',{'device_id':device,'events':[event]},key=unique())
            return event,outcome['items'][0]
        self.assertEqual(courier(old,'ACCEPTED',1)[1]['status'],'ACCEPTED')
        self.submit(row(updated_id,date,revision=2,address={'raw_text':'Synthetic revised address','country_code':'MD'}),
                    row(cancelled_id,date,revision=2,operation='cancel'))
        selected = {**base,'replacement':{'route_id':old['id'],'route_version':old['version']}}
        selected_inputs = input_path+'&replaces_route_id='+old['id']+'&replaces_route_version='+str(old['version'])
        blocked = self.owner.call(selected_inputs)
        self.assertEqual({entry['state'] for entry in blocked['replacement']['changes']},{'blocked','cancelled'})
        denied = self.owner.call('/v1/planning-jobs','POST',selected,key=unique(),expected=409)
        self.assertEqual(denied['code'],'ROUTE_REVISION_ADDRESSES_PENDING')
        second_owner = os.environ.get('RB_SECOND_OWNER')
        if second_owner:
            Client(second_owner,os.environ['RB_SECOND_PASSWORD']).call(selected_inputs,expected=404)

        def pin(lat,lon):
            row = next(item for item in self.owner.call(list_path)['items'] if item['external_id']==updated_id)
            self.owner.call('/v1/deliveries/'+row['id']+'/address-confirmations','POST',
                            {'lat':lat,'lon':lon},headers={'If-Match':str(row['version'])})
        pin(47.038,28.8247)
        checking = self.owner.call(selected_inputs)
        self.assertEqual((checking['stop_count'],checking['shift_count']),(1,1))
        self.assertEqual(self.owner.call(input_path)['stop_count'],0)
        ordinary_time=self.owner.call('/v1/planning-time','POST',{'date':date},key=unique())
        revision_time=self.owner.call('/v1/planning-time','POST',{'date':date,'replaces_route_id':old['id']},key=unique())
        self.assertEqual(self.owner.call(selected_inputs)['planning_time']['id'],revision_time['id'])
        stale = calculate(selected)
        self.assertEqual(stale['planning_time_session_id'],revision_time['id'])
        def current_route():
            return self.owner.call(dispatch_path)['items'][0]
        self.assertEqual(current_route()['id'],old['id'])
        blocked_publish = self.owner.call('/v1/plans/'+stale['id']+'/publish','POST',{},key=unique(),expected=409)
        self.assertEqual(blocked_publish['code'],'CONFIRM_REVISION_UNLOADED')
        pin(47.0285,28.8253)
        changed = self.owner.call('/v1/plans/'+stale['id']+'/publish','POST',{'confirm_unloaded':True},key=unique(),expected=409)
        self.assertEqual(changed['code'],'PLAN_STALE')
        self.assertTrue(changed['details']['route_changed'])
        self.assertEqual(current_route()['id'],old['id'])
        self.assertEqual(self.owner.call(selected_inputs)['planning_time']['id'],revision_time['id'])
        proposal = calculate(selected)
        duplicate = calculate(selected)
        path='/v1/plans/'+proposal['id']+'/publish'
        key=unique()
        publication={'confirm_unloaded':True,'draft_revision':proposal['draft_revision']}
        published=self.owner.call(path,'POST',publication,key=key)
        self.assertEqual(self.owner.call(path,'POST',publication,key=key),published)
        self.owner.call('/v1/plans/'+duplicate['id']+'/publish','POST',publication,key=unique(),expected=409)
        time_report=self.owner.call('/v1/reports/planning-time?date='+date)
        self.assertEqual((time_report['measured_count'],time_report['published_count']),(1,2))
        self.assertIsNone(time_report['items'][0]['duration_ms'])
        self.assertEqual((time_report['items'][1]['plan_id'],time_report['items'][1]['revision']),(proposal['id'],True))
        self.assertEqual(self.owner.call(input_path)['planning_time']['id'],ordinary_time['id'])
        self.owner.call('/v1/planning-time/'+ordinary_time['id'],'DELETE',expected=204)
        new = self.driver.call(route_path)['items'][0]
        self.assertEqual(new['series_id'],old['series_id'])
        self.assertEqual(new['version'],old['version']+1)
        self.assertEqual(new['replaces_route_version'],old['version'])
        self.assertIsNone(new['accepted_at'])
        self.assertEqual([stop['raw_text'] for stop in new['stops']],['Synthetic revised address'])
        late, acknowledgement = courier(old,'LOADED',2)
        self.assertEqual(acknowledgement['status'],'RECONCILE')
        self.assertIn(late['event_id'],[item['event_id'] for item in self.owner.call('/v1/dispatch/reconciliation?date='+date)['items']])
        self.assertIsNone(self.driver.call(route_path)['items'][0]['loaded_at'])
        self.assertEqual(courier(new,'ACCEPTED',3)[1]['status'],'ACCEPTED')

    @unittest.skipUnless(os.environ.get('RB_TEST_BILLING_PSQL'), 'Set an isolated database client for proof retention fixtures')
    def test_19_proof_erasure_hides_content_and_preserves_operational_history(self):
        policy = '/v1/company/data/proof-retention'
        export = '/v1/company/data/export'
        period = {'from': self.day, 'through': self.day}
        tenant = self.owner.call('/v1/session')['tenant_id']
        original = self.owner.call(export, 'POST', period)
        photo = next(item for item in original['proofs'] if item['kind']=='PHOTO')
        signature = next(item for item in original['proofs'] if item['kind']=='SIGNATURE')
        photo_id, signature_id = photo['id'], signature['id']
        item_path = '/v1/proofs/'
        root = os.environ.get('RB_TEST_PROOF_DIR')

        def sql(query):
            command = [os.environ['RB_TEST_BILLING_PSQL'], '-XqAtw', '-v', 'ON_ERROR_STOP=1', '-f', '-',
                       '--set=tenant='+tenant, '--set=photo='+photo_id, '--set=signature='+signature_id]
            return subprocess.run(command,input=query,text=True,capture_output=True,timeout=20,check=True).stdout.strip()

        def wait_for_sql(query, result):
            deadline = time.monotonic()+35
            while time.monotonic()<deadline:
                if sql(query)==result:
                    return
                time.sleep(.25)
            self.fail('Proof erasure worker did not reach the expected state')

        self.driver.call(policy, expected=403)
        self.driver.call(item_path+photo_id+'/erasure','POST',{'reason':'DATA_REQUEST'},expected=403)
        if os.environ.get('RB_SECOND_OWNER'):
            other = Client(os.environ['RB_SECOND_OWNER'],os.environ['RB_SECOND_PASSWORD'])
            other.call(item_path+photo_id+'/retention-hold','PUT',{'hold':True},expected=404)
            other.call(item_path+photo_id+'/erasure','POST',{'reason':'DATA_REQUEST'},expected=404)
            self.assertIsNone(other.call(policy)['days'])

        sql("""
            update proof_intents set uploaded_at=clock_timestamp()-interval '8 days'
            where tenant_id=:'tenant' and id in (:'photo', :'signature');
        """)
        hold_path = item_path+signature_id+'/retention-hold'
        signature_erasure = item_path+signature_id+'/erasure'
        self.assertEqual(self.owner.call(hold_path,'PUT',{'hold':True}),{'held':True})
        self.assertEqual(self.owner.call(hold_path,'PUT',{'hold':True}),{'held':True})
        self.assertEqual(self.owner.call(signature_erasure,'POST',{'reason':'DATA_REQUEST'},expected=409)['code'],'PROOF_ON_HOLD')
        saved = self.owner.call(policy+'?days=7')
        self.assertEqual((saved['days'],saved['eligible'],saved['held']),(None,1,1))
        current = self.owner.call(policy,'PUT',{'days':7},headers={'If-Match':str(saved['version'])})
        headers = {'If-Match':str(current['version'])}
        self.owner.call(policy+'/purge','POST',{},headers={'If-Match':str(saved['version'])},expected=412)
        photo_path = Path(root)/tenant/photo_id if root else None
        if photo_path:
            self.assertTrue(photo_path.is_file())
            parked = photo_path.with_suffix('.synthetic-test')
            photo_path.rename(parked)
            photo_path.mkdir()
        try:
            self.assertEqual(self.owner.call(policy+'/purge','POST',{},headers=headers),{'queued':1})
            self.assertEqual(self.owner.call(policy+'/purge','POST',{},headers=headers),{'queued':0})
            self.owner.call(item_path+photo_id+'/content',expected=404)
            media = {'Content-Type':'image/png'}
            retired = self.driver.call(item_path+photo_id+'/content','PUT',PNG,headers=media,expected=410)
            self.assertEqual(retired['code'],'PROOF_ERASURE_QUEUED')
            self.assertEqual(self.owner.call(item_path+signature_id+'/content',raw=True),signature_png(True))
            if photo_path:
                wait_for_sql("""
                    select (erase_retry_at > now()+interval '4 minutes' and erased_at is null)::int
                    from proof_intents where tenant_id=:'tenant' and id=:'photo';
                """,'1')
                self.assertEqual(self.owner.call(policy)['pending'],1)
        finally:
            if photo_path:
                photo_path.rmdir()
                parked.rename(photo_path)
                sql("""update proof_intents set erase_retry_at=now()
                     where tenant_id=:'tenant' and id=:'photo' and erase_requested_at is not null and erased_at is null;""")
        self.assertEqual(self.owner.call(hold_path,'PUT',{'hold':False}),{'held':False})
        self.assertEqual(self.owner.call(signature_erasure,'POST',{'reason':'DATA_REQUEST'},expected=202),{'queued':True})
        self.assertEqual(self.owner.call(signature_erasure,'POST',{'reason':'DATA_REQUEST'},expected=202),{'queued':True})
        wait_for_sql("""
            select count(*) from proof_intents where tenant_id=:'tenant' and id in (:'photo', :'signature')
            and erased_at is not null and sha256 is null;
        """,'2')
        if photo_path:
            self.assertFalse(photo_path.exists())
            self.assertFalse((Path(root)/tenant/signature_id).exists())
        self.assertEqual(self.owner.call(policy)['pending'],0)
        self.assertEqual(sql("""select count(*) from audit_log where tenant_id=:'tenant' and target_id=:'signature'
                         and action='PROOF_ERASURE_REQUESTED';"""),'1')
        updated = self.owner.call(export,'POST',period)
        self.assertEqual(updated['proofs'],[])
        self.assertEqual(updated['attempts'],original['attempts'])
        self.assertEqual(updated['cash'],original['cash'])

    def test_20_resolving_cross_source_identity_protects_routes_and_source_authority(self):
        day=(dt.date.fromisoformat(self.day)+dt.timedelta(days=19)).isoformat()
        shared='external-'+self.run_id
        same_address='distinct-'+self.run_id
        extra=self.owner.call('/v1/connections','POST',{'provider':'API','name':'Second source '+self.run_id})
        alternate=Client(bearer=extra['api_key'])
        primary_address={'raw_text':'Str. Ștefan cel Mare 15, Chișinău','country_code':'MD'}
        peer_address={'raw_text':'str  Stefan cel Mare 15, Chisinau','country_code':'MD'}
        primary=self.submit(row(shared,day,address=primary_address,cod={'amount_minor':10100,'currency':'MDL'}))['result']['items'][0]['delivery_id']

        def send(*items):
            accepted=alternate.call('/v1/import-batches','POST',batch(*items),key=unique(),expected=202)
            return alternate.job(accepted)['result']['items']

        imported=send(row(shared,day,address=peer_address,cod={'amount_minor':99900,'currency':'MDL'}),
                      row(same_address,day,address=peer_address))
        secondary, independent=[item['delivery_id'] for item in imported]
        compare='/v1/deliveries/'+primary+'/source-matches'
        daily='/v1/deliveries/source-matches?date='+day
        deliveries='/v1/deliveries?date='+day
        plan_inputs='/v1/planning-inputs?date='+day
        other_path='/v1/deliveries/'+secondary+'/source-matches'

        def by_id():
            return {item['id']:item for item in self.owner.call(deliveries)['items']}

        def choice(decision, ref, target, expected=204, path=compare):
            return self.owner.call(path,'POST',{'decision':decision,'candidate_id':target['id'],
                'reference_version':ref['version'],'candidate_version':target['version']},expected=expected)

        self.driver.call(compare,expected=403)
        if os.environ.get('RB_SECOND_OWNER'):
            other=Client(os.environ['RB_SECOND_OWNER'],os.environ['RB_SECOND_PASSWORD'])
            other.call(compare,expected=404)
            self.assertEqual(other.call(daily)['items'],[])
            other.call(compare,'POST',{'decision':'KEEP_REFERENCE','candidate_id':secondary,
                                      'reference_version':1,'candidate_version':1},expected=404)
        initial=self.owner.call(compare)
        self.assertEqual({item['id']:(item['same_id'],item['same_address']) for item in initial['items']},
                         {secondary:(True,True),independent:(False,True)})
        searched=self.owner.call(compare+'?external_id='+same_address)['items']
        self.assertEqual([item['id'] for item in searched],[independent])
        self.assertEqual({item['id'] for item in self.owner.call(daily)['items']},{primary,secondary})
        current=by_id()
        choice('KEEP_REFERENCE',current[secondary],current[independent],expected=409,path=other_path)
        choice('DISTINCT',current[primary],current[secondary])
        self.assertEqual(self.owner.call(daily)['items'],[])
        conflict=choice('KEEP_REFERENCE',current[primary],current[secondary],expected=409)
        self.assertEqual(conflict['code'],'SOURCE_REVIEWED_DISTINCT')
        reviewed=self.owner.call(compare+'?include_reviewed=true')['items']
        self.assertTrue(next(item for item in reviewed if item['id']==secondary)['reviewed_distinct'])
        choice('REOPEN',current[primary],current[secondary])
        self.assertEqual(len(self.owner.call(daily)['items']),2)

        self.owner.call('/v1/deliveries/address-confirmations','POST',{'items':[
            {'delivery_id':item['id'],'version':item['version'],'lat':47.0225,'lon':28.8379}
            for item in by_id().values()]})
        fleet=self.owner.call('/v1/fleet?date='+day)
        driver=next(item for item in fleet['drivers'] if item['name']=='Mihai Rusu')
        self.owner.call('/v1/fleet/shifts','POST',{'shift_date':day,'driver_id':driver['id'],
            'vehicle_id':fleet['vehicles'][0]['id'],'start_time':'08:00','end_time':'18:00'})
        body={'date':day,'depot_id':fleet['depots'][0]['id'],'search_budget_seconds':1}

        def compute():
            return self.owner.job(self.owner.call('/v1/planning-jobs','POST',body,key=unique(),expected=202))

        self.assertEqual(self.owner.call(plan_inputs)['stop_count'],3)
        previous=compute()
        current=by_id()
        choice('KEEP_REFERENCE',current[primary],current[secondary])
        choice('KEEP_REFERENCE',current[primary],current[secondary],expected=412)
        self.assertEqual(self.owner.call(daily)['items'],[])
        self.assertEqual(self.owner.call(other_path)['primary']['id'],primary)
        self.assertEqual({item['id'] for item in self.owner.call(deliveries+'&status=excluded')['items']},{secondary})
        history=self.owner.call('/v1/deliveries/'+secondary+'/history')['items']
        self.assertEqual(next(item for item in history if item['kind']=='DELIVERY_SOURCE_LINKED')['details']['primary_delivery_id'],primary)
        cancelled=send(row(shared,day,revision=2,operation='cancel'))[0]
        self.assertEqual(cancelled['source_primary_id'],primary)
        current=by_id()
        self.assertEqual((current[primary]['eligibility_state'],current[primary]['cod_minor']),('ready',10100))
        self.assertEqual(current[secondary]['eligibility_state'],'excluded')
        self.assertEqual(self.owner.call(plan_inputs)['stop_count'],2)
        invalidated=self.owner.call('/v1/plans/'+previous['id']+'/publish','POST',{},key=unique(),expected=409)
        self.assertEqual(invalidated['code'],'PLAN_STALE')
        self.assertIn(secondary,invalidated['details']['changed_deliveries'])

        new=compute()
        self.owner.call('/v1/plans/'+new['id']+'/publish','POST',{'draft_revision':new['draft_revision']},key=unique())
        live=self.owner.call('/v1/dispatch/routes?date='+day)['items'][0]
        self.assertEqual({item['delivery_id'] for item in live['stops']},{primary,independent})
        choice('UNLINK',current[primary],current[secondary])
        current=by_id()
        self.assertEqual(current[secondary]['eligibility_state'],'cancelled')
        refused=choice('KEEP_CANDIDATE',current[primary],current[secondary],expected=409)
        self.assertEqual(refused['code'],'SOURCE_DELIVERY_IN_USE')
        self.assertEqual(self.owner.call('/v1/dispatch/routes?date='+day)['items'][0]['id'],live['id'])

    def test_21_reconciliation_proof_stays_with_original_event_and_author(self):
        path='/v1/dispatch/reconciliation?date='+self.day
        reviewed=next(item for item in self.owner.call(path)['items']
                 if item['event_type']=='DELIVERED' and item['disposition']=='DUPLICATE')
        authority=self.driver.call('/v1/session')
        headers={'X-RouteBridge-Scope':authority['tenant_id']+':'+authority['user']['id']}
        event_id=reviewed['event_id']
        prepared=signature_png(True)
        proof={'proof_id':object_id(),'reconciliation_event_id':event_id,'kind':'SIGNATURE',
               'media_type':'image/png','size_bytes':len(prepared)}
        api='/v1/proofs/upload-intents'
        export='/v1/company/data/export'
        period={'from':self.day,'through':self.day}
        previous=self.owner.call(export,'POST',period)
        self.assertEqual(reviewed['proof_count'],0)
        self.other_driver.call(api,'POST',proof,expected=404)
        self.assertEqual(self.driver.call(api,'POST',proof,headers={'X-RouteBridge-Scope':object_id()+':'+authority['user']['id']},
                                         expected=409)['code'],'OFFLINE_SCOPE_CHANGED')
        self.driver.call(api,'POST',{**proof,'attempt_id':object_id()},expected=400)
        self.driver.call(api,'POST',{**proof,'reconciliation_event_id':object_id()},expected=404)
        intent=self.driver.call(api,'POST',proof,headers=headers,expected=201)
        upload=intent['upload_url']
        media={'Content-Type':'image/png',**headers}
        self.other_driver.call(upload,'PUT',prepared,headers={'Content-Type':'image/png'},expected=404)
        psql=os.environ.get('RB_TEST_BILLING_PSQL')
        if psql:
            subprocess.run([psql,'-XqAtw','-v','ON_ERROR_STOP=1','-f','-',
                '--set=proof='+proof['proof_id'],'--set=tenant='+authority['tenant_id']],input="""
                update proof_intents set expires_at=now()-interval '1 second'
                where tenant_id=:'tenant' and id=:'proof';
                """,text=True,capture_output=True,timeout=20,check=True)
            self.assertEqual(self.driver.call(upload,'PUT',prepared,headers=media,expected=410)['code'],'UPLOAD_INTENT_EXPIRED')
            self.assertEqual(self.driver.call(api,'POST',proof,headers=headers,expected=201),intent)
        self.driver.call(upload,'PUT',prepared,headers=media,expected=204)
        self.assertEqual(self.driver.call(api,'POST',proof,headers=headers,expected=201),intent)
        self.driver.call(upload,'PUT',prepared,headers=media,expected=204)
        listing='/v1/proofs?reconciliation_event_id='+event_id
        self.assertEqual([item['id'] for item in self.owner.call(listing)['items']],[proof['proof_id']])
        self.assertEqual([item['id'] for item in self.driver.call(listing)['items']],[proof['proof_id']])
        self.other_driver.call(listing,expected=404)
        if os.environ.get('RB_SECOND_OWNER'):
            outsider=Client(os.environ['RB_SECOND_OWNER'],os.environ['RB_SECOND_PASSWORD'])
            outsider.call(listing,expected=404)
            outsider.call(upload,expected=404)
        response_headers={}
        self.assertEqual(self.owner.call(upload,raw=True,response_headers=response_headers),prepared)
        self.assertIn('no-store',response_headers['cache-control'])
        final=next(item for item in self.owner.call(path)['items'] if item['event_id']==event_id)
        self.assertEqual((final['disposition'],final['proof_count']),('DUPLICATE',1))
        after=self.owner.call(export,'POST',period)
        self.assertEqual((after['attempts'],after['cash']),(previous['attempts'],previous['cash']))
        exported=next(item for item in after['proofs'] if item['id']==proof['proof_id'])
        self.assertEqual(exported['reconciliation_event_id'],event_id)
        self.assertNotIn('attempt_id',exported)

    def test_22_dispatcher_applies_verified_outcome_and_records_only_verified_cash(self):
        day=(dt.date.fromisoformat(self.day)+dt.timedelta(days=21)).isoformat()
        first,failed,zero=('manual-'+label+'-'+self.run_id for label in ('cash','failed','zero'))
        self.submit(row(first,day,cod={'amount_minor':50000,'currency':'MDL'}),row(failed,day),
                    row(zero,day,cod={'amount_minor':30000,'currency':'MDL'}))
        indexed={item['external_id']:item for item in self.owner.call('/v1/deliveries?date='+day)['items']}
        self.owner.call('/v1/deliveries/address-confirmations','POST',{'items':[
            {'delivery_id':item['id'],'version':item['version'],'lat':47.0225,'lon':28.8379} for item in indexed.values()]})
        fleet=self.owner.call('/v1/fleet?date='+day)
        driver=next(item for item in fleet['drivers'] if item['name']=='Mihai Rusu')
        self.owner.call('/v1/fleet/shifts','POST',{'shift_date':day,'driver_id':driver['id'],
            'vehicle_id':fleet['vehicles'][0]['id'],'start_time':'08:00','end_time':'18:00'})
        plan=self.owner.job(self.owner.call('/v1/planning-jobs','POST',{'date':day,'depot_id':fleet['depots'][0]['id'],
                            'search_budget_seconds':1},key=unique(),expected=202))
        self.owner.call('/v1/plans/'+plan['id']+'/publish','POST',{'draft_revision':plan['draft_revision']},key=unique())
        driver_path='/v1/driver/routes?date='+day
        route=self.driver.call(driver_path)['items'][0]
        route_id=route['id']
        stops={item['delivery_id']:item for item in route['stops']}
        device=object_id()
        events='/v1/driver/event-batches'

        def event(kind,sequence,external=None,**payload):
            item={'event_id':object_id(),'route_id':route_id,'route_version':route['version'],'sequence':sequence,
                  'type':kind,'occurred_at':dt.datetime.now(dt.timezone.utc).isoformat(),**payload}
            if external:
                delivery=indexed[external]['id']
                item.update(delivery_id=delivery,stop_id=stops[delivery]['id'],attempt_id=object_id())
            response=self.driver.call(events,'POST',{'device_id':device,'events':[item]},key=unique())
            return item,response['items'][0]

        self.assertEqual(event('ACCEPTED',1)[1]['status'],'ACCEPTED')
        self.assertEqual(event('LOADED',2)[1]['status'],'ACCEPTED')
        payment,conflict=event('DELIVERED',3,first,cash_minor=10000,currency='MDL',payment_method='CASH')
        self.assertEqual((conflict['status'],conflict['code']),('RECONCILE','CASH_AMOUNT_OR_CURRENCY'))

        def review(item):
            return '/v1/dispatch/reconciliation/'+item['event_id']+'/review'

        path=review(payment)
        preview=self.owner.call(path)
        self.assertEqual((preview['due_minor'],preview['reported_cash_minor'],preview['block_code']),(50000,10000,None))
        self.assertEqual(preview['reported_payment_method'],'CASH')
        self.assertTrue(preview['cash_confirmation_required'])
        version=preview['delivery_version']
        body={'disposition':'APPLIED','note':'Verified synthetic handoff and cash','confirm_result':True,
              'delivery_version':version,'cash_minor':25000,'currency':'MDL','payment_method':'TRANSFER'}
        self.driver.call(path,expected=403)
        self.driver.call(path,'POST',body,expected=403)
        if os.environ.get('RB_SECOND_OWNER'):
            outsider=Client(os.environ['RB_SECOND_OWNER'],os.environ['RB_SECOND_PASSWORD'])
            outsider.call(path,expected=404)
            outsider.call(path,'POST',body,expected=404)
        self.assertEqual(self.owner.call(path,'POST',{**body,'confirm_result':False},expected=400)['code'],'RECONCILIATION_CONFIRM_REQUIRED')
        self.assertEqual(self.owner.call(path,'POST',{**body,'delivery_version':version+1},expected=412)['code'],'VERSION_MISMATCH')
        self.assertEqual(self.owner.call(path,'POST',{**body,'cash_minor':None,'currency':None},expected=400)['code'],'RECONCILIATION_CASH_REQUIRED')
        self.assertEqual(self.owner.call(path,'POST',{'disposition':'ESCALATED','note':'Check cash with driver'}),{'disposition':'ESCALATED'})
        proof={'proof_id':object_id(),'reconciliation_event_id':payment['event_id'],'media_type':'image/png','size_bytes':len(PNG)}
        intent=self.driver.call('/v1/proofs/upload-intents','POST',proof,expected=201)
        self.driver.call(intent['upload_url'],'PUT',PNG,headers={'Content-Type':'image/png'},expected=204)

        second_operator=Client('dispecer@demo.routebridge.local')
        with concurrent.futures.ThreadPoolExecutor(2) as pool:
            results=list(pool.map(lambda owner:owner.call(path,'POST',body),[self.owner,second_operator]))
        self.assertEqual(results,[{'disposition':'APPLIED'},{'disposition':'APPLIED'}])
        self.assertEqual(self.owner.call(path,'POST',{**body,'cash_minor':26000},expected=409)['code'],'EVENT_REVIEW_ALREADY_RECORDED')
        saved=self.owner.call(path)
        self.assertEqual((saved['disposition'],saved['confirmed_cash_minor'],saved['due_minor']),('APPLIED',25000,50000))
        self.assertEqual(saved['confirmed_payment_method'],'TRANSFER')
        approved=next(item for item in self.driver.call(driver_path)['items'][0]['stops'] if item['id']==payment['stop_id'])
        self.assertEqual((approved['attempt_id'],approved['cargo_status'],approved['reconciled_event_id']),
                         (payment['attempt_id'],'DELIVERED',payment['event_id']))
        attached=self.owner.call('/v1/proofs?attempt_id='+payment['attempt_id'])['items']
        self.assertEqual([item['id'] for item in attached],[proof['proof_id']])
        attempt_intent={key:value for key,value in proof.items() if key!='reconciliation_event_id'}
        attempt_intent['attempt_id']=payment['attempt_id']
        self.assertEqual(self.driver.call('/v1/proofs/upload-intents','POST',attempt_intent,expected=201),intent)

        self.submit(row(failed,day,revision=2,operation='cancel'),row(zero,day,revision=2,operation='cancel'))
        failure,result=event('FAILED',4,failed,reason='Synthetic unsuccessful handoff')
        self.assertEqual(result['status'],'RECONCILE')
        failure_path=review(failure)
        no_payment={**body,'cash_minor':None,'currency':None,'payment_method':None}
        failure_body={**no_payment,'delivery_version':self.owner.call(failure_path)['delivery_version']}
        self.assertEqual(self.owner.call(failure_path,'POST',failure_body),{'disposition':'APPLIED'})
        not_collected,result=event('DELIVERED',5,zero)
        self.assertEqual(result['status'],'RECONCILE')
        zero_path=review(not_collected)
        zero_body={**no_payment,'delivery_version':self.owner.call(zero_path)['delivery_version'],'cash_minor':0}
        self.assertEqual(self.owner.call(zero_path,'POST',zero_body),{'disposition':'APPLIED'})

        before_return=self.owner.call('/v1/dispatch/routes?date='+day)['items'][0]
        self.assertEqual(before_return['cargo']['onboard_stops'],1)
        self.owner.call('/v1/dispatch/routes/'+route_id+'/stops/'+failure['stop_id']+'/return','POST',
                        {'reason':'Confirmed synthetic parcel return'},expected=204)
        latest,result=event('DELIVERED',6,failed)
        self.assertEqual(result['status'],'RECONCILE')
        returned_path=review(latest)
        returned_version=self.owner.call(returned_path)['delivery_version']
        refused=self.owner.call(returned_path,'POST',{**no_payment,'delivery_version':returned_version},expected=409)
        self.assertEqual(refused['code'],'RECONCILIATION_CUSTODY_CHANGED')
        self.owner.call('/v1/dispatch/routes/'+route_id+'/close','POST',{},expected=204)
        report=self.owner.call('/v1/reports/delivery-costs?date='+day)
        self.assertEqual([(r['type'],r['amount_minor']) for r in report['cash']],[('COLLECTED',25000)])
        self.assertEqual(report['cash'][0]['payment_method'],'TRANSFER')
        self.assertEqual(self.owner.call(zero_path)['confirmed_cash_minor'],0)
        history=self.owner.call('/v1/deliveries/'+indexed[first]['id']+'/history')['items']
        attempt=next(item for item in history if item['kind']=='DELIVERY_ATTEMPT')
        self.assertEqual(attempt['details']['reconciliation_note'],body['note'])
        export=self.owner.call('/v1/company/data/export','POST',{'from':day,'through':day})
        exported=next(item for item in export['attempts'] if item['id']==payment['attempt_id'])
        confirmation=exported['reconciliation']
        self.assertEqual((confirmation['event_id'],confirmation['note'],confirmation['confirmed_cash_minor']),
                         (payment['event_id'],body['note'],25000))
        self.assertTrue(any(item['id']==proof['proof_id'] and item['reconciliation_event_id']==confirmation['event_id']
                            for item in export['proofs']))

    def test_23_publication_confirms_the_current_backlog_even_when_count_is_unchanged(self):
        day=(dt.date.fromisoformat(self.day)+dt.timedelta(days=23)).isoformat()
        original,first,second=(prefix+self.run_id for prefix in ('planned-','backlog-first-','backlog-second-'))

        def prepare(external):
            result=self.submit(row(external,day))['result']['items'][0]
            delivery=result['delivery_id']
            item=next(item for item in self.owner.call('/v1/deliveries?date='+day)['items'] if item['id']==delivery)
            self.owner.call('/v1/deliveries/'+delivery+'/address-confirmations','POST',
                            {'lat':47.0225,'lon':28.8379},headers={'If-Match':str(item['version'])})
            return delivery

        planned=prepare(original)
        fleet=self.owner.call('/v1/fleet?date='+day)
        depot=fleet['depots'][0]['id']
        driver=next(row for row in fleet['drivers'] if row['name']=='Mihai Rusu')
        self.owner.call('/v1/fleet/shifts','POST',{'shift_date':day,'driver_id':driver['id'],
                        'vehicle_id':fleet['vehicles'][0]['id'],'start_time':'08:00','end_time':'18:00'})
        before=dt.datetime.now(dt.timezone.utc)
        plan=self.owner.job(self.owner.call('/v1/planning-jobs','POST',
                            {'date':day,'depot_id':depot,'search_budget_seconds':1},key=unique(),expected=202))
        manifest=plan['snapshot']['selection']
        self.assertEqual((manifest['date'],manifest['depot_id'],manifest['filter']),(day,depot,'READY_UNALLOCATED'))
        self.assertTrue(before<=dt.datetime.fromisoformat(manifest['cutoff_at'])<=dt.datetime.now(dt.timezone.utc))
        self.assertEqual(plan['changes']['new_deliveries'],[])

        first_id=prepare(first)
        plan_url='/v1/planning-jobs/'+plan['id']
        publish='/v1/plans/'+plan['id']+'/publish'
        preview=self.owner.call(plan_url)['changes']
        self.assertEqual(preview['new_deliveries'],[first_id])
        draft={'draft_revision':plan['draft_revision']}
        self.assertEqual(self.owner.call(publish,'POST',draft,key=unique(),expected=409)['code'],'NEW_DELIVERIES_IN_BACKLOG')
        approved={**draft,'leave_new_in_backlog':True,'backlog_hash':preview['backlog_hash']}
        self.assertEqual(self.owner.call(publish,'POST',{**approved,'backlog_hash':None},key=unique(),expected=409)['code'],
                         'PLAN_BACKLOG_CHANGED')

        self.submit(row(first,day,revision=2,operation='cancel'))
        empty=self.owner.call(publish,'POST',approved,key=unique(),expected=409)
        self.assertEqual((empty['code'],empty['details']['new_deliveries']),('PLAN_BACKLOG_CHANGED',[]))

        second_id=prepare(second)
        obsolete=self.owner.call(publish,'POST',approved,key=unique(),expected=409)
        self.assertEqual(obsolete['code'],'PLAN_BACKLOG_CHANGED')
        self.assertEqual(obsolete['details']['new_deliveries'],[second_id])
        self.assertNotEqual(obsolete['details']['backlog_hash'],preview['backlog_hash'])
        self.assertEqual(self.owner.call(plan_url)['state'],'DONE')
        execution='/v1/dispatch/routes?date='+day
        self.assertEqual(self.owner.call(execution)['items'],[])

        accepted={**approved,'backlog_hash':obsolete['details']['backlog_hash']}
        key=unique()
        published=self.owner.call(publish,'POST',accepted,key=key)
        self.assertEqual(self.owner.call(publish,'POST',accepted,key=key),published)
        self.assertEqual([stop['delivery_id'] for stop in self.owner.call(execution)['items'][0]['stops']],[planned])
        self.assertEqual([item['id'] for item in self.owner.call('/v1/planning-inputs?date='+day)['stops']],[second_id])

    def test_24_payment_method_and_cash_verification_preserve_a_versioned_record(self):
        day=(dt.date.fromisoformat(self.day)+dt.timedelta(days=25)).isoformat()
        cash,card,legacy,free=(name+'-'+self.run_id for name in ('cash-method','card-method','old-method','without-cod'))
        self.submit(*(row(ref,day,cod={'amount_minor':10000,'currency':'MDL'}) for ref in (cash,card,legacy)),row(free,day))
        deliveries={item['external_id']:item for item in self.owner.call('/v1/deliveries?date='+day)['items']}
        self.owner.call('/v1/deliveries/address-confirmations','POST',{'items':[
            {'delivery_id':item['id'],'version':item['version'],'lat':47.0225,'lon':28.8379}
            for item in deliveries.values()]})
        fleet=self.owner.call('/v1/fleet?date='+day)
        driver=next(item for item in fleet['drivers'] if item['name']=='Mihai Rusu')
        self.owner.call('/v1/fleet/shifts','POST',{'shift_date':day,'driver_id':driver['id'],
                        'vehicle_id':fleet['vehicles'][0]['id'],'start_time':'08:00','end_time':'18:00'})
        plan=self.owner.job(self.owner.call('/v1/planning-jobs','POST',{'date':day,'depot_id':fleet['depots'][0]['id'],
                            'search_budget_seconds':1},key=unique(),expected=202))
        self.owner.call('/v1/plans/'+plan['id']+'/publish','POST',{'draft_revision':plan['draft_revision']},key=unique())
        route=self.driver.call('/v1/driver/routes?date='+day)['items'][0]
        stops={stop['delivery_id']:stop for stop in route['stops']}
        device=object_id()

        def event(kind,sequence,external=None,**extra):
            body={'event_id':object_id(),'route_id':route['id'],'route_version':route['version'],'type':kind,
                  'occurred_at':dt.datetime.now(dt.timezone.utc).isoformat(),'sequence':sequence,**extra}
            if external:
                delivery=deliveries[external]['id']
                body.update(stop_id=stops[delivery]['id'],delivery_id=delivery,attempt_id=object_id())
            return body

        amount={'cash_minor':10000,'currency':'MDL'}
        event_path='/v1/driver/event-batches'
        batch_body={'device_id':device,'events':[event('ACCEPTED',1),event('LOADED',2),
            event('DELIVERED',3,cash,**amount,payment_method='CASH'),
            event('DELIVERED',4,card,**amount,payment_method='INVALID'),
            event('DELIVERED',5,card,**amount,payment_method='CARD'),
            event('DELIVERED',6,legacy,**amount),event('DELIVERED',7,free)]}
        key=unique()
        receipts=self.driver.call(event_path,'POST',batch_body,key=key)
        self.assertEqual(self.driver.call(event_path,'POST',batch_body,key=key),receipts)
        self.assertEqual([(item['status'],item.get('code')) for item in receipts['items']],
            [('ACCEPTED',None)]*3+[('REJECTED','INVALID_PAYMENT_METHOD')]+[('ACCEPTED',None)]*3)

        report='/v1/reports/delivery-costs?date='+day
        def register():
            return {entry['external_id']:entry for entry in self.owner.call(report)['cash'] if entry['type']=='COLLECTED'}
        self.assertEqual({name:entry['payment_method'] for name,entry in register().items()},
                         {cash:'CASH',card:'CARD',legacy:None})
        card_ledger='/v1/cash/'+register()[card]['id']
        self.assertEqual(self.owner.call(card_ledger+'/entries','POST',
            {'type':'HANDED_OVER','amount_minor':100,'reason':'Synthetic handover attempt'},key=unique(),expected=409)['code'],
            'CASH_HANDOVER_REQUIRES_CASH')

        cash_id=register()[cash]['id']
        entry_path='/v1/cash/'+cash_id+'/entries'
        verify_path='/v1/cash/'+cash_id+'/verifications'
        visit={'ledger_revision':0,'collected_minor':10000,'handed_over_minor':0,'note':'Checked the synthetic collection'}
        self.driver.call(verify_path,'POST',visit,key=unique(),expected=403)
        if os.environ.get('RB_SECOND_OWNER'):
            outsider=Client(os.environ['RB_SECOND_OWNER'],os.environ['RB_SECOND_PASSWORD'])
            outsider.call(verify_path,'POST',visit,key=unique(),expected=404)
        self.assertEqual(self.owner.call(verify_path,'POST',{**visit,'collected_minor':9000},key=unique(),expected=409)['code'],
                         'CASH_LEDGER_CHANGED')

        verification_key=unique()
        first=self.owner.call(verify_path,'POST',visit,key=verification_key)
        self.assertEqual(self.owner.call(verify_path,'POST',visit,key=verification_key),first)
        self.assertEqual(self.owner.call(verify_path,'POST',visit,key=unique(),expected=409)['code'],'CASH_ALREADY_VERIFIED')
        self.assertEqual(len(self.owner.call(report)['cash']),3)

        self.owner.call(entry_path,'POST',{'type':'HANDED_OVER','amount_minor':6000,'reason':'Counted synthetic notes'},key=unique())
        self.owner.call(entry_path,'POST',{'type':'CORRECTION','amount_minor':-500,'reason':'Corrected synthetic receipt'},key=unique())
        changed=register()[cash]
        self.assertEqual((changed['ledger_revision'],changed['collected_minor'],changed['handed_over_minor'],changed['verified_revision']),
                         (2,9500,6000,0))
        self.assertEqual(self.owner.call(verify_path,'POST',visit,key=unique(),expected=409)['code'],'CASH_LEDGER_CHANGED')
        self.assertEqual(self.owner.call(verify_path,'POST',visit,key=verification_key),first)
        reviewed=self.owner.call(verify_path,'POST',{'ledger_revision':2,'collected_minor':9500,
                                 'handed_over_minor':6000,'note':'Rechecked after the correction'},key=unique())
        current=register()[cash]
        self.assertEqual((current['verification_id'],current['verified_revision'],current['verified_collected_minor'],
                          current['verified_handed_over_minor']),(reviewed['id'],2,9500,6000))
        csv=self.owner.call('/v1/reports/cash.csv?date='+day,raw=True).decode('utf-8')
        self.assertIn('verified_handed_over_minor',csv)
        self.assertIn('Rechecked after the correction',csv)
        export=self.owner.call('/v1/company/data/export','POST',{'from':day,'through':day})
        self.assertEqual({(item['collected_id'],item['ledger_revision']) for item in export['cash_verifications']},
                         {(cash_id,0),(cash_id,2)})
        self.assertEqual(len(export['cash']),5)

    def test_25_planning_time_preserves_start_until_one_successful_publication(self):
        day=(dt.date.fromisoformat(self.day)+dt.timedelta(days=27)).isoformat()
        scope={'date':day}
        inputs='/v1/planning-inputs?date='+day
        report='/v1/reports/planning-time?date='+day
        start='/v1/planning-time'
        order=self.submit(row('planning-time-'+self.run_id,day))['result']['items'][0]
        self.owner.call('/v1/deliveries/'+order['delivery_id']+'/address-confirmations','POST',
                        {'lat':47.0225,'lon':28.8379},headers={'If-Match':'1'})
        fleet=self.owner.call('/v1/fleet?date='+day)
        driver=next(item for item in fleet['drivers'] if item['name']=='Mihai Rusu')
        self.owner.call('/v1/fleet/shifts','POST',{'shift_date':day,'driver_id':driver['id'],
                        'vehicle_id':fleet['vehicles'][0]['id'],'start_time':'08:00','end_time':'18:00'})
        request={**scope,'depot_id':fleet['depots'][0]['id'],'search_budget_seconds':1}

        def calculate():
            return self.owner.job(self.owner.call('/v1/planning-jobs','POST',request,key=unique(),expected=202))

        unmeasured=calculate()
        self.assertIsNone(unmeasured['planning_time_session_id'])
        self.assertIsNone(self.owner.call(report)['average_ms'])
        self.driver.call(start,'POST',scope,key=unique(),expected=403)
        start_key=unique()
        abandoned=self.owner.call(start,'POST',scope,key=start_key)
        self.assertEqual(self.owner.call(start,'POST',scope,key=start_key),abandoned)
        self.assertEqual(self.owner.call(start,'POST',scope,key=unique(),expected=409)['code'],'PLANNING_TIME_ALREADY_ACTIVE')
        other_date=(dt.date.fromisoformat(day)+dt.timedelta(days=1)).isoformat()
        self.assertEqual(self.owner.call(start,'POST',{'date':other_date},key=start_key,expected=409)['code'],'IDEMPOTENCY_CONFLICT')
        self.assertEqual(self.owner.call(inputs)['planning_time']['id'],abandoned['id'])
        if os.environ.get('RB_SECOND_OWNER'):
            outsider=Client(os.environ['RB_SECOND_OWNER'],os.environ['RB_SECOND_PASSWORD'])
            self.assertIsNone(outsider.call(inputs)['planning_time'])
            outsider.call(start+'/'+abandoned['id'],'DELETE',expected=404)
            self.assertEqual(outsider.call(report)['items'],[])
        self.assertIsNone(self.owner.call('/v1/planning-jobs/'+unmeasured['id'])['planning_time_session_id'])
        superseded=calculate()
        self.assertEqual(superseded['planning_time_session_id'],abandoned['id'])
        self.owner.call(start+'/'+abandoned['id'],'DELETE',expected=204)
        self.owner.call(start+'/'+abandoned['id'],'DELETE',expected=204)
        self.assertIsNone(self.owner.call(inputs)['planning_time'])
        self.assertIsNotNone(self.owner.call(start,'POST',scope,key=start_key)['cancelled_at'])
        live=self.owner.call(start,'POST',scope,key=unique())
        self.assertNotEqual(live['id'],abandoned['id'])
        trial=calculate()
        proposed=calculate()
        self.assertEqual(trial['planning_time_session_id'],proposed['planning_time_session_id'])
        self.assertEqual(proposed['planning_time_session_id'],live['id'])
        path='/v1/plans/'+proposed['id']+'/publish'
        key=unique()
        payload={'draft_revision':proposed['draft_revision']}
        posted=self.owner.call(path,'POST',payload,key=key)
        self.assertEqual(self.owner.call(path,'POST',payload,key=key),posted)
        result=self.owner.call(report)
        self.assertEqual((result['published_count'],result['measured_count']),(1,1))
        measured=result['items'][0]
        self.assertEqual((measured['plan_id'],measured['started_at'],measured['revision']),
                         (proposed['id'],live['started_at'],False))
        interval=dt.datetime.fromisoformat(measured['published_at'])-dt.datetime.fromisoformat(measured['started_at'])
        self.assertGreater(measured['duration_ms'],0)
        self.assertAlmostEqual(measured['duration_ms'],interval.total_seconds()*1000,delta=1)
        self.assertEqual(result['average_ms'],measured['duration_ms'])
        self.assertIsNone(self.owner.call(inputs)['planning_time'])
        self.assertEqual(self.owner.call(start+'/'+live['id'],'DELETE',expected=409)['code'],'PLANNING_TIME_ALREADY_PUBLISHED')
        export=self.owner.call('/v1/company/data/export','POST',{'from':day,'through':day})
        self.assertEqual([(row['id'],row['plan_id'],row['duration_ms']) for row in export['planning_times']],
                         [(live['id'],proposed['id'],measured['duration_ms'])])

    def test_26_punctuality_uses_the_published_window_and_the_required_observation(self):
        day=(dt.date.fromisoformat(self.day)+dt.timedelta(days=29)).isoformat()
        kinds={'early':'service_start','finish':'service_end','missing':'service_start',
               'late':'service_end','start':'service_start','reversed':'service_start'}
        external={kind:'timing-'+kind+'-'+self.run_id for kind in kinds}
        self.submit(*(row(ref,day,window={'start':'10:00','end':'12:00'},window_rule=kinds[kind],service_seconds=900)
                      for kind,ref in external.items()))
        deliveries={item['external_id']:item for item in self.owner.call('/v1/deliveries?date='+day)['items']}
        self.owner.call('/v1/deliveries/address-confirmations','POST',{'items':[
            {'delivery_id':item['id'],'version':item['version'],'lat':47.0225,'lon':28.8379}
            for item in deliveries.values()]})
        fleet=self.owner.call('/v1/fleet?date='+day)
        driver=next(item for item in fleet['drivers'] if item['name']=='Mihai Rusu')
        self.owner.call('/v1/fleet/shifts','POST',{'shift_date':day,'driver_id':driver['id'],
                        'vehicle_id':fleet['vehicles'][0]['id'],'start_time':'08:00','end_time':'18:00'})
        plan=self.owner.job(self.owner.call('/v1/planning-jobs','POST',{'date':day,'depot_id':fleet['depots'][0]['id'],
                            'search_budget_seconds':1},key=unique(),expected=202))
        self.owner.call('/v1/plans/'+plan['id']+'/publish','POST',{'draft_revision':plan['draft_revision']},key=unique())
        route_url='/v1/driver/routes?date='+day
        route=self.driver.call(route_url)['items'][0]
        stops={stop['delivery_id']:stop for stop in route['stops']}
        by_kind={kind:stops[deliveries[ref]['id']] for kind,ref in external.items()}
        for kind,rule in kinds.items():
            stop=by_kind[kind]
            self.assertEqual(stop['window_rule_snapshot'],rule)
            duration=dt.datetime.fromisoformat(stop['window_end_at'])-dt.datetime.fromisoformat(stop['window_start_at'])
            self.assertEqual(duration,dt.timedelta(hours=2))

        def event(kind,stop=None,at=None):
            payload={'event_id':object_id(),'route_id':route['id'],'route_version':route['version'],'type':kind,
                     'occurred_at':at or dt.datetime.now(dt.timezone.utc).isoformat()}
            if stop:
                payload.update(stop_id=by_kind[stop]['id'],delivery_id=by_kind[stop]['delivery_id'])
                if kind!='SERVICE_STARTED':
                    payload['attempt_id']=object_id()
            return payload

        def after(timestamp,**delta):
            return (dt.datetime.fromisoformat(timestamp)+dt.timedelta(**delta)).isoformat()

        accepted_route=event('ACCEPTED')
        loaded=event('LOADED')
        start_at=by_kind['start']['window_start_at']
        early=event('SERVICE_STARTED','early')
        finish=event('DELIVERED','finish',by_kind['finish']['window_end_at'])
        late=event('DELIVERED','late',after(by_kind['late']['window_end_at'],seconds=1))
        start=event('SERVICE_STARTED','start',start_at)
        duplicate=event('SERVICE_STARTED','start',after(by_kind['start']['window_end_at'],minutes=1))
        started_end=event('DELIVERED','start',after(by_kind['start']['window_end_at'],minutes=5))
        reversed_start=event('SERVICE_STARTED','reversed',after(by_kind['reversed']['window_start_at'],minutes=20))
        reversed_end=event('DELIVERED','reversed',by_kind['reversed']['window_start_at'])
        early_end=event('DELIVERED','early')
        missing=event('DELIVERED','missing')
        items=[accepted_route,loaded,early,early_end,finish,missing,late,start,duplicate,started_end,reversed_start,reversed_end]
        for seq,item in enumerate(items,1):
            item['sequence']=seq
        event_url='/v1/driver/event-batches'
        body={'device_id':object_id(),'events':items}
        key=unique()
        accepted=self.driver.call(event_url,'POST',body,key=key)
        self.assertEqual(self.driver.call(event_url,'POST',body,key=key),accepted)
        self.assertTrue(all(result['status']=='ACCEPTED' for result in accepted['items']))
        served=next(stop for stop in self.driver.call(route_url)['items'][0]['stops'] if stop['id']==by_kind['start']['id'])
        self.assertEqual(dt.datetime.fromisoformat(served['service_started_at']),dt.datetime.fromisoformat(start_at))
        report_url='/v1/reports/punctuality?date='+day
        before=self.owner.call(report_url)
        self.assertEqual((before['delivered_count'],before['measured_count'],before['early_count'],
                          before['missing_start_count'],before['unreliable_time_count']),(6,1,1,1,4))
        self.driver.call(report_url,expected=403)
        if os.environ.get('RB_SECOND_OWNER'):
            outsider=Client(os.environ['RB_SECOND_OWNER'],os.environ['RB_SECOND_PASSWORD'])
            self.assertEqual(outsider.call(report_url)['delivered_count'],0)

        psql=os.environ.get('RB_TEST_BILLING_PSQL')
        if psql:
            tenant=self.owner.call('/v1/session')['tenant_id']
            future_ids=','.join(item['event_id'] for item in [finish,late,start,duplicate,started_end,reversed_start,reversed_end])
            subprocess.run([psql,'-XqAtw','-v','ON_ERROR_STOP=1','-f','-','--set=tenant='+tenant,'--set=events='+future_ids],
                input="""
                update execution_events set received_at=(payload->>'occurred_at')::timestamptz+interval '1 second'
                where tenant_id=:'tenant' and event_id=any(string_to_array(:'events',',')::uuid[]);
                """,text=True,capture_output=True,timeout=20,check=True)
            metrics=self.owner.call(report_url)
            self.assertEqual((metrics['delivered_count'],metrics['measured_count'],metrics['on_time_count'],
                              metrics['early_count'],metrics['late_count'],metrics['missing_window_count'],
                              metrics['missing_start_count'],metrics['unreliable_time_count']),(6,4,2,1,1,0,1,1))
            self.submit(row(external['finish'],day,revision=2,window={'start':'14:00','end':'14:30'},
                            window_rule='service_end',service_seconds=900))
            self.assertEqual(self.owner.call(report_url),metrics)
            exported=self.owner.call('/v1/company/data/export','POST',{'from':day,'through':day})
            classification={item['id']:item['punctuality_status'] for item in exported['attempts']}
            self.assertEqual(classification[finish['attempt_id']],'ON_TIME')
            self.assertEqual(classification[started_end['attempt_id']],'ON_TIME')
            self.assertEqual(classification[late['attempt_id']],'LATE')
            history=self.owner.call('/v1/deliveries/'+by_kind['finish']['delivery_id']+'/history')['items']
            observed=next(item['details'] for item in history if item['kind']=='DELIVERY_ATTEMPT')
            self.assertEqual((observed['punctuality_status'],observed['window_rule']),('ON_TIME','service_end'))

    def test_27_pilot_indicators_use_the_same_routes_for_observations_and_denominators(self):
        beginning=dt.date.fromisoformat(self.day)+dt.timedelta(days=31)
        days=[(beginning+dt.timedelta(days=offset)).isoformat() for offset in range(4)]
        drivers=['Mihai Rusu','Irina Munteanu','Vlad Ciobanu']
        accounts=[self.driver,self.other_driver,Client('curier3@demo.routebridge.local')]

        def publish(day,groups):
            refs={prefix:'indicator-'+prefix+'-'+self.run_id for group in groups for prefix in group}
            self.submit(*(row(ref,day) for ref in refs.values()))
            deliveries={item['external_id']:item for item in self.owner.call('/v1/deliveries?date='+day)['items']}
            self.owner.call('/v1/deliveries/address-confirmations','POST',{'items':[
                {'delivery_id':item['id'],'version':item['version'],'lat':47.0225,'lon':28.8379}
                for item in deliveries.values()]})
            fleet=self.owner.call('/v1/fleet?date='+day)
            locks={}
            for index,group in enumerate(groups):
                driver=next(item for item in fleet['drivers'] if item['name']==drivers[index])
                shift=self.owner.call('/v1/fleet/shifts','POST',{'shift_date':day,'driver_id':driver['id'],
                    'vehicle_id':fleet['vehicles'][index]['id'],'start_time':'08:00','end_time':'18:00'})['id']
                locks.update({deliveries[refs[prefix]]['id']:shift for prefix in group})
            proposal=self.owner.job(self.owner.call('/v1/planning-jobs','POST',{'date':day,'depot_id':fleet['depots'][0]['id'],
                                      'search_budget_seconds':1,'locks':locks},key=unique(),expected=202))
            self.owner.call('/v1/plans/'+proposal['id']+'/publish','POST',{'draft_revision':proposal['draft_revision']},key=unique())
            return {deliveries[ref]['id']:prefix for prefix,ref in refs.items()}

        def complete(day,account,refs,failures,measurement=None):
            route=account.call('/v1/driver/routes?date='+day)['items'][0]
            path='/v1/dispatch/routes/'+route['id']
            queue=[]
            def add(kind,stop=None):
                event={'event_id':object_id(),'route_id':route['id'],'route_version':route['version'],'type':kind,
                       'sequence':len(queue)+1,'occurred_at':dt.datetime.now(dt.timezone.utc).isoformat()}
                if stop:
                    event.update(stop_id=stop['id'],delivery_id=stop['delivery_id'],attempt_id=object_id())
                if kind=='FAILED':
                    event['reason']='Synthetic failed delivery'
                queue.append(event)
            add('ACCEPTED')
            add('LOADED')
            for stop in route['stops']:
                add('FAILED' if refs[stop['delivery_id']] in failures else 'DELIVERED',stop)
            receipts=account.call('/v1/driver/event-batches','POST',{'device_id':object_id(),'events':queue},key=unique())
            self.assertTrue(all(item['status']=='ACCEPTED' for item in receipts['items']))
            for stop in route['stops']:
                if refs[stop['delivery_id']] in failures:
                    self.owner.call(path+'/stops/'+stop['id']+'/return','POST',{'reason':'Synthetic physical return'},expected=204)
            self.owner.call(path+'/close','POST',{},expected=204)
            if measurement is not None:
                distance,cost=measurement
                self.owner.call(path+'/measurement','PUT',{'source':'ODOMETER','reference':'Synthetic measurement',
                    'distance_meters':distance,'duration_seconds':2800,'cost_minor':cost},headers={'If-Match':'0'})

        refs=publish(days[0],[['a-ok','a-failed'],['b-first','b-second'],['c-failed']])
        complete(days[0],accounts[0],refs,{'a-failed'},(9000,12000))
        complete(days[0],accounts[1],refs,set(),(6000,None))
        complete(days[0],accounts[2],refs,{'c-failed'},(5000,3000))
        refs=publish(days[2],[['unmeasured']])
        complete(days[2],accounts[0],refs,set())
        publish(days[3],[['planned-only']])
        query='?from='+days[0]+'&through='+days[3]
        path='/v1/reports/pilot-indicators'
        report=self.owner.call(path+query)
        total=report['totals']
        self.assertEqual((total['days'],total['published_days'],total['used_days'],total['planned_stops']),(4,3,2,7))
        self.assertEqual((total['successful_attempts'],total['attempts']),(4,6))
        self.assertAlmostEqual(total['success_ratio'],4/6,places=5)
        self.assertEqual((total['distance_routes'],total['distance_delivered'],total['measured_meters']),(3,3,20000))
        self.assertAlmostEqual(total['measured_meters_per_delivery'],20000/3,places=3)
        self.assertEqual((total['cost_routes'],total['cost_delivered'],total['measured_cost_minor'],total['cost_minor_per_delivery']),
                         (2,1,15000,15000))
        self.assertAlmostEqual(total['planned_meters_per_stop'],total['planned_meters']/7,places=3)
        self.assertEqual([entry['date'] for entry in report['days']],days)
        self.assertIsNone(report['days'][1]['success_ratio'])
        self.assertIsNone(report['days'][2]['measured_meters_per_delivery'])
        self.assertEqual((report['days'][3]['published_days'],report['days'][3]['used_days']),(1,0))
        lines=list(csv.DictReader(self.owner.call(path+'.csv'+query,raw=True).decode('utf-8').splitlines()))
        self.assertEqual([line['scope'] for line in lines],['DAY']*4+['TOTAL'])
        self.assertEqual((lines[-1]['published_days'],lines[-1]['used_days'],float(lines[-1]['cost_minor_per_delivery'])),
                         ('3','2',15000))
        self.assertEqual(lines[1]['measured_cost_minor'],'')
        self.driver.call(path+query,expected=403)
        if os.environ.get('RB_SECOND_OWNER'):
            outsider=Client(os.environ['RB_SECOND_OWNER'],os.environ['RB_SECOND_PASSWORD'])
            self.assertEqual(outsider.call(path+query)['totals']['successful_attempts'],0)
        month=(beginning+dt.timedelta(days=30)).isoformat()
        self.assertEqual(len(self.owner.call(path+'?from='+days[0]+'&through='+month)['days']),31)
        oversized=(beginning+dt.timedelta(days=31)).isoformat()
        self.assertEqual(self.owner.call(path+'?from='+days[0]+'&through='+oversized,expected=400)['code'],
                         'INVALID_PILOT_REPORT_PERIOD')
