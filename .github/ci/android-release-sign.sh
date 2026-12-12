#!/usr/bin/env bash
set -euo pipefail
umask 077
export LC_ALL=C.UTF-8

output="$1"
mode="${2:-owner-key}"
work="$(mktemp -d "$RUNNER_TEMP/calorie-release.XXXXXXXX")"
trap 'rm -rf -- "$work"' EXIT

upload_expected="${CALORIE_UPLOAD_CERT_SHA256//:/}"
[[ "$upload_expected" =~ ^[[:xdigit:]]{64}$ && -n "$CALORIE_UPLOAD_STORE_BASE64" ]]
tasks=(:app:bundleRelease)
case "$mode" in
  owner-key)
    app_expected="${CALORIE_APP_SIGNING_CERT_SHA256//:/}"
    [[ "$app_expected" =~ ^[[:xdigit:]]{64}$ && "${upload_expected,,}" != "${app_expected,,}" ]]
    [[ -n "$CALORIE_APP_SIGNING_STORE_BASE64" ]]
    tasks+=(:app:assembleRelease)
    ;;
  stage-play-upload) ;;
  *) exit 1 ;;
esac

export CALORIE_UPLOAD_STORE_FILE="$work/upload.p12"
printf '%s' "$CALORIE_UPLOAD_STORE_BASE64" | base64 --decode > "$CALORIE_UPLOAD_STORE_FILE"
unset CALORIE_UPLOAD_STORE_BASE64

# Give Gradle only the upload key and give apksigner only the app signing key.
env -u CALORIE_APP_SIGNING_STORE_BASE64 -u CALORIE_APP_SIGNING_STORE_PASSWORD \
  -u CALORIE_APP_SIGNING_KEY_PASSWORD \
  bash ../.github/ci/android-gradle.sh "${tasks[@]}"

bundle=app/build/outputs/bundle/release/app-release.aab
mkdir "$output"

keytool -J-Duser.language=en -exportcert -rfc \
  -keystore "$CALORIE_UPLOAD_STORE_FILE" -alias "$CALORIE_UPLOAD_KEY_ALIAS" \
  -storepass:env CALORIE_UPLOAD_STORE_PASSWORD > "$work/upload.pem"
export TRUSTSTORE_PASSWORD
TRUSTSTORE_PASSWORD="$(openssl rand -hex 18)"
keytool -importcert -noprompt -file "$work/upload.pem" -alias upload \
  -storetype PKCS12 -keystore "$work/trusted.p12" -storepass:env TRUSTSTORE_PASSWORD
if ! jarsigner -J-Duser.language=en -verify -strict -keystore "$work/trusted.p12" \
  -storepass:env TRUSTSTORE_PASSWORD "$bundle" upload > "$RUNNER_TEMP/calorie-aab-verify.log" 2>&1; then
  head -n 40 "$RUNNER_TEMP/calorie-aab-verify.log" >&2
  exit 1
fi
upload_actual="$(keytool -J-Duser.language=en -printcert -jarfile "$bundle" |
  awk '/SHA256:/{gsub(/:/, "", $2); print $2}')"
[[ "${upload_actual,,}" == "${upload_expected,,}" ]]
cp "$bundle" "$output/Racje-i-Kalorie.aab"
rm -f -- "$CALORIE_UPLOAD_STORE_FILE"
unset CALORIE_UPLOAD_STORE_PASSWORD CALORIE_UPLOAD_KEY_PASSWORD

if [[ "$mode" == stage-play-upload ]]; then
  printf 'Verified upload-signed AAB fingerprint %s\n' "${upload_actual,,}"
  exit 0
fi

unsigned_or_upload_signed=app/build/outputs/apk/release/app-release.apk
apksigner="$ANDROID_HOME/build-tools/35.0.0/apksigner"
printf '%s' "$CALORIE_APP_SIGNING_STORE_BASE64" | base64 --decode > "$work/app-signing.p12"
unset CALORIE_APP_SIGNING_STORE_BASE64
"$apksigner" sign --ks "$work/app-signing.p12" --ks-key-alias "$CALORIE_APP_SIGNING_KEY_ALIAS" \
  --ks-pass env:CALORIE_APP_SIGNING_STORE_PASSWORD --key-pass env:CALORIE_APP_SIGNING_KEY_PASSWORD \
  --out "$output/Racje-i-Kalorie.apk" "$unsigned_or_upload_signed"
"$apksigner" verify --verbose --print-certs "$output/Racje-i-Kalorie.apk" > "$work/apk-signature.txt"
grep -Eq '^Verified using v2 scheme .*: true$' "$work/apk-signature.txt"
app_actual="$(awk '/^Signer #[0-9]+ certificate SHA-256 digest:/{print $NF}' "$work/apk-signature.txt")"
[[ "${app_actual,,}" == "${app_expected,,}" ]]
printf 'Verified APK app signing fingerprint %s and AAB upload fingerprint %s\n' \
  "${app_actual,,}" "${upload_actual,,}"
