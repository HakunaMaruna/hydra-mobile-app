#!/usr/bin/env bash
# Выкладка BotFather (P0–P4 + #10–#12) на прод `msc`. Запускается НА хосте
# (локальный оркестратор — deploy_botfather_prod.sh).
#
# Почему не только deploy_remote.sh:
#   * server-admin-артефакт не содержит landing/miniapps/*, а прод-каталог
#     имеет записи, которых нет в репо (max_web, bridge) → catalog.json
#     правится аддитивно (дописывается только запись botfather);
#   * Caddyfile монтируется ro в контейнер hg-server-admin → нужен caddy reload;
#   * XMPP-бот /opt/botfather/botfather.py — отдельный файл/сервис (паритет #10).
#
# Режимы:
#   DRY_RUN=1 (по умолчанию) — только проверки и план, ничего не пишет.
#   DRY_RUN=0 — бэкап, установка, проверки; при ошибке — откат.
#   ROLLBACK_DIR=... — только восстановление из бэкапа /root/hg-bf-backup-*.
set -euo pipefail

ARTIFACT="${1:-/tmp/server-admin-deploy.tgz}"
EXTRAS="${2:-/tmp/botfather-extras.tgz}"
DRY_RUN_SET="${DRY_RUN:-}"
DRY_RUN="${DRY_RUN:-1}"
ROLLBACK_DIR="${ROLLBACK_DIR:-}"

TARGET_DIR="${TARGET_DIR:-/opt/haligali-server-admin}"
API_BIN="${API_BIN:-/usr/local/bin/hg-ejabberd-admin-api.py}"
BOTFATHER_PY="${BOTFATHER_PY:-/opt/botfather/botfather.py}"
BOTFATHER_SERVICE="${BOTFATHER_SERVICE:-hg-botfather}"
SERVICE="${SERVICE:-hg-server-admin-api}"
CADDY_CONTAINER="${CADDY_CONTAINER:-hg-server-admin}"
HEALTH="${HEALTH:-http://172.17.0.1:8787/api/health}"
BACKUP_ROOT="${BACKUP_ROOT:-/root}"
SUDO="${SUDO:-sudo -n}"

log() { printf '[bf-deploy] %s\n' "$*"; }
die() { printf '[bf-deploy][ERROR] %s\n' "$*" >&2; exit 1; }
run() { if [ "$DRY_RUN" = "1" ]; then printf '[dry-run] %s\n' "$*"; else "$@"; fi; }
sroot() { run $SUDO "$@"; }

if [ "$(id -u)" -eq 0 ]; then SUDO=""; fi

# ---------- rollback-only режим ----------
if [ -n "$ROLLBACK_DIR" ]; then
  [ -d "$ROLLBACK_DIR/server-admin" ] || die "нет бэкапа: $ROLLBACK_DIR/server-admin"
  [ -n "$DRY_RUN_SET" ] || DRY_RUN=0
  log "ОТКАТ из $ROLLBACK_DIR"
  sroot rsync -a --delete --exclude 'landing/apk/' --exclude 'landing/updates/' \
    "$ROLLBACK_DIR/server-admin/" "$TARGET_DIR/"
  # Caddyfile пишем на месте (truncate), чтобы не подменить inode bind-mount.
  $SUDO test -f "$ROLLBACK_DIR/server-admin/Caddyfile" && sroot sh -c 'cat "$1" > "$2"' _ \
    "$ROLLBACK_DIR/server-admin/Caddyfile" "$TARGET_DIR/Caddyfile" || true
  # mini app, которой не было до выкладки, убираем отдельно (rsync её не удаляет,
  # т.к. в бэкапе каталога landing/miniapps/botfather отсутствовал).
  sroot rm -rf "$TARGET_DIR/landing/miniapps/botfather" "$TARGET_DIR/landing/miniapps/botfather_app" || true
  [ -f "$ROLLBACK_DIR/api-bin.py" ] && sroot cp -a "$ROLLBACK_DIR/api-bin.py" "$API_BIN" && sroot chmod +x "$API_BIN"
  [ -f "$ROLLBACK_DIR/botfather.py" ] && sroot cp -a "$ROLLBACK_DIR/botfather.py" "$BOTFATHER_PY"
  run $SUDO systemctl restart "$SERVICE" || true
  run $SUDO systemctl restart "$BOTFATHER_SERVICE" || true
  run $SUDO docker exec "$CADDY_CONTAINER" caddy reload --config /etc/caddy/Caddyfile --adapter caddyfile || true
  log "откат выполнен (сервисы перезапущены)"
  exit 0
fi

