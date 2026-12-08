#!/usr/bin/env python3
"""Rehearse signed WAL recovery on isolated PostgreSQL clusters over Unix sockets."""

import argparse
from contextlib import ExitStack
from hashlib import sha256
import json
import os
from pathlib import Path
import subprocess
import sys
from tempfile import TemporaryDirectory
from time import monotonic, sleep
from uuid import uuid4


BACKUP = Path(__file__).resolve().parents[1] / "infra" / "backup.py"
DATABASE = "routebridge"
USER = "routebridge_pitr"


def run(*command, env=None, check=True):
    result = subprocess.run(command, env=env, capture_output=True, text=True, timeout=75)
    if check and result.returncode:
        raise RuntimeError(f"{Path(command[0]).name} failed: {result.stderr.strip()} {result.stdout.strip()}")
    return result


def start_cluster(stack, pg_bin, directory, socket, settings):
    with (directory / "postgresql.conf").open("a", encoding="utf-8") as config:
        config.write(f"\nlisten_addresses = ''\nunix_socket_directories = '{socket}'\nport = 5432\n{settings}\n")
    controller = pg_bin / "pg_ctl"

    def stop():
        if (directory / "postmaster.pid").exists():
            run(controller, "-D", directory, "-m", "fast", "-t", "30", "-w", "stop")

    stack.callback(stop)
    log = socket / "postgres.log"
    result = run(controller, "-D", directory, "-l", log, "-t", "30", "-w", "start", check=False)
    if result.returncode:
        raise RuntimeError(log.read_text(encoding="utf-8") if log.exists() else result.stderr)
    return {**{key: value for key, value in os.environ.items() if not key.startswith("PG")},
            "PGHOST": str(socket), "PGPORT": "5432", "PGUSER": USER, "PGDATABASE": DATABASE}


def query(pg_bin, env, statement):
    return run(pg_bin / "psql", "-XqAtw", "-v", "ON_ERROR_STOP=1", "-c", statement, env=env).stdout.strip()


def signer(stack, home):
    command = ("gpg", "--no-options", "--batch", "--homedir", home)
    stack.callback(run, "gpgconf", "--homedir", home, "--kill", "gpg-agent", check=False)
    run(*command, "--pinentry-mode", "loopback", "--passphrase", "",
        "--quick-generate-key", "RouteBridge PITR Test", "ed25519", "sign", "1d")
    keys = run(*command, "--with-colons", "--list-secret-keys").stdout.splitlines()
    fingerprint = next(line.split(":")[9] for line in keys if line.startswith("fpr:"))
    run(*command, "--pinentry-mode", "loopback", "--passphrase", "",
        "--quick-add-key", fingerprint, "cv25519", "encr", "1d")
    return fingerprint


def seed(pg_bin, env, proof_root):
    tenant, proof = uuid4(), uuid4()
    content = b"RouteBridge synthetic proof"
    path = proof_root / str(tenant) / str(proof)
    path.parent.mkdir(parents=True)
    path.write_bytes(content)
    # This schema covers the backup inventory. The release probe uses the full application schema.
    query(pg_bin, env, f"""
        CREATE TABLE tenants(id uuid PRIMARY KEY);
        CREATE TABLE deliveries(id integer PRIMARY KEY);
        CREATE TABLE route_versions(id integer PRIMARY KEY);
        CREATE TABLE route_stops(id integer PRIMARY KEY);
        CREATE TABLE delivery_attempts(id integer PRIMARY KEY);
        CREATE TABLE cash_transactions(id integer PRIMARY KEY);
        CREATE TABLE jobs(kind text, state text);
        CREATE TABLE outbox(state text);
        CREATE TABLE proof_intents(
            tenant_id uuid, id uuid, sha256 text, size_bytes bigint, erase_requested_at timestamptz
        );
        CREATE TABLE source_projection_feed(acknowledged_at timestamptz);
        INSERT INTO tenants VALUES ('{tenant}');
        INSERT INTO proof_intents VALUES ('{tenant}', '{proof}', '{sha256(content).hexdigest()}', {len(content)}, NULL);
    """)
    return path.relative_to(proof_root), content


