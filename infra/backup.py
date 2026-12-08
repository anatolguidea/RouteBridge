#!/usr/bin/env python3
"""Create, verify, and restore signed RouteBridge PostgreSQL and proof backups."""

import argparse
from contextlib import contextmanager
from datetime import datetime
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import stat
import subprocess
import tempfile
import time
from uuid import UUID, uuid4
from zipfile import ZIP_STORED, BadZipFile, ZipFile


CATALOG = """
SELECT jsonb_strip_nulls(jsonb_build_object(
    'tenants', (SELECT count(*) FROM public.tenants),
    'deliveries', (SELECT count(*) FROM public.deliveries),
    'routes', (SELECT count(*) FROM public.route_versions),
    'stops', (SELECT count(*) FROM public.route_stops),
    'attempts', (SELECT count(*) FROM public.delivery_attempts),
    'cash', (SELECT count(*) FROM public.cash_transactions),
    'queues', COALESCE((SELECT jsonb_object_agg(kind || '/' || state, total)
        FROM (SELECT kind, state, count(*) AS total FROM public.jobs GROUP BY kind, state) jobs), '{}'),
    'outbox', COALESCE((SELECT jsonb_object_agg(state, total)
        FROM (SELECT state, count(*) AS total FROM public.outbox GROUP BY state) outbox), '{}'),
    'proofs', COALESCE((SELECT jsonb_agg(jsonb_build_object('tenant', tenant_id, 'id', id,
        'sha256', sha256, 'size', size_bytes) ORDER BY tenant_id, id)
        FROM public.proof_intents p WHERE sha256 IS NOT NULL AND to_jsonb(p)->>'erase_requested_at' IS NULL), '[]'),
    'proof_erasures', CASE WHEN EXISTS (SELECT 1 FROM pg_attribute
            WHERE attrelid='public.proof_intents'::regclass AND attname='erase_requested_at' AND NOT attisdropped)
        THEN COALESCE((SELECT jsonb_agg(jsonb_build_object('tenant', tenant_id, 'id', id) ORDER BY tenant_id,id)
            FROM public.proof_intents p WHERE to_jsonb(p)->>'erase_requested_at' IS NOT NULL), '[]') END))
"""

PROJECTION_INVENTORY = """
 || jsonb_build_object('source_projections', (
     SELECT jsonb_build_object('pending', count(*) FILTER (WHERE acknowledged_at IS NULL),
                               'acknowledged', count(*) FILTER (WHERE acknowledged_at IS NOT NULL))
     FROM public.source_projection_feed))
"""

EMPTY_DATABASE = """
SELECT NOT EXISTS (
    SELECT 1 FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
    WHERE n.nspname NOT IN ('information_schema') AND n.nspname !~ '^pg_'
) AND NOT EXISTS (SELECT 1 FROM pg_catalog.pg_extension WHERE extname <> 'plpgsql')
"""

MANIFEST = "manifest.json"
DUMP = "database.dump"
CHUNK = 1024 * 1024
FINGERPRINT = re.compile(r"(?:[0-9A-F]{40}|[0-9A-F]{64})\Z")
SHA256 = re.compile(r"[0-9a-f]{64}\Z")
RESTORE_POINT_NAME = re.compile(r"routebridge_[0-9a-f]{32}\Z")
WAL_LSN = re.compile(r"[0-9A-F]{1,8}/[0-9A-F]{1,8}\Z")
WAL_FILE = re.compile(r"[0-9A-F]{24}\Z")
SYSTEM_ID = re.compile(r"[0-9]{1,20}\Z")


class BackupError(Exception):
    pass


class ArchiveStream:
    """Expose writes only so ZIP never tries to seek on a Windows pipe."""

    def __init__(self, pipe):
        self.pipe = pipe

    def write(self, data):
        return self.pipe.write(data)

    def flush(self):
        self.pipe.flush()


