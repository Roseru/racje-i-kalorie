#!/usr/bin/env bash
set -euo pipefail
umask 077

if [[ $# != 4 && ( $# != 5 || "$5" != --offsite ) ]]; then
  echo "Usage: bash infra/deploy/backup.sh RUNTIME_ENV PUBLIC_HOST COMMIT BACKUP_DIRECTORY [--offsite]" >&2
  exit 2
fi

destination="$(realpath -m "$4")"
cd "$(dirname "${BASH_SOURCE[0]}")/../.."
source infra/deploy/state.sh
configure_state "$1" "$2" calorie-public
use_bundle "$3"
lock_state
[[ ! -e "$state/deploying-revision" && ! -e "$state/recovery-pending" ]]
[[ "$(cat "$state/current-revision")" == "$CALORIE_RELEASE" ]]
[[ -n "$("${compose[@]}" ps -q postgres)" ]]

# Restart exactly the running writers, including on an unsuccessful backup.
running_writers
if (( ${#writers[@]} )); then
  trap resume_writers EXIT
  "${compose[@]}" --profile ai stop "${writers[@]}"
fi
backup="$(snapshot_state "$CALORIE_RELEASE" "$destination")"
resume_writers
trap - EXIT
flock -u 9
printf 'Saved application and identity backup: %s\n' "$backup"
if [[ ${5:-} == --offsite ]]; then
  bash infra/deploy/offsite.sh upload "$PUBLIC_HOST" "$CALORIE_RELEASE" "$backup"
fi
