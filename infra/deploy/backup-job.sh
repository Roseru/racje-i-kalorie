#!/usr/bin/env bash
set -euo pipefail
umask 077

if [[ $# != 2 || ( "$1" != backup && "$1" != check ) || "$2" != /* ]]; then
  echo "Usage: backup-job.sh {backup|check} /absolute/path/backup.env" >&2
  exit 2
fi

action="$1"
settings="$2"
if [[ ! -f "$settings" || -L "$settings" || ! -O "$settings" ||
      "$(stat -c %a "$settings")" != 600 ]]; then
  echo "The scheduler configuration must be a private mode-600 file owned by this user." >&2
  exit 1
fi
state="$(dirname "$(realpath -e "$settings")")"
set -a
source "$settings"
set +a
export -n BACKUP_PING_URL STATUS_PING_URL

case "$action" in
  backup) ping_url="${BACKUP_PING_URL:?Set the independent backup alert URL}" ;;
  check) ping_url="${STATUS_PING_URL:?Set the independent freshness alert URL}" ;;
esac
if [[ ! "$ping_url" =~ ^https://[A-Za-z0-9.-]+(:[0-9]+)?/[A-Za-z0-9_/-]+$ ]]; then
  echo "Use a private HTTPS healthcheck URL without a query string or trailing slash." >&2
  exit 1
fi
[[ "$ping_url" != */ ]]

report() {
  local status=$? suffix="" code
  if (( status != 0 )); then
    suffix=/fail
  fi
  if ! code="$(printf 'url = "%s%s"\n' "$ping_url" "$suffix" |
      curl -q --config - --silent --fail --connect-timeout 5 --max-time 10 \
        --retry 2 --retry-max-time 30 --output /dev/null --write-out '%{http_code}')" ||
      [[ "$code" != 2?? ]]; then
    echo "Could not report the $action result to the independent monitor." >&2
    (( status != 0 )) || status=1
  fi
  exit "$status"
}
trap report EXIT

: "${PUBLIC_HOST:?Set the permanent public hostname}"
case "${RESTIC_REPOSITORY:-}" in
  s3:*|sftp:*|rest:https://*|azure:*|gs:*|b2:*|swift:*) ;;
  *) echo "Set a remote Restic repository for scheduled jobs." >&2; exit 1 ;;
esac
if [[ "${RESTIC_PASSWORD_FILE:-}" != /* || ! -s "$RESTIC_PASSWORD_FILE" ||
      ! -O "$RESTIC_PASSWORD_FILE" || "$(stat -Lc %a "$RESTIC_PASSWORD_FILE")" != 600 ]]; then
  echo "Set an absolute, private mode-600 Restic password file." >&2
  exit 1
fi

revision="$(cat "$state/current-revision")"
release="$(cat "$state/current-release-directory")"
if [[ ! "$revision" =~ ^[0-9a-f]{40}$ || "$release" != /* ||
      "$(cat "$release/REVISION")" != "$revision" ]]; then
  echo "The active release directory and revision do not match." >&2
  exit 1
fi
deploy="$release/infra/deploy"
case "$action" in
  backup)
    exec 8>"$state/backup-job.lock"
    if ! flock -n 8; then
      echo "Another scheduled backup is running." >&2
      exit 1
    fi
    mkdir -p "$state/scheduled-backups"
    destination="$(mktemp -d "$state/scheduled-backups/run.XXXXXXXX")"
    CALORIE_REQUIRE_LEDGER_ACK=1 bash "$deploy/backup.sh" \
      "$state/runtime.env" "$PUBLIC_HOST" "$revision" "$destination"
    snapshots=("$destination"/*)
    if [[ "${#snapshots[@]}" != 1 || ! -d "${snapshots[0]}" ||
          "$(cat "${snapshots[0]}/LEDGER_COVERAGE")" != acknowledged ]]; then
      echo "Scheduled upload requires one sealed snapshot with an acknowledged deletion ledger." >&2
      exit 1
    fi
    bash "$deploy/offsite.sh" upload "$PUBLIC_HOST" "$revision" "${snapshots[0]}"
    rm -rf -- "$destination"
    ;;
  check)
    result=0
    bash "$deploy/offsite.sh" status "$PUBLIC_HOST" 24 || result=1
    docker_root="$(docker info --format '{{.DockerRootDir}}')" || result=1
    if [[ -n "$docker_root" ]]; then
      python3 "$deploy/monitor.py" --disk "$state" --disk "$docker_root" || result=1
    else
      result=1
    fi
    if [[ -f "$deploy/monitor_signals.py" ]]; then
      python3 "$deploy/monitor_signals.py" local --runtime-env "$state/runtime.env" \
        --public-host "$PUBLIC_HOST" --revision "$revision" || result=1
      if [[ -n "${BREVO_MONITOR_KEY_FILE:-}" ]]; then
        python3 "$deploy/monitor_signals.py" brevo --key-file "$BREVO_MONITOR_KEY_FILE" || result=1
      fi
    fi
    exit "$result"
    ;;
esac