# ---------- preflight ----------
[ -f "$ARTIFACT" ] || die "нет артефакта: $ARTIFACT"
[ -f "$EXTRAS" ] || die "нет extras: $EXTRAS"
[ "$(tar -tzf "$ARTIFACT" | head -1)" = "server-admin/" ] || die "артефакт без top-level server-admin/"
log "артефакт: $ARTIFACT ($(du -h "$ARTIFACT" | cut -f1)); extras: $EXTRAS"
log "host: $(hostname); TARGET_DIR=$TARGET_DIR"

# Текущие ключевые файлы прода: фиксируем, что именно меняем.
log "--- текущее состояние прода ---"
$SUDO md5sum "$TARGET_DIR/api.py" "$API_BIN" "$TARGET_DIR/app.js" "$TARGET_DIR/Caddyfile" \
  "$TARGET_DIR/hg_panel/catalog.py" "$BOTFATHER_PY" "$TARGET_DIR/landing/miniapps/catalog.json" 2>/dev/null || true
$SUDO test -f "$TARGET_DIR/hg_panel/bridge.py" && $SUDO md5sum "$TARGET_DIR/hg_panel/bridge.py" || die "нет bridge.py на проде (неожиданно)"
$SUDO test -f "$API_BIN" && $SUDO grep -q "/api/me/bridge" "$API_BIN" || die "API_BIN без bridge-хуков — прервано, чтобы не сломать мост"

STAGE="$(mktemp -d)"
trap 'rm -rf "$STAGE"' EXIT
tar -xzf "$ARTIFACT" -C "$STAGE"
tar -xzf "$EXTRAS" -C "$STAGE"
[ -f "$STAGE/botfather_app/index.html" ] || die "extras без botfather_app/index.html"
[ -f "$STAGE/botfather.py" ] || die "extras без botfather.py"
grep -q "/api/v1/miniapps" "$STAGE/server-admin/Caddyfile" || die "в артефакте Caddyfile нет @miniappapi"
grep -q "moderationDashPanel" "$STAGE/server-admin/app.js" || die "в артефакте app.js нет сводки модерации"
[ -f "$STAGE/server-admin/hg_panel/botfather_api.py" ] || die "в артефакте нет botfather_api.py"

# Дополнительные проверки артефакта на хосте (до любых изменений).
python3 - "$STAGE" <<'PY'
import json, os, py_compile, sys, tempfile
stage = sys.argv[1]
base = os.path.join(stage, 'server-admin')
with tempfile.TemporaryDirectory() as td:
    for rel in ('api.py', 'hg_panel/botfather_api.py', 'hg_panel/submissions.py',
                'hg_panel/catalog.py', 'hg_panel/bridge.py'):
        py_compile.compile(os.path.join(base, rel), doraise=True,
                           cfile=os.path.join(td, rel.replace('/', '_') + 'c'))
    # Запись botfather в extras обязана ссылаться на уже существующие файлы.
    repo = json.load(open(os.path.join(stage, 'catalog.json'), encoding='utf-8'))
    bf = [a for a in repo.get('apps', []) if a.get('id') == 'botfather_app']
    assert bf, 'extras catalog.json без записи botfather_app'
    rec = bf[0]
    for url in rec.get('screenshots') or []:
        assert url.startswith('https://hydrachat.online/miniapps/botfather_app/'), url
        name = url.rsplit('/', 1)[1]
        assert os.path.isfile(os.path.join(stage, 'botfather_app', name)), name
    assert rec.get('url', '').endswith('/miniapps/botfather_app/index.html'), rec.get('url')
    assert os.path.isfile(os.path.join(stage, 'botfather_app', 'index.html'))
print('py_compile + extras OK')
PY

# ---------- бэкап ----------
TS="$(date +%Y%m%d-%H%M%S)"
BACKUP="$BACKUP_ROOT/hg-bf-backup-$TS"
log "бэкап -> $BACKUP"
if [ "$DRY_RUN" != "1" ]; then
  $SUDO mkdir -p "$BACKUP"
  $SUDO rsync -a --exclude 'landing/apk/' --exclude 'landing/updates/' \
    --exclude 'landing/miniapps/botfather_app/' "$TARGET_DIR/" "$BACKUP/server-admin/"
  $SUDO cp -a "$API_BIN" "$BACKUP/api-bin.py"
  $SUDO cp -a "$BOTFATHER_PY" "$BACKUP/botfather.py" 2>/dev/null || true
  # Оставляем 2 бэкапа — как deploy_remote.sh (защита от disk-full).
  ls -1dt "$BACKUP_ROOT"/hg-bf-backup-* 2>/dev/null | tail -n +3 | while IFS= read -r old; do
    [ -n "$old" ] && [ "$old" != "$BACKUP" ] && $SUDO rm -rf -- "$old" && log "prune old: $old"
  done || true
fi

