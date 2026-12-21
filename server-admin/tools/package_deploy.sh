#!/usr/bin/env bash
# Build the deploy tarball for server-admin.
# Usage: ./server-admin/tools/package_deploy.sh [out.tar.gz]
# The archive always has a single top-level "server-admin/" directory.
set -euo pipefail

OUT="${1:-/tmp/server-admin-deploy.tar.gz}"
REPO_ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
SRC="$REPO_ROOT/server-admin"

command -v tar >/dev/null || { echo "tar not found" >&2; exit 1; }

STAGE="$(mktemp -d)"
trap 'rm -rf "$STAGE"' EXIT

mkdir -p "$STAGE/server-admin"
# Deploy only what the panel/API needs; keep tests, scripts and VCS metadata out.
(
  cd "$SRC"
  tar -cf - \
    --exclude='__pycache__' \
    --exclude='*.pyc' \
    --exclude='*.bak' \
    --exclude='deploy_remote.sh' \
    --exclude='tools' \
    --exclude='.git' \
    . | tar -xf - -C "$STAGE/server-admin"
)

tar -czf "$OUT" -C "$STAGE" server-admin

echo "packaged: $OUT ($(du -h "$OUT" | cut -f1))"
tar -tzf "$OUT" | grep -E '(^|/)api\.py$|(^|/)hg_panel/(files|tickets|spaces|core|public_api)\.py$' | sed 's/^/  /'
