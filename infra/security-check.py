"""Run the release checks against the source and the resolved dependencies."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import platform
import shutil
import subprocess
import sys
import tarfile
import tempfile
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
            ("Windows", "amd64"): ("osv-scanner_windows_amd64.exe",
                        "7121dcf420aefbbf89a7f0050c4d3094e079ff93afd334dfc96f16b02ec85800"),
            ("Darwin", "arm64"): ("osv-scanner_darwin_arm64",
                        "b22c02877a811c8f78956e8643efa554932b7378f590d13f8e97d4e9448a29f3"),
        },
    ),
}


def download_tool(name, scratch):
    system = platform.system()
    machine = platform.machine().lower().replace("x86_64", "amd64")
    repository, version, releases = TOOLS[name]
    if (system, machine) not in releases:
        raise ValueError("Pinned security scanners require x86-64 Linux or Windows, or macOS on Apple Silicon.")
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


def check_images(scratch, images):
    if not images:
        raise ValueError("Provide at least one local image with --image.")
    tool = download_tool("osv-scanner", scratch)
    archive = scratch / "runtime-image.tar"
    issues = False
    for image in images:
        print(f"Scanning runtime image {image}.", flush=True)
        subprocess.run(["docker", "image", "save", "--output", archive, image], cwd=ROOT, check=True)
        result = subprocess.run([tool, "scan", "image", "--archive", archive], cwd=scratch)
        archive.unlink()
        if result.returncode not in (0, 1):
            return 2
        issues |= result.returncode == 1
    return int(issues)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("check", choices=("secrets", "dependencies", "images"))
    parser.add_argument("--maven", default=shutil.which("mvn") or "mvn")
    parser.add_argument("--image", action="append", default=[], help="Local Docker image to scan. Can be repeated.")
    options = parser.parse_args()
    try:
        with tempfile.TemporaryDirectory(prefix="routebridge-security-") as temporary:
            scratch = Path(temporary)
            if options.check == "secrets":
                return check_secrets(scratch)
            if options.check == "images":
                return check_images(scratch, options.image)
            return check_dependencies(scratch, options.maven)
    except (OSError, ValueError, KeyError, tarfile.TarError, zipfile.BadZipFile, subprocess.CalledProcessError) as error:
        print(f"Security check could not complete: {error}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())
