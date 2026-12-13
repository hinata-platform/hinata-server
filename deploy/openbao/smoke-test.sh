#!/usr/bin/env bash
# Smoke test of the "kms" compose profile. Runs in a copy of the stack files
# under a temporary directory, with its own compose project, and removes it all
# at the end (docker compose down -v). Your .env and volumes are not touched.
#
#   ./deploy/openbao/smoke-test.sh
#
# Checks: setup.sh sets up OpenBao and .env, a second run changes nothing,
# hinata-server starts with HINATA_KMS_PROVIDER=openbao and no
# HINATA_DATA_SECRET, a stored 2FA secret is ciphertext and its data key is
# wrapped by OpenBao, OpenBao unseals itself after a restart and the server
# still reads the secret, and the server's AppRole cannot rotate the key.
#
# HINATA_SERVER_TAG=<tag> tests a published image; without it the server is
# built from this checkout (GRADLE_ARGS are passed to Gradle, for example
# "--include-build ../openfle").
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/../.." && pwd)
PORT=${SMOKE_PORT:-3399}
PROJECT=hinata-kms-smoke
WORK=$(mktemp -d)

fail() { echo "FAIL: $*" >&2; exit 1; }
step() { echo "== $*"; }

cleanup() {
  status=$?
  if [ "$status" -ne 0 ] && [ -f "$WORK/.env" ]; then
    (cd "$WORK" && docker compose logs --tail 80 hinata-server openbao 2>/dev/null) || true
  fi
  if [ -f "$WORK/.env" ]; then
    (cd "$WORK" && docker compose --profile kms down -v --remove-orphans >/dev/null 2>&1) || true
  fi
  rm -rf "$WORK"
  exit "$status"
}
trap cleanup EXIT

if [ -z "${HINATA_SERVER_TAG:-}" ]; then
  step "Building hinata-server from this checkout"
  HINATA_SERVER_TAG=kms-smoke
  # shellcheck disable=SC2086
  (cd "$ROOT" && ./gradlew -q ${GRADLE_ARGS:-} -x test bootJar)
  mkdir "$WORK/image"
  jar=$(ls "$ROOT"/build/libs/hinata-server-*.jar | grep -v -- '-plain.jar$' | head -1)
  cp "$jar" "$WORK/image/app.jar"
  base=$(awk '/^FROM eclipse-temurin:25-jre/ {print $2; exit}' "$ROOT/Dockerfile")
  cat > "$WORK/image/Dockerfile" <<EOF
FROM $base
RUN addgroup -S -g 10001 hinata && adduser -S -u 10001 -G hinata hinata
USER hinata:hinata
WORKDIR /app
COPY app.jar app.jar
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "app.jar"]
EOF
  docker build -q -t "ghcr.io/hinata-platform/hinata-server:$HINATA_SERVER_TAG" "$WORK/image" >/dev/null
fi

mkdir -p "$WORK/deploy"
cp "$ROOT/docker-compose.yml" "$WORK/"
cp -R "$ROOT/deploy/openbao" "$WORK/deploy/"
rm -rf "$WORK/deploy/openbao/secrets"

password="Smoke-$(openssl rand -hex 12)-Aa1!"
cat > "$WORK/.env" <<EOF
COMPOSE_PROJECT_NAME=$PROJECT
COMPOSE_FILE=docker-compose.yml:deploy/openbao/smoke-test.compose.yml
COMPOSE_PROFILES=
HINATA_SERVER_TAG=$HINATA_SERVER_TAG
HINATA_PORT=$PORT
HINATA_BASE_URL=http://localhost:$PORT
HINATA_JWT_SECRET=$(openssl rand -base64 64 | tr -d '\n=' | cut -c1-86)
MONGO_ROOT_USERNAME=unused
MONGO_ROOT_PASSWORD=unused
HINATA_MONGO_TLS_KEYSTORE_PASSWORD=unused
HINATA_MONGO_TLS_TRUSTSTORE_PASSWORD=unused
HINATA_SETUP_AUTO_COMPLETE=true
HINATA_SETUP_ORGANIZATION_NAME=Smoke Test
HINATA_SETUP_ADMIN_EMAIL=admin@smoke.test
HINATA_SETUP_ADMIN_USERNAME=admin
HINATA_SETUP_ADMIN_PASSWORD=$password
HINATA_SETUP_ADMIN_DISPLAY_NAME=Smoke Admin
EOF
cd "$WORK"

