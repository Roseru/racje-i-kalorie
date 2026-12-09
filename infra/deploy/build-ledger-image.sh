#!/usr/bin/env bash
set -euo pipefail
umask 077

if [[ $# != 3 || ( "$1" != linux/amd64 && "$1" != linux/arm64 ) || ! "$2" =~ ^[0-9a-f]{40}$ ]]; then
  echo "Usage: build-ledger-image.sh {linux/amd64|linux/arm64} RELEASE_SHA NEW_DIRECTORY" >&2
  exit 2
fi

platform="$1"
revision="$2"
destination="$(realpath -m -- "$3")"
root="$(git -C "$(dirname "${BASH_SOURCE[0]}")" rev-parse --show-toplevel)"
git -C "$root" cat-file -e "$revision^{commit}"
if [[ -e "$destination" || -L "$destination" ]]; then
  echo "The output directory must be new." >&2
  exit 1
fi
work="$(mktemp -d)"
trap 'rm -rf -- "$work"' EXIT
git -C "$root" archive "$revision" backend infra/integration | tar -xf - -C "$work"

architecture="${platform##*/}"
base="calorie-ledger-build:$revision-$architecture"
image="calorie-ledger:$revision-$architecture"
label="org.opencontainers.image.revision=$revision"
docker buildx build --platform "$platform" --load --label "$label" -t "$base" "$work/backend"
docker buildx build --platform "$platform" --load --label "$label" \
  --build-arg "BACKEND_IMAGE=$base" -f "$work/infra/integration/ledger/Dockerfile" \
  -t "$image" "$work/infra/integration"
[[ "$(docker image inspect -f '{{.Os}}/{{.Architecture}}' "$image")" == "$platform" ]]

mkdir -- "$destination"
docker save "$image" | gzip -1 > "$destination/ledger.tar.gz"
docker image inspect -f '{{.Id}}' "$image" > "$destination/IMAGE_ID"
printf '%s\n' "$revision" > "$destination/REVISION"
printf '%s\n' "$platform" > "$destination/PLATFORM"
(cd "$destination"; sha256sum ledger.tar.gz IMAGE_ID REVISION PLATFORM > SHA256SUMS)
