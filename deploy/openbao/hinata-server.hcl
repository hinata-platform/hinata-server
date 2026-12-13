# What hinata-server may do in OpenBao: wrap and unwrap its data keys with the
# Transit key "hinata" and read that key's version. Nothing else: it can
# neither export, rotate nor delete the key.
path "transit/encrypt/hinata" {
  capabilities = ["update"]
}

path "transit/decrypt/hinata" {
  capabilities = ["update"]
}

path "transit/keys/hinata" {
  capabilities = ["read"]
}
