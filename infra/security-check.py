"""Run the release checks against the source and the resolved dependencies."""

import argparse
from datetime import date
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import platform
import re
import shutil
import subprocess
import sys
import tarfile
import tempfile
import tomllib
from urllib.request import Request, urlopen
import zipfile


ROOT = Path(__file__).resolve().parent.parent

# SHA-256 values published with the upstream release assets.
TOOLS = {
    "gitleaks": (
        "gitleaks/gitleaks", "8.30.1",
        {
            ("Linux", "amd64"): ("gitleaks_8.30.1_linux_x64.tar.gz",
                      "551f6fc83ea457d62a0d98237cbad105af8d557003051f41f3e7ca7b3f2470eb"),
            ("Linux", "arm64"): ("gitleaks_8.30.1_linux_arm64.tar.gz",
                      "e4a487ee7ccd7d3a7f7ec08657610aa3606637dab924210b3aee62570fb4b080"),
            ("Windows", "amd64"): ("gitleaks_8.30.1_windows_x64.zip",
                        "d29144deff3a68aa93ced33dddf84b7fdc26070add4aa0f4513094c8332afc4e"),
            ("Darwin", "arm64"): ("gitleaks_8.30.1_darwin_arm64.tar.gz",
                        "b40ab0ae55c505963e365f271a8d3846efbc170aa17f2607f13df610a9aeb6a5"),
        },
    ),
    "osv-scanner": (
        "google/osv-scanner", "2.7.1",
        {
            ("Linux", "amd64"): ("osv-scanner_linux_amd64",
                      "fb7dab19a8bd9bbe5c3189f09d4b7ee1820c9553a23bac202648a56efd2f6ee8"),
            ("Linux", "arm64"): ("osv-scanner_linux_arm64",
                      "983d22fbad9724514e3fcc6acc83b5fa64c5ffa6b0d9f510028f22c1b223ff81"),
            ("Windows", "amd64"): ("osv-scanner_windows_amd64.exe",
                        "7121dcf420aefbbf89a7f0050c4d3094e079ff93afd334dfc96f16b02ec85800"),
            ("Darwin", "arm64"): ("osv-scanner_darwin_arm64",
                        "b22c02877a811c8f78956e8643efa554932b7378f590d13f8e97d4e9448a29f3"),
        },
    ),
}


def download_tool(name, scratch):
    system = platform.system()
    machine = platform.machine().lower()
    machine = {"x86_64": "amd64", "aarch64": "arm64"}.get(machine, machine)
    repository, version, releases = TOOLS[name]
    if (system, machine) not in releases:
        raise ValueError(f"No pinned {name} release for {system}/{machine}.")
    filename, checksum = releases[system, machine]
    url = f"https://github.com/{repository}/releases/download/v{version}/{filename}"
    asset = scratch / filename
    print(f"Downloading pinned {name} {version} and verifying its digest.", flush=True)
    request = Request(url, headers={"User-Agent": "RouteBridge security check"})
    with urlopen(request, timeout=60) as response, asset.open("wb") as output:
        shutil.copyfileobj(response, output)
    with asset.open("rb") as downloaded:
        if hashlib.file_digest(downloaded, "sha256").hexdigest() != checksum:
            raise ValueError(f"Checksum mismatch for {filename}.")
    executable = scratch / (name + (".exe" if system == "Windows" else ""))
    if filename.endswith(".zip"):
        with zipfile.ZipFile(asset) as archive, archive.open(executable.name) as program, executable.open("wb") as output:
            shutil.copyfileobj(program, output)
    elif filename.endswith(".tar.gz"):
        with tarfile.open(asset, "r:gz") as archive:
            entry = archive.getmember(executable.name)
            if not entry.isfile():
                raise ValueError(f"Unexpected binary entry in {filename}.")
            with archive.extractfile(entry) as program, executable.open("wb") as output:
                shutil.copyfileobj(program, output)
    else:
        asset.replace(executable)
    if system != "Windows":
        executable.chmod(0o755)
    return executable


