"""Write a compatible fixture on V33 and read it after upgrade or rollback."""

import argparse
import datetime as dt
from hashlib import sha256
import json
import os
from pathlib import Path

from test_pilot import Client, batch, object_id, row, signature_png, unique
from verify_release import (CASH_MINOR, COURIER, DEPOT, STOP, browser, download_proofs,
                            enroll_owner, login, projection_row, upload_proof)


def prepare(base):
    email = os.environ["RB_BOOTSTRAP_EMAIL"]
    owner = login(base, email, os.environ["RB_BOOTSTRAP_PASSWORD"])
    tenant = enroll_owner(owner, email)["tenant_id"]
    name = "Upgrade fixture courier"
    password = os.environ["RB_RELEASE_COURIER_PASSWORD"]
    invite = owner.call("/v1/members/invitations", "POST", {"email": COURIER, "role": "DRIVER"})
    signup, _ = browser(base)
    signup.call("/v1/invitations/accept", "POST", {"token": invite["token"], "password": password, "name": name})
    courier = login(base, COURIER, password)
    courier_id = courier.call("/v1/session")["user"]["id"]
    other_tenant = object_id()
    projection_row("""
        BEGIN;
        INSERT INTO tenants(id,name) VALUES (:'tenant','ZZZ Upgrade fixture isolation');
        INSERT INTO memberships(tenant_id,user_id,role) VALUES (:'tenant',:'courier','DISPATCHER');
        COMMIT;
        """, tenant=other_tenant, courier=courier_id)

    day = (dt.date.today() + dt.timedelta(days=1)).isoformat()
    source = owner.call("/v1/connections", "POST", {"provider": "API", "name": "Upgrade fixture source"})
    producer = Client(base=base, bearer=source["api_key"])
    payload = batch(row("upgrade-fixture", day, cod={"amount_minor": CASH_MINOR, "currency": "MDL"}))
    result = producer.job(producer.call("/v1/import-batches", "POST", payload, key=unique(), expected=202))["result"]
    delivery = result["items"][0]["delivery_id"]
    owner.call(f"/v1/deliveries/{delivery}/address-confirmations", "POST", {"lat": STOP[1], "lon": STOP[0]},
               headers={"If-Match": "1"})
    depot = owner.call("/v1/fleet/depots", "POST", {"name": "Upgrade depot", "address": "Synthetic",
                       "lat": DEPOT[1], "lon": DEPOT[0], "loading_seconds": 0})
    vehicle = owner.call("/v1/fleet/vehicles", "POST", {"name": "Upgrade vehicle", "plate": "QA-UPGRADE",
                         "capacity_grams": 12000, "cost_per_km_minor": 100,
                         "cost_per_min_minor": 30, "fixed_cost_minor": 50})
    driver = next(person for person in owner.call(f"/v1/fleet?date={day}")["drivers"] if person["name"] == name)
    shift = owner.call("/v1/fleet/shifts", "POST", {"shift_date": day, "vehicle_id": vehicle["id"], "driver_id": driver["id"],
                       "start_time": "08:00", "end_time": "18:00"})
    plan = owner.job(owner.call("/v1/planning-jobs", "POST", {"date": day, "depot_id": depot["id"],
                     "manual_routes": [{"vehicle": shift["id"], "stop_ids": [delivery]}]}, key=unique(), expected=202))
    owner.call(f"/v1/plans/{plan['id']}/publish", "POST", {"draft_revision": plan["draft_revision"]}, key=unique())
    route, = courier.call(f"/v1/driver/routes?date={day}")["items"]
    stop, = route["stops"]
    occurred = dt.datetime.now(dt.timezone.utc).isoformat()
    events = [{"route_id": route["id"], "route_version": route["version"], "occurred_at": occurred,
               "event_id": object_id(), "sequence": sequence, "type": kind}
              for sequence, kind in enumerate(("ACCEPTED", "LOADED", "SERVICE_STARTED", "DELIVERED"), 1)]
    for event in events[2:]:
        event.update(stop_id=stop["id"], delivery_id=delivery)
    attempt = object_id()
    events[-1].update(attempt_id=attempt, cash_minor=CASH_MINOR, currency="MDL", payment_method="CASH")
    event_batch = {"device_id": object_id(), "events": events}
    accepted = courier.call("/v1/driver/event-batches", "POST", event_batch, key=unique())
    assert [event["status"] for event in accepted["items"]] == ["ACCEPTED"] * len(events), accepted

    receipt, document = object_id(), object_id()
    signature_bytes, document_bytes = signature_png(True), signature_png(False)
    upload_proof(courier, {"proof_id": receipt, "kind": "RECEIPT", "attempt_id": attempt,
                           "media_type": "image/png", "size_bytes": len(signature_bytes),
                           "signer_first_name": "Ana", "signer_last_name": "Test"}, signature_bytes)
    upload_proof(courier, {"proof_id": document, "kind": "DOCUMENT", "attempt_id": attempt,
                           "media_type": "image/png", "size_bytes": len(document_bytes)}, document_bytes)
    return {"day": day, "tenant": tenant, "other_tenant": other_tenant, "route": route["id"], "delivery": delivery,
            "attempt": attempt, "receipt": receipt, "proofs": {receipt: sha256(signature_bytes).hexdigest(),
                                                                 document: sha256(document_bytes).hexdigest()}}


def verify(base, fixture):
    courier = login(base, COURIER, os.environ["RB_RELEASE_COURIER_PASSWORD"])
    courier.call("/v1/session/tenant", "POST", {"tenant_id": fixture["tenant"]}, expected=204)
    route, = courier.call(f"/v1/driver/routes?date={fixture['day']}")["items"]
    assert route["id"] == fixture["route"]
    stop, = route["stops"]
    assert (stop["delivery_id"], stop["attempt_id"], stop["execution_state"], stop["cod_minor"], stop["currency"]) == (
        fixture["delivery"], fixture["attempt"], "delivered", CASH_MINOR, "MDL")
    download_proofs(courier, fixture["proofs"])
    proofs = courier.call(f"/v1/proofs?attempt_id={fixture['attempt']}")["items"]
    receipt, = [proof for proof in proofs if (proof["id"], proof["kind"]) == (fixture["receipt"], "RECEIPT")]
    assert (receipt["signer_first_name"], receipt["signer_last_name"]) == ("Ana", "Test")
    assert len(proofs) == 2
    cash = projection_row("""
        SELECT count(*) || '/' || sum(amount_minor) || '/' || min(currency) || '/' || min(payment_method)
        FROM cash_transactions WHERE tenant_id=:'tenant' AND delivery_id=:'delivery'
          AND attempt_id=:'attempt' AND type='COLLECTED';
        """, tenant=fixture["tenant"], delivery=fixture["delivery"], attempt=fixture["attempt"])
    assert cash == f"1/{CASH_MINOR}/MDL/CASH"
    courier.call("/v1/session/tenant", "POST", {"tenant_id": fixture["other_tenant"]}, expected=204)
    for proof_id in fixture["proofs"]:
        courier.call(f"/v1/proofs/{proof_id}/content", expected=404)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("operation", choices=("prepare", "verify"))
    parser.add_argument("fixture", type=Path)
    args = parser.parse_args()
    base = os.environ["RB_RELEASE_TEST_BASE"]
    if args.operation == "prepare":
        fixture = prepare(base)
        verify(base, fixture)
        args.fixture.write_text(json.dumps(fixture), encoding="utf-8")
    else:
        verify(base, json.loads(args.fixture.read_text(encoding="utf-8")))


if __name__ == "__main__":
    main()
