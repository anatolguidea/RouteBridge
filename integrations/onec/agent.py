"""Outbound exchange between a configured 1C HTTP interface and RouteBridge."""

import argparse
import base64
import datetime as dt
import hashlib
import http.client
import json
import os
import re
import sqlite3
import ssl
import sys
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
import xml.etree.ElementTree as XML
from decimal import Decimal, Inexact, localcontext
from contextlib import closing, contextmanager
from pathlib import Path
from zoneinfo import ZoneInfo, ZoneInfoNotFoundError

VERSION = "1.2.6"
QUEUE_FORMAT_VERSION = 1
LIMIT = 8 * 1024 * 1024
ODATA_PAGE_SIZE = 100
# Allow for the overlapping row on each offset page without reducing the scan limit.
ODATA_PAGE_LIMIT = 506
IDENTIFIER = re.compile(r"^[^\W\d]\w{0,127}$", re.UNICODE)
HASH = re.compile(r"^[a-f0-9]{64}$")
IMPORT_STATUS = re.compile(r"/v1/import-batches/([0-9a-f-]{36})")
APPLIED_HTTP_STATUSES = {200, 201, 204}
PROJECTION_RETRY_DELAY = {202: 60, 409: 300, 422: 300}
PROJECTION_PAGES_PER_CYCLE = 5
UTC = dt.timezone.utc
ADDRESS_PARTS = {"raw_text", "country_code", "locality", "district", "street", "house_number",
                 "building", "entrance", "floor", "apartment"}
DIMENSIONS = ("length", "width", "height")
SHIPMENT_LIMITS = {"weight_grams": 2_000_000_000, "volume_cm3": 2_000_000_000,
                   "service_seconds": 14_400, "cod_minor": 100_000_000_000}
LINE_LIMITS = {"weight_grams": 2_000_000_000, "volume_cm3": 2_000_000_000, "package_count": 1_000_000}


class ExchangeError(Exception):
    def __init__(self, message, status=None, retry_after=0):
        super().__init__(message)
        self.status = status
        self.retry_after = retry_after


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        raise ExchangeError("Unexpected HTTP redirect", code)


def encoded(value):
    return json.dumps(value, ensure_ascii=False, separators=(",", ":"), sort_keys=True).encode()


def digest(value):
    return hashlib.sha256(value).hexdigest()


def required_env(name):
    value = os.environ.get(name, "")
    if not value:
        raise ExchangeError(f"Missing environment variable {name}")
    return value


def retry_after(headers):
    value = headers.get("Retry-After", "").strip().lstrip("0")
    if not value.isascii() or not value.isdecimal():
        return 0
    return 3600 if len(value) > 4 else min(3600, int(value))


class Endpoint:
    def __init__(self, base, authorization, local=False):
        url = urllib.parse.urlsplit(base)
        loopback = url.hostname in {"localhost", "127.0.0.1", "::1"}
        if not url.hostname or url.username or url.password or url.query or url.fragment or (
            url.scheme != "https" and not (local and loopback and url.scheme == "http")
        ):
            raise ExchangeError("Configure HTTPS or a loopback address for the local source")
        self.base = base.rstrip("/") + "/"
        self.origin = (url.scheme, url.hostname, url.port)
        self.prefix = url.path.rstrip("/") + "/"
        self.authorization = authorization
        self.opener = urllib.request.build_opener(
            urllib.request.ProxyHandler({}), NoRedirect(),
            urllib.request.HTTPSHandler(context=ssl.create_default_context()),
        )

    def url(self, relative):
        target = urllib.parse.urljoin(self.base, relative)
        parts = urllib.parse.urlsplit(target)
        path = urllib.parse.unquote(parts.path)
        if (parts.scheme, parts.hostname, parts.port) != self.origin or not path.startswith(self.prefix):
            raise ExchangeError("Pagination URL left the configured service")
        if parts.username or parts.password or parts.fragment or any(
            segment in {".", ".."} for segment in path.split("/")
        ):
            raise ExchangeError("Invalid endpoint URL")
        return target

    def request(self, path, method="GET", body=None, headers=None, parse=True, *, exact_decimals=False,
                accepted_statuses=None):
        request_headers = {
            "Authorization": self.authorization,
            "Accept": "application/json" if parse else "application/xml",
            **(headers or {}),
        }
        if body is not None:
            request_headers["Content-Type"] = "application/json"
        request = urllib.request.Request(self.url(path), data=encoded(body) if body is not None else None,
                                         method=method, headers=request_headers)
        try:
            with self.opener.open(request, timeout=30) as response:
                if accepted_statuses is not None:
                    if response.status not in accepted_statuses:
                        raise ExchangeError("The consumer has not confirmed application of the projection",
                                            response.status, retry_after(response.headers))
                    return
                data = response.read(LIMIT + 1)
        except urllib.error.HTTPError as error:
            raise ExchangeError(f"Exchange HTTP {error.code}", error.code, retry_after(error.headers)) from None
        except (urllib.error.URLError, TimeoutError, ConnectionError, http.client.HTTPException, ssl.SSLError):
            raise ExchangeError("Exchange endpoint temporarily unreachable") from None
        if len(data) > LIMIT:
            raise ExchangeError("Exchange HTTP response exceeds limit")
        if not parse:
            return data
        try:
            return json.loads(data, parse_float=Decimal if exact_decimals else None) if data else None
        except (json.JSONDecodeError, UnicodeDecodeError):
            raise ExchangeError("Invalid exchange response") from None


