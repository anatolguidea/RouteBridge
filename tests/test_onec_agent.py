import datetime as dt
import json
import sqlite3
import tempfile
import threading
import unittest
from contextlib import closing
from decimal import Decimal
from http.server import BaseHTTPRequestHandler, HTTPServer
from io import StringIO
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock, call, patch
from urllib.parse import parse_qs, urlsplit

from integrations.onec.agent import Agent, Endpoint, ExchangeError, OData, backup_queue, cycle, digest, encoded, locked_queue, main


CONFIG = {"routebridge_url": "https://routes.example", "source_instance": "onec-a"}
SCHEMA = "a" * 64
CONNECTION = "00000000-0000-4000-8000-000000000001"
PROFILE = {"id": CONNECTION, "external_account_id": "onec:onec-a", "source_schema_hash": SCHEMA}
JOB = "/v1/import-batches/00000000-0000-4000-8000-000000000002"
ITEM = {"source_record_id": "042"}
RECEIPT = {"row": 1, "source_record_id": "042", "result": "created"}
PROJECTION = {"id": "00000000-0000-4000-8000-000000000003", "revision": 1, "external_id": "order-a",
              "payload": {"state": "accepted"}}
FEED = {"protocol": "1", "items": [PROJECTION]}
EMPTY_FEED = {"protocol": "1", "items": []}
ACK = f"/v1/exchange/projections/{PROJECTION['id']}/ack"