step "setup.sh"
setup_out=$(./deploy/openbao/setup.sh)
echo "$setup_out" | grep -q "recovery key" || fail "setup.sh printed no recovery key"
grep -q '^HINATA_KMS_PROVIDER=openbao$' .env || fail ".env has no HINATA_KMS_PROVIDER=openbao"
grep -q '^COMPOSE_PROFILES=kms$' .env || fail ".env does not enable the kms profile"
grep -q '^HINATA_KMS_ROLE_ID=..*' .env || fail ".env has no role ID"
[ "$(stat -f %Lp deploy/openbao/secrets/unseal-1.key 2>/dev/null || stat -c %a deploy/openbao/secrets/unseal-1.key)" = 600 ] \
  || fail "the unseal key is readable by others"

step "setup.sh again changes nothing"
before=$(cat .env)
again=$(./deploy/openbao/setup.sh)
echo "$again" | grep -q "already initialised" || fail "second run did not see the setup"
[ "$(cat .env)" = "$before" ] || fail "second run changed .env"

health() { curl -fsS "http://127.0.0.1:$PORT/actuator/health" 2>/dev/null | grep -q '"status":"UP"'; }
wait_up() {
  for _ in $(seq 1 90); do health && return 0; sleep 2; done
  fail "hinata-server did not become healthy"
}

step "hinata-server with OpenBao only"
docker compose up -d mongo1 hinata-server >/dev/null 2>&1
wait_up

login() {
  curl -fsS -H 'Content-Type: application/json' \
    -d "{\"identifier\":\"admin\",\"password\":\"$password\"}" \
    "http://127.0.0.1:$PORT/api/v1/auth/login" | python3 -c 'import json,sys; print(json.load(sys.stdin)["accessToken"])'
}
token=$(login)
secret=$(curl -fsS -X POST -H "Authorization: Bearer $token" \
  "http://127.0.0.1:$PORT/api/v1/me/2fa/totp/setup" | python3 -c 'import json,sys; print(json.load(sys.stdin)["secret"])')
[ -n "$secret" ] || fail "no TOTP secret"

step "the secret is stored encrypted, under a data key from OpenBao"
mongo() { docker compose exec -T mongo1 mongosh --quiet hinata --eval "$1"; }
[ "$(mongo 'print(db.users.findOne({username: "admin"}).totpPendingSecret instanceof Binary)')" = true ] \
  || fail "totpPendingSecret is not binData"
[ "$(mongo 'print(db.users.countDocuments({username: "admin", totpPendingSecret: {$type: "string"}}))')" = 0 ] \
  || fail "totpPendingSecret is stored as text"
keys=$(mongo 'print(db.openfle_keys.countDocuments({}))')
[ "$keys" -gt 0 ] || fail "no data keys"
[ "$(mongo 'print(db.openfle_keys.countDocuments({masterKeyId: {$not: /^openbao:transit\/hinata$/}}))')" = 0 ] \
  || fail "a data key is not wrapped by OpenBao"

step "OpenBao unseals itself after a restart; the server reads on"
docker compose restart openbao >/dev/null 2>&1
for i in $(seq 1 30); do
  docker compose exec -T openbao bao status >/dev/null 2>&1 && break
  [ "$i" -lt 30 ] || fail "OpenBao stayed sealed"
  sleep 1
done
docker compose restart hinata-server >/dev/null 2>&1
wait_up
token=$(login)
code=$(python3 - "$secret" <<'EOF'
import base64, hashlib, hmac, struct, sys, time
s = sys.argv[1]
key = base64.b32decode(s + "=" * (-len(s) % 8))
mac = hmac.new(key, struct.pack(">Q", int(time.time()) // 30), hashlib.sha1).digest()
o = mac[-1] & 15
print("%06d" % ((struct.unpack(">I", mac[o:o + 4])[0] & 0x7fffffff) % 1000000))
EOF
)
curl -fsS -o /dev/null -X POST -H "Authorization: Bearer $token" -H 'Content-Type: application/json' \
  -d "{\"code\":\"$code\"}" "http://127.0.0.1:$PORT/api/v1/me/2fa/totp/verify" \
  || fail "the server could not read the TOTP secret after the restart"

step "the server's AppRole cannot rotate the key"
rotate=$(docker compose run --rm --no-deps -T --entrypoint sh openbao-init -c '
    BAO_TOKEN=$(bao write -field=token auth/approle/login role_id="$(cat /openbao/client/role-id)" \
      secret_id="$(cat /openbao/client/secret-id)") || { echo "login failed"; exit 0; }
    export BAO_TOKEN
    bao write -f transit/keys/hinata/rotate 2>&1 || true' 2>&1)
echo "$rotate" | grep -q "permission denied" || fail "expected permission denied, got: $rotate"

echo "OK: kms profile smoke test passed"
