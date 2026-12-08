#!/usr/bin/env bash
set -euo pipefail
umask 077

cd "$(dirname "$0")/.."
: "${RB_DB_USER:?Set the local PostgreSQL test role}"
: "${RB_DB_PASSWORD:?Set the local PostgreSQL test password}"
port=${1:?Pass the local PostgreSQL test port}
if [[ ! "$port" =~ ^[0-9]{1,5}$ ]] || ((10#$port < 1 || 10#$port > 65535)); then
    printf '%s\n' 'Enter a valid PostgreSQL test port.' >&2
    exit 2
fi
export PGHOST=127.0.0.1 PGPORT="$port" PGUSER="$RB_DB_USER" PGPASSWORD="$RB_DB_PASSWORD"
unset PGHOSTADDR PGSERVICE PGOPTIONS RB_MIGRATION_USER RB_MIGRATION_PASSWORD
unset RB_BOOTSTRAP_EMAIL RB_BOOTSTRAP_PASSWORD RB_BOOTSTRAP_COMPANY
unset RB_CRM_BACKUP_FIXTURE_ID_FILE RB_CRM_RESTORED_WRITE

work=$(mktemp -d "${RUNNER_TEMP:-${TMPDIR:-/tmp}}/routebridge-outbox.XXXXXX")
gpg_home=
databases=()
cleanup() {
    local status=$? db
    if [[ -n "${databases[0]:-}" ]]; then
        for db in "${databases[@]}"; do
            "${psql[@]}" -d postgres -c "DROP DATABASE \"$db\"" || status=1
        done
    fi
    if [[ -n "$gpg_home" ]]; then
        gpgconf --homedir "$gpg_home" --kill gpg-agent || true
        rm -rf -- "$gpg_home"
    fi
    rm -rf -- "$work"
    exit "$status"
}
trap cleanup EXIT

pg_bin=${RB_CRM_BACKUP_PG_BIN:-}
if [[ -n "${RB_CRM_BACKUP_PG_CONTAINER:-}" ]]; then
    # Use matching client tools from the same PostgreSQL service container in CI.
    pg_bin="$work/pg-bin"
    mkdir -p "$pg_bin"
    for tool in psql pg_dump pg_restore; do
        cat > "$pg_bin/$tool" <<'EOF'
#!/bin/sh
exec docker exec -i --env PGPASSWORD "$RB_CRM_BACKUP_PG_CONTAINER" "${0##*/}" --username "$PGUSER" "$@"
EOF
        chmod 700 "$pg_bin/$tool"
    done
fi
psql=("${pg_bin:+$pg_bin/}psql" -XqAtw -v ON_ERROR_STOP=1)
suffix=$(openssl rand -hex 6)
source_db="rb_outbox_source_$suffix"
restored_db="rb_outbox_restored_$suffix"
for db in "$source_db" "$restored_db"; do
    "${psql[@]}" -d postgres -c "CREATE DATABASE \"$db\" TEMPLATE template0"
    databases+=("$db")
done

export RB_PROOF_DIR="$work/source-proofs"
mkdir "$RB_PROOF_DIR"
fixture="$work/job-id"
RB_CRM_INTEGRATION_DB="jdbc:postgresql://127.0.0.1:$port/$source_db" RB_CRM_BACKUP_FIXTURE_ID_FILE="$fixture" \
    mvn -B -ntp -f backend/pom.xml '-Dtest=CrmRecoveryTest#createsPendingWriteForBackupRecovery' test
job=$(cat "$fixture")
[[ "$job" =~ ^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$ ]]

# GnuPG uses Unix sockets with a short path limit.
gpg_home=$(mktemp -d /tmp/rb-outbox-gpg.XXXXXX)
gpg=(gpg --no-options --batch --homedir "$gpg_home")
"${gpg[@]}" --pinentry-mode loopback --passphrase '' --quick-generate-key 'RouteBridge CRM Recovery Test' ed25519 sign 1d
signer=$("${gpg[@]}" --with-colons --list-secret-keys | awk -F: '$1 == "fpr" && !first++ {print $10}')
"${gpg[@]}" --pinentry-mode loopback --passphrase '' --quick-add-key "$signer" cv25519 encr 1d
backup=(python3 infra/backup.py --gpg-home "$gpg_home")
if [[ -n "$pg_bin" ]]; then backup+=(--pg-bin "$pg_bin"); fi
archive="$work/outbox.gpg"
"${backup[@]}" create --database "$source_db" --proofs "$RB_PROOF_DIR" --archive "$archive" \
    --signer "$signer" --recipient "$signer"
export RB_PROOF_DIR="$work/restored-proofs"
"${backup[@]}" restore --database "$restored_db" --proofs "$RB_PROOF_DIR" --archive "$archive" \
    --signer "$signer" --work-dir "$work"
RB_CRM_INTEGRATION_DB="jdbc:postgresql://127.0.0.1:$port/$restored_db" RB_CRM_RESTORED_WRITE="$job" \
    mvn -B -ntp -f backend/pom.xml '-Dtest=CrmRecoveryTest#resumesAnOutboxJobRestoredFromBackup' test

for db in "$source_db" "$restored_db"; do
    state=$("${psql[@]}" -d "$db" -v "job=$job" <<'SQL'
SELECT o.state || ':' || j.attempts::text
FROM outbox o JOIN jobs j ON j.tenant_id=o.tenant_id AND j.dedupe_key=o.id::text
WHERE j.id=:'job'::uuid;
SQL
)
    if [[ "$db" == "$source_db" ]]; then expected=PENDING:0; else expected=SENT:1; fi
    if [[ "$state" != "$expected" ]]; then
        printf 'Expected CRM recovery state %s, received %s.\n' "$expected" "$state" >&2
        exit 1
    fi
done
printf '%s\n' 'Signed CRM recovery verified: source PENDING:0 and restored SENT:1.'