def check_secrets(scratch):
    tool = download_tool("gitleaks", scratch)
    snapshot = scratch / "source"
    snapshot.mkdir()
    files = subprocess.check_output(
        ["git", "ls-files", "-z", "--cached", "--others", "--exclude-standard"], cwd=ROOT
    )
    for path in sorted(set(files.split(b"\0")) - {b""}):
        relative = Path(os.fsdecode(path))
        source = ROOT / relative
        target = snapshot / relative
        if source.is_symlink():
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_text(os.readlink(source), encoding="utf-8")
        elif source.is_file():
            if not source.resolve().is_relative_to(ROOT):
                raise ValueError(f"Source file resolves outside the repository: {relative}")
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(source, target)

    config = scratch / "gitleaks.toml"
    config.write_text("[extend]\nuseDefault = true\n", encoding="utf-8")
    flags = ["--config", config, "--gitleaks-ignore-path", scratch, "--ignore-gitleaks-allow",
             "--redact=100", "--no-banner", "--no-color"]
    print("Scanning the working source snapshot for secrets.", flush=True)
    current = subprocess.run([tool, "dir", *flags, snapshot], cwd=ROOT)
    has_commits = subprocess.run(["git", "rev-parse", "--verify", "HEAD"], cwd=ROOT,
                                 stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL).returncode == 0
    if not has_commits:
        print("No Git commits are present. Scanned the current source snapshot.", flush=True)
        return current.returncode
    print("Scanning reachable Git history for secrets.", flush=True)
    history = subprocess.run([tool, "git", *flags, "--log-opts=--all", ROOT], cwd=ROOT)
    return current.returncode or history.returncode


def resolve_python(requirements, scratch):
    resolved = scratch / requirements
    resolved.parent.mkdir(parents=True, exist_ok=True)
    metadata = resolved.with_name("pip-report.json")
    subprocess.run([
        sys.executable, "-m", "pip", "install", "--quiet", "--disable-pip-version-check",
        "--dry-run", "--ignore-installed", "--report", metadata, "-r", ROOT / requirements,
    ], cwd=ROOT, check=True)
    packages = json.loads(metadata.read_text(encoding="utf-8"))["install"]
    if not packages:
        raise ValueError(f"No Python dependencies resolved for {requirements}.")
    resolved.write_text("".join(
        f"{entry['metadata']['name']}=={entry['metadata']['version']}\n" for entry in packages
    ), encoding="utf-8")


def check_dependencies(scratch, maven):
    tool = download_tool("osv-scanner", scratch)
    bom = scratch / "backend" / "bom.json"
    bom.parent.mkdir()
    subprocess.run([
        maven, "-B", "-ntp", "-f", ROOT / "backend" / "pom.xml",
        "org.cyclonedx:cyclonedx-maven-plugin:2.9.3:makeBom",
        f"-DoutputDirectory={bom.parent}", "-DoutputFormat=json", "-DincludeTestScope=true", "-Dcyclonedx.skipAttach=true",
    ], cwd=ROOT, check=True)
    if not json.loads(bom.read_text(encoding="utf-8")).get("components"):
        raise ValueError("The Maven SBOM contains no dependencies.")
    manifests = ["backend/bom.json", "web/package-lock.json", "optimizer/requirements.txt", "tests/requirements.txt"]
    (scratch / "web").mkdir()
    shutil.copyfile(ROOT / manifests[1], scratch / manifests[1])
    for requirements in manifests[2:]:
        resolve_python(requirements, scratch)
    print("Checking resolved Java, web and Python dependencies against OSV.", flush=True)
    result = subprocess.run([
        tool, "scan", "source", "--no-resolve", *(f"--lockfile={item}" for item in manifests),
    ], cwd=scratch)
    return result.returncode


