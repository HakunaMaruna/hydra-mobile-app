#!/bin/bash
# Daily ejabberd backup (same mechanism as the panel's POST /api/backup):
# ejabberdctl backup inside the container, copied to the host backup dir,
# then retention: keep the newest ADMIN_BACKUP_KEEP (default 14) files
# matching ejabberd-*.backup. JSON exports in the same dir are untouched.
set -euo pipefail

CONTAINER="${EJABBERD_CONTAINER:-haligali-ejabberd}"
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

# Retention: delete all but the newest KEEP ejabberd-*.backup files.
if ls -t "$BACKUP_DIR"/ejabberd-*.backup >/dev/null 2>&1; then
  ls -t "$BACKUP_DIR"/ejabberd-*.backup | tail -n "+$((KEEP + 1))" | while IFS= read -r f; do
    rm -f "$f"
    echo "pruned: $f"
  done || true
fi

echo "backup done: $HOST_PATH ($(stat -c%s "$HOST_PATH" 2>/dev/null || echo '?') bytes)"
