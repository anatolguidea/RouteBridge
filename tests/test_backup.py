"""Regression tests for the signed backup's ZIP stream and inventory checks."""

import hashlib
from io import BytesIO
import json
import os
from pathlib import Path
from tempfile import TemporaryDirectory
from types import SimpleNamespace
import unittest
from unittest.mock import patch
from uuid import uuid4
from zipfile import ZipFile

from infra.backup import (ArchiveStream, BackupError, DUMP, MANIFEST, database_snapshot, fingerprints, proof_member,
                          publish_backup_metrics, require_recovered_checkpoint, sql, verify, wait_for_archived_wal)


def record(content):
    return {"sha256": hashlib.sha256(content).hexdigest(), "size": len(content)}


class BackupArchive(unittest.TestCase):
    @staticmethod
    def fixture(proof_content=b"Photo", erase_active=False, captured_at=None, wal_restore_point=None):
        proof = {"tenant": "7f309447-c90e-4c2b-bed2-23bbeea78220",
                 "id": "f94c4c4f-aa7c-488b-94bd-5dee8504f9ec", **record(b"Photo")}
        catalog = {"tenants": 1, "proofs": [proof]}
        manifest = {"version": 1, "database": record(b"PGDMP test"), "catalog": catalog}
        if erase_active:
            catalog["proof_erasures"] = [{"tenant": proof["tenant"], "id": proof["id"]}]
        if captured_at is not None:
            manifest["captured_at"] = captured_at
            catalog["source_projections"] = {"pending": 2, "acknowledged": 1}
        if wal_restore_point is not None:
            manifest["wal_restore_point"] = wal_restore_point
        data = BytesIO()
        with ZipFile(ArchiveStream(data), "w") as archive:
            with archive.open(DUMP, "w", force_zip64=True) as dump:
                dump.write(b"PGDMP test")
            archive.writestr(proof_member(proof), proof_content)
            archive.writestr(MANIFEST, json.dumps(manifest))
        return data, catalog

    def test_archive_written_to_pipe_can_be_verified(self):
        data, catalog = self.fixture()
        with ZipFile(data) as archive:
            self.assertEqual(verify(archive), catalog)

    def test_snapshot_timestamp_and_projection_inventory_survive_verification(self):
        timestamp = "2026-12-07T00:21:00+02:00"
        data, catalog = self.fixture(captured_at=timestamp)
        with ZipFile(data) as archive:
            self.assertEqual(verify(archive), {**catalog, "captured_at": timestamp})

    def test_snapshot_timestamp_requires_a_timezone(self):
        data, _ = self.fixture(captured_at="2026-12-07T00:21:00")
        with ZipFile(data) as archive, self.assertRaisesRegex(BackupError, "time zone"):
            verify(archive)

    def test_manifest_validates_optional_wal_restore_point(self):
        marker = {"name": "routebridge_" + "a" * 32, "lsn": "0/123A", "file": "0" * 23 + "3",
                  "system_id": "12345678901234567890"}
        data, catalog = self.fixture(wal_restore_point=marker)
        with ZipFile(data) as archive:
            self.assertEqual(verify(archive), {**catalog, "wal_restore_point": marker})
        for key, value in {"name": "previous", "lsn": "0/garbled", "file": "0" * 23, "system_id": 12}.items():
            with self.subTest(key=key):
                data, _ = self.fixture(wal_restore_point={**marker, key: value})
                with ZipFile(data) as archive, self.assertRaisesRegex(BackupError, "Invalid WAL restore point"):
                    verify(archive)
        data, _ = self.fixture(wal_restore_point={**marker, "size_bytes": 3 * 2**20})
        with ZipFile(data) as archive, self.assertRaisesRegex(BackupError, "Invalid WAL segment size"):
            verify(archive)
        sealed = {**marker, "size_bytes": 2**20, "sha256": "a" * 64}
        data, catalog = self.fixture(wal_restore_point=sealed)
        with ZipFile(data) as archive:
            self.assertEqual(verify(archive), {**catalog, "wal_restore_point": sealed})
        for invalid in ({**marker, "sha256": "a" * 64}, {**sealed, "sha256": "partial"}):
            with self.subTest(marker=invalid):
                data, _ = self.fixture(wal_restore_point=invalid)
                with ZipFile(data) as archive, self.assertRaisesRegex(BackupError, "Invalid WAL segment digest"):
                    verify(archive)

    def test_metrics_use_the_signed_capture_time_and_preserve_last_completed_check(self):
        contents = bytes(2**20)
        marker = {"name": "routebridge_" + "a" * 32, "lsn": "0/123A", "file": "0" * 23 + "3",
                  "system_id": "12345678901234567890", "size_bytes": len(contents),
                  "sha256": hashlib.sha256(contents).hexdigest()}
        catalog = {"captured_at": "2026-12-07T01:00:00+01:00", "wal_restore_point": marker}
        with TemporaryDirectory() as temporary:
            directory = Path(temporary)
            output = directory / "routebridge.prom"
            wal = directory / marker["file"]
            publish_backup_metrics(output, catalog)
            logical = output.read_text()
            self.assertIn("routebridge_backup_capture_timestamp_seconds 1796601600.000000\n", logical)
            self.assertNotIn("wal_checkpoint", logical)
            with self.assertRaisesRegex(BackupError, "is missing"):
                publish_backup_metrics(output, catalog, directory)
            wal.write_bytes(b"partial segment")
            with self.assertRaisesRegex(BackupError, "incomplete"):
                publish_backup_metrics(output, catalog, directory)
            wal.write_bytes(contents)
            publish_backup_metrics(output, catalog, directory)
            correct = output.read_text()
            self.assertIn("routebridge_backup_wal_checkpoint_timestamp_seconds 1796601600.000000\n", correct)
            self.assertNotIn(marker["system_id"], correct)
            self.assertNotIn(marker["sha256"], correct)
            with wal.open("r+b") as corrupted:
                corrupted.write(b"x")
            self.assertEqual(wal.stat().st_size, len(contents))
            with self.assertRaisesRegex(BackupError, "differs from the signed digest"):
                publish_backup_metrics(output, catalog, directory)
            self.assertEqual(output.read_text(), correct)
            self.assertCountEqual(directory.iterdir(), [output, wal])

    def test_legacy_wal_point_cannot_publish_a_verified_digest_metric(self):
        marker = {"name": "routebridge_" + "a" * 32, "lsn": "0/123A", "file": "0" * 23 + "3",
                  "system_id": "12345678901234567890", "size_bytes": 2**20}
        data, _ = self.fixture(captured_at="2026-12-07T01:00:00+01:00", wal_restore_point=marker)
        with ZipFile(data) as archive, TemporaryDirectory() as temporary:
            catalog = verify(archive)
            directory = Path(temporary)
            output = directory / "routebridge.prom"
            with self.assertRaisesRegex(BackupError, "no signed WAL segment digest"):
                publish_backup_metrics(output, catalog, directory)
            self.assertFalse(output.exists())

    def test_checkpoint_rotation_waits_for_archive_with_a_deadline(self):
        args = SimpleNamespace(wal_archive_dir=Path("archive"), wal_archive_timeout=2)
        marker = {"file": "0" * 23 + "3", "size_bytes": 2**20}
        with (patch("infra.backup.sql") as query, patch("infra.backup.time.monotonic", side_effect=[10, 11]),
              patch("infra.backup.time.sleep") as pause, patch("infra.backup.read_wal_digest",
                    side_effect=[FileNotFoundError, "a" * 64]) as segment):
            self.assertEqual(wait_for_archived_wal(args, marker), "a" * 64)
            query.assert_called_once_with(args, "SELECT pg_switch_wal()")
            pause.assert_called_once_with(1)
            self.assertEqual(segment.call_count, 2)
        with (patch("infra.backup.sql"), patch("infra.backup.time.monotonic", side_effect=[10, 12]),
              patch("infra.backup.read_wal_digest", side_effect=FileNotFoundError)):
            with self.assertRaisesRegex(BackupError, "not archived before the timeout"):
                wait_for_archived_wal(args, marker)

    def test_proof_only_restore_requires_the_signed_checkpoint(self):
        with self.assertRaisesRegex(BackupError, "no signed WAL restore point"):
            require_recovered_checkpoint(None, {})
        marker = {"name": "routebridge_" + "b" * 32, "lsn": "0/1234", "file": "0" * 23 + "3",
                  "system_id": "12345678901234567890"}
        with patch("infra.backup.sql", return_value="f") as query:
            with self.assertRaisesRegex(BackupError, "has not replayed"):
                require_recovered_checkpoint(None, {"wal_restore_point": marker})
            statement = query.call_args.args[1]
            self.assertIn("pg_get_wal_replay_pause_state() = 'paused'", statement)
            self.assertIn("pg_last_wal_replay_lsn() = '0/1234'::pg_lsn", statement)

    def test_valid_zip_with_replaced_proof_fails_manifest_verification(self):
        data, _ = self.fixture(b"Other")
        with ZipFile(data) as archive, self.assertRaisesRegex(BackupError, "Digest mismatch"):
            verify(archive)

    def test_proof_cannot_be_both_erased_and_restorable(self):
        data, _ = self.fixture(erase_active=True)
        with ZipFile(data) as archive, self.assertRaisesRegex(BackupError, "erasure inventory conflicts"):
            verify(archive)

    def test_signing_subkey_and_its_primary_have_valid_fingerprints(self):
        primary, subkey = "A" * 40, "B" * 40
        status = f"[GNUPG:] VALIDSIG {subkey} 2026-12-04 1796330930 0 4 0 1 10 00 {primary}\n"
        self.assertEqual(fingerprints(status.encode("ascii")), {primary, subkey})