def image_exceptions(path):
    with path.open("rb") as source:
        config = tomllib.load(source)
    if set(config) != {"IgnoredVulns"} or not isinstance(config["IgnoredVulns"], list):
        raise ValueError("Runtime exceptions must contain only individual IgnoredVulns entries.")
    identifiers = set()
    for entry in config["IgnoredVulns"]:
        if not isinstance(entry, dict) or set(entry) != {"id", "effectiveUntil", "reason"}:
            raise ValueError("Each exception needs an advisory ID, an expiry date, and a reason.")
        advisory, expiry, reason = entry["id"], entry["effectiveUntil"], entry["reason"]
        if (not isinstance(advisory, str) or not re.fullmatch(r"[A-Za-z0-9]+(?:[-_.][A-Za-z0-9]+)+", advisory)
                or advisory in identifiers or type(expiry) is not date or not isinstance(reason, str) or not reason.strip()):
            raise ValueError("Invalid or duplicate runtime advisory exception.")
        identifiers.add(advisory)
    return [f"--config={path.resolve()}"]


def archive_config_digests(archive):
    configs = []
    with tarfile.open(archive, "r:") as image:
        manifest = json.load(image.extractfile("manifest.json"))
        for item in manifest:
            name = item["Config"]
            with image.extractfile(name) as config:
                digest = hashlib.file_digest(config, "sha256").hexdigest()
            if Path(name).name.removesuffix(".json") != digest:
                raise ValueError("The Docker image configuration does not match its digest.")
            configs.append(f"sha256:{digest}")
    if not configs:
        raise ValueError("The Docker image archive manifest is empty.")
    return configs


def system_packages(scan):
    packages = [item["package"] for source in scan["results"] for item in source["packages"]]
    system = [
        pkg for pkg in packages
        if pkg.get("os_package_name") or (pkg.get("purl") or "").startswith(("pkg:apk/", "pkg:deb/", "pkg:rpm/"))
    ]
    covered = sum(bool(pkg.get("ecosystem")) for pkg in system)
    return {"covered": covered, "unscannable": len(system) - covered}


def advisory_summary(scan):
    findings = {}
    for result in scan["results"]:
        for item in result["packages"]:
            package = item["package"]
            installed = f"{package.get('os_package_name') or package['name']}@{package.get('version') or 'unknown'}"
            for vulnerability in item.get("vulnerabilities") or ():
                advisory = vulnerability["id"]
                cves, packages = findings.setdefault(advisory, (set(), set()))
                packages.add(installed)
                for identifier in (advisory, *(vulnerability.get("aliases") or ()), *(vulnerability.get("upstream") or ())):
                    match = re.fullmatch(r"(?:UBUNTU-|DEBIAN-)?(CVE-[0-9]{4}-[0-9]{4,})", identifier)
                    if match:
                        cves.add(match.group(1))
    return {
        "count": len(findings),
        "cve_ids": sorted({cve for cves, _ in findings.values() for cve in cves}),
        "items": [{"id": advisory, "cve_ids": sorted(cves), "packages": sorted(packages)}
                  for advisory, (cves, packages) in sorted(findings.items())],
    }


def python_package(name, version):
    return f"{re.sub(r'[-_.]+', '-', name).lower()}=={version}"


def locked_optimizer_packages():
    packages = set()
    for entry in (ROOT / "optimizer/requirements.txt").read_text(encoding="utf-8").splitlines():
        entry = entry.strip().removesuffix("\\").strip()
        if not entry or entry.startswith(("#", "--hash=sha256:")):
            continue
        pinned, _, marker = entry.partition(";")
        match = re.fullmatch(r"([A-Za-z0-9_.-]+)==([A-Za-z0-9_.+!-]+)", pinned.strip())
        if not match or marker.strip() not in ('', 'platform_system == "Windows"'):
            raise ValueError(f"Unsupported entry in the optimizer wheel lock: {entry}")
        if not marker:
            packages.add(python_package(*match.groups()))
    if not packages:
        raise ValueError("The optimizer wheel lock has no Linux packages.")
    return packages


