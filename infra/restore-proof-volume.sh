#!/usr/bin/env bash
set -euo pipefail

source_dir=${1:?Usage: restore-proof-volume.sh RESTORED_PROOFS [Docker Compose options]}
shift
if [[ ! -d "$source_dir" || -L "$source_dir" ]]; then
  printf 'Use the directory produced by the signed backup restore.\n' >&2
  exit 1
fi

stack=(docker compose "$@")
require_stopped_api() {
  local active id
  active=$("${stack[@]}" ps --all --quiet --status running --status restarting --status paused api)
  while IFS= read -r id; do
    if [[ -n "$id" && "$id" != "${container:-}" ]]; then
      printf 'Stop all API replicas in the recovery project before copying proofs.\n' >&2
      exit 1
    fi
  done <<< "$active"
}
require_stopped_api

stage_id=$(python - "$source_dir" <<'PY'
from pathlib import Path
import re
import sys
from uuid import uuid4

identifier = re.compile(r"[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
for tenant in Path(sys.argv[1]).iterdir():
    if tenant.is_symlink() or not tenant.is_dir() or not identifier.fullmatch(tenant.name):
        sys.exit("The proof source must contain only tenant directories from a signed restore.")
    for proof in tenant.iterdir():
        if proof.is_symlink() or not proof.is_file() or not identifier.fullmatch(proof.name):
            sys.exit("The proof source must contain only regular proof files from a signed restore.")
print(uuid4().hex)
PY
)

# A fixed Docker name serializes restores targeting the same mounted volume.
mount_id=$("${stack[@]}" config --format json | python -c '
import hashlib, json, sys

model = json.load(sys.stdin)
mount = next((item for item in model["services"]["api"].get("volumes", []) if item["target"] == "/app/proofs"), None)
if not mount or mount["type"] not in {"volume", "bind"}:
    sys.exit("Configure a persistent mount for the API proof directory.")
mount_type = mount["type"]
storage = model["volumes"][mount["source"]]["name"] if mount_type == "volume" else mount["source"]
print(hashlib.sha256(f"{mount_type}:{storage}".encode()).hexdigest()[:32])
')
staging=/app/proofs/.routebridge-restore-"$stage_id"
container=$("${stack[@]}" run --detach --rm --no-deps --pull never -T --user 0:0 \
  --name "routebridge-restore-$mount_id" --entrypoint sh api -ec '
    staging=$1
    cleanup() { rm -rf -- "$staging"; }
    trap cleanup EXIT
    trap "exit 0" INT TERM
    while :; do sleep 3600 & wait "$!"; done
  ' sh "$staging")
cleanup() { docker stop --time 10 "$container" >/dev/null; }
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

docker exec "$container" mkdir -m 700 -- "$staging"
# The receiving command can succeed before the producer reports a transfer error.
# Complete the whole pipeline before exposing any files to the API.
COPYFILE_DISABLE=1 tar -C "$source_dir" -cf - . | docker exec -i "$container" tar -xof - -C "$staging"
require_stopped_api

docker exec "$container" sh -ec '
  staging=$1
  destination=/app/proofs
  conflict() {
    printf "The recovery proof volume differs from the restored source. Existing files were preserved.\n" >&2
    exit 1
  }
  invalid=$(find "$staging" -mindepth 1 -maxdepth 1 ! -type d -print -quit)
  [ -z "$invalid" ] || conflict
  invalid=$(find "$staging" -mindepth 2 ! -type f -print -quit)
  [ -z "$invalid" ] || conflict
  for entry in "$destination"/* "$destination"/.[!.]* "$destination"/..?*; do
    [ -e "$entry" ] || [ -L "$entry" ] || continue
    [ "$entry" != "$staging" ] || continue
    expected=$staging/${entry##*/}
    [ -d "$entry" ] && [ ! -L "$entry" ] && [ -d "$expected" ] || conflict
    invalid=$(find "$entry" -mindepth 1 ! -type f -print -quit)
    [ -z "$invalid" ] && diff -qr "$entry" "$expected" >/dev/null || conflict
  done

  for tenant in "$staging"/*; do
    [ -d "$tenant" ] || continue
    target=$destination/${tenant##*/}
    directory=$tenant
    if [ -e "$target" ]; then directory=$target; fi
    chmod 700 "$directory"
    find "$directory" -type f -exec chmod 600 {} +
    chown -hR 10001:10001 "$directory"
    if [ "$directory" = "$tenant" ]; then
      mv -T "$tenant" "$target"
    fi
  done
  chown 10001:10001 "$destination"
  chmod 700 "$destination"
  sync -f "$destination"
' sh "$staging"
