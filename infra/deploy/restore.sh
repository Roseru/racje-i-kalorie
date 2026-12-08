#!/usr/bin/env bash
set -euo pipefail
umask 077

if [[ $# != 5 ]]; then
  echo "Usage: bash infra/deploy/restore.sh RUNTIME_ENV PUBLIC_HOST COMMIT BACKUP TARGET_PROJECT" >&2
  exit 2
fi

backup="$(realpath -e "$4")"
cd "$(dirname "${BASH_SOURCE[0]}")/../.."
source infra/deploy/state.sh
configure_state "$1" "$2" "$5"
use_bundle "$3"
lock_state
load_images
restore_snapshot "$backup" "$5"
echo "For a new public host, preserve the issuer and review the recovered data before serving traffic."
