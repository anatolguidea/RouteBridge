#!/usr/bin/env bash
set -euo pipefail
umask 077

cd "$(dirname "$0")/.."
: "${RB_API_IMAGE:?Set RB_API_IMAGE to an already built release image}"
: "${RB_OPTIMIZER_IMAGE:?Set RB_OPTIMIZER_IMAGE to an already built release image}"
: "${RB_WEB_IMAGE:?Set RB_WEB_IMAGE to an already built release image}"

export RB_RELEASE_ROOT="$PWD"
RB_RELEASE_WORK=$(mktemp -d "${RUNNER_TEMP:-${TMPDIR:-/tmp}}/routebridge-release-check.XXXXXX")
release_suffix=$(openssl rand -hex 6)
export RB_RELEASE_WORK RB_RELEASE_PROJECT="routebridge-check-$release_suffix"
export RB_PORT="${RB_RELEASE_TEST_PORT:-4174}"
export RB_DB_URL=jdbc:postgresql://db:5432/routebridge
export RB_DB_USER=routebridge_app
export RB_MIGRATION_USER=routebridge_migration
RB_DB_PASSWORD=$(openssl rand -hex 24)
RB_MIGRATION_PASSWORD=$(openssl rand -hex 24)
RB_CREDENTIAL_KEY=$(openssl rand -base64 32)
RB_MFA_KEY=$(openssl rand -base64 32)
RB_OPTIMIZER_TOKEN=$(openssl rand -hex 24)
RB_MONITORING_TOKEN=$(openssl rand -hex 32)
bootstrap_password=$(openssl rand -hex 20)
RB_RELEASE_COURIER_PASSWORD="Qa!$(openssl rand -hex 20)"
export RB_DB_PASSWORD RB_MIGRATION_PASSWORD RB_CREDENTIAL_KEY RB_MFA_KEY RB_OPTIMIZER_TOKEN RB_MONITORING_TOKEN
export RB_RELEASE_COURIER_PASSWORD
export RB_BOOTSTRAP_EMAIL=release-owner@qa.routebridge.local
export RB_BOOTSTRAP_PASSWORD="Qa!$bootstrap_password"
export RB_BOOTSTRAP_COMPANY='RouteBridge release check'
export RB_OSRM_URL=http://road:5214
export RB_ROUTING_VERSION=release-check-1
export RB_OSRM_EXCLUDE_CLASSES=motorway RB_OSRM_VEHICLE_PROFILES=''
export RB_SERVICE_AREA_GEOJSON='' RB_SERVICE_AREA_GEOJSON_FILE=/app/routebridge-test-service-area.geojson
export RB_EXCLUDED_GEOJSON RB_EXCLUDED_GEOJSON_FILE=''
PYTHONPATH=tests python -c 'import json; from test_road_restrictions import SERVICE_AREA; print(json.dumps(SERVICE_AREA))' > "$RB_RELEASE_WORK/service-area.geojson"
chmod 644 "$RB_RELEASE_WORK/service-area.geojson"
RB_EXCLUDED_GEOJSON=$(PYTHONPATH=tests python -c 'import json; from test_road_restrictions import EXCLUSION; print(json.dumps(EXCLUSION))')
export RB_GEOCODER_URL=http://road:5214/primary RB_GEOCODER_FALLBACK_URL=http://road:5214/secondary
export RB_RELEASE_GEOCODER_CHECK=true
export RB_INGRESS_PROXY_IP=192.0.2.10
export RB_RELEASE_ERASE_DELAY_MS=3600000
export RB_PROOF_RECONCILIATION_CRON='*/3 * * * * *'

# Take the DB image and role initializer from the project's regular Compose model.
db_image=$(docker compose --project-directory "$RB_RELEASE_ROOT" \
  --env-file .env.example -f compose.yml config --format json | python -c 'import json, sys; print(json.load(sys.stdin)["services"]["db"]["image"])')
