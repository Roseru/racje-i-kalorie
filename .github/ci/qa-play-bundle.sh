#!/usr/bin/env bash
set -euo pipefail
umask 077

work="$(mktemp -d "$RUNNER_TEMP/calorie-play-qa.XXXXXXXX")"
trap 'rm -rf -- "$work"' EXIT

export ORG_GRADLE_PROJECT_CALORIE_API_BASE_URL=https://127-0-0-1.sslip.io/api/v1
export ORG_GRADLE_PROJECT_CALORIE_OIDC_ISSUER=https://127-0-0-1.sslip.io/realms/kalorie
export ORG_GRADLE_PROJECT_CALORIE_VERSION_CODE=60
export ORG_GRADLE_PROJECT_CALORIE_VERSION_NAME=0.9.1
export CALORIE_UPLOAD_STORE_FILE="$work/qa.p12"
export CALORIE_UPLOAD_KEY_ALIAS=calorie-ci
export CALORIE_UPLOAD_STORE_PASSWORD
CALORIE_UPLOAD_STORE_PASSWORD="$(openssl rand -hex 18)"
export CALORIE_UPLOAD_KEY_PASSWORD="$CALORIE_UPLOAD_STORE_PASSWORD"

keytool -genkeypair -storetype PKCS12 -keyalg RSA -keysize 2048 -validity 2 \
  -dname 'CN=Racje i Kalorie CI Test' -alias "$CALORIE_UPLOAD_KEY_ALIAS" \
  -keystore "$CALORIE_UPLOAD_STORE_FILE" -storepass:env CALORIE_UPLOAD_STORE_PASSWORD \
  -keypass:env CALORIE_UPLOAD_KEY_PASSWORD
bash ../.github/ci/android-gradle.sh :app:bundleRelease

bundle=app/build/outputs/bundle/release/app-release.aab
jarsigner -J-Duser.language=en -verify "$bundle" > "$work/jarsigner.log"
grep -Fxq 'jar verified.' "$work/jarsigner.log"
expected="$(keytool -J-Duser.language=en -list -v -alias "$CALORIE_UPLOAD_KEY_ALIAS" \
  -keystore "$CALORIE_UPLOAD_STORE_FILE" -storepass:env CALORIE_UPLOAD_STORE_PASSWORD |
  awk '/SHA256:/{gsub(/:/, "", $2); print $2}')"
actual="$(keytool -J-Duser.language=en -printcert -jarfile "$bundle" |
  awk '/SHA256:/{gsub(/:/, "", $2); print $2}')"
[[ "$expected" =~ ^[[:xdigit:]]{64}$ && "$actual" == "$expected" ]]

bundletool="$work/bundletool.jar"
curl --fail --silent --show-error --location --retry 3 --max-time 120 \
  --output "$bundletool" \
  https://github.com/google/bundletool/releases/download/1.17.2/bundletool-all-1.17.2.jar
printf '%s  %s\n' 2d4ad908faea64047c1cc9cb747e6aa667c6ab192e09607bd16b67246a8cd6ae "$bundletool" \
  | sha256sum --check
java -jar "$bundletool" validate --bundle="$bundle"
java -jar "$bundletool" dump manifest --bundle="$bundle" \
  | python3 -c 'import sys, xml.etree.ElementTree as ET; assert ET.parse(sys.stdin).getroot().get("package") == "pl.roseru.kalorie.play"'
echo 'QA bundle verified with the temporary signing key and package pl.roseru.kalorie.play.'
