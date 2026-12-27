"""Alerts (Hydra bot / webhook / Telegram) + persisted alert history +
DNS watcher (external zones auto A-records).
Вынесено из api.py дословно (P2). powerdns/reports импортируются лениво
внутри функций (цикл alerts <-> powerdns/reports)."""
import html as _html
import json
import os
import re
import sqlite3
import sys
import threading
import time
import urllib.parse
import urllib.request
import urllib.error
from hg_panel.core import MUC_SERVICE, bots_load, registered_users, rooms, snapshot  # noqa: F401
from hg_panel.health import PUBLIC_DOMAIN  # noqa: F401
from hg_panel.metrics import METRICS_DB  # noqa: F401

# ---------------- Alerts (Hydra bot / webhook / Telegram) ----------------
ALERT_WEBHOOK_URL = os.environ.get("ADMIN_ALERT_WEBHOOK_URL", "").strip()
ALERT_TELEGRAM_TOKEN = os.environ.get("ADMIN_ALERT_TELEGRAM_TOKEN", "").strip()
ALERT_TELEGRAM_CHAT_ID = os.environ.get("ADMIN_ALERT_TELEGRAM_CHAT_ID", "").strip()
ALERT_BOT_TOKEN = os.environ.get("ADMIN_ALERT_BOT_TOKEN", "").strip()
ALERT_BOT_NAME = os.environ.get("ADMIN_ALERT_BOT_NAME", "").strip()  # read token from /opt/botfather/bots.json
ALERT_CHAT_ID = os.environ.get("ADMIN_ALERT_CHAT_ID", "admin@localhost").strip()  # recipient JID in our messenger
# Optional comma/semicolon separated list. This is important in practice:
# alerts sent only to an account that is not open in the messenger remain in
# the offline queue, so the operator may never see them.
ALERT_CHAT_IDS_RAW = os.environ.get("ADMIN_ALERT_CHAT_IDS", "").strip()
ALERT_BOT_API = os.environ.get("ADMIN_ALERT_BOT_API", "http://172.17.0.1:8789").strip().rstrip("/")
ALERT_COOLDOWN = max(30, int(os.environ.get("ADMIN_ALERT_COOLDOWN", "300")))
PANEL_URL = os.environ.get("ADMIN_PANEL_URL", "https://" + PUBLIC_DOMAIN).strip().rstrip("/")
REPORTS_FILE = os.environ.get("ADMIN_REPORTS_FILE", "/opt/botfather/reports.json")
REPORT_STATUS_FILE = os.environ.get("ADMIN_REPORT_STATUS_FILE", "/var/lib/hg-server-admin/report-status.json")
REPORTS_LOCK = threading.Lock()
_alert_lock = threading.Lock()
_alert_state = {
    "problems": {}, "last_sent": {}, "last_fail_login": 0,
    "last_delivery_at": 0, "last_delivery_ok": False, "last_delivery_error": "",
    "deliveries_ok": 0, "deliveries_failed": 0,
}
_event_watch_lock = threading.Lock()
_event_watch_state = {"users": None, "rooms": None, "reports": None}

# ---------------- Alert history (persisted in the metrics SQLite DB) ----------------
ALERT_HISTORY_KEEP = 1000
_alert_history_lock = threading.Lock()
_alert_history_ready = False

def _alert_history_init():
    """Create the alert_events table on first use (same DB file/pattern as
    metrics; history must survive restarts, unlike in-memory _alert_state)."""
    global _alert_history_ready
    if _alert_history_ready:
        return True
    try:
        parent = os.path.dirname(METRICS_DB) or "."
        os.makedirs(parent, mode=0o700, exist_ok=True)
        conn = sqlite3.connect(METRICS_DB, timeout=5)
        try:
            conn.execute("PRAGMA journal_mode=WAL")
            conn.execute("""
                CREATE TABLE IF NOT EXISTS alert_events (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    ts INTEGER NOT NULL,
                    status TEXT, title TEXT, label TEXT,
                    ok INTEGER, details TEXT,
                    delivered INTEGER, channels TEXT, error TEXT
                )""")
            conn.execute("CREATE INDEX IF NOT EXISTS idx_alert_events_ts ON alert_events(ts)")
            conn.commit()
        finally:
            conn.close()
        try:
            os.chmod(METRICS_DB, 0o600)
        except OSError:
            pass
        _alert_history_ready = True
    except Exception as e:
        print(json.dumps({"time": int(time.time() * 1000), "alert_history_init_error": str(e)[:200]}, ensure_ascii=False), flush=True)
    return _alert_history_ready

