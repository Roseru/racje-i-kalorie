#!/usr/bin/env bash
set -euo pipefail

cd "$(git rev-parse --show-toplevel)"
export CALORIE_RELEASE="${GITHUB_SHA:-$(git rev-parse HEAD)}"
export CALORIE_PLATFORM="${CALORIE_SMOKE_PLATFORM:-linux/arm64}"
export PUBLIC_HOST=calorie.test
export POSTGRES_PASSWORD=ci-postgres
export APP_MIGRATOR_PASSWORD=ci-migrator
export APP_API_PASSWORD=ci-runtime
export APP_WORKER_PASSWORD=ci-worker
export KEYCLOAK_DB_PASSWORD=ci-keycloak
export KC_BOOTSTRAP_ADMIN_USERNAME=ci-admin
export KC_BOOTSTRAP_ADMIN_PASSWORD=ci-keycloak-admin
export CALORIE_SMTP_HOST=mailpit
export CALORIE_SMTP_PORT=1025
export CALORIE_SMTP_FROM=ci@example.invalid
export CALORIE_SMTP_AUTH=false
export CALORIE_SMTP_STARTTLS=false
export PUBLIC_SUPPORT_EMAIL=ci@example.invalid
export PUBLIC_OPERATOR_NAME='Release smoke test'
export CATALOG_PAGE_TOKEN_SECRET
CATALOG_PAGE_TOKEN_SECRET="$(printf '%064d' 1)"

python3 -m unittest discover -s infra/keycloak-native -p 'test_*.py'
python3 -m unittest discover -s infra/deploy -p 'test_monitor_signals.py'

work="$(mktemp -d "${CALORIE_SMOKE_WORK_ROOT:-/tmp}/calorie.XXXXXXXX")"
run_token="$(basename "$work" | tr '[:upper:]' '[:lower:]' | tr -cd '[:alnum:]')"
source_project="calorie-rehearsal-release-$run_token"
restore_project="calorie-rehearsal-restore-$run_token"
source_gateway="$work/source-gateway"
restore_gateway="$work/restore-gateway"
mkdir "$source_gateway" "$restore_gateway"
export CALORIE_SMOKE_CADDYFILE="$work/Caddyfile"
sed '1a\	tls internal' infra/deploy/Caddyfile > "$CALORIE_SMOKE_CADDYFILE"
chmod 644 "$CALORIE_SMOKE_CADDYFILE"
compose=(env "CALORIE_GATEWAY_DIR=$source_gateway" docker compose --env-file /dev/null --project-name "$source_project"
  -f infra/deploy/compose.yaml -f .github/ci/smoke-compose.yaml)
restored=(env "CALORIE_GATEWAY_DIR=$restore_gateway" docker compose --env-file /dev/null --project-name "$restore_project"
  -f infra/deploy/compose.yaml -f .github/ci/smoke-compose.yaml)

cleanup() {
  local status=$?
  if (( status != 0 )); then
    "${compose[@]}" ps --all
    "${compose[@]}" logs --tail 80
    "${restored[@]}" ps --all
    "${restored[@]}" logs --tail 80
  fi
  if [[ -n "${CALORIE_SMOKE_PROBE_CONTAINER:-}" ]]; then
    docker network disconnect "${source_project}_edge" "$CALORIE_SMOKE_PROBE_CONTAINER" || true
    docker network disconnect "${restore_project}_edge" "$CALORIE_SMOKE_PROBE_CONTAINER" || true
  fi
  "${restored[@]}" down -v
  "${compose[@]}" down -v
  rm -rf -- "$work"
}
trap cleanup EXIT

for service in backend keycloak; do
  context=backend
  if [[ "$service" == keycloak ]]; then
    context=infra/keycloak-native
  fi
  docker buildx build --platform "$CALORIE_PLATFORM" --load \
    --label "org.opencontainers.image.revision=$CALORIE_RELEASE" \
    -t "calorie-$service:$CALORIE_RELEASE" "$context"
  [[ "$(docker image inspect -f '{{.Os}}/{{.Architecture}}' "calorie-$service:$CALORIE_RELEASE")" == "$CALORIE_PLATFORM" ]]
done

"${compose[@]}" config --quiet
"${compose[@]}" up -d --wait --wait-timeout 180 postgres
"${compose[@]}" run --rm --no-deps migrate
if [[ "${GITHUB_ACTIONS:-false}" == true ]]; then
  database_address="$("${compose[@]}" port postgres 5432)"
  [[ "$database_address" =~ ^127\.0\.0\.1:[0-9]+$ ]]
  TEST_DATABASE_URL="postgresql+psycopg://calorie_app_migrator:$APP_MIGRATOR_PASSWORD@$database_address/calorie_app" \
    backend/.venv/bin/python -m pytest -q backend/tests/integration/test_nemesis_activation.py \
      infra/integration/tests/test_ledger_receiver.py