def object_response(value):
    if not isinstance(value, dict):
        raise ExchangeError("Invalid exchange response")
    return value


def remote_id(value):
    try:
        return str(uuid.UUID(value))
    except (TypeError, ValueError, AttributeError):
        raise ExchangeError("Invalid exchange identifier") from None


def import_status(value):
    match = IMPORT_STATUS.fullmatch(value) if isinstance(value, str) else None
    if not match:
        raise ExchangeError("Invalid import status URL")
    return "/v1/import-batches/" + remote_id(match[1])


@contextmanager
def locked_queue(path):
    # A separate SQLite file holds the process lock while the queue commits its own short transactions.
    path = path.resolve()
    with closing(sqlite3.connect(str(path) + ".lock", timeout=0)) as lock:
        try:
            lock.execute("BEGIN EXCLUSIVE")
        except sqlite3.OperationalError as error:
            error_name = getattr(error, "sqlite_errorname", None)
            # Python 3.10 exposes the SQLite message without an error name.
            if error_name in ("SQLITE_BUSY", "SQLITE_LOCKED") or str(error) == "database is locked":
                raise ExchangeError("Another agent is using this queue") from None
            raise
        with closing(sqlite3.connect(path)) as db:
            yield db


def backup_queue(source, destination):
    source_uri = source.resolve().as_uri() + "?mode=ro"
    try:
        with tempfile.TemporaryDirectory(prefix=".routebridge-queue-", dir=destination.parent) as working:
            copy = Path(working) / "queue.sqlite3"
            with closing(sqlite3.connect(source_uri, uri=True)) as current, closing(sqlite3.connect(copy)) as snapshot:
                current.execute("BEGIN")
                tables = {name for name, in current.execute("select name from sqlite_master where type='table'")}
                if not {"meta", "observed", "outbox", "inbound"} <= tables:
                    raise ExchangeError("The source file is not an initialized RouteBridge queue")
                current.backup(snapshot)
                if snapshot.execute("pragma quick_check").fetchall() != [("ok",)]:
                    raise ExchangeError("The queue snapshot did not pass the SQLite integrity check")
            with copy.open("r+b") as contents:
                os.fsync(contents.fileno())
            if os.name == "nt":
                os.rename(copy, destination)
            else:
                os.link(copy, destination)
                directory = os.open(destination.parent, os.O_RDONLY | os.O_DIRECTORY)
                try:
                    os.fsync(directory)
                finally:
                    os.close(directory)
    except FileExistsError:
        raise ExchangeError("The backup destination already exists") from None
    except (OSError, sqlite3.Error):
        raise ExchangeError("Unable to create the SQLite queue backup") from None


def properties(row, path):
    value = row
    for name in path.split("."):
        if not isinstance(value, dict):
            return None
        value = value.get(name)
    return value


def valid_identifier(value):
    if not isinstance(value, str) or not IDENTIFIER.fullmatch(value):
        raise ExchangeError("Invalid OData identifier in the source profile")
    return value


def measurement(value, factor, field, maximum, minimum=0):
    try:
        with localcontext() as context:
            context.traps[Inexact] = True
            converted = Decimal(str(value)) * Decimal(str(factor))
        if converted.is_finite() and minimum <= converted <= maximum and converted == converted.to_integral_value():
            return int(converted)
    except (ValueError, ArithmeticError):
        pass
    raise ExchangeError(f"Mapped 1C field {field} is outside the integer range or requires rounding")