def _alert_delivery_summary(deliveries):
    delivered = any(d.get("ok") for d in deliveries)
    channels = []
    for d in deliveries:
        ch = d.get("channel") or ""
        if ch and ch not in channels:
            channels.append(ch)
    error = ""
    if not delivered:
        for d in deliveries:
            if d.get("error"):
                error = str(d["error"])[:300]
                break
    return delivered, channels, error

def _alert_history_record(meta, deliveries):
    """Persist one actually-sent alert (best-effort; never raises)."""
    if not meta:
        return
    try:
        if not _alert_history_init():
            return
        delivered, channels, error = _alert_delivery_summary(deliveries or [])
        details = meta.get("details") or {}
        details_json = json.dumps(
            {str(k): str(v)[:300] for k, v in details.items() if v not in (None, "")},
            ensure_ascii=False)
        with _alert_history_lock:
            conn = sqlite3.connect(METRICS_DB, timeout=5)
            try:
                conn.execute(
                    "INSERT INTO alert_events (ts, status, title, label, ok, details, delivered, channels, error)"
                    " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    (int(time.time() * 1000),
                     str(meta.get("status") or "")[:60],
                     str(meta.get("title") or "")[:300],
                     str(meta.get("label") or "")[:60],
                     1 if meta.get("ok") else 0,
                     details_json,
                     1 if delivered else 0,
                     ",".join(channels)[:200],
                     error[:300]))
                conn.execute(
                    "DELETE FROM alert_events WHERE id NOT IN"
                    " (SELECT id FROM alert_events ORDER BY id DESC LIMIT ?)",
                    (ALERT_HISTORY_KEEP,))
                conn.commit()
            finally:
                conn.close()
    except Exception as e:
        print(json.dumps({"time": int(time.time() * 1000), "alert_history_error": str(e)[:200]}, ensure_ascii=False), flush=True)

def alerts_history(limit=50, offset=0):
    limit = max(1, min(200, int(limit or 50)))
    offset = max(0, int(offset or 0))
    items = []
    total = 0
    if _alert_history_init():
        try:
            conn = sqlite3.connect(METRICS_DB, timeout=5)
            conn.row_factory = sqlite3.Row
            try:
                total = conn.execute("SELECT COUNT(*) FROM alert_events").fetchone()[0]
                rows = conn.execute(
                    "SELECT ts, status, title, label, ok, details, delivered, channels, error"
                    " FROM alert_events ORDER BY id DESC LIMIT ? OFFSET ?",
                    (limit, offset)).fetchall()
                for r in rows:
                    try:
                        details = json.loads(r["details"] or "{}")
                    except Exception:
                        details = {}
                    items.append({
                        "ts": r["ts"], "status": r["status"] or "", "title": r["title"] or "",
                        "label": r["label"] or "", "ok": bool(r["ok"]), "details": details,
                        "delivered": bool(r["delivered"]),
                        "channels": [c for c in (r["channels"] or "").split(",") if c],
                        "error": r["error"] or "",
                    })
            finally:
                conn.close()
        except Exception as e:
            print(json.dumps({"time": int(time.time() * 1000), "alert_history_error": str(e)[:200]}, ensure_ascii=False), flush=True)
    return {"items": items, "total": total, "limit": limit, "offset": offset}

def _alert_botsecrets():
    """Ленивый импорт botsecrets (как в botfather_api.py): модуль лежит в
    /opt/botapi на проде и в server/botapi в репозитории."""
    for _p in ("/opt/botapi",
               os.path.abspath(os.path.join(os.path.dirname(__file__), "..", "..", "server", "botapi"))):
        if os.path.isdir(_p) and _p not in sys.path:
            sys.path.insert(0, _p)
    try:
        import botsecrets  # type: ignore
        return botsecrets
    except Exception:
        return None


def _alert_bot_token():
    if ALERT_BOT_TOKEN:
        return ALERT_BOT_TOKEN
    if ALERT_BOT_NAME:
        # 1) legacy: raw token in botfather bots.json (old installs)
        try:
            bots = bots_load()
            rec = bots.get(ALERT_BOT_NAME) or {}
            tok = (rec.get("token") or "").strip()
            if tok and not tok.startswith("v1:"):
                return tok
        except Exception:
            pass
        # 2) current: api_token зашифрован в botapi secrets.json (v1:...);
        # расшифровываем через botsecrets, иначе передавать v1:... в URL нельзя.
        bs = _alert_botsecrets()
        if bs is not None:
            try:
                tok2 = (bs.get_api_token(ALERT_BOT_NAME) or "").strip()
                if tok2:
                    return tok2
            except Exception:
                pass
        try:
            sec_path = os.environ.get("ADMIN_ALERT_BOT_SECRETS_FILE", "/opt/botapi/secrets.json")
            with open(sec_path, "r", encoding="utf-8") as f:
                sec = json.load(f) or {}
            rec2 = ((sec.get("bots") if isinstance(sec, dict) else None) or {}).get(ALERT_BOT_NAME) or {}
            raw = (rec2.get("api_token") or rec2.get("token") or "").strip()
            if raw and not raw.startswith("v1:"):
                return raw
        except Exception:
            pass
    return ""