rollback() {
  local code=$?
  [ "$code" -eq 0 ] && return 0
  log "ОШИБКА (exit $code) — откат из $BACKUP"
  if [ "$DRY_RUN" = "1" ] || [ ! -d "$BACKUP/server-admin" ]; then
    log "бэкапа нет/DRY-RUN — откат невозможен, но и изменений не было"
    exit "$code"
  fi
  $SUDO rsync -a --delete --exclude 'landing/apk/' --exclude 'landing/updates/' \
    "$BACKUP/server-admin/" "$TARGET_DIR/"
  $SUDO test -f "$BACKUP/server-admin/Caddyfile" && $SUDO sh -c 'cat "$1" > "$2"' _ \
    "$BACKUP/server-admin/Caddyfile" "$TARGET_DIR/Caddyfile" || true
  $SUDO rm -rf "$TARGET_DIR/landing/miniapps/botfather" "$TARGET_DIR/landing/miniapps/botfather_app" || true
  $SUDO cp -a "$BACKUP/api-bin.py" "$API_BIN" && $SUDO chmod +x "$API_BIN"
  $SUDO cp -a "$BACKUP/botfather.py" "$BOTFATHER_PY" 2>/dev/null || true
  $SUDO systemctl restart "$SERVICE" || true
  $SUDO systemctl restart "$BOTFATHER_SERVICE" || true
  $SUDO docker exec "$CADDY_CONTAINER" caddy reload --config /etc/caddy/Caddyfile --adapter caddyfile || true
  sleep 3
  if curl -fsS -m 5 "$HEALTH" >/dev/null 2>&1; then
    log "откат выполнен, сервис здоров (бэкап: $BACKUP)"
  else
    log "ОТКАТ НЕ ЗДОРОВ — нужен ручной разбор (бэкап: $BACKUP)"
  fi
  exit "$code"
}
if [ "$DRY_RUN" != "1" ]; then trap rollback EXIT; fi

# ---------- 1. server-admin: API + SPA ----------
log "1/5 server-admin: чистим __pycache__, кладём артефакт"
sroot rm -rf "$TARGET_DIR/hg_panel/__pycache__"
sroot cp -a "$STAGE/server-admin/." "$TARGET_DIR/"
# Caddyfile лежит файловым bind-mount'ом в контейнер: пишем in-place (truncate),
# чтобы контейнер увидел новый контент после caddy reload.
sroot sh -c 'cat "$1" > "$2"' _ "$STAGE/server-admin/Caddyfile" "$TARGET_DIR/Caddyfile"
sroot cp -a "$STAGE/server-admin/api.py" "$API_BIN"
sroot chmod +x "$API_BIN"
# __pycache__ мог появиться у бота/панели только после рестарта — ок.

# ---------- 2. landing: botfather mini app + аддитивный catalog.json ----------
log "2/5 landing/miniapps/botfather_app + запись botfather_app в catalog.json"
sroot mkdir -p "$TARGET_DIR/landing/miniapps/botfather_app"
sroot cp -a "$STAGE/botfather_app/." "$TARGET_DIR/landing/miniapps/botfather_app/"
if [ "$DRY_RUN" = "1" ]; then
  printf '[dry-run] merge catalog.json: добавить id=botfather_app (существующие записи не меняются)\n'
  python3 - "$TARGET_DIR/landing/miniapps/catalog.json" "$STAGE/catalog.json" <<'PY'
import json, sys
prod = json.load(open(sys.argv[1], encoding='utf-8'))
repo = json.load(open(sys.argv[2], encoding='utf-8'))
print('  сейчас:', [a.get('id') for a in prod.get('apps', [])])
print('  будет :', [a.get('id') for a in prod.get('apps', [])]
      + ([] if any(a.get('id') == 'botfather_app' for a in prod.get('apps', [])) else ['botfather_app']))
print('  (запись botfather_app из extras присутствует:',
      any(a.get('id') == 'botfather_app' for a in repo.get('apps', [])), ')')
PY
else
  python3 - "$TARGET_DIR/landing/miniapps/catalog.json" "$STAGE/catalog.json" <<'PY'
import json, os, sys, tempfile
prod_path, repo_path = sys.argv[1], sys.argv[2]
with open(prod_path, encoding='utf-8') as f:
    prod = json.load(f)
apps = prod.setdefault('apps', [])
if any(isinstance(a, dict) and a.get('id') == 'botfather_app' for a in apps):
    print('botfather_app уже есть в прод-catalog.json — оставляем как есть')
