#!/usr/bin/env bash
set -euo pipefail

cd "$(git rev-parse --show-toplevel)"
export CALORIE_RELEASE="${GITHUB_SHA:-$(git rev-parse HEAD)}"
export CALORIE_PLATFORM=linux/arm64
export PUBLIC_HOST=calorie.test
export POSTGRES_PASSWORD=ci-postgres
export APP_MIGRATOR_PASSWORD=ci-migrator
export APP_API_PASSWORD=ci-runtime
export APP_WORKER_PASSWORD=ci-worker
export KEYCLOAK_DB_PASSWORD=ci-keycloak
export KC_BOOTSTRAP_ADMIN_USERNAME=ci-admin
export KC_BOOTSTRAP_ADMIN_PASSWORD=ci-keycloak-admin
export CALORIE_SMTP_HOST=localhost
export CALORIE_SMTP_FROM=ci@example.invalid
export CALORIE_SMTP_AUTH=false
export CALORIE_SMTP_STARTTLS=false
export CATALOG_PAGE_TOKEN_SECRET
CATALOG_PAGE_TOKEN_SECRET="$(printf '%064d' 1)"

work="$(mktemp -d)"
export CALORIE_SMOKE_CADDYFILE="$work/Caddyfile"
sed '1a\	tls internal' infra/deploy/Caddyfile > "$CALORIE_SMOKE_CADDYFILE"
chmod 644 "$CALORIE_SMOKE_CADDYFILE"
compose=(docker compose --env-file /dev/null --project-name calorie-release-check
  -f infra/deploy/compose.yaml -f .github/ci/smoke-compose.yaml)

cleanup() {
  local status=$?
  if (( status != 0 )); then
    "${compose[@]}" ps --all
    "${compose[@]}" logs --tail 80
  fi
  "${compose[@]}" down -v
  rm -f "$work/Caddyfile" "$work/ca.crt" "$work/discovery.json" "$work/jwks.json"
  rmdir "$work"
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
"${compose[@]}" up -d --wait --wait-timeout 120 postgres
"${compose[@]}" run --rm --no-deps migrate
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
"${compose[@]}" up -d --wait --wait-timeout 180 api keycloak proxy
"${compose[@]}" cp proxy:/data/caddy/pki/authorities/local/root.crt "$work/ca.crt"

http=(curl --silent --show-error --noproxy '*' --cacert "$work/ca.crt"
  --connect-to "$PUBLIC_HOST:443:127.0.0.1:39443" --connect-timeout 5 --max-time 10)
origin="https://$PUBLIC_HOST"
"${http[@]}" --fail --retry 5 --retry-connrefused "$origin/health/live"
"${http[@]}" --fail "$origin/health/ready"
"${http[@]}" --fail "$origin/realms/kalorie/.well-known/openid-configuration" > "$work/discovery.json"
"${http[@]}" --fail "$origin/realms/kalorie/protocol/openid-connect/certs" > "$work/jwks.json"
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

if [[ "${GITHUB_EVENT_NAME:-}" == workflow_dispatch || "${GITHUB_EVENT_NAME:-}" == push ]]; then
  mkdir -p release/infra/local
  mkdir release/infra/deploy
  catalog=android/app/src/main/assets/catalog/mre2026/base-pl.1.json.gz.bin
  mkdir -p "release/$(dirname "$catalog")"
  cp "$catalog" "release/$catalog"
  cp infra/deploy/{compose.yaml,Caddyfile,deploy.sh,.env.example} release/infra/deploy/
  cp infra/local/{init-db.sh,provision_ai_worker.py,provision_deletion_operator.py} release/infra/local/
  printf '%s\n' "$CALORIE_RELEASE" > release/REVISION
  docker save "calorie-backend:$CALORIE_RELEASE" "calorie-keycloak:$CALORIE_RELEASE" \
    | gzip -1 > release/images.tar.gz
  (cd release && sha256sum REVISION images.tar.gz "$catalog" infra/deploy/{compose.yaml,Caddyfile,deploy.sh,.env.example} infra/local/* > SHA256SUMS)
fi