def _alert_recipients():
    raw = ALERT_CHAT_IDS_RAW or ALERT_CHAT_ID
    out = []
    for part in raw.replace(";", ",").split(","):
        value = part.strip().lower()
        if value and value not in out:
            out.append(value)
    return out

def alerts_enabled():
    return bool(ALERT_WEBHOOK_URL or (ALERT_TELEGRAM_TOKEN and ALERT_TELEGRAM_CHAT_ID) or (_alert_bot_token() and _alert_recipients()))

def _panel_link(page, query=None):
    url = PANEL_URL + "/"
    if query:
        url += "?" + urllib.parse.urlencode(query)
    return url + "#" + page

def _format_alert(status, title, details=None, ok=False, label="Сервис", links=None):
    # The messenger renders a small HTML subset (bold/links). Dynamic values
    # are escaped first; webhook/Telegram deliveries receive a plain-text
    # conversion in _deliver_alert.
    def esc(v):
        return _html.escape(str(v), quote=True).replace("\n", "<br/>")
    icon = "✅" if ok else "🔴"
    state = "OK" if ok else "DOWN"
    ts = time.strftime("%Y-%m-%d %H:%M:%S", time.localtime())
    lines = [
        f"<b>{icon} {esc(status)}</b> | Hydra — панель",
        "━━━━━━━━━━━━━━━━━━",
        f"<b>{esc(label)}:</b> {esc(title)}",
        f"<b>Статус:</b> {state}",
    ]
    if details:
        for k, v in details.items():
            if v is None or v == "":
                continue
            lines.append(f"<b>{esc(k)}:</b> {esc(v)}")
    link_items = list(links or [])
    link_items.append(("Открыть панель", _panel_link("dashboard")))
    lines.append(
        "<b>🔗 Быстрые ссылки:</b> " + " · ".join(
            '<a href="%s">%s</a>' % (esc(url), esc(text)) for text, url in link_items
        )
    )
    lines.append(f"<b>Время:</b> {ts}")
    return "<br/>".join(lines)

def _plain_alert_text(text):
    text = re.sub(r'<a href="([^"]+)">(.*?)</a>', r"\2 (\1)", text or "", flags=re.S)
    text = re.sub(r"<[^>]+>", "", text)
    return _html.unescape(text)

def _deliver_alert(text, meta=None):
    """Deliver one alert synchronously. Returns sanitized delivery results.
    When structured meta is given, the sent alert is recorded to history."""
    import urllib.error
    import urllib.request
    deliveries = []

    def _target_name(url):
        try:
            return urllib.parse.urlparse(url).netloc or "local"
        except Exception:
            return "local"

    def _attempt(channel, target, url, payload, headers=None):
        item = {"channel": channel, "target": target, "ok": False}
        try:
            req_headers = {"Content-Type": "application/json"}
            if headers:
                req_headers.update(headers)
            req = urllib.request.Request(
                url, data=json.dumps(payload, ensure_ascii=False).encode("utf-8"),
                headers=req_headers, method="POST")
            with urllib.request.urlopen(req, timeout=10) as resp:
                body = resp.read().decode("utf-8", errors="replace")
                if resp.status >= 400:
                    raise RuntimeError(body[:200] or ("HTTP %s" % resp.status))
                # The local bot gateway is Telegram-shaped; do not treat a
                # well-formed {"ok": false} body as a delivered alert.
                try:
                    parsed = json.loads(body or "{}")
                    if isinstance(parsed, dict) and parsed.get("ok") is False:
                        raise RuntimeError(str(parsed.get("description") or parsed)[:200])
                except RuntimeError:
                    raise
                except Exception:
                    pass
            item["ok"] = True
        except Exception as e:
            detail = str(e)[:300]
            try:
                detail += " " + e.read().decode("utf-8", errors="replace")[:200]
            except Exception:
                pass
            item["error"] = detail.strip()
            print(json.dumps({
                "time": int(time.time() * 1000), "alert_error": item["error"],
                "channel": channel, "target": target,
            }, ensure_ascii=False), flush=True)
        with _alert_lock:
            _alert_state["last_delivery_at"] = int(time.time())
            _alert_state["last_delivery_ok"] = bool(item["ok"])
            _alert_state["last_delivery_error"] = "" if item["ok"] else item.get("error", "")
            if item["ok"]:
                _alert_state["deliveries_ok"] += 1
            else:
                _alert_state["deliveries_failed"] += 1
        deliveries.append(item)
        return item

    plain_text = _plain_alert_text(text)
    if ALERT_WEBHOOK_URL:
        _attempt("webhook", _target_name(ALERT_WEBHOOK_URL), ALERT_WEBHOOK_URL, {"text": plain_text})
    if ALERT_TELEGRAM_TOKEN and ALERT_TELEGRAM_CHAT_ID:
        _attempt(
            "telegram", ALERT_TELEGRAM_CHAT_ID,
            "https://api.telegram.org/bot%s/sendMessage" % ALERT_TELEGRAM_TOKEN,
            {"chat_id": ALERT_TELEGRAM_CHAT_ID, "text": plain_text},
        )
    bot_token = _alert_bot_token()
    if bot_token and ALERT_BOT_API:
        for recipient in _alert_recipients():
            _attempt(
                "haligali_bot", recipient,
                "%s/v1/bot/sendMessage" % ALERT_BOT_API,
                {"chat_id": recipient, "text": text},
                {"Authorization": "Bearer %s" % bot_token},
            )
    _alert_history_record(meta, deliveries)
    return deliveries

