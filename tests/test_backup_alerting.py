"""Verify backup notification delivery using the shipped rules and a loopback receiver."""

from contextlib import ExitStack
from datetime import datetime, timezone
import hashlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
from queue import Empty, Queue
from socket import socket
import subprocess
import sys
from tempfile import TemporaryDirectory
from threading import Thread
from time import monotonic
import unittest
from urllib.request import urlopen

import test_backup


ROOT = Path(__file__).resolve().parents[1]
ALERT = "RouteBridgeWalCheckpointStale"
WAL_NAME = "000000010000000000000003"
TOOLS = os.environ.get("RB_BACKUP_ALERT_TOOLS_DIR")


def unused_addresses():
    with ExitStack() as listeners:
        ports = []
        for _ in range(3):
            listener = listeners.enter_context(socket())
            listener.bind(("127.0.0.1", 0))
            ports.append(listener.getsockname()[1])
        return [f"127.0.0.1:{port}" for port in ports]


def stop(process):
    if process.poll() is not None:
        return
    process.terminate()
    try:
        process.wait(5)
    except subprocess.TimeoutExpired:
        process.kill()
        process.wait()


@unittest.skipUnless(TOOLS, "Set RB_BACKUP_ALERT_TOOLS_DIR to node_exporter, prometheus, and alertmanager")
class BackupAlertDelivery(unittest.TestCase):
    def test_corrupt_wal_keeps_the_alert_until_a_verified_checkpoint(self):
        events = Queue()

        class Receiver(BaseHTTPRequestHandler):
            def do_POST(self):
                if self.path != "/backup-alerts":
                    self.send_error(404)
                    return
                self.connection.settimeout(3)
                message = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
                events.put(message)
                self.send_response(200)
                self.end_headers()

            def log_message(self, *_):
                pass

        # Keep the GnuPG socket path short on macOS and long CI workdirs.
        with ExitStack() as resources:
            scratch = Path(resources.enter_context(TemporaryDirectory(prefix="rb-alert-", dir="/tmp")))
            textfiles = scratch / "metrics"
            textfiles.mkdir()
            metrics = textfiles / "routebridge-backup.prom"
            wal = scratch / "wal"
            wal.mkdir()
            archive = scratch / "backup.gpg"
            resources.callback(subprocess.run, ["gpgconf", "--homedir", scratch / "gpg", "--kill", "gpg-agent"],
                               check=True, timeout=10)
            signer, segment, capture = self.make_backup(scratch, archive)
            wal_file = wal / WAL_NAME
            verify = [sys.executable, ROOT / "infra/backup.py", "--gpg-home", scratch / "gpg", "verify",
                      "--signer", signer, "--archive", archive, "--work-dir", scratch, "--metrics-file", metrics]

            subprocess.run(verify, check=True, capture_output=True, timeout=20)
            last_verified = metrics.read_bytes()
            self.assertIn(f"routebridge_backup_capture_timestamp_seconds {capture:.6f}".encode(), last_verified)
            self.assertNotIn(b"routebridge_backup_wal_checkpoint_timestamp_seconds", last_verified)

            receiver = resources.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), Receiver))
            Thread(target=receiver.serve_forever, daemon=True).start()
            resources.callback(receiver.shutdown)
            collector, manager, prometheus = unused_addresses()
            receiver_url = f"http://127.0.0.1:{receiver.server_port}/backup-alerts"
            self.write_configs(scratch, collector, manager, receiver_url)
            processes = []

            def start(name, *options):
                log_path = scratch / f"{name}.log"
                with log_path.open("wb") as log:
                    process = subprocess.Popen([Path(TOOLS).resolve() / name, *options], stdout=log, stderr=log, cwd=scratch)
                resources.callback(stop, process)
                processes.append((process, log_path))

            start("node_exporter", f"--web.listen-address={collector}", "--collector.disable-defaults",
                  "--collector.textfile", f"--collector.textfile.directory={textfiles}")
            start("alertmanager", f"--web.listen-address={manager}", "--cluster.listen-address=",
                  "--config.file=alertmanager.yml", "--storage.path=alert-state")
            start("prometheus", f"--web.listen-address={prometheus}", "--config.file=prometheus.yml",
                  "--storage.tsdb.path=prom-data", "--rules.alert.resend-delay=1s")

            firing = self.delivery(events, processes, "firing")
            self.assertEqual(firing["labels"]["instance"], collector)
            self.assertEqual(firing["labels"]["severity"], "critical")
            self.assertEqual(firing["labels"]["wal_required"], "true")
            self.assertTrue(firing["annotations"]["summary"])

            wal_file.write_bytes(b"x" + segment[1:])
            check_wal = [*verify, "--wal-archive-dir", wal]
            invalid = subprocess.run(check_wal, capture_output=True, text=True, timeout=20)
            self.assertNotEqual(invalid.returncode, 0)
            self.assertIn("differs from the signed digest", invalid.stderr)
            self.assertEqual(metrics.read_bytes(), last_verified)
            with urlopen(f"http://{prometheus}/api/v1/alerts", timeout=3) as response:
                states = {alert["labels"]["alertname"]: alert["state"] for alert in json.load(response)["data"]["alerts"]}
            self.assertEqual(states[ALERT], "firing")

            wal_file.write_bytes(segment)
            subprocess.run(check_wal, check=True, capture_output=True, timeout=20)
            verified = metrics.read_text()
            self.assertIn(f"routebridge_backup_wal_checkpoint_timestamp_seconds {capture:.6f}", verified)
            resolved = self.delivery(events, processes, "resolved")
            self.assertEqual(resolved["fingerprint"], firing["fingerprint"])

    @staticmethod
    def make_backup(scratch, archive):
        home = scratch / "gpg"
        home.mkdir(mode=0o700)
        gpg = ["gpg", "--no-options", "--batch", "--homedir", home]

        def run(*args, **options):
            return subprocess.run([*gpg, *args], check=True, capture_output=True, timeout=20, **options)

        segment = bytes(2**20)
        marker = {"name": "routebridge_" + "a" * 32, "lsn": "0/1234", "file": WAL_NAME,
                  "system_id": "12345678901234567890", "size_bytes": len(segment),
                  "sha256": hashlib.sha256(segment).hexdigest()}
        captured = datetime.now(timezone.utc)
        data, _ = test_backup.BackupArchive.fixture(captured_at=captured.isoformat(), wal_restore_point=marker)
        run("--pinentry-mode", "loopback", "--passphrase", "", "--quick-generate-key",
            "RouteBridge Alerting Fixture", "ed25519", "sign", "1d")
        fingerprints = run("--with-colons", "--list-secret-keys", text=True).stdout
        signer = next(line.split(":")[9] for line in fingerprints.splitlines() if line.startswith("fpr:"))
        run("--pinentry-mode", "loopback", "--passphrase", "", "--quick-add-key", signer, "cv25519", "encr", "1d")
        run("--trust-model", "always", "--recipient", signer, "--local-user", signer, "--output", archive,
            "--sign", "--encrypt", input=data.getvalue())
        return signer, segment, captured.timestamp()

    @staticmethod
    def write_configs(scratch, collector, manager, receiver_url):
        (scratch / "alertmanager.yml").write_text(json.dumps({
            "route": {"receiver": "backup-probe", "group_by": ["alertname", "instance"],
                      "group_wait": "0s", "group_interval": "1s", "repeat_interval": "1m"},
            "receivers": [{"name": "backup-probe", "webhook_configs": [{"url": receiver_url, "send_resolved": True}]}],
        }), encoding="utf-8")
        (scratch / "prometheus.yml").write_text(json.dumps({
            "global": {"scrape_interval": "1s", "evaluation_interval": "1s", "scrape_timeout": "900ms"},
            "rule_files": [str(ROOT / "infra/prometheus-rules.yml")],
            "alerting": {"alertmanagers": [{"static_configs": [{"targets": [manager]}]}]},
            "scrape_configs": [{"job_name": "routebridge-backup", "static_configs": [
                {"targets": [collector], "labels": {"wal_required": "true"}},
            ]}],
        }), encoding="utf-8")

    def delivery(self, events, processes, status):
        deadline = monotonic() + 35
        while monotonic() < deadline:
            for process, log in processes:
                if process.poll() is not None:
                    self.fail(f"{log.stem} stopped with {process.returncode}\n{log.read_text()[-4000:]}")
            try:
                message = events.get(timeout=0.5)
            except Empty:
                continue
            for alert in message["alerts"]:
                if alert["labels"]["alertname"] == ALERT and alert["status"] == status:
                    self.assertEqual(message["receiver"], "backup-probe")
                    return alert
        self.fail(f"Alertmanager did not deliver {ALERT} as {status}")