def pg(args, tool, *options):
    if args.compose:
        return ["docker", "compose", "exec", "-T", "db", tool,
                "--username", "routebridge_migration", *options]
    executable = str(args.pg_bin / (tool + (".exe" if os.name == "nt" else ""))) if args.pg_bin else tool
    return [executable, *options]


def sql(args, query):
    result = subprocess.run(pg(args, "psql", "-XqAtw", "-v", "ON_ERROR_STOP=1",
                               "--dbname", args.database, "--command", query),
                            stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, check=True)
    return result.stdout.decode("utf-8").strip()


def catalog_query(include_projections):
    return CATALOG + PROJECTION_INVENTORY if include_projections else CATALOG


@contextmanager
def database_snapshot(args, query, restore_point=None):
    command = pg(args, "psql", "-XqAtw", "-v", "ON_ERROR_STOP=1", "--dbname", args.database, "-f", "-")
    marker_sql = ""
    if restore_point is not None:
        if not RESTORE_POINT_NAME.fullmatch(restore_point):
            raise BackupError("Invalid WAL restore point name")
        marker_sql = f"""
            , 'wal_restore_point', (SELECT jsonb_build_object('name', '{restore_point}', 'lsn', marker.position::text,
                'file', pg_walfile_name(marker.position), 'system_id', system.system_identifier::text,
                'size_bytes', pg_size_bytes(current_setting('wal_segment_size')))
                FROM (SELECT pg_create_restore_point('{restore_point}') AS position) marker CROSS JOIN pg_control_system() system)
        """
    with subprocess.Popen(command, stdin=subprocess.PIPE, stdout=subprocess.PIPE) as connection:
        try:
            capture = f"""
                BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;
                SELECT jsonb_build_object('snapshot', pg_export_snapshot(), 'captured_at', statement_timestamp(),
                                          'catalog', ({query}) {marker_sql});
            """
            connection.stdin.write(capture.encode("utf-8"))
            connection.stdin.flush()
            line = connection.stdout.readline()
            if not line:
                raise BackupError("Could not export the database snapshot")
            yield json.loads(line)
        finally:
            connection.stdin.close()
        if connection.wait():
            raise BackupError("Database snapshot session failed")


def gpg(args, *options):
    command = [args.gpg, "--no-options", "--batch", "--no-tty"]
    if args.gpg_home:
        command.extend(["--homedir", args.gpg_home])
    return command + list(options)


def transfer(source, target=None):
    digest = hashlib.sha256()
    size = 0
    while chunk := source.read(CHUNK):
        digest.update(chunk)
        size += len(chunk)
        if target is not None:
            target.write(chunk)
    return {"sha256": digest.hexdigest(), "size": size}


def proof_member(proof):
    tenant, proof_id = proof["tenant"], proof["id"]
    if str(UUID(tenant)) != tenant or str(UUID(proof_id)) != proof_id:
        raise BackupError("Invalid proof path in catalog")
    return f"proofs/{tenant}/{proof_id}"


def fingerprints(status):
    valid = set()
    for line in status.decode("utf-8", errors="replace").splitlines():
        fields = line.split()
        if len(fields) >= 11 and fields[:2] == ["[GNUPG:]", "VALIDSIG"]:
            valid.add(fields[2])
            if len(fields) == 12 and FINGERPRINT.fullmatch(fields[11]):
                valid.add(fields[11])
    return valid


