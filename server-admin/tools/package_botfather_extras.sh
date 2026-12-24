#!/usr/bin/env bash
# Собирает extras-архив для deploy_botfather_remote.sh: то, что НЕ входит в
# server-admin/ артефакт, но нужно BotFather в проде:
#   botfather/{index.html,shot1..3.png}  — mini app из landing/miniapps/botfather/
#   catalog.json                         — запись botfather для аддитивного merge
#   botfather.py                         — XMPP-бот (паритет RESERVED, #10)
# Usage: server-admin/tools/package_botfather_extras.sh [out.tgz]
set -euo pipefail

OUT="${1:-/tmp/botfather-extras.tgz}"
REPO_ROOT="$(cd "$(dirname "$0")/../.." && pwd)"

command -v tar >/dev/null || { echo "tar not found" >&2; exit 1; }
for f in landing/miniapps/botfather/index.html landing/miniapps/catalog.json \
         server/botfather/botfather.py; do
  [ -f "$REPO_ROOT/$f" ] || { echo "missing: $f" >&2; exit 1; }
done

STAGE="$(mktemp -d)"
trap 'rm -rf "$STAGE"' EXIT

mkdir -p "$STAGE/botfather"
cp -a "$REPO_ROOT/landing/miniapps/botfather/." "$STAGE/botfather/"
cp -a "$REPO_ROOT/landing/miniapps/catalog.json" "$STAGE/catalog.json"
cp -a "$REPO_ROOT/server/botfather/botfather.py" "$STAGE/botfather.py"

# Запись botfather обязана ссылаться только на файлы, которые мы положили.
python3 - "$STAGE" <<'PY'
import json, os, sys
stage = sys.argv[1]
apps = json.load(open(os.path.join(stage, 'catalog.json'), encoding='utf-8')).get('apps', [])
bf = [a for a in apps if a.get('id') == 'botfather']
assert bf, 'no botfather in catalog.json'
rec = bf[0]
for url in rec.get('screenshots') or []:
    name = url.rsplit('/', 1)[1]
    assert os.path.isfile(os.path.join(stage, 'botfather', name)), name
assert os.path.isfile(os.path.join(stage, 'botfather', 'index.html'))
PY

tar -czf "$OUT" -C "$STAGE" ./botfather ./catalog.json ./botfather.py
tar -tzf "$OUT" | sed 's/^/  /'
echo "packaged: $OUT ($(du -h "$OUT" | cut -f1))"
