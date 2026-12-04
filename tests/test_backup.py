"""Regression tests for the signed backup's ZIP stream and inventory checks."""

import hashlib
from io import BytesIO
import json
import unittest
from zipfile import ZipFile

from infra.backup import ArchiveStream, BackupError, DUMP, MANIFEST, fingerprints, proof_member, verify


def record(content):
    return {"sha256": hashlib.sha256(content).hexdigest(), "size": len(content)}


class BackupArchive(unittest.TestCase):
    def fixture(self, proof_content=b"Photo", erase_active=False):
        proof = {"tenant": "7f309447-c90e-4c2b-bed2-23bbeea78220",
                 "id": "f94c4c4f-aa7c-488b-94bd-5dee8504f9ec", **record(b"Photo")}
        catalog = {"tenants": 1, "proofs": [proof]}
        if erase_active:
            catalog["proof_erasures"] = [{"tenant": proof["tenant"], "id": proof["id"]}]
        data = BytesIO()
        with ZipFile(ArchiveStream(data), "w") as archive:
            with archive.open(DUMP, "w", force_zip64=True) as dump:
                dump.write(b"PGDMP test")
            archive.writestr(proof_member(proof), proof_content)
            archive.writestr(MANIFEST, json.dumps({"version": 1, "database": record(b"PGDMP test"), "catalog": catalog}))
        return data, catalog

    def test_archive_written_to_pipe_can_be_verified(self):
        data, catalog = self.fixture()
        with ZipFile(data) as archive:
            self.assertEqual(verify(archive), catalog)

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