def create(args):
    if not args.proofs.is_dir() or args.proofs.is_symlink():
        raise BackupError("Proof source must be a directory")
    if args.wal_archive_dir is not None and not args.wal_archive_dir.is_dir():
        raise BackupError("WAL archive directory must exist on the backup host")
    include_projections = sql(args, "SELECT to_regclass('public.source_projection_feed') IS NOT NULL") == "t"
    query = catalog_query(include_projections)
    restore_point = None
    if args.wal_restore_point:
        if sql(args, "SELECT current_setting('archive_mode') IN ('on', 'always') AND NOT pg_is_in_recovery()") != "t":
            raise BackupError("WAL restore points require a primary server with archiving enabled")
        restore_point = "routebridge_" + uuid4().hex
    with args.archive.open("xb") as output:
        try:
            encrypt = gpg(args, "--trust-model", "always", "--compress-algo", "none",
                          "--local-user", args.signer, "--recipient", args.recipient,
                          "--sign", "--encrypt")
            with subprocess.Popen(encrypt, stdin=subprocess.PIPE, stdout=output) as process:
                try:
                    with ZipFile(ArchiveStream(process.stdin), "w", ZIP_STORED) as archive:
                        with database_snapshot(args, query, restore_point) as captured:
                            catalog = captured["catalog"]
                            command = pg(args, "pg_dump", "--format=custom", "--no-password",
                                         "--exclude-table-data=public.spring_session",
                                         "--exclude-table-data=public.spring_session_attributes",
                                         "--exclude-table-data=public.request_address_windows",
                                         "--snapshot", captured["snapshot"], "--dbname", args.database)
                            with subprocess.Popen(command, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE) as dump:
                                with archive.open(DUMP, "w", force_zip64=True) as member:
                                    db = transfer(dump.stdout, member)
                                if dump.wait():
                                    raise BackupError("pg_dump failed")
                        for proof in catalog["proofs"]:
                            member = proof_member(proof)
                            path = args.proofs / proof["tenant"] / proof["id"]
                            if path.is_symlink() or path.parent.is_symlink() or not path.is_file():
                                raise BackupError(f"Missing proof file or invalid path at {member}")
                            with path.open("rb") as source, archive.open(member, "w") as target:
                                actual = transfer(source, target)
                            if actual["sha256"] != proof["sha256"] or actual["size"] != proof["size"]:
                                raise BackupError(f"Proof differs from the database at {member}")
                        metadata = {"captured_at": captured["captured_at"]}
                        if restore_point:
                            marker = validate_restore_point(captured["wal_restore_point"])
                            if args.wal_archive_dir is not None:
                                marker["sha256"] = wait_for_archived_wal(args, marker)
                            metadata["wal_restore_point"] = marker
                        if catalog != json.loads(sql(args, query)):
                            raise BackupError("Database catalog changed. Stop all writers and retry")
                        archive.writestr(MANIFEST, json.dumps({"version": 1, "database": db, "catalog": catalog, **metadata}))
                finally:
                    process.stdin.close()
                if process.wait():
                    raise BackupError("GnuPG encryption or signing failed")
        except BaseException:
            output.close()
            args.archive.unlink()
            raise
    return {**catalog, **metadata}


def validate_restore_point(marker):
    patterns = {"name": RESTORE_POINT_NAME, "lsn": WAL_LSN, "file": WAL_FILE, "system_id": SYSTEM_ID}
    if (not isinstance(marker, dict) or set(marker) - {"size_bytes", "sha256"} != set(patterns)
            or any(not isinstance(marker[key], str) or not pattern.fullmatch(marker[key])
                   for key, pattern in patterns.items())):
        raise BackupError("Invalid WAL restore point in the signed manifest")
    if "size_bytes" in marker:
        size = marker["size_bytes"]
        if type(size) is not int or not 2**20 <= size <= 2**30 or size & (size - 1):
            raise BackupError("Invalid WAL segment size in the signed manifest")
    if "sha256" in marker and ("size_bytes" not in marker or not isinstance(marker["sha256"], str)
                               or not SHA256.fullmatch(marker["sha256"])):
        raise BackupError("Invalid WAL segment digest in the signed manifest")
    return marker


