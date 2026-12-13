#!/usr/bin/env sh
# Sets up the bundled OpenBao (compose profile "kms") so that Hinata keeps its
# master key there instead of in HINATA_DATA_SECRET. Run once from the
# directory with docker-compose.yml and .env:
#
#   ./deploy/openbao/setup.sh
#
# It creates the unseal key and a TLS certificate for OpenBao, starts OpenBao,
# initialises it (deploy/openbao/init.sh) and adds the KMS settings to .env.
# Running it again changes nothing that exists.
set -eu

cd "$(dirname "$0")/../.."
SECRETS=deploy/openbao/secrets
ENV_FILE=.env

command -v openssl >/dev/null || { echo "setup.sh needs openssl." >&2; exit 1; }
[ -f "$ENV_FILE" ] || { echo "Copy .env.example to .env first." >&2; exit 1; }

compose() { docker compose --profile kms "$@"; }

umask 077
mkdir -p "$SECRETS/tls"

# The unseal key. With it and a copy of the OpenBao volume anyone can read the
# keys, so keep copies of the two apart.
if [ ! -s "$SECRETS/unseal-1.key" ]; then
  openssl rand -out "$SECRETS/unseal-1.key" 32
  echo "Created $SECRETS/unseal-1.key"
fi

# A private CA and a server certificate for the name "openbao". The CA key is
# not kept: a new certificate comes from running this script after deleting
# $SECRETS/tls.
if [ ! -s "$SECRETS/tls/server.crt" ]; then
  work=$(mktemp -d)
  trap 'rm -rf "$work"' EXIT
  openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -days 3650 \
    -subj "/CN=Hinata OpenBao CA" -keyout "$work/ca.key" -out "$SECRETS/tls/ca.crt" 2>/dev/null
  openssl req -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes \
    -subj "/CN=openbao" -keyout "$SECRETS/tls/server.key" -out "$work/server.csr" 2>/dev/null
  printf 'subjectAltName=DNS:openbao,DNS:localhost,IP:127.0.0.1\nextendedKeyUsage=serverAuth\n' > "$work/ext"
  openssl x509 -req -in "$work/server.csr" -CA "$SECRETS/tls/ca.crt" -CAkey "$work/ca.key" \
    -CAcreateserial -days 3650 -extfile "$work/ext" -out "$SECRETS/tls/server.crt" 2>/dev/null
  echo "Created the TLS certificate for OpenBao"
fi

# OpenBao runs as uid 100 and does not read files of other users, so its keys
# go into the volume "openbao-secrets", owned by it.
compose run --rm --no-deps -T --user 0 --entrypoint sh \
  -v "$PWD/$SECRETS:/from:ro" openbao-init -c '
    set -eu
    mkdir -p /openbao/secrets/tls
    cp /from/unseal-1.key /openbao/secrets/unseal-1.key
    cp /from/tls/server.key /from/tls/server.crt /from/tls/ca.crt /openbao/secrets/tls/
    chown -R 100:1000 /openbao/secrets
    chmod 400 /openbao/secrets/unseal-1.key /openbao/secrets/tls/server.key
    chmod 444 /openbao/secrets/tls/server.crt /openbao/secrets/tls/ca.crt'

compose up -d openbao
i=0
until compose exec -T openbao sh -c 'bao status >/dev/null 2>&1; [ $? -ne 1 ]' 2>/dev/null; do
  i=$((i + 1))
  [ "$i" -lt 60 ] || { echo "OpenBao did not start; see: docker compose logs openbao" >&2; exit 1; }
  sleep 1
done

compose run --rm --no-deps openbao-init

role_id=$(compose run --rm --no-deps -T --entrypoint cat openbao-init /openbao/client/role-id)

if ! grep -q '^HINATA_KMS_PROVIDER=' "$ENV_FILE"; then
  cp "$ENV_FILE" "$ENV_FILE.before-kms"
  cat >> "$ENV_FILE" <<EOF

# ----- Key service: bundled OpenBao (added by deploy/openbao/setup.sh) -----
HINATA_KMS_PROVIDER=openbao
HINATA_KMS_ADDRESS=https://openbao:8200
HINATA_KMS_CA_CERT=/etc/hinata/kms/ca.crt
HINATA_KMS_AUTH=approle
HINATA_KMS_ROLE_ID=$role_id
HINATA_KMS_SECRET_ID_FILE=/etc/hinata/kms/secret-id
EOF
  # Start OpenBao with the rest of the stack from now on.
  if grep -q '^COMPOSE_PROFILES=' "$ENV_FILE"; then
    sed -e '/^COMPOSE_PROFILES=.*kms/b' -e 's/^COMPOSE_PROFILES=\(..*\)$/COMPOSE_PROFILES=\1,kms/' \
      -e 's/^COMPOSE_PROFILES=$/COMPOSE_PROFILES=kms/' "$ENV_FILE" > "$ENV_FILE.tmp"
    mv "$ENV_FILE.tmp" "$ENV_FILE"
  else
    echo "COMPOSE_PROFILES=kms" >> "$ENV_FILE"
  fi
  echo "Added the key service to $ENV_FILE (the old file is $ENV_FILE.before-kms)."
fi

cat <<EOF

Done. Start Hinata with: docker compose up -d
If HINATA_DATA_SECRET is set, leave it in .env for this start: the server then
moves every data key to OpenBao. After that you can remove it and restart.
EOF
