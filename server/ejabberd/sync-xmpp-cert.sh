#!/bin/sh
# Sync the Caddy-issued certificate for xmpp.hydrachat.online into the
# ejabberd conf volume as a combined PEM (chain leaf-first + key) and
# reload ejabberd config when it changed. Caddy renews only its own copy;
# ejabberd (port 5222 STARTTLS) needs this sync to stay valid (audit #1).
set -u
SRC_DIR=/var/lib/docker/volumes/hg_caddy_data/_data/caddy/certificates/acme-v02.api.letsencrypt.org-directory/xmpp.hydrachat.online
DST=/var/lib/docker/volumes/251db07ab3da5cee6277f8e009fc5170d50ac7fdffc5f9e19017d33e398b5c76/_data/xmpp.hydrachat.online.pem
CRT=$SRC_DIR/xmpp.hydrachat.online.crt
KEY=$SRC_DIR/xmpp.hydrachat.online.key
LOG=/var/log/hg-xmpp-cert.log
[ -f "$CRT" ] && [ -f "$KEY" ] || exit 0
TMP=$(mktemp)
cat "$CRT" "$KEY" > "$TMP"
if [ -f "$DST" ] && cmp -s "$TMP" "$DST"; then rm -f "$TMP"; exit 0; fi
install -o 9000 -g 9000 -m 600 "$TMP" "$DST"
rm -f "$TMP"
echo "$(date -u +%FT%TZ) cert synced to ejabberd conf, reloading config" >> "$LOG"
docker exec haligali-ejabberd ejabberdctl reload_config >> "$LOG" 2>&1
