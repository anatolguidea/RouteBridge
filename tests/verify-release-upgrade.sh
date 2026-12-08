# Sourced by verify-release-stack.sh after its same-version recovery check.

start_upgrade_api() {
  local project=$1
  shift
  "$@" up -d --pull never --wait --wait-timeout 180 road api
  RB_INGRESS_PROXY_IP=$(ingress_peer "$project") "$@" up -d --no-deps --pull never --wait --wait-timeout 90 web
}

verify_release_upgrade() {
  local -x RB_DB_URL=jdbc:postgresql://db:5432/routebridge
  local -x RB_RELEASE_PREVIOUS_SERVICE_AREA
  local legacy_project="$RB_RELEASE_PROJECT-v33" rollback_project="$RB_RELEASE_PROJECT-rollback"
  local legacy_overlay="$RB_RELEASE_WORK/previous.yml" fixture="$RB_RELEASE_WORK/upgrade-fixture.json"
  local checkpoint="$RB_RELEASE_WORK/upgrade.gpg" schema_query new_version legacy_id candidate_id
  local proof_volume_format='{{range .Mounts}}{{if eq .Destination "/app/proofs"}}{{.Name}}{{end}}{{end}}'
  local legacy_volume rollback_volume
  local -a upgraded=("${compose[@]}" -p "$legacy_project")
  schema_query="SELECT version FROM flyway_schema_history WHERE success AND version IS NOT NULL ORDER BY installed_rank DESC LIMIT 1"
  new_version=$("$RB_RELEASE_TEST_PSQL" -XqAtw -c "$schema_query")
  [[ "$new_version" =~ ^[0-9]+$ && "$new_version" -gt 33 ]]

  install -m 0644 "$RB_RELEASE_LEGACY_JAR" "$RB_RELEASE_WORK/previous.jar"
  RB_RELEASE_PREVIOUS_SERVICE_AREA=$(cat "$RB_RELEASE_WORK/service-area.geojson")
  cat > "$legacy_overlay" <<'YAML'
services:
  migrate:
    volumes:
      - ${RB_RELEASE_WORK}/previous.jar:/app/routebridge.jar:ro
  api:
    volumes:
      - ${RB_RELEASE_WORK}/previous.jar:/app/routebridge.jar:ro
    environment:
      RB_SERVICE_AREA_GEOJSON: ${RB_RELEASE_PREVIOUS_SERVICE_AREA:-}
  road:
    environment:
      RB_TEST_OSRM_V33: '1'
YAML
  legacy=("${compose[@]}" -f "$legacy_overlay" -p "$legacy_project")
  rollback=("${compose[@]}" -f "$legacy_overlay" -p "$rollback_project")

  "${recovered[@]}" stop -t 45 web api
  start_upgrade_api "$legacy_project" "${legacy[@]}"
  test "$(RB_RELEASE_PROJECT="$legacy_project" "$RB_RELEASE_TEST_PSQL" -XqAtw -c "$schema_query")" = 33
  RB_RELEASE_PROJECT="$legacy_project" python tests/verify_release_upgrade.py prepare "$fixture"
  "${legacy[@]}" stop -t 45 web api
  legacy_id=$("${legacy[@]}" ps -aq api)
  legacy_volume=$(docker inspect --format "$proof_volume_format" "$legacy_id")
  test -n "$legacy_volume"
  docker cp "$legacy_id:/app/proofs" "$RB_RELEASE_WORK/upgrade-source-proofs"
  COMPOSE_PROJECT_NAME="$legacy_project" "${backup[@]}" create --database routebridge \
    --proofs "$RB_RELEASE_WORK/upgrade-source-proofs" --archive "$checkpoint" --signer "$signer" --recipient "$signer"

  # Migrate the original V33 database and keep its proof volume in place.
  start_upgrade_api "$legacy_project" "${upgraded[@]}"
  candidate_id=$("${upgraded[@]}" ps -q api)
  test "$candidate_id" != "$legacy_id"
  test "$(docker inspect --format "$proof_volume_format" "$candidate_id")" = "$legacy_volume"
  for candidate_id in "$candidate_id" "$("${upgraded[@]}" ps -aq migrate)"; do
    test "$(docker inspect --format '{{.Image}}' "$candidate_id")" = "${release_ids[api]}"
    test "$(docker inspect --format '{{range .Mounts}}{{if eq .Destination "/app/routebridge.jar"}}legacy{{end}}{{end}}' "$candidate_id")" = ''
  done
  test "$(RB_RELEASE_PROJECT="$legacy_project" "$RB_RELEASE_TEST_PSQL" -XqAtw -c "$schema_query")" = "$new_version"
  RB_RELEASE_PROJECT="$legacy_project" python tests/verify_release_upgrade.py verify "$fixture"
  "${upgraded[@]}" stop -t 45 web api

  # Restore the sealed V33 copy into a different database and proof volume before starting the old API.
  "${rollback[@]}" up -d --no-deps --pull never --wait --wait-timeout 90 db
  "${rollback[@]}" exec -T db createdb -U "$RB_MIGRATION_USER" -T template0 routebridge_rollback
  "${rollback[@]}" exec -T db psql -U "$RB_MIGRATION_USER" -d routebridge_rollback -Xqw -v ON_ERROR_STOP=1 <<'SQL'
GRANT CONNECT ON DATABASE routebridge_rollback TO routebridge_app;
GRANT USAGE ON SCHEMA public TO routebridge_app;
ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO routebridge_app;
SQL
  COMPOSE_PROJECT_NAME="$rollback_project" "${backup[@]}" restore --database routebridge_rollback \
    --proofs "$RB_RELEASE_WORK/rollback-proofs" --archive "$checkpoint" --signer "$signer" --work-dir "$RB_RELEASE_WORK"
  RB_DB_URL=jdbc:postgresql://db:5432/routebridge_rollback
  bash infra/restore-proof-volume.sh "$RB_RELEASE_WORK/rollback-proofs" --project-directory "$RB_RELEASE_ROOT" \
    -f compose.release.yml -f "$RB_RELEASE_WORK/db.yml" -f "$legacy_overlay" -p "$rollback_project"
  start_upgrade_api "$rollback_project" "${rollback[@]}"
  rollback_volume=$(docker inspect --format "$proof_volume_format" "$("${rollback[@]}" ps -q api)")
  [[ -n "$rollback_volume" && "$rollback_volume" != "$legacy_volume" ]]
  test "$(RB_RELEASE_PROJECT="$rollback_project" RB_RELEASE_TEST_DATABASE=routebridge_rollback \
    "$RB_RELEASE_TEST_PSQL" -XqAtw -c "$schema_query")" = 33
  RB_RELEASE_PROJECT="$rollback_project" RB_RELEASE_TEST_DATABASE=routebridge_rollback \
    python tests/verify_release_upgrade.py verify "$fixture"
  test "$(RB_RELEASE_PROJECT="$legacy_project" "$RB_RELEASE_TEST_PSQL" -XqAtw -c "$schema_query")" = "$new_version"

  python - "$RB_RELEASE_WORK/upgrade-evidence.json" "$RB_RELEASE_WORK/previous.jar" "$new_version" <<'PY'
import hashlib
import json
from pathlib import Path
import sys

outfile, legacy_jar = map(Path, sys.argv[1:3])
with legacy_jar.open('rb') as jar:
    fingerprint = hashlib.file_digest(jar, 'sha256').hexdigest()
outfile.write_text(json.dumps({
    'baseline_schema': 33,
    'candidate_schema': int(sys.argv[3]),
    'restored_schema': 33,
    'legacy_jar_sha256': fingerprint,
    'signed_restore': True,
    'historical_delivery_and_proofs': True,
    'distinct_rollback_database_and_volume': True,
}), encoding='utf-8')
PY
  printf 'Verified upgrade from Flyway V33 to V%s on the release API and rollback to V33 from a signed backup.\n' "$new_version"
}
