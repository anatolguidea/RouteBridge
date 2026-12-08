"""Protect the release scanner's advisory policy and exit codes."""

import hashlib
import importlib.util
from io import BytesIO
import json
from pathlib import Path
import tarfile
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch
from subprocess import CompletedProcess


spec = importlib.util.spec_from_file_location("security_check", Path(__file__).resolve().parents[1] / "infra" / "security-check.py")
security_check = importlib.util.module_from_spec(spec)
spec.loader.exec_module(security_check)


IMAGE_CONFIG = b'{"architecture":"amd64"}'
CONFIG_DIGEST = hashlib.sha256(IMAGE_CONFIG).hexdigest()
ALPINE_PACKAGE = {"name": "musl", "ecosystem": "Alpine:v3.24", "purl": "pkg:apk/alpine/musl@1"}


def save_archive(command, app_files=None):
    path = f"blobs/sha256/{CONFIG_DIGEST}"
    manifest = {"Config": path}
    members = {path: IMAGE_CONFIG}
    if app_files is not None:
        layer_output = BytesIO()
        with tarfile.open(fileobj=layer_output, mode="w:gz") as layer:
            for name, content in app_files.items():
                entry = tarfile.TarInfo(f"app/{name}")
                entry.size = len(content)
                layer.addfile(entry, BytesIO(content))
        manifest["Layers"] = ["layer.tar.gz"]
        members["layer.tar.gz"] = layer_output.getvalue()
    members["manifest.json"] = json.dumps([manifest]).encode()
    with tarfile.open(command[4], "w") as archive:
        for name, content in members.items():
            entry = tarfile.TarInfo(name)
            entry.size = len(content)
            archive.addfile(entry, BytesIO(content))
    return CompletedProcess(command, 0)


def native_files():
    owners = {
        "routebridge-optimize": "routebridge", "routebridge-optimizer": "routebridge",
        "lib/libortools.so.9": "ortools", "lib/libabsl_strings.so.1": "absl",
        "lib/libprotobuf.so.1": "protobuf", "lib/libre2.so.1": "re2",
    }
    header = b"\x7fELF\x02\x01" + bytes(12) + (62).to_bytes(2, "little")
    binaries = {file: header + file.encode() for file in owners}
    files = "".join(f"{file}\t{owners[file]}\t{hashlib.sha256(content).hexdigest()}\n"
                    for file, content in binaries.items())
    return {**binaries, "native-files.tsv": files.encode(),
            "sources.tsv": (security_check.ROOT / "optimizer/native/sources.tsv").read_bytes()}


def write_scan(command, status, package=ALPINE_PACKAGE, vulnerabilities=()):
    report = {"results": [{"packages": [{"package": package, "vulnerabilities": list(vulnerabilities)}]}]}
    output = Path(command[-1].split("=", 1)[1])
    output.write_text(json.dumps(report), encoding="utf-8")
    return CompletedProcess(command, status)