def dimensions(row, fields, factors):
    values = {}
    for field in DIMENSIONS:
        key = f"dimensions_mm.{field}"
        if key in fields:
            value = properties(row, fields[key])
            if value is not None:
                values[field] = measurement(value, factors.get(key, 1), key, 30_000, minimum=1)
    if values and len(values) != len(DIMENSIONS):
        raise ExchangeError("Mapped 1C dimensions need length, width and height together")
    return values


class ODataMetadata:
    def __init__(self, tree, entity):
        self.definitions = {}
        self.aliases = {}
        roots = []
        for schema in (tag for tag in tree.iter() if tag.tag.endswith("}Schema")):
            namespace = schema.get("Namespace", "")
            if schema.get("Alias"):
                self.aliases[schema.get("Alias")] = namespace
            for member in schema:
                kind = member.tag.rsplit("}", 1)[-1]
                if kind in {"EntityType", "ComplexType", "Association"} and member.get("Name"):
                    self.definitions[self.qualify(member.get("Name"), namespace)] = (namespace, member)
                if kind == "EntityContainer":
                    for entry in member:
                        if entry.tag.endswith("}EntitySet") and entry.get("Name") == entity:
                            roots.append((entry.get("EntityType", ""), namespace))
        if len(roots) != 1:
            raise ExchangeError("Configured OData entity is missing or ambiguous in metadata")
        self.root = self.qualify(*roots[0])
        if self.root not in self.definitions:
            raise ExchangeError("Configured OData type is absent from metadata")

    def qualify(self, name, namespace):
        prefix, separator, local = name.rpartition(".")
        prefix = namespace if not separator or prefix == "Self" else self.aliases.get(prefix, prefix)
        return f"{prefix}.{local}" if prefix else local

    def attribute(self, type_name, name, path):
        seen = set()
        while type_name in self.definitions and type_name not in seen:
            seen.add(type_name)
            namespace, definition = self.definitions[type_name]
            for field in definition:
                if field.get("Name") != name:
                    continue
                if field.tag.endswith("}Property"):
                    target = field.get("Type", "")
                    collection = target.startswith("Collection(") and target.endswith(")")
                    return self.qualify(target[11:-1] if collection else target, namespace), collection, False
                if field.tag.endswith("}NavigationProperty"):
                    association = self.definitions.get(self.qualify(field.get("Relationship", ""), namespace))
                    if association:
                        target_namespace, relation = association
                        for end in relation:
                            if end.tag.endswith("}End") and end.get("Role") == field.get("ToRole"):
                                return (self.qualify(end.get("Type", ""), target_namespace),
                                        end.get("Multiplicity") == "*", True)
                    raise ExchangeError(f"OData relation cannot be resolved in metadata: {path}")
            type_name = self.qualify(definition.get("BaseType", ""), namespace)
        raise ExchangeError(f"Configured OData path is absent from metadata: {path}")

    def resolve(self, type_name, path, *, prefix=(), expanded=(), expand_only=False):
        parts = path.split(".")
        scoped = prefix
        for index, part in enumerate(parts):
            scoped += (part,)
            label = ".".join(scoped)
            type_name, collection, relation = self.attribute(type_name, part, label)
            if expand_only:
                if not relation:
                    raise ExchangeError(f"OData expand path must use a relation: {label}")
            elif relation and not any(entry[:len(scoped)] == scoped for entry in expanded):
                raise ExchangeError(f"Configure OData expand for the mapped relation: {label}")
            if not expand_only and collection and index < len(parts) - 1:
                raise ExchangeError(f"OData mapping cannot traverse a collection here: {label}")
        return type_name, collection

    def verify_values(self, type_name, paths, *, prefix=(), expanded=()):
        for path in sorted(set(paths)):
            target, collection = self.resolve(type_name, path, prefix=prefix, expanded=expanded)
            if collection or target in self.definitions:
                raise ExchangeError(f"OData mapping requires a field value: {'.'.join((*prefix, path))}")