road_image=python:3.13-slim-trixie@sha256:168d3a5d10f2152f8e8d77b6843ac82c22a846cfefeef7afdf9aa630404e82a7
docker pull --quiet "$road_image" >/dev/null
cat > "$RB_RELEASE_WORK/db.yml" <<EOF
services:
  db:
    image: $db_image
    environment:
      POSTGRES_DB: routebridge
      POSTGRES_USER: \${RB_MIGRATION_USER}
      POSTGRES_PASSWORD: \${RB_MIGRATION_PASSWORD}
      RB_RUNTIME_PASSWORD: \${RB_DB_PASSWORD}
    volumes:
      - ./infra/init-db.sh:/docker-entrypoint-initdb.d/35-routebridge-role.sh:ro
    healthcheck:
      test: [CMD, pg_isready, -h, 127.0.0.1, -U, routebridge_migration, -d, routebridge]
      interval: 3s
      timeout: 3s
      retries: 25
  migrate:
    depends_on:
      db:
        condition: service_healthy
  api:
    environment:
      RB_PROOF_ERASE_DELAY_MS: \${RB_RELEASE_ERASE_DELAY_MS}
    volumes:
      - \${RB_RELEASE_WORK}/service-area.geojson:/app/routebridge-test-service-area.geojson:ro
  road:
    image: $road_image
    entrypoint: [python, /fixtures/test_road_restrictions.py, serve, "5214", 0.0.0.0]
    volumes:
      - ./tests:/fixtures:ro
EOF

export RB_RELEASE_TEST_PSQL="$RB_RELEASE_WORK/psql"
cat > "$RB_RELEASE_TEST_PSQL" <<'EOF'
#!/bin/bash
exec docker compose --project-directory "$RB_RELEASE_ROOT" -p "$RB_RELEASE_PROJECT" \
  -f "$RB_RELEASE_ROOT/compose.release.yml" -f "$RB_RELEASE_WORK/db.yml" exec -T db \
  psql -U "$RB_MIGRATION_USER" -d "${RB_RELEASE_TEST_DATABASE:-routebridge}" "$@"
EOF
chmod 700 "$RB_RELEASE_TEST_PSQL"