def read_wal_digest(directory, marker):
    path = directory / marker["file"]
    if path.is_symlink():
        raise BackupError("WAL segment must be a regular file")
    flags = os.O_RDONLY | getattr(os, "O_NOFOLLOW", 0) | getattr(os, "O_NONBLOCK", 0) | getattr(os, "O_BINARY", 0)
    with os.fdopen(os.open(path, flags), "rb") as source:
        before = os.fstat(source.fileno())
        if not stat.S_ISREG(before.st_mode) or before.st_size != marker["size_bytes"]:
            raise BackupError("The signed WAL segment is incomplete or not a regular file")
        digest = transfer(source)
        after = os.fstat(source.fileno())
        if (digest["size"] != before.st_size or after.st_mtime_ns != before.st_mtime_ns
                or not os.path.samestat(before, path.lstat())):
            raise BackupError("The WAL segment changed during verification")
    return digest["sha256"]


def wait_for_archived_wal(args, marker):
    sql(args, "SELECT pg_switch_wal()")
    deadline = time.monotonic() + args.wal_archive_timeout
    while True:
        try:
            return read_wal_digest(args.wal_archive_dir, marker)
        except FileNotFoundError:
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                raise BackupError("WAL checkpoint segment was not archived before the timeout") from None
            time.sleep(min(1, remaining))


def verify_archived_wal(catalog, directory):
    marker = catalog.get("wal_restore_point", {})
    if "sha256" not in marker:
        raise BackupError("This archive has no signed WAL segment digest")
    try:
        digest = read_wal_digest(directory, marker)
    except FileNotFoundError:
        raise BackupError("The signed WAL segment is missing in the archive directory") from None
    if digest != marker["sha256"]:
        raise BackupError("The archived WAL segment differs from the signed digest")


def verify(archive):
    entries = archive.infolist()
    names = set(archive.namelist())
    if len(names) != len(entries) or any(entry.compress_type != ZIP_STORED for entry in entries):
        raise BackupError("Unexpected ZIP entries")
    manifest = json.loads(archive.read(MANIFEST))
    if manifest["version"] != 1:
        raise BackupError("Unsupported backup format")
    catalog = manifest["catalog"]
    expected = {DUMP: manifest["database"]}
    for proof in catalog["proofs"]:
        name = proof_member(proof)
        if name in expected:
            raise BackupError("Duplicate proof in backup manifest")
        expected[name] = proof
    erased = set()
    for entry in catalog.get("proof_erasures", []):
        name = proof_member(entry)
        if name in erased or name in expected:
            raise BackupError("Proof erasure inventory conflicts with the archive")
        erased.add(name)
    if names != expected.keys() | {MANIFEST}:
        raise BackupError("Archive contents do not match the manifest")
    for name, record in expected.items():
        if (type(record["size"]) is not int or record["size"] <= 0
                or archive.getinfo(name).file_size != record["size"]
                or not SHA256.fullmatch(record["sha256"])):
            raise BackupError(f"Invalid size or digest at {name}")
        with archive.open(name) as member:
            actual = transfer(member)
        if actual["sha256"] != record["sha256"]:
            raise BackupError(f"Digest mismatch at {name}")
    if "captured_at" in manifest:
        captured = manifest["captured_at"]
        if datetime.fromisoformat(captured).utcoffset() is None:
            raise BackupError("Snapshot timestamp must include a time zone")
        catalog["captured_at"] = captured
    if "wal_restore_point" in manifest:
        catalog["wal_restore_point"] = validate_restore_point(manifest["wal_restore_point"])
    return catalog


def require_recovered_checkpoint(args, catalog):
    if "wal_restore_point" not in catalog:
        raise BackupError("This archive has no signed WAL restore point")
    marker = catalog["wal_restore_point"]
    matched = sql(args, f"""
        SELECT CASE WHEN pg_is_in_recovery() THEN pg_get_wal_replay_pause_state() = 'paused'
            AND pg_last_wal_replay_lsn() = '{marker['lsn']}'::pg_lsn
            AND current_setting('recovery_target_name') = '{marker['name']}'
            AND system_identifier::text = '{marker['system_id']}'
            ELSE false END
        FROM pg_control_system()
    """)
    if matched != "t":
        raise BackupError("The destination has not replayed the signed WAL restore point")


