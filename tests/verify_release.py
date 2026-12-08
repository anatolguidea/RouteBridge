"""Probe the release stack with synthetic credentials in an isolated environment."""

import argparse
import base64
import datetime as dt
from hashlib import sha256
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import time
from urllib.parse import urlencode, urlsplit
from urllib.request import HTTPCookieProcessor

from test_mfa import totp
from test_pilot import Client, object_id, row, signature_png, unique
from test_road_restrictions import DEPOT, GEOCODER_ADDRESS, STOP

ROOT = Path(__file__).resolve().parent.parent
COURIER = "release-courier@qa.routebridge.local"
CASH_MINOR = 1250


def verify_offline_route_shell(public):
    shell = public.call("/", raw=True)
    assert b'<div id="root">' in shell
    worker_headers = {}
    worker = public.call("/sw.js", raw=True, response_headers=worker_headers)
    assert "content-security-policy" in worker_headers and "strict-transport-security" in worker_headers
    assert "no-cache" in worker_headers.get("cache-control", "")
    manifest = re.search(rb"^const offlineAssets = (\[[^\r\n]+\])$", worker, re.MULTILINE)
    assert manifest, "The served service worker must include the stamped offline assets"
    offline_assets = set(json.loads(manifest[1]))
    offline_assets.update(reference.decode("ascii") for reference in re.findall(rb'(?:href|src)="(/assets/[^"]+)"', shell))
    previews = [asset for asset in offline_assets if re.fullmatch(r"/assets/MapView-[A-Za-z0-9_-]+\.js", asset)]
    assert len(previews) == 1, "The offline shell must include the route preview script"
    assert not any(asset.startswith("/assets/mapRenderer-") for asset in offline_assets), (
        "Installing the offline shell must not wait for the interactive map assets")

    def describe(path, content):
        return {"path": path, "bytes": len(content), "sha256": sha256(content).hexdigest()}

    def fetch_asset(path, content_types):
        headers = {}
        content = public.call(path, raw=True, response_headers=headers)
        assert content and headers.get("content-type", "").split(";")[0] in content_types, path
        return content

    script_types = {"text/javascript", "application/javascript"}
    preview_path, = previews
    preview = fetch_asset(preview_path, script_types)
    scripts = set(re.findall(rb"(?<![\w-])mapRenderer-[A-Za-z0-9_-]+\.js\b", preview))
    stylesheets = set(re.findall(rb"(?<![\w-])mapRenderer-[A-Za-z0-9_-]+\.css\b", preview))
    assert len(scripts) == len(stylesheets) == 1, "The preview must reference the separate renderer and stylesheet"
    renderer_path = "/assets/" + scripts.pop().decode("ascii")
    stylesheet_path = "/assets/" + stylesheets.pop().decode("ascii")
    renderer_file = re.escape(renderer_path.rsplit("/", 1)[1].encode("ascii"))
    assert re.search(rb"\bimport\s*\(\s*['\"]\./" + renderer_file + rb"['\"]\s*\)", preview), (
        "The preview must load the interactive renderer asynchronously")
    renderer = fetch_asset(renderer_path, script_types)
    stylesheet = fetch_asset(stylesheet_path, {"text/css"})
    print("Verified the offline map shell and separately served interactive assets through HTTPS.", flush=True)
    return {
        "service_worker": describe("/sw.js", worker),
        "preview": describe(preview_path, preview),
        "renderer": describe(renderer_path, renderer),
        "stylesheet": describe(stylesheet_path, stylesheet),
    }


def browser(base):
    assert urlsplit(base).scheme == "https" and urlsplit(base).hostname == "127.0.0.1"
    client = Client(base=base)
    jar = next(handler.cookiejar for handler in client.opener.handlers if isinstance(handler, HTTPCookieProcessor))
    return client, jar


def login(base, email, password, expected=204):
    client, jar = browser(base)
    headers = {}
    client.call("/v1/session/login", "POST", urlencode({"username": email, "password": password}).encode(),
                headers={"Content-Type": "application/x-www-form-urlencoded"}, expected=expected, response_headers=headers)
    client.csrf = None
    if expected == 204:
        cookie = next(cookie for cookie in jar if cookie.name == "RB_SESSION")
        assert cookie.secure and cookie.has_nonstandard_attr("HttpOnly"), "Session cookie must be Secure and HttpOnly"
        assert cookie.get_nonstandard_attr("SameSite") == "Lax", "Session cookie must use SameSite=Lax"
    return client