class OnecAgent(unittest.TestCase):
    def test_discovery_reads_a_utf8_profile_with_a_bom_and_cyrillic_fields(self):
        with tempfile.TemporaryDirectory() as directory:
            config = Path(directory) / "profile.json"
            queue = Path(directory) / "queue.sqlite3"
            config.write_text(json.dumps({"odata_url": "https://local.example", "entity": "Документ_Отгрузка"},
                                         ensure_ascii=False), encoding="utf-8-sig")
            args = ["agent.py", "--config", str(config), "--queue", str(queue), "--discover"]
            with patch("sys.argv", args), patch("sys.stdout", new_callable=StringIO) as output, patch("os.umask"), \
                 patch("integrations.onec.agent.OData") as odata:
                odata.return_value.metadata.return_value = (SCHEMA, ["Адрес"])
                main()
            self.assertEqual(odata.call_args.args[0]["entity"], "Документ_Отгрузка")
            self.assertEqual(json.loads(output.getvalue()), {"schema_fingerprint": SCHEMA, "fields": ["Адрес"]})
            self.assertFalse(queue.exists())

    def test_odata_reports_an_unavailable_time_zone_before_contacting_the_source(self):
        profile = {"odata_url": "https://local.example", "entity": "Document_Sales",
                   "mapping": {}, "timezone": "RouteBridge/Unknown"}
        with patch.dict("os.environ", {"RB_ONEC_SOURCE_USER": "qa", "RB_ONEC_SOURCE_PASSWORD": "fixture"}), \
             self.assertRaisesRegex(ExchangeError, "configured IANA time zone.*tzdata"):
            OData(profile)

    def test_odata_mapping_preserves_ids_decimals_and_explicit_cancellations(self):
        source = "00000000-0000-4000-8000-000000000042"
        for entity, address, item_collection in [
            ("Document_Продажа", "Адрес", "Товары"),
            ("Document_Sales", "DeliveryAddress", "Lines"),
        ]:
            xml = f"""<edmx:Edmx xmlns:edmx="urn:edmx" xmlns:d="urn:edm">
              <edmx:DataServices><d:Schema Namespace="StandardODATA"><d:EntityType Name="{entity}">
                <d:Property Name="Ref_Key" Type="Edm.Guid"/>
                <d:Property Name="{address}" Type="Edm.String"/>
                <d:Property Name="{item_collection}" Type="Collection(StandardODATA.Line)"/>
                <d:Property Name="Day" Type="Edm.DateTime"/>
                <d:Property Name="Deleted" Type="Edm.Boolean"/>
              </d:EntityType><d:ComplexType Name="Line">
                <d:Property Name="ID" Type="Edm.String"/>
                <d:Property Name="Name" Type="Edm.String"/>
                <d:Property Name="Qty" Type="Edm.Decimal"/>
              </d:ComplexType><d:EntityContainer><d:EntitySet Name="{entity}" EntityType="StandardODATA.{entity}"/>
              </d:EntityContainer></d:Schema></edmx:DataServices></edmx:Edmx>"""
            with patch.dict("os.environ", {"RB_ONEC_SOURCE_USER": "qa", "RB_ONEC_SOURCE_PASSWORD": "fixture"}):
                reader = OData({
                    "odata_url": "http://127.0.0.1/sales/odata/standard.odata", "entity": entity, "timezone": "Europe/Chisinau",
                    "mapping": {"fields": {"address": address, "delivery_date": "Day"}, "status": "ready_for_delivery",
                                "cancel_field": "Deleted", "items_path": item_collection, "item_unit": "m",
                                "item_fields": {"line_id": "ID", "name": "Name", "quantity": "Qty"}},
                })
            reader.endpoint.request = Mock(return_value=xml.encode())
            self.assertIn("Ref_Key", reader.metadata()[1])
            case = {"Ref_Key": source, address: "Synthetic 41", "Day": "2026-12-06T12:00:00",
                    item_collection: [{"ID": "0001", "Name": "Profil", "Qty": "1.25"}]}
            record = reader.shipment(case)
            self.assertEqual(record["source_record_id"], source)
            self.assertEqual(record["items"], [{"line_id": "0001", "name": "Profil", "quantity": "1.25", "unit": "m"}])
            self.assertEqual(reader.shipment({**case, "Deleted": True})["operation"], "cancel")

    def test_odata_validates_nested_fields_and_expansions_before_reading_documents(self):
        xml = b"""<edmx:Edmx xmlns:edmx="urn:edmx" xmlns:d="urn:edm"><edmx:DataServices>
          <d:Schema Namespace="StandardODATA" Alias="Local">
            <d:EntityType Name="Sales" BaseType="Local.Document">
              <d:Property Name="Address" Type="Edm.String"/>
              <d:Property Name="Lines" Type="Collection(Local.SalesLine)"/>
              <d:NavigationProperty Name="Receiver" Relationship="Local.SalesReceiver" FromRole="Begin" ToRole="End"/>
            </d:EntityType>
            <d:EntityType Name="Document"><d:Property Name="Ref_Key" Type="Edm.Guid"/></d:EntityType>
            <d:EntityType Name="Contact">
              <d:Property Name="Description" Type="Edm.String"/>
              <d:NavigationProperty Name="Manager" Relationship="Local.ContactManager" FromRole="Contact" ToRole="Manager"/>
            </d:EntityType>
            <d:ComplexType Name="SalesLine"><d:Property Name="Quantity" Type="Edm.Decimal"/></d:ComplexType>
            <d:Association Name="SalesReceiver">
              <d:End Role="Begin" Type="Local.Sales" Multiplicity="*"/>
              <d:End Role="End" Type="Local.Contact" Multiplicity="0..1"/>
            </d:Association>
            <d:Association Name="ContactManager">
              <d:End Role="Contact" Type="Local.Contact" Multiplicity="*"/>
              <d:End Role="Manager" Type="Local.Contact" Multiplicity="0..1"/>
            </d:Association>
            <d:EntityContainer><d:EntitySet Name="Document_Sales" EntityType="Local.Sales"/></d:EntityContainer>
          </d:Schema></edmx:DataServices></edmx:Edmx>"""
        mapping = {"status": "ready_for_delivery", "fields": {"address": "Address", "recipient.name": "Receiver.Description"},
                   "items_path": "Lines", "item_fields": {"quantity": "Quantity"}}
        config = {"odata_url": "http://127.0.0.1/odata/standard.odata", "entity": "Document_Sales",
                  "timezone": "Europe/Chisinau", "mapping": mapping, "expand": ["Receiver"]}
        cases = [
            ({**config, "mapping": {**mapping, "fields": {"recipient.name": "Receiver.Missing"}}}, "Receiver\\.Missing"),
            ({**config, "mapping": {**mapping, "item_fields": {"quantity": "Amount"}}}, "Lines\\.Amount"),
            ({**config, "mapping": {**mapping, "items_path": "Address"}}, "collection of rows.*Address"),
            ({**config, "mapping": {**mapping, "fields": {"weight_grams": "Lines.Quantity"}}}, "traverse a collection.*Lines"),
            ({**config, "expand": []}, "Configure OData expand.*Receiver"),
            ({**config, "expand": ["Address"]}, "expand path must use a relation.*Address"),
        ]
        with patch.dict("os.environ", {"RB_ONEC_SOURCE_USER": "qa", "RB_ONEC_SOURCE_PASSWORD": "fixture"}):
            source = OData(config)
            source.endpoint.request = Mock(side_effect=[xml, {"value": []}])
            fingerprint, fields = source.metadata()
            self.assertEqual(fields, {"Address": "Edm.String", "Lines": "Collection(Local.SalesLine)", "Receiver": ""})
            self.assertEqual(fingerprint, digest(xml + b"\n" + encoded({"mapping": mapping, "fields": fields,
                "entity": "Document_Sales", "cursor": None, "revision": None})))
            self.assertEqual(list(source.pages(None, None)), [[]])
            request_path = source.endpoint.request.call_args.args[0]
            self.assertEqual(parse_qs(urlsplit(request_path).query)["$expand"], ["Receiver"])
            nested = {**mapping, "fields": {"recipient.name": "Receiver.Manager.Description"}}
            source = OData({**config, "mapping": nested, "expand": ["Receiver/Manager"]})
            source.endpoint.request = Mock(side_effect=[xml, {"value": []}])
            source.metadata()
            self.assertEqual(list(source.pages(None, None)), [[]])
            request_path = source.endpoint.request.call_args.args[0]
            self.assertEqual(parse_qs(urlsplit(request_path).query)["$expand"], ["Receiver/Manager"])
            for options, message in cases:
                with self.subTest(message=message):
                    source = OData(options)
                    source.endpoint.request = Mock(return_value=xml)
                    with self.assertRaisesRegex(ExchangeError, message):
                        source.metadata()
                    source.endpoint.request.assert_called_once_with("$metadata", parse=False)

    def test_odata_maps_structured_address_and_measurements_without_rounding(self):
        with patch.dict("os.environ", {"RB_ONEC_SOURCE_USER": "qa", "RB_ONEC_SOURCE_PASSWORD": "fixture"}):
            reader = OData({
                "odata_url": "http://127.0.0.1/sales/odata/standard.odata", "entity": "Document_Sales",
                "timezone": "Europe/Chisinau",
                "mapping": {
                    "status": "ready_for_delivery",
                    "fields": {"address.locality": "City", "address.district": "Region", "address.street": "Street",
                               "address.house_number": "House", "delivery_date": "Day", "weight_grams": "GrossKg",
                               "dimensions_mm.length": "LengthCm", "dimensions_mm.width": "WidthCm",
                               "dimensions_mm.height": "HeightCm"},
                    "factors": {"weight_grams": 1000, **{f"dimensions_mm.{part}": 10 for part in ("length", "width", "height")}},
                    "items_path": "Lines", "item_unit": "buc",
                    "item_fields": {"line_id": "ID", "name": "Name", "quantity": "Qty", "package_count": "Boxes",
                                    "weight_grams": "LineKg", "dimensions_mm.length": "LengthMm",
                                    "dimensions_mm.width": "WidthMm", "dimensions_mm.height": "HeightMm"},
                    "item_factors": {"weight_grams": 1000},
                },
            })
        line = {"ID": "0007", "Name": "Profil", "Qty": Decimal("1.250"), "Boxes": 2,
                "LineKg": Decimal("0.765"), "LengthMm": 142, "WidthMm": 100, "HeightMm": 60}
        row = {"Ref_Key": "00000000-0000-4000-8000-000000000042", "City": "Stăuceni", "Region": "Chișinău",
               "Street": "str. Exemplu", "House": "23/1", "Day": "2026-12-07T12:00:00", "GrossKg": Decimal("1.250"),
               "LengthCm": Decimal("16.5"), "WidthCm": 11, "HeightCm": 10, "Lines": [line]}
        shipment = reader.shipment(row)
        self.assertEqual(shipment["address"], {"country_code": "MD", "locality": "Stăuceni", "district": "Chișinău",
            "street": "str. Exemplu", "house_number": "23/1", "raw_text": "str. Exemplu 23/1, Stăuceni, Chișinău"})
        self.assertEqual(shipment["weight_grams"], 1250)
        self.assertEqual(shipment["dimensions_mm"], {"length": 165, "width": 110, "height": 100})
        self.assertEqual(shipment["items"], [{"line_id": "0007", "name": "Profil", "quantity": "1.250", "unit": "buc",
            "package_count": 2, "weight_grams": 765, "dimensions_mm": {"length": 142, "width": 100, "height": 60}}])
        self.assertNotIn("dimensions_mm", reader.shipment({**row, "LengthCm": None, "WidthCm": None, "HeightCm": None}))
        with self.assertRaisesRegex(ExchangeError, "length, width and height"):
            reader.shipment({**row, "LengthCm": None})
        with self.assertRaisesRegex(ExchangeError, "package_count.*rounding"):
            reader.shipment({**row, "Lines": [{**line, "Boxes": Decimal("1.25")}]})
        with self.assertRaisesRegex(ExchangeError, "street and locality"):
            reader.shipment({**row, "Street": None})

    def test_odata_paging_follows_links_without_guessing_offsets_after_last_link(self):
        with patch.dict("os.environ", {"RB_ONEC_SOURCE_USER": "qa", "RB_ONEC_SOURCE_PASSWORD": "fixture"}):
            reader = OData({
                "odata_url": "http://127.0.0.1/sales/odata/standard.odata", "entity": "Document_Sales",
                "timezone": "Europe/Chisinau", "mapping": {"fields": {}},
            })
        page = [{} for _ in range(100)]
        linked = reader.endpoint.url("Document_Sales?cursor=last")
        reader.endpoint.request = Mock(side_effect=[
            {"value": [{"server_page_size": 1}], "odata.nextLink": linked}, {"value": page},
        ])
        self.assertEqual([len(rows) for rows in reader.pages("", "")], [1, 100])
        self.assertEqual(reader.endpoint.request.call_args_list[-1], call(linked, exact_decimals=True))
        self.assertEqual(reader.endpoint.request.call_count, 2)

        documents = [{"Ref_Key": f"00000000-0000-4000-8000-{number:012d}"} for number in range(1, 202)]
        reader.endpoint.request = Mock(side_effect=[{"value": documents[:100]}, {"value": documents[99:199]},
                                                    {"value": documents[198:]}])
        self.assertEqual([row for rows in reader.pages("", "") for row in rows], documents)
        self.assertEqual([parse_qs(urlsplit(args.args[0]).query).get("$skip") for args in reader.endpoint.request.call_args_list],
                         [None, ["99"], ["198"]])

    def test_offset_shift_keeps_cursor_and_restarts_without_losing_or_duplicating_a_document(self):
        config = {**CONFIG, "odata_url": "http://127.0.0.1/odata", "entity": "Document_Sales",
                  "timezone": "Europe/Chisinau", "cursor_field": "ChangedAt", "revision_field": "Revision",
                  "mapping": {"status": "ready_for_delivery", "fields": {"address": "Address", "delivery_date": "Day"}}}
        credentials = {"RB_ONEC_ROUTE_KEY": "fixture", "RB_ONEC_SOURCE_USER": "qa", "RB_ONEC_SOURCE_PASSWORD": "fixture"}
        documents = [{"Ref_Key": f"00000000-0000-4000-8000-{number:012d}", "Address": f"Test {number}",
                      "Day": "2026-12-08T12:00:00", "Revision": 1} for number in range(1, 102)]
        prior = "2026-12-06T09:00:00"
        with tempfile.TemporaryDirectory() as directory, patch.dict("os.environ", credentials):
            path = Path(directory) / "queue.sqlite3"
            with closing(sqlite3.connect(path)) as db:
                agent = Agent(config, db)
                with db:
                    agent.set("cursor", prior)
                    agent.set("cursor_fingerprint", SCHEMA)
                agent.source.endpoint.request = Mock(side_effect=[{"value": documents[:100]}, {"value": documents[100:]}])
                with self.assertRaisesRegex(ExchangeError, "records shifted during pagination"):
                    agent.scan(SCHEMA)
                self.assertEqual(agent.get("cursor"), prior)
                self.assertEqual(db.execute("select count(*) from observed").fetchone()[0], 100)
                self.assertEqual(db.execute("select count(*) from outbox").fetchone()[0], 3)
            with closing(sqlite3.connect(path)) as db:
                agent = Agent(config, db)
                agent.source.endpoint.request = Mock(side_effect=[{"value": documents[1:]}, {"value": documents[-1:]}])
                agent.scan(SCHEMA)
                self.assertGreater(agent.get("cursor"), prior)
                queued = [item["source_record_id"] for data, in db.execute("select data from outbox order by rowid")
                          for item in json.loads(data)["items"]]
                self.assertEqual(queued, [row["Ref_Key"] for row in documents])

    def test_cursor_advances_only_after_a_complete_scan_for_the_active_schema(self):
        with closing(sqlite3.connect(":memory:")) as db, patch.dict("os.environ", {"RB_ONEC_ROUTE_KEY": "fixture"}):
            agent = Agent(CONFIG, db)
            agent.source = SimpleNamespace(cursor_field="ChangedAt", timezone=dt.timezone.utc,
                                           pages=Mock(return_value=[]))
            with db:
                agent.set("cursor", "2026-12-06T09:00:00")
            agent.scan(SCHEMA)
            self.assertEqual(agent.source.pages.call_args.args[0], "1970-01-01T00:00:00")
            self.assertEqual(agent.get("cursor_fingerprint"), SCHEMA)
            cursor = agent.get("cursor")

            changed = "b" * 64
            agent.source.pages.side_effect = ExchangeError("reader temporarily unavailable")
            with self.assertRaisesRegex(ExchangeError, "temporarily unavailable"):
                agent.scan(changed)
            self.assertEqual(agent.source.pages.call_args.args[0], "1970-01-01T00:00:00")
            self.assertEqual(agent.get("cursor"), cursor)
            self.assertEqual(agent.get("cursor_fingerprint"), SCHEMA)

            agent.source.pages.side_effect = None
            agent.scan(changed)
            self.assertEqual(agent.source.pages.call_args.args[0], "1970-01-01T00:00:00")
            self.assertEqual(agent.get("cursor_fingerprint"), changed)
            cursor = agent.get("cursor")
            agent.scan(changed)
            resumed = dt.datetime.fromisoformat(cursor) - dt.timedelta(minutes=5)
            self.assertEqual(agent.source.pages.call_args.args[0], resumed.isoformat())

    def test_retry_after_restart_reuses_the_job_and_acknowledges_only_once_locally(self):
        with tempfile.TemporaryDirectory() as directory, patch.dict("os.environ", {"RB_ONEC_ROUTE_KEY": "fixture"}):
            db_path = Path(directory) / "queue.sqlite3"
            with closing(sqlite3.connect(db_path)) as db:
                first = Agent(CONFIG, db)
                first.bind_connection(PROFILE)
                with db:
                    first.enqueue([ITEM], SCHEMA)
                first.cloud.request = Mock(side_effect=[{"status_url": JOB}, {"state": "QUEUED"}])
                first.flush(SCHEMA)
                self.assertEqual(first.cloud.request.call_count, 2)
                first.consumer = Mock()
                first.cloud.request = Mock(side_effect=[FEED, ExchangeError("lost ACK", 502)])
                with self.assertRaisesRegex(ExchangeError, "lost ACK"):
                    first.receive()
                first.consumer.request.assert_called_once()
            with closing(sqlite3.connect(db_path)) as db:
                second = Agent(CONFIG, db)
                second.cloud.request = Mock(side_effect=[PROFILE, {"state": "DONE", "result": {"items": [RECEIPT]}}])
                second.status()
                second.flush(SCHEMA)
                self.assertEqual(second.cloud.request.call_args_list, [call("/v1/exchange/status"), call(JOB)])
                self.assertEqual(db.execute("select count(*) from outbox").fetchone()[0], 0)
                second.consumer = Mock()
                second.cloud.request = Mock(side_effect=[FEED, {"acknowledged": True}, EMPTY_FEED])
                second.receive()
                second.consumer.request.assert_not_called()
                self.assertIn(call(ACK, "PUT"), second.cloud.request.call_args_list)

    def test_queue_binding_survives_rotation_and_rejects_same_instance_in_another_tenant(self):
        with closing(sqlite3.connect(":memory:")) as db, patch.dict("os.environ", {"RB_ONEC_ROUTE_KEY": "fixture"}):
            first = Agent(CONFIG, db)
            first.bind_connection(PROFILE)
            with db:
                first.enqueue([ITEM], SCHEMA)
            with patch.dict("os.environ", {"RB_ONEC_ROUTE_KEY": "rotated-fixture"}):
                second = Agent(CONFIG, db)
            second.cloud.request = Mock(return_value=PROFILE)
            self.assertEqual(second.status(), SCHEMA)
            second.cloud.request.return_value = {**PROFILE, "id": PROJECTION["id"]}
            with self.assertRaisesRegex(ExchangeError, "different connection"):
                second.heartbeat(SCHEMA)
            with self.assertRaisesRegex(ExchangeError, "Verify the RouteBridge connection"):
                second.flush(SCHEMA)
            self.assertEqual(db.execute("select count(*) from outbox").fetchone()[0], 1)
            self.assertEqual(second.get("routebridge_connection_id"), CONNECTION)

    def test_legacy_local_queue_requires_explicit_binding_without_prior_job(self):
        with closing(sqlite3.connect(":memory:")) as db, patch.dict("os.environ", {"RB_ONEC_ROUTE_KEY": "fixture"}):
            old = Agent(CONFIG, db)
            with db:
                old.enqueue([ITEM], SCHEMA)
            old.cloud.request = Mock(return_value=PROFILE)
            with self.assertRaisesRegex(ExchangeError, "Set routebridge_connection_id"):
                old.status()
            old.cloud.request.assert_called_once_with("/v1/exchange/status")
            current = Agent({**CONFIG, "routebridge_connection_id": CONNECTION}, db)
            current.cloud.request = Mock(return_value=PROFILE)
            self.assertEqual(current.status(), SCHEMA)

    def test_incomplete_or_conflicting_receipt_keeps_the_original_batch(self):
        with closing(sqlite3.connect(":memory:")) as db, patch.dict("os.environ", {"RB_ONEC_ROUTE_KEY": "fixture"}):
            agent = Agent(CONFIG, db)
            agent.bind_connection(PROFILE)
            with db:
                agent.enqueue([ITEM], SCHEMA)
            agent.cloud.request = Mock(side_effect=[{"status_url": JOB}, {"state": "QUEUED"}])
            agent.flush(SCHEMA)
            original = db.execute("select * from outbox").fetchone()
            for items in (
                [], [{**RECEIPT, "result": "conflict"}], [{**RECEIPT, "source_record_id": "different"}],
                [{**RECEIPT, "result": "unchanged", "code": "STALE_SOURCE_REVISION"}],
            ):
                agent.cloud.request = Mock(return_value={"state": "DONE", "result": {"items": items}})
                with self.assertRaisesRegex(ExchangeError, "needs review"):
                    agent.flush(SCHEMA)
                agent.cloud.request.assert_called_once_with(JOB)
                self.assertEqual(db.execute("select * from outbox").fetchone(), original)

    def test_retries_an_unconfirmed_submission_with_its_original_schema_after_approval(self):
        with closing(sqlite3.connect(":memory:")) as db, patch.dict("os.environ", {"RB_ONEC_ROUTE_KEY": "fixture"}):
            original=Agent(CONFIG,db)
            original.bind_connection(PROFILE)
            with db:
                original.enqueue([ITEM],SCHEMA)
            original.cloud.request=Mock(side_effect=ExchangeError("The response was interrupted", 502))
            with self.assertRaises(ExchangeError):
                original.flush(SCHEMA)
            queued=db.execute("select * from outbox").fetchone()
            self.assertIsNone(queued[2])
            old_request=original.cloud.request.call_args

            updated=Agent(CONFIG,db)
            changed="b"*64
            updated.bind_connection({**PROFILE,"source_schema_hash":changed})
            updated.cloud.request=Mock(side_effect=ExchangeError("Exchange HTTP 409",409))
            with self.assertRaisesRegex(ExchangeError,"previous schema"):
                updated.flush(changed)
            self.assertEqual(updated.cloud.request.call_args,old_request)
            self.assertEqual(db.execute("select * from outbox").fetchone(),queued)

            updated.cloud.request=Mock(side_effect=[{"status_url":JOB},{"state":"DONE","result":{"items":[RECEIPT]}}])
            updated.flush(changed)
            self.assertEqual(updated.cloud.request.call_args_list,[old_request,call(JOB)])
            self.assertEqual(db.execute("select count(*) from outbox").fetchone()[0],0)

    def test_cycle_drains_approved_queue_and_projections_during_a_metadata_outage(self):
        with closing(sqlite3.connect(":memory:")) as db, patch.dict("os.environ", {"RB_ONEC_ROUTE_KEY": "fixture"}):
            agent = Agent(CONFIG, db)
            agent.bind_connection(PROFILE)
            with db:
                agent.enqueue([ITEM], SCHEMA)
            agent.source = Mock()
            agent.source.metadata.side_effect = ExchangeError("metadata temporarily unavailable")
            agent.consumer = Mock()
            agent.cloud.request = Mock(side_effect=[PROFILE, {"status_url": JOB},
                                      {"state": "DONE", "result": {"items": [RECEIPT]}}, FEED,
                                      {"acknowledged": True}, EMPTY_FEED])
            with self.assertRaisesRegex(ExchangeError, "metadata temporarily unavailable"):
                cycle(agent, SimpleNamespace(ingest=None, full=False))
            agent.source.pages.assert_not_called()
            self.assertEqual(db.execute("select count(*) from outbox").fetchone()[0], 0)
            self.assertEqual(agent.cloud.request.call_args_list[1].args[:2], ("/v1/import-batches", "POST"))
            agent.consumer.request.assert_called_once()
            self.assertIn(call(ACK, "PUT"), agent.cloud.request.call_args_list)

    def test_consumer_waits_for_application_before_acknowledging(self):
        received = []
        next_projection = {**PROJECTION, "id": "00000000-0000-4000-8000-000000000004", "revision": 2,
                           "payload": {"state": "loaded"}}
        other_projection = {**PROJECTION, "id": "00000000-0000-4000-8000-000000000005", "external_id": "order-b"}
        next_ack = f"/v1/exchange/projections/{next_projection['id']}/ack"
        other_ack = f"/v1/exchange/projections/{other_projection['id']}/ack"

        class Consumer(BaseHTTPRequestHandler):
            def do_POST(self):
                self.rfile.read(int(self.headers["Content-Length"]))
                received.append(self.headers["Idempotency-Key"])
                self.send_response(202 if len(received) == 1 else 204)
                if len(received) == 1:
                    self.send_header("Retry-After", "17")
                self.end_headers()

            def log_message(self, *args):
                pass

        with (
            HTTPServer(("127.0.0.1", 0), Consumer) as server,
            closing(sqlite3.connect(":memory:")) as db,
            patch.dict("os.environ", {"RB_ONEC_ROUTE_KEY": "fixture"}),
        ):
            thread = threading.Thread(target=server.serve_forever, daemon=True)
            thread.start()
            try:
                agent = Agent(CONFIG, db)
                agent.bind_connection(PROFILE)
                agent.consumer = Endpoint(f"http://127.0.0.1:{server.server_port}/projection", "Bearer fixture", local=True)
                agent.cloud.request = Mock(side_effect=[{**FEED, "items": [PROJECTION, other_projection]},
                    {"acknowledged": True}, FEED, {"acknowledged": True},
                    {**FEED, "items": [next_projection]}, {"acknowledged": True}, EMPTY_FEED])
                with self.assertRaisesRegex(ExchangeError, "has not confirmed application") as deferred:
                    agent.receive()
                self.assertEqual(deferred.exception.retry_after, 17)
                self.assertEqual(agent.cloud.request.call_args_list, [call("/v1/exchange/projections"), call(other_ack, "PUT")])
                self.assertEqual(db.execute("select id from inbound").fetchall(), [(other_projection["id"],)])
                agent.receive()
                self.assertEqual(received, [PROJECTION["id"], other_projection["id"], PROJECTION["id"], next_projection["id"]])
                self.assertEqual([args for args in agent.cloud.request.call_args_list if len(args.args) == 2],
                                 [call(other_ack, "PUT"), call(ACK, "PUT"), call(next_ack, "PUT")])
            finally:
                server.shutdown()
                thread.join()

    def test_deferred_orders_leave_room_for_other_pages_and_retry_the_same_identity(self):
        other = {**PROJECTION, "id": "00000000-0000-4000-8000-000000000004", "external_id": "order-b"}
        independent = {**PROJECTION, "id": "00000000-0000-4000-8000-000000000005", "external_id": "order-c"}
        next_revision = {**PROJECTION, "id": "00000000-0000-4000-8000-000000000006", "revision": 2}
        received = []
        response_statuses = iter((202, 422, 204, 204, 204))

        class Consumer(BaseHTTPRequestHandler):
            def do_POST(self):
                data = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
                received.append((data["id"], data["revision"], self.headers["Idempotency-Key"]))
                status = next(response_statuses)
                self.send_response(status)
                if status == 202:
                    self.send_header("Retry-After", "17")
                self.end_headers()

            def log_message(self, *args):
                pass

        with (
            HTTPServer(("127.0.0.1", 0), Consumer) as server,
            closing(sqlite3.connect(":memory:")) as db,
            patch.dict("os.environ", {"RB_ONEC_ROUTE_KEY": "fixture"}),
        ):
            thread = threading.Thread(target=server.serve_forever, daemon=True)
            thread.start()
            try:
                agent = Agent(CONFIG, db)
                agent.bind_connection(PROFILE)
                agent.consumer = Endpoint(f"http://127.0.0.1:{server.server_port}/projection", "Bearer fixture", local=True)
                feed = {"protocol": "1", "deferred_retry": True}
                agent.cloud.request = Mock(side_effect=[{**feed, "items": [PROJECTION, other]},
                    {"deferred": True}, {"deferred": True}, {**feed, "items": [independent]},
                    {"acknowledged": True}, {**feed, "items": []}, {**feed, "items": [PROJECTION]},
                    {"acknowledged": True}, {**feed, "items": [next_revision]},
                    {"acknowledged": True}, {**feed, "items": []}])
                with patch("sys.stderr", new_callable=StringIO) as log:
                    agent.receive()
                self.assertEqual(log.getvalue().splitlines(), [
                    f"Projection {PROJECTION['id']} deferred for 17 seconds after HTTP 202",
                    f"Projection {other['id']} deferred for 300 seconds after HTTP 422",
                ])
                path = "/v1/exchange/projections"
                self.assertEqual(agent.cloud.request.call_args_list, [
                    call(path), call(f"{path}/{PROJECTION['id']}/defer", "PUT", {"retry_after_seconds": 17}),
                    call(f"{path}/{other['id']}/defer", "PUT", {"retry_after_seconds": 300}),
                    call(path), call(f"{path}/{independent['id']}/ack", "PUT"), call(path),
                ])
                self.assertEqual(db.execute("select id from inbound").fetchall(), [(independent["id"],)])
                agent.receive()
                self.assertEqual(received, [(row["id"], row["revision"], row["id"])
                                           for row in (PROJECTION, other, independent, PROJECTION, next_revision)])
                self.assertEqual({row[0] for row in db.execute("select id from inbound")},
                                 {row["id"] for row in (independent, PROJECTION, next_revision)})
            finally:
                server.shutdown()
                thread.join()

    def test_second_worker_cannot_open_the_same_queue(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "queue.sqlite3"
            with locked_queue(path):
                with self.assertRaisesRegex(ExchangeError, "Another agent is using this queue"):
                    with locked_queue(path):
                        self.fail("the second worker acquired the same queue")
            with locked_queue(path) as db:
                self.assertEqual(db.execute("select 1").fetchone(), (1,))

    def test_queue_lock_reports_contention_without_sqlite_error_metadata(self):
        lock = Mock()
        legacy_sqlite = SimpleNamespace(connect=Mock(return_value=lock), OperationalError=sqlite3.OperationalError)

        with patch("integrations.onec.agent.sqlite3", legacy_sqlite):
            lock.execute.side_effect = sqlite3.OperationalError("database is locked")
            with self.assertRaisesRegex(ExchangeError, "Another agent is using this queue"):
                with locked_queue(Path("queue.sqlite3")):
                    self.fail("the second worker acquired the same queue")

            lock.execute.side_effect = sqlite3.OperationalError("disk I/O error")
            with self.assertRaisesRegex(sqlite3.OperationalError, "disk I/O error"):
                with locked_queue(Path("queue.sqlite3")):
                    self.fail("the failed lock allowed the worker to open the queue")

    def test_online_backup_preserves_committed_queue_state_under_the_worker_lock(self):
        with tempfile.TemporaryDirectory() as directory, patch.dict("os.environ", {"RB_ONEC_ROUTE_KEY": "fixture"}):
            source = Path(directory) / "source queue.sqlite3"
            snapshot = Path(directory) / "backup.sqlite3"
            with locked_queue(source) as db:
                db.execute("pragma journal_mode=wal")
                agent = Agent(CONFIG, db)
                agent.bind_connection(PROFILE)
                with db:
                    agent.enqueue([ITEM], SCHEMA)
                    agent.set("cursor", "2026-12-06T09:00:00")
                    db.execute("update outbox set job=?", (JOB,))
                    db.execute("insert into inbound values(?,?)", (PROJECTION["id"], "2026-12-06T09:00:00+00:00"))
                db.execute("delete from outbox")
                agent.set("cursor", "2026-12-06T10:00:00")
                backup_queue(source, snapshot)
                self.assertTrue(db.in_transaction)
                db.rollback()
            with locked_queue(snapshot) as restored:
                resumed = Agent(CONFIG, restored)
                self.assertEqual(resumed.get("cursor"), "2026-12-06T09:00:00")
                self.assertEqual(resumed.get("routebridge_connection_id"), CONNECTION)
                self.assertEqual(restored.execute("select job from outbox").fetchall(), [(JOB,)])
                self.assertEqual(restored.execute("select id from inbound").fetchall(), [(PROJECTION["id"],)])
            self.assertEqual(sorted(item.name for item in Path(directory).iterdir() if item.name.startswith(".routebridge")), [])

    def test_backup_refuses_an_existing_destination_and_an_uninitialized_queue(self):
        with tempfile.TemporaryDirectory() as directory, patch.dict("os.environ", {"RB_ONEC_ROUTE_KEY": "fixture"}):
            source = Path(directory) / "queue.sqlite3"
            destination = Path(directory) / "existing.sqlite3"
            with locked_queue(source) as db:
                Agent(CONFIG, db)
            destination.write_bytes(b"original")
            with self.assertRaisesRegex(ExchangeError, "destination already exists"):
                backup_queue(source, destination)
            self.assertEqual(destination.read_bytes(), b"original")
            empty = Path(directory) / "empty.sqlite3"
            unused = Path(directory) / "unused.sqlite3"
            with closing(sqlite3.connect(empty)):
                pass
            with self.assertRaisesRegex(ExchangeError, "not an initialized RouteBridge queue"):
                backup_queue(empty, unused)
            self.assertFalse(unused.exists())

    def test_legacy_queue_upgrade_and_future_version_refusal_preserve_inbound_and_outbound_state(self):
        with closing(sqlite3.connect(":memory:")) as db, patch.dict("os.environ", {"RB_ONEC_ROUTE_KEY": "fixture"}):
            original = Agent(CONFIG, db)
            original.bind_connection(PROFILE)
            with db:
                original.enqueue([ITEM], SCHEMA)
                db.execute("insert into inbound values(?,?)", (PROJECTION["id"], "2026-12-06T09:00:00+00:00"))
                db.execute("pragma user_version=0")
            before = {table: db.execute(f"select * from {table}").fetchall() for table in ("meta", "outbox", "inbound")}
            Agent(CONFIG, db)
            self.assertEqual(db.execute("pragma user_version").fetchone()[0], 1)
            db.execute("pragma user_version=2")
            with self.assertRaisesRegex(ExchangeError, "requires a compatible RouteBridge agent"):
                Agent(CONFIG, db)
            self.assertEqual(db.execute("pragma user_version").fetchone()[0], 2)
            self.assertEqual({table: db.execute(f"select * from {table}").fetchall() for table in before}, before)

    def test_odata_paging_stays_inside_the_configured_origin_and_path(self):
        endpoint = Endpoint("https://onec.example/tenant/odata", "Basic fixture")
        self.assertEqual(endpoint.url("Document_X"), "https://onec.example/tenant/odata/Document_X")
        for target in ("//another.example/tenant/odata/Document_X", "/outside/Document_X", "%2e%2e/Document_X"):
            with self.assertRaises(ExchangeError):
                endpoint.url(target)