def _alert_send(text, meta=None):
    # best-effort; never raise
    try:
        _deliver_alert(text, meta)
    except Exception as e:
        print(json.dumps({"time": int(time.time() * 1000), "alert_error": str(e)[:300]}, ensure_ascii=False), flush=True)

def send_alert_now(text, meta=None):
    return _deliver_alert(text, meta)

def alerts_status():
    with _alert_lock:
        state = dict(_alert_state)
    return {
        "enabled": alerts_enabled(),
        "botConfigured": bool(_alert_bot_token()),
        "botName": ALERT_BOT_NAME or None,
        "recipients": _alert_recipients(),
        "cooldownSeconds": ALERT_COOLDOWN,
        "webhookConfigured": bool(ALERT_WEBHOOK_URL),
        "telegramConfigured": bool(ALERT_TELEGRAM_TOKEN and ALERT_TELEGRAM_CHAT_ID),
        "lastDeliveryAt": state.get("last_delivery_at") or None,
        "lastDeliveryOk": bool(state.get("last_delivery_ok")),
        "lastDeliveryError": state.get("last_delivery_error") or "",
        "deliveriesOk": state.get("deliveries_ok") or 0,
        "deliveriesFailed": state.get("deliveries_failed") or 0,
        "reportsNew": _reports_new_count(),
    }


def _reports_new_count():
    # Ленивый импорт (P2): reports ещё не вынесен на момент alerts;
    # после выноса reports импорт станет прямым внутри этой функции.
    try:
        from hg_panel.reports import reports_snapshot
        return reports_snapshot(status="new", limit=1).get("counts", {}).get("new", 0)
    except Exception:
        return 0

def alert_event(status, title, details=None, ok=False, label="Событие", cooldown=None, key=None, links=None):
    """Send a throttled operational event alert in a background thread."""
    if not alerts_enabled():
        return False
    now = time.time()
    guard = cooldown if cooldown is not None else 60
    guard_key = "event:" + (key or (status + ":" + title))
    with _alert_lock:
        last = _alert_state["last_sent"].get(guard_key, 0)
        if guard > 0 and now - last < guard:
            return False
        _alert_state["last_sent"][guard_key] = now
    msg = _format_alert(status, title, details, ok=ok, label=label, links=links)
    meta = {"status": status, "title": title, "label": label, "ok": ok,
            "details": details or {}, "key": guard_key}
    threading.Thread(target=_alert_send, args=(msg, meta), daemon=True).start()
    return True