else:
    repo = json.load(open(repo_path, encoding='utf-8'))
    bf = next(a for a in repo.get('apps', []) if a.get('id') == 'botfather_app')
    apps.append(bf)
    fd, tmp = tempfile.mkstemp(dir=os.path.dirname(prod_path), prefix='.catalog-', suffix='.tmp')
    with os.fdopen(fd, 'w', encoding='utf-8') as f:
        json.dump(prod, f, ensure_ascii=False, indent=2)
        f.write('\n')
    os.chmod(tmp, 0o644)
    os.replace(tmp, prod_path)
    print('добавлена запись botfather_app; apps =', [a.get('id') for a in apps])
PY
fi

# ---------- 3. XMPP-бот: паритет RESERVED (#10) ----------
log "3/5 $BOTFATHER_PY (паритет RESERVED #10)"
sroot cp -a "$STAGE/botfather.py" "$BOTFATHER_PY"

# ---------- 4. рестарты ----------
log "4/5 рестарт $SERVICE и $BOTFATHER_SERVICE"
run $SUDO systemctl restart "$SERVICE"
run $SUDO systemctl restart "$BOTFATHER_SERVICE"
if [ "$DRY_RUN" != "1" ]; then
  ok=0
  for _ in $(seq 1 30); do curl -fsS -m 3 "$HEALTH" >/dev/null 2>&1 && ok=1 && break; sleep 1; done
  [ "$ok" = "1" ] || die "health не поднялся: $HEALTH"
fi

# ---------- 5. Caddy reload ----------
log "5/5 caddy validate + reload ($CADDY_CONTAINER)"
run $SUDO docker exec "$CADDY_CONTAINER" caddy validate --config /etc/caddy/Caddyfile --adapter caddyfile >/dev/null
run $SUDO docker exec "$CADDY_CONTAINER" caddy reload --config /etc/caddy/Caddyfile --adapter caddyfile
if [ "$DRY_RUN" != "1" ]; then
  _host_md5="$(md5sum "$STAGE/server-admin/Caddyfile" | cut -d' ' -f1)"
  _ct_md5="$($SUDO docker exec "$CADDY_CONTAINER" md5sum /etc/caddy/Caddyfile | cut -d' ' -f1)"
  [ "$_host_md5" = "$_ct_md5" ] || die "контейнер видит старый Caddyfile ($_ct_md5 != $_host_md5) — нужен docker restart $CADDY_CONTAINER"
  log "Caddyfile в контейнере совпадает с новым ($_ct_md5)"
fi

# ---------- проверки ----------
if [ "$DRY_RUN" = "1" ]; then
  log "DRY-RUN завершён: изменений нет."
  exit 0
fi

log "интегральная сверка артефакта на диске"
mism=""
while IFS= read -r rel; do
  if ! cmp -s "$STAGE/server-admin/$rel" "$TARGET_DIR/$rel"; then mism="$mism $rel"; fi
done < <(cd "$STAGE/server-admin" && find . -type f | sed 's|^\./||')
[ -z "$mism" ] || die "файлы отличаются после установки:$mism"
cmp -s "$STAGE/server-admin/api.py" "$API_BIN" || die "API_BIN отличается от api.py"
cmp -s "$STAGE/botfather.py" "$BOTFATHER_PY" || die "BOTFATHER_PY отличается"

log "smoke (ожидаем НЕ 404 и живой API):"
code() { curl -sk -m 10 -o /dev/null -w '%{http_code}' "$1"; }
h1=$(code https://hydrachat.online/api/v1/botfather/bots)
h2=$(code https://hydrachat.online/api/v1/miniapps/mine)
h3=$(code https://hydrachat.online/api/v1/catalog)
h4=$(code https://hydrachat.online/miniapps/botfather_app/index.html)
h5=$(code https://hydrachat.online/api/health)
h6=$(code https://panel.hydrachat.online/api/v1/botfather/bots)
printf '  botfather/bots=%s miniapps/mine=%s catalog=%s page=%s health=%s panel_botfather=%s\n' "$h1" "$h2" "$h3" "$h4" "$h5" "$h6"
[ "$h1" != "404" ] || die "hydrachat.online/api/v1/botfather/bots всё ещё 404 (Caddy?)"
[ "$h2" != "404" ] || die "hydrachat.online/api/v1/miniapps/mine всё ещё 404 (Caddy?)"
[ "$h3" = "200" ] || die "каталог не 200"
[ "$h4" = "200" ] || die "страница mini app не 200"
[ "$h5" = "200" ] || die "health не 200"
[ "$h6" != "404" ] || die "panel botfather 404"
systemctl is-active --quiet "$SERVICE" || die "$SERVICE не active"
systemctl is-active --quiet "$BOTFATHER_SERVICE" || die "$BOTFATHER_SERVICE не active"

log "ГОТОВО. Бэкап: $BACKUP; откат: ROLLBACK_DIR=$BACKUP bash /tmp/deploy_botfather_remote.sh"