class OData:
    def __init__(self, config):
        password = required_env("RB_ONEC_SOURCE_PASSWORD")
        username = required_env("RB_ONEC_SOURCE_USER")
        auth = "Basic " + base64.b64encode(f"{username}:{password}".encode()).decode()
        self.endpoint = Endpoint(config["odata_url"], auth, local=True)
        self.entity = valid_identifier(config["entity"])
        self.profile = config["mapping"]
        self.fields = self.profile.get("fields", {})
        self.item_fields = self.profile.get("item_fields", {})
        self.factors = self.profile.get("factors", {})
        self.item_factors = self.profile.get("item_factors", {})
        if "address" in self.fields and "address.raw_text" in self.fields:
            raise ExchangeError("Map the display address through address or address.raw_text")
        for fields in (self.fields, self.item_fields):
            names = {field.removeprefix("dimensions_mm.") for field in fields if field.startswith("dimensions_mm.")}
            if names and names != set(DIMENSIONS):
                raise ExchangeError("Configure all three dimensions in the 1C mapping")
        self.cursor_field = valid_identifier(config["cursor_field"]) if config.get("cursor_field") else None
        self.revision_field = config.get("revision_field")
        self.expansions = [tuple(valid_identifier(part) for part in (field.split("/") if isinstance(field, str) else (field,)))
                           for field in config.get("expand", [])]
        zone = config.get("timezone")
        if not isinstance(zone, str) or not zone:
            raise ExchangeError("Configure an IANA time zone in the 1C profile, for example Europe/Chisinau")
        try:
            self.timezone = ZoneInfo(zone)
        except (ValueError, ZoneInfoNotFoundError):
            raise ExchangeError("Check the configured IANA time zone and install tzdata if the system has no IANA data") from None

    def metadata(self):
        data = self.endpoint.request("$metadata", parse=False)
        upper = data.upper()
        if b"<!DOCTYPE" in upper or b"<!ENTITY" in upper or b"\0" in data:
            raise ExchangeError("Unsupported OData metadata encoding or declaration")
        try:
            tree = XML.fromstring(data)
        except XML.ParseError:
            raise ExchangeError("Invalid OData metadata") from None
        metadata = ODataMetadata(tree, self.entity)
        entity = metadata.definitions[metadata.root][1]
        fields = {tag.attrib["Name"]: tag.attrib.get("Type", "") for tag in entity if "Name" in tag.attrib}
        for expansion in self.expansions:
            metadata.resolve(metadata.root, ".".join(expansion), expand_only=True)
        required = (self.profile.get("cancel_field"), self.profile.get("delivery_key_field"), self.cursor_field, self.revision_field)
        metadata.verify_values(metadata.root, {"Ref_Key", *self.fields.values(), *filter(None, required)}, expanded=self.expansions)
        items_path = self.profile.get("items_path")
        if items_path:
            item_type, collection = metadata.resolve(metadata.root, items_path, expanded=self.expansions)
            if not collection or (self.item_fields and item_type not in metadata.definitions):
                raise ExchangeError(f"OData items path must use a collection of rows: {items_path}")
            metadata.verify_values(item_type, self.item_fields.values(), prefix=tuple(items_path.split(".")), expanded=self.expansions)
        return digest(data + b"\n" + encoded({"mapping": self.profile, "fields": fields, "entity": self.entity,
                                                  "cursor": self.cursor_field, "revision": self.revision_field})), fields

    def pages(self, from_time, until):
        params = {"$format": "json", "$orderby": "Ref_Key", "$top": str(ODATA_PAGE_SIZE)}
        if self.expansions:
            params["$expand"] = ",".join("/".join(expansion) for expansion in self.expansions)
        if self.cursor_field:
            params["$filter"] = (f"{self.cursor_field} ge datetime'{from_time}' and "
                                 f"{self.cursor_field} lt datetime'{until}'")
        base = urllib.parse.quote(self.entity) + "?" + urllib.parse.urlencode(params)
        path = base
        seen = set()
        following_links = False
        offset = 0
        anchor = None
        for _ in range(ODATA_PAGE_LIMIT):
            target = self.endpoint.url(path)
            if target in seen:
                raise ExchangeError("OData pagination repeated a page")
            seen.add(target)
            result = self.endpoint.request(path, exact_decimals=True)
            if not isinstance(result, dict) or not isinstance(result.get("value"), list):
                raise ExchangeError("Invalid 1C OData 3 JSON page")
            records = result["value"]
            full_page = len(records) == ODATA_PAGE_SIZE
            if anchor is not None:
                if not records or remote_id(object_response(records[0]).get("Ref_Key")) != anchor:
                    raise ExchangeError("OData records shifted during pagination. The scan will restart from the saved cursor")
                records = records[1:]
            next_page = result.get("odata.nextLink")
            if next_page is None:
                next_page = result.get("@odata.nextLink")
            if next_page is not None and not isinstance(next_page, str):
                raise ExchangeError("Invalid 1C OData continuation link")
            yield records
            if next_page:
                following_links = True
                anchor = None
                path = urllib.parse.urljoin(target, next_page)
            elif not following_links and full_page:
                anchor = remote_id(object_response(records[-1]).get("Ref_Key"))
                offset += len(records)
                path = base + "&%24skip=" + str(offset - 1)
            else:
                return
        raise ExchangeError("OData scan exceeded the page limit")

    def shipment(self, row):
        key = str(uuid.UUID(row["Ref_Key"]))
        field = self.profile.get("cancel_field")
        cancelled = field and properties(row, field) in self.profile.get("cancel_values", [True])
        delivery_key_path = self.profile.get("delivery_key_field")
        delivery_key = str(properties(row, delivery_key_path)) if delivery_key_path else "main"
        values = {"source_record_id": key, "delivery_key": delivery_key,
                  "operation": "cancel" if cancelled else "upsert"}
        if cancelled:
            return values
        for target, source in self.fields.items():
            if target.startswith("dimensions_mm."):
                continue
            value = properties(row, source)
            if value is None:
                continue
            if target == "address":
                values.setdefault("address", {})["raw_text"] = str(value)
            elif target.startswith("address."):
                part = target.split(".", 1)[1]
                if part not in ADDRESS_PARTS:
                    raise ExchangeError("Unknown address field in OData mapping")
                values.setdefault("address", {})[part] = str(value).strip().upper() if part == "country_code" else str(value)
            elif target == "delivery_date":
                values[target] = str(value)[:10]
            elif target in SHIPMENT_LIMITS:
                converted = measurement(value, self.factors.get(target, 1), target, SHIPMENT_LIMITS[target])
                if target == "cod_minor":
                    values["cod"] = {"amount_minor": converted, "currency": self.profile.get("currency", "MDL")}
                else:
                    values[target] = converted
            elif target.startswith("recipient."):
                field = target.split(".", 1)[1]
                if field not in {"name", "phone", "company", "role", "instructions"}:
                    raise ExchangeError("Unknown recipient field in OData mapping")
                values.setdefault("recipient", {})[field] = str(value)
            elif target in {"order_number", "phone", "contact_name", "instructions", "package_category"}:
                values[target] = str(value)
            else:
                raise ExchangeError("Unknown canonical field in OData mapping")
        address = values.setdefault("address", {})
        address.setdefault("country_code", "MD")
        if not address.get("raw_text", "").strip():
            if not address.get("street", "").strip() or not address.get("locality", "").strip():
                raise ExchangeError("Map a display address or provide both the 1C street and locality")
            street = " ".join(filter(None, (address["street"].strip(), address.get("house_number", "").strip())))
            address["raw_text"] = ", ".join(filter(None, (street, address["locality"].strip(), address.get("district", "").strip())))
        size = dimensions(row, self.fields, self.factors)
        if size:
            values["dimensions_mm"] = size
        if self.profile.get("items_path"):
            lines = properties(row, self.profile["items_path"])
            if not isinstance(lines, list):
                raise ExchangeError("Configured OData item collection is absent")
            values["items"] = []
            for line in lines:
                normalized = {}
                for field, source in self.item_fields.items():
                    if field.startswith("dimensions_mm."):
                        continue
                    value = properties(line, source)
                    if value is not None:
                        normalized[field] = (measurement(value, self.item_factors.get(field, 1), field, LINE_LIMITS[field])
                                             if field in LINE_LIMITS else str(value))
                size = dimensions(line, self.item_fields, self.item_factors)
                if size:
                    normalized["dimensions_mm"] = size
                normalized.setdefault("unit", self.profile.get("item_unit", ""))
                values["items"].append(normalized)
        values.update(mode="full_snapshot", source_status=self.profile["status"],
                      timezone=self.timezone.key)
        return values