compose=(docker compose --project-directory "$RB_RELEASE_ROOT" -f compose.release.yml -f "$RB_RELEASE_WORK/db.yml")
stack=("${compose[@]}" -p "$RB_RELEASE_PROJECT")
recovery_project="$RB_RELEASE_PROJECT-recovery"
recovered=("${compose[@]}" -p "$recovery_project")
legacy=()
rollback=()
gpg_home=
ingress_id=
cleanup() {
  local status=$?
  if ((status != 0)); then
    if [[ -n "$ingress_id" ]]; then docker logs --tail 30 "$ingress_id" || true; fi
    "${stack[@]}" logs --tail=60 || true
    "${recovered[@]}" logs --tail=60 || true
    if ((${#legacy[@]})); then "${legacy[@]}" logs --tail=60 || true; fi
    if ((${#rollback[@]})); then "${rollback[@]}" logs --tail=60 || true; fi
  fi
  if [[ -n "$ingress_id" ]]; then docker rm -f "$ingress_id" >/dev/null || true; fi
  "${stack[@]}" down --volumes --remove-orphans || true
  "${recovered[@]}" down --volumes --remove-orphans || true
  if ((${#legacy[@]})); then "${legacy[@]}" down --volumes --remove-orphans || true; fi
  if ((${#rollback[@]})); then "${rollback[@]}" down --volumes --remove-orphans || true; fi
  if [[ -n "$gpg_home" ]]; then
    gpgconf --homedir "$gpg_home" --kill gpg-agent || true
    rm -rf -- "$gpg_home"
  fi
  rm -rf -- "$RB_RELEASE_WORK"
}
trap cleanup EXIT
"${stack[@]}" config --quiet

# Resolve tags once so the initial and restored stacks must run the same local images.
declare -A release_refs release_ids
for service in api optimizer web; do
  component="RB_${service^^}_IMAGE"
  release_refs[$service]=${!component}
  release_ids[$service]=$(docker image inspect --format '{{.Id}}' "${!component}")
  [[ "${release_ids[$service]}" =~ ^sha256:[0-9a-f]{64}$ ]]
  printf '%s\t%s\t%s\n' "$service" "${release_refs[$service]}" "${release_ids[$service]}"
done > "$RB_RELEASE_WORK/tested-images.tsv"
python tests/verify_proxy_retry.py
"${stack[@]}" pull db
"${stack[@]}" up -d --scale api=2 --pull never --wait --wait-timeout 180 road api

ingress_peer() {
  docker network inspect --format '{{json .IPAM.Config}}' "${1}_default" |
    python -c 'import ipaddress,json,sys; gateway, = (item["Gateway"] for item in json.load(sys.stdin) if item.get("Gateway") and ipaddress.ip_address(item["Gateway"]).version == 4); print(gateway)'
}
RB_INGRESS_PROXY_IP=$(ingress_peer "$RB_RELEASE_PROJECT")
"${stack[@]}" up -d --no-deps --pull never --wait --wait-timeout 90 web

# Exercise the same edge configuration used on the host, with an isolated certificate and loopback ports.
read -r redirect_port tls_port < <(python - <<'PY'
from socket import socket
with socket() as redirect, socket() as tls:
    for listener in (redirect, tls):
        listener.bind(('127.0.0.1', 0))
    print(redirect.getsockname()[1], tls.getsockname()[1])
PY
)
openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:P-256 -noenc -days 1 \
  -subj /CN=127.0.0.1 -addext subjectAltName=IP:127.0.0.1 \
  -keyout "$RB_RELEASE_WORK/ingress-key.pem" -out "$RB_RELEASE_WORK/ingress-cert.pem" \
  > "$RB_RELEASE_WORK/certificate.log" 2>&1
sed -e "s/listen 80;/listen 127.0.0.1:$redirect_port;/" \
    -e "s/listen 443 ssl;/listen 127.0.0.1:$tls_port ssl;/" \
    -e "s@https://routebridge.example.com@https://127.0.0.1:$tls_port@" \
    -e 's/server_name routebridge.example.com;/server_name 127.0.0.1;/' \
    -e 's@/etc/nginx/tls/routebridge-fullchain.pem@/ingress/ingress-cert.pem@' \
    -e 's@/etc/nginx/tls/routebridge-key.pem@/ingress/ingress-key.pem@' \
    -e "s@http://127.0.0.1:4174;@http://127.0.0.1:$RB_PORT;@" \
    infra/ingress.nginx.conf.example > "$RB_RELEASE_WORK/ingress-site.conf"
cat > "$RB_RELEASE_WORK/ingress.conf" <<'EOF'
pid /tmp/routebridge-ingress.pid;
error_log stderr;
events {}
http { include /ingress/ingress-site.conf; }
EOF
ingress_id=$(docker run -d --pull never --network host --entrypoint nginx \
  --mount "type=bind,source=$RB_RELEASE_WORK,target=/ingress,readonly" \
  "$RB_WEB_IMAGE" -g 'daemon off;' -c /ingress/ingress.conf)
export RB_RELEASE_TEST_BASE="https://127.0.0.1:$tls_port"
export SSL_CERT_FILE="$RB_RELEASE_WORK/ingress-cert.pem"
curl --silent --show-error --fail --retry 10 --retry-all-errors --retry-delay 1 --max-time 8 \
  --cacert "$SSL_CERT_FILE" -o /dev/null "$RB_RELEASE_TEST_BASE/actuator/health"
redirect=$(curl --silent --show-error --max-time 8 -o /dev/null -w '%{http_code} %{redirect_url}' "http://127.0.0.1:$redirect_port/sw.js")
test "$redirect" = "308 $RB_RELEASE_TEST_BASE/sw.js"
printf 'Verified the isolated HTTPS ingress and HTTP redirect.\n'
test -z "$("${stack[@]}" ps -aq optimizer)"

assert_release_images() {
  local service service_id migrate_id
  local -a service_ids
  for service in api optimizer web; do
    mapfile -t service_ids < <("$@" ps -q "$service")
    ((${#service_ids[@]} > 0))
    for service_id in "${service_ids[@]}"; do
      test "$(docker inspect --format '{{.Image}}' "$service_id")" = "${release_ids[$service]}"
    done
  done
  migrate_id=$("$@" ps -aq migrate)
  test "$(docker inspect --format '{{.Image}}' "$migrate_id")" = "${release_ids[api]}"
  test "$(docker inspect --format '{{.State.Status}}/{{.State.ExitCode}}' "$migrate_id")" = exited/0
}
mapfile -t api_ids < <("${stack[@]}" ps -q api)
test "${#api_ids[@]}" = 2
api_start_times=$(docker inspect --format '{{.State.StartedAt}}' "${api_ids[@]}")
api_address_format="{{with index .NetworkSettings.Networks \"${RB_RELEASE_PROJECT}_default\"}}{{.IPAddress}}{{end}}"
api_ip=$(docker inspect --format "$api_address_format" "${api_ids[0]}")
peer_ip=$(docker inspect --format "$api_address_format" "${api_ids[1]}")
optimizer_network="${RB_RELEASE_PROJECT}_optimizer_private"
test "$(docker network inspect --format '{{.Internal}} {{len .Containers}}' "$optimizer_network")" = 'true 2'
[[ -n "$api_ip" && -n "$peer_ip" ]]
export RB_RELEASE_METRICS_BASE="http://$api_ip:8080"
export RB_REPLICA_PEER_BASE="http://$peer_ip:8080"
export RB_RELEASE_START_OPTIMIZER="$RB_RELEASE_WORK/start-optimizer"
cat > "$RB_RELEASE_START_OPTIMIZER" <<'EOF'
#!/bin/bash
set -euo pipefail
stack=(docker compose --project-directory "$RB_RELEASE_ROOT" -p "$RB_RELEASE_PROJECT"
  -f "$RB_RELEASE_ROOT/compose.release.yml" -f "$RB_RELEASE_WORK/db.yml")
"${stack[@]}" up -d --pull never --wait --wait-timeout 90 optimizer >&2
optimizer_id=$("${stack[@]}" ps -q optimizer)
network="${RB_RELEASE_PROJECT}_optimizer_private"
address=$(docker inspect --format "{{with index .NetworkSettings.Networks \"$network\"}}{{.IPAddress}}{{end}}" "$optimizer_id")
[[ -n "$address" ]]
printf 'http://%s:8090\n' "$address"
EOF
chmod 700 "$RB_RELEASE_START_OPTIMIZER"
fixture="$RB_RELEASE_WORK/recovery-fixture.json"
RB_RELEASE_PROOF_FIXTURE_API="${api_ids[0]}" python tests/verify_release.py --prepare-recovery "$fixture" \
  --web-assets-report "$RB_RELEASE_WORK/offline-route-shell.json"
unset RB_RELEASE_START_OPTIMIZER
assert_release_images "${stack[@]}"
optimizer_id=$("${stack[@]}" ps -q optimizer)
RB_OPTIMIZER_TEST_TOKEN="$RB_OPTIMIZER_TOKEN" docker run --rm --read-only \
  --network "container:$optimizer_id" --cap-drop ALL --security-opt no-new-privileges \
  -e RB_OPTIMIZER_TEST_TOKEN -v "$RB_RELEASE_ROOT/optimizer:/suite:ro" \
  "$road_image" python -B /suite/native/verify_http.py
test "$api_start_times" = "$(docker inspect --format '{{.State.StartedAt}}' "${api_ids[@]}")"
test "$(docker network inspect --format '{{.Internal}} {{len .Containers}}' "$optimizer_network")" = 'true 3'

export RB_REPLICA_PRIMARY_BASE="http://$api_ip:8080"
export RB_REPLICA_CONTROL="$RB_RELEASE_WORK/replica" RB_REPLICA_PRIMARY_ID="${api_ids[0]}"
export RB_REPLICA_ADDRESS_FORMAT="$api_address_format"
cat > "$RB_REPLICA_CONTROL" <<'EOF'
#!/bin/bash
case "$1" in
  stop) exec docker stop "$RB_REPLICA_PRIMARY_ID" ;;
  start)
    docker start "$RB_REPLICA_PRIMARY_ID" >/dev/null || exit
    address=$(docker inspect --format "$RB_REPLICA_ADDRESS_FORMAT" "$RB_REPLICA_PRIMARY_ID") || exit
    [[ -n "$address" ]] || exit 1
    printf 'http://%s:8080\n' "$address"
    ;;
  *) exit 2 ;;
esac
EOF
chmod 700 "$RB_REPLICA_CONTROL"
python tests/verify_replicas.py

# Rehearse with separate database and proof volumes. Preserve the sealed test source until cleanup.
"${stack[@]}" stop -t 45 web api
unset RB_PROOF_RECONCILIATION_CRON
test "$("$RB_RELEASE_TEST_PSQL" -XqAt -c 'select count(*) > 0 from spring_session')" = t
plan_timings_query=$(cat <<'SQL'
SELECT jsonb_build_object(
    'queue_ms', j.plan_queue_ms, 'proposal_ms', j.plan_proposal_ms, 'matrix_ms', j.result->'matrix_ms',
    'validation_ms', j.result#>'{proposal_timings,validation_ms}',
    'geometry_ms', j.result#>'{proposal_timings,geometry_ms}',
    'matrix_cache_hits', j.result#>'{proposal_timings,matrix_cache_hits}',
    'matrix_cache_misses', j.result#>'{proposal_timings,matrix_cache_misses}')
FROM jobs j JOIN planning_jobs p USING (tenant_id,id)
WHERE j.kind='PLAN' AND j.state='DONE' AND p.published_at IS NOT NULL;
SQL
)
"$RB_RELEASE_TEST_PSQL" -XqAt -v ON_ERROR_STOP=1 -c "$plan_timings_query" > "$RB_RELEASE_WORK/planning-timings.json"
jq -e -s 'length == 1 and (.[0] |
  all(.[]; type == "number" and . >= 0 and . == floor)
  and .proposal_ms >= .queue_ms and .proposal_ms >= .matrix_ms
  and .proposal_ms >= .validation_ms and .proposal_ms >= .geometry_ms
  and .matrix_cache_hits == 1 and .matrix_cache_misses == 0)' "$RB_RELEASE_WORK/planning-timings.json" >/dev/null
attempt_snapshot_query=$(cat <<'SQL'
SET TIME ZONE 'UTC';
SELECT count(*) || '/' || encode(sha256(convert_to(
    coalesce(jsonb_agg(a ORDER BY a.tenant_id, a.delivery_id, a.applied_revision)::text, '[]'), 'UTF8')), 'hex')
FROM delivery_attempts a;
SQL
)
source_attempt_snapshot=$("$RB_RELEASE_TEST_PSQL" -XqAt -v ON_ERROR_STOP=1 -c "$attempt_snapshot_query")
[[ "$source_attempt_snapshot" =~ ^[1-9][0-9]*/[a-f0-9]{64}$ ]]
docker cp "${api_ids[0]}:/app/proofs" "$RB_RELEASE_WORK/source-proofs"
# GnuPG uses Unix sockets whose paths must fit even when RUNNER_TEMP is long.
gpg_home=$(mktemp -d /tmp/rb-release-gpg.XXXXXX)
gpg=(gpg --no-options --batch --homedir "$gpg_home")
"${gpg[@]}" --pinentry-mode loopback --passphrase '' --quick-generate-key 'RouteBridge Recovery Fixture' ed25519 sign 1d
signer=$("${gpg[@]}" --with-colons --list-secret-keys | awk -F: '$1 == "fpr" && !first++ {print $10}')
"${gpg[@]}" --pinentry-mode loopback --passphrase '' --quick-add-key "$signer" cv25519 encr 1d
export COMPOSE_FILE="$RB_RELEASE_ROOT/compose.release.yml:$RB_RELEASE_WORK/db.yml"
archive="$RB_RELEASE_WORK/recovery.gpg"
backup=(python infra/backup.py --compose --gpg-home "$gpg_home")
COMPOSE_PROJECT_NAME="$RB_RELEASE_PROJECT" "${backup[@]}" create --database routebridge \
  --proofs "$RB_RELEASE_WORK/source-proofs" --archive "$archive" --signer "$signer" --recipient "$signer"

"${recovered[@]}" up -d --no-deps --pull never --wait --wait-timeout 90 db
"${recovered[@]}" exec -T db createdb -U "$RB_MIGRATION_USER" -T template0 routebridge_recovery
restored_psql=("${recovered[@]}" exec -T db psql -U "$RB_MIGRATION_USER" -d routebridge_recovery -XqAt -v ON_ERROR_STOP=1)
"${restored_psql[@]}" <<'SQL'
GRANT CONNECT ON DATABASE routebridge_recovery TO routebridge_app;
GRANT USAGE ON SCHEMA public TO routebridge_app;
ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO routebridge_app;
SQL
"${gpg[@]}" --decrypt --output "$RB_RELEASE_WORK/original.zip" "$archive"
python - "$RB_RELEASE_WORK/original.zip" "$RB_RELEASE_WORK/mismatch.zip" <<'PY'
import json
import sys
from zipfile import ZipFile

with ZipFile(sys.argv[1]) as source, ZipFile(sys.argv[2], "w") as target:
    manifest = json.loads(source.read("manifest.json"))
    manifest["catalog"]["deliveries"] += 1
    for name in source.namelist():
        if name != "manifest.json":
            target.writestr(name, source.read(name))
    target.writestr("manifest.json", json.dumps(manifest))
PY
"${gpg[@]}" --trust-model always --local-user "$signer" --recipient "$signer" \
  --output "$RB_RELEASE_WORK/mismatch.gpg" --sign --encrypt "$RB_RELEASE_WORK/mismatch.zip"
if COMPOSE_PROJECT_NAME="$recovery_project" "${backup[@]}" restore --database routebridge_recovery \
  --proofs "$RB_RELEASE_WORK/rejected-proofs" --archive "$RB_RELEASE_WORK/mismatch.gpg" --signer "$signer" \
  --work-dir "$RB_RELEASE_WORK" > "$RB_RELEASE_WORK/mismatch-restore.log" 2>&1; then
  echo 'Restore accepted an inconsistent signed inventory.' >&2
  exit 1
fi
if ! grep -qF 'Restored database inventory differs from the signed manifest' "$RB_RELEASE_WORK/mismatch-restore.log"; then
  cat "$RB_RELEASE_WORK/mismatch-restore.log" >&2
  exit 1
fi
test ! -e "$RB_RELEASE_WORK/rejected-proofs"
assert_empty_recovery() {
  test "$("${restored_psql[@]}" -c "SELECT to_regclass('public.tenants') IS NULL AND to_regclass('public.flyway_schema_history') IS NULL
    AND NOT EXISTS (SELECT 1 FROM pg_extension WHERE extname <> 'plpgsql')")" = t
}
assert_empty_recovery
printf 'Rejected the inconsistent signed inventory and kept the recovery database empty.\n'
name_limit=$(getconf NAME_MAX "$RB_RELEASE_WORK")
invalid_proof_name=$(printf '%*s' "$((name_limit + 1))" '' | tr ' ' x)
if LC_ALL=C COMPOSE_PROJECT_NAME="$recovery_project" "${backup[@]}" restore --database routebridge_recovery \
  --proofs "$RB_RELEASE_WORK/$invalid_proof_name" --archive "$archive" --signer "$signer" \
  --work-dir "$RB_RELEASE_WORK" > "$RB_RELEASE_WORK/publish-restore.log" 2>&1; then
  echo 'Restore committed despite a proof directory that could not be published.' >&2
  exit 1
fi
if ! grep -qF 'File name too long' "$RB_RELEASE_WORK/publish-restore.log"; then
  cat "$RB_RELEASE_WORK/publish-restore.log" >&2
  exit 1
fi
assert_empty_recovery
printf 'Kept the recovery database empty when the proof directory could not be published.\n'
restore_started=$SECONDS
COMPOSE_PROJECT_NAME="$recovery_project" "${backup[@]}" restore --database routebridge_recovery \
  --proofs "$RB_RELEASE_WORK/restored-proofs" --archive "$archive" --signer "$signer" --work-dir "$RB_RELEASE_WORK"
validation=$("${restored_psql[@]}" <<'SQL'
SELECT (SELECT count(*) FROM proof_intents WHERE sha256 IS NOT NULL AND erase_requested_at IS NULL)
    || '/' || (SELECT count(*) FROM cash_transactions WHERE type='COLLECTED' AND amount_minor=1250 AND currency='MDL')
    || '/' || (SELECT count(*) FROM spring_session)
    || '/' || (SELECT count(*) FROM spring_session_attributes)
    || '/' || (SELECT count(*) FROM request_address_windows)
    || '/' || (SELECT count(*) FROM confirmation_files f
       WHERE f.kind='RECEIPT' AND f.signer_commitment IS NOT NULL
         AND NOT EXISTS (SELECT 1 FROM proof_intents p WHERE (p.tenant_id,p.id)=(f.tenant_id,f.proof_id)));
SQL
)
test "$validation" = 3/1/0/0/0/1
read -r erasure_tenant erasure_id < <(python - "$fixture" <<'PY'
import json
import sys
from uuid import UUID
with open(sys.argv[1], encoding="utf-8") as fixture:
    data = json.load(fixture)
print(UUID(data["tenant"]), UUID(data["pending_erasure"]))
PY
)
erased_proof_path="$erasure_tenant/$erasure_id"
if [[ ! -s "$RB_RELEASE_WORK/source-proofs/$erased_proof_path" || -e "$RB_RELEASE_WORK/restored-proofs/$erased_proof_path" ]]; then
  printf '%s\n' 'The pending erasure must retain source bytes and exclude them from the restored archive.' >&2
  exit 1
fi
erasure_requeued=$("${restored_psql[@]}" -v "tenant=$erasure_tenant" -v "proof=$erasure_id" <<'SQL'
UPDATE proof_intents SET erase_retry_at=statement_timestamp()
WHERE tenant_id=:'tenant' AND id=:'proof' AND erase_requested_at IS NOT NULL AND erased_at IS NULL
RETURNING id;
SQL
)
if [[ "$erasure_requeued" != "$erasure_id" ]]; then
  printf '%s\n' 'The signed backup did not restore the pending proof erasure.' >&2
  exit 1
fi
"${restored_psql[@]}" -c "$plan_timings_query" | cmp -s "$RB_RELEASE_WORK/planning-timings.json" -
printf 'Verified that the signed backup retained the published planning measurements.\n'
restored_attempt_snapshot=$("${restored_psql[@]}" -c "$attempt_snapshot_query")
if [[ "$restored_attempt_snapshot" != "$source_attempt_snapshot" ]]; then
  echo 'Restored delivery attempts or their applied revisions differ from the backup source.' >&2
  exit 1
fi
export RB_DB_URL=jdbc:postgresql://db:5432/routebridge_recovery
copy_proofs() {
  bash infra/restore-proof-volume.sh "$1" --project-directory "$RB_RELEASE_ROOT" \
    -f compose.release.yml -f "$RB_RELEASE_WORK/db.yml" -p "$recovery_project"
}
mkdir "$RB_RELEASE_WORK/failed-move-tools"
export RB_TEST_ORIGINAL_TAR=$(command -v tar)
cat > "$RB_RELEASE_WORK/failed-move-tools/tar" <<'EOF'
#!/bin/sh
"$RB_TEST_ORIGINAL_TAR" "$@" || exit $?
exit 65
EOF
chmod 700 "$RB_RELEASE_WORK/failed-move-tools/tar"
transfer_status=0
PATH="$RB_RELEASE_WORK/failed-move-tools:$PATH" copy_proofs "$RB_RELEASE_WORK/restored-proofs" || transfer_status=$?
test "$transfer_status" = 65
"${recovered[@]}" run --rm --no-deps --pull never -T --user 0:0 --entrypoint sh api -ec \
  'test -z "$(ls -A /app/proofs)"'
printf 'Discarded an unconfirmed proof transfer without publishing files.\n'
copy_proofs "$RB_RELEASE_WORK/restored-proofs"
copy_proofs "$RB_RELEASE_WORK/restored-proofs"
cp -R "$RB_RELEASE_WORK/restored-proofs" "$RB_RELEASE_WORK/mismatched-proofs"
changed_proof=$(find "$RB_RELEASE_WORK/mismatched-proofs" -type f -print -quit)
printf 'different bytes' >> "$changed_proof"
if copy_proofs "$RB_RELEASE_WORK/mismatched-proofs" > "$RB_RELEASE_WORK/proof-copy-conflict.log" 2>&1; then
  echo 'Copy accepted mismatched files in a populated volume.' >&2
  exit 1
fi
if ! grep -qF 'Existing files were preserved' "$RB_RELEASE_WORK/proof-copy-conflict.log"; then
  cat "$RB_RELEASE_WORK/proof-copy-conflict.log" >&2
  exit 1
fi
printf 'Repeated an identical proof copy and refused a conflicting copy.\n'
# Emulate residual copies from an older restored volume before the restored worker starts.
"${recovered[@]}" run --rm --no-deps --pull never -T --entrypoint sh api -ec '
  umask 077
  tenant="/app/proofs/$1"
  quarantine="/app/proofs/.quarantine/$1/$2"
  stage="$tenant/upload-$2-99999.tmp"
  mkdir -p "$quarantine"
  tee "$tenant/$2" "$stage" "$quarantine/fixture" >/dev/null
  test -s "$tenant/$2" && test -s "$stage" && test -s "$quarantine/fixture"
' fixture "$erasure_tenant" "$erasure_id" < "$RB_RELEASE_WORK/source-proofs/$erased_proof_path"
export RB_RELEASE_ERASE_DELAY_MS=1000
RB_INGRESS_PROXY_IP=$(ingress_peer "$recovery_project")
"${recovered[@]}" up -d --pull never --wait --wait-timeout 180
assert_release_images "${recovered[@]}"
RB_RELEASE_PROJECT="$recovery_project" RB_RELEASE_TEST_DATABASE=routebridge_recovery \
  python tests/verify_release.py --verify-recovery "$fixture"
"${recovered[@]}" exec -T api sh -ec '
  test ! -e "/app/proofs/$1/$2"
  test ! -e "/app/proofs/$1/upload-$2-99999.tmp"
  test ! -e "/app/proofs/.quarantine/$1/$2"
' fixture "$erasure_tenant" "$erasure_id"
printf 'Verified restored proof erasure and removed residual active, temporary and quarantined copies.\n'
test "$("${restored_psql[@]}" -c "SELECT count(*) FROM proof_intents WHERE sha256 IS NOT NULL")" = 4
test "$("${restored_psql[@]}" -c "SELECT count(*) FROM cash_transactions WHERE type='COLLECTED' AND amount_minor=1250 AND currency='MDL'")" = 1
test "$("${restored_psql[@]}" -c "$attempt_snapshot_query")" = "$source_attempt_snapshot"
restore_seconds=$((SECONDS - restore_started))
printf 'Synthetic recovery from a signed backup took %s seconds.\n' "$restore_seconds"
if [[ -n "${RB_RELEASE_LEGACY_JAR:-}" ]]; then
  source tests/verify-release-upgrade.sh
  verify_release_upgrade
fi
if [[ -n "${RB_RELEASE_FUNCTIONAL_REPORT:-}" ]]; then
  python - "$RB_RELEASE_FUNCTIONAL_REPORT" "$RB_RELEASE_WORK/tested-images.tsv" "$restore_seconds" \
    "$RB_RELEASE_WORK/upgrade-evidence.json" "$RB_RELEASE_WORK/planning-timings.json" "$RB_RELEASE_WORK/offline-route-shell.json" <<'PY'
import json
from pathlib import Path
import sys

path, source = map(Path, sys.argv[1:3])
upgrade = Path(sys.argv[4])
planning_timings = Path(sys.argv[5])
offline_shell = Path(sys.argv[6])
images = {}
for line in source.read_text(encoding="utf-8").splitlines():
    component, reference, image_id = line.split("\t")
    images[component] = {"reference": reference, "image_id": image_id}
with path.open("x", encoding="utf-8") as report:
    json.dump({
        "schema_version": 1,
        "result": "passed",
        "fixture": "synthetic",
        "images": images,
        "optimizer_outage_recovery": True,
        "native_optimizer_http": True,
        "session_gateway_retry": True,
        "https_ingress": True,
        "offline_route_shell": json.loads(offline_shell.read_text(encoding="utf-8")),
        "proof_integrity_download": True,
        "proof_reconciliation": True,
        "proof_erasure_recovery": True,
        "restored_planning_timings": json.loads(planning_timings.read_text(encoding="utf-8")),
        "signed_backup_recovery_seconds": int(sys.argv[3]),
        "upgrade_recovery": json.loads(upgrade.read_text(encoding="utf-8")) if upgrade.exists() else None,
    }, report, indent=2)
    report.write("\n")
PY
fi
