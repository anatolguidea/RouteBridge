"""Check the approved Compose release and optionally verify its deployed containers."""

import argparse
from ipaddress import ip_address
import json
from pathlib import Path
import re
import subprocess


SERVICE_IMAGES = {
    "migrate": "RB_API_IMAGE",
    "api": "RB_API_IMAGE",
    "optimizer": "RB_OPTIMIZER_IMAGE",
    "web": "RB_WEB_IMAGE",
}
DIGEST_REFERENCE = re.compile(r"[a-z0-9.-]+(?::[0-9]+)?(?:/[a-z0-9._-]+)+@sha256:[a-f0-9]{64}")
IMAGE_ID = re.compile(r"sha256:[a-f0-9]{64}")
CONTAINER_ID = re.compile(r"[a-f0-9]{64}")
API_ENVIRONMENT = {
    "RB_DEMO": "false",
    "RB_COOKIE_SECURE": "true",
    "RB_REQUIRE_ADMIN_MFA": "true",
    "SPRING_FLYWAY_ENABLED": "false",
}
INGRESS_VARIABLE = "RB_INGRESS_PROXY_IP"
INSPECT_ENVIRONMENT = (*API_ENVIRONMENT, INGRESS_VARIABLE)
INSPECT_CONTAINER = "\t".join(("{{.Id}}", "{{.Image}}", "{{.State.Status}}", "{{.State.ExitCode}}",
    '{{with index .State "Health"}}{{.Status}}{{end}}', '{{index .Config.Labels "com.docker.compose.oneoff"}}'))
INSPECT_CONTAINER += ('{{range .Config.Env}}{{$name := index (split . "=") 0}}{{if or '
    + " ".join(f'(eq $name "{name}")' for name in INSPECT_ENVIRONMENT)
    + "}}\t{{json .}}{{end}}{{end}}")


def release_images(manifest):
    required = set(SERVICE_IMAGES.values())
    images = {}
    for line in manifest.read_text(encoding="utf-8").splitlines():
        if not line.strip():
            continue
        name, _, image = line.partition("=")
        if name not in required or name in images or not DIGEST_REFERENCE.fullmatch(image):
            raise ValueError("The release manifest contains an invalid or duplicate image reference.")
        images[name] = image
    if images.keys() != required:
        raise ValueError("The release manifest must contain the API, optimizer and web image digests.")
    return images


