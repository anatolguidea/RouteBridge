#!/usr/bin/env python3
"""Create, verify, and restore signed RouteBridge PostgreSQL and proof backups."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
from uuid import UUID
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
    catalog = json.loads(sql(args, CATALOG))
    with args.archive.open("xb") as output:
        try:
            encrypt = gpg(args, "--trust-model", "always", "--compress-algo", "none",
                          "--local-user", args.signer, "--recipient", args.recipient,
                          "--sign", "--encrypt")
            with subprocess.Popen(encrypt, stdin=subprocess.PIPE, stdout=output) as process:
                try:
                    with ZipFile(ArchiveStream(process.stdin), "w", ZIP_STORED) as archive:
                        command = pg(args, "pg_dump", "--format=custom", "--no-password", "--dbname", args.database)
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
                        if catalog != json.loads(sql(args, CATALOG)):
                            raise BackupError("Database catalog changed. Stop all writers and retry")
                        archive.writestr(MANIFEST, json.dumps({"version": 1, "database": db, "catalog": catalog}))
                finally:
                    process.stdin.close()
                if process.wait():
                    raise BackupError("GnuPG encryption or signing failed")
        except BaseException:
            output.close()
            args.archive.unlink()
            raise
    return catalog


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
    return catalog


def restore(args, archive, catalog):
    if os.path.lexists(args.proofs):
        raise BackupError("Restore proof path already exists")
    if sql(args, EMPTY_DATABASE) != "t":
        raise BackupError("Restore database must be empty")
    with tempfile.TemporaryDirectory(prefix="routebridge-restore-", dir=args.proofs.parent) as temporary:
        staged = Path(temporary) / "proofs"
        staged.mkdir(mode=0o700)
        for proof in catalog["proofs"]:
            path = staged / proof["tenant"] / proof["id"]
            path.parent.mkdir(mode=0o700, exist_ok=True)
            with archive.open(proof_member(proof)) as source, path.open("xb") as target:
                shutil.copyfileobj(source, target, CHUNK)
        command = pg(args, "pg_restore", "--single-transaction", "--exit-on-error", "--no-owner",
                     "--no-privileges", "--no-password", "--dbname", args.database)
        with subprocess.Popen(command, stdin=subprocess.PIPE) as process, archive.open(DUMP) as member:
            try:
                shutil.copyfileobj(member, process.stdin, CHUNK)
            finally:
                process.stdin.close()
            if process.wait():
                raise BackupError("pg_restore failed")
        if json.loads(sql(args, CATALOG)) != catalog:
            raise BackupError("Restored database inventory differs from the signed manifest")
        staged.rename(args.proofs)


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
            if args.action == "restore":
                restore(args, archive, catalog)
            if args.action == "replay-proof-erasures":
                catalog["replayed_proof_erasures"] = replay_proof_erasures(args, catalog)
    return catalog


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
    for action in ("create", "verify", "restore", "replay-proof-erasures"):
        command = actions.add_parser(action)
        command.add_argument("--archive", type=Path, required=True)
        command.add_argument("--signer", type=fingerprint, required=True)
        if action == "create":
            command.add_argument("--recipient", type=fingerprint, required=True)
        else:
            command.add_argument("--work-dir", type=Path, required=True, help="Directory on encrypted scratch storage")
        if action != "verify":
            command.add_argument("--database", type=database_name, required=True)
        if action in ("create", "restore"):
            command.add_argument("--proofs", type=Path, required=True)
    args = parser.parse_args()
    try:
        catalog = create(args) if args.action == "create" else open_backup(args)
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
