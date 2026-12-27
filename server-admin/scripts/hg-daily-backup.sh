#!/bin/bash
# Daily Hydra backups: ejabberd Mnesia backup + PostgreSQL dumps (ejabberd, powerdns).
set -euo pipefail

CONTAINER="${EJABBERD_CONTAINER:-haligali-ejabberd}"
PG_CONTAINER="${PG_CONTAINER:-ejabberd-postgres}"
PG_USER="${PG_USER:-ejabberd}"
BACKUP_DIR="${ADMIN_BACKUP_DIR:-/var/lib/hg-server-admin/backups}"
KEEP="${ADMIN_BACKUP_KEEP:-14}"

mkdir -p "$BACKUP_DIR"
chmod 700 "$BACKUP_DIR" || true

TS="$(date +%Y%m%d-%H%M%S)"
NAME="ejabberd-${TS}.backup"
HOST_PATH="${BACKUP_DIR}/${NAME}"
CONTAINER_TMP="/tmp/${NAME}"

docker exec "$CONTAINER" ejabberdctl backup "$CONTAINER_TMP"
docker cp "${CONTAINER}:${CONTAINER_TMP}" "$HOST_PATH"
docker exec "$CONTAINER" rm -f "$CONTAINER_TMP" || true
chmod 600 "$HOST_PATH" || true

for db in ejabberd powerdns; do
  out="${BACKUP_DIR}/${db}-${TS}.dump"
  docker exec "$PG_CONTAINER" pg_dump -U "$PG_USER" -Fc "$db" > "$out"
  chmod 600 "$out" || true
  echo "pg_dump done: $out ($(stat -c%s "$out" 2>/dev/null || echo '?') bytes)"
done

# Retention: delete all but the newest KEEP files per family.
for pattern in 'ejabberd-*.backup' 'ejabberd-*.dump' 'powerdns-*.dump'; do
  if ls -t "$BACKUP_DIR"/$pattern >/dev/null 2>&1; then
    ls -t "$BACKUP_DIR"/$pattern | tail -n "+$((KEEP + 1))" | while IFS= read -r f; do
      rm -f "$f"
      echo "pruned: $f"
    done || true
  fi
done

echo "backup done: $HOST_PATH ($(stat -c%s "$HOST_PATH" 2>/dev/null || echo '?') bytes)"