def optimizer_package_coverage(scan, expected):
    installed = set()
    for result in scan["results"]:
        source = result["source"]
        if source["type"] != "artifact" or not re.fullmatch(
            r"/opt/routebridge/packages/[^/]+\.dist-info/METADATA", source["path"],
        ):
            continue
        installed.update(
            python_package(item["package"]["name"], item["package"]["version"])
            for item in result["packages"] if item["package"].get("ecosystem") == "PyPI"
        )
    return {"expected": len(expected), "covered": len(expected & installed),
            "missing": sorted(expected - installed), "unexpected": sorted(installed - expected)}


def native_manifest_source(path):
    if path in ("routebridge-optimize", "routebridge-optimizer"):
        return "routebridge"
    name = path.removeprefix("lib/")
    if not path.startswith("lib/") or not re.fullmatch(r"lib[a-zA-Z0-9_]+\.so\.[0-9.]+", name):
        raise ValueError(f"Unexpected native optimizer binary path: {path}")
    for prefixes, component in (("libortools.", "ortools"), ("libabsl_", "absl"),
                                (("libprotobuf.", "libutf8_validity.", "libutf8_range."), "protobuf"),
                                ("libre2.", "re2")):
        if name.startswith(prefixes):
            return component
    raise ValueError(f"No source identity for native optimizer library {name}")


def native_image_files(archive, machine):
    manifests = {}
    binaries = {}
    with tarfile.open(archive, "r:") as image:
        manifest, = json.load(image.extractfile("manifest.json"))
        for filename in manifest["Layers"]:
            with image.extractfile(filename) as layer_data, tarfile.open(fileobj=layer_data, mode="r|*") as layer:
                for entry in layer:
                    path = PurePosixPath(entry.name.lstrip("/"))
                    if path.as_posix() in (".wh.app", ".wh..wh..opq"):
                        raise ValueError("Native optimizer image deletes its application directory")
                    if path.parts[:1] != ("app",):
                        continue
                    relative = path.relative_to("app").as_posix()
                    if ".." in path.parts or any(part.startswith(".wh.") for part in path.parts):
                        raise ValueError(f"Unsupported native image layer entry {path}")
                    if entry.isdir():
                        continue
                    if not entry.isfile():
                        raise ValueError(f"Native optimizer image contains a non-regular file at {path}")
                    with layer.extractfile(entry) as content:
                        if relative in ("native-files.tsv", "sources.tsv"):
                            if entry.size > 1_048_576:
                                raise ValueError(f"Oversized optimizer inventory at {path}")
                            manifests[relative] = content.read()
                        else:
                            header = content.read(20)
                            if relative.startswith("licenses/") and not header.startswith(b"\x7fELF"):
                                continue
                            if (not header.startswith(b"\x7fELF\x02\x01") or len(header) != 20
                                    or int.from_bytes(header[18:20], "little") != machine):
                                raise ValueError(f"Unexpected native optimizer file or architecture at {path}")
                            digest = hashlib.sha256(header)
                            while block := content.read(256 * 1024):
                                digest.update(block)
                            binaries[relative] = digest.hexdigest()
    return manifests, binaries


def native_source_advisories(locked):
    sources = {}
    for row in locked.decode().splitlines():
        name, repository, release, commit = row.split("\t")
        if name in sources or not re.fullmatch(r"[a-f0-9]{40}", commit):
            raise ValueError("Invalid native optimizer source lock")
        sources[name] = {"repository": repository, "release": release, "commit": commit}
    if sources.keys() != {"absl", "eigen3", "httplib", "json", "ortools", "protobuf", "re2"}:
        raise ValueError("Incomplete native optimizer source lock")
    request = Request("https://api.osv.dev/v1/querybatch",
                      data=json.dumps({"queries": [{"commit": source["commit"]} for source in sources.values()]}).encode(),
                      headers={"Content-Type": "application/json", "User-Agent": "RouteBridge security check"})
    with urlopen(request, timeout=25) as response:
        results = json.load(response)["results"]
    if not isinstance(results, list):
        raise ValueError("Invalid OSV response for the native optimizer sources")
    for source, result in zip(sources.values(), results, strict=True):
        if not isinstance(result, dict) or result.get("next_page_token"):
            raise ValueError("Incomplete OSV response for a native optimizer source")
        source["advisories"] = sorted(item["id"] for item in result.get("vulns", []))
    return sources


