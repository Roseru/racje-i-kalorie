#!/usr/bin/env bash
set -euo pipefail
umask 077

if [[ $# != 3 && ( $# != 4 || ${4:-} != --hold-gateway ) ]]; then
  echo "Usage: bash infra/deploy/deploy.sh /absolute/path/runtime.env public.example.org EXPECTED_COMMIT [--hold-gateway]" >&2
  exit 2
fi

expected="$3"
cd "$(dirname "${BASH_SOURCE[0]}")/../.."
source infra/deploy/state.sh
configure_state "$1" "$2" calorie-public
use_bundle "$expected"
lock_state
if [[ -e "$state/recovery-pending" ]]; then
  echo "This restored target requires recovery review before public services can start." >&2
  exit 1
fi
pending="$state/deploying-revision"
if [[ -e "$pending" && "$(cat "$pending")" != "$CALORIE_RELEASE" ]]; then
  echo "A different deployment is incomplete. Resume it or recover before changing revision." >&2
  exit 1
fi
live="$("${compose[@]}" config --format json | python3 infra/deploy/preflight.py)"
docker_root="$(docker info --format '{{.DockerRootDir}}')"
python3 infra/deploy/monitor.py --disk "$state" --disk "$docker_root"
load_images

close_gateway
# Older bundles do not understand the gateway marker. Stop the old proxy first.
"${compose[@]}" stop proxy
"${compose[@]}" up -d --wait --wait-timeout 180 postgres
if [[ -n "$("${compose[@]}" ps --all -q api)" ]]; then
  if [[ ! -e "$pending" ]]; then
    previous="$(cat "$state/current-revision")"
    [[ "$previous" =~ ^[0-9a-f]{40}$ ]]
    running_writers
    trap resume_writers EXIT
  fi
  "${compose[@]}" --profile ai stop worker api keycloak
  if [[ ! -e "$pending" ]]; then
    # Keep the original backup if the same deployment must be retried.
    snapshot_state "$previous" "$state/backups"
    trap - EXIT
  fi
fi
printf '%s\n' "$CALORIE_RELEASE" > "$pending.pending"
mv -T -- "$pending.pending" "$pending"
"${compose[@]}" run --rm --no-deps migrate
"${compose[@]}" run --rm --no-deps migrate python -m calorie_app.modules.catalog.cli \
  import --input /seed/base-pl.1.json.gz.bin
"${compose[@]}" up -d --wait --wait-timeout 240 keycloak
migrate_realm
"${compose[@]}" run --rm --no-deps -T realm-migrate \
  python /maintenance/configure_smtp.py --private-keycloak --apply
"${compose[@]}" up -d --wait --wait-timeout 240 api keycloak proxy

retry=(curl --fail --silent --show-error --retry 20 --retry-delay 3 --retry-all-errors
  --connect-timeout 5 --max-time 10 --retry-max-time 180 --noproxy '*'
  --resolve "$PUBLIC_HOST:443:127.0.0.1")
origin="https://$PUBLIC_HOST"
"${retry[@]}" "$origin/health/live"
"${retry[@]}" "$origin/health/ready"
[[ "$(curl --silent --show-error --output /dev/null --write-out '%{http_code}' \
  --connect-timeout 5 --max-time 10 --noproxy '*' --resolve "$PUBLIC_HOST:443:127.0.0.1" \
  "$origin/api/v1/privacy")" == 503 ]]
"${compose[@]}" exec -T api python - "$origin" < infra/deploy/probe_candidate.py

if [[ "$live" == true ]]; then
  "${compose[@]}" run --rm --no-deps worker python -m calorie_app.worker --sweep-only --once
  "${compose[@]}" --profile ai up -d --wait worker
fi
printf '%s\n' "$CALORIE_RELEASE" > "$state/current-revision.pending"
mv -T -- "$state/current-revision.pending" "$state/current-revision"
pwd -P > "$state/current-release-directory.pending"
mv -T -- "$state/current-release-directory.pending" "$state/current-release-directory"
rm -f -- "$pending"
if [[ ${4:-} == --hold-gateway ]]; then
  printf '\nVerified candidate %s at %s with public traffic held\n' "$CALORIE_RELEASE" "$origin"
else
  printf '\nVerified release %s at %s\n' "$CALORIE_RELEASE" "$origin"
  open_gateway
fi