_PANEL_ALERT_TITLES = {
    "user.ban": "Заблокирован аккаунт",
    "user.unban": "Разблокирован аккаунт",
    "user.delete": "Удалён аккаунт",
    "user.password": "Изменён пароль аккаунта",
    "session.kick_user": "Выполнен принудительный выход пользователя",
    "session.kick_session": "Закрыта сессия пользователя",
    "room.destroy": "Удалена чат-комната",
    "room.options": "Изменены настройки чат-комнаты",
    "room.affiliation": "Изменена роль участника чат-комнаты",
    "room.invite_create": "Создана серверная ссылка-приглашение",
    "room.invite_revoke": "Отозвана ссылка-приглашение",
    "room.invite_redeem": "Использована ссылка-приглашение",
    "room.invite_approve": "Подтверждена заявка по ссылке-приглашению",
    "room.invite_reject": "Отклонена заявка по ссылке-приглашению",
    "bot.delete": "Удалён бот",
    "bot.token": "Перевыпущен секретный токен бота",
    "bot.webhook": "Настроены уведомления бота по HTTPS",
    "bot.webhook_clear": "Удалены HTTPS-уведомления бота",
    "backup.create": "Создан backup сервера",
    "backup.export_snapshot": "Создан экспортный снимок",
    "logs.rotate": "Выполнена ротация журнала сервера",
    "logs.reopen": "Журнал сервера переоткрыт",
    "logs.set_level": "Изменён уровень подробности журнала",
    "maintenance.mam_purge": "Очищен архив сообщений",
    "maintenance.offline_purge": "Очищена очередь недоставленных сообщений",
    "admin.sessions_revoke": "Отозваны сессии панели администратора",
    "auth.csrf_failed": "Отклонён запрос панели с неверной защитной меткой",
    "report.status": "Изменён статус жалобы",
    "powerdns.zone_create": "Создана DNS-зона",
    "powerdns.zone_delete": "Удалена DNS-зона",
    "powerdns.rrset_replace": "Изменены DNS-записи",
    "powerdns.rrset_delete": "Удалены DNS-записи",
    "powerdns.notify": "Отправлено уведомление secondaries (notify)",
    "powerdns.reload": "Перечитаны DNS-зоны (notify all)",
    "powerdns.watcher_resync": "Ручная синхронизация внешних DNS-ссылок",
    "backup.restore": "Восстановлен backup сервера",
    "announce.send": "Объявление пользователям",
    "announce.motd_delete": "Удалён MOTD",
    "room.destroy_empty": "Удалены пустые комнаты",
    "room.destroy_unused": "Удалены неиспользуемые комнаты",
    "ejabberd.reload_config": "Перечитан конфиг ejabberd",
    "powerdns.history_rollback": "Откат DNS-зоны к снапшоту",
}

def alert_panel_action(action, target="", result="ok", details=""):
    if result != "ok" or (details or "") == "bulk":
        return False
    title = _PANEL_ALERT_TITLES.get(action)
    if not title:
        return False
    detail_map = {}
    if target:
        detail_map["Объект"] = str(target)[:300]
    if details:
        detail_map["Подробности"] = str(details)[:300]
    key = "panel:%s:%s" % (action, str(target or "").lower())
    urgent = action in {
        "user.ban", "user.password", "session.kick_user", "session.kick_session",
        "admin.sessions_revoke", "auth.csrf_failed",
    }
    links = []
    action_name = action
    localpart = str(target or "").split("@")[0].split("/")[0]
    if action_name.startswith("user.") or action_name.startswith("session."):
        if localpart:
            links.append(("Открыть пользователя", _panel_link("users", {"user": localpart})))
    elif action_name.startswith("room."):
        if localpart:
            links.append(("Открыть чат-комнату", _panel_link("rooms", {"room": localpart})))
    elif action_name == "report.status":
        links.append(("Открыть жалобу", _panel_link("reports", {"report": str(target or "")})))
    elif action_name.startswith("bot."):
        links.append(("Боты", _panel_link("bots")))
    elif action_name.startswith("backup."):
        links.append(("Настройки и backup", _panel_link("settings")))
    elif action_name.startswith("logs."):
        links.append(("Журналы", _panel_link("logs")))
    elif action_name.startswith("maintenance."):
        links.append(("Обслуживание", _panel_link("settings")))
    elif action_name.startswith("powerdns."):
        links.append(("DNS / PowerDNS", _panel_link("powerdns")))
    return alert_event(
        "Панель", title, detail_map, ok=not urgent, label="Событие",
        cooldown=120, key=key, links=links,
    )

def _short_list(values, limit=20):
    vals = [str(v) for v in values if str(v)]
    if len(vals) > limit:
        return ", ".join(vals[:limit]) + " и ещё %d" % (len(vals) - limit)
    return ", ".join(vals)

_dns_sync_state = {}
_dns_sync_state_lock = threading.Lock()

def _dns_sync_note(kind, action, count, status, error=None):
    with _dns_sync_state_lock:
        ent = _dns_sync_state.setdefault(kind, {"lastSyncAt": None, "lastAction": None,
                                                "lastCount": 0, "lastStatus": None,
                                                "lastError": None, "totalBatches": 0})
        ent["lastSyncAt"] = int(time.time() * 1000)
        ent["lastAction"] = action
        ent["lastCount"] = int(count or 0)
        ent["lastStatus"] = status
        ent["lastError"] = (str(error)[:200] if error else None)
        ent["totalBatches"] = int(ent.get("totalBatches") or 0) + 1

