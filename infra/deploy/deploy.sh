#!/usr/bin/env bash
set -euo pipefail
umask 077

if [[ $# != 3 ]]; then
  echo "Usage: bash infra/deploy/deploy.sh /absolute/path/runtime.env public.example.org EXPECTED_COMMIT" >&2
  exit 2
fi

runtime_env="$(realpath -e "$1")"
export PUBLIC_HOST="$2"
expected="$3"
[[ "$PUBLIC_HOST" =~ ^([a-z0-9][a-z0-9-]*\.)+[a-z][a-z0-9-]+$ && ${#PUBLIC_HOST} -le 253 ]]
[[ "$expected" =~ ^[0-9a-f]{40}$ ]]

cd "$(dirname "${BASH_SOURCE[0]}")/../.."
sha256sum --check SHA256SUMS
export CALORIE_RELEASE
CALORIE_RELEASE="$(cat REVISION)"
[[ "$CALORIE_RELEASE" == "$expected" ]] || { echo "Bundle is for a different commit" >&2; exit 1; }
export CALORIE_PLATFORM=linux/arm64
case "$(docker info --format '{{.OSType}}/{{.Architecture}}')" in
  linux/aarch64|linux/arm64) ;;
  *) echo "This bundle requires a Linux ARM64 Docker host" >&2; exit 1 ;;
esac

state="$(dirname "$runtime_env")"
exec 9>"$state/deploy.lock"
flock -n 9 || { echo "Another deployment holds the lock" >&2; exit 1; }
compose=(docker compose --env-file "$runtime_env" --project-name calorie-public -f infra/deploy/compose.yaml)
live="$("${compose[@]}" config --format json | python3 -c \
  'import json,sys; print(json.load(sys.stdin)["services"]["api"]["environment"]["AI_OPENAI_LIVE_ENABLED"])')"
docker load --input images.tar.gz
for image in "calorie-backend:$CALORIE_RELEASE" "calorie-keycloak:$CALORIE_RELEASE"; do
  [[ "$(docker image inspect -f '{{.Os}}/{{.Architecture}}' "$image")" == "$CALORIE_PLATFORM" ]]
  [[ "$(docker image inspect -f '{{index .Config.Labels "org.opencontainers.image.revision"}}' "$image")" == "$expected" ]]
done

"${compose[@]}" up -d --wait --wait-timeout 120 postgres
if [[ -n "$("${compose[@]}" ps --all -q api)" ]]; then
  # Quiesce application-owned DB writers and preserve both PostgreSQL databases before migration.
  "${compose[@]}" --profile ai stop worker api keycloak
  mkdir -p "$state/backups"
  backup="$state/backups/$(date -u +%Y%m%dT%H%M%SZ)-$CALORIE_RELEASE.sql.gz"
  "${compose[@]}" exec -T postgres pg_dumpall -U postgres | gzip -1 > "$backup.partial"
  mv "$backup.partial" "$backup"
fi
"${compose[@]}" run --rm --no-deps migrate
"${compose[@]}" run --rm --no-deps migrate python -m calorie_app.modules.catalog.cli \
  import --input /seed/base-pl.1.json.gz.bin
"${compose[@]}" up -d --wait --wait-timeout 240 api keycloak proxy

retry=(curl --fail --silent --show-error --retry 20 --retry-delay 3 --retry-all-errors
  --connect-timeout 5 --max-time 10 --retry-max-time 180)
origin="https://$PUBLIC_HOST"
"${retry[@]}" "$origin/health/live"
"${retry[@]}" "$origin/health/ready"
"${retry[@]}" "$origin/realms/kalorie/.well-known/openid-configuration" \
  | python3 -c 'import json,sys; assert json.load(sys.stdin)["issuer"] == sys.argv[1]' "$origin/realms/kalorie"

if [[ "$live" == true ]]; then
  "${compose[@]}" run --rm --no-deps worker python -m calorie_app.worker --sweep-only --once
  "${compose[@]}" --profile ai up -d --wait worker
fi
printf '%s\n' "$CALORIE_RELEASE" > "$state/current-revision"
printf '\nVerified release %s at %s\n' "$CALORIE_RELEASE" "$origin"