class Agent:
    def __init__(self, config, db):
        queue_format = db.execute("pragma user_version").fetchone()[0]
        if queue_format not in (0, QUEUE_FORMAT_VERSION):
            raise ExchangeError("This queue format requires a compatible RouteBridge agent")
        self.db = db
        self.config = config
        self.source = OData(config) if config.get("odata_url") else None
        key = required_env("RB_ONEC_ROUTE_KEY")
        self.cloud = Endpoint(config["routebridge_url"], "Bearer " + key)
        self.consumer = None
        if config.get("projection_url"):
            self.consumer = Endpoint(config["projection_url"], "Bearer " + required_env("RB_ONEC_PROJECTION_TOKEN"), local=True)
        db.executescript("""
            create table if not exists meta (key text primary key, value text not null);
            create table if not exists observed (key text primary key, hash text, revision integer not null);
            create table if not exists outbox (id text primary key, data text not null, job text, fingerprint text not null);
            create table if not exists inbound (id text primary key, applied_at text not null);
        """)
        self.identity = config["source_instance"]
        if not re.fullmatch(r"[a-z0-9][a-z0-9._-]{0,79}", self.identity):
            raise ExchangeError("Invalid configured source instance")
        if self.get("identity") not in (None, self.identity):
            raise ExchangeError("The queue belongs to a different source instance")
        self.pinned_connection = remote_id(config["routebridge_connection_id"]) if config.get("routebridge_connection_id") else None
        self.verified_connection = None
        if self.get("routebridge_base") not in (None, self.cloud.base):
            raise ExchangeError("The queue belongs to a different RouteBridge endpoint")
        if self.pinned_connection and self.get("routebridge_connection_id") not in (None, self.pinned_connection):
            raise ExchangeError("The queue belongs to a different RouteBridge connection")
        with self.db:
            self.set("identity", self.identity)
            if not queue_format:
                db.execute(f"pragma user_version={QUEUE_FORMAT_VERSION}")

    def get(self, key):
        row = self.db.execute("select value from meta where key=?", (key,)).fetchone()
        return row[0] if row else None

    def set(self, key, value):
        self.db.execute("insert into meta values(?,?) on conflict(key) do update set value=excluded.value", (key, value))

    def bind_connection(self, reply):
        self.verified_connection = None
        reply = object_response(reply)
        if reply.get("external_account_id") != "onec:" + self.identity:
            raise ExchangeError("The RouteBridge key belongs to a different source instance")
        connection = remote_id(reply.get("id"))
        previous = self.get("routebridge_connection_id")
        if (self.pinned_connection and connection != self.pinned_connection) or previous not in (None, connection):
            raise ExchangeError("The RouteBridge key belongs to a different connection than this queue")
        approved = reply.get("source_schema_hash")
        if approved is not None and (not isinstance(approved, str) or not HASH.fullmatch(approved)):
            raise ExchangeError("Invalid approved source schema in the RouteBridge response")
        if previous is None:
            # A queue from an earlier agent may already contain a job tied to the original connection.
            prior_jobs = self.db.execute("select job from outbox where job is not null").fetchall()
            has_prior_state = self.db.execute("""
                select exists(select 1 from outbox union all select 1 from observed union all select 1 from inbound)
                """).fetchone()[0] or self.get("cursor") is not None
            if has_prior_state and not prior_jobs and not self.pinned_connection:
                raise ExchangeError("Set routebridge_connection_id to bind the existing queue to its original connection")
            for job, in prior_jobs:
                object_response(self.cloud.request(import_status(job)))
            with self.db:
                self.set("routebridge_connection_id", connection)
                self.set("routebridge_base", self.cloud.base)
        self.verified_connection = connection
        return approved

    def status(self):
        self.verified_connection = None
        return self.bind_connection(self.cloud.request("/v1/exchange/status"))

    def heartbeat(self, fingerprint):
        if not HASH.fullmatch(fingerprint):
            raise ExchangeError("Invalid schema fingerprint")
        count = self.db.execute("select count(*) from outbox").fetchone()[0]
        try:
            reply = self.cloud.request("/v1/exchange/heartbeat", "POST", {
                "protocol": "1", "agent_version": VERSION, "schema_fingerprint": fingerprint, "queued": count,
                "source_instance": self.identity,
            })
        except ExchangeError as error:
            if error.status in (401, 403):
                self.verified_connection = None
            raise
        return self.bind_connection(reply)

    def require_verified(self):
        if self.verified_connection is None:
            raise ExchangeError("Verify the RouteBridge connection before processing the queue")

    def enqueue(self, rows, fingerprint):
        for i in range(0, len(rows), 40):
            data = encoded({"schema_version": "1.1", "items": rows[i:i + 40]})
            if len(data) > 2_097_152:
                raise ExchangeError("Mapped import batch exceeds the RouteBridge byte limit")
            key = digest(fingerprint.encode() + b"\n" + data)
            self.db.execute("insert or ignore into outbox(id,data,fingerprint) values(?,?,?)", (key, data.decode(), fingerprint))

    def scan(self, fingerprint, full=False):
        now = dt.datetime.now(self.source.timezone).replace(microsecond=0,tzinfo=None)
        until = now.isoformat()
        prior = self.get("cursor")
        resume = not full and prior is not None and self.get("cursor_fingerprint") == fingerprint
        cutoff = (dt.datetime.fromisoformat(prior)-dt.timedelta(minutes=5)).isoformat() if resume else "1970-01-01T00:00:00"
        for page in self.source.pages(cutoff, until):
            changes = []
            with self.db:
                for row in page:
                    try:
                        data = self.source.shipment(row)
                        raw_revision = properties(row, self.source.revision_field) if self.source.revision_field else time.time_ns()
                        if not re.fullmatch(r"[0-9]{1,19}", str(raw_revision)) or not 1 <= int(raw_revision) <= 2**63 - 1:
                            raise ExchangeError("1C source revision must be a positive 64-bit integer")
                        revision = int(raw_revision)
                    except (KeyError, ValueError, TypeError, ArithmeticError):
                        raise ExchangeError("1C document does not match the configured mapping") from None
                    key = data["source_record_id"] + "/" + data["delivery_key"]
                    signature = digest(encoded(data))
                    previous = self.db.execute("select hash,revision from observed where key=?", (key,)).fetchone()
                    if previous and signature == previous[0]:
                        if self.source.revision_field and revision > previous[1]:
                            self.db.execute("update observed set revision=? where key=?", (revision, key))
                        continue
                    if previous and revision <= previous[1]:
                        raise ExchangeError("The source revision did not advance after a change")
                    data["source_revision"] = revision
                    data["source_updated_at"] = dt.datetime.now(UTC).isoformat()
                    self.db.execute("insert or replace into observed values(?,?,?)", (key, signature, revision))
                    changes.append(data)
                self.enqueue(changes, fingerprint)
        if self.source.cursor_field:
            with self.db:
                self.set("cursor", until)
                self.set("cursor_fingerprint", fingerprint)

    def flush(self, fingerprint):
        self.require_verified()
        for key, data, job, schema in self.db.execute("select id,data,job,fingerprint from outbox order by rowid limit 100").fetchall():
            batch = json.loads(data)
            if not job:
                try:
                    reply = object_response(self.cloud.request("/v1/import-batches", "POST", batch,
                        {"Idempotency-Key": key, "X-RouteBridge-Source-Schema": schema}))
                except ExchangeError as error:
                    if error.status == 409 and schema != fingerprint:
                        raise ExchangeError("Review the pending batch from the previous schema", 409, error.retry_after) from None
                    raise
                job = import_status(reply.get("status_url"))
                with self.db:
                    self.db.execute("update outbox set job=? where id=?", (job, key))
            result = object_response(self.cloud.request(import_status(job)))
            state = result.get("state")
            if state == "DONE":
                accepted = object_response(result.get("result")).get("items")
                if not isinstance(accepted, list) or len(accepted) != len(batch["items"]) or not all(
                    isinstance(receipt, dict) and receipt.get("row") == index
                    and receipt.get("source_record_id") == item.get("source_record_id")
                    and receipt.get("result") in ("created", "updated", "unchanged") and not receipt.get("code")
                    for index, (item, receipt) in enumerate(zip(batch["items"], accepted), 1)
                ):
                    raise ExchangeError(f"Import job {key} needs review")
                with self.db:
                    self.db.execute("delete from outbox where id=?", (key,))
            elif state in {"FAILED", "STALE", "CANCELLED"}:
                raise ExchangeError(f"Import job {key} needs review")
            elif state in {"QUEUED", "RUNNING"}:
                return
            else:
                raise ExchangeError("Invalid import job state")

    def receive(self):
        if not self.consumer:
            return
        self.require_verified()
        for _ in range(PROJECTION_PAGES_PER_CYCLE):
            reply = object_response(self.cloud.request("/v1/exchange/projections"))
            items = reply.get("items")
            if reply.get("protocol") != "1" or not isinstance(items, list):
                raise ExchangeError("Invalid projection feed")
            if not items:
                return
            supports_retry = reply.get("deferred_retry") is True
            deferred = None
            for row in items:
                row = object_response(row)
                error = self.apply_projection(row)
                if error is None:
                    continue
                if supports_retry:
                    key = remote_id(row.get("id"))
                    delay = error.retry_after or PROJECTION_RETRY_DELAY[error.status]
                    retry = object_response(self.cloud.request(f"/v1/exchange/projections/{key}/defer", "PUT",
                                                               {"retry_after_seconds": delay}))
                    if type(retry.get("deferred")) is not bool:
                        raise ExchangeError("RouteBridge did not confirm the projection retry")
                    if retry["deferred"]:
                        print(f"Projection {key} deferred for {delay} seconds after HTTP {error.status}",
                              file=sys.stderr, flush=True)
                elif deferred is None or error.retry_after > deferred.retry_after:
                    deferred = error
            if deferred:
                raise deferred

    def apply_projection(self, row):
        key = remote_id(row.get("id"))
        if type(row.get("revision")) is not int or row["revision"] < 1 or not isinstance(row.get("payload"), dict):
            raise ExchangeError("Invalid projection revision or payload")
        if not self.db.execute("select 1 from inbound where id=?", (key,)).fetchone():
            try:
                self.consumer.request("", "POST", row, {"Idempotency-Key": key}, accepted_statuses=APPLIED_HTTP_STATUSES)
            except ExchangeError as error:
                if error.status not in PROJECTION_RETRY_DELAY:
                    raise
                return error
            with self.db:
                self.db.execute("insert into inbound values(?,?)", (key, dt.datetime.now(UTC).isoformat()))
        confirmation = object_response(self.cloud.request(f"/v1/exchange/projections/{key}/ack", "PUT"))
        if confirmation.get("acknowledged") is not True:
            raise ExchangeError("RouteBridge did not confirm the projection acknowledgment")


