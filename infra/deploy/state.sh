#!/usr/bin/env bash
# Shared by deploy, backup, restore and the isolated release rehearsal.

snapshot_files=(REVISION PUBLIC_HOST BACKUP_AT LEDGER_COVERAGE globals.sql.gz calorie_app.dump keycloak.dump catalog.tar.gz photo.tar.gz)

configure_state() {
  runtime_env="$(realpath -e "$1")"
  export PUBLIC_HOST="$2"
  local project="$3"
  [[ "$PUBLIC_HOST" =~ ^([a-z0-9][a-z0-9-]*\.)+[a-z][a-z0-9-]+$ && ${#PUBLIC_HOST} -le 253 ]]
  [[ "$project" == calorie-public || "$project" =~ ^calorie-rehearsal-[a-z0-9-]+$ ]]
  state="$(dirname "$runtime_env")"
  export CALORIE_GATEWAY_DIR="$state/gateway"
  compose=(docker compose --env-file "$runtime_env" --project-name "$project" -f infra/deploy/compose.yaml)
}

close_gateway() {
  mkdir -p "$CALORIE_GATEWAY_DIR"
  rm -f -- "$CALORIE_GATEWAY_DIR/ready"
}

open_gateway() {
  printf '%s\n' "$CALORIE_RELEASE" > "$CALORIE_GATEWAY_DIR/ready.pending"
  mv -T -- "$CALORIE_GATEWAY_DIR/ready.pending" "$CALORIE_GATEWAY_DIR/ready"
}

migrate_realm() {
  "${compose[@]}" run --rm --no-deps -T realm-migrate
  "${compose[@]}" run --rm --no-deps -T realm-migrate \
    python /maintenance/migrate_username.py --private-keycloak --apply
  local plan
  plan="$("${compose[@]}" run --rm --no-deps -T realm-migrate)"
  printf '%s\n' "$plan"
  [[ "$plan" == *'Realm already supports separate usernames, email login, optional names and both Android callbacks.'* ]]
}

base_image_tag() {
  local name="$1" reference="$2"
  [[ "$reference" =~ ^${name}:[A-Za-z0-9._-]+@sha256:[0-9a-f]{64}$ ]] || return 1
  printf 'calorie-%s:sha256-%s\n' "$name" "${reference##*@sha256:}"
}

use_bundled_base_images() {
  unset CALORIE_POSTGRES_IMAGE CALORIE_CADDY_IMAGE CALORIE_BASE_PULL_POLICY
  [[ -f BASE_IMAGES ]] || return 0
  local entries reference image_id extra
  mapfile -t entries < BASE_IMAGES
  [[ "${#entries[@]}" == 2 ]] || return 1
  read -r reference image_id extra <<< "${entries[0]}"
  [[ "$image_id" =~ ^sha256:[0-9a-f]{64}$ && -z "$extra" ]] || return 1
  CALORIE_POSTGRES_IMAGE="$(base_image_tag postgres "$reference")" || return 1
  bundled_postgres_id="$image_id"
  read -r reference image_id extra <<< "${entries[1]}"
  [[ "$image_id" =~ ^sha256:[0-9a-f]{64}$ && -z "$extra" ]] || return 1
  CALORIE_CADDY_IMAGE="$(base_image_tag caddy "$reference")" || return 1
  bundled_caddy_id="$image_id"
  export CALORIE_POSTGRES_IMAGE CALORIE_CADDY_IMAGE CALORIE_BASE_PULL_POLICY=never
}

use_bundle() {
  local expected="$1"
  [[ "$expected" =~ ^[0-9a-f]{40}$ ]]
  sha256sum --check SHA256SUMS || return 1
  export CALORIE_RELEASE
  CALORIE_RELEASE="$(cat REVISION)"
  [[ "$CALORIE_RELEASE" == "$expected" ]] || { echo "Bundle is for a different commit" >&2; return 1; }
  export CALORIE_PLATFORM=linux/arm64
  case "$(docker info --format '{{.OSType}}/{{.Architecture}}')" in
    linux/aarch64|linux/arm64) ;;
    *) echo "This bundle requires a Linux ARM64 Docker host" >&2; return 1 ;;
  esac
  use_bundled_base_images || { echo "Invalid bundled base-image manifest" >&2; return 1; }
}

load_images() {
  docker load --input images.tar.gz || return 1
  verify_loaded_images
}

verify_loaded_images() {
  local image actual
  for image in "calorie-backend:$CALORIE_RELEASE" "calorie-keycloak:$CALORIE_RELEASE"; do
    [[ "$(docker image inspect -f '{{.Os}}/{{.Architecture}}' "$image")" == "$CALORIE_PLATFORM" ]] || return 1
    [[ "$(docker image inspect -f '{{index .Config.Labels "org.opencontainers.image.revision"}}' "$image")" == "$CALORIE_RELEASE" ]] || return 1
  done
  if [[ -v CALORIE_POSTGRES_IMAGE ]]; then
    actual="$(docker image inspect -f '{{.Os}}/{{.Architecture}} {{.Id}}' "$CALORIE_POSTGRES_IMAGE")"
    [[ "$actual" == "$CALORIE_PLATFORM $bundled_postgres_id" ]] || { echo "Invalid bundled PostgreSQL image" >&2; return 1; }
    actual="$(docker image inspect -f '{{.Os}}/{{.Architecture}} {{.Id}}' "$CALORIE_CADDY_IMAGE")"
    [[ "$actual" == "$CALORIE_PLATFORM $bundled_caddy_id" ]] || { echo "Invalid bundled Caddy image" >&2; return 1; }
  fi
}

lock_state() {
  exec 9>"$state/deploy.lock"
  flock -n 9 || { echo "Another deployment or state operation holds the lock" >&2; exit 1; }
}

running_writers() {
  local running service
  running="$("${compose[@]}" --profile ai ps --status running --services)"
  writers=()
  for service in worker api keycloak; do
    if grep -Fxq "$service" <<< "$running"; then
      writers+=("$service")
    fi
  done
}

resume_writers() {
  if (( ${#writers[@]} )); then
    "${compose[@]}" --profile ai start "${writers[@]}"
  fi
}

snapshot_state() (
  set -euo pipefail
  local revision="$1" destination="$2" staging
  [[ "$revision" =~ ^[0-9a-f]{40}$ ]]
  mkdir -p "$destination"
  staging="$(mktemp -d "$destination/.backup.XXXXXXXX")"
  trap 'rm -rf -- "${staging:-}"' EXIT

  printf '%s\n' "$revision" > "$staging/REVISION"
  printf '%s\n' "$PUBLIC_HOST" > "$staging/PUBLIC_HOST"
  date -u +%Y-%m-%dT%H:%M:%SZ > "$staging/BACKUP_AT"
  local coverage
  coverage="$("${compose[@]}" exec -T postgres psql --no-password -XAt -v ON_ERROR_STOP=1 \
    -U postgres -d calorie_app <<'SQL'
SELECT CASE WHEN s.receiver_id IS NULL THEN 'unconfigured'
            WHEN r.sequence IS NOT NULL THEN 'acknowledged'
            ELSE 'pending' END
FROM app.deletion_ledger_source s
LEFT JOIN app.deletion_ledger_receipts r ON r.sequence=s.next_sequence-1
  AND r.sequence=s.ack_sequence AND r.chain_hash=s.head_hash AND r.chain_hash=s.ack_hash
  AND r.receiver_id=s.receiver_id
WHERE s.id=1;
SQL
)"
  if [[ "$coverage" != unconfigured && "$coverage" != acknowledged ]]; then
    echo "The deletion ledger has no confirmed snapshot prefix. Deliver the pending records before taking a recoverable backup." >&2
    return 1
  fi
  if [[ "${CALORIE_REQUIRE_LEDGER_ACK:-0}" == 1 && "$coverage" != acknowledged ]]; then
    echo "This backup requires an acknowledged deletion ledger prefix." >&2
    return 1
  fi
  printf '%s\n' "$coverage" > "$staging/LEDGER_COVERAGE"
  # PostgreSQL backups include role grants and password hashes. Keep them private.
  "${compose[@]}" exec -T postgres pg_dumpall --no-password --globals-only -U postgres \
    | gzip -1 > "$staging/globals.sql.gz"
  local database
  for database in calorie_app keycloak; do
    "${compose[@]}" exec -T postgres pg_dump --no-password --format=custom -U postgres "$database" \
      > "$staging/$database.dump"
    "${compose[@]}" exec -T postgres pg_restore --list < "$staging/$database.dump" > /dev/null
  done
  local volume
  for volume in catalog photo; do
    "${compose[@]}" run --rm --no-deps -T --user 0:0 --entrypoint tar api \
      -C "/app/var/$volume" --numeric-owner -cpf - . | gzip -1 > "$staging/$volume.tar.gz"
  done
  (
    cd "$staging"
    sha256sum "${snapshot_files[@]}" > SHA256SUMS
  )
  local target
  target="$destination/$(date -u +%Y%m%dT%H%M%SZ)-$revision-${staging##*.}"
  mv -T -- "$staging" "$target"
  trap - EXIT
  printf '%s\n' "$target"
)

check_snapshot() {
  local source="$1"
  (
    cd "$source"
    local file
    for file in SHA256SUMS "${snapshot_files[@]}"; do
      [[ -f "$file" && ! -L "$file" ]] || return 1
    done
    diff -q SHA256SUMS <(sha256sum "${snapshot_files[@]}") || return 1
    [[ "$(cat REVISION)" == "$CALORIE_RELEASE" && "$(cat PUBLIC_HOST)" == "$PUBLIC_HOST" ]]
  )
}

restore_snapshot() {
  local source="$1" project="$2"
  check_snapshot "$source" || { echo "Backup checksums, revision or hostname do not match." >&2; return 1; }
  local containers
  containers="$("${compose[@]}" ps --all -q)" || return 1
  [[ -z "$containers" ]] || { echo "Restore target already contains containers." >&2; return 1; }
  local volume
  for volume in postgres_data catalog_data photo_data caddy_data caddy_config; do
    if docker volume inspect "${project}_$volume" > /dev/null 2>&1; then
      printf 'Restore target already contains volume %s_%s\n' "$project" "$volume" >&2
      return 1
    fi
  done
  if [[ "$project" == calorie-public ]]; then
    close_gateway
    {
      cat "$source/REVISION" "$source/PUBLIC_HOST" "$source/BACKUP_AT" "$source/LEDGER_COVERAGE"
      sha256sum "$source/SHA256SUMS"
    } > "$state/recovery-pending"
  fi
  local restore_compose=("${compose[@]}" -f infra/deploy/compose.restore.yaml)
  "${restore_compose[@]}" up -d --wait --wait-timeout 180 postgres
  # The official image already creates the singleton bootstrap postgres role.
  # Keep ALTER ROLE and all other restored roles, credentials and grants.
  gzip -dc "$source/globals.sql.gz" \
    | sed '/^CREATE ROLE postgres;$/d' \
    | "${restore_compose[@]}" exec -T postgres psql --no-password -X -v ON_ERROR_STOP=1 -U postgres -d postgres
  local database
  for database in calorie_app keycloak; do
    "${restore_compose[@]}" exec -T postgres pg_restore --no-password --create --exit-on-error \
      -U postgres --dbname=postgres < "$source/$database.dump"
  done
  for volume in catalog photo; do
    gzip -dc "$source/$volume.tar.gz" | "${compose[@]}" run --rm --no-deps -T --user 0:0 --entrypoint tar api \
      -C "/app/var/$volume" --numeric-owner -xpf -
  done
  "${restore_compose[@]}" exec -T postgres psql --no-password -X -v ON_ERROR_STOP=1 -U postgres -d calorie_app <<'SQL'
BEGIN;
UPDATE app.nemesis_control SET enabled=false;
UPDATE app.installation_state SET sync_epoch=gen_random_uuid() WHERE id=1;
DELETE FROM app.sync_sessions;
UPDATE app.ai_controls SET dispatch_open=false, closed_at=coalesce(closed_at,clock_timestamp()) WHERE id=1;
COMMIT;
SQL
  printf 'Restored application and identity data for %s into %s\n' "$CALORIE_RELEASE" "$project"
}