def restore_proofs(command, target, archive, destination, wal, expected_error=None):
    result = run(*command, "restore-proofs", *archive, "--proofs", destination, "--wal-archive-dir", wal,
                 "--database", DATABASE, env=target, check=expected_error is None)
    if expected_error:
        assert result.returncode == 1 and expected_error in result.stderr, result.stderr
        assert not destination.exists(), "Rejected PITR must leave the proof destination untouched"
        return None
    return json.loads(result.stdout)


def rehearse(pg_bin):
    # Unix sockets and GnuPG both require short POSIX paths.
    with TemporaryDirectory(prefix="rb-pitr-", dir="/tmp") as temporary, ExitStack() as stack:
        work = Path(temporary)
        primary, recovered = work / "primary", work / "recovered"
        wal, keys, source_socket, recovery_socket = (work / name for name in ("wal", "keys", "source", "recovery"))
        for directory in (wal, keys, source_socket, recovery_socket):
            directory.mkdir(mode=0o700)
        run(pg_bin / "initdb", "-D", primary, "--username", USER, "--auth", "trust", "--no-locale", "--encoding", "UTF8")
        source = start_cluster(stack, pg_bin, primary, source_socket, f"""
archive_mode = on
archive_command = 'cp "%p" "{wal}/%f.partial" && mv "{wal}/%f.partial" "{wal}/%f"'
""")
        run(pg_bin / "createdb", "-w", "--maintenance-db=postgres", DATABASE, env=source)
        proof_root = work / "proofs"
        relative_proof, content = seed(pg_bin, source, proof_root)
        run(pg_bin / "pg_basebackup", "-D", recovered, "--wal-method=stream", "--checkpoint=fast", env=source)
        run(pg_bin / "pg_verifybackup", recovered)
        query(pg_bin, source, "INSERT INTO deliveries VALUES (1)")

        key = signer(stack, keys)
        command = (sys.executable, BACKUP, "--pg-bin", pg_bin, "--gpg-home", keys)
        archive = ("--archive", work / "checkpoint.gpg", "--signer", key)
        sealed = json.loads(run(*command, "create", *archive, "--recipient", key, "--database", DATABASE,
                                "--proofs", proof_root, "--wal-restore-point", "--wal-archive-dir", wal,
                                "--wal-archive-timeout", "20", env=source).stdout)
        assert sealed["deliveries"] == 1 and sealed["proofs"] == 1
        marker = sealed["wal_restore_point"]
        segment = wal / marker["file"]
        assert sha256(segment.read_bytes()).hexdigest() == marker["sha256"]
        restore = (*archive, "--work-dir", work)
        restore_proofs(command, source, restore, work / "wrong-primary", wal, "has not replayed the signed WAL")

        query(pg_bin, source, "INSERT INTO deliveries VALUES (2)")
        assert query(pg_bin, source, "SELECT count(*) FROM deliveries") == "2"
        started = monotonic()
        (recovered / "recovery.signal").touch()
        target = start_cluster(stack, pg_bin, recovered, recovery_socket, f"""
archive_mode = off
restore_command = 'cp "{wal}/%f" "%p"'
recovery_target_name = '{marker["name"]}'
recovery_target_action = 'pause'
""")
        for _ in range(80):
            if query(pg_bin, target, "SELECT pg_get_wal_replay_pause_state()") == "paused":
                break
            sleep(0.25)
        else:
            raise AssertionError("Recovery did not pause at the named checkpoint")
        assert query(pg_bin, target, "SELECT id FROM deliveries ORDER BY id") == "1"

        corrupted = work / "corrupted"
        corrupted.mkdir()
        altered = bytearray(segment.read_bytes())
        altered[len(altered) // 2] ^= 1
        (corrupted / segment.name).write_bytes(altered)
        destination = work / "restored-proofs"
        restore_proofs(command, target, restore, destination, corrupted, "differs from the signed digest")
        restored = restore_proofs(command, target, restore, destination, wal)
        assert restored == sealed
        assert (destination / relative_proof).read_bytes() == content
        print(f"Recovered the signed WAL checkpoint and its proof in {monotonic() - started:.2f}s. "
              "Rejected the primary and a modified segment before publishing proofs.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--pg-bin", type=Path, required=True, help="PostgreSQL server and client binary directory")
    rehearse(parser.parse_args().pg_bin)
