#!/usr/bin/env bash
set -euo pipefail
umask 077

usage() {
  cat >&2 <<'TXT'
Configure RESTIC_REPOSITORY and RESTIC_PASSWORD_FILE in the operator environment.
Usage:
  offsite.sh upload PUBLIC_HOST COMMIT BACKUP_DIRECTORY
  offsite.sh download PUBLIC_HOST COMMIT SNAPSHOT_ID NEW_DIRECTORY
  offsite.sh status PUBLIC_HOST MAX_AGE_HOURS
  offsite.sh plan-retention PUBLIC_HOST
  offsite.sh apply-retention PUBLIC_HOST
TXT
  exit 2
}

[[ $# -ge 2 ]] || usage
action="$1"
PUBLIC_HOST="$2"
[[ "$PUBLIC_HOST" =~ ^([a-z0-9][a-z0-9-]*\.)+[a-z][a-z0-9-]+$ ]] || usage
shift 2
script_dir="$(dirname "$(realpath -e "${BASH_SOURCE[0]}")")"
source "$script_dir/state.sh"
: "${RESTIC_REPOSITORY:?Set an encrypted Restic repository outside the server}"
: "${RESTIC_PASSWORD_FILE:?Set the path to the protected Restic password file}"
[[ -s "$RESTIC_PASSWORD_FILE" ]]
group=(--host "$PUBLIC_HOST" --tag calorie-state)

case "$action" in
  upload|download)
    [[ $# -ge 1 && "$1" =~ ^[0-9a-f]{40}$ ]] || usage
    CALORIE_RELEASE="$1"
    shift
    ;;
esac

case "$action" in
  upload)
    [[ $# == 1 ]] || usage
    backup="$(realpath -e "$1")"
    check_snapshot "$backup"
    backup_at="$(cat "$backup/BACKUP_AT")"
    [[ "$backup_at" =~ ^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z$ ]]
    backup_time="$(date -u -d "$backup_at" '+%F %T')"
    files=(SHA256SUMS "${snapshot_files[@]}")
    for index in "${!files[@]}"; do
      files[$index]="$backup/${files[$index]}"
    done
    # Restic can save a partial snapshot on a failed upload. Give it the
    # operational tag only after the backup command has succeeded.
    original="$(TZ=UTC restic --json backup --host "$PUBLIC_HOST" --tag calorie-upload-pending \
      --time "$backup_time" "${files[@]}" |
      python3 "$script_dir/restic_receipt.py" staged)"
    restic tag --set calorie-state "$original" >&2
    restic --json snapshots "${group[@]}" |
      python3 "$script_dir/restic_receipt.py" upload "$backup/SHA256SUMS" "$original"
    ;;
  download)
    [[ $# == 2 && "$1" =~ ^[0-9a-f]{8,64}$ ]] || usage
    [[ ! -e "$2" && ! -L "$2" ]] || { echo "Download target already exists." >&2; exit 1; }
    destination="$(realpath -m "$2")"
    staging="$(mktemp -d "$(dirname "$destination")/.restic.XXXXXXXX")"
    trap 'rm -rf -- "$staging"' EXIT
    restic restore "$1" --target "$staging"
    mapfile -d '' -t manifests < <(find "$staging" -type f -name SHA256SUMS -print0)
    [[ ${#manifests[@]} == 1 ]]
    backup="$(dirname "${manifests[0]}")"
    check_snapshot "$backup"
    mv -T -- "$backup" "$destination"
    ;;
  status)
    [[ $# == 1 && "$1" =~ ^[1-9][0-9]{0,2}$ ]] || usage
    restic --json snapshots "${group[@]}" |
      python3 "$script_dir/restic_receipt.py" status "$1"
    ;;
  plan-retention|apply-retention)
    [[ $# == 0 ]] || usage
    options=(--group-by host,tags --keep-daily 7 --keep-weekly 4 --keep-monthly 3)
    if [[ "$action" == plan-retention ]]; then
      options+=(--dry-run)
    else
      options+=(--prune)
    fi
    restic forget "${group[@]}" "${options[@]}"
    ;;
  *)
    usage
    ;;
esac
