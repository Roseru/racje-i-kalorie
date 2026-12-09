#!/usr/bin/env bash
set -euo pipefail

bundletool="$1"
curl --fail --silent --show-error --location --retry 3 --max-time 120 \
  --output "$bundletool" \
  https://github.com/google/bundletool/releases/download/1.17.2/bundletool-all-1.17.2.jar
printf '%s  %s\n' 2d4ad908faea64047c1cc9cb747e6aa667c6ab192e09607bd16b67246a8cd6ae "$bundletool" \
  | sha256sum --check