@unittest.skipUnless(os.environ.get("RB_TEST_BILLING_PSQL"), "Set an isolated PostgreSQL client for the snapshot probe")
class BackupDatabaseSnapshot(unittest.TestCase):
    def test_concurrent_write_does_not_change_the_exported_snapshot(self):
        args = SimpleNamespace(database="routebridge")
        table = "rb_snapshot_test_" + uuid4().hex
        with patch("infra.backup.pg", side_effect=lambda args, tool, *options: [os.environ["RB_TEST_BILLING_PSQL"], *options]):
            sql(args, f"CREATE TABLE public.{table} (revision integer); INSERT INTO public.{table} VALUES (1)")
            try:
                with database_snapshot(args, f"SELECT to_jsonb(snapshot_row) FROM public.{table} snapshot_row") as captured:
                    self.assertEqual(captured["catalog"], {"revision": 1})
                    sql(args, f"UPDATE public.{table} SET revision=2")
                    self.assertEqual(sql(args, f"SELECT revision FROM public.{table}"), "2")
                    snapshot = captured["snapshot"]
                    self.assertRegex(snapshot, r"\A[0-9A-F-]+\Z")
                    imported = sql(args, f"""
                        BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;
                        SET TRANSACTION SNAPSHOT '{snapshot}';
                        SELECT revision FROM public.{table};
                        COMMIT;
                    """)
                    self.assertEqual(imported, "1")
            finally:
                sql(args, f"DROP TABLE public.{table}")