def native_optimizer_coverage(archive, image_platform):
    machine = {"linux/amd64": 62, "linux/arm64": 183}.get(image_platform)
    if machine is None:
        raise ValueError("Unsupported native optimizer platform")
    manifests, binaries = native_image_files(archive, machine)
    locked = (ROOT / "optimizer/native/sources.tsv").read_bytes()
    if manifests.get("sources.tsv") != locked:
        raise ValueError("Native optimizer image source lock differs from the repository")
    expected = {}
    owners = set()
    for row in manifests["native-files.tsv"].decode().splitlines():
        path, owner, digest = row.split("\t")
        if path in expected or owner != native_manifest_source(path) or not re.fullmatch(r"[a-f0-9]{64}", digest):
            raise ValueError("Invalid native optimizer file inventory")
        expected[path] = digest
        owners.add(owner)
    if expected != binaries or owners != {"routebridge", "ortools", "absl", "protobuf", "re2"} or not {
        "routebridge-optimizer", "routebridge-optimize"
    } <= expected.keys():
        raise ValueError("The native optimizer file inventory does not cover the exact packaged binaries")
    sources = native_source_advisories(locked)
    return {"expected_files": len(expected), "verified_files": len(binaries), "sources": sources,
            "source_advisory_count": sum(len(source["advisories"]) for source in sources.values())}