def dns_watcher_status():
    from hg_panel.powerdns import DNS_EXTERNAL_IP, DNS_EXTERNAL_ZONES  # noqa: F401  (P2 lazy)
    with _dns_sync_state_lock:
        zones = {}
        for kind, zone in DNS_EXTERNAL_ZONES.items():
            ent = dict(_dns_sync_state.get(kind) or {})
            ent.setdefault("lastSyncAt", None); ent.setdefault("lastAction", None)
            ent.setdefault("lastCount", 0); ent.setdefault("lastStatus", None)
            ent.setdefault("lastError", None); ent.setdefault("totalBatches", 0)
            ent["zone"] = zone
            ent["kind"] = kind
            zones[kind] = ent
    stamps = [z["lastSyncAt"] for z in zones.values() if z.get("lastSyncAt")]
    return {"zones": zones, "externalIp": DNS_EXTERNAL_IP,
            "updatedAt": max(stamps) if stamps else None}

def dns_watcher_resync():
    from hg_panel.powerdns import DNS_EXTERNAL_ZONES  # noqa: F401  (P2 lazy)
    """Force a full backfill of external-link A-records from current
    ejabberd state (same selection rules as the startup backfill)."""
    users_now = []
    for value in registered_users() or []:
        bare = str(value or "").split("/")[0].strip().lower()
        if bare:
            users_now.append(bare)
    try:
        known_bots = set((bots_load() or {}).keys())
    except Exception:
        known_bots = set()
    people = [u.split("@")[0] for u in users_now if not u.split("@")[0].endswith("_bot")]
    bots = [u.split("@")[0] for u in users_now
            if u.split("@")[0].endswith("_bot") or u.split("@")[0] == "botfather"
            or u.split("@")[0] in known_bots]
    room_names = []
    for room in rooms() or []:
        if isinstance(room, dict):
            jid = str(room.get("jid") or "").split("/")[0].strip().lower()
            label = jid.split("@")[0] if jid else str(room.get("name") or "").strip()
            if label:
                room_names.append(label)
    _dns_sync_batch("member", people)
    _dns_sync_batch("channel", room_names)
    _dns_sync_batch("bot", bots)
    return {"member": len(people), "channel": len(room_names), "bot": len(bots)}

def _dns_sync_batch(kind, names, delete=False):
    """Best-effort A-record sync for external username/channel links.

    Every person gets <localpart>.member.hydrachat.online and every chat-room
    gets <name>.channel.hydrachat.online pointing at this host, created in
    PowerDNS automatically when the entity appears (registration / room
    creation in any client, not only through this panel).
    """
    from hg_panel.powerdns import DNS_EXTERNAL_IP, DNS_EXTERNAL_ZONES, _dns_label_ok, pdns_patch_rrsets  # noqa: F401  (P2 lazy)
    zone = DNS_EXTERNAL_ZONES.get(kind)
    if not zone:
        return
    rrsets = []
    seen = set()
    for raw in names or []:
        name = str(raw or "").split("@")[0].strip().lower()
        if not name or name in seen or not _dns_label_ok(name):
            continue
        seen.add(name)
        fqdn = name + "." + zone
        if delete:
            rrsets.append({"name": fqdn, "type": "A", "changetype": "DELETE", "records": []})
        else:
            rrsets.append({"name": fqdn, "type": "A", "ttl": 3600, "changetype": "REPLACE",
                           "records": [{"content": DNS_EXTERNAL_IP, "disabled": False}]})
    if not rrsets:
        _dns_sync_note(kind, "delete" if delete else "create", 0, "empty")
        return
    try:
        st, data = pdns_patch_rrsets(zone, rrsets)
        _dns_sync_note(kind, "delete" if delete else "create", len(rrsets),
                       "ok" if st in (200, 204) else "failed",
                       None if st in (200, 204) else str((data or {}).get("error", ""))[:200])
        print(json.dumps({"time": int(time.time() * 1000), "dns_sync": kind,
                          "action": "delete" if delete else "create",
                          "count": len(rrsets), "status": st}, ensure_ascii=False), flush=True)
    except Exception as e:
        _dns_sync_note(kind, "delete" if delete else "create", len(rrsets), "error", str(e)[:200])
        print(json.dumps({"time": int(time.time() * 1000), "dns_sync_error": str(e)[:200]}, ensure_ascii=False), flush=True)

