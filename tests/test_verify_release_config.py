"""Verify that staging and production use the approved image references."""

import importlib.util
import json
from pathlib import Path
from subprocess import CompletedProcess
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch


script = Path(__file__).resolve().parents[1] / "infra" / "verify-release-config.py"
spec = importlib.util.spec_from_file_location("verify_release_config", script)
release_config = importlib.util.module_from_spec(spec)
spec.loader.exec_module(release_config)

IMAGES = {f"RB_{component.upper()}_IMAGE": f"ghcr.io/team/routebridge-{component}@sha256:{digit * 64}"
          for component, digit in (("api", "1"), ("optimizer", "2"), ("web", "3"))}
MANIFEST = "".join(f"{name}={reference}\n" for name, reference in IMAGES.items())
API_SETTINGS = {"RB_DEMO": "false", "RB_COOKIE_SECURE": "true", "RB_REQUIRE_ADMIN_MFA": "true",
                "SPRING_FLYWAY_ENABLED": "false"}


class ReleaseConfiguration(unittest.TestCase):
    def setUp(self):
        temporary = TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.manifest = Path(temporary.name) / "routebridge-release.env"
        self.manifest.write_text(MANIFEST, encoding="utf-8")
        self.services = {name: {"image": IMAGES[image]} for name, image in release_config.SERVICE_IMAGES.items()}
        self.services["web"]["environment"] = {"RB_INGRESS_PROXY_IP": "192.0.2.10"}
        self.services["api"]["environment"] = API_SETTINGS.copy()

    def resolve(self, options=()):
        rendered = json.dumps({"services": self.services}).encode()
        with patch.object(release_config.subprocess, "run", return_value=CompletedProcess([], 0, stdout=rendered)) as run:
            release_config.verify_configuration(self.manifest, options)
        return run.call_args.args[0]

    def test_matches_all_four_services_in_resolved_compose(self):
        options = ["--env-file", "staging.env", "-f", "compose.release.yml", "-f", "site.yml"]
        self.assertEqual(self.resolve(options), ["docker", "compose", *options, "config", "--format", "json"])

    def test_rejects_mutable_and_different_digests_including_migration(self):
        self.services["migrate"]["image"] = "ghcr.io/team/routebridge-api:latest"
        self.services["web"]["image"] = IMAGES["RB_OPTIMIZER_IMAGE"]
        with self.assertRaisesRegex(ValueError, r"migrate, web\.$"):
            self.resolve()

    def test_rejects_build_overrides_wrong_platform_and_missing_services(self):
        self.services["optimizer"]["build"] = {"context": "."}
        self.services["web"]["platform"] = "linux/arm64"
        self.services.pop("api")
        with self.assertRaisesRegex(ValueError, r"api, optimizer, web\.$"):
            self.resolve()

    def test_accepts_a_single_ipv6_ingress_address(self):
        self.services["web"]["environment"]["RB_INGRESS_PROXY_IP"] = "2001:db8::2"
        self.resolve()

    def test_rejects_security_overrides_in_the_resolved_api_configuration(self):
        for setting, value in API_SETTINGS.items():
            with self.subTest(setting=setting):
                self.services["api"]["environment"][setting] = "secret-canary"
                with self.assertRaisesRegex(ValueError, rf"API.*{setting}\.$"):
                    self.resolve()
                self.services["api"]["environment"][setting] = value

    def test_rejects_ambiguous_or_missing_ingress_without_echoing_configuration(self):
        for address in (None, "0.0.0.0", "::", "255.255.255.255", "224.0.0.1", "fe80::1%eth0",
                        "192.0.2.0/24", "192.0.2.10 192.0.2.11", "secret-canary.example"):
            with self.subTest(address=address):
                self.services["web"]["environment"]["RB_INGRESS_PROXY_IP"] = address
                with self.assertRaisesRegex(ValueError, r"^RB_INGRESS_PROXY_IP must be the literal IPv4 or IPv6 address of the trusted TLS proxy\.$"):
                    self.resolve()

    def test_rejects_bad_artifacts_before_invoking_compose(self):
        for manifest in (MANIFEST.split("\n", 1)[1], MANIFEST * 2,
                         MANIFEST.replace("@sha256:" + "2" * 64, ":latest"), MANIFEST + "OTHER_VAR=canary\n"):
            with self.subTest(manifest=manifest), patch.object(release_config.subprocess, "run") as run:
                self.manifest.write_text(manifest, encoding="utf-8")
                with self.assertRaisesRegex(ValueError, "release manifest"):
                    release_config.verify_configuration(self.manifest, [])
                run.assert_not_called()

    def test_compose_failure_keeps_configuration_content_out_of_errors(self):
        result = CompletedProcess([], 1, stdout=b"secret canary", stderr=b"secret canary")
        with patch.object(release_config.subprocess, "run", return_value=result):
            with self.assertRaisesRegex(ValueError, r"^Docker Compose could not resolve the release configuration\.$"):
                release_config.verify_configuration(self.manifest, [])

    def verify_running(self, modifications=None, replicas=2):
        image_ids = {name: "sha256:" + digit * 64 for name, digit in zip(IMAGES, "abc")}
        containers = {}
        for number, service in enumerate(("migrate", "api", "api", "optimizer", "web"), 1):
            service_id = str(number) * 64
            containers[service_id] = {
                "service": service, "image": image_ids[release_config.SERVICE_IMAGES[service]],
                "status": "exited" if service == "migrate" else "running", "exit_code": 0,
                "health": "healthy" if service in ("optimizer", "web") else "",
                "env": API_SETTINGS.copy() if service == "api" else self.services[service].get("environment", {}),
            }
        if modifications:
            modifications(containers)
        options = ["-f", "compose.release.yml", "-p", "staging"]

        def response(command, **kwargs):
            if command == ["docker", "compose", *options, "config", "--format", "json"]:
                return CompletedProcess(command, 0, stdout=json.dumps({"services": self.services}).encode())
            if command[1:3] == ["image", "inspect"]:
                variable = next(name for name, reference in IMAGES.items() if command[-1] == reference)
                return CompletedProcess(command, 0, stdout=f"{image_ids[variable]}\tlinux/amd64\n".encode())
            if command[:2 + len(options)] == ["docker", "compose", *options]:
                service = command[-1]
                self.assertEqual(command[-4:-1], ["ps", "--all", "--quiet"])
                ids = [key for key, item in containers.items() if item["service"] == service]
                return CompletedProcess(command, 0, stdout="\n".join(ids).encode())
            self.assertEqual(command[1:4], ["container", "inspect", "--format"])
            rows = []
            for container_id in command[5:]:
                item = containers[container_id]
                entries = [json.dumps(f"{name}={value}") for name, value in item["env"].items()]
                rows.append("\t".join([container_id, item["image"], item["status"], str(item["exit_code"]),
                                       item["health"], item.get("oneoff", "False"), *entries]))
            return CompletedProcess(command, 0, stdout="\n".join(rows).encode())

        with patch.object(release_config.subprocess, "run", side_effect=response):
            return release_config.verify_running(self.manifest, options, replicas)

    def test_verifies_the_running_project_and_ignores_one_off_containers(self):
        def add_one_off(containers):
            containers["6" * 64] = {**containers["2" * 64], "status": "exited", "oneoff": "True"}

        self.assertEqual(self.verify_running(add_one_off), {"migrate": 1, "api": 2, "optimizer": 1, "web": 1})

    def test_rejects_running_image_or_settings_drift_even_with_an_approved_compose_file(self):
        for container_id, change, message in (
            ("3", {"image": "sha256:" + "d" * 64}, r"api.*image"),
            ("2", {"env": {**API_SETTINGS, "RB_COOKIE_SECURE": "false"}}, r"API.*RB_COOKIE_SECURE"),
            ("5", {"env": {"RB_INGRESS_PROXY_IP": "private-value"}}, r"web.*TLS proxy address"),
            ("4", {"health": "unhealthy"}, r"optimizer.*healthy"),
            ("1", {"exit_code": 1}, r"migrate.*success"),
        ):
            with self.subTest(container=container_id, change=change):
                with self.assertRaisesRegex(ValueError, message) as error:
                    self.verify_running(lambda containers: containers[container_id * 64].update(change))
                self.assertNotIn("private-value", str(error.exception))

    def test_rejects_a_missing_api_replica(self):
        with self.assertRaisesRegex(ValueError, r"api.*2.*1"):
            self.verify_running(lambda containers: containers.pop("3" * 64))