def restore_database(args, archive, expected, publish):
    load = pg(args, "psql", "-XqAtw", "-v", "ON_ERROR_STOP=1", "--dbname", args.database, "--file=-")
    decode = pg(args, "pg_restore", "--no-owner", "--no-privileges", "--no-password", "--file=-")
    # The transaction lock serializes logical restores to the same database.
    discard_output = "/dev/null" if args.compose else os.devnull
    begin = rf"""\o {discard_output}
BEGIN ISOLATION LEVEL READ COMMITTED;
SELECT pg_catalog.pg_advisory_xact_lock(1835209362, 1);
DO $routebridge$
BEGIN
    IF NOT ({EMPTY_DATABASE}) THEN
        RAISE EXCEPTION 'Restore database must be empty';
    END IF;
END;
$routebridge$;
"""
    signed_inventory = json.dumps(expected, separators=(",", ":")).encode("utf-8").hex()
    inventory = catalog_query("source_projections" in expected)
    ready = uuid4().hex
    check = rf"""
DO $routebridge$
BEGIN
    IF ({inventory}) IS DISTINCT FROM pg_catalog.convert_from(pg_catalog.decode('{signed_inventory}', 'hex'), 'UTF8')::jsonb THEN
        RAISE EXCEPTION 'Restored database inventory differs from the signed manifest';
    END IF;
END;
$routebridge$;
\o
SELECT '{ready}';
"""
    with subprocess.Popen(load, stdin=subprocess.PIPE, stdout=subprocess.PIPE) as database:
        try:
            with database.stdin as stream:
                stream.write(begin.encode("ascii"))
                stream.flush()
                with subprocess.Popen(decode, stdin=subprocess.PIPE, stdout=stream) as dump, archive.open(DUMP) as member:
                    with dump.stdin:
                        shutil.copyfileobj(member, dump.stdin, CHUNK)
                    if dump.wait():
                        raise BackupError("pg_restore could not read the complete database dump")
                stream.write(check.encode("ascii"))
                stream.flush()
                if database.stdout.readline().strip() != ready.encode("ascii"):
                    raise BackupError("PostgreSQL did not validate the restored inventory")
                # Close the transaction without committing if the directory cannot be published.
                publish()
                stream.write(b"COMMIT;\n")
        except BrokenPipeError as error:
            raise BackupError("PostgreSQL stopped before confirming the logical restore") from error
        if database.wait():
            raise BackupError("PostgreSQL did not confirm the logical restore")


def sync_directory(path):
    if os.name == "posix":
        descriptor = os.open(path, os.O_RDONLY | os.O_DIRECTORY)
        try:
            os.fsync(descriptor)
        finally:
            os.close(descriptor)


def publish_proofs(staged, destination):
    if os.path.lexists(destination):
        raise BackupError("Restore proof path already exists")
    for tenant in staged.iterdir():
        sync_directory(tenant)
    sync_directory(staged)
    staged.rename(destination)
    sync_directory(staged.parent)
    sync_directory(destination.parent)


def restore(args, archive, catalog, *, logical=True):
    if os.path.lexists(args.proofs):
        raise BackupError("Restore proof path already exists")
    if not logical:
        require_recovered_checkpoint(args, catalog)
    with tempfile.TemporaryDirectory(prefix="routebridge-restore-", dir=args.proofs.parent) as temporary:
        staged = Path(temporary) / "proofs"
        staged.mkdir(mode=0o700)
        for proof in catalog["proofs"]:
            path = staged / proof["tenant"] / proof["id"]
            path.parent.mkdir(mode=0o700, exist_ok=True)
            with archive.open(proof_member(proof)) as source, path.open("xb") as target:
                shutil.copyfileobj(source, target, CHUNK)
                target.flush()
                os.fsync(target.fileno())
        expected = {key: value for key, value in catalog.items() if key not in {"captured_at", "wal_restore_point"}}
        if logical:
            restore_database(args, archive, expected, lambda: publish_proofs(staged, args.proofs))
        else:
            if json.loads(sql(args, catalog_query("source_projections" in expected))) != expected:
                raise BackupError("Restored database inventory differs from the signed manifest")
            require_recovered_checkpoint(args, catalog)
            publish_proofs(staged, args.proofs)