def watch_snapshot_events(registered, muc_rooms):
    """Detect accounts/bots and chat rooms that appeared since the last snapshot.

    The first snapshot after startup only establishes the baseline, so a
    restart never replays the whole user/room list as alerts. It does backfill
    external DNS links (<name>.channel…, <user>.member…) once, and later diffs
    keep those A-records in PowerDNS in sync with new registrations/rooms.
    This catches registrations made in the mobile app (not only through the
    admin panel) and chat rooms created through any client.
    """
    users_now = []
    for value in registered or []:
        bare = str(value or "").split("/")[0].strip().lower()
        if bare:
            users_now.append(bare)
    rooms_now = {}
    for room in muc_rooms or []:
        if not isinstance(room, dict):
            continue
        jid = str(room.get("jid") or "").split("/")[0].strip().lower()
        name = str(room.get("name") or "").strip()
        if not jid and name:
            jid = (name.lower() + "@" + MUC_SERVICE).lower()
        if jid:
            label = str(room.get("title") or name or jid).strip() or jid
            if label.lower() != jid.lower():
                label = "%s (%s)" % (label, jid)
            rooms_now[jid] = label

    with _event_watch_lock:
        previous_users = _event_watch_state.get("users")
        previous_rooms = _event_watch_state.get("rooms")
        # ejabberdctl failure returns an empty list; never treat that as
        # "all accounts were deleted" (that would mass-delete DNS records).
        if previous_users and not users_now:
            return
        _event_watch_state["users"] = set(users_now)
        _event_watch_state["rooms"] = set(rooms_now.keys())
    if previous_users is None or previous_rooms is None:
        # First snapshot after startup: backfill external DNS links once.
        _dns_sync_batch("member", [u.split("@")[0] for u in users_now
                                   if not u.split("@")[0].endswith("_bot")])
        _dns_sync_batch("channel", [j.split("@")[0] for j in rooms_now.keys()])
        try:
            _known_bots = set((bots_load() or {}).keys())
        except Exception:
            _known_bots = set()
        _dns_sync_batch("bot", [u.split("@")[0] for u in users_now
                                if u.split("@")[0].endswith("_bot")
                                or u.split("@")[0] == "botfather"
                                or u.split("@")[0] in _known_bots])
        return

    new_users = sorted(set(users_now) - previous_users)
    deleted_users = sorted(previous_users - set(users_now))
    new_bots = [u for u in new_users if u.split("@")[0].endswith("_bot")]
    new_people = [u for u in new_users if u not in new_bots]
    # Keep external DNS links in sync (independent of alert settings).
    if new_people:
        _dns_sync_batch("member", [u.split("@")[0] for u in new_people])
    _deleted_bots = [u for u in deleted_users if u.split("@")[0].endswith("_bot")
                     or u.split("@")[0] == "botfather"]
    if new_bots:
        _dns_sync_batch("bot", [u.split("@")[0] for u in new_bots])
    if _deleted_bots:
        _dns_sync_batch("bot", [u.split("@")[0] for u in _deleted_bots], delete=True)
    if deleted_users:
        _dns_sync_batch("member", [u.split("@")[0] for u in deleted_users], delete=True)
    _new_room_ids_early = sorted(set(rooms_now.keys()) - previous_rooms)
    _deleted_room_ids = sorted(previous_rooms - set(rooms_now.keys()))
    if _new_room_ids_early:
        _dns_sync_batch("channel", [j.split("@")[0] for j in _new_room_ids_early])
    if _deleted_room_ids:
        _dns_sync_batch("channel", [j.split("@")[0] for j in _deleted_room_ids], delete=True)
    if not alerts_enabled():
        return
    if new_people:
        links = []
        if len(new_people) == 1:
            links.append(("Открыть пользователя", _panel_link("users", {"user": new_people[0].split("@")[0]})))
        else:
            links.append(("Пользователи", _panel_link("users")))
        alert_event(
            "Регистрация", "Новый аккаунт",
            {"Аккаунты": _short_list(new_people), "Всего аккаунтов": len(users_now)},
            ok=True, label="Событие", cooldown=0, links=links,
            key="watch:users:%d:%s" % (len(new_people), ",".join(new_people[:3])),
        )
    if new_bots:
        alert_event(
            "Бот", "Создан новый бот",
            {"Боты": _short_list(new_bots), "Всего аккаунтов": len(users_now)},
            ok=True, label="Событие", cooldown=0,
            links=[("Боты", _panel_link("bots"))],
            key="watch:bots:%d:%s" % (len(new_bots), ",".join(new_bots[:3])),
        )

    new_room_ids = sorted(set(rooms_now.keys()) - previous_rooms)
    if new_room_ids:
        labels = [rooms_now[jid] for jid in new_room_ids]
        # One alert per room, with a one-hour guard against online/offline flapping.
        for jid in new_room_ids:
            room_name = jid.split("@")[0]
            alert_event(
                "Чат-комната", "Создана новая чат-комната",
                {"Название и адрес": rooms_now[jid], "Всего чат-комнат онлайн": len(rooms_now)},
                ok=True, label="Событие", cooldown=3600,
                links=[("Открыть чат-комнату", _panel_link("rooms", {"room": room_name}))],
                key="watch:room:" + jid,
            )

