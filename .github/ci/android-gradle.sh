#!/usr/bin/env bash
set -euo pipefail

log="$(mktemp)"
trap 'rm -f -- "$log"' EXIT
for attempt in 1 2 3; do
  # Capture the original status while leaving complete output in the job log.
  set +e
  ./gradlew --no-daemon -PCALORIE_CI_MAVEN_MIRROR=true "$@" 2>&1 | tee "$log"
  status=${PIPESTATUS[0]}
  set -e
  if (( status == 0 )); then
    exit 0
  fi
  if (( attempt == 3 )) || ! grep -Eq 'Received status code 429 from server' "$log"; then
    exit "$status"
  fi
  printf 'Artifact repository returned HTTP 429. Retrying Gradle with its existing cache (%s/3).\n' "$attempt"
  sleep "$((attempt * 15))"
done
