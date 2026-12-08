#!/usr/bin/env bash
set -euo pipefail

log="$(mktemp)"
trap 'rm -f -- "$log"' EXIT
refresh=()
for attempt in 1 2 3; do
  # Capture the original status while leaving complete output in the job log.
  set +e
  ./gradlew --no-daemon "${refresh[@]}" "$@" 2>&1 | tee "$log"
  status=${PIPESTATUS[0]}
  set -e
  if (( status == 0 )); then
    exit 0
  fi
  if (( attempt == 3 )) || ! grep -Eq 'could not resolve plugin artifact .com.google.devtools.ksp:symbol-processing-gradle-plugin:' "$log"; then
    exit "$status"
  fi
  printf 'KSP resolution failed, retrying Gradle with refreshed dependencies (%s/3).\n' "$attempt"
  sleep "$((attempt * 15))"
  refresh=(--refresh-dependencies --info)
done