class RuntimeImageScan(unittest.TestCase):
    def test_advisories_in_any_image_are_a_release_failure(self):
        statuses = iter((0, 1, 0))

        def run(command, **_):
            if command[:3] == ["docker", "image", "save"]:
                self.assertEqual(command[5:7], ["--platform", "linux/amd64"])
                return save_archive(command)
            return write_scan(command, next(statuses))

        with TemporaryDirectory() as temporary, patch.object(security_check, "download_tool", return_value="osv-scanner"), \
                patch.object(security_check.subprocess, "run", side_effect=run):
            self.assertEqual(security_check.check_images(
                Path(temporary), ["api", "optimizer", "web"], image_platform="linux/amd64",
            ), 1)
        self.assertEqual(list(statuses), [])

    def test_evidence_names_the_scanned_config_and_preserves_advisories(self):
        advisories = [{"id": "CVE-2026-12345"}]

        def run(command, **_):
            if command[:3] == ["docker", "image", "save"]:
                return save_archive(command)
            self.assertIn("--format=json", command)
            self.assertIn("--all-packages", command)
            return write_scan(command, 1, vulnerabilities=advisories)

        with TemporaryDirectory() as temporary, patch.object(security_check, "download_tool", return_value="osv-scanner"), \
                patch.object(security_check.subprocess, "run", side_effect=run):
            scratch = Path(temporary)
            reports = scratch / "reports"
            self.assertEqual(security_check.check_images(
                scratch, ["registry.local/optimizer:release"], image_platform="linux/amd64", report_dir=reports,
            ), 1)
            self.assertEqual(json.loads((reports / "index.json").read_text()), {
                "platform": "linux/amd64", "status": 1, "images": [{
                    "image": "registry.local/optimizer:release", "config_digests": ["sha256:" + CONFIG_DIGEST],
                    "osv_exit_code": 1, "osv_report": "image-1.json",
                    "system_packages": {"covered": 1, "unscannable": 0},
                    "advisories": {"count": 1, "cve_ids": ["CVE-2026-12345"], "items": [
                        {"id": "CVE-2026-12345", "cve_ids": ["CVE-2026-12345"], "packages": ["musl@unknown"]},
                    ]},
                }],
            })
            report = json.loads((reports / "image-1.json").read_text())
            self.assertEqual(report["results"][0]["packages"][0]["vulnerabilities"], advisories)

    def test_advisory_summary_links_distro_reports_to_distinct_cves_and_binary_versions(self):
        upstream = "CVE-2026-98765"
        scan = {"results": [{"packages": [
            {"package": {"name": "expat", "os_package_name": "libexpat1", "version": "1.2-r3"},
             "vulnerabilities": [{"id": "CGA-1234-5678-9012", "upstream": [upstream, "GHSA-1234-5678-9012"]},
                                 {"id": "CGA-1234-5678-9013", "aliases": [upstream]}]},
            {"package": {"name": "expat", "version": "1.2-r4"},
             "vulnerabilities": [{"id": "CGA-1234-5678-9012", "upstream": [upstream]},
                                 {"id": "UBUNTU-CVE-2026-98766"},
                                 {"id": "GHSA-1234-5678-9014"}]},
        ]}]}
        self.assertEqual(security_check.advisory_summary(scan), {
            "count": 4, "cve_ids": [upstream, "CVE-2026-98766"], "items": [
                {"id": "CGA-1234-5678-9012", "cve_ids": [upstream], "packages": ["expat@1.2-r4", "libexpat1@1.2-r3"]},
                {"id": "CGA-1234-5678-9013", "cve_ids": [upstream], "packages": ["libexpat1@1.2-r3"]},
                {"id": "GHSA-1234-5678-9014", "cve_ids": [], "packages": ["expat@1.2-r4"]},
                {"id": "UBUNTU-CVE-2026-98766", "cve_ids": ["CVE-2026-98766"], "packages": ["expat@1.2-r4"]},
            ],
        })

    def test_success_status_with_unresolved_advisories_is_invalid(self):
        def run(command, **_):
            if command[:3] == ["docker", "image", "save"]:
                return save_archive(command)
            return write_scan(command, 0, vulnerabilities=[{"id": "CVE-2026-98765"}])

        with TemporaryDirectory() as temporary, patch.object(security_check, "download_tool", return_value="osv-scanner"), \
                patch.object(security_check.subprocess, "run", side_effect=run):
            self.assertEqual(security_check.check_images(Path(temporary), ["optimizer"]), 2)

    def test_unscannable_system_packages_block_release_even_when_osv_exits_zero(self):
        def run(command, **_):
            if command[:3] == ["docker", "image", "save"]:
                return save_archive(command)
            return write_scan(command, 0, package={
                "name": "glibc", "ecosystem": "", "purl": "pkg:rpm/hummingbird/glibc@2",
            })

        with TemporaryDirectory() as temporary, patch.object(security_check, "download_tool", return_value="osv-scanner"), \
                patch.object(security_check.subprocess, "run", side_effect=run):
            scratch = Path(temporary)
            reports = scratch / "reports"
            self.assertEqual(security_check.check_images(scratch, ["optimizer"], report_dir=reports), 2)
            index = json.loads((reports / "index.json").read_text())
            self.assertEqual(index["images"][0]["system_packages"], {"covered": 0, "unscannable": 1})

    def test_optimizer_requires_the_locked_versions_from_its_install_directory(self):
        expected = {"ortools==9.15", "typing-extensions==4.15"}

        def artifact(name, version, directory="/opt/routebridge/packages"):
            return {"source": {"type": "artifact", "path": f"{directory}/{name}-{version}.dist-info/METADATA"},
                    "packages": [{"package": {"name": name, "version": version, "ecosystem": "PyPI"}}]}

        system = {"source": {"type": "os", "path": "/lib/apk/db/installed"},
                  "packages": [{"package": ALPINE_PACKAGE}]}
        current = artifact("ortools", "9.15")
        lock_match = artifact("Typing_Extensions", "4.15")
        correct_outside = artifact("ortools", "9.15", "/usr/lib/python3.14/site-packages")
        cases = (
            ([current, lock_match, correct_outside], 0, 0, 2, [], []),
            ([current, lock_match], 1, 1, 2, [], []),
            ([lock_match, correct_outside], 0, 2, 1, ["ortools==9.15"], []),
            ([artifact("ortools", "9.16"), lock_match, correct_outside], 0, 2, 1, ["ortools==9.15"], ["ortools==9.16"]),
            ([current, lock_match, artifact("extra", "1")], 0, 2, 2, [], ["extra==1"]),
        )
        for artifacts, osv_status, status, covered, missing, unexpected in cases:
            with self.subTest(osv_status=osv_status, artifacts=artifacts):
                def run(command, **_):
                    if command[:3] == ["docker", "image", "save"]:
                        return save_archive(command)
                    output = Path(command[-1].split("=", 1)[1])
                    output.write_text(json.dumps({"results": [system, *artifacts]}), encoding="utf-8")
                    return CompletedProcess(command, osv_status)

                with (TemporaryDirectory() as temporary,
                      patch.object(security_check, "download_tool", return_value="osv-scanner"),
                      patch.object(security_check, "locked_optimizer_packages", return_value=expected),
                      patch.object(security_check.subprocess, "run", side_effect=run)):
                    scratch = Path(temporary)
                    reports = scratch / "reports"
                    self.assertEqual(security_check.check_images(
                        scratch, ["optimizer"], image_platform="linux/amd64", report_dir=reports,
                        optimizer_image="optimizer",
                    ), status)
                    index = json.loads((reports / "index.json").read_text())
                    self.assertEqual(index["images"][0]["optimizer_packages"], {
                        "expected": 2, "covered": covered, "missing": missing, "unexpected": unexpected,
                    })

    def test_optimizer_lock_excludes_windows_only_wheels_for_linux(self):
        packages = security_check.locked_optimizer_packages()
        self.assertTrue(any(package.startswith("ortools==") for package in packages))
        self.assertFalse(any(package.startswith("tzdata==") for package in packages))
        with self.assertRaises(ValueError):
            security_check.check_images(Path("."), ["web"], image_platform="linux/amd64", optimizer_image="optimizer")

    def test_native_optimizer_requires_exact_files_and_checks_all_source_commits(self):
        files = native_files()
        original = files["routebridge-optimize"]
        arm64 = original[:18] + (183).to_bytes(2, "little") + original[20:]
        mutations = (
            ({}, 0, 0),
            ({}, 1, 1),
            ({"routebridge-optimize": original + b"changed"}, 0, 2),
            ({"routebridge-optimize": arm64}, 0, 2),
            ({"lib/libunknown.so.1": original}, 0, 2),
            ({"sources.tsv": files["sources.tsv"] + b"\n"}, 0, 2),
        )
        for changes, flagged, status in mutations:
            with self.subTest(changes=tuple(changes), flagged=flagged):
                def run(command, **_):
                    if command[:3] == ["docker", "image", "save"]:
                        return save_archive(command, {**files, **changes})
                    return write_scan(command, 0)

                def query(request, **_):
                    expected = [{"commit": line.split("\t")[-1]} for line in files["sources.tsv"].decode().splitlines()]
                    self.assertEqual(json.loads(request.data), {"queries": expected})
                    return BytesIO(json.dumps({"results": [{}] * 6 + [
                        {"vulns": [{"id": "OSV-TEST-1"}]} if flagged else {},
                    ]}).encode())

                with (TemporaryDirectory() as temporary,
                      patch.object(security_check, "download_tool", return_value="osv-scanner"),
                      patch.object(security_check.subprocess, "run", side_effect=run),
                      patch.object(security_check, "urlopen", side_effect=query) as scan):
                    scratch = Path(temporary)
                    self.assertEqual(security_check.check_images(
                        scratch, ["optimizer"], image_platform="linux/amd64", report_dir=scratch,
                        native_optimizer_image="optimizer",
                    ), status)
                    if changes:
                        scan.assert_not_called()
                    else:
                        scan.assert_called_once()
                        report = json.loads((scratch / "index.json").read_text())["images"][0]["native_optimizer"]
                        self.assertEqual(report["verified_files"], 6)
                        self.assertEqual(report["source_advisory_count"], flagged)

    def test_scan_error_blocks_release_and_other_images_are_still_scanned(self):
        statuses = iter((127, 0))
        scanned = []

        def run(command, **_):
            if command[:3] == ["docker", "image", "save"]:
                if command[-1] == "missing":
                    return CompletedProcess(command, 1)
                scanned.append(command[-1])
                return save_archive(command)
            return write_scan(command, next(statuses))

        with TemporaryDirectory() as temporary, patch.object(security_check, "download_tool", return_value="osv-scanner"), \
                patch.object(security_check.subprocess, "run", side_effect=run):
            self.assertEqual(security_check.check_images(Path(temporary), ["missing", "optimizer", "web"]), 2)
        self.assertEqual(scanned, ["optimizer", "web"])
        self.assertEqual(list(statuses), [])

    def test_an_exception_must_name_one_advisory_and_have_an_expiry_and_reason(self):
        with TemporaryDirectory() as temporary:
            policy = Path(temporary) / "exceptions.toml"
            policy.write_text('[[IgnoredVulns]]\nid = "CVE-2026-12345"\neffectiveUntil = 2026-12-31\nreason = "Tracked mitigation"\n')
            self.assertEqual(security_check.image_exceptions(policy), [f"--config={policy.resolve()}"])
            valid = policy.read_text()
            for invalid in (valid.replace('effectiveUntil = 2026-12-31\n', ''), valid.replace('CVE-2026-12345', '*'),
                            valid + '\n[[PackageOverrides]]\nignore = true\n', valid * 2):
                policy.write_text(invalid)
                with self.assertRaises(ValueError):
                    security_check.image_exceptions(policy)