def docker_output(*arguments, error):
    resolved = subprocess.run(["docker", *arguments], check=False, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
    if resolved.returncode:
        raise ValueError(error)
    return resolved.stdout


def verify_api_environment(environment, location):
    environment = environment if isinstance(environment, dict) else {}
    invalid = [name for name, expected in API_ENVIRONMENT.items() if environment.get(name) != expected]
    if invalid:
        raise ValueError(f"{location} API settings differ from the release requirements: {', '.join(invalid)}.")


def verify_configuration(manifest, compose_options):
    images = release_images(manifest)
    resolved = docker_output("compose", *compose_options, "config", "--format", "json",
                              error="Docker Compose could not resolve the release configuration.")
    try:
        services = json.loads(resolved)["services"]
    except (KeyError, TypeError, ValueError) as error:
        raise ValueError("Docker Compose did not return a valid service configuration.") from error
    if not isinstance(services, dict):
        raise ValueError("Docker Compose did not return a valid service configuration.")
    mismatches = []
    for name, variable in SERVICE_IMAGES.items():
        service = services.get(name)
        if (not isinstance(service, dict) or service.get("image") != images[variable] or "build" in service
                or service.get("platform", "linux/amd64") != "linux/amd64"):
            mismatches.append(name)
    if mismatches:
        raise ValueError(f"Services differ from the approved linux/amd64 release configuration: {', '.join(mismatches)}.")
    verify_api_environment(services["api"].get("environment"), "Configured")
    environment = services["web"].get("environment")
    ingress = environment.get(INGRESS_VARIABLE) if isinstance(environment, dict) else None
    error = "RB_INGRESS_PROXY_IP must be the literal IPv4 or IPv6 address of the trusted TLS proxy."
    if not isinstance(ingress, str) or "%" in ingress:
        raise ValueError(error)
    try:
        address = ip_address(ingress)
    except ValueError:
        raise ValueError(error) from None
    if address.is_unspecified or address.is_multicast or ingress == "255.255.255.255":
        raise ValueError(error)
    return images, address


def deployed_containers(service, compose_options):
    error = f"Could not inspect the deployed Compose service {service}."
    listed = docker_output("compose", *compose_options, "ps", "--all", "--quiet", service, error=error)
    try:
        ids = listed.decode("ascii").splitlines()
        if any(not CONTAINER_ID.fullmatch(container_id) for container_id in ids) or len(ids) != len(set(ids)):
            raise ValueError
        if not ids:
            return []
        inspected = docker_output("container", "inspect", "--format", INSPECT_CONTAINER, *ids, error=error)
        rows = [line.split("\t") for line in inspected.decode("utf-8").splitlines()]
        if sorted(row[0] for row in rows) != sorted(ids):
            raise ValueError
        deployed = []
        for _, image, status, exit_code, health, oneoff, *entries in rows:
            if oneoff.lower() == "true":
                continue
            environment = {}
            for entry in entries:
                name, value = json.loads(entry).split("=", 1)
                if name not in INSPECT_ENVIRONMENT or name in environment:
                    raise ValueError
                environment[name] = value
            deployed.append((image, status, exit_code, health, environment))
        return deployed
    except (AttributeError, ValueError) as cause:
        raise ValueError(error) from cause


def verify_running(manifest, compose_options, api_replicas=None):
    images, ingress = verify_configuration(manifest, compose_options)
    image_ids = {}
    for name, reference in images.items():
        error = f"The approved image for {name} is not available locally as linux/amd64."
        found = docker_output("image", "inspect", "--format", "{{.Id}}\t{{.Os}}/{{.Architecture}}", reference, error=error)
        try:
            image_id, platform = found.decode("ascii").strip().split("\t")
        except ValueError as cause:
            raise ValueError(error) from cause
        if platform != "linux/amd64" or not IMAGE_ID.fullmatch(image_id):
            raise ValueError(error)
        image_ids[name] = image_id

    counts = {}
    for service, variable in SERVICE_IMAGES.items():
        containers = deployed_containers(service, compose_options)
        counts[service] = len(containers)
        if service == "api" and api_replicas is not None and len(containers) != api_replicas:
            raise ValueError(f"Compose service api must have {api_replicas} deployed containers. Found {len(containers)}.")
        if not containers:
            raise ValueError(f"Compose service {service} has no deployed containers.")
        for image, status, exit_code, health, environment in containers:
            if image != image_ids[variable]:
                raise ValueError(f"Deployed service {service} differs from the approved image.")
            if service == "migrate":
                if status != "exited" or exit_code != "0":
                    raise ValueError("Deployed migrate service must have completed successfully.")
            elif status != "running":
                raise ValueError(f"Deployed service {service} must be running.")
            elif (health or service in ("optimizer", "web")) and health != "healthy":
                raise ValueError(f"Deployed service {service} must report a healthy status.")
            if service == "api":
                verify_api_environment(environment, "Deployed")
            if service == "web":
                try:
                    current = ip_address(environment.get(INGRESS_VARIABLE, ""))
                except ValueError:
                    current = None
                if current != ingress:
                    raise ValueError("Deployed web service differs from the configured TLS proxy address.")
    return counts


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("manifest", type=Path)
    parser.add_argument("--env-file", action="append", default=[])
    parser.add_argument("-f", "--file", action="append", required=True)
    parser.add_argument("-p", "--project-name")
    parser.add_argument("--running", action="store_true", help="also verify the existing Compose containers")
    parser.add_argument("--api-replicas", type=int, help="require this number of API replicas when checking a deployment")
    args = parser.parse_args()
    if args.api_replicas is not None and (not args.running or args.api_replicas < 1):
        parser.error("--api-replicas requires --running and a positive replica count")
    options = []
    for file in args.env_file:
        options.extend(["--env-file", file])
    for file in args.file:
        options.extend(["--file", file])
    if args.project_name:
        options.extend(["--project-name", args.project_name])
    try:
        if args.running:
            counts = verify_running(args.manifest, options, args.api_replicas)
        else:
            verify_configuration(args.manifest, options)
            counts = None
    except OSError:
        parser.exit(1, "Could not read the release manifest or run Docker Compose.\n")
    except ValueError as error:
        parser.exit(1, f"{error}\n")
    if counts is None:
        print("The Compose images and security settings match the release requirements.")
    else:
        deployed = ", ".join(f"{service}={count}" for service, count in counts.items())
        print(f"The deployed containers match the approved release images and security settings ({deployed}).")


if __name__ == "__main__":
    main()