def check_alerts(status):
    if not alerts_enabled():
        return
    now = time.time()
    problems = {p.get("code") or p.get("title") or "unknown": p for p in (status.get("problems") or [])}
    to_send = []
    with _alert_lock:
        prev = _alert_state["problems"]
        # new problems
        for code, p in problems.items():
            if code not in prev:
                # Shared bucket for problem+recovery stops alert storms when a
                # metric oscillates around its threshold (for example CPU at
                # 95%): problem/recovery/problem no longer repeats every few
                # seconds just because the two transitions used separate keys.
                last_any = _alert_state["last_sent"].get("any:" + code, 0)
                if now - last_any >= ALERT_COOLDOWN:
                    _det = {"Код": code, "Severity": p.get("severity", "critical")}
                    to_send.append((_format_alert("Проблема", p.get("title") or code, _det, ok=False,
                                                 links=[("Дашборд", _panel_link("dashboard"))]),
                                    {"status": "Проблема", "title": p.get("title") or code,
                                     "label": "Сервис", "ok": False, "details": _det, "key": "any:" + code}))
                    _alert_state["last_sent"]["any:" + code] = now
        # recovered
        for code in list(prev.keys()):
            if code not in problems:
                last_any = _alert_state["last_sent"].get("any:" + code, 0)
                if now - last_any >= ALERT_COOLDOWN:
                    _det = {"Код": code}
                    to_send.append((_format_alert("Восстановлено", code, _det, ok=True,
                                                 links=[("Дашборд", _panel_link("dashboard"))]),
                                    {"status": "Восстановлено", "title": code,
                                     "label": "Сервис", "ok": True, "details": _det, "key": "any:" + code}))
                    _alert_state["last_sent"]["any:" + code] = now
        _alert_state["problems"] = problems
    for msg, meta in to_send:
        threading.Thread(target=_alert_send, args=(msg, meta), daemon=True).start()

def alert_failed_login_burst(ip, username):
    if not alerts_enabled():
        return
    now = time.time()
    with _alert_lock:
        # simple cooldown to avoid spam
        if now - _alert_state.get("last_fail_login", 0) < ALERT_COOLDOWN:
            return
        _alert_state["last_fail_login"] = now
    _det = {"IP": ip, "Пользователь": username, "Действие": "проверьте журнал"}
    msg = _format_alert("Безопасность", "Всплеск неудачных логинов", _det, ok=False)
    meta = {"status": "Безопасность", "title": "Всплеск неудачных логинов",
            "label": "Сервис", "ok": False, "details": _det, "key": "fail_login_burst"}
    threading.Thread(target=_alert_send, args=(msg, meta), daemon=True).start()


def alert_login_success(username, ip="", role="", totp=False):
    """Уведомление об успешном входе в панель."""
    if not alerts_enabled():
        return
    _det = {
        "Пользователь": username,
        "IP": ip or "—",
        "Роль": role or "—",
        "2FA": "да" if totp else "нет",
        "Время": time.strftime("%Y-%m-%d %H:%M:%S", time.localtime()),
    }
    msg = _format_alert("Безопасность", "Успешный вход в панель", _det, ok=True, label="Вход")
    meta = {"status": "Безопасность", "title": "Успешный вход в панель",
            "label": "Вход", "ok": True, "details": _det,
            "key": "login_ok:" + str(username) + ":" + str(ip)}
    threading.Thread(target=_alert_send, args=(msg, meta), daemon=True).start()


def alert_login_failed(username, ip="", reason="invalid_credentials"):
    """Уведомление о неудачной попытке входа в панель."""
    if not alerts_enabled():
        return
    reason_map = {
        "invalid_credentials": "неверный логин или пароль",
        "invalid_totp": "неверный код 2FA",
        "totp_expired": "истёк токен 2FA",
        "rate_limited": "превышен лимит попыток",
        "admin_password_not_set": "пароль администратора не задан",
    }
    _det = {
        "Пользователь": username or "—",
        "IP": ip or "—",
        "Причина": reason_map.get(reason, reason),
        "Время": time.strftime("%Y-%m-%d %H:%M:%S", time.localtime()),
    }
    msg = _format_alert("Безопасность", "Неудачная попытка входа в панель", _det, ok=False, label="Вход")
    guard_key = "login_fail:" + str(username) + ":" + str(ip) + ":" + str(reason)
    now = time.time()
    with _alert_lock:
        if now - _alert_state["last_sent"].get("event:" + guard_key, 0) < 300:
            return
        _alert_state["last_sent"]["event:" + guard_key] = now
    meta = {"status": "Безопасность", "title": "Неудачная попытка входа в панель",
            "label": "Вход", "ok": False, "details": _det,
            "key": guard_key}
    threading.Thread(target=_alert_send, args=(msg, meta), daemon=True).start()
