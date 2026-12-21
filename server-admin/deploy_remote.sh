#!/usr/bin/env bash
# Deploy server-admin (API + panel) to the production host over SSH.
#
# Usage (on the CI runner or locally):
#   DEPLOY_HOST=... DEPLOY_USER=... ./server-admin/deploy_remote.sh /tmp/server-admin.tar.gz
#
# Environment (defaults in brackets):
#   TARGET_DIR [/opt/haligali-server-admin]  panel/API directory
#   SERVICE   [hg-server-admin-api]          systemd unit
#   API_BIN   [/usr/local/bin/hg-ejabberd-admin-api.py]
#   HEALTH    [http://172.17.0.1:8787/api/health]
#   DRY_RUN   [0]                           1 = print actions, change nothing
#   BACKUP_ROOT [/root]                     where timestamped backups are stored
#   SUDO      [auto]                        "sudo -n" when not root, empty when root
#
# The tarball must contain a single top-level directory "server-admin/".
# Safety: the current tree is copied to /root/hg-backup-<ts> BEFORE anything
# changes, and ANY failure restores the backup and restarts the service.
set -euo pipefail

TAR="${1:-}"
TARGET_DIR="${TARGET_DIR:-/opt/haligali-server-admin}"
SERVICE="${SERVICE:-hg-server-admin-api}"
API_BIN="${API_BIN:-/usr/local/bin/hg-ejabberd-admin-api.py}"
HEALTH="${HEALTH:-http://172.17.0.1:8787/api/health}"
DRY_RUN="${DRY_RUN:-0}"
BACKUP_ROOT="${BACKUP_ROOT:-/root}"
if [ "${SUDO+x}" != x ]; then
  if [ "$(id -u)" -eq 0 ]; then SUDO=""; else SUDO="sudo -n"; fi
fi

log()  { printf '[deploy] %s\n' "$*"; }
die()  { printf '[deploy][ERROR] %s\n' "$*" >&2; exit 1; }

[ -n "$TAR" ] || die "usage: $0 <server-admin.tar.gz>"
[ -f "$TAR" ] || die "tarball not found: $TAR"
# avoid SIGPIPE+pipefail false-negative on large tarballs
top_entry="$(tar -tzf "$TAR" 2>/dev/null | head -1 || true)"
[ "$top_entry" = "server-admin/" ] || die "tarball must contain a top-level 'server-admin/' directory"

run() {
  if [ "$DRY_RUN" = "1" ]; then
    printf '[dry-run] %s\n' "$*"
  else
    "$@"
  fi
}

asroot() {
  if [ -n "$SUDO" ]; then
    run $SUDO "$@"
  else
    run "$@"
  fi
}

TS="$(date +%Y%m%d-%H%M%S)"
BACKUP="$BACKUP_ROOT/hg-backup-$TS"
STAGE="$(mktemp -d)"
trap 'rm -rf "$STAGE"' EXIT

log "backup -> $BACKUP"
asroot mkdir -p "$BACKUP"
# Exclude bulky distributables from code rollback backup (they live in /opt and
# caused prod disk-full incidents). Code/config is enough for rollback.
if command -v rsync >/dev/null 2>&1; then
  asroot rsync -a --exclude 'landing/apk/' --exclude 'landing/updates/' "$TARGET_DIR/" "$BACKUP/server-admin/"
else
  asroot cp -a "$TARGET_DIR" "$BACKUP/server-admin"
  asroot rm -rf "$BACKUP/server-admin/landing/apk" "$BACKUP/server-admin/landing/updates" 2>/dev/null || true
fi
asroot cp -a "$API_BIN" "$BACKUP/api.py"

# Retention: deploy backups are rollback safety, not long-term archives.
# Keep newest N backups to avoid filling /root (prod incident: disk 100%).
BACKUP_KEEP="${BACKUP_KEEP:-2}"
if [ "$DRY_RUN" != "1" ]; then
  # shellcheck disable=SC2012
  ls -1dt "$BACKUP_ROOT"/hg-backup-* 2>/dev/null | tail -n +"$((BACKUP_KEEP+1))" | while IFS= read -r old; do
    [ -n "$old" ] || continue
    [ "$old" = "$BACKUP" ] && continue
    log "prune old backup: $old"
    $SUDO rm -rf -- "$old"
  done || true
fi

rollback() {
  local code=$?
  [ "$code" -eq 0 ] && return 0
  log "FAILED (exit $code) — rolling back"
  if [ "$DRY_RUN" = "1" ]; then
    log "[dry-run] would restore $BACKUP and restart $SERVICE"
    return 0
  fi
  $SUDO rm -rf "$TARGET_DIR"
  $SUDO cp -a "$BACKUP/server-admin" "$TARGET_DIR"
  $SUDO cp -a "$BACKUP/api.py" "$API_BIN"
  $SUDO chmod +x "$API_BIN"
  $SUDO systemctl restart "$SERVICE" || true
  sleep 3
  if curl -fsS -m 5 "$HEALTH" >/dev/null 2>&1; then
    log "rollback complete, service healthy"
  else
    log "ROLLBACK FAILED — manual intervention required ($BACKUP)"
  fi
  exit "$code"
}
trap rollback EXIT

log "extracting $TAR"
run tar -xzf "$TAR" -C "$STAGE"

# Panel static files + API module tree. Cached bytecode must not survive a
# deploy: it can hold stale classes after a module rename.
asroot rm -rf "$TARGET_DIR/hg_panel/__pycache__"
asroot mkdir -p "$TARGET_DIR/hg_panel"
asroot cp -a "$STAGE/server-admin/." "$TARGET_DIR/"

# Keep /usr/local/bin in sync with the repo copy: systemd runs that path.
asroot cp -a "$STAGE/server-admin/api.py" "$API_BIN"
asroot chmod +x "$API_BIN"

log "restarting $SERVICE"
asroot systemctl restart "$SERVICE"

log "waiting for $HEALTH"
ok=0
for _ in $(seq 1 30); do
  if curl -fsS -m 3 "$HEALTH" >/dev/null 2>&1; then ok=1; break; fi
  sleep 1
done
[ "$ok" = "1" ] || die "health check failed: $HEALTH"

# Integrity: every file of the artifact must be byte-identical on disk.
# Extra files left on the server are not a deploy failure (they may be local
# additions), so only the artifact itself is compared.
if [ "$DRY_RUN" != "1" ]; then
  mism=""
  while IFS= read -r f; do
    rel="${f#./}"
    if [ ! -f "$TARGET_DIR/$rel" ] || ! cmp -s "$STAGE/server-admin/$rel" "$TARGET_DIR/$rel"; then
      mism="$mism $rel"
    fi
  done < <(cd "$STAGE/server-admin" && find . -type f | sed 's|^\./||')
  [ -z "$mism" ] || die "artifact differs on disk:$mism"
fi

log "deploy OK"
