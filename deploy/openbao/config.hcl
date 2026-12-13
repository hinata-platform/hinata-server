# OpenBao for the "kms" profile of docker-compose.yml. Hinata keeps its master
# key here (Transit) instead of in HINATA_DATA_SECRET. Created by
# deploy/openbao/setup.sh; see README "Encryption keys".

ui            = false
disable_mlock = true
api_addr      = "https://openbao:8200"
cluster_addr  = "https://openbao:8201"

storage "raft" {
  path    = "/openbao/file"
  node_id = "openbao-1"
}

listener "tcp" {
  address       = "0.0.0.0:8200"
  tls_cert_file = "/openbao/secrets/tls/server.crt"
  tls_key_file  = "/openbao/secrets/tls/server.key"
}

# Unseals itself after every restart with this key. Whoever holds the key and a
# copy of the data volume can read everything, so keep it apart from backups of
# the volume. Rotate with previous_key / previous_key_id (n-1 to n).
# Every request, with secrets hashed, in the container log (docker compose logs
# openbao).
audit "file" "stdout" {
  options {
    file_path = "/dev/stdout"
  }
}

seal "static" {
  current_key_id = "unseal-1"
  current_key    = "file:///openbao/secrets/unseal-1.key"
}