def replay_proof_erasures(args, catalog):
    if "proof_erasures" not in catalog:
        raise BackupError("Use a signed backup that records proof erasures")
    command = pg(args, "psql", "-XqAtw", "-v", "ON_ERROR_STOP=1", "--dbname", args.database)
    # The signed manifest's UUIDs were validated before any database write.
    records = "".join(f"{row['tenant']}\t{row['id']}\n" for row in catalog["proof_erasures"])
    query = r"""BEGIN;
CREATE TEMP TABLE restored_proof_erasures (tenant_id uuid, id uuid, PRIMARY KEY (tenant_id,id)) ON COMMIT DROP;
COPY restored_proof_erasures FROM STDIN;
""" + records + r"""\.
WITH queued AS (
    UPDATE public.proof_intents p SET retention_hold_at=NULL,
        erase_requested_at=statement_timestamp(), erase_retry_at=statement_timestamp()
    FROM restored_proof_erasures e
    WHERE (p.tenant_id,p.id)=(e.tenant_id,e.id) AND p.erase_requested_at IS NULL
    RETURNING p.tenant_id,p.id
), audited AS (
    INSERT INTO public.audit_log(tenant_id,id,action,target_id,details)
    SELECT tenant_id,gen_random_uuid(),'PROOF_ERASURE_REPLAYED',id,'{}'::jsonb FROM queued
    RETURNING id
)
SELECT count(*) FROM audited;
COMMIT;
"""
    result = subprocess.run(command, input=query.encode("ascii"), stdout=subprocess.PIPE, check=True)
    return int(result.stdout.strip())


def open_backup(args):
    with tempfile.TemporaryFile(dir=args.work_dir) as decrypted, args.archive.open("rb") as source:
        result = subprocess.run(gpg(args, "--status-fd", "2", "--decrypt"),
                                stdin=source, stdout=decrypted, stderr=subprocess.PIPE)
        if result.returncode:
            raise BackupError("GnuPG could not decrypt and verify the backup")
        if args.signer not in fingerprints(result.stderr):
            raise BackupError("Backup signature does not match the trusted signer")
        decrypted.seek(0)
        with ZipFile(decrypted) as archive:
            catalog = verify(archive)
            if args.action == "restore-proofs" and args.wal_archive_dir is not None:
                verify_archived_wal(catalog, args.wal_archive_dir)
            if args.action in {"restore", "restore-proofs"}:
                restore(args, archive, catalog, logical=args.action == "restore")
            if args.action == "replay-proof-erasures":
                catalog["replayed_proof_erasures"] = replay_proof_erasures(args, catalog)
    return catalog


def publish_backup_metrics(path, catalog, wal_archive=None):
    if path.suffix != ".prom":
        raise BackupError("The metrics filename must end in .prom")
    if "captured_at" not in catalog:
        raise BackupError("This archive has no signed snapshot timestamp for monitoring")
    captured = datetime.fromisoformat(catalog["captured_at"]).timestamp()
    metrics = [
        "# TYPE routebridge_backup_capture_timestamp_seconds gauge",
        f"routebridge_backup_capture_timestamp_seconds {captured:.6f}",
    ]
    if wal_archive is not None:
        verify_archived_wal(catalog, wal_archive)
        metrics += [
            "# TYPE routebridge_backup_wal_checkpoint_timestamp_seconds gauge",
            f"routebridge_backup_wal_checkpoint_timestamp_seconds {captured:.6f}",
        ]
    with tempfile.TemporaryDirectory(prefix="routebridge-metrics-", dir=path.parent) as temporary:
        staged = Path(temporary) / "metrics.prom"
        staged.write_text("\n".join(metrics) + "\n", encoding="ascii")
        staged.chmod(0o644)
        staged.replace(path)


