#!/usr/bin/env bash
# Sourced by verify-images.sh, which owns both ephemeral Compose projects.

sql_value() {
  local database="$1" statement="$2"
  shift 2
  "$@" exec -T postgres psql --no-password -X -v ON_ERROR_STOP=1 -At -U postgres -d "$database" -c "$statement"
}

for database in calorie_app keycloak; do
  sql_value "$database" "CREATE TABLE public.release_restore_probe (marker text PRIMARY KEY);
    INSERT INTO public.release_restore_probe VALUES ('$database-before');" "${compose[@]}"
done
epoch="$(sql_value calorie_app 'SELECT sync_epoch FROM app.installation_state WHERE id=1' "${compose[@]}")"
realm="$(sql_value keycloak "SELECT id FROM realm WHERE name='kalorie'" "${compose[@]}")"
[[ -n "$epoch" && -n "$realm" ]]
cp "$work/jwks.json" "$work/source-jwks.json"
for volume in catalog photo; do
  "${compose[@]}" exec -T --user 0:0 api bash -c 'printf "%s" "$1" > "/app/var/$1/.release-restore-probe"' bash "$volume"
done
CALORIE_GATEWAY_DIR="$source_gateway" close_gateway
verify_closed_gateway "${compose[@]}"
"${compose[@]}" stop api keycloak proxy
backup="$(snapshot_state "$CALORIE_RELEASE" "$work/backups")"

# Stage a different candidate state, then reuse the sealed predecessor for rollback.
for database in calorie_app keycloak; do
  sql_value "$database" "UPDATE public.release_restore_probe SET marker='$database-candidate';" "${compose[@]}"
  [[ "$(sql_value "$database" 'SELECT marker FROM public.release_restore_probe' "${compose[@]}")" == "$database-candidate" ]]
done
for volume in catalog photo; do
  "${compose[@]}" run --rm --no-deps -T --user 0:0 --entrypoint bash api \
    -c 'printf "candidate" > "/app/var/$1/.release-restore-probe"' bash "$volume"
done

restore_data() (
  compose=("${restored[@]}")
  restore_snapshot "$backup" "$restore_project"
)

# Reject a changed file before creating any restore state.
printf 'changed' >> "$backup/photo.tar.gz"
if check_snapshot "$backup"; then
  echo "Checksum check accepted a damaged backup." >&2
  exit 1
fi
truncate -s -7 "$backup/photo.tar.gz"
export RESTIC_REPOSITORY="$work/restic-repo" RESTIC_PASSWORD_FILE="$work/restic-password"
printf 'isolated-backup-rehearsal\n' > "$RESTIC_PASSWORD_FILE"
printf 'incorrect-password\n' > "$work/incorrect-password"
restic init
receipt="$(bash infra/deploy/offsite.sh upload "$PUBLIC_HOST" "$CALORIE_RELEASE" "$backup")"
printf 'Encrypted backup receipt: %s\n' "$receipt"
snapshot_id="$(python3 -c 'import json,sys; print(json.load(sys.stdin)["snapshot_id"])' <<< "$receipt")"
if RESTIC_PASSWORD_FILE="$work/incorrect-password" restic snapshots > /dev/null 2>&1; then
  echo "Encrypted copy was readable with the wrong password." >&2
  exit 1
fi
bash infra/deploy/offsite.sh status "$PUBLIC_HOST" 24
bash infra/deploy/offsite.sh plan-retention "$PUBLIC_HOST"
restic check --read-data
backup="$work/downloaded"
bash infra/deploy/offsite.sh download "$PUBLIC_HOST" "$CALORIE_RELEASE" "$snapshot_id" "$backup"
restore_data

if restore_data; then
  echo "Restore unexpectedly accepted a populated target." >&2
  exit 1
fi
for database in calorie_app keycloak; do
  [[ "$(sql_value "$database" 'SELECT marker FROM public.release_restore_probe' "${restored[@]}")" == "$database-before" ]]
done
[[ "$(sql_value keycloak "SELECT id FROM realm WHERE name='kalorie'" "${restored[@]}")" == "$realm" ]]
[[ "$(sql_value calorie_app 'SELECT version_num FROM app.alembic_version' "${restored[@]}")" == "$schema" ]]
[[ "$(sql_value calorie_app 'SELECT sync_epoch FROM app.installation_state WHERE id=1' "${restored[@]}")" != "$epoch" ]]
[[ "$(sql_value calorie_app 'SELECT dispatch_open FROM app.ai_controls WHERE id=1' "${restored[@]}")" == f ]]
for volume in catalog photo; do
  [[ "$("${restored[@]}" run --rm --no-deps -T --entrypoint cat api "/app/var/$volume/.release-restore-probe")" == "$volume" ]]
done

"${restored[@]}" up -d --wait --wait-timeout 180 api keycloak proxy
https_client "$restore_project" "$("${restored[@]}" ps -q proxy)"
verify_closed_gateway "${restored[@]}"
CALORIE_GATEWAY_DIR="$restore_gateway" open_gateway
verify_https
[[ "$("${http[@]}" -o /dev/null -w '%{http_code}' -X POST "$origin/api/v1/me/bootstrap")" == 401 ]]
python3 - "$work/source-jwks.json" "$work/jwks.json" <<'PY'
import json
import sys
from pathlib import Path

source, restored = (json.loads(Path(path).read_text()) for path in sys.argv[1:])
assert {key["kid"] for key in source["keys"]} == {key["kid"] for key in restored["keys"]}
PY
echo "Candidate rollback verified: both predecessor databases, catalog and photo files, new sync epoch, closed AI, HTTPS and original signing keys."
