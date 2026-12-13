#!/bin/sh
# Sets up the bundled OpenBao for Hinata. Runs inside the openbao image as the
# one-off service "openbao-init" (started by deploy/openbao/setup.sh):
#
#   1. initialises OpenBao (one recovery key, printed once),
#   2. enables Transit with the key "hinata", the policy "hinata-server"
#      and AppRole with the role "hinata-server",
#   3. writes the role's secret ID to the volume hinata-server reads it from,
#   4. revokes the root token.
#
# Safe to run again: an initialised OpenBao is left as it is, unless an
# operator passes a token in BAO_TOKEN (for example one made with
# "bao operator generate-root" and the recovery key); then steps 2 and 3 are
# checked and completed, and nothing that exists is replaced.
set -eu

CLIENT_DIR=/openbao/client
SERVER_UID=10001

status=0
bao status >/dev/null 2>&1 || status=$?
if [ "$status" = 1 ]; then
  echo "OpenBao at $BAO_ADDR does not answer." >&2
  exit 1
fi

if bao status 2>/dev/null | grep -q '^Initialized *true'; then
  if [ -z "${BAO_TOKEN:-}" ]; then
    echo "OpenBao is already initialised; nothing to do."
    exit 0
  fi
  revoke=false
else
  out=$(bao operator init -recovery-shares=1 -recovery-threshold=1)
  recovery=$(printf '%s\n' "$out" | awk -F': ' '/^Recovery Key 1:/ {print $2}')
  BAO_TOKEN=$(printf '%s\n' "$out" | awk -F': ' '/^Initial Root Token:/ {print $2}')
  export BAO_TOKEN
  unset out
  if [ -z "$recovery" ] || [ -z "$BAO_TOKEN" ]; then
    echo "bao operator init gave no recovery key or root token." >&2
    exit 1
  fi
  revoke=true
  # Shown before anything else can fail: without it a half-done setup could
  # not be finished.
  cat <<EOF

OpenBao's recovery key, shown only this once:

  $recovery

Keep it offline, apart from the server. You need it to make a new root token
(bao operator generate-root) when you change OpenBao's setup later.

EOF
  # Auto-unseal with the static key takes a moment after init.
  i=0
  until bao status >/dev/null 2>&1; do
    i=$((i + 1))
    [ "$i" -lt 30 ] || { echo "OpenBao did not unseal itself after init." >&2; exit 1; }
    sleep 1
  done
fi

bao secrets list | grep -q '^transit/' || bao secrets enable transit >/dev/null
bao read transit/keys/hinata >/dev/null 2>&1 || bao write -f transit/keys/hinata type=aes256-gcm96 >/dev/null
bao policy write hinata-server /opt/hinata/hinata-server.hcl >/dev/null
bao auth list | grep -q '^approle/' || bao auth enable approle >/dev/null
bao write auth/approle/role/hinata-server \
  token_policies=hinata-server token_ttl=1h token_max_ttl=4h \
  secret_id_ttl=0 secret_id_num_uses=0 >/dev/null

mkdir -p "$CLIENT_DIR"
cp /openbao/secrets/tls/ca.crt "$CLIENT_DIR/ca.crt"
chmod 444 "$CLIENT_DIR/ca.crt"
bao read -field=role_id auth/approle/role/hinata-server/role-id > "$CLIENT_DIR/role-id"
chmod 444 "$CLIENT_DIR/role-id"
if [ ! -s "$CLIENT_DIR/secret-id" ]; then
  (umask 077 && bao write -f -field=secret_id auth/approle/role/hinata-server/secret-id > "$CLIENT_DIR/secret-id")
  chown "$SERVER_UID:$SERVER_UID" "$CLIENT_DIR/secret-id"
  chmod 400 "$CLIENT_DIR/secret-id"
fi

if [ "$revoke" = true ]; then
  bao token revoke -self >/dev/null
  echo "OpenBao is ready; the root token is revoked."
else
  echo "OpenBao setup checked."
fi
