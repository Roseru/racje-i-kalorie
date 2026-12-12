#!/usr/bin/env bash
set -euo pipefail
umask 077

work="$(mktemp -d "$RUNNER_TEMP/calorie-play-qa.XXXXXXXX")"
trap 'rm -rf -- "$work"' EXIT

export ORG_GRADLE_PROJECT_CALORIE_VERSION_CODE=60
export ORG_GRADLE_PROJECT_CALORIE_VERSION_NAME=1.0.0
export CALORIE_UPLOAD_STORE_FILE="$work/qa.p12"
export CALORIE_UPLOAD_KEY_ALIAS=calorie-ci
export CALORIE_UPLOAD_STORE_PASSWORD
CALORIE_UPLOAD_STORE_PASSWORD="$(openssl rand -hex 18)"
export CALORIE_UPLOAD_KEY_PASSWORD="$CALORIE_UPLOAD_STORE_PASSWORD"

keytool -genkeypair -storetype PKCS12 -keyalg RSA -keysize 2048 -validity 2 \
  -dname 'CN=Racje i Kalorie CI Test' -alias "$CALORIE_UPLOAD_KEY_ALIAS" \
  -keystore "$CALORIE_UPLOAD_STORE_FILE" -storepass:env CALORIE_UPLOAD_STORE_PASSWORD \
  -keypass:env CALORIE_UPLOAD_KEY_PASSWORD
bash ../.github/ci/android-gradle.sh :app:bundleQaRelease

bundle=app/build/outputs/bundle/qaRelease/app-qaRelease.aab
jarsigner -J-Duser.language=en -verify "$bundle" > "$work/jarsigner.log"
grep -Fxq 'jar verified.' "$work/jarsigner.log"
expected="$(keytool -J-Duser.language=en -list -v -alias "$CALORIE_UPLOAD_KEY_ALIAS" \
  -keystore "$CALORIE_UPLOAD_STORE_FILE" -storepass:env CALORIE_UPLOAD_STORE_PASSWORD |
  awk '/SHA256:/{gsub(/:/, "", $2); print $2}')"
actual="$(keytool -J-Duser.language=en -printcert -jarfile "$bundle" |
  awk '/SHA256:/{gsub(/:/, "", $2); print $2}')"
[[ "$expected" =~ ^[[:xdigit:]]{64}$ && "$actual" == "$expected" ]]

bundletool="$work/bundletool.jar"
bash ../.github/ci/setup-bundletool.sh "$bundletool"
python3 ../.github/ci/verify-android-artifact.py "$bundle" \
  --mode qa --application-id pl.roseru.kalorie.play.qa --version-code 60 --version-name 1.0.0 \
  --api-base-url https://calorie-qa.invalid/api/v1 --oidc-issuer https://calorie-qa.invalid/realms/kalorie \
  --bundletool "$bundletool"
echo 'QA bundle verified with the temporary signing key and package pl.roseru.kalorie.play.qa.'
