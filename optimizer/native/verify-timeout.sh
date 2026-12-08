#!/usr/bin/env bash
set -euo pipefail
umask 077

source_container=${1:?Set the ID of the running native optimizer container}
python_image=${2:?Set the pinned Python test image}
source_dir=$(cd "$(dirname "$0")/.." && pwd)
work=$(mktemp -d)
fixture=
cleanup() {
  if [[ -n "$fixture" ]]; then docker rm -f "$fixture" >/dev/null 2>&1 || true; fi
  rm -rf -- "$work"
}
trap cleanup EXIT

image=$(docker inspect --format '{{.Image}}' "$source_container")
docker cp "$source_container:/app/routebridge-optimize" "$work/real-worker"
cat > "$work/timeout-worker" <<'SH'
#!/bin/sh
body=$(cat)
case "$body" in
  *'"snapshot_id": "worker-timeout"'*) exec sleep 60 ;;
  *) printf '%s' "$body" | /app/routebridge-optimize-real ;;
esac
SH
chmod 555 "$work/real-worker" "$work/timeout-worker"
export RB_OPTIMIZER_TEST_TOKEN=routebridge-synthetic-worker-timeout
fixture=$(docker run -d --pull never --read-only --network none --cap-drop ALL --security-opt no-new-privileges \
  -e "RB_OPTIMIZER_TOKEN=$RB_OPTIMIZER_TEST_TOKEN" \
  -v "$work/timeout-worker:/app/routebridge-optimize:ro" \
  -v "$work/real-worker:/app/routebridge-optimize-real:ro" "$image")
for attempt in {1..10}; do
  if docker exec "$fixture" /app/routebridge-optimizer --healthcheck; then break; fi
  sleep 1
done
docker exec "$fixture" /app/routebridge-optimizer --healthcheck
docker run --rm --read-only --network "container:$fixture" --cap-drop ALL --security-opt no-new-privileges \
  -v "$source_dir:/suite:ro" -e RB_OPTIMIZER_TEST_TOKEN "$python_image" \
  python -B /suite/native/verify_http.py --timeout-fixture
docker exec "$fixture" sh -ec 'for thread in /proc/1/task/*/children; do test -z "$(cat "$thread")"; done'