def fingerprint(value):
    value = value.upper()
    if not FINGERPRINT.fullmatch(value):
        raise argparse.ArgumentTypeError("Supply a full OpenPGP fingerprint")
    return value


def database_name(value):
    if not re.fullmatch(r"[A-Za-z_][A-Za-z0-9_]{0,62}", value):
        raise argparse.ArgumentTypeError("Supply a PostgreSQL database name, using letters, numbers and underscores")
    return value


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    postgres = parser.add_mutually_exclusive_group()
    postgres.add_argument("--pg-bin", type=Path, help="Directory containing the PostgreSQL tools")
    postgres.add_argument("--compose", action="store_true", help="Run PostgreSQL tools in the Compose db service")
    parser.add_argument("--gpg", default="gpg")
    parser.add_argument("--gpg-home", help="Keyring directory in the path format used by GnuPG")
    actions = parser.add_subparsers(dest="action", required=True)
    for action in ("create", "verify", "restore", "restore-proofs", "replay-proof-erasures"):
        command = actions.add_parser(action)
        command.add_argument("--archive", type=Path, required=True)
        command.add_argument("--signer", type=fingerprint, required=True)
        if action == "create":
            command.add_argument("--recipient", type=fingerprint, required=True)
            command.add_argument("--wal-restore-point", action="store_true",
                                 help="Record a named WAL restore point while application writers are stopped")
            command.add_argument("--wal-archive-dir", type=Path, help="Seal the digest of the completed WAL segment")
            command.add_argument("--wal-archive-timeout", type=int, default=120,
                                 help="Seconds to wait for the checkpoint WAL segment (default: 120)")
        else:
            command.add_argument("--work-dir", type=Path, required=True, help="Directory on encrypted scratch storage")
        if action == "verify":
            command.add_argument("--metrics-file", type=Path, help="Update a Prometheus textfile after successful verification")
        else:
            command.add_argument("--database", type=database_name, required=True)
        if action in ("verify", "restore-proofs"):
            command.add_argument("--wal-archive-dir", type=Path, help="Verify the signed digest of the checkpoint WAL segment")
        if action in ("create", "restore", "restore-proofs"):
            command.add_argument("--proofs", type=Path, required=True)
    args = parser.parse_args()
    if args.action == "create":
        if args.wal_archive_dir is not None and not args.wal_restore_point:
            parser.error("--wal-archive-dir requires --wal-restore-point for create")
        if args.wal_archive_timeout < 1:
            parser.error("--wal-archive-timeout must be positive")
    try:
        catalog = create(args) if args.action == "create" else open_backup(args)
        if args.action == "verify":
            if args.metrics_file is not None:
                publish_backup_metrics(args.metrics_file, catalog, args.wal_archive_dir)
            elif args.wal_archive_dir is not None:
                verify_archived_wal(catalog, args.wal_archive_dir)
    except subprocess.CalledProcessError as error:
        parser.exit(1, f"Backup failed: {Path(error.cmd[0]).name} exited with status {error.returncode}\n")
    except (BackupError, BadZipFile, OSError, ValueError, KeyError, TypeError) as error:
        parser.exit(1, f"Backup failed: {error}\n")
    summary = {**catalog, "proofs": len(catalog["proofs"])}
    if "proof_erasures" in summary:
        summary["proof_erasures"] = len(summary["proof_erasures"])
    print(json.dumps(summary, sort_keys=True))


if __name__ == "__main__":
    main()