fi
for attempt in 1 2; do
  expected_created=true
  if [[ "$attempt" == 2 ]]; then
    expected_created=false
  fi
  "${compose[@]}" run --rm --no-deps migrate python -m calorie_app.modules.catalog.cli \
    import --input /seed/base-pl.1.json.gz.bin \
    | python3 -c 'import json,sys; assert json.load(sys.stdin)["created"] is (sys.argv[1] == "true")' "$expected_created"
done
counts="$("${compose[@]}" exec -T postgres psql --no-psqlrc -U postgres -d calorie_app -Atqc \
  "SELECT (SELECT count(*) FROM app.offline_package_products), (SELECT count(*) FROM app.offline_package_rations)")"
[[ "$counts" == '111|24' ]]
printf 'Catalog verified: %s products/rations\n' "$counts"
schema="$("${compose[@]}" exec -T postgres psql --no-psqlrc -U postgres -d calorie_app -Atqc \
  "SELECT version_num FROM app.alembic_version")"
[[ -n "$schema" ]]
printf 'Backend schema deployed: %s\n' "$schema"
"${compose[@]}" up -d --wait --wait-timeout 240 api keycloak proxy
https_client() {
  local project="$1" proxy="$2"
  local address=127.0.0.1 port="${CALORIE_SMOKE_PORT:-39443}"
  if [[ -n "${CALORIE_SMOKE_PROBE_CONTAINER:-}" ]]; then
    docker network connect "${project}_edge" "$CALORIE_SMOKE_PROBE_CONTAINER"
    address="$(docker inspect -f "{{(index .NetworkSettings.Networks \"${project}_edge\").IPAddress}}" "$proxy")"
    port=443
  fi
  http=(curl --silent --show-error --noproxy '*' --cacert "$work/ca.crt"
    --connect-to "$PUBLIC_HOST:443:$address:$port" --connect-timeout 5 --max-time 10)
}

verify_closed_gateway() {
  "$@" cp proxy:/data/caddy/pki/authorities/local/root.crt "$work/ca.crt"
  "${http[@]}" --fail --retry 5 --retry-connrefused "$origin/health/live"
  "${http[@]}" --fail "$origin/health/ready"
  [[ "$("${http[@]}" -o /dev/null -w '%{http_code}' "$origin/api/v1/privacy")" == 503 ]]
  [[ "$("${http[@]}" -o /dev/null -w '%{http_code}' "$origin/realms/kalorie/.well-known/openid-configuration")" == 503 ]]
}

verify_https() {
  "${http[@]}" --fail -o /dev/null "$origin/api/v1/privacy"
  "${http[@]}" --fail -o /dev/null "$origin/api/v1/account-deletion"
  "${http[@]}" --fail "$origin/realms/kalorie/.well-known/openid-configuration" > "$work/discovery.json"
  "${http[@]}" --fail "$origin/realms/kalorie/protocol/openid-connect/certs" > "$work/jwks.json"
}

origin="https://$PUBLIC_HOST"
https_client "$source_project" "$("${compose[@]}" ps -q proxy)"
verify_closed_gateway "${compose[@]}"
source infra/deploy/state.sh
if "${compose[@]}" run --rm --no-deps -T \
  -e KEYCLOAK_MIGRATION_ADMIN_PASSWORD=not-a-valid-ci-password realm-migrate; then
  echo "The realm migration unexpectedly accepted invalid credentials." >&2
  exit 1
fi
verify_closed_gateway "${compose[@]}"
migrate_realm
CALORIE_GATEWAY_DIR="$source_gateway" open_gateway
verify_https
python3 - "$work" "$origin" <<'PY'
import json
import sys
from pathlib import Path

directory = Path(sys.argv[1])
issuer = sys.argv[2] + "/realms/kalorie"
discovery = json.loads((directory / "discovery.json").read_text())
assert discovery["issuer"] == issuer
assert discovery["jwks_uri"] == issuer + "/protocol/openid-connect/certs"
assert "S256" in discovery["code_challenge_methods_supported"]
keys = json.loads((directory / "jwks.json").read_text())["keys"]
assert any(key["kty"] == "RSA" and key.get("alg") == "RS256" for key in keys)
PY
[[ "$("${http[@]}" -o /dev/null -w '%{http_code}' -X POST "$origin/api/v1/me/bootstrap")" == 401 ]]

if [[ "${CALORIE_SMOKE_NATIVE_AUTH:-false}" == true ]]; then
  # The issuer has no custom port. Expose Caddy on 443 on the ephemeral runner.
  [[ "${CALORIE_SMOKE_PORT:-39443}" == 443 ]]
  "${compose[@]}" up -d --wait --wait-timeout 60 mailpit
  curl --fail --silent --show-error --retry 5 --retry-connrefused \
    -o /dev/null http://127.0.0.1:39480/api/v1/messages
  python3 -u infra/keycloak-native/check_native_auth.py \
    --issuer "$origin/realms/kalorie" --local-route --ca-file "$work/ca.crt" \
    --mailpit http://127.0.0.1:39480
fi

# Exercise updates to the existing realm on the private Compose network. These
# fixture addresses cannot receive mail, and applying settings sends no mail.
CALORIE_GATEWAY_DIR="$source_gateway" close_gateway
verify_closed_gateway "${compose[@]}"
[[ "$("${http[@]}" -o /dev/null -w '%{http_code}' "$origin/admin/")" == 503 ]]
smtp_configuration=("${compose[@]}" run --rm --no-deps -T
  -e CALORIE_SMTP_HOST=smtp.example.invalid -e CALORIE_SMTP_PORT=587
  -e CALORIE_SMTP_FROM=release@example.invalid -e CALORIE_SMTP_AUTH=true
  -e CALORIE_SMTP_USER=release-smoke -e CALORIE_SMTP_PASSWORD=synthetic-smoke
  -e CALORIE_SMTP_STARTTLS=true -e CALORIE_SMTP_SSL=false
  realm-migrate python /maintenance/configure_smtp.py --private-keycloak)
"${smtp_configuration[@]}" --apply
"${smtp_configuration[@]}" --apply
[[ "$("${smtp_configuration[@]}")" == 'Realm SMTP fields match the deployment.'* ]]
echo "Existing realm SMTP configured and rechecked with external ingress closed."

source .github/ci/verify-restore.sh

if [[ "${GITHUB_EVENT_NAME:-}" == workflow_dispatch || "${GITHUB_EVENT_NAME:-}" == push ]]; then
  [[ "$CALORIE_PLATFORM" == linux/arm64 ]]
  mkdir -p release/infra/local
  mkdir release/infra/keycloak-native
  mkdir release/infra/deploy
  catalog=android/app/src/main/assets/catalog/mre2026/base-pl.1.json.gz.bin
  mkdir -p "release/$(dirname "$catalog")"
  cp "$catalog" "release/$catalog"
  cp infra/deploy/{compose.yaml,compose.restore.yaml,Caddyfile,deploy.sh,state.sh,backup.sh,restore.sh,preflight.py,probe_candidate.py,monitor.py,offsite.sh,restic_receipt.py,promote.py,.env.example} release/infra/deploy/
  cp infra/deploy/{README.md,RUNNER.md,runner-tunnel.sh,hetzner.md,ledger-host.md,backup-job.sh,backup.env.example,backup.crontab.example} release/infra/deploy/
  cp infra/deploy/{monitor_signals.py,read_ai_queue.py,monitoring.md} release/infra/deploy/
  mkdir release/infra/oci
  cp infra/oci/{README.md,main.tf,cloud-init.yaml,.terraform.lock.hcl} release/infra/oci/
  cp infra/keycloak-native/{migrate_username.py,configure_smtp.py,check_public_mail.py,check_native_auth.py} release/infra/keycloak-native/
  cp infra/local/{init-db.sh,provision_ai_worker.py,provision_deletion_operator.py,provision-deletion-operator.sql,provision_deletion_exporter.py,provision-deletion-exporter.sql,configure_deletion_ledger.py} release/infra/local/
  mkdir -p release/infra/integration/ledger
  cp infra/integration/ledger_receiver.py release/infra/integration/
  cp infra/integration/ledger/{Dockerfile,Dockerfile.dockerignore,README.md} release/infra/integration/ledger/
  printf '%s\n' "$CALORIE_RELEASE" > release/REVISION
  base_refs="$(env -u CALORIE_POSTGRES_IMAGE -u CALORIE_CADDY_IMAGE \
    docker compose --env-file /dev/null -f infra/deploy/compose.yaml config --format json \
    | python3 -c 'import json,sys; s=json.load(sys.stdin)["services"]; print(s["postgres"]["image"], s["proxy"]["image"], sep="\n")')"
  mapfile -t base_refs <<< "$base_refs"
  base_images=()
  names=(postgres caddy)
  for index in 0 1; do
    reference="${base_refs[index]}"
    image="$(base_image_tag "${names[index]}" "$reference")"
    docker pull --platform "$CALORIE_PLATFORM" "$reference"
    [[ "$(docker image inspect -f '{{.Os}}/{{.Architecture}}' "$reference")" == "$CALORIE_PLATFORM" ]]
    docker image tag "$reference" "$image"
    printf '%s %s\n' "$reference" "$(docker image inspect -f '{{.Id}}' "$image")" >> release/BASE_IMAGES
    base_images+=("$image")
  done
  images=("calorie-backend:$CALORIE_RELEASE" "calorie-keycloak:$CALORIE_RELEASE" "${base_images[@]}")
  (cd release && use_bundled_base_images && verify_loaded_images)
  docker save "${images[@]}" | gzip -1 > release/images.tar.gz
  tar -xOzf release/images.tar.gz manifest.json \
    | python3 -c 'import json,sys; assert {tag for image in json.load(sys.stdin) for tag in (image.get("RepoTags") or [])} == set(sys.argv[1:])' "${images[@]}"
  (cd release && find . -type f ! -path './SHA256SUMS' -print0 | LC_ALL=C sort -z | xargs -0 sha256sum > SHA256SUMS)
fi