def enroll_owner(owner, email):
    owner.call("/v1/session", expected=403)
    endpoint = "/v1/session/mfa"
    assert owner.call(endpoint)["state"] == "ENROLL"
    issue = subprocess.run([sys.executable, ROOT / "infra" / "issue-mfa-ticket.py", email, "--operator", "release-check",
                            "--reason", "isolated release verification", "--psql", os.environ["RB_RELEASE_TEST_PSQL"]],
                           check=True, stdout=subprocess.PIPE, text=True, timeout=20)
    provision = owner.call(endpoint + "/setup", "POST", {"ticket": issue.stdout.strip()})
    code = totp(base64.b32decode(provision["secret"]), int(time.time()) // 30)
    owner.call(endpoint + "/verify", "POST", {"code": code}, expected=204)
    session = owner.call("/v1/session")
    assert session["role"] == "OWNER" and not session["demo"]
    return session


def check_optimizer(base, token):
    client = Client(base=base, bearer=token)
    request = {
        "snapshot_id": "release-check", "input_hash": "release-check", "matrix_version": "test",
        "search_budget_seconds": 1, "durations": [[0, 100], [125, 0]], "distances": [[0, 850], [900, 0]],
        "stops": [{"id": "test-stop", "allowed": ["shift"], "required": True, "grams": 2000, "earliest": 400,
                   "latest": 1900, "service_seconds": 40, "skip_penalty_scaled": 0, "volume_cm3": 500}],
        "vehicles": [{"id": "shift", "capacity_grams": 8000, "capacity_cm3": 1500, "start": 0, "end": 2800,
                      "loading_seconds": 60, "break_start": 600, "break_seconds": 180, "fixed_cost_minor": 20,
                      "cost_per_km_minor": 14, "cost_per_min_minor": 3}],
    }
    # Send a token-bearing request so the test helper never fetches an API CSRF token from the optimizer.
    Client(base=base, bearer="invalid").call("/solve", "POST", request, expected=403)
    assert client.call("/solve", "POST", [], expected=400)["code"] == "INVALID_INPUT"
    invalid_budget = {**request, "search_budget_seconds": True}
    assert client.call("/solve", "POST", invalid_budget, expected=400)["code"] == "INVALID_SEARCH_BUDGET"
    result = client.call("/solve", "POST", request)
    assert result["status"] in ("FEASIBLE", "FEASIBLE_TIME_LIMIT"), result["status"]
    assert result["routes"][0]["distance_meters"] == 1750


def verify_optimizer_monitor_recovery(monitor):
    deadline = time.monotonic() + 45
    while time.monotonic() < deadline:
        metrics = monitor.call("/actuator/prometheus", raw=True)
        if b"routebridge_optimizer_reachable 1.0" in metrics.splitlines():
            print("Verified the private optimizer metric recovered without restarting the API.")
            return
        time.sleep(1)
    raise AssertionError("The optimizer came back but the private reachability metric did not recover")


def download_proofs(courier, proofs):
    for proof_id, digest in proofs.items():
        headers = {}
        image = courier.call(f"/v1/proofs/{proof_id}/content", raw=True, response_headers=headers)
        assert sha256(image).hexdigest() == digest
        assert headers["content-type"] == "image/png" and headers["cache-control"] == "no-store"


def upload_proof(courier, request, content):
    intent = courier.call("/v1/proofs/upload-intents", "POST", request, expected=201)
    courier.call(intent["upload_url"], "PUT", content, headers={"Content-Type": "image/png"}, expected=204)


def verify_orphan_reconciliation(container, tenant, proof_id):
    # Reuse a registered proof ID in the other tenant, where the file has no intent.
    subprocess.run(["docker", "exec", container, "sh", "-ec", """
        umask 077
        directory="/app/proofs/$1"
        mkdir -p "$directory"
        orphan="$directory/$2"
        abandoned="$directory/upload-$2-12341.tmp"
        fresh="$directory/upload-$2-12342.tmp"
        quarantine="/app/proofs/.quarantine/$1/$2"
        printf 'release orphan fixture\\n' > "$orphan"
        printf 'abandoned upload\\n' > "$abandoned"
        printf 'fresh upload\\n' > "$fresh"
        touch -t 200001010000 "$orphan" "$abandoned"
        remaining=30
        while test -e "$orphan" || test -e "$abandoned"; do
            remaining=$((remaining - 1))
            test "$remaining" -gt 0
            sleep 1
        done
        test "$(cat "$fresh")" = 'fresh upload'
        set -- "$quarantine/"*
        test "$#" -eq 1
        test "$(cat "$1")" = 'release orphan fixture'
        test "$(stat -c %a "$quarantine")" = 700
        test "$(stat -c %a "$1")" = 600
        """, "fixture", tenant, proof_id], check=True, timeout=40)


def wait_for_proof_inventory(monitors, unavailable):
    missing = f"routebridge_proofs_unavailable {unavailable}.0".encode()
    errors = b"routebridge_proofs_reconciliation_errors 0.0"
    deadline = time.monotonic() + 30
    while time.monotonic() < deadline:
        snapshots = [monitor.call("/actuator/prometheus", raw=True).splitlines() for monitor in monitors]
        if all(missing in snapshot and errors in snapshot for snapshot in snapshots):
            return
        time.sleep(.5)
    raise AssertionError(f"Both replicas must report {unavailable} unavailable proofs and zero reconciliation errors")


def verify_proof_integrity(courier, container, tenant, other_tenant, request, document):
    proof_id = request["proof_id"]
    path = f"/v1/proofs/{proof_id}/content"
    verify_orphan_reconciliation(container, other_tenant, proof_id)
    courier.call("/v1/session/tenant", "POST", {"tenant_id": other_tenant}, expected=204)
    courier.call(path, expected=404)
    courier.call("/v1/session/tenant", "POST", {"tenant_id": tenant}, expected=204)
    assert courier.call(path, headers={"Range": "bytes=0-7"}, expected=206, raw=True) == document[:8]
    monitors = [Client(base=os.environ[key], bearer=os.environ["RB_MONITORING_TOKEN"])
                for key in ("RB_RELEASE_METRICS_BASE", "RB_REPLICA_PEER_BASE")]
    # Overwrite one byte of the synthetic fixture without changing its size.
    subprocess.run(["docker", "exec", "-i", container, "sh", "-ec",
                    'test -f "$1"; dd of="$1" bs=1 conv=notrunc 2>/dev/null', "fixture",
                    f"/app/proofs/{tenant}/{proof_id}"], input=b"\x00", check=True, timeout=20)
    for headers in ({}, {"Range": "bytes=0-7"}):
        assert courier.call(path, headers=headers, expected=503)["code"] == "PROOF_STORAGE_UNAVAILABLE"
    wait_for_proof_inventory(monitors, 1)
    upload_proof(courier, request, document)
    download_proofs(courier, {proof_id: sha256(document).hexdigest()})
    wait_for_proof_inventory(monitors, 0)
    print("Verified scheduled proof reconciliation, private quarantine, tenant isolation and metric recovery on both replicas.")
    print("Verified proof hashes for downloads and rejected same-length damage until the original was uploaded again.")


def next_projection(producer, revision, stage):
    projection, = producer.call("/v1/exchange/projections")["items"]
    assert (projection["revision"], projection["payload"]["stage"]) == (revision, stage)
    return projection


def projection_row(sql, **parameters):
    command = [os.environ["RB_RELEASE_TEST_PSQL"], "-XqAtw", "-v", "ON_ERROR_STOP=1", "-f", "-"]
    command.extend(f"--set={key}={value}" for key, value in parameters.items())
    return subprocess.run(command, input=sql, capture_output=True, text=True, check=True, timeout=20).stdout.strip()


def prepare_recovery(base, owner, producer, delivery, day, fixture):
    password = os.environ["RB_RELEASE_COURIER_PASSWORD"]
    invite = owner.call("/v1/members/invitations", "POST", {"email": COURIER, "role": "DRIVER"})
    name = "Release recovery courier"
    signup, _ = browser(base)
    signup.call("/v1/invitations/accept", "POST", {"token": invite["token"], "password": password, "name": name})
    courier = login(base, COURIER, password)
    driver_session = courier.call("/v1/session")
    assert driver_session["role"] == "DRIVER"
    other_tenant = object_id()
    subprocess.run([os.environ["RB_RELEASE_TEST_PSQL"], "-Xq", "-v", "ON_ERROR_STOP=1", "-v", f"tenant={other_tenant}",
                    "-v", f"courier={driver_session['user']['id']}"], text=True, check=True, timeout=20, input="""
        BEGIN;
        INSERT INTO tenants(id,name) VALUES (:'tenant','ZZZ Release recovery isolation');
        INSERT INTO memberships(tenant_id,user_id,role) VALUES (:'tenant',:'courier','DISPATCHER');
        COMMIT;
        """)
    settings_path = "/v1/company/settings"
    settings = owner.call(settings_path)["settings"]
    owner.call(settings_path, "PUT", {**settings, "evidence_policy": "receipt_and_document"},
               headers={"If-Match": str(settings["version"])})
    depot = owner.call("/v1/fleet/depots", "POST", {"name": "Release depot", "address": "Synthetic",
                       "lat": DEPOT[1], "lon": DEPOT[0], "loading_seconds": 0})
    vehicle = owner.call("/v1/fleet/vehicles", "POST", {"name": "Release vehicle", "plate": "QA-RELEASE",
                         "capacity_grams": 12000, "cost_per_km_minor": 100, "cost_per_min_minor": 30, "fixed_cost_minor": 50})
    fleet = owner.call(f"/v1/fleet?date={day}")
    driver = next(person for person in fleet["drivers"] if person["name"] == name)
    shift = owner.call("/v1/fleet/shifts", "POST", {"shift_date": day, "vehicle_id": vehicle["id"], "driver_id": driver["id"],
                       "start_time": "08:00", "end_time": "18:00"})
    owner.call(f"/v1/deliveries/{delivery}/address-confirmations", "POST", {"lat": STOP[1], "lon": STOP[0]}, headers={"If-Match": "1"})
    planning_request = {"date": day, "depot_id": depot["id"],
                        "manual_routes": [{"vehicle": shift["id"], "stop_ids": [delivery]}]}
    for hits, misses in ((0, 1), (1, 0)):
        plan = owner.job(owner.call("/v1/planning-jobs", "POST", planning_request, key=unique(), expected=202))
        result = plan["result"]
        assert plan["attempts"] == 1 and 0 <= plan["queue_ms"] <= plan["proposal_ms"]
        assert result["status"] == "FEASIBLE" and result["solver_version"] == "manual-1"
        timings = result["proposal_timings"]
        assert (timings["matrix_cache_hits"], timings["matrix_cache_misses"]) == (hits, misses)
        assert 0 <= timings["validation_ms"] <= plan["proposal_ms"]
        assert 0 <= timings["geometry_ms"] <= plan["proposal_ms"]
        assert 0 <= result["matrix_ms"] <= plan["proposal_ms"]
    print("Verified the planned matrix miss, the next job's hit, and the separate measurements through HTTPS.")
    owner.call(f"/v1/plans/{plan['id']}/publish", "POST", {"draft_revision": plan["draft_revision"]}, key=unique())
    route, = courier.call(f"/v1/driver/routes?date={day}")["items"]
    stop = next(item for item in route["stops"] if item["delivery_id"] == delivery)
    assert (stop["cod_minor"], stop["currency"]) == (CASH_MINOR, "MDL")
    assert stop["evidence_policy"] == "receipt_and_document"
    signature, document = signature_png(True), signature_png(False)
    receipt, document_id, archived_signature, warehouse_signature = (object_id() for _ in range(4))
    signer_nonce = object_id()
    signer_commitment = sha256(f"routebridge-receipt-signer-v1\n{signer_nonce}\nAna\nTest".encode()).hexdigest()
    attempt = object_id()
    context = {"route_id": route["id"], "route_version": route["version"], "occurred_at": dt.datetime.now(dt.timezone.utc).isoformat()}
    events = [{**context, "event_id": object_id(), "sequence": i, "type": kind}
              for i, kind in enumerate(("ACCEPTED", "LOADED", "EN_ROUTE", "SERVICE_STARTED", "DELIVERED"), 1)]
    for event in events[2:]:
        event.update(stop_id=stop["id"], delivery_id=delivery)
    receipt_digest, document_digest = sha256(signature).hexdigest(), sha256(document).hexdigest()
    events[-1].update(attempt_id=attempt, cash_minor=CASH_MINOR, currency="MDL",
                      payment_method="CASH", confirmation={"files": [
                          {"proof_id": receipt, "kind": "RECEIPT", "sha256": receipt_digest,
                           "signer_commitment": signer_commitment},
                          {"proof_id": document_id, "kind": "DOCUMENT", "sha256": document_digest}]})
    event_batch = {"device_id": object_id(), "events": events}
    event_key = unique()
    result = courier.call("/v1/driver/event-batches", "POST", event_batch, key=event_key)
    assert [event["status"] for event in result["items"]] == ["ACCEPTED"] * len(events), result
    assert courier.call("/v1/driver/event-batches", "POST", event_batch, key=event_key) == result
    for revision, stage in enumerate(("allocated", "accepted", "loaded", "en_route", "at_stop"), 1):
        projection = next_projection(producer, revision, stage)
        assert producer.call(f"/v1/exchange/projections/{projection['id']}/ack", "PUT")["acknowledged"]
    pending = next_projection(producer, 6, "delivered")
    assert pending["payload"]["history"][0]["documentation"] == "pending"
    document_request = {"proof_id": document_id, "attempt_id": attempt, "kind": "DOCUMENT",
                        "media_type": "image/png", "size_bytes": len(document)}
    upload_proof(courier, document_request, document)
    upload_proof(courier, {"proof_id": archived_signature, "attempt_id": attempt, "kind": "SIGNATURE",
                          "media_type": "image/png", "size_bytes": len(signature)}, signature)
    upload_proof(courier, {"proof_id": warehouse_signature, "loading_route_id": route["id"], "kind": "HANDOVER",
                          "signer_first_name": "Victor", "signer_last_name": "Test", "media_type": "image/png",
                          "size_bytes": len(signature)}, signature)
    proofs = {document_id: document_digest, archived_signature: receipt_digest, warehouse_signature: receipt_digest}
    download_proofs(courier, proofs)
    pending_erasure = None
    if container := os.environ.get("RB_RELEASE_PROOF_FIXTURE_API"):
        verify_proof_integrity(courier, container, driver_session["tenant_id"], other_tenant, document_request, document)
        pending_erasure = object_id()
        upload_proof(courier, {"proof_id": pending_erasure, "loading_route_id": route["id"], "kind": "DOCUMENT",
                              "media_type": "image/png", "size_bytes": len(document)}, document)
        path = f"/v1/proofs/{pending_erasure}"
        assert owner.call(path + "/erasure", "POST", {"reason": "DATA_REQUEST"}, expected=202) == {"queued": True}
        courier.call(path + "/content", expected=404)
        deferred = projection_row("""
            UPDATE proof_intents SET erase_retry_at=statement_timestamp()+interval '2 hours'
            WHERE tenant_id=:'tenant' AND id=:'proof' AND erase_requested_at IS NOT NULL AND erased_at IS NULL
            RETURNING id;
            """, tenant=driver_session["tenant_id"], proof=pending_erasure)
        assert deferred == pending_erasure, "Keep the synthetic erasure pending through the source API restarts"
    courier.call(f"/v1/proofs/{receipt}/content", expected=404)
    assert next_projection(producer, 6, "delivered") == pending
    assert producer.call(f"/v1/exchange/projections/{pending['id']}/defer", "PUT",
                         {"retry_after_seconds": 3600})["deferred"]
    assert producer.call("/v1/exchange/projections")["items"] == []
    retry_at = projection_row("""
        SELECT retry_at FROM source_projection_feed
        WHERE tenant_id=:'tenant' AND id=:'projection' AND acknowledged_at IS NULL AND retry_at>statement_timestamp();
        """, tenant=driver_session["tenant_id"], projection=pending["id"])
    assert dt.datetime.fromisoformat(retry_at).utcoffset() is not None
    jar = next(handler.cookiejar for handler in courier.opener.handlers if isinstance(handler, HTTPCookieProcessor))
    session_cookie = next(cookie.value for cookie in jar if cookie.name == "RB_SESSION")
    with fixture.open("x", encoding="utf-8") as output:
        receipt_request = {"proof_id": receipt, "attempt_id": attempt, "kind": "RECEIPT", "media_type": "image/png",
                           "size_bytes": len(signature), "signer_first_name": "Ana", "signer_last_name": "Test",
                           "signer_nonce": signer_nonce}
        json.dump({"cookie": session_cookie, "tenant": driver_session["tenant_id"], "other_tenant": other_tenant,
                   "day": day, "delivery": delivery, "route": route["id"], "proofs": proofs, "warehouse_signature": warehouse_signature,
                   "pending_erasure": pending_erasure,
                   "source_key": producer.bearer, "pending_projection": pending, "retry_at": retry_at,
                   "event_key": event_key, "event_batch": event_batch, "event_result": result,
                   "receipt_request": receipt_request, "receipt_digest": receipt_digest}, output)
    print("Verified the delivery and warehouse handover, and left the named delivery receipt on the simulated phone.")
    return depot["id"], vehicle["id"], driver["id"]


def verify_optimizer_recovery(owner, producer, fleet_ids, day, fingerprint, start_optimizer):
    depot, vehicle, driver = fleet_ids
    next_day = (dt.date.fromisoformat(day) + dt.timedelta(days=1)).isoformat()
    received = producer.call("/v1/import-batches", "POST", {
        "schema_version": "1.1", "items": [row("release-retry-" + unique(), next_day)],
    }, key=unique(), expected=202, headers={"X-RouteBridge-Source-Schema": fingerprint})
    delivery = producer.job(received)["result"]["items"][0]["delivery_id"]
    owner.call(f"/v1/deliveries/{delivery}/address-confirmations", "POST", {"lat": STOP[1], "lon": STOP[0]},
               headers={"If-Match": "1"})
    owner.call("/v1/fleet/shifts", "POST", {"shift_date": next_day, "vehicle_id": vehicle, "driver_id": driver,
               "start_time": "08:00", "end_time": "18:00"})
    request = owner.call("/v1/planning-jobs", "POST", {"date": next_day, "depot_id": depot,
                         "search_budget_seconds": 5}, key=unique(), expected=202)
    deadline = time.monotonic() + 30
    while time.monotonic() < deadline:
        status = owner.call(request["status_url"])
        if status["state"] == "QUEUED" and status["error_code"] == "OPTIMIZER_UNAVAILABLE":
            assert status["attempts"] >= 1
            break
        assert status["state"] in {"QUEUED", "RUNNING"}, status["state"]
        time.sleep(.25)
    else:
        raise AssertionError("The automatic plan did not report that the optimizer was unavailable")

    print("Verified MFA, imports, a manual route, courier execution and proofs with the optimizer absent.", flush=True)
    base = subprocess.check_output([start_optimizer], text=True, timeout=120).strip()
    completed = owner.job(request, timeout=90)
    assert completed["id"] == request["job_id"] and completed["attempts"] >= 2
    assert completed["result"]["status"] in {"FEASIBLE", "FEASIBLE_TIME_LIMIT"}
    route, = completed["result"]["routes"]
    assert [stop["id"] for stop in route["stops"]] == [delivery]
    assert route["geometry"]["coordinates"]
    print("Verified that the original automatic planning job completed after the optimizer started.")
    return base


def verify_recovery(base, fixture):
    target = json.loads(fixture.read_text(encoding="utf-8"))
    Client(base=base).call("/v1/session", headers={"Cookie": "RB_SESSION=" + target["cookie"]}, expected=401)
    courier = login(base, COURIER, os.environ["RB_RELEASE_COURIER_PASSWORD"])
    courier.call("/v1/session/tenant", "POST", {"tenant_id": target["tenant"]}, expected=204)
    route, = courier.call(f"/v1/driver/routes?date={target['day']}")["items"]
    assert route["id"] == target["route"]
    stop = next(item for item in route["stops"] if item["delivery_id"] == target["delivery"])
    assert stop["stage"] == "delivered" and stop["documentation_status"] == "pending", stop
    download_proofs(courier, target["proofs"])
    warehouse, = courier.call(f"/v1/proofs?loading_route_id={route['id']}")["items"]
    assert (warehouse["id"], warehouse["kind"], warehouse["signer_role"], warehouse["signer_first_name"],
            warehouse["signer_last_name"]) == (target["warehouse_signature"], "HANDOVER", "warehouse_sender", "Victor", "Test")
    receipt = target["receipt_request"]
    receipt_id = receipt["proof_id"]
    courier.call(f"/v1/proofs/{receipt_id}/content", expected=404)
    courier.call("/v1/session/tenant", "POST", {"tenant_id": target["other_tenant"]}, expected=204)
    for proof_id in target["proofs"]:
        courier.call(f"/v1/proofs/{proof_id}/content", expected=404)
    courier.call("/v1/session/tenant", "POST", {"tenant_id": target["tenant"]}, expected=204)
    for key in (target["event_key"], unique()):
        replay = courier.call("/v1/driver/event-batches", "POST", target["event_batch"], key=key)
        assert replay == target["event_result"]
    producer = Client(base=base, bearer=target["source_key"])
    assert producer.call("/v1/exchange/projections")["items"] == []
    expected_id = target["pending_projection"]["id"]
    expired = projection_row("""
        UPDATE source_projection_feed SET retry_at=statement_timestamp()-interval '1 second'
        WHERE tenant_id=:'tenant' AND id=:'projection' AND acknowledged_at IS NULL
          AND retry_at=:'retry_at'::timestamptz AND retry_at>statement_timestamp()
        RETURNING id;
        """, tenant=target["tenant"], projection=expected_id, retry_at=target["retry_at"])
    assert expired == expected_id, "The restored projection must retain the original retry deadline"
    pending = next_projection(producer, 6, "delivered")
    assert pending == target["pending_projection"]
    assert producer.call(f"/v1/exchange/projections/{pending['id']}/ack", "PUT")["acknowledged"]
    assert producer.call("/v1/exchange/projections")["items"] == []
    mismatch = courier.call("/v1/proofs/upload-intents", "POST", {**receipt, "signer_last_name": "Changed"}, expected=409)
    assert mismatch["code"] == "PROOF_SIGNER_MISMATCH"
    courier.call(f"/v1/proofs/{receipt_id}/content", expected=404)
    for _ in range(2):
        upload_proof(courier, receipt, signature_png(True))
    download_proofs(courier, {receipt_id: target["receipt_digest"]})
    attached = courier.call(f"/v1/proofs?attempt_id={receipt['attempt_id']}")["items"]
    restored_receipt, = [proof for proof in attached if proof["kind"] == "RECEIPT"]
    assert len(attached) == 3 and restored_receipt["id"] == receipt_id
    assert (restored_receipt["signer_first_name"], restored_receipt["signer_last_name"]) == ("Ana", "Test")
    complete = next_projection(producer, 7, "delivered")
    assert complete["external_id"] == pending["external_id"]
    assert complete["payload"]["history"][0]["documentation"] == "complete"
    assert producer.call(f"/v1/exchange/projections/{complete['id']}/ack", "PUT")["acknowledged"]
    assert producer.call("/v1/exchange/projections")["items"] == []
    print("Verified restored proofs and resumed the pending signed receipt with its original signer and a single completion projection.")
    if pending_erasure := target.get("pending_erasure"):
        courier.call(f"/v1/proofs/{pending_erasure}/content", expected=404)
        deadline = time.monotonic() + 35
        while time.monotonic() < deadline:
            state = projection_row("""
                SELECT (p.erased_at IS NOT NULL AND p.sha256 IS NULL AND p.erase_retry_at IS NULL)::int
                    || '/' || (SELECT count(*) FROM audit_log a WHERE a.tenant_id=p.tenant_id
                        AND a.target_id=p.id AND a.action='PROOF_ERASED')
                FROM proof_intents p WHERE p.tenant_id=:'tenant' AND p.id=:'proof';
                """, tenant=target["tenant"], proof=pending_erasure)
            if state == "1/1":
                return
            time.sleep(.5)
        raise AssertionError("The restored proof erasure was not confirmed exactly once")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    recovery = parser.add_mutually_exclusive_group()
    recovery.add_argument("--prepare-recovery", type=Path)
    recovery.add_argument("--verify-recovery", type=Path)
    parser.add_argument("--web-assets-report", type=Path)
    options = parser.parse_args()
    base = os.environ["RB_RELEASE_TEST_BASE"]
    url = urlsplit(base)
    if url.scheme != "https" or url.hostname != "127.0.0.1" or url.path or url.query or url.fragment or url.username:
        raise SystemExit("Use the isolated HTTPS loopback Compose environment")
    if options.verify_recovery:
        verify_recovery(base, options.verify_recovery)
        return
    public = Client(base=base)
    assert public.call("/actuator/health")["status"] == "UP"
    offline_shell = verify_offline_route_shell(public)
    if options.web_assets_report:
        with options.web_assets_report.open("x", encoding="utf-8") as report:
            json.dump(offline_shell, report)
            report.write("\n")
    public.call("/actuator/prometheus", raw=True, expected=404)
    login(base, "dispecer@demo.routebridge.local", os.environ["RB_BOOTSTRAP_PASSWORD"], expected=401)

    email = os.environ["RB_BOOTSTRAP_EMAIL"]
    owner = login(base, email, os.environ["RB_BOOTSTRAP_PASSWORD"])
    assert projection_row("""
        select exists(select 1 from request_address_windows where scope='LOGIN' and address_hash=:'address');
        """, address=sha256(b"127.0.0.1").hexdigest()) == "t", "The TLS ingress did not preserve the verified client IP"
    enroll_owner(owner, email)

    instance = "release-" + unique()
    source = owner.call("/v1/connections", "POST", {"provider": "API", "name": "Release fixture",
                        "adapter_profile": "onec-http-exchange", "source_instance_key": instance})
    producer = Client(base=base, bearer=source["api_key"])
    fingerprint = sha256(b"RouteBridge release exchange fixture").hexdigest()
    producer.call("/v1/exchange/heartbeat", "POST", {"protocol": "1", "source_instance": instance,
                  "schema_fingerprint": fingerprint, "agent_version": "1.0.0", "queued": 1})
    day = (dt.date.today() + dt.timedelta(days=1)).isoformat()
    address = {"raw_text": "Synthetic test address", "country_code": "MD", **GEOCODER_ADDRESS}
    payload = {"schema_version": "1.1", "items": [row("release-" + unique(), day, address=address,
              cod={"amount_minor": CASH_MINOR, "currency": "MDL"})]}
    received = producer.call("/v1/import-batches", "POST", payload, key=unique(), expected=202,
                             headers={"X-RouteBridge-Source-Schema": fingerprint})
    result = producer.job(received)["result"]
    assert result["results"] == {"created": 1}
    delivery = result["items"][0]["delivery_id"]
    if os.environ.get("RB_RELEASE_GEOCODER_CHECK") == "true":
        def quota():
            return next(item for item in owner.call("/v1/technical-usage")["items"] if item["resource"] == "GEOCODER_REQUESTS")

        before = quota()
        remaining = (dt.datetime.fromisoformat(before["reset_at"]) - dt.datetime.now(dt.timezone.utc)).total_seconds()
        if 0 < remaining < 8:
            time.sleep(remaining + 0.1)
            before = quota()
        path = f"/v1/deliveries/{delivery}/address-candidates"
        candidates = owner.call(path)
        assert candidates == [{"lat": STOP[1], "lon": STOP[0], "label": "Secondary release candidate",
                               "precision": "house_number_match"}]
        assert owner.call(path) == candidates
        after = quota()
        assert after["reset_at"] == before["reset_at"] and after["used"] == before["used"] + 2
        print("Verified the secondary geocoder through the delivery API and the shared request quota.")

    private_base = os.environ["RB_RELEASE_METRICS_BASE"]
    Client(base=private_base, bearer="invalid").call("/actuator/prometheus", raw=True, expected=401)
    monitor = Client(base=private_base, bearer=os.environ["RB_MONITORING_TOKEN"])
    metrics = monitor.call("/actuator/prometheus", raw=True)
    assert b"routebridge_jobs_ready" in metrics
    samples = {line.split()[0] for line in metrics.splitlines() if line and not line.startswith(b"#")}
    expected = {b"routebridge_source_projections_ready", b"routebridge_source_projections_deferred",
                b"routebridge_source_projections_oldest_pending_seconds"}
    assert expected <= samples, expected - samples
    start_optimizer = os.environ.get("RB_RELEASE_START_OPTIMIZER")
    if start_optimizer:
        if not options.prepare_recovery:
            parser.error("RB_RELEASE_START_OPTIMIZER requires --prepare-recovery")
        assert b"routebridge_optimizer_reachable 0.0" in metrics.splitlines()
        fleet_ids = prepare_recovery(base, owner, producer, delivery, day, options.prepare_recovery)
        optimizer_base = verify_optimizer_recovery(owner, producer, fleet_ids, day, fingerprint, start_optimizer)
        verify_optimizer_monitor_recovery(monitor)
    else:
        optimizer_base = os.environ["RB_RELEASE_OPTIMIZER_BASE"]
        if options.prepare_recovery:
            prepare_recovery(base, owner, producer, delivery, day, options.prepare_recovery)
    check_optimizer(optimizer_base, os.environ["RB_OPTIMIZER_TOKEN"])
    print("Verified release web assets, Secure session cookie, MFA, import, private metrics and optimizer.")


if __name__ == "__main__":
    main()