def check_images(scratch, images, exceptions=None, image_platform=None, report_dir=None, optimizer_image=None,
                 native_optimizer_image=None):
    if not images:
        raise ValueError("Provide at least one local image with --image.")
    if optimizer_image and native_optimizer_image:
        raise ValueError("Choose one optimizer inventory type")
    if optimizer_image and (images.count(optimizer_image) != 1 or not image_platform
                            or not image_platform.startswith("linux/")):
        raise ValueError("Use --optimizer-image with one matching --image and an explicit Linux --image-platform.")
    if native_optimizer_image and (images.count(native_optimizer_image) != 1 or
                                   image_platform not in ("linux/amd64", "linux/arm64")):
        raise ValueError("Use --native-optimizer-image with one matching Linux x86-64 or ARM64 image.")
    expected = locked_optimizer_packages() if optimizer_image else None
    config = image_exceptions(exceptions) if exceptions else []
    tool = download_tool("osv-scanner", scratch)
    archive = scratch / "runtime-image.tar"
    save = ["docker", "image", "save", "--output", archive]
    if image_platform:
        save.extend(["--platform", image_platform])
    status = 0
    reports = []
    output_dir = (report_dir or scratch).resolve()
    output_dir.mkdir(parents=True, exist_ok=True)
    for index, image in enumerate(images, 1):
        print(f"Scanning runtime image {image}.", flush=True)
        report = {"image": image}
        reports.append(report)
        saved = subprocess.run([*save, image], cwd=ROOT)
        if saved.returncode:
            status = 2
            report["docker_exit_code"] = saved.returncode
            archive.unlink(missing_ok=True)
            continue
        filename = output_dir / f"image-{index}.json"
        filename.unlink(missing_ok=True)
        report["config_digests"] = archive_config_digests(archive)
        args = [
            tool, "scan", "image", *config, "--archive", archive, "--all-packages", "--format=json",
            f"--output-file={filename}",
        ]
        result = subprocess.run(args, cwd=scratch)
        report["osv_exit_code"] = result.returncode
        outcome = result.returncode if result.returncode in (0, 1) else 2
        if filename.is_file() and filename.stat().st_size:
            report["osv_report"] = filename.name
        if outcome != 2:
            try:
                scan = json.loads(filename.read_text(encoding="utf-8"))
                coverage = system_packages(scan)
                report["system_packages"] = coverage
                advisories = advisory_summary(scan)
                report["advisories"] = advisories
                print(f"OSV exit {result.returncode} for {image}. "
                      f"System packages covered: {coverage['covered']}; unscannable: {coverage['unscannable']}.", flush=True)
                if advisories["count"]:
                    print(f"OSV reported {advisories['count']} advisories associated with "
                          f"{len(advisories['cve_ids'])} distinct CVEs for {image}.", flush=True)
                    if result.returncode == 0 and not config:
                        print("OSV returned success with unresolved advisories in the report.", flush=True)
                        outcome = 2
                if not coverage["covered"] or coverage["unscannable"]:
                    outcome = 2
                if image == optimizer_image:
                    wheels = optimizer_package_coverage(scan, expected)
                    report["optimizer_packages"] = wheels
                    print(f"Locked optimizer packages covered: {wheels['covered']}/{wheels['expected']}.", flush=True)
                    if wheels["missing"] or wheels["unexpected"]:
                        print(f"Optimizer package mismatch. Missing: {wheels['missing']}; "
                              f"unexpected: {wheels['unexpected']}.", flush=True)
                        outcome = 2
                if image == native_optimizer_image:
                    native = native_optimizer_coverage(archive, image_platform)
                    report["native_optimizer"] = native
                    print(f"Verified {native['verified_files']} optimizer binaries and {len(native['sources'])} source commits. "
                          f"Native source advisories: {native['source_advisory_count']}.", flush=True)
                    if native["source_advisory_count"]:
                        outcome = max(outcome, 1)
            except (OSError, ValueError, KeyError, TypeError, tarfile.TarError) as error:
                print(f"OSV report for {image} could not be verified: {error}", file=sys.stderr)
                outcome = 2
        archive.unlink()
        status = max(status, outcome)
    if report_dir is not None:
        (report_dir / "index.json").write_text(
            json.dumps({"platform": image_platform, "status": status, "images": reports}, indent=2) + "\n",
            encoding="utf-8",
        )
    return status


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("check", choices=("secrets", "dependencies", "images"))
    parser.add_argument("--maven", default=shutil.which("mvn") or "mvn")
    parser.add_argument("--image", action="append", default=[], help="Local Docker image to scan. Can be repeated.")
    parser.add_argument("--image-platform", help="Only scan this platform from each local image, for example linux/amd64.")
    parser.add_argument("--optimizer-image", help="Match the installed PyPI inventory for this image to the Linux wheel lock.")
    parser.add_argument("--native-optimizer-image", help="Check the native optimizer binaries and locked C++ sources.")
    parser.add_argument("--image-exceptions", type=Path, help="Reviewed, dated OSV advisory exceptions for runtime images.")
    parser.add_argument("--image-report-dir", type=Path, help="Keep OSV JSON reports and the scanned image config digests.")
    options = parser.parse_args()
    if options.image_exceptions and options.check != "images":
        parser.error("--image-exceptions applies only to the images check")
    if options.image_platform and options.check != "images":
        parser.error("--image-platform applies only to the images check")
    if options.optimizer_image and options.check != "images":
        parser.error("--optimizer-image applies only to the images check")
    if options.native_optimizer_image and options.check != "images":
        parser.error("--native-optimizer-image applies only to the images check")
    if options.image_report_dir is not None and options.check != "images":
        parser.error("--image-report-dir applies only to the images check")
    try:
        with tempfile.TemporaryDirectory(prefix="routebridge-security-") as temporary:
            scratch = Path(temporary)
            if options.check == "secrets":
                return check_secrets(scratch)
            if options.check == "images":
                return check_images(scratch, options.image, options.image_exceptions, options.image_platform,
                                    options.image_report_dir, options.optimizer_image, options.native_optimizer_image)
            return check_dependencies(scratch, options.maven)
    except (OSError, ValueError, KeyError, tarfile.TarError, zipfile.BadZipFile, subprocess.CalledProcessError) as error:
        print(f"Security check could not complete: {error}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())