def cycle(agent, options):
    failures = []
    approved = agent.status()

    ready = False
    try:
        fingerprint = agent.source.metadata()[0] if agent.source else agent.config["schema_fingerprint"]
        approved = agent.heartbeat(fingerprint)
        ready = approved == fingerprint
        if not ready:
            failures.append(ExchangeError("Changed schema is awaiting approval in RouteBridge"))
    except ExchangeError as error:
        failures.append(error)

    if agent.verified_connection is None:
        raise failures[0]

    try:
        agent.flush(approved)
        if ready:
            if options.ingest:
                try:
                    with options.ingest.open("rb") as source:
                        data = source.read(LIMIT + 1)
                except OSError:
                    raise ExchangeError("Unable to read the local export") from None
                if len(data) > LIMIT:
                    raise ExchangeError("Local export exceeds 8 MiB")
                try:
                    batch = object_response(json.loads(data))
                except (json.JSONDecodeError, UnicodeDecodeError):
                    raise ExchangeError("Local export must be valid JSON") from None
                if batch.get("schema_version") != "1.1" or not isinstance(batch.get("items"), list):
                    raise ExchangeError("Local export must follow import 1.1")
                with agent.db:
                    agent.enqueue(batch["items"], approved)
                options.ingest = None
            if agent.source:
                agent.scan(approved, full=options.full)
                options.full = False
            agent.flush(approved)
    except ExchangeError as error:
        failures.append(error)

    try:
        agent.receive()
    except ExchangeError as error:
        failures.append(error)
    if failures:
        messages = dict.fromkeys(str(failure) for failure in failures)
        raise ExchangeError(". ".join(messages), failures[0].status, max(failure.retry_after for failure in failures))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--version", action="version", version=VERSION)
    parser.add_argument("--config", type=Path)
    parser.add_argument("--queue", required=True, type=Path)
    parser.add_argument("--once", action="store_true")
    parser.add_argument("--discover", action="store_true")
    parser.add_argument("--full", action="store_true")
    parser.add_argument("--ingest", type=Path, help="Queue a canonical 1.1 file from an approved local export")
    parser.add_argument("--backup-queue", type=Path, help="Write a verified online SQLite snapshot to a new file")
    args = parser.parse_args()
    if args.backup_queue and (args.once or args.discover or args.full or args.ingest):
        parser.error("--backup-queue is a separate command")
    if args.config is None and args.backup_queue is None:
        parser.error("--config is required for exchange or metadata discovery")
    os.umask(0o077)
    try:
        if args.backup_queue:
            backup_queue(args.queue, args.backup_queue)
            print("Verified queue backup created.")
            return
        try:
            config = json.loads(args.config.read_text(encoding="utf-8-sig"))
        except (UnicodeDecodeError, json.JSONDecodeError):
            raise ExchangeError("Save the 1C configuration as a UTF-8 JSON file") from None
        except OSError:
            raise ExchangeError("Could not read the 1C configuration file") from None
        if not isinstance(config, dict):
            raise ExchangeError("The 1C configuration must be a JSON object")
        if args.discover:
            if not config.get("odata_url"):
                raise ExchangeError("Metadata discovery requires an OData source")
            fingerprint, fields = OData(config).metadata()
            print(json.dumps({"schema_fingerprint": fingerprint, "fields": fields}, ensure_ascii=False, indent=2))
            return
        with locked_queue(args.queue) as db:
            agent = Agent(config, db)
            delay = 3
            while True:
                try:
                    cycle(agent, args)
                    if args.once:
                        return
                    delay = 3
                    time.sleep(60)
                except ExchangeError as error:
                    if args.once:
                        raise
                    print(error, file=sys.stderr, flush=True)
                    time.sleep(max(delay, error.retry_after))
                    delay = min(300, delay * 2)
    except ExchangeError as error:
        print(error, file=sys.stderr, flush=True)
        raise SystemExit(1) from None


if __name__ == "__main__":
    main()
