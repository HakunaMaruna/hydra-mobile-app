#!/usr/bin/env python3
"""Hydra ejabberd admin dashboard API. Run on server; admin-only.

P2: ядро вынесено в hg_panel/core.py, feature-блоки — в hg_panel/*.
Этот файл импортирует их обратно и держит Handler + __main__."""

import sys as _sys, os as _os
_opt = '/opt/haligali-server-admin'
# Prefer /opt/haligali-server-admin over script dir (avoids stale /usr/local/bin/hg_panel shadowing).
if _opt in _sys.path:
    _sys.path.remove(_opt)
_sys.path.insert(0, _opt)


from hg_panel.core import *  # noqa: F401,F403
from hg_panel.core import BACKUP_DIR  # noqa: F401
# Явный импорт секретных helper'ов: они не входят в список имён `import *`
# выше, а без них _me_user_bare()/смена пароля молча падали с NameError.
from hg_panel.core import ej_secret, ej_secret_result  # noqa: F401

# stdlib для блоков, ещё оставшихся в этом файле (core их уже импортировал,
# но import * модули не переносит)
import hashlib
import io
import json
import secrets
import os
import re
import sqlite3
import threading
import time
import urllib.parse
import urllib.request
import urllib.error
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

# --- ejabberd backups (P2: hg_panel/backups.py) ---
from hg_panel.backups import create_ejabberd_backup, prune_ejabberd_backups  # noqa: F401

# ---------------- Metrics history (P2: hg_panel/metrics.py) ----------------
from hg_panel.metrics import (  # noqa: F401
    METRICS_DB, METRICS_INTERVAL, METRICS_RETENTION_DAYS, METRICS_RANGES,
    _METRICS_COLUMNS, _metrics_lock, _metrics_ready, _metrics_writes, _last_metrics_ts,
    metrics_init, metrics_prune, record_metrics, _downsample, history,
)

from hg_panel.kpi import ingest_client_metrics, kpi_summary, kpi_init  # noqa: F401
from hg_panel import bridge as bridge_api  # noqa: F401
from hg_panel import push as push_api  # noqa: F401
FCM_INTERNAL_TOKEN_FILE = "/etc/haligali/fcm-internal.token"


# ---------------- Health / status checks (P2: hg_panel/health.py) ----------------
from hg_panel.health import (  # noqa: F401
    PUBLIC_DOMAIN, TLS_CERT, DB_HOST, DB_PORT, _tls_cache,
    _read_cert_expiry, tls_health, db_health, status_snapshot,
)

# ---------------- Alerts (P2: hg_panel/alerts.py) ----------------
from hg_panel.alerts import (  # noqa: F401
    ALERT_BOT_API, ALERT_BOT_NAME, ALERT_BOT_TOKEN, ALERT_CHAT_ID,
    ALERT_CHAT_IDS_RAW, ALERT_COOLDOWN, ALERT_HISTORY_KEEP, ALERT_TELEGRAM_CHAT_ID,
    ALERT_TELEGRAM_TOKEN, ALERT_WEBHOOK_URL, PANEL_URL, REPORTS_FILE,
    REPORTS_LOCK, REPORT_STATUS_FILE, _PANEL_ALERT_TITLES, _alert_bot_token,
    _alert_delivery_summary, _alert_history_init, _alert_history_lock, _alert_history_ready,
    _alert_history_record, _alert_lock, _alert_recipients, _alert_send,
    _alert_state, _deliver_alert, _dns_sync_batch, _dns_sync_note,
    _dns_sync_state, _dns_sync_state_lock, _event_watch_lock, _event_watch_state,
    _format_alert, _panel_link, _plain_alert_text, _reports_new_count,
    _short_list, alert_event, alert_failed_login_burst, alert_login_failed,
    alert_login_success, alert_panel_action,
    alerts_enabled, alerts_history, alerts_status, check_alerts,
    dns_watcher_resync, dns_watcher_status, send_alert_now, watch_snapshot_events,
)

# ---------------- Reports (P2: hg_panel/reports.py) ----------------
from hg_panel.reports import (  # noqa: F401
    _REPORT_REASON_LABELS, _load_reports_raw, _load_report_status_overrides,
    _save_report_status_overrides, _clean_report, reports_snapshot,
    set_report_status, watch_reports_events,
)

# ---------------- Tickets (P2: hg_panel/tickets.py) ----------------
from hg_panel.tickets import (  # noqa: F401
    tickets_list, ticket_create, ticket_answer, ticket_get, ticket_delete, tickets_count,
)

# ---------------- Files (panel file manager) ----------------
try:
    from hg_panel.site_traffic import site_traffic_snapshot  # noqa: F401
except Exception:
    def site_traffic_snapshot(rk):  # type: ignore
        return {"ok": False, "error": "not_available"}
from hg_panel.files import (  # noqa: F401
    list_files, save_upload, delete_file, ensure_uploads_dir,
    MAX_UPLOAD_SIZE, ALLOWED_EXT,
)

# ---------------- Background cache warmer (P2: hg_panel/warmer.py) ----------------
from hg_panel.warmer import (  # noqa: F401
    WARM_ENABLED, WARM_INTERVAL, WARM_TARGETS, _warm_state,
    _warm_once, _warm_loop, warm_status,
)

from hg_panel.audit import (  # noqa: F401,E402  (P2: вынесено в hg_panel/audit.py)
    AUDIT_DB, AUDIT_RETENTION_DAYS, BACKUP_DIR,
    _audit_lock, _audit_ready, _audit_writes,
    audit_init, audit_prune, audit_write, audit_query,
)

# ---------------- PowerDNS (P2: hg_panel/powerdns.py) ----------------
from hg_panel.powerdns import (  # noqa: F401
    DNS_EXTERNAL_IP, DNS_EXTERNAL_ZONES, DNS_HISTORY_DIR, DNS_SKIP_LABELS,
    PDNS_RRTYPES, POWERDNS_API_KEY, POWERDNS_API_KEY_FILE, POWERDNS_API_URL,
    _DNS_LABEL_RE, _DNS_SNAP_RE, _PDNS_ZONE_RE, _caddy_ask_ok,
    _dns_history_dir, _dns_label_ok, _pdns_fqdn, _pdns_key,
    _pdns_rrset_from_body, _pdns_zone_id, _rrset_contents, _rrset_key,
    announce_motd, dns_history_diff, dns_history_list, dns_history_load,
    dns_history_rollback, dns_history_snapshot, pdns_health, pdns_patch_rrsets,
    pdns_request, pdns_status, pdns_zone, pdns_zones,
    rooms_maintenance,
)

# ---------------- Public API (P2: hg_panel/public_api.py) ----------------
from hg_panel.public_api import (  # noqa: F401
    CAPTCHA_ALPHABET, ROLES_FILE, STICKERS_DIR, _RESERVED_USERNAMES,
    _STICKER_ID_RE, _USERNAME_RE, _captcha_lock, _captcha_png,
    _captcha_store, _pub_rate, _pub_rate_lock, _public_bot_entry,
    _rate_hit, _sticker_load, _sticker_lock, _sticker_path,
    REGISTRATION_INVITE_REQUIRED, _REGISTRATION_INVITE_FILE,
    _REGISTRATION_INVITE_TOKENS_ENV, _invite_ok, _registration_invite_tokens,
    _sticker_save, bot_favorite_set, bot_favorites, make_captcha, my_bots,
    public_bot_avatar, public_bots,
    _assign_default_avatar,
    public_roles, public_rooms, public_sticker_install, public_sticker_list,
    public_sticker_publish, public_user_stickers_list, public_user_sticker_install,
    public_user_sticker_uninstall, public_user_stickers_recent, public_user_stickers_recent_add,
    public_user_stickers_favorites, public_user_stickers_favorite_toggle,
    public_user_stickers_reorder, public_users, register_public, room_tags_set,
    verify_captcha,
)

from hg_panel.miniapps import (  # noqa: F401
    MINIAPP_SECRET, miniapp_rating_set, miniapp_review_add,
    miniapp_ratings_get, verify_init_data,
)

from hg_panel.catalog import (  # noqa: F401
    catalog_add_comment, catalog_admin_reports, catalog_categories, catalog_get, catalog_get_comments,
    catalog_widget_get,
    catalog_install, catalog_list, catalog_rating, catalog_report,
    catalog_uninstall, catalog_valid_user,
    catalog_room_apps, catalog_room_app_add, catalog_room_app_remove,
    catalog_room_item_type,
)

# P1: конвейер публикации/модерации мини-приложений. Импортируем модуль целиком
# (а не отдельные имена), чтобы хендлеры звали submissions.<fn> и тесты могли
# подменять функции на уровне модуля (patch hg_panel.submissions.<fn>).
from hg_panel import submissions  # noqa: F401

# P3: BotFather mini app — создание ботов/токены/публикация приложений и
# подпись initData. Модуль целиком, чтобы тесты патчили hg_panel.botfather_api.
from hg_panel import botfather_api  # noqa: F401
from hg_panel import bot_moderation  # noqa: F401
from hg_panel import pins as pins_api  # noqa: F401
from hg_panel import folders as folders_api  # noqa: F401
from hg_panel import account_security  # noqa: F401
from hg_panel import mail_admin  # noqa: F401

from hg_panel.spaces import (  # noqa: F401
    approve_join_request, ban_member, create_invite, get_space_for_link,
    get_space_photo, get_space_photo_for_member, join_space,
    leave_space, list_public_catalog, list_spaces_for, reject_join_request,
    remove_member, remove_space, revoke_invite, rotate_invite,
    set_space_photo, transfer_ownership, unban_member,
    update_member_role, upsert_space,
)

# ---------------- Admin auth (P2: hg_panel/auth.py) ----------------
from hg_panel.auth import (  # noqa: F401
    ADMIN_ACCOUNTS_FILE, ADMIN_PASSWORD, ADMIN_PASSWORD_FILE, ADMIN_USERNAME,
    COOKIE_NAME, LOGIN_RATE_LIMIT, LOGIN_RATE_WINDOW, REQUIRE_SECURE_COOKIE,
    SERVE_STATIC, SESSION_TTL, STATIC_ROOT, _ADMIN_NAME_RE,
    _ROLES, _admin_account, _auth_lock, _check_admin_pw,
    _cookie_token, _drop_session, _hash_admin_pw, _load_admin_accounts,
    _load_admin_password, _login_attempts, _new_session, _pending_logins,
    _pw_match, _rate_limited, _record_attempt, _record_audit,
    _save_admin_accounts, _session, _sessions, _totp_code_for,
    _totp_verify, _user_match,
)

_ME_AUTH_FAILS = {}

# --- Server invite tokens (mod_hg_invites, roadmap V2 phase 2) ---
# ejabberdctl hg-invite-* commands. Tokens are bearer secrets: they are
# returned to the caller exactly once (create) and never written to audit.
_INVITE_TOKEN_RE = re.compile(r"^[0-9a-f]{32}$")
_INVITE_HASH_RE = re.compile(r"^[0-9a-f]{64}$")

def _invite_kv_rows(text):
    """Parse 'k=v k=v' ejabberdctl output lines into dicts."""
    rows = []
    for ln in lines(text or ""):
        row = {}
        for tok in ln.split():
            if "=" in tok:
                k, v = tok.split("=", 1)
                row[k.strip()] = v.strip()
        if row:
            rows.append(row)
    return rows

def _ej_call(args, timeout=10):
    """Run an ejabberdctl command; (stdout, '') on success, (None, err) on failure."""
    out, err, code = ej_result([str(a) for a in args], timeout=timeout)
    joined = ((out or "") + "\n" + (err or "")).strip()
    low = joined.lower()
    if code != 0 or "unhandled exception" in low or low.startswith("error"):
        return None, joined[:300]
    return out or "", ""

def _invite_room_full(room):
    return "%s@%s" % (room, MUC_SERVICE)

def _invite_bare(value):
    """Validate 'user' or 'user@domain'; return bare string or ''."""
    v = (value or "").strip().lower()
    if "@" in v:
        user, host = v.split("@", 1)
    else:
        user, host = v, DOMAIN
    if not valid_localpart(user) or not valid_host(host):
        return ""
    return user + "@" + host

def _invite_token_ok(token):
    t = (token or "").strip().lower()
    return t if (_INVITE_TOKEN_RE.match(t) or _INVITE_HASH_RE.match(t)) else ""


_ROOM_APP_LOCAL_RE = re.compile(r"^[a-z0-9._-]{1,64}$")


def _normalize_room_app_jid(raw):
    """Return canonical room@MUC JID or '' for an invalid/foreign room."""
    v = urllib.parse.unquote(str(raw or "")).strip().lower()
    if not v:
        return ""
    if "@" not in v:
        v = v + "@" + MUC_SERVICE.lower()
    local, _, host = v.partition("@")
    if host != MUC_SERVICE.lower() or not _ROOM_APP_LOCAL_RE.match(local):
        return ""
    return local + "@" + MUC_SERVICE.lower()


def _room_app_role(me, room):
    """Resolve the caller's affiliation in a MUC room via ejabberdctl.

    Fail closed: an ejabberd error or an unknown line format returns '' so
    nobody is treated as a manager without positive evidence.
    """
    if not me or not room:
        return ""
    local = room.split("@", 1)[0]
    try:
        out = ej(["get_room_affiliations", local, MUC_SERVICE])
    except Exception:
        return ""
    roles = ("owner", "admin", "member", "outcast", "none")
    for ln in lines(out or ""):
        toks = ln.lower().replace(":", " ").split()
        if me.lower() not in toks:
            continue
        for tok in toks:
            if tok in roles:
                return tok
    return ""


def _catalog_item_title(item_id):
    """Название элемента каталога для уведомлений (best-effort, любой статус)."""
    try:
        from hg_panel import catalog as _cat
        with _cat._CATALOG_LOCK:
            items = _cat._load_items_locked()
            it = (items or {}).get(str(item_id or ""))
            return str((it or {}).get("title") or "")
    except Exception:
        return ""

def _catalog_mod_notify(owner, action, item_id="", item_title="", note=""):
    """P4.1: уведомление владельцу о решении модерации (best-effort).

    Канал: Bot API gateway (ADMIN_ALERT_BOT_API) от имени бота, токен которого
    настроен для панели (ADMIN_ALERT_BOT_TOKEN / ADMIN_ALERT_BOT_NAME).
    Ничего не делает, если уведомления выключены или бот не настроен.
    Никогда не бросает исключение и не влияет на исход модерации.
    """
    try:
        enabled = os.environ.get("CATALOG_MOD_NOTIFY", "1").strip().lower()
        if enabled in ("0", "false", "no", "off"):
            return False
        owner = str(owner or "").strip()
        if not owner:
            return False
        # lazy import: alerts уже загружен, но берём модуль для актуальных значений.
        from hg_panel import alerts as _alerts
        token = _alerts._alert_bot_token()
        api = (_alerts.ALERT_BOT_API or "http://172.17.0.1:8789").strip().rstrip("/")
        if not token or not api:
            return False
        title = str(item_title or item_id or "приложение").strip()
        note = str(note or "").strip()
        if action == "approved":
            text = "✅ Ваше приложение «" + title + "» одобрено и опубликовано в каталоге."
        elif action == "rejected":
            text = "❌ Ваше приложение «" + title + "» отклонено модератором."
            if note:
                text += "\nПричина: " + note
            text += "\n\nВы можете исправить описание и отправить заявку повторно."
        elif action == "appeal_accepted":
            text = "✅ Ваша апелляция по «" + title + "» принята. Заявка возвращена на модерацию."
            if note:
                text += "\nКомментарий: " + note
        elif action == "appeal_declined":
            text = "❌ Ваша апелляция по «" + title + "» отклонена."
            if note:
                text += "\nКомментарий: " + note
        elif action == "hidden":
            text = "⚠️ Ваше приложение «" + title + "» скрыто модератором."
            if note:
                text += "\nПричина: " + note
        elif action == "bot_approved":
            text = "✅ Ваш бот @" + title + " одобрен модератором. Теперь его можно опубликовать в каталоге."
            if note:
                text += "\nКомментарий: " + note
        elif action == "bot_rejected":
            text = "❌ Ваш бот @" + title + " отклонён модератором."
            if note:
                text += "\nПричина: " + note
        else:
            return False
        payload = json.dumps({"chat_id": owner, "text": text}, ensure_ascii=False).encode("utf-8")
        req = urllib.request.Request(
            api + "/v1/bot/sendMessage",
            data=payload,
            headers={"Content-Type": "application/json",
                     "Authorization": "Bearer " + token},
            method="POST",
        )
        with urllib.request.urlopen(req, timeout=5) as resp:
            resp.read(256)
        return True
    except Exception as e:
        try:
            print(json.dumps({"time": int(time.time() * 1000), "catalog_notify_error": str(e)[:200]}, ensure_ascii=False), flush=True)
        except Exception:
            pass
        return False


_LINK_SECTIONS = frozenset((
    "c", "join", "chat", "u", "b", "s", "my_space", "sticker", "app", "emoji",
    "share",
))
_LINK_ROOT_RESERVED = frozenset((
    "api", "bots", "docs", "miniapps", "updates", "share", "link.html",
    "privacy.html", "support.html", "index.html", "styles.css", "favicon.ico",
    "robots.txt", "c", "join", "chat", "u", "b", "my_space", "s", "app",
    "sticker", "emoji",
))
_LINK_ROOT_RE = re.compile(r"^/[a-z0-9][a-z0-9._-]{1,63}$")


def _find_link_html():
    """Найти landing/link.html в репозитории или на проде (/opt/haligali-server-admin)."""
    here = os.path.dirname(os.path.abspath(__file__))
    candidates = [
        os.path.join(here, "landing", "link.html"),
        os.path.join(os.path.dirname(here), "landing", "link.html"),
        "/opt/haligali-server-admin/landing/link.html",
    ]
    for c in candidates:
        if os.path.isfile(c):
            return c
    return ""


def _is_link_page(path):
    """True for landing link routes served by landing/link.html."""
    path = str(path or "").strip()
    if path in ("/share", "share"):
        return True
    parts = [x for x in path.split("/") if x]
    if len(parts) == 2 and parts[0].lower() in _LINK_SECTIONS:
        return True
    if len(parts) == 1 and _LINK_ROOT_RE.match("/" + parts[0]):
        return parts[0].lower() not in _LINK_ROOT_RESERVED
    return False


def _canonical_link_redirect(path):
    """Короткий канонический путь для legacy-ссылок /c|/b|/chat|/u|/app.

    Каналы/группы получают суффикс по фактическому типу комнаты из
    кэшированного списка ejabberd (moderated → _channel, иначе _group).
    """
    parts = [x for x in str(path or "").strip().split("/") if x]
    if len(parts) != 2:
        return ""
    section = parts[0].lower()
    try:
        name = urllib.parse.unquote(parts[1]).strip().lstrip("@")
    except Exception:
        return ""
    if not name:
        return ""
    safe = urllib.parse.quote(name, safe="")
    if section == "c":
        suffix = "_channel"
        try:
            for r in (rooms_cached() or []):
                if r.get("name") == name:
                    suffix = "_channel" if r.get("moderated") else "_group"
                    break
        except Exception:
            pass
        return "/" + safe + suffix
    if section == "b":
        return "/" + safe if name.lower().endswith("_bot") else "/" + safe + "_bot"
    if section in ("chat", "u", "app"):
        return "/" + safe
    return ""


def _miniapp_error_code(code):
    """HTTP-статус для кода ошибки конвейера модерации (hg_panel.submissions).

    Единый контракт код→HTTP для owner- и admin-роутов, чтобы не дублировать
    маппинг в каждом хендлере. Неизвестные и валидационные коды (bad_*, empty,
    note_required, …) — 400.
    """
    if str(code or "").startswith("url_http_"):
        return 502
    if str(code or "").startswith("missing_fields"):
        return 400
    return {
        "not_found": 404,
        "forbidden": 403,
        "exists": 409,
        "bad_status": 409,
        "too_many": 429,
        # P3 (BotFather mini app)
        "bot_exists": 409,
        "no_token": 409,
        "reserved": 400,
        "bad_bot_name": 400,
        "quota_exceeded": 429,
        "register_failed": 502,
        "url_unreachable": 502,
        "url_private": 400,
        "url_redirect": 502,
        "url_too_many_redirects": 502,
        "miniapp_forbidden": 403,
        # Управление мини-приложениями/фото из панели BotFather
        "bad_photo_format": 400,
        "photo_too_large": 413,
        "photo_save_failed": 502,
        # Модерация ботов BotFather
        "moderation_pending": 403,
        "moderation_rejected": 403,
    }.get(str(code or ""), 400)


class Handler(BaseHTTPRequestHandler):
    timeout = 60  # drop connections that stall (slowloris)
    def log_message(self, fmt, *args): pass
    def send_json(self, obj, status=200):
        body = json.dumps(obj, ensure_ascii=False).encode()
        self.send_response(status); self.send_header("Content-Type","application/json; charset=utf-8")
        self.send_header("Cache-Control","no-store"); self.send_header("Content-Length",str(len(body))); self.end_headers(); self.wfile.write(body)

    def send_image(self, raw, mime, cache_control="private, max-age=3600"):
        self.send_response(200)
        self.send_header("Content-Type", mime)
        self.send_header("Cache-Control", cache_control)
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    def _csv_safe(self, v):
        s = str(v if v is not None else "")
        return "'" + s if s[:1] in ("=", "+", "-", "@", "\t", "\r") else s

    def send_csv_rows(self, filename, headers, rows):
        import csv, io
        buf = io.StringIO()
        buf.write("\ufeff")
        w = csv.writer(buf)
        w.writerow(headers)
        for r in rows:
            w.writerow([self._csv_safe(r.get(h, "")) for h in headers])
        body = buf.getvalue().encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "text/csv; charset=utf-8")
        self.send_header("Content-Disposition", 'attachment; filename="%s"' % filename)
        self.send_header("Cache-Control", "no-store")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers(); self.wfile.write(body)

    def send_csv(self, filename, rows):
        headers = ["id", "ts", "time", "action", "target", "user", "ip", "result", "details"]
        out = []
        for r in rows:
            ts = int(r.get("ts") or 0)
            out.append({
                "id": r.get("id", ""), "ts": ts,
                "time": time.strftime("%Y-%m-%d %H:%M:%S", time.localtime(ts / 1000)) if ts else "",
                "action": r.get("action", ""), "target": r.get("target", ""), "user": r.get("user", ""),
                "ip": r.get("ip", ""), "result": r.get("result", ""), "details": r.get("details", ""),
            })
        self.send_csv_rows(filename, headers, out)

    def send_prometheus(self):
        snap = cached("snapshot", 10, snapshot)
        st = cached("status", 30, status_snapshot, allow_stale=False)
        lines = []
        def add(name, value, help_text=None, typ="gauge", labels=None):
            if help_text:
                lines.append("# HELP %s %s" % (name, help_text))
                lines.append("# TYPE %s %s" % (name, typ))
            if labels:
                lab = ",".join('%s="%s"' % (k, str(v).replace('\\','\\\\').replace('"','\\"')) for k,v in labels.items())
                lines.append("%s{%s} %s" % (name, lab, value))
            else:
                lines.append("%s %s" % (name, value))
        # health
        add("ejabberd_admin_up", 1 if st.get("ok") else 0, "Admin/API health status (1=ok)", "gauge")
        comps = st.get("components") or {}
        for k,v in comps.items():
            if isinstance(v, dict) and "ok" in v:
                val = 1 if v.get("ok") else 0
                add("ejabberd_component_ok", val, "Component health (1=ok)", "gauge", {"component": k})
        # users/sessions/rooms
        cards = snap.get("cards") or {}
        add("ejabberd_users_registered", int(cards.get("users") or 0), "Registered users", "gauge")
        add("ejabberd_sessions_online", int(cards.get("online") or 0), "Online sessions", "gauge")
        add("ejabberd_muc_rooms_online", int(cards.get("muc") or 0), "Online MUC rooms", "gauge")
        xmpp = snap.get("xmpp") or {}
        add("ejabberd_mam_messages", int(xmpp.get("mamCount") or 0), "MAM messages total count (sum)", "gauge")
        add("ejabberd_offline_messages", int(xmpp.get("offline") or 0), "Offline messages queued", "gauge")
        add("ejabberd_muc_occupants", int(xmpp.get("mucOccupants") or 0), "MUC occupants total", "gauge")
        # system
        sysm = snap.get("system") or {}
        cpu = (sysm.get("cpu") or {}).get("percent")
        if cpu is not None: add("ejabberd_host_cpu_percent", cpu, "Host CPU percent", "gauge")
        mem = sysm.get("memory") or {}
        if mem.get("percent") is not None: add("ejabberd_host_memory_percent", mem.get("percent"), "Host memory percent", "gauge")
        if mem.get("used") is not None: add("ejabberd_host_memory_used_bytes", int(mem.get("used") or 0), "Host memory used bytes", "gauge")
        disk = sysm.get("disk") or {}
        if disk.get("percent") is not None: add("ejabberd_host_disk_percent", disk.get("percent"), "Host disk percent", "gauge")
        if disk.get("used") is not None: add("ejabberd_host_disk_used_bytes", int(disk.get("used") or 0), "Host disk used bytes", "gauge")
        if sysm.get("uptimeSeconds") is not None: add("ejabberd_host_uptime_seconds", int(sysm.get("uptimeSeconds") or 0), "Host uptime seconds", "gauge")
        net = sysm.get("net") or {}
        if net.get("rxBps") is not None: add("ejabberd_host_net_rx_bps", float(net.get("rxBps") or 0), "Host network RX bytes/sec", "gauge")
        if net.get("txBps") is not None: add("ejabberd_host_net_tx_bps", float(net.get("txBps") or 0), "Host network TX bytes/sec", "gauge")
        if net.get("rxBytes") is not None: add("ejabberd_host_net_rx_bytes_total", int(net.get("rxBytes") or 0), "Host network RX bytes total", "counter")
        if net.get("txBytes") is not None: add("ejabberd_host_net_tx_bytes_total", int(net.get("txBytes") or 0), "Host network TX bytes total", "counter")
        bkp = snap.get("backups") or {}
        if bkp.get("count") is not None: add("ejabberd_backups_count", int(bkp.get("count") or 0), "Backup files count", "gauge")
        if bkp.get("totalSize") is not None: add("ejabberd_backups_total_bytes", int(bkp.get("totalSize") or 0), "Backup files total size bytes", "gauge")
        if bkp.get("lastAgeSec") is not None: add("ejabberd_backup_last_age_seconds", int(bkp.get("lastAgeSec") or 0), "Seconds since last backup", "gauge")
        # cert
        tls = comps.get("tls") or {}
        if tls.get("daysLeft") is not None:
            add("ejabberd_tls_cert_days_left", int(tls.get("daysLeft") or 0), "TLS certificate days left", "gauge")
        body = ("\n".join(lines) + "\n").encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "text/plain; version=0.0.4; charset=utf-8")
        self.send_header("Cache-Control", "no-store")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers(); self.wfile.write(body)

    def client_ip(self):
        # X-Forwarded-For may be spoofed by the client. The rightmost entry is
        # the one added by the closest proxy (Caddy), so it is the trustworthy one.
        xff = (self.headers.get("X-Forwarded-For") or "").strip()
        if xff:
            entries = [x.strip() for x in xff.split(",") if x.strip()]
            if entries:
                return entries[-1]
        return self.client_address[0] if self.client_address else ""
    def _auth_session(self):
        token = _cookie_token(self.headers.get("Cookie"), COOKIE_NAME)
        return token, _session(token)

    def _internal_fcm_auth(self):
        """Loopback / docker-bridge only + shared token from root-only file."""
        if self.headers.get("X-Forwarded-For"):
            return False
        ip = self.client_address[0] if self.client_address else ""
        if ip not in ("127.0.0.1", "::1", "213.171.30.186") and not ip.startswith("172.17."):
            return False
        try:
            with open(FCM_INTERNAL_TOKEN_FILE, "r", encoding="utf-8") as f:
                expected = f.read().strip()
        except Exception:
            return False
        got = str(self.headers.get("X-HG-Internal-Token") or "").strip()
        return bool(expected) and got == expected

    def _reject_unauthorized(self):
        self.send_json({"error": "unauthorized"}, 401)

    def _me_user_bare(self):
        """Verify HTTP Basic credentials against the account store via
        ejabberdctl check_password. Returns the bare address or ''. Failures
        are throttled per user+ip; passwords are never logged."""
        import base64 as _b64
        import subprocess as _sp
        auth = self.headers.get("Authorization") or ""
        if not auth.startswith("Basic "):
            return ""
        try:
            raw = _b64.b64decode(auth[6:].strip()).decode("utf-8", "replace")
            user, _, pw = raw.partition(":")
        except Exception:
            return ""
        user = user.strip().lower().split("@")[0]
        if not user or not pw:
            return ""
        # The name goes to ejabberdctl as an argument: reject anything that
        # is not a plausible localpart, and never a leading '-' (option-like).
        if not valid_localpart(user) or user.startswith("-"):
            return ""
        key = user + "|" + self.client_ip()
        now = time.time()
        fails = [t for t in (_ME_AUTH_FAILS.get(key) or []) if now - t < 300]
        if len(fails) >= 5:
            _ME_AUTH_FAILS[key] = fails
            return ""
        try:
            # Secret is passed via stdin (not host argv). See ej_secret_result().
            _out, _err, code = ej_secret_result(["check_password", user, DOMAIN], pw, timeout=10)
            ok = code == 0
        except Exception:
            ok = False
        if not ok:
            fails.append(now)
            _ME_AUTH_FAILS[key] = fails[-10:]
            return ""
        _ME_AUTH_FAILS.pop(key, None)
        return user + "@" + DOMAIN

    def _check_auth(self, method, path):
        """Return True if request is allowed. Handles /api/login, /api/session, /api/health publicly."""
        if not path.startswith("/api/"):
            # Static files are served by Caddy, not this API. Never let an
            # unauthenticated POST on an unknown path pass the gate and reach
            # the unconditional cache invalidation at the end of do_POST.
            return method == "GET"
        public = {"/api/health", "/api/login", "/api/session", "/api/caddy/ask", "/api/auth/captcha"}
        if path in public and method == "GET":
            return True
        if method == "GET" and path.startswith("/api/public/"):
            return True
        if path in ("/api/login", "/api/login/totp") and method == "POST":
            return True
        if path == "/api/auth/register" and method == "POST":
            return True
        # App account security: public password reset / login 2FA step and
        # per-account security endpoints (Basic auth checked inside handlers).
        if path in ("/api/auth/login/check", "/api/auth/login/verify",
                    "/api/auth/password/forgot", "/api/auth/password/reset") and method == "POST":
            return True
        if path in ("/api/me/security", "/api/me/security/app-password",
                    "/api/me/security/email-receive") and method == "GET":
            return True
        if path.startswith("/api/me/security/") and method == "POST":
            return True
        if method == "POST" and (path == "/api/public/stickers"
                                 or re.fullmatch(r"/api/public/stickers/[a-z0-9]{6,32}/install", path)
                                 or re.fullmatch(r"/api/public/users/[a-z0-9@._-]{3,64}/stickers/[a-z0-9]{6,32}/(install|uninstall)", path)
                                 or re.fullmatch(r"/api/public/users/[a-z0-9@._-]{3,64}/stickers/recent", path)
                                 or re.fullmatch(r"/api/public/users/[a-z0-9@._-]{3,64}/stickers/favorites/toggle", path)
                                 or re.fullmatch(r"/api/public/users/[a-z0-9@._-]{3,64}/stickers/reorder", path)):
            return True
        if method == "POST" and (path == "/api/public/miniapps/verify"
                                 or re.fullmatch(r"/api/public/miniapps/[a-z0-9_]+/rating", path)
                                 or re.fullmatch(r"/api/public/miniapps/[a-z0-9_]+/review", path)):
            return True
        # --- Catalog v1 (P0): read-only GET public, write endpoints take
        # user_id from the request body/query and validate inside the module.
        if method == "GET" and path in ("/api/v1/catalog", "/api/v1/catalog/categories"):
            return True
        if method == "GET" and re.fullmatch(r"/api/v1/catalog/[a-z0-9_]+(/comments)?", path):
            return True
        # Виджеты — отдельная сущность и отдельный публичный API /api/v1/widgets.
        # Запись самопроверяется (_miniapp_uid), как /api/v1/miniapps.
        if method == "GET" and path in ("/api/v1/widgets", "/api/v1/widgets/mine"):
            return True
        if method == "GET" and re.fullmatch(r"/api/v1/widgets/[a-z0-9_]+(/comments|/status)?", path):
            return True
        if method in ("POST", "DELETE") and re.fullmatch(
                r"/api/v1/widgets(?:/[a-z0-9_]+(?:/(submit|withdraw|appeal))?)?", path):
            return True
        if method in ("POST", "DELETE") and re.fullmatch(r"/api/v1/catalog/[a-z0-9_]+/(install|rating|comments|report)", path):
            return True
        # Room apps: public read, self-authenticated write (Basic XMPP + room role).
        if method in ("GET", "POST") and path == "/api/v1/rooms/apps":
            return True
        # --- Catalog v1 miniapps (P1): owner-scoped endpoints authenticate
        # inside the handlers (Basic XMPP creds or signed initData), so no admin
        # session/CSRF is required. Admin moderation lives under
        # /api/v1/catalog/admin/* and is intentionally NOT allowlisted.
        if path == "/api/v1/miniapps/mine" and method == "GET":
            return True
        if method == "GET" and re.fullmatch(r"/api/v1/miniapps/[a-z0-9_]+/status", path):
            return True
        if method == "POST" and (path == "/api/v1/miniapps"
                                 or re.fullmatch(r"/api/v1/miniapps/[a-z0-9_]+", path)
                                 or re.fullmatch(r"/api/v1/miniapps/[a-z0-9_]+/(submit|withdraw|appeal|delete)", path)):
            return True
        if method == "DELETE" and re.fullmatch(r"/api/v1/miniapps/[a-z0-9_]+", path):
            return True
        # --- BotFather mini app (P3): owner-scoped. Аутентификация внутри
        # хендлеров (Basic XMPP либо подписанный initData) — админ-сессия и
        # CSRF не нужны, как у остальных miniapps-путей.
        if path == "/api/v1/miniapps/initdata" and method == "POST":
            return True
        if path in ("/api/v1/botfather/bots", "/api/v1/botfather/apps",
                    "/api/v1/botfather/widgets", "/api/v1/botfather/miniapps") and method in ("GET", "POST"):
            return True
        if method == "GET" and re.fullmatch(r"/api/v1/botfather/bots/[a-z0-9_]+(/token|/photo)?", path):
            return True
        if method == "GET" and re.fullmatch(r"/api/v1/botfather/miniapps/[a-z0-9_]+/photo", path):
            return True
        if method == "POST" and (re.fullmatch(r"/api/v1/botfather/bots/[a-z0-9_]+/token", path)
                                 or re.fullmatch(r"/api/v1/botfather/bots/[a-z0-9_]+/update", path)
                                 or re.fullmatch(r"/api/v1/botfather/bots/[a-z0-9_]+/delete", path)
                                 or re.fullmatch(r"/api/v1/botfather/bots/[a-z0-9_]+/photo", path)
                                 or re.fullmatch(r"/api/v1/botfather/miniapps/[a-z0-9_]+/(update|privacy|photo)", path)):
            return True
        # Per-account space endpoints authenticate inside the handlers with
        # the caller's own account credentials (Basic), not an admin session.
        if path in ("/api/me/spaces", "/api/me/spaces/photo") and method in ("GET", "POST"):
            return True
        if path.startswith("/api/me/spaces/") and method in ("POST", "DELETE"):
            return True
        # Same for the app's per-account bot list, favorites and room tags:
        # they are authenticated with the caller's own credentials inside
        # the handlers, so an admin session must not be required.
        if path.startswith("/api/me/bridge") and method in ("GET", "POST"):
            return True
        if path == "/api/me/bots" and method == "GET":
            return True
        if path == "/api/me/bots/favorites" and method in ("GET", "POST"):
            return True
        if path == "/api/me/pins" and method in ("GET", "POST"):
            return True
        if path == "/api/me/folders" and method in ("GET", "POST"):
            return True
        if path == "/api/me/rooms/tags" and method == "POST":
            return True
        if path in ("/api/me/push/unified", "/api/me/push/unified/unregister") and method == "POST":
            return True
        if path in ("/api/me/push/fcm", "/api/me/push/fcm/unregister") and method == "POST":
            return True
        if path == "/api/internal/push/fcm" and method == "POST":
            if not self._internal_fcm_auth():
                self._reject_unauthorized()
                return False
            return True
        _token, sess = self._auth_session()
        if not sess:
            self._reject_unauthorized()
            return False
        # Role gate (P3.13): viewer read-only, operator no deletions /
        # password resets / account management, accounts admin-only.
        _role = sess.get("role") or "admin"
        if _role not in _ROLES:
            _role = "admin"
        _sensitive_get = (path in ("/api/admin/sessions", "/api/audit",
                                   "/api/backups/download")
                          or path.startswith("/api/export/"))
        if _role == "viewer" and (method != "GET" or _sensitive_get):
            self.send_json({"error": "forbidden_role"}, 403)
            return False
        if _role == "viewer" and method == "GET" and (
                (path == "/api/users" and "format=csv" in (self.path or "").lower())
                or (path == "/api/logs" and "format=text" in (self.path or "").lower())):
            self.send_json({"error": "forbidden_role"}, 403)
            return False
        if path.startswith("/api/admin/accounts") and _role != "admin":
            self.send_json({"error": "forbidden_role"}, 403)
            return False
        _admin_only_post = ("/api/backup/restore", "/api/announce",
                            "/api/rooms/maintenance/destroy-empty",
                            "/api/rooms/maintenance/destroy-unused")
        if method == "POST" and path in _admin_only_post and _role != "admin":
            self.send_json({"error": "forbidden_role"}, 403)
            return False
        if _role == "operator" and method == "POST":
            if path == "/api/users/bulk" and str((body if isinstance(body, dict) else {}).get("action") or "").lower() == "delete":
                self.send_json({"error": "forbidden_role"}, 403)
                return False
            if path.startswith("/api/rooms/") and path.endswith("/destroy"):
                self.send_json({"error": "forbidden_role"}, 403)
                return False
            if path in ("/api/maintenance/mam/purge", "/api/maintenance/offline/purge") and not bool((body if isinstance(body, dict) else {}).get("dryRun", True)):
                self.send_json({"error": "forbidden_role"}, 403)
                return False
        if method == "POST" and path.endswith("/rollback") and "/history/" in path and _role != "admin":
            self.send_json({"error": "forbidden_role"}, 403)
            return False
        if _role == "operator":
            _parts = [p for p in path.split("/") if p]
            _is_pw_change = (len(_parts) == 4 and _parts[0] == "api"
                             and _parts[1] == "users" and _parts[3] == "password")
            if method == "DELETE" or _is_pw_change:
                self.send_json({"error": "forbidden_role"}, 403)
                return False
        if method in ("POST", "DELETE", "PUT", "PATCH"):
            csrf_header = (self.headers.get("X-CSRF-Token") or "").strip()
            expected = sess.get("csrf") or ""
            try:
                ok = secrets.compare_digest(csrf_header, expected)
            except Exception:
                ok = False
            if not ok:
                self.audit("auth.csrf_failed", path, result="failed", details="bad_csrf")
                self.send_json({"error": "csrf_failed"}, 403)
                return False
            # Origin check when provided
            origin = self.headers.get("Origin")
            host = self.headers.get("Host")
            if origin and host:
                try:
                    o = urllib.parse.urlparse(origin)
                    if o.netloc and o.netloc != host:
                        self.send_json({"error": "bad_origin"}, 403)
                        return False
                except Exception:
                    pass
        return True

    def _miniapp_uid(self, body=None, legacy_apps=None):
        """Резолв владельца мини-приложения для /api/v1/miniapps/*.

        Порядок: HTTP Basic (логин XMPP нативного клиента) → подписанный
        initData (веб-мини-приложение). Fallback на user_id удалён: чужой
        идентификатор в теле/query больше не принимается за личность.
        Для legacy-подписи (общий MINIAPP_SECRET) обязательна привязка к
        аудитории: непустой app_id, а если передан legacy_apps — входящий в
        белый список. Per-bot v2-подпись уже привязана к владельцу бота.
        Возвращает (uid, err): uid='' при ошибке, err в ('', 'bad_signature',
        'bad_user'), чтобы хендлер сам выбрал код ответа.
        """
        _uid = ""
        try:
            _uid = catalog_valid_user(self._me_user_bare() or "")
        except Exception:
            _uid = ""
        _body = body if isinstance(body, dict) else {}
        if not _uid:
            _init_data = str(_body.get("initData") or _body.get("init_data") or "")
            if not _init_data:
                # GET приходит без тела: подписанный initData передаётся в query
                # (веб-мини-приложение не хранит пароль, Basic ему недоступен).
                try:
                    _qs = urllib.parse.parse_qs(urllib.parse.urlparse(self.path).query)
                    _init_data = str((_qs.get("initData") or _qs.get("init_data") or [""])[0] or "")
                except Exception:
                    _init_data = ""
            if _init_data:
                _ok, _parsed = verify_init_data(_init_data)
                if not _ok:
                    return "", "bad_signature"
                if str(_parsed.get("signature_version") or "") != "2":
                    _aud = str(_parsed.get("app_id") or "").strip()
                    if not _aud or (legacy_apps is not None and _aud not in legacy_apps):
                        return "", "bad_signature"
                _uid = catalog_valid_user(_parsed.get("user") or _parsed.get("user_id") or "")
        if not _uid:
            return "", "bad_user"
        return _uid, ""

    def _catalog_viewer_uid(self, qs=None, body=None):
        """Личность зрителя каталога без доверия к query user_id.

        Viewer (installed/ratings) определяется только по HTTP Basic нативного
        клиента или по подписанному initData с аудиторией. Произвольный
        user_id из query/тела игнорируется, чтобы нельзя было читать чужие
        установки/оценки.
        """
        try:
            _me = self._me_user_bare() or ""
        except Exception:
            _me = ""
        _uid = catalog_valid_user(_me)
        if _uid:
            return _uid
        _init = ""
        if isinstance(body, dict):
            _init = str(body.get("initData") or body.get("init_data") or "")
        if not _init and qs is not None:
            try:
                _init = str((qs.get("initData") or qs.get("init_data") or [""])[0] or "")
            except Exception:
                _init = ""
        if _init:
            _ok, _parsed = verify_init_data(_init)
            if _ok and (str(_parsed.get("signature_version") or "") == "2"
                        or str(_parsed.get("app_id") or "").strip()):
                _uid = catalog_valid_user(_parsed.get("user") or _parsed.get("user_id") or "")
        return _uid

    def _bridge_uid(self, body=None):
        """Резолв владельца моста: Basic XMPP либо подписанный initData.

        Без переходного user_id fallback: доступ к Telegram-сессии должен
        подтверждаться подписью мини-приложения или паролем XMPP.
        """
        _uid = ""
        try:
            _uid = catalog_valid_user(self._me_user_bare() or "")
        except Exception:
            _uid = ""
        if not _uid:
            _init_data = ""
            if isinstance(body, dict):
                _init_data = str(body.get("initData") or body.get("init_data") or "")
            if not _init_data:
                try:
                    _qs = urllib.parse.parse_qs(urllib.parse.urlparse(self.path).query)
                    _init_data = str((_qs.get("initData") or _qs.get("init_data") or [""])[0] or "")
                except Exception:
                    _init_data = ""
            if _init_data:
                _ok, _parsed = verify_init_data(_init_data)
                if not _ok:
                    return "", "bad_signature"
                if str(_parsed.get("signature_version") or "") != "2":
                    _aud = str(_parsed.get("app_id") or "").strip()
                    if _aud not in ("bridge", "bridge_widget"):
                        return "", "bad_signature"
                _uid = catalog_valid_user(_parsed.get("user") or _parsed.get("user_id") or "")
        if not _uid:
            return "", "bad_user"
        return _uid, ""

    def _admin_actor(self):
        """Имя admin-пользователя из сессии для логов модерации ('admin' — fallback)."""
        try:
            _sess = (self._auth_session() or (None, None))[1] or {}
            return _sess.get("user") or "admin"
        except Exception:
            return "admin"

    def _set_session_cookie(self, token, max_age):
        parts = [f"{COOKIE_NAME}={urllib.parse.quote(token)}", "Path=/", "HttpOnly", "SameSite=Strict", f"Max-Age={int(max_age)}"]
        if REQUIRE_SECURE_COOKIE:
            parts.append("Secure")
        return "; ".join(parts)

    def serve_link_page(self):
        """Отдать landing/link.html для /b/, /chat/, /u/, /c/, /join/, /share и /<username>."""
        # Legacy-пути /c/<имя>, /b/<имя>, /chat/<имя>, /u/<имя>, /app/<имя>
        # сразу уводим на канонический короткий адрес /<имя>[_channel|_group|_bot].
        try:
            _parsed = urllib.parse.urlparse(self.path)
            _target = _canonical_link_redirect(_parsed.path)
            if _target:
                _loc = "https://hydrachat.online" + _target
                if _parsed.query:
                    _loc += "?" + _parsed.query
                self.send_response(302)
                self.send_header("Location", _loc)
                self.send_header("Content-Length", "0")
                self.end_headers()
                return
        except Exception:
            pass
        target = _find_link_html()
        if not target:
            return self.send_json({"error": "not_found", "path": "link.html"}, 404)
        try:
            with open(target, "rb") as f:
                body = f.read()
        except Exception:
            return self.send_json({"error": "not_found", "path": "link.html"}, 404)
        self.send_response(200)
        self.send_header("Content-Type", "text/html; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-Content-Type-Options", "nosniff")
        self.end_headers()
        self.wfile.write(body)

    def serve_static(self, path):
        if not SERVE_STATIC:
            return self.send_json({"error": "not_found", "path": path}, 404)
        rel = urllib.parse.unquote(path).lstrip("/")
        if _is_link_page(path):
            # Landing link routes (/b/, /chat/, /u/, /c/, /join/, /share, /<username>)
            # render link.html while keeping the original URL in the browser.
            rel = "link.html"
        elif not rel or rel.endswith("/"):
            rel += "index.html"
        base = os.path.realpath(STATIC_ROOT)
        target = os.path.realpath(os.path.join(base, rel))
        if target != base and not target.startswith(base + os.sep):
            return self.send_json({"error": "forbidden"}, 403)
        if os.path.isdir(target):
            target = os.path.join(target, "index.html")
        if not os.path.isfile(target):
            return self.send_json({"error": "not_found", "path": path}, 404)
        ctype = "text/html; charset=utf-8"
        if target.endswith(".css"): ctype = "text/css; charset=utf-8"
        elif target.endswith(".js"): ctype = "application/javascript; charset=utf-8"
        elif target.endswith(".json"): ctype = "application/json; charset=utf-8"
        elif target.endswith(".png"): ctype = "image/png"
        elif target.endswith(".jpg") or target.endswith(".jpeg"): ctype = "image/jpeg"
        elif target.endswith(".svg"): ctype = "image/svg+xml"
        with open(target, "rb") as f: body = f.read()
        self.send_response(200); self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body))); self.send_header("Cache-Control", "no-store"); self.end_headers(); self.wfile.write(body)

    def do_GET(self):
        parsed = urllib.parse.urlparse(self.path)
        path = parsed.path.rstrip("/") or "/"
        # Виджеты отключены в базовой версии продукта: публичный API закрыт.
        if path.startswith("/api/v1/widgets") or path == "/api/v1/botfather/widgets":
            return self.send_json({"error": "widgets_disabled"}, 410)
        try:
            if not self._check_auth("GET", path):
                return
            if path == "/api/session":
                _token, sess = self._auth_session()
                if not sess:
                    return self.send_json({"authenticated": False})
                return self.send_json({"authenticated": True, "user": sess.get("user"), "role": sess.get("role") or "admin", "csrfToken": sess.get("csrf")})

            if path == "/api/me/bridge/accounts":
                if not _rate_hit("me_bridge", self.client_ip(), 60, 60):
                    return self.send_json({"error": "rate_limited"}, 429)
                _me, _uerr = self._bridge_uid()
                if _uerr:
                    return self.send_json({"error": _uerr}, 401)
                qs = urllib.parse.parse_qs(parsed.query)
                _prov = str((qs.get("provider") or ["telegram"])[0] or "telegram").strip().lower()
                payload, status = bridge_api.get_accounts(_me, provider=_prov)
                return self.send_json(payload, status)
            if path.startswith("/api/me/bridge/matrix/dialogs"):
                if not _rate_hit("me_bridge", self.client_ip(), 60, 60):
                    return self.send_json({"error": "rate_limited"}, 429)
                _me, _uerr = self._bridge_uid()
                if _uerr:
                    return self.send_json({"error": _uerr}, 401)
                qs = urllib.parse.parse_qs(parsed.query)
                lim = (qs.get("limit") or [None])[0]
                refresh = (qs.get("refresh") or [""])[0]
                payload, status = bridge_api.matrix_dialogs(_me, lim, refresh=refresh)
                return self.send_json(payload, status)
            if path == "/api/me/bridge/telegram/avatar":
                if not _rate_hit("me_bridge_avatar", self.client_ip(), 600, 60):
                    return self.send_json({"error": "rate_limited"}, 429)
                _me, _uerr = self._bridge_uid()
                if _uerr:
                    return self.send_json({"error": _uerr}, 401)
                qs = urllib.parse.parse_qs(parsed.query)
                chat_id = str((qs.get("chat_id") or [""])[0] or "").strip()
                if not chat_id or len(chat_id) > 24 or not all(c.isdigit() or (c == "-" and i == 0) for i, c in enumerate(chat_id)):
                    return self.send_json({"error": "chat_id_required"}, 400)
                raw, mime, status = bridge_api.telegram_avatar(_me, chat_id)
                if not raw or status >= 400:
                    return self.send_json({"error": "avatar_not_found"}, 404)
                return self.send_image(raw, mime, "private, max-age=3600")
            if path.startswith("/api/me/bridge/telegram/dialogs"):
                if not _rate_hit("me_bridge", self.client_ip(), 60, 60):
                    return self.send_json({"error": "rate_limited"}, 429)
                _me, _uerr = self._bridge_uid()
                if _uerr:
                    return self.send_json({"error": _uerr}, 401)
                qs = urllib.parse.parse_qs(parsed.query)
                lim = (qs.get("limit") or [None])[0]
                refresh = (qs.get("refresh") or [""])[0]
                payload, status = bridge_api.telegram_dialogs(_me, lim, refresh=refresh)
                return self.send_json(payload, status)
            if path == "/api/me/bots":
                if not _rate_hit("me_bots", self.client_ip(), 60, 60):
                    return self.send_json({"error": "rate_limited"}, 429)
                _me = self._me_user_bare()
                if not _me:
                    return self.send_json({"error": "unauthorized"}, 401)
                return self.send_json(my_bots(_me))
            if path == "/api/me/bots/favorites":
                if not _rate_hit("me_fav", self.client_ip(), 120, 60):
                    return self.send_json({"error": "rate_limited"}, 429)
                _me = self._me_user_bare()
                if not _me:
                    return self.send_json({"error": "unauthorized"}, 401)
                return self.send_json({"favorites": bot_favorites(_me)})
            if path == "/api/me/pins":
                if not _rate_hit("me_pins_get", self.client_ip(), 180, 60):
                    return self.send_json({"error": "rate_limited"}, 429)
                _me = self._me_user_bare()
                if not _me:
                    return self.send_json({"error": "unauthorized"}, 401)
                return self.send_json({"pins": pins_api.get_pins(_me)})
            if path == "/api/me/folders":
                if not _rate_hit("me_folders_get", self.client_ip(), 180, 60):
                    return self.send_json({"error": "rate_limited"}, 429)
                _me = self._me_user_bare()
                if not _me:
                    return self.send_json({"error": "unauthorized"}, 401)
                return self.send_json(folders_api.get_folders(_me))
            if path == "/api/me/security":
                _me = self._me_user_bare()
                if not _me:
                    return self.send_json({"error": "unauthorized"}, 401)
                _st = account_security.get_status(_me)
                if _st is None:
                    return self.send_json({"error": "unauthorized"}, 401)
                return self.send_json(_st)
            if path == "/api/me/security/app-password":
                _me = self._me_user_bare()
                if not _me:
                    return self.send_json({"error": "unauthorized"}, 401)
                _st = account_security.app_password_status(_me.split("@", 1)[0])
                if _st is None:
                    return self.send_json({"error": "unauthorized"}, 401)
                return self.send_json(_st)
            if path == "/api/me/security/email-receive":
                _me = self._me_user_bare()
                if not _me:
                    return self.send_json({"error": "unauthorized"}, 401)
                _st = account_security.get_email_receive(_me.split("@", 1)[0])
                if _st is None:
                    return self.send_json({"error": "unauthorized"}, 401)
                return self.send_json(_st)
            if path == "/api/me/spaces":
                if not _rate_hit("me_spaces", self.client_ip(), 60, 60):
                    return self.send_json({"error": "rate_limited"}, 429)
                _me = self._me_user_bare()
                if not _me:
                    return self.send_json({"error": "unauthorized"}, 401)
                return self.send_json({"spaces": list_spaces_for(_me)})
            if path == "/api/me/spaces/photo":
                if not _rate_hit("me_space_photo", self.client_ip(), 120, 60):
                    return self.send_json({"error": "rate_limited"}, 429)
                _me = self._me_user_bare()
                if not _me:
                    return self.send_json({"error": "unauthorized"}, 401)
                _qs = urllib.parse.parse_qs(parsed.query)
                _slug = (_qs.get("slug") or [""])[0]
                _raw, _mime, _err = get_space_photo_for_member(_me, _slug)
                if _err:
                    return self.send_json({"error": _err}, 404)
                return self.send_image(_raw, _mime, "private, max-age=3600")
            if path == "/api/dashboard": self.send_json(cached("snapshot", 10, snapshot))
            elif path == "/api/dashboard/history":
                qs = urllib.parse.parse_qs(parsed.query)
                rk = ((qs.get("range") or ["1h"])[0] or "1h").strip()
                self.send_json(history(rk))
            elif path == "/api/dashboard/kpi":
                qs = urllib.parse.parse_qs(parsed.query)
                try:
                    days = int(((qs.get("days") or ["30"])[0] or "30").strip())
                except Exception:
                    days = 30
                days = max(1, min(days, 90))
                self.send_json(kpi_summary(days=days))

            elif path == "/api/site/traffic":
                qs = urllib.parse.parse_qs(parsed.query)
                rk = ((qs.get("range") or ["24h"])[0] or "24h").strip().lower()
                if rk not in ("1h","24h","7d","30d"): rk = "24h"
                self.send_json(cached("site_traffic_"+rk, 15, lambda rk=rk: site_traffic_snapshot(rk)))
            elif path == "/api/users":
                qs = urllib.parse.parse_qs(parsed.query)
                def _q(name, default=""):
                    return (qs.get(name) or [default])[0]
                fmt = (_q("format") or "").strip().lower()
                try:
                    page = int(_q("page", "1") or 1)
                    limit = int(_q("limit", "10000" if fmt == "csv" else "50") or 50)
                except ValueError:
                    page, limit = 1, 50
                if fmt == "csv":
                    page, limit = 1, 50000
                args = dict(
                    q=(_q("q") or "").strip()[:100],
                    status=(_q("status") or "all").strip().lower(),
                    sort=(_q("sort") or "jid").strip().lower(),
                    direction=(_q("dir") or "asc").strip().lower(),
                    page=page,
                    limit=limit,
                )
                data = users_snapshot(**args)
                if fmt == "csv":
                    rows = []
                    for r in data.get("items", []):
                        rows.append({"jid": r.get("jid",""), "localpart": r.get("localpart",""), "host": r.get("host",""),
                                     "online": "yes" if r.get("online") else "no", "sessions": r.get("sessions",0),
                                     "banned": "yes" if r.get("banned") else "no", "role": r.get("role","")})
                    return self.send_csv_rows("users-" + time.strftime("%Y%m%d-%H%M%S") + ".csv",
                                              ["jid","localpart","host","online","sessions","banned","role"], rows)
                self.send_json(data)
            elif path.startswith("/api/users/") and path.endswith("/card"):
                localpart = urllib.parse.unquote(path[len("/api/users/"):-len("/card")].strip("/"))
                if not valid_localpart(localpart):
                    return self.send_json({"error": "bad_localpart"}, 400)
                self.send_json(user_card(localpart))
            elif path == "/api/rooms": self.send_json(rooms_cached())
            elif path == "/api/rooms/maintenance":
                _qs = urllib.parse.parse_qs(parsed.query)
                self.send_json(rooms_maintenance((_qs.get("days") or ["90"])[0]))
            elif path.startswith("/api/rooms/") and len(path.split("/")) == 4:
                room = urllib.parse.unquote(path.split("/")[3]).strip().lower()
                if not safe_name(room):
                    return self.send_json({"error":"bad_room_name"},400)
                self.send_json(room_detail(room))
            elif path.startswith("/api/rooms/") and len(path.split("/")) == 5 and path.split("/")[4] == "invites":
                room = urllib.parse.unquote(path.split("/")[3]).strip().lower()
                if not safe_name(room):
                    return self.send_json({"error":"bad_room_name"},400)
                out, err = _ej_call(["hg_invite_list", _invite_room_full(room)])
                if out is None:
                    return self.send_json({"error": "invite_list_failed", "detail": err}, 502)
                invites = []
                for row in _invite_kv_rows(out):
                    invites.append({
                        "hash": row.get("hash", ""),
                        "creator": row.get("creator", ""),
                        "created": int(row.get("created") or 0) if (row.get("created") or "").isdigit() else 0,
                        "expires": int(row.get("expires") or 0) if (row.get("expires") or "").isdigit() else 0,
                        "maxuses": int(row.get("maxuses") or 0) if (row.get("maxuses") or "").isdigit() else 0,
                        "uses": int(row.get("uses") or 0) if (row.get("uses") or "").isdigit() else 0,
                        "revoked": row.get("revoked") == "true",
                        "requestneeded": row.get("requestneeded") == "true",
                    })
                self.send_json({"room": _invite_room_full(room), "invites": invites})
            elif path.startswith("/api/rooms/") and len(path.split("/")) == 6 and path.split("/")[4] == "invites" and path.split("/")[5] == "pending":
                room = urllib.parse.unquote(path.split("/")[3]).strip().lower()
                if not safe_name(room):
                    return self.send_json({"error":"bad_room_name"},400)
                out, err = _ej_call(["hg_invite_pending", _invite_room_full(room)])
                if out is None:
                    return self.send_json({"error": "invite_pending_failed", "detail": err}, 502)
                pending = []
                for row in _invite_kv_rows(out):
                    pending.append({
                        "user": row.get("user", ""),
                        "hash": row.get("hash", ""),
                        "at": int(row.get("at") or 0) if (row.get("at") or "").isdigit() else 0,
                    })
                self.send_json({"room": _invite_room_full(room), "pending": pending})
            elif path == "/api/bans": self.send_json(cached("bans", 10, bans_snapshot))
            elif path == "/api/reports":
                qs = urllib.parse.parse_qs(parsed.query)
                def _rq(name, default=""):
                    return (qs.get(name) or [default])[0]
                try:
                    _limit = int(_rq("limit", "100") or 100)
                    _offset = int(_rq("offset", "0") or 0)
                except ValueError:
                    _limit, _offset = 100, 0
                self.send_json(reports_snapshot(
                    status=(_rq("status", "new") or "new").strip().lower(),
                    q=(_rq("q", "") or "")[:100], limit=_limit, offset=_offset))
            elif path == "/api/tickets":
                qs = urllib.parse.parse_qs(parsed.query)
                def _rq(name, default=""):
                    return (qs.get(name) or [default])[0]
                try:
                    _limit = int(_rq("limit", "50") or 50)
                    _offset = int(_rq("offset", "0") or 0)
                except ValueError:
                    _limit, _offset = 50, 0
                items, total = tickets_list(status=_rq("status"), q=_rq("q"), limit=_limit, offset=_offset)
                self.send_json({"items": items, "total": total, "limit": _limit, "offset": _offset})

            elif path == "/api/files":
                self.send_json(list_files())


            elif path == "/api/backups":
                self.send_json(list_backups())
            elif path == "/api/backups/download":
                qs = urllib.parse.parse_qs(parsed.query)
                name = safe_backup_name((qs.get("name") or [""])[0])
                if not name:
                    return self.send_json({"error":"bad_name"},400)
                full = os.path.join(BACKUP_DIR, name)
                if not os.path.isfile(full):
                    return self.send_json({"error":"not_found"},404)
                with open(full, "rb") as f: body = f.read()
                ctype = "application/json; charset=utf-8" if name.endswith('.json') else "application/octet-stream"
                self.send_response(200)
                self.send_header("Content-Type", ctype)
                self.send_header("Content-Disposition", 'attachment; filename="%s"' % name)
                self.send_header("Content-Length", str(len(body)))
                self.send_header("Cache-Control", "no-store")
                self.end_headers(); self.wfile.write(body)
                return
            elif path == "/api/export/users":
                qs = urllib.parse.parse_qs(parsed.query)
                fmt = ((qs.get("format") or ["json"])[0] or "json").lower()
                rows = cached("users", 10, user_rows)
                if fmt == "csv":
                    return self.send_csv_rows("users-export-" + time.strftime("%Y%m%d-%H%M%S") + ".csv",
                                              ["jid","localpart","host","online","sessions","banned","role"],
                                              [{**r, "online":"yes" if r.get("online") else "no", "banned":"yes" if r.get("banned") else "no"} for r in rows])
                self.send_json({"items": rows, "total": len(rows)})
            elif path == "/api/export/rooms":
                rows = rooms_cached()
                self.send_json({"items": rows, "total": len(rows)})
            elif path == "/api/export/acl":
                self.send_json(cached("acl", 120, acl_snapshot))
            elif path == "/api/sessions": self.send_json(cached("sessions", 5, connected_sessions))
            elif path == "/api/messages": self.send_json(cached("messages", 15, messages_snapshot))
            elif path == "/api/mam": self.send_json(cached("messages", 15, messages_snapshot))
            elif path == "/api/offline": self.send_json(cached("messages", 15, messages_snapshot))
            elif path == "/api/vhosts": self.send_json(cached("vhosts", 30, vhost_rows))
            elif path == "/api/modules": self.send_json(cached("modules", 300, modules_snapshot))
            elif path == "/api/modules/builtin": self.send_json(cached("modules-builtin", 300, builtin_modules_snapshot))
            elif path == "/api/ejabberd/update-list":
                _mods = [m for m in lines(ej(["update_list"], timeout=20)) if m]
                self.send_json({"items": _mods[:200], "count": len(_mods)})
            elif path == "/api/certificates": self.send_json(cached("certificates", 60, ejabberd_certificates))
            elif path == "/api/logs":
                qs = urllib.parse.parse_qs(parsed.query)
                def _q(name, default=""):
                    return (qs.get(name) or [default])[0]
                try:
                    n = int(_q("lines", "200") or 200)
                except ValueError:
                    n = 200
                data = logs_snapshot(lines_count=n, q=_q("q", ""), level_filter=_q("level", ""), file_name=_q("file", "ejabberd.log"))
                if (_q("format") or "").strip().lower() == "text":
                    body = ("\n".join(data.get("lines", [])) + "\n").encode("utf-8", errors="replace")
                    self.send_response(200)
                    self.send_header("Content-Type", "text/plain; charset=utf-8")
                    self.send_header("Content-Disposition", 'attachment; filename="%s"' % data.get("file", "ejabberd.log"))
                    self.send_header("Content-Length", str(len(body)))
                    self.send_header("Cache-Control", "no-store")
                    self.end_headers(); self.wfile.write(body)
                    return
                self.send_json(data)
            elif path == "/api/settings": self.send_json(cached("settings", 30, settings_snapshot))
            elif path == "/api/acl": self.send_json(cached("acl", 120, acl_snapshot))
            elif path == "/api/bots": self.send_json(bots_snapshot())
            elif path == "/api/caddy/ask":
                qs = urllib.parse.parse_qs(parsed.query)
                domain = (qs.get("domain") or [""])[0]
                if _caddy_ask_ok(domain):
                    self.send_json({})
                else:
                    self.send_json({"error": "ask_denied"}, 404)
            elif path == "/api/auth/captcha":
                if not _rate_hit("captcha", self.client_ip(), 60, 3600):
                    return self.send_json({"error": "rate_limited"}, 429)
                try:
                    cid, image_b64 = make_captcha(self.client_ip())
                except Exception as e:
                    print(json.dumps({"time": int(time.time()*1000), "api_error": str(e)[:300], "path": path}, ensure_ascii=False), flush=True)
                    return self.send_json({"error": "captcha_failed"}, 500)
                self.send_json({"id": cid, "image": image_b64})
            elif path.startswith("/api/public/"):
                if not _rate_hit("public_read", self.client_ip(), 300, 60):
                    return self.send_json({"error": "rate_limited"}, 429)
                rest = path[len("/api/public/"):]
                if rest == "spaces":
                    if not _rate_hit("public_space_catalog", self.client_ip(), 60, 60):
                        return self.send_json({"error": "rate_limited"}, 429)
                    _qs = urllib.parse.parse_qs(parsed.query)
                    _q = (_qs.get("q") or [""])[0]
                    _limit = (_qs.get("limit") or ["50"])[0]
                    self.send_json({"spaces": list_public_catalog(_q, _limit)})
                elif rest.startswith("spaces/") and rest.endswith("/photo"):
                    if not _rate_hit("public_space_photo", self.client_ip(), 120, 60):
                        return self.send_json({"error": "rate_limited"}, 429)
                    _slug = urllib.parse.unquote(rest[len("spaces/"):-len("/photo")].strip("/"))
                    _token = (urllib.parse.parse_qs(parsed.query).get("t") or [""])[0]
                    _raw, _mime, _err = get_space_photo(_slug, _token)
                    if _err:
                        return self.send_json({"error": _err}, 404)
                    self.send_image(_raw, _mime, "public, max-age=3600")
                elif rest.startswith("spaces/"):
                    if not _rate_hit("public_spaces", self.client_ip(), 60, 60):
                        return self.send_json({"error": "rate_limited"}, 429)
                    _slug = urllib.parse.unquote(rest[len("spaces/"):])
                    _token = (urllib.parse.parse_qs(parsed.query).get("t") or [""])[0]
                    _space, _err = get_space_for_link(_slug, _token)
                    if _err:
                        return self.send_json({"error": _err}, 404)
                    self.send_json({"space": _space})
                elif rest == "roles":
                    # Small public list endpoint; cap abuse separately from the
                    # shared public_read bucket.
                    if not _rate_hit("public_roles", self.client_ip(), 120, 60):
                        return self.send_json({"error": "rate_limited"}, 429)
                    self.send_json(public_roles())
                elif rest == "bots":
                    # Public catalog list; keep a dedicated bucket so one noisy
                    # client cannot burn the whole public_read quota alone.
                    if not _rate_hit("public_bots", self.client_ip(), 120, 60):
                        return self.send_json({"error": "rate_limited"}, 429)
                    self.send_json(public_bots())
                elif rest.startswith("bots/") and rest.endswith("/avatar"):
                    # Per-name bucket: the shared public_read bucket (300/min)
                    # is far too loose for a predictable file path, which is
                    # what an enumeration attempt hits. 60/min is more than a
                    # catalog screen needs and still caps a sweep.
                    if not _rate_hit("public_bot_avatar", self.client_ip(), 60, 60):
                        return self.send_json({"error": "rate_limited"}, 429)
                    bot_name = urllib.parse.unquote(rest[len("bots/"):-len("/avatar")])
                    got = public_bot_avatar(bot_name)
                    if not got:
                        return self.send_json({"error": "not_found"}, 404)
                    data_bytes, ctype = got
                    self.send_response(200)
                    self.send_header("Content-Type", ctype)
                    self.send_header("Cache-Control", "public, max-age=3600")
                    self.send_header("Content-Length", str(len(data_bytes)))
                    self.end_headers(); self.wfile.write(data_bytes)
                elif rest.startswith("bots/"):
                    # Same reasoning as the avatar bucket: one name per
                    # request, so cap guessing separately from the catalog.
                    if not _rate_hit("public_bot_entry", self.client_ip(), 120, 60):
                        return self.send_json({"error": "rate_limited"}, 429)
                    bot_name = urllib.parse.unquote(rest[len("bots/"):])
                    entry = next((b for b in public_bots()["bots"] if b["name"] == bot_name), None)
                    if entry is None:
                        return self.send_json({"error": "not_found"}, 404)
                    self.send_json({"bot": entry})
                elif rest == "users":
                    # Tighter anti-enumeration limit for user lookup.
                    if not _rate_hit("public_users", self.client_ip(), 60, 60):
                        return self.send_json({"error": "rate_limited"}, 429)
                    qs = urllib.parse.parse_qs(parsed.query)
                    self.send_json(public_users((qs.get("q") or [""])[0]))
                elif rest == "rooms":
                    # Public room directory: dedicated rate limit + bounded page
                    # in public_rooms() to avoid huge catalog dumps.
                    if not _rate_hit("public_rooms", self.client_ip(), 120, 60):
                        return self.send_json({"error": "rate_limited"}, 429)
                    # ?since=<ms> returns only rooms changed after that point;
                    # ?limit=&offset= page the list (5.1.3).
                    _qs_rooms = urllib.parse.parse_qs(parsed.query)
                    self.send_json(public_rooms(since=(_qs_rooms.get("since") or [None])[0],
                                                limit=(_qs_rooms.get("limit") or [None])[0],
                                                offset=(_qs_rooms.get("offset") or [None])[0]))
                elif rest == "stickers":
                    # Public sticker catalog list: separate bucket; response is
                    # bounded inside public_sticker_list().
                    if not _rate_hit("public_stickers", self.client_ip(), 120, 60):
                        return self.send_json({"error": "rate_limited"}, 429)
                    _qs = urllib.parse.parse_qs(parsed.query)
                    self.send_json(public_sticker_list((_qs.get("limit") or [None])[0]))
                elif rest.startswith("stickers/"):
                    # Per-pack detail lookup; cap separately from list reads.
                    if not _rate_hit("public_sticker_get", self.client_ip(), 180, 60):
                        return self.send_json({"error": "rate_limited"}, 429)
                    sid = urllib.parse.unquote(rest[len("stickers/"):])
                    pack = _sticker_load(sid)
                    if pack is None:
                        return self.send_json({"error": "not_found"}, 404)
                    self.send_json(pack)
                elif rest.startswith("users/") and rest.endswith("/stickers/recent"):
                    if not _rate_hit("public_user_stickers_recent", self.client_ip(), 120, 60):
                        return self.send_json({"error": "rate_limited"}, 429)
                    user_id = urllib.parse.unquote(rest[len("users/"):-len("/stickers/recent")])
                    _qs = urllib.parse.parse_qs(parsed.query)
                    _hash = (_qs.get("hash") or [None])[0]
                    self.send_json(public_user_stickers_recent(user_id, _hash))
                elif rest.startswith("users/") and rest.endswith("/stickers/favorites"):
                    if not _rate_hit("public_user_stickers_favorites", self.client_ip(), 120, 60):
                        return self.send_json({"error": "rate_limited"}, 429)
                    user_id = urllib.parse.unquote(rest[len("users/"):-len("/stickers/favorites")])
                    _qs = urllib.parse.parse_qs(parsed.query)
                    _hash = (_qs.get("hash") or [None])[0]
                    self.send_json(public_user_stickers_favorites(user_id, _hash))
                elif rest.startswith("users/") and rest.endswith("/stickers/installed"):
                    if not _rate_hit("public_user_stickers", self.client_ip(), 120, 60):
                        return self.send_json({"error": "rate_limited"}, 429)
                    user_id = urllib.parse.unquote(rest[len("users/"):-len("/stickers/installed")])
                    _qs = urllib.parse.parse_qs(parsed.query)
                    _hash = (_qs.get("hash") or [None])[0]
                    self.send_json(public_user_stickers_list(user_id, _hash))
                elif rest.startswith("miniapps/review/"):
                    # Одноразовая ссылка ревьюера: проверяем токен заявки,
                    # ставим короткий cookie для Caddy/JS-гейта и открываем
                    # рабочее приложение даже в обычном браузере.
                    if not _rate_hit("public_miniapp_review", self.client_ip(), 120, 60):
                        return self.send_json({"error": "rate_limited"}, 429)
                    token = urllib.parse.unquote(rest[len("miniapps/review/"):].strip("/"))
                    _sub, _item = submissions.find_review_token(token)
                    if not _item:
                        self.send_json({"error": "not_found"}, 404)
                        return
                    target = str(_item.get("url") or "").strip()
                    if target.startswith("/"):
                        target = "https://hydrachat.online" + target
                    if target.startswith("https://hydrachat.online/miniapps/"):
                        sep = "&" if "?" in target else "?"
                        target += sep + "hg_preview=1"
                    self.send_response(302)
                    self.send_header("Set-Cookie", "hg_preview=%s; Path=/; Max-Age=3600; HttpOnly; SameSite=Lax" % token)
                    self.send_header("Cache-Control", "no-store")
                    self.send_header("Location", target)
                    self.send_header("Content-Length", "0")
                    self.end_headers()
                    return
                elif rest.startswith("miniapps/") and rest.endswith("/photo"):
                    # Фото мини-приложения: только для публичных и не приватных
                    # элементов; приватный не раскрывает даже факт наличия файла.
                    if not _rate_hit("public_miniapp_photo", self.client_ip(), 120, 60):
                        return self.send_json({"error": "rate_limited"}, 429)
                    _mid = urllib.parse.unquote(rest[len("miniapps/"):-len("/photo")].strip("/"))
                    _got = botfather_api.public_miniapp_photo(_mid)
                    if not _got:
                        return self.send_json({"error": "not_found"}, 404)
                    return self.send_image(_got[0], _got[1], "public, max-age=3600")
                elif rest.startswith("miniapps/") and rest.endswith("/ratings"):
                    # Public ratings summary; cheap but still rate-limited to
                    # prevent scraping/noisy polling.
                    if not _rate_hit("public_miniapp_ratings", self.client_ip(), 120, 60):
                        return self.send_json({"error": "rate_limited"}, 429)
                    app_id = urllib.parse.unquote(rest[len("miniapps/"):-len("/ratings")].strip("/"))
                    data = miniapp_ratings_get(app_id)
                    if data is None:
                        return self.send_json({"error": "not_found"}, 404)
                    self.send_json(data)
                else:
                    self.send_json({"error": "not_found"}, 404)
            elif path == "/api/powerdns/status": self.send_json(pdns_status())
            elif path == "/api/powerdns/health": self.send_json(pdns_health())
            elif path == "/api/powerdns/watcher/status": self.send_json(dns_watcher_status())
            elif path == "/api/announce/motd": self.send_json(announce_motd())
            elif path == "/api/powerdns/zones":
                st, data = pdns_zones()
                if st != 200:
                    self.send_json({"error": "powerdns_request_failed", "details": str((data or {}).get("error", ""))[:300]}, 502)
                else:
                    self.send_json(data)
            elif path.startswith("/api/powerdns/zones/") and path.endswith("/bind"):
                _bzone = urllib.parse.unquote(path[len("/api/powerdns/zones/"):-len("/bind")])
                try:
                    _st, _data = pdns_zone(_bzone)
                except ValueError as e:
                    return self.send_json({"error": str(e)}, 400)
                if _st == 404:
                    return self.send_json({"error": "zone_not_found"}, 404)
                if _st != 200:
                    return self.send_json({"error": "powerdns_request_failed", "details": str((_data or {}).get("error", ""))[:300]}, 502)
                _zname = _data.get("name") or _bzone
                _lines = ["; Hydra panel zone export (BIND format)",
                          "; zone: %s serial: %s" % (_zname, _data.get("serial")),
                          "$ORIGIN %s" % _zname, ""]
                _rrs = sorted(_data.get("rrsets") or [],
                              key=lambda r: (0 if r.get("type") == "SOA" else 1 if r.get("type") == "NS" else 2,
                                             r.get("name") or "", r.get("type") or ""))
                for _rr in _rrs:
                    for _rec in _rr.get("records") or []:
                        _lines.append("%s\t%s\tIN\t%s\t%s" % (_rr.get("name") or "", _rr.get("ttl") or 3600,
                                                              _rr.get("type") or "", _rec.get("content") or ""))
                _body = ("\n".join(_lines) + "\n").encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "text/plain; charset=utf-8")
                self.send_header("Content-Disposition", "attachment; filename=\"%s.zone\"" % _zname.rstrip(".").replace("/", "_"))
                self.send_header("Content-Length", str(len(_body)))
                self.end_headers(); self.wfile.write(_body)
            elif path.startswith("/api/powerdns/zones/") and "/history" in path:
                _rest = urllib.parse.unquote(path[len("/api/powerdns/zones/"):])
                _segs = [s for s in _rest.split("/") if s]
                if len(_segs) == 2 and _segs[1] == "history":
                    self.send_json(dns_history_list(_segs[0]))
                elif len(_segs) == 3 and _segs[1] == "history":
                    _snap = dns_history_load(_segs[0], _segs[2])
                    if not _snap:
                        return self.send_json({"error": "snapshot_not_found"}, 404)
                    self.send_json({"id": _segs[2], "zone": _snap.get("zone"), "ts": _snap.get("ts"),
                                    "actor": _snap.get("actor"), "action": _snap.get("action"),
                                    "serial": _snap.get("serial"), "rrsets": _snap.get("rrsets") or [],
                                    "diff": dns_history_diff(_segs[0], _snap)})
                else:
                    self.send_json({"error": "not_found"}, 404)
            elif path.startswith("/api/powerdns/zones/"):
                zone_name = urllib.parse.unquote(path[len("/api/powerdns/zones/"):])
                try:
                    st, data = pdns_zone(zone_name)
                except ValueError as e:
                    return self.send_json({"error": str(e)}, 400)
                if st == 404:
                    return self.send_json({"error": "zone_not_found"}, 404)
                if st != 200:
                    return self.send_json({"error": "powerdns_request_failed", "details": str((data or {}).get("error", ""))[:300]}, 502)
                _all_rrsets = data.get("rrsets") or []
                _zqs = urllib.parse.parse_qs(parsed.query)
                _q = str((_zqs.get("q") or [""])[0]).strip().lower()
                _rtype = str((_zqs.get("type") or [""])[0]).strip().upper()
                try:
                    _offset = max(0, int((_zqs.get("offset") or ["0"])[0] or 0))
                except Exception:
                    _offset = 0
                try:
                    _limit_raw = str((_zqs.get("limit") or [""])[0]).strip()
                    _limit = max(1, min(500, int(_limit_raw))) if _limit_raw else 0
                except Exception:
                    _limit = 0
                def _rr_matches(rr):
                    if _rtype and str(rr.get("type") or "").upper() != _rtype:
                        return False
                    if _q:
                        hay = ((rr.get("name") or "") + " " + (rr.get("type") or "") + " " +
                               " ".join(str(r.get("content") or "") for r in (rr.get("records") or []))).lower()
                        if _q not in hay:
                            return False
                    return True
                _filtered = [rr for rr in _all_rrsets if _rr_matches(rr)]
                _type_counts = {}
                for rr in _all_rrsets:
                    _t = str(rr.get("type") or "?").upper()
                    _type_counts[_t] = _type_counts.get(_t, 0) + 1
                _page = _filtered[_offset:_offset + _limit] if _limit else _filtered[_offset:]
                self.send_json({"id": data.get("id"), "name": data.get("name"), "kind": data.get("kind"),
                                "serial": data.get("serial"), "dnssec": bool(data.get("dnssec")),
                                "rrsets": _page, "totalRrsets": len(_filtered),
                                "totalAllRrsets": len(_all_rrsets), "offset": _offset,
                                "limit": _limit or None, "typeCounts": _type_counts,
                                "q": _q, "type": _rtype})
            elif path == "/api/warm": self.send_json(warm_status())
            elif path == "/api/alerts/status": self.send_json(alerts_status())
            elif path == "/api/alerts/history":
                _qs = urllib.parse.parse_qs(parsed.query)
                try: _lim = int((_qs.get("limit") or ["50"])[0])
                except Exception: _lim = 50
                try: _off = int((_qs.get("offset") or ["0"])[0])
                except Exception: _off = 0
                self.send_json(alerts_history(_lim, _off))
            elif path == "/api/admin/accounts":
                users = _load_admin_accounts()
                builtin_ent = users.get(ADMIN_USERNAME)
                items = [{"user": ADMIN_USERNAME, "role": "admin", "builtin": True,
                          "totpEnabled": bool(isinstance(builtin_ent, dict) and builtin_ent.get("totp_enabled")),
                          "created": None}]
                for _name in sorted(users.keys()):
                    if _name == ADMIN_USERNAME:
                        continue
                    _ent = users.get(_name)
                    if not isinstance(_ent, dict):
                        continue
                    items.append({
                        "user": _name,
                        "role": _ent.get("role") if _ent.get("role") in _ROLES else "viewer",
                        "builtin": False,
                        "totpEnabled": bool(_ent.get("totp_enabled")),
                        "created": _ent.get("created"),
                    })
                self.send_json({"items": items, "total": len(items)})
            elif path == "/api/admin/sessions":
                token, sess = self._auth_session()
                now = time.time()
                with _auth_lock:
                    items = []
                    for t,s in list(_sessions.items()):
                        if s.get("expires",0) < now:
                            _sessions.pop(t, None); continue
                        items.append({
                            "sid": s.get("sid") or "",
                            "user": s.get("user") or "",
                            "role": s.get("role") or "admin",
                            "ip": s.get("ip") or "",
                            "ua": s.get("ua") or "",
                            "created": int((s.get("created") or 0) * 1000),
                            "expires": int((s.get("expires") or 0) * 1000),
                            "current": t == token,
                        })
                if (sess.get("role") or "admin") != "admin":
                    _me = sess.get("user") or ""
                    items = [x for x in items if x.get("user") == _me]
                items.sort(key=lambda x: x.get("created") or 0, reverse=True)
                self.send_json({"items": items, "total": len(items)})
            elif path == "/api/metrics":
                return self.send_prometheus()
            elif path == "/api/status": self.send_json(cached("status", 30, status_snapshot, allow_stale=False))
            elif path == "/api/audit":
                qs = urllib.parse.parse_qs(parsed.query)
                def _p(name, default=""):
                    return (qs.get(name) or [default])[0]
                fmt = (_p("format") or "").strip().lower()
                try:
                    limit = int(_p("limit", "10000" if fmt == "csv" else "100"))
                    offset = int(_p("offset", "0"))
                except ValueError:
                    limit, offset = (10000 if fmt == "csv" else 100), 0
                limit = max(1, min(50000 if fmt == "csv" else 500, limit))
                offset = max(0, offset)
                since = (_p("since") or "").strip()
                since_ms = None
                if since:
                    try:
                        v = float(since)
                        since_ms = int(v) if v >= 10**12 else int(v * 1000)
                    except ValueError:
                        since_ms = None
                data = audit_query(limit=limit, offset=offset, q=(_p("q") or "").strip()[:100],
                                   result=(_p("result") or "").strip()[:20],
                                   action=(_p("action") or "").strip()[:60], since_ms=since_ms)
                if fmt == "csv":
                    return self.send_csv("audit-" + time.strftime("%Y%m%d-%H%M%S") + ".csv", data["items"])
                self.send_json(data)
            elif path == "/api/health":
                st = cached("status", 30, status_snapshot, allow_stale=False)
                self.send_json({"ok": bool(st.get("ok")), "checkedAt": st.get("checkedAt"), "problems": len(st.get("problems") or [])})
            if path == "/api/v1/rooms/apps":
                if not _rate_hit("room_apps_get", self.client_ip(), 120, 60):
                    return self.send_json({"error": "rate_limited"}, 429)
                _rqs = urllib.parse.parse_qs(parsed.query)
                _room = _normalize_room_app_jid((_rqs.get("room") or [""])[0])
                if not _room:
                    return self.send_json({"error": "bad_room"}, 400)
                _rme = ""
                try:
                    _rme = self._me_user_bare() or ""
                except Exception:
                    _rme = ""
                _rrole = _room_app_role(_rme, _room) if _rme else ""
                _ruid = _rme or catalog_valid_user((_rqs.get("user_id") or [""])[0])
                _rdata = catalog_room_apps(
                    _room, viewer_uid=_ruid,
                    can_manage=_rrole in ("owner", "admin"),
                    can_manage_widgets=(_rrole == "owner"))
                if _rdata is None:
                    return self.send_json({"error": "bad_room"}, 400)
                return self.send_json(_rdata)

            if path == "/api/v1/widgets":
                if not _rate_hit("widgets_list", self.client_ip(), 60, 60):
                    return self.send_json({"error": "rate_limited"}, 429)
                _wqs = urllib.parse.parse_qs(parsed.query)
                def _wq(name, default=""):
                    return (_wqs.get(name) or [default])[0].strip()
                try:
                    _wlimit = max(1, min(int(_wq("limit", "20") or 20), 100))
                    _woffset = max(0, int(_wq("offset", "0") or 0))
                except ValueError:
                    _wlimit, _woffset = 20, 0
                _wuid = self._catalog_viewer_uid(_wqs)
                _winst = None
                if _wq("installed") == "true":
                    # Без подтверждённой личности список установок пуст,
                    # а не «весь каталог».
                    _winst = _wuid or "__unauthenticated__@localhost"
                self.send_json(catalog_list(
                    item_type="widget",
                    category=_wq("category") or None,
                    q=_wq("q") or None,
                    sort=_wq("sort", "default") or "default",
                    limit=_wlimit,
                    offset=_woffset,
                    installed_for=_winst,
                    viewer_for=_wuid,
                    miniapp_id=_wq("miniapp_id") or None,
                    widget_kind=_wq("kind") or None,
                ))
                return
            if path == "/api/v1/widgets/mine":
                if not _rate_hit("widgets_mine", self.client_ip(), 30, 60):
                    return self.send_json({"error": "rate_limited"}, 429)
                _wqs = urllib.parse.parse_qs(parsed.query)
                _wuid, _werr = self._miniapp_uid(legacy_apps=("botfather_app",))
                if _werr:
                    return self.send_json({"error": _werr}, 401 if _werr == "bad_signature" else 400)
                _witems, _werr = submissions.list_mine(_wuid, item_type="widget")
                if _werr:
                    return self.send_json({"error": _werr}, _miniapp_error_code(_werr))
                return self.send_json({"ok": True, "items": _witems})
            _wg = re.fullmatch(r"/api/v1/widgets/([a-z0-9_]+)(/comments|/status)?", path)
            if _wg:
                if _wg.group(2) == "/comments":
                    if not _rate_hit("widget_comments", self.client_ip(), 120, 60):
                        return self.send_json({"error": "rate_limited"}, 429)
                    _wqs = urllib.parse.parse_qs(parsed.query)
                    try:
                        _wcl = max(1, min(int((_wqs.get("limit") or ["20"])[0] or 20), 100))
                        _wco = max(0, int((_wqs.get("offset") or ["0"])[0] or 0))
                    except ValueError:
                        _wcl, _wco = 20, 0
                    _wpage, _wtot = catalog_get_comments(_wg.group(1), limit=_wcl, offset=_wco)
                    return self.send_json({"comments": _wpage, "total": _wtot, "limit": _wcl, "offset": _wco})
                if _wg.group(2) == "/status":
                    if not _rate_hit("widgets_status", self.client_ip(), 30, 60):
                        return self.send_json({"error": "rate_limited"}, 429)
                    _wqs = urllib.parse.parse_qs(parsed.query)
                    _wuid, _werr = self._miniapp_uid(legacy_apps=("botfather_app",))
                    if _werr:
                        return self.send_json({"error": _werr}, 401 if _werr == "bad_signature" else 400)
                    _wst, _werr = submissions.item_status(_wuid, _wg.group(1))
                    if _werr:
                        return self.send_json({"error": _werr}, _miniapp_error_code(_werr))
                    return self.send_json({"ok": True, "status": _wst})
                if not _rate_hit("widget_get", self.client_ip(), 120, 60):
                    return self.send_json({"error": "rate_limited"}, 429)
                _wqs = urllib.parse.parse_qs(parsed.query)
                _wuid = self._catalog_viewer_uid(_wqs)
                _wdata = catalog_widget_get(_wg.group(1), user_id=_wuid)
                if _wdata is None:
                    return self.send_json({"error": "not_found"}, 404)
                return self.send_json(_wdata)

            if path == "/api/v1/catalog":
                if not _rate_hit("catalog_list", self.client_ip(), 60, 60):
                    return self.send_json({"error": "rate_limited"}, 429)
                qs = urllib.parse.parse_qs(parsed.query)
                def _cq(name, default=""):
                    return (qs.get(name) or [default])[0].strip()
                try:
                    _limit = max(1, min(int(_cq("limit", "20") or 20), 100))
                    _offset = max(0, int(_cq("offset", "0") or 0))
                except ValueError:
                    _limit, _offset = 20, 0
                _viewer_for = self._catalog_viewer_uid(qs)
                _installed_for = None
                if _cq("installed") == "true":
                    _installed_for = _viewer_for or "__unauthenticated__@localhost"
                _sort = _cq("sort", "default") or "default"
                _shelf = _cq("shelf").lower()
                _recommended = (_cq("recommended") == "true") or None
                # shelf — удобный алиас для клиентских полок каталога
                if _shelf == "recommended":
                    _recommended = True
                    if _sort == "default":
                        _sort = "popular"
                elif _shelf == "popular":
                    _sort = "popular"
                elif _shelf == "trending":
                    _sort = "trending"
                elif _shelf == "new":
                    _sort = "new"
                self.send_json(catalog_list(
                    item_type=_cq("type") or None,
                    category=_cq("category") or None,
                    q=_cq("q") or None,
                    sort=_sort,
                    limit=_limit,
                    offset=_offset,
                    installed_for=_installed_for,
                    recommended=_recommended,
                    viewer_for=_viewer_for,
                ))
                return
            if path == "/api/v1/catalog/categories":
                if not _rate_hit("catalog_categories", self.client_ip(), 60, 60):
                    return self.send_json({"error": "rate_limited"}, 429)
                self.send_json({"categories": catalog_categories()})
                return

            if path == "/api/v1/catalog/admin/reports":
                # Админ-просмотр жалоб (требует admin-сессии; не в allowlist).
                qs = urllib.parse.parse_qs(parsed.query)
                _status = (qs.get("status", [""])[0] or "").strip()
                try:
                    _limit = int((qs.get("limit", ["50"])[0] or "50"))
                    _offset = int((qs.get("offset", ["0"])[0] or "0"))
                except (TypeError, ValueError):
                    _limit, _offset = 50, 0
                self.send_json(catalog_admin_reports(status=_status, limit=_limit, offset=_offset))
                return

            # --- BotFather bot moderation (admin-only): новые боты ждут
            # одобрения, после чего владелец может публиковать их в каталоге.
            if path == "/api/v1/botfather/admin/queue":
                _bmqs = urllib.parse.parse_qs(parsed.query)
                def _bq(name, default=""):
                    return (_bmqs.get(name) or [default])[0].strip()
                try:
                    _bmlimit = max(1, min(int(_bq("limit", "50") or 50), 200))
                    _bmoffset = max(0, int(_bq("offset", "0") or 0))
                except ValueError:
                    _bmlimit, _bmoffset = 50, 0
                return self.send_json(bot_moderation.list_bots(
                    status=_bq("status", "pending"),
                    q=_bq("q") or None,
                    limit=_bmlimit,
                    offset=_bmoffset,
                ))
            if path == "/api/v1/botfather/admin/metrics":
                return self.send_json(bot_moderation.metrics())
            _bmq = re.fullmatch(r"/api/v1/botfather/admin/queue/([a-z0-9_]+)", path)
            if _bmq:
                _entry, _err = bot_moderation.get_bot(_bmq.group(1))
                if _err:
                    return self.send_json({"error": _err}, _miniapp_error_code(_err))
                return self.send_json({"ok": True, "entry": _entry})

            # --- Catalog v1 moderation (P1): admin-only, NOT in the allowlist —
            # _check_auth above already enforced the admin session (+ role gate).
            if path == "/api/v1/catalog/admin/queue":
                qs = urllib.parse.parse_qs(parsed.query)
                def _qm(name, default=""):
                    return (qs.get(name) or [default])[0].strip()
                try:
                    _limit = max(1, min(int(_qm("limit", "50") or 50), 200))
                    _offset = max(0, int(_qm("offset", "0") or 0))
                except ValueError:
                    _limit, _offset = 50, 0
                _qstatus = _qm("status", "pending")
                if _qstatus == "all":
                    _qstatus = ""
                return self.send_json(submissions.queue_list(
                    kind=_qm("kind") or None,
                    status=_qstatus,
                    item_type=_qm("type") or None,
                    category=_qm("category") or None,
                    q=_qm("q") or None,
                    limit=_limit,
                    offset=_offset,
                ))
            _qg = re.fullmatch(r"/api/v1/catalog/admin/queue/([A-Za-z0-9_-]+)", path)
            if _qg:
                _entry, _err = submissions.queue_get(_qg.group(1))
                if _err:
                    return self.send_json({"error": _err}, _miniapp_error_code(_err))
                return self.send_json({"ok": True, "entry": _entry})
            if path == "/api/v1/catalog/admin/items":
                qs = urllib.parse.parse_qs(parsed.query)
                def _qi(name, default=""):
                    return (qs.get(name) or [default])[0].strip()
                try:
                    _limit = max(1, min(int(_qi("limit", "50") or 50), 200))
                    _offset = max(0, int(_qi("offset", "0") or 0))
                except ValueError:
                    _limit, _offset = 50, 0
                return self.send_json(submissions.list_items(
                    status=_qi("status") or None,
                    item_type=_qi("type") or None,
                    q=_qi("q") or None,
                    limit=_limit,
                    offset=_offset,
                ))
            if path == "/api/v1/catalog/admin/log":
                qs = urllib.parse.parse_qs(parsed.query)
                def _qn(name, default=""):
                    return (qs.get(name) or [default])[0].strip()
                try:
                    _limit = max(1, min(int(_qn("limit", "50") or 50), 200))
                    _offset = max(0, int(_qn("offset", "0") or 0))
                except ValueError:
                    _limit, _offset = 50, 0
                return self.send_json(submissions.log_list(limit=_limit, offset=_offset))
            if path == "/api/v1/catalog/admin/appeals":
                qs = urllib.parse.parse_qs(parsed.query)
                def _qp(name, default=""):
                    return (qs.get(name) or [default])[0].strip()
                try:
                    _limit = max(1, min(int(_qp("limit", "50") or 50), 200))
                    _offset = max(0, int(_qp("offset", "0") or 0))
                except ValueError:
                    _limit, _offset = 50, 0
                return self.send_json(submissions.list_appeals(
                    status=_qp("status", "open") or "open",
                    limit=_limit,
                    offset=_offset,
                ))

            if path == "/api/v1/catalog/admin/metrics":
                # P4.2: сводные метрики модерации (read-only).
                return self.send_json(submissions.moderation_metrics())

            # --- BotFather mini app (P3): owner-scoped GET. Подписанный
            # initData приходит в query (см. _miniapp_uid).
            if (path in ("/api/v1/botfather/bots", "/api/v1/botfather/apps", "/api/v1/botfather/widgets",
                         "/api/v1/botfather/miniapps")
                    or re.fullmatch(r"/api/v1/botfather/bots/[a-z0-9_]+(/token|/photo)?", path)
                    or re.fullmatch(r"/api/v1/botfather/miniapps/[a-z0-9_]+/photo", path)):
                if not _rate_hit("botfather_get", self.client_ip(), 60, 60):
                    return self.send_json({"error": "rate_limited"}, 429)
                _bqs = urllib.parse.parse_qs(parsed.query)
                _uid, _uerr = self._miniapp_uid(legacy_apps=("botfather_app",))
                if _uerr:
                    return self.send_json({"error": _uerr}, 401 if _uerr == "bad_signature" else 400)
                if path == "/api/v1/botfather/bots":
                    return self.send_json(botfather_api.list_bots(_uid))
                if path == "/api/v1/botfather/miniapps":
                    _res, _err = botfather_api.list_miniapps(_uid)
                    if _err:
                        return self.send_json({"error": _err}, _miniapp_error_code(_err))
                    return self.send_json(_res)
                _bphoto = re.fullmatch(r"/api/v1/botfather/bots/([a-z0-9_]+)/photo", path)
                if _bphoto:
                    _got, _err = botfather_api.bot_photo(_uid, _bphoto.group(1))
                    if _err:
                        return self.send_json({"error": _err}, _miniapp_error_code(_err))
                    return self.send_image(_got[0], _got[1], "private, max-age=300")
                _mphoto = re.fullmatch(r"/api/v1/botfather/miniapps/([a-z0-9_]+)/photo", path)
                if _mphoto:
                    _got, _err = botfather_api.miniapp_photo(_uid, _mphoto.group(1))
                    if _err:
                        return self.send_json({"error": _err}, _miniapp_error_code(_err))
                    return self.send_image(_got[0], _got[1], "private, max-age=300")
                if path == "/api/v1/botfather/apps":
                    _items, _err = submissions.list_mine(_uid)
                    if _err:
                        return self.send_json({"error": _err}, _miniapp_error_code(_err))
                    return self.send_json({"ok": True, "items": _items})
                if path == "/api/v1/botfather/widgets":
                    _items, _err = submissions.list_mine(_uid, item_type="widget")
                    if _err:
                        return self.send_json({"error": _err}, _miniapp_error_code(_err))
                    return self.send_json({"ok": True, "items": _items})
                _bg = re.fullmatch(r"/api/v1/botfather/bots/([a-z0-9_]+)(/token)?", path)
                if _bg.group(2):
                    _res, _err = botfather_api.bot_token(_uid, _bg.group(1), reissue=False)
                    if _err:
                        return self.send_json({"error": _err}, _miniapp_error_code(_err))
                    return self.send_json(_res)
                _res, _err = botfather_api.get_bot(_uid, _bg.group(1))
                if _err:
                    return self.send_json({"error": _err}, _miniapp_error_code(_err))
                return self.send_json({"bot": _res})

            # --- Catalog v1 miniapps (P1): owner-scoped GET, self-authenticated.
            if path == "/api/v1/miniapps/mine":
                if not _rate_hit("miniapps_mine", self.client_ip(), 30, 60):
                    return self.send_json({"error": "rate_limited"}, 429)
                _qs = urllib.parse.parse_qs(parsed.query)
                _uid, _uerr = self._miniapp_uid(legacy_apps=("botfather_app",))
                if _uerr:
                    return self.send_json({"error": _uerr}, 401 if _uerr == "bad_signature" else 400)
                _items, _err = submissions.list_mine(_uid)
                if _err:
                    return self.send_json({"error": _err}, _miniapp_error_code(_err))
                return self.send_json({"ok": True, "items": _items})
            _msg = re.fullmatch(r"/api/v1/miniapps/([a-z0-9_]+)/status", path)
            if _msg:
                if not _rate_hit("miniapps_status", self.client_ip(), 30, 60):
                    return self.send_json({"error": "rate_limited"}, 429)
                _qs = urllib.parse.parse_qs(parsed.query)
                _uid, _uerr = self._miniapp_uid(legacy_apps=("botfather_app",))
                if _uerr:
                    return self.send_json({"error": _uerr}, 401 if _uerr == "bad_signature" else 400)
                _st, _err = submissions.item_status(_uid, _msg.group(1))
                if _err:
                    return self.send_json({"error": _err}, _miniapp_error_code(_err))
                return self.send_json({"ok": True, "status": _st})

            if path == "/api/mail/status":
                if not _rate_hit("mail_admin", self.client_ip(), 120, 60):
                    return self.send_json({"error": "rate_limited"}, 429)
                return self.send_json(mail_admin.status())
            if path == "/api/mail/mailboxes":
                if not _rate_hit("mail_admin", self.client_ip(), 120, 60):
                    return self.send_json({"error": "rate_limited"}, 429)
                return self.send_json(mail_admin.list_mailboxes())

            _cg = re.fullmatch(r"/api/v1/catalog/([a-z0-9_]+)(/comments)?", path)
            if _cg:
                if _cg.group(2):
                    if not _rate_hit("catalog_comments", self.client_ip(), 120, 60):
                        return self.send_json({"error": "rate_limited"}, 429)
                    qs = urllib.parse.parse_qs(parsed.query)
                    def _cqc(name, default=""):
                        return (qs.get(name) or [default])[0]
                    try:
                        _cl = max(1, min(int(_cqc("limit", "20") or 20), 100))
                        _co = max(0, int(_cqc("offset", "0") or 0))
                    except ValueError:
                        _cl, _co = 20, 0
                    _page, _total = catalog_get_comments(_cg.group(1), limit=_cl, offset=_co)
                    self.send_json({"comments": _page, "total": _total, "limit": _cl, "offset": _co})
                    return
                if not _rate_hit("catalog_get", self.client_ip(), 120, 60):
                    return self.send_json({"error": "rate_limited"}, 429)
                _qsx = urllib.parse.parse_qs(parsed.query)
                _uidx = self._catalog_viewer_uid(_qsx)
                _data = catalog_get(_cg.group(1), user_id=_uidx)
                if _data is None:
                    return self.send_json({"error": "not_found"}, 404)
                self.send_json(_data)
                return
            elif path.startswith("/api/"): self.send_json({"error":"not_found","path":path},404)
            elif _is_link_page(path): self.serve_link_page()
            elif SERVE_STATIC: self.serve_static(path)
            else: self.send_json({"error":"not_found","path":path},404)
        except Exception as e: self.send_json({"error": str(e)},500)

    def read_json(self):
        n = int(self.headers.get("Content-Length", "0") or "0")
        if n < 0 or n > MAX_JSON_BODY:
            raise ValueError("body_too_large")
        try:
            raw = self.rfile.read(n) if n > 0 else b""
            return json.loads(raw.decode("utf-8") or "{}")
        except Exception:
            return {}

    def audit(self, action, target="", result="ok", details="", user=None):
        ip = self.client_ip()
        if user is None:
            _token, sess = self._auth_session()
            user = (sess or {}).get("user") or ""
        audit_write(action, target, result, ip, user, details)
        print(json.dumps({"time": int(time.time()*1000), "action": action, "target": target,
                          "ip": ip, "user": user, "result": result}, ensure_ascii=False), flush=True)
        try:
            alert_panel_action(action, target, result, details)
        except Exception:
            pass

    def do_POST(self):
        parsed = urllib.parse.urlparse(self.path); path = parsed.path.rstrip("/")
        # Виджеты отключены в базовой версии продукта: публичный API закрыт.
        if path.startswith("/api/v1/widgets") or path == "/api/v1/botfather/widgets":
            return self.send_json({"error": "widgets_disabled"}, 410)

        # File upload: raw body (not JSON), larger limit, auth required.
        if path == "/api/files/upload":
            if not self._check_auth("POST", path):
                return
            try:
                n = int(self.headers.get("Content-Length", "0") or "0")
            except Exception:
                n = 0
            if n <= 0:
                return self.send_json({"error": "empty"}, 400)
            if n > MAX_UPLOAD_SIZE:
                return self.send_json({"error": "too_large", "limit": MAX_UPLOAD_SIZE}, 413)
            raw = self.rfile.read(n)
            # filename from query ?name=... or header X-Filename
            qs = urllib.parse.parse_qs(parsed.query)
            fname = (qs.get("name") or [""])[0] or self.headers.get("X-Filename") or "upload.bin"
            fname = urllib.parse.unquote(fname)
            try:
                result = save_upload(fname, raw)
            except ValueError as e:
                code = 413 if str(e) == "too_large" else 400
                return self.send_json({"error": str(e)}, code)
            except Exception as e:
                return self.send_json({"error": "upload_failed", "detail": str(e)[:200]}, 500)
            self.audit("file.upload", result.get("name",""), details="size=" + str(result.get("size",0)))
            return self.send_json(result)

        try:
            body = self.read_json()
        except ValueError:
            return self.send_json({"error": "body_too_large"}, 413)
        try:
            if path in ("/api/metrics/client", "/api/admin/metrics/client"):
                # 11.5.2: auth required + rate limit (aggregates only, but protect endpoint).
                if not _rate_hit("metrics_client", self.client_ip(), 30, 60):
                    return self.send_json({"error": "rate_limited"}, 429)
                # Preferred for app background ingest: dedicated token (no admin CSRF/session).
                ingest_token = (os.environ.get("METRICS_INGEST_TOKEN") or "").strip()
                auth = (self.headers.get("Authorization") or "").strip()
                x_token = (self.headers.get("X-Metrics-Token") or "").strip()
                token_ok = False
                if ingest_token:
                    if x_token:
                        try:
                            token_ok = secrets.compare_digest(x_token, ingest_token)
                        except Exception:
                            token_ok = False
                    elif auth.lower().startswith("bearer "):
                        try:
                            token_ok = secrets.compare_digest(auth[7:].strip(), ingest_token)
                        except Exception:
                            token_ok = False
                if token_ok:
                    result = ingest_client_metrics(body if isinstance(body, dict) else {})
                    code = 200 if result.get("ok") else 400
                    return self.send_json(result, code)
                # Fallback: admin session + CSRF.
                if not self._check_auth("POST", path):
                    return
                result = ingest_client_metrics(body if isinstance(body, dict) else {})
                code = 200 if result.get("ok") else 400
                return self.send_json(result, code)
            if path == "/api/files/delete":
                if not self._check_auth("POST", path):
                    return
                name = (body.get("name") or body.get("file") or "").strip()
                if not name:
                    return self.send_json({"error": "bad_name"}, 400)
                ok = delete_file(name)
                if not ok:
                    return self.send_json({"error": "not_found"}, 404)
                self.audit("file.delete", name)
                return self.send_json({"ok": True, "name": name})
            if path == "/api/tickets":
                if not self._check_auth("POST", path):
                    return
                subject = (body.get("subject") or "").strip()
                message = (body.get("message") or body.get("text") or "").strip()
                jid = (body.get("jid") or "").strip() or "panel"
                if not subject:
                    return self.send_json({"error": "subject_required"}, 400)
                tid = ticket_create(jid, subject, is_anon=False, response=message or None)
                if not tid:
                    return self.send_json({"error": "create_failed"}, 500)
                self.audit("ticket.create", str(tid), details=subject[:120])
                return self.send_json({"ok": True, "ticket": str(tid)})
            _ticket_parts = [x for x in path.split("/") if x]
            if len(_ticket_parts) == 4 and _ticket_parts[:2] == ["api", "tickets"] and _ticket_parts[3] == "status":
                if not self._check_auth("POST", path):
                    return
                _ticket_id = urllib.parse.unquote(_ticket_parts[2] or "").strip()
                _status = (body.get("status") or "in_progress").strip().lower()
                _response = (body.get("response") or body.get("answer") or "").strip()
                valid_statuses = {"open", "in_progress", "resolved", "closed"}
                if _status not in valid_statuses:
                    _status = "in_progress"
                success = ticket_answer(_ticket_id, _response, _status)
                if success:
                    self.audit("ticket.status", str(_ticket_id), details="status=" + _status)
                    return self.send_json({"ok": True, "ticket": str(_ticket_id), "status": _status})
                return self.send_json({"error": "ticket_not_found"}, 404)
            if path == "/api/login":
                ip = self.client_ip()
                username = (body.get("username") or body.get("user") or "").strip()
                password = body.get("password") or ""
                if _rate_limited(ip):
                    self.audit("admin.login_blocked", username[:32], result="failed", details="rate_limited", user=username[:120])
                    try: alert_failed_login_burst(ip, username[:32])
                    except Exception: pass
                    try: alert_login_failed(username[:32], ip, "rate_limited")
                    except Exception: pass
                    return self.send_json({"error": "rate_limited"}, 429)
                _record_attempt(ip)
                if not ADMIN_PASSWORD and not _load_admin_accounts():
                    self.audit("admin.login_failed", username[:32], result="failed", details="admin_password_not_set", user=username[:120])
                    try: alert_login_failed(username[:32], ip, "admin_password_not_set")
                    except Exception: pass
                    return self.send_json({"error": "admin_password_not_set"}, 503)
                account = _admin_account(username)
                if account is not None and account["check"](password):
                    if account["totp_enabled"] and account["totp_secret"]:
                        pending = secrets.token_urlsafe(32)
                        with _auth_lock:
                            _pending_logins[pending] = {
                                "user": account["user"], "role": account["role"],
                                "expires": time.time() + 300,
                            }
                        self.audit("admin.login_totp_pending", account["user"], user=account["user"])
                        return self.send_json({"ok": False, "totpRequired": True, "pendingToken": pending})
                    token, csrf = _new_session(account["user"], ip=ip, ua=self.headers.get("User-Agent", ""), role=account["role"])
                    body = json.dumps({"ok": True, "user": account["user"], "role": account["role"], "csrfToken": csrf}, ensure_ascii=False).encode()
                    self.send_response(200); self.send_header("Content-Type","application/json; charset=utf-8")
                    self.send_header("Cache-Control","no-store"); self.send_header("Content-Length",str(len(body)))
                    self.send_header("Set-Cookie", self._set_session_cookie(token, SESSION_TTL)); self.end_headers(); self.wfile.write(body)
                    self.audit("admin.login", account["user"], user=account["user"])
                    try: alert_login_success(account["user"], ip, account.get("role", "admin"), totp=False)
                    except Exception: pass
                    return
                self.audit("admin.login_failed", username[:32], result="failed", details="invalid_credentials", user=username[:120])
                try: alert_login_failed(username[:32], ip, "invalid_credentials")
                except Exception: pass
                return self.send_json({"error": "invalid_credentials"}, 401)
            if path == "/api/login/totp":
                ip = self.client_ip()
                pending_token = str(body.get("pendingToken") or "")
                code = str(body.get("code") or "")
                if _rate_limited(ip):
                    self.audit("admin.login_blocked", "", result="failed", details="rate_limited_totp")
                    try: alert_login_failed("", ip, "rate_limited")
                    except Exception: pass
                    return self.send_json({"error": "rate_limited"}, 429)
                _record_attempt(ip)
                with _auth_lock:
                    pend = _pending_logins.pop(pending_token, None) if pending_token else None
                if not pend or pend.get("expires", 0) < time.time():
                    try: alert_login_failed((pend or {}).get("user", ""), ip, "totp_expired")
                    except Exception: pass
                    return self.send_json({"error": "totp_expired"}, 401)
                account = _admin_account(pend.get("user") or "")
                if account is None or not account["totp_enabled"] or not account["totp_secret"]:
                    return self.send_json({"error": "totp_unavailable"}, 403)
                counter = _totp_verify(account["totp_secret"], code, account["totp_last"])
                if counter < 0:
                    self.audit("admin.login_totp_failed", account["user"], result="failed", user=account["user"])
                    try: alert_login_failed(account["user"], ip, "invalid_totp")
                    except Exception: pass
                    return self.send_json({"error": "invalid_totp"}, 401)
                try:
                    users = _load_admin_accounts()
                    ent = users.get(account["user"])
                    if not isinstance(ent, dict):
                        ent = {}
                    ent["totp_last_counter"] = counter
                    users[account["user"]] = ent
                    _save_admin_accounts(users)
                except Exception:
                    pass
                token, csrf = _new_session(account["user"], ip=ip, ua=self.headers.get("User-Agent", ""), role=account["role"])
                body = json.dumps({"ok": True, "user": account["user"], "role": account["role"], "csrfToken": csrf}, ensure_ascii=False).encode()
                self.send_response(200); self.send_header("Content-Type","application/json; charset=utf-8")
                self.send_header("Cache-Control","no-store"); self.send_header("Content-Length",str(len(body)))
                self.send_header("Set-Cookie", self._set_session_cookie(token, SESSION_TTL)); self.end_headers(); self.wfile.write(body)
                self.audit("admin.login", account["user"], user=account["user"])
                try: alert_login_success(account["user"], ip, account.get("role", "admin"), totp=True)
                except Exception: pass
                return
            if path == "/api/logout":
                token, _sess = self._auth_session()
                self.audit("admin.logout", (_sess or {}).get("user") or "", user=(_sess or {}).get("user") or "")
                _drop_session(token)
                body = json.dumps({"ok": True}).encode()
                self.send_response(200); self.send_header("Content-Type","application/json; charset=utf-8")
                self.send_header("Cache-Control","no-store"); self.send_header("Content-Length",str(len(body)))
                self.send_header("Set-Cookie", self._set_session_cookie("", 0)); self.end_headers(); self.wfile.write(body); return
            if not self._check_auth("POST", path):
                return
            if path.startswith("/api/me/spaces/") and not _rate_hit(
                    "me_spaces_action", self.client_ip(), 60, 60):
                return self.send_json({"error": "rate_limited"}, 429)

            if path.startswith("/api/me/bridge/matrix/"):
                if not _rate_hit("me_bridge_post", self.client_ip(), 30, 60):
                    return self.send_json({"error": "rate_limited"}, 429)
                _me, _uerr = self._bridge_uid(body)
                if _uerr:
                    return self.send_json({"error": _uerr}, 401)
                action = path.rstrip('/').split('/')[-1]
                _b = body if isinstance(body, dict) else {}
                if action == 'start':
                    payload, status = bridge_api.matrix_start(_me, _b)
                elif action == 'password':
                    payload, status = bridge_api.matrix_password(
                        _me,
                        str(_b.get('password') or ''),
                        homeserver=str(_b.get('homeserver') or _b.get('homeserver_url') or ''),
                        username=str(_b.get('username') or _b.get('user') or ''),
                    )
                elif action == 'select':
                    payload, status = bridge_api.matrix_select(_me, _b)
                elif action == 'sync':
                    payload, status = bridge_api.matrix_sync(_me, _b)
                elif action == 'disconnect':
                    payload, status = bridge_api.matrix_disconnect(_me, _b)
                else:
                    payload, status = {"ok": False, "error": "not_found"}, 404
                return self.send_json(payload, status)

            if path.startswith("/api/me/bridge/telegram/"):
                if not _rate_hit("me_bridge_post", self.client_ip(), 30, 60):
                    return self.send_json({"error": "rate_limited"}, 429)
                _me, _uerr = self._bridge_uid(body)
                if _uerr:
                    return self.send_json({"error": _uerr}, 401)
                action = path.rstrip('/').split('/')[-1]
                _b = body if isinstance(body, dict) else {}
                if action == 'start':
                    payload, status = bridge_api.telegram_start(_me, _b)
                elif action == 'code':
                    payload, status = bridge_api.telegram_code(
                        _me,
                        str(_b.get('code') or ''),
                        password=str(_b.get('password') or ''),
                        code_hash=str(_b.get('code_hash') or ''),
                    )
                elif action == 'password':
                    payload, status = bridge_api.telegram_password(
                        _me,
                        str(_b.get('password') or ''),
                        code_hash=str(_b.get('code_hash') or ''),
                    )
                elif action == 'select':
                    payload, status = bridge_api.telegram_select(_me, _b)
                elif action == 'sync':
                    payload, status = bridge_api.telegram_sync(_me, _b)
                elif action == 'disconnect':
                    payload, status = bridge_api.telegram_disconnect(_me, _b)
                elif action == 'join':
                    payload, status = bridge_api.telegram_join(_me, _b)
                elif action == 'leave':
                    payload, status = bridge_api.telegram_leave(_me, _b)
                elif action == 'create':
                    payload, status = bridge_api.telegram_create(_me, _b)
                else:
                    payload, status = {"ok": False, "error": "not_found"}, 404
                return self.send_json(payload, status)
            if path == "/api/me/spaces":
                if not _rate_hit("me_spaces_post", self.client_ip(), 30, 60):
                    return self.send_json({"error": "rate_limited"}, 429)
                _me = self._me_user_bare()
                if not _me:
                    return self.send_json({"error": "unauthorized"}, 401)
                _space, _err, _invite = upsert_space(_me, body)
                if _err:
                    return self.send_json({"error": _err}, 409 if _err == "slug_taken" else 400)
                return self.send_json({"space": _space, "inviteToken": _invite or ""})
            if path == "/api/me/spaces/photo":
                if not _rate_hit("me_space_photo_set", self.client_ip(), 30, 60):
                    return self.send_json({"error": "rate_limited"}, 429)
                _me = self._me_user_bare()
                if not _me:
                    return self.send_json({"error": "unauthorized"}, 401)
                _space, _err = set_space_photo(_me, body.get("slug"),
                                               body.get("data"), body.get("mime"))
                if _err:
                    _code = {"forbidden": 403, "not_found": 404,
                             "photo_too_large": 413}.get(_err, 400)
                    return self.send_json({"error": _err}, _code)
                return self.send_json({"space": _space})
            if path == "/api/me/spaces/join":
                if not _rate_hit("me_spaces_join", self.client_ip(), 30, 60):
                    return self.send_json({"error": "rate_limited"}, 429)
                _me = self._me_user_bare()
                if not _me:
                    return self.send_json({"error": "unauthorized"}, 401)
                _space, _err = join_space(_me, body.get("slug"), body.get("token"))
                if _err:
                    _code = 404 if _err == "not_found" else 403 if _err == "banned" else 400
                    return self.send_json({"error": _err}, _code)
                return self.send_json({"space": _space,
                                       "pending": bool((_space or {}).get("pending"))})
            if path == "/api/me/spaces/rotate-token":
                _me = self._me_user_bare()
                if not _me:
                    return self.send_json({"error": "unauthorized"}, 401)
                _space, _token = rotate_invite(_me, body.get("slug"))
                if _token == "forbidden": return self.send_json({"error": _token}, 403)
                if _token: return self.send_json({"space": _space, "inviteToken": _token})
                return self.send_json({"error": _token or "not_found"}, 404)
            if path == "/api/me/spaces/leave":
                _me = self._me_user_bare()
                if not _me:
                    return self.send_json({"error": "unauthorized"}, 401)
                _res, _err = leave_space(_me, body.get("slug"))
                if _err:
                    return self.send_json({"error": _err}, 409 if _err == "owner_cannot_leave" else 404)
                return self.send_json({"ok": True})
            if path == "/api/me/spaces/delete":
                _me = self._me_user_bare()
                if not _me:
                    return self.send_json({"error": "unauthorized"}, 401)
                _res, _err = remove_space(_me, body.get("slug"))
                if _err:
                    return self.send_json({"error": _err}, 403 if _err == "forbidden" else 404)
                return self.send_json({"ok": True})
            if path == "/api/me/spaces/members/role":
                _me = self._me_user_bare()
                if not _me:
                    return self.send_json({"error": "unauthorized"}, 401)
                _space, _err = update_member_role(_me, body.get("slug"),
                                                  body.get("member"), body.get("role"))
                if _err:
                    _code = {"forbidden": 403, "not_found": 404, "not_member": 404,
                             "cannot_change_owner": 409}.get(_err, 400)
                    return self.send_json({"error": _err}, _code)
                return self.send_json({"space": _space})
            if path == "/api/me/spaces/members/remove":
                _me = self._me_user_bare()
                if not _me:
                    return self.send_json({"error": "unauthorized"}, 401)
                _space, _err = remove_member(_me, body.get("slug"), body.get("member"))
                if _err:
                    _code = {"forbidden": 403, "not_found": 404, "not_member": 404,
                             "cannot_remove_owner": 409}.get(_err, 400)
                    return self.send_json({"error": _err}, _code)
                return self.send_json({"space": _space})
            if path == "/api/me/spaces/members/ban":
                _me = self._me_user_bare()
                if not _me:
                    return self.send_json({"error": "unauthorized"}, 401)
                _space, _err = ban_member(_me, body.get("slug"), body.get("member"))
                if _err:
                    _code = {"forbidden": 403, "not_found": 404,
                             "cannot_ban_owner": 409, "cannot_ban_self": 409}.get(_err, 400)
                    return self.send_json({"error": _err}, _code)
                return self.send_json({"space": _space})
            if path == "/api/me/spaces/members/unban":
                _me = self._me_user_bare()
                if not _me:
                    return self.send_json({"error": "unauthorized"}, 401)
                _space, _err = unban_member(_me, body.get("slug"), body.get("member"))
                if _err:
                    _code = {"forbidden": 403, "not_found": 404,
                             "not_banned": 404}.get(_err, 400)
                    return self.send_json({"error": _err}, _code)
                return self.send_json({"space": _space})
            if path == "/api/me/spaces/transfer":
                _me = self._me_user_bare()
                if not _me:
                    return self.send_json({"error": "unauthorized"}, 401)
                _space, _err = transfer_ownership(_me, body.get("slug"), body.get("member"))
                if _err:
                    _code = {"forbidden": 403, "not_found": 404, "not_member": 404,
                             "already_owner": 409}.get(_err, 400)
                    return self.send_json({"error": _err}, _code)
                return self.send_json({"space": _space})
            if path == "/api/me/spaces/invites/create":
                _me = self._me_user_bare()
                if not _me:
                    return self.send_json({"error": "unauthorized"}, 401)
                _space, _token, _err = create_invite(
                    _me, body.get("slug"), body.get("expiresInHours"), body.get("maxUses"))
                if _err:
                    _code = {"forbidden": 403, "not_found": 404,
                             "not_private": 409, "too_many_invites": 409}.get(_err, 400)
                    return self.send_json({"error": _err}, _code)
                return self.send_json({"space": _space, "inviteToken": _token})
            if path == "/api/me/spaces/invites/revoke":
                _me = self._me_user_bare()
                if not _me:
                    return self.send_json({"error": "unauthorized"}, 401)
                _space, _err = revoke_invite(_me, body.get("slug"), body.get("invite"))
                if _err:
                    _code = {"forbidden": 403, "not_found": 404}.get(_err, 400)
                    return self.send_json({"error": _err}, _code)
                return self.send_json({"space": _space})
            if path == "/api/me/spaces/requests/approve":
                _me = self._me_user_bare()
                if not _me:
                    return self.send_json({"error": "unauthorized"}, 401)
                _space, _err = approve_join_request(_me, body.get("slug"), body.get("member"))
                if _err:
                    _code = {"forbidden": 403, "not_found": 404,
                             "not_requested": 404}.get(_err, 400)
                    return self.send_json({"error": _err}, _code)
                return self.send_json({"space": _space})
            if path == "/api/me/spaces/requests/reject":
                _me = self._me_user_bare()
                if not _me:
                    return self.send_json({"error": "unauthorized"}, 401)
                _space, _err = reject_join_request(_me, body.get("slug"), body.get("member"))
                if _err:
                    _code = {"forbidden": 403, "not_found": 404,
                             "not_requested": 404}.get(_err, 400)
                    return self.send_json({"error": _err}, _code)
                return self.send_json({"space": _space})
            if path in ("/api/auth/login/check", "/api/auth/login/verify"):
                _ip = self.client_ip()
                if not _rate_hit("auth_login_2fa", _ip, 60, 300):
                    return self.send_json({"error": "rate_limited"}, 429)
                _u = body.get("username")
                _pw = body.get("password")
                if path == "/api/auth/login/check":
                    _res, _err = account_security.check_login_password(_u, _pw, _ip)
                else:
                    _res, _err = account_security.verify_login_totp(_u, _pw, body.get("code"), _ip)
                if _err:
                    _code = {"rate_limited": 429, "totp_unavailable": 503}.get(_err, 401)
                    return self.send_json({"error": _err}, _code)
                return self.send_json(_res)
            if path == "/api/auth/password/forgot":
                _res, _err = account_security.forgot_password(body.get("identifier"), self.client_ip())
                # Always identical 200 response for known/unknown accounts and
                # even when throttled, so the endpoint cannot enumerate users.
                return self.send_json({"ok": True})
            if path == "/api/auth/password/reset":
                _res, _err = account_security.reset_password(
                    body.get("identifier"), body.get("code"), body.get("newPassword"), self.client_ip())
                if _err:
                    _code = {"weak_password": 400, "invalid_code": 400,
                             "rate_limited": 429, "server_error": 500}.get(_err, 400)
                    return self.send_json({"error": _err}, _code)
                self.audit("user.password_reset", str(body.get("identifier") or "")[:64], result="ok")
                return self.send_json({"ok": True})
            if path.startswith("/api/me/security/"):
                _ip = self.client_ip()
                _me = self._me_user_bare()
                if not _me:
                    return self.send_json({"error": "unauthorized"}, 401)
                _user = _me.split("@", 1)[0]
                if path == "/api/me/security/password/change":
                    if not _rate_hit("me_security_pw", _ip, 20, 3600):
                        return self.send_json({"error": "rate_limited"}, 429)
                    _res, _err = account_security.change_password(
                        _user, body.get("currentPassword"), body.get("newPassword"), _ip,
                        logout_other=bool(body.get("logoutOther")))
                    if _err:
                        _code = {"invalid_current_password": 403, "weak_password": 400,
                                 "same_password": 400, "rate_limited": 429,
                                 "server_error": 500}.get(_err, 400)
                        return self.send_json({"error": _err}, _code)
                    self.audit("user.password_changed", _user)
                    return self.send_json({"ok": True})
                if path == "/api/me/security/email/send":
                    if not _rate_hit("me_security_email", _ip, 10, 3600):
                        return self.send_json({"error": "rate_limited"}, 429)
                    _res, _err = account_security.request_email_code(_user, body.get("email"), _ip)
                    if _err:
                        _code = {"bad_email": 400, "reserved_email": 400,
                                 "email_unavailable": 503,
                                 "rate_limited": 429}.get(_err, 400)
                        return self.send_json({"error": _err}, _code)
                    self.audit("user.email_code_sent", _user)
                    return self.send_json({"ok": True, "email": _res.get("email")})
                if path == "/api/me/security/email/verify":
                    _res, _err = account_security.verify_email_code(_user, body.get("code"), _ip)
                    if _err:
                        _code = {"invalid_code": 400, "rate_limited": 429}.get(_err, 400)
                        return self.send_json({"error": _err}, _code)
                    self.audit("user.email_verified", _user)
                    return self.send_json({"ok": True})
                if path == "/api/me/security/totp/setup":
                    if not _rate_hit("me_security_totp", _ip, 30, 3600):
                        return self.send_json({"error": "rate_limited"}, 429)
                    _res, _err = account_security.totp_setup(_user, _ip)
                    if _err:
                        _code = {"already_enabled": 409, "rate_limited": 429,
                                 "totp_unavailable": 503}.get(_err, 400)
                        return self.send_json({"error": _err}, _code)
                    return self.send_json(_res)
                if path == "/api/me/security/totp/enable":
                    _res, _err = account_security.totp_enable(_user, body.get("code"), _ip)
                    if _err:
                        _code = {"invalid_code": 400, "not_setup": 409,
                                 "already_enabled": 409, "rate_limited": 429,
                                 "totp_unavailable": 503}.get(_err, 400)
                        return self.send_json({"error": _err}, _code)
                    self.audit("user.totp_enabled", _user)
                    return self.send_json(_res)
                if path == "/api/me/security/totp/disable":
                    _res, _err = account_security.totp_disable(
                        _user, body.get("password"), body.get("code"), _ip)
                    if _err:
                        _code = {"invalid_confirmation": 403, "not_enabled": 409,
                                 "rate_limited": 429, "totp_unavailable": 503}.get(_err, 400)
                        return self.send_json({"error": _err}, _code)
                    self.audit("user.totp_disabled", _user)
                    return self.send_json({"ok": True})
                if path == "/api/me/security/app-password":
                    if not _rate_hit("me_security_app_password", _ip, 10, 3600):
                        return self.send_json({"error": "rate_limited"}, 429)
                    _res, _err = account_security.create_app_password(
                        _user, body.get("label"), _ip)
                    if _err:
                        _code = {"rate_limited": 429, "mailbox_not_found": 409,
                                 "server_error": 500}.get(_err, 400)
                        return self.send_json({"error": _err}, _code)
                    self.audit("user.email_app_password_created", _user)
                    return self.send_json(_res)
                if path == "/api/me/security/app-password/revoke":
                    if not _rate_hit("me_security_app_password_revoke", _ip, 20, 3600):
                        return self.send_json({"error": "rate_limited"}, 429)
                    _res, _err = account_security.revoke_app_password(_user, _ip)
                    if _err:
                        _code = {"rate_limited": 429, "server_error": 500}.get(_err, 400)
                        return self.send_json({"error": _err}, _code)
                    self.audit("user.email_app_password_revoked", _user)
                    return self.send_json(_res)
                if path == "/api/me/security/email-receive":
                    if not _rate_hit("me_security_email_receive", _ip, 30, 3600):
                        return self.send_json({"error": "rate_limited"}, 429)
                    _enabled = body.get("enabled")
                    if not isinstance(_enabled, bool):
                        return self.send_json({"error": "invalid_request"}, 400)
                    _res, _err = account_security.set_email_receive(_user, _enabled, _ip)
                    if _err:
                        _code = {"rate_limited": 429, "server_error": 500}.get(_err, 400)
                        return self.send_json({"error": _err}, _code)
                    self.audit("user.email_receive_changed", _user)
                    return self.send_json({"ok": True, "enabled": _res["enabled"]})
                if path == "/api/me/security/backup-codes/regenerate":
                    if not _rate_hit("me_security_backup_codes", _ip, 20, 3600):
                        return self.send_json({"error": "rate_limited"}, 429)
                    _res, _err = account_security.regenerate_backup_codes(
                        _user, body.get("password"), _ip)
                    if _err:
                        _code = {"invalid_confirmation": 403, "not_enabled": 409,
                                 "rate_limited": 429, "totp_unavailable": 503}.get(_err, 400)
                        return self.send_json({"error": _err}, _code)
                    self.audit("user.backup_codes_regenerated", _user)
                    return self.send_json(_res)
                return self.send_json({"error": "not_found"}, 404)
            if path in ("/api/mail/mailboxes", "/api/mail/password", "/api/mail/delete"):
                if not _rate_hit("mail_admin_write", self.client_ip(), 60, 60):
                    return self.send_json({"error": "rate_limited"}, 429)
                try:
                    if path == "/api/mail/mailboxes":
                        _res, _err = mail_admin.create_mailbox(
                            body.get("localpart") or body.get("email"), body.get("password"))
                        _act = "mail.mailbox_create"
                    elif path == "/api/mail/password":
                        _res, _err = mail_admin.set_password(
                            body.get("email") or body.get("localpart"), body.get("password"))
                        _act = "mail.mailbox_password"
                    else:
                        _res, _err = mail_admin.delete_mailbox(
                            body.get("email") or body.get("localpart"))
                        _act = "mail.mailbox_delete"
                except Exception as _e:
                    print(json.dumps({"time": int(time.time()*1000), "mail_admin_error": str(_e)[:200],
                                      "path": path}, ensure_ascii=False), flush=True)
                    return self.send_json({"error": "mail_server_error"}, 500)
                if _err:
                    _code = {"bad_localpart": 400, "bad_email": 400, "weak_password": 400,
                             "exists": 409, "not_found": 404}.get(_err, 400)
                    return self.send_json({"error": _err}, _code)
                self.audit(_act, _res.get("email", ""))
                return self.send_json(_res)
            if path == "/api/auth/register":
                if not _rate_hit("register", self.client_ip(), 5, 3600):
                    return self.send_json({"error": "rate_limited"}, 429)
                err_key, reg_user = register_public(body)
                if err_key:
                    code = 409 if err_key == "login_taken" else (429 if err_key == "rate_limited" else 400)
                    return self.send_json({"error": err_key}, code)
                self.audit("user.register_public", reg_user)
                return self.send_json({"ok": True, "username": reg_user})
            if path == "/api/me/bots/favorites":
                if not _rate_hit("me_fav_post", self.client_ip(), 60, 60):
                    return self.send_json({"error": "rate_limited"}, 429)
                _me = self._me_user_bare()
                if not _me:
                    return self.send_json({"error": "unauthorized"}, 401)
                _name = str(body.get("name") or "").strip().lower()
                _fav = body.get("favorite")
                if not _name or not isinstance(_fav, bool):
                    return self.send_json({"error": "bad_request"}, 400)
                return self.send_json({"ok": True, "favorites": bot_favorite_set(_me, _name, _fav)})
            if path == "/api/me/pins":
                if not _rate_hit("me_pins_post", self.client_ip(), 180, 60):
                    return self.send_json({"error": "rate_limited"}, 429)
                _me = self._me_user_bare()
                if not _me:
                    return self.send_json({"error": "unauthorized"}, 401)
                _b = body if isinstance(body, dict) else {}
                _peer = _b.get("peer")
                if _b.get("action") is not None:
                    _ids, _err = pins_api.apply_pin_op(
                        _me, _peer, _b.get("action"), _b.get("id"))
                else:
                    _ids, _err = pins_api.set_pins(_me, _peer, _b.get("ids"))
                if _err:
                    return self.send_json({"error": _err}, 400)
                return self.send_json({"ok": True, "peer": str(_peer or "").strip().lower(), "ids": _ids})
            if path == "/api/me/folders":
                if not _rate_hit("me_folders_post", self.client_ip(), 120, 60):
                    return self.send_json({"error": "rate_limited"}, 429)
                _me = self._me_user_bare()
                if not _me:
                    return self.send_json({"error": "unauthorized"}, 401)
                _b = body if isinstance(body, dict) else {}
                _snap, _err = folders_api.save_folders(
                    _me, _b.get("folders"), _b.get("rev"),
                    deleted=_b.get("deleted"), archive=_b.get("archive"),
                    favorites=_b.get("favorites"))
                if _err == "conflict":
                    return self.send_json(dict(_snap, error="conflict"), 409)
                if _err:
                    return self.send_json({"error": _err}, 400)
                return self.send_json(dict(_snap, ok=True))
            if path == "/api/me/rooms/tags":
                if not _rate_hit("me_room_tags", self.client_ip(), 60, 60):
                    return self.send_json({"error": "rate_limited"}, 429)
                _me = self._me_user_bare()
                if not _me:
                    return self.send_json({"error": "unauthorized"}, 401)
                _room = str(body.get("room") or body.get("name") or "").strip().lower()
                _tags = body.get("tags")
                if not _room or _tags is None:
                    return self.send_json({"error": "bad_request"}, 400)
                _jid, _out_tags, _err = room_tags_set(_me, _room, _tags)
                if _err:
                    _code = 403 if _err == "forbidden" else 404 if _err == "room_not_found" else 400
                    return self.send_json({"error": _err}, _code)
                return self.send_json({"ok": True, "room": _jid, "tags": _out_tags})
            if path in ("/api/me/push/unified", "/api/me/push/unified/unregister"):
                if not _rate_hit("me_push_unified", self.client_ip(), 60, 60):
                    return self.send_json({"error": "rate_limited"}, 429)
                _me = self._me_user_bare()
                if not _me:
                    return self.send_json({"error": "unauthorized"}, 401)
                if path.endswith("/unregister"):
                    _endpoint = str(body.get("endpoint") or "").strip()
                    _removed = push_api.push_unregister(_me, _endpoint)
                    return self.send_json({"ok": True, "removed": _removed})
                _endpoint = str(body.get("endpoint") or "").strip()
                if not push_api.valid_endpoint(_endpoint):
                    return self.send_json({"error": "bad_endpoint"}, 400)
                _app_id = str(body.get("appId") or body.get("app_id") or "").strip()[:200]
                if not push_api.push_register(_me, _endpoint, _app_id):
                    return self.send_json({"error": "register_failed"}, 400)
                return self.send_json({"ok": True})
            if path in ("/api/me/push/fcm", "/api/me/push/fcm/unregister"):
                if not _rate_hit("me_push_fcm", self.client_ip(), 60, 60):
                    return self.send_json({"error": "rate_limited"}, 429)
                _me = self._me_user_bare()
                if not _me:
                    return self.send_json({"error": "unauthorized"}, 401)
                if path.endswith("/unregister"):
                    _token = str(body.get("token") or "").strip()
                    _removed = push_api.fcm_unregister(_me, _token)
                    return self.send_json({"ok": True, "removed": _removed})
                _token = str(body.get("token") or "").strip()
                if not push_api.valid_fcm_token(_token):
                    return self.send_json({"error": "bad_token"}, 400)
                _app_id = str(body.get("appId") or body.get("app_id") or "").strip()[:200]
                if not push_api.fcm_register(_me, _token, _app_id):
                    return self.send_json({"error": "register_failed"}, 400)
                return self.send_json({"ok": True})
            if path == "/api/internal/push/fcm":
                _to = str(body.get("to") or "").strip().lower()
                _peer = str(body.get("peer") or _to).strip()
                _text = str(body.get("text") or "").strip()[:300]
                _title = str(body.get("title") or "").strip()[:100]
                _msg_id = str(body.get("id") or "").strip()[:128]
                if not _to or not _text:
                    return self.send_json({"error": "bad_request"}, 400)
                _res = push_api.fcm_send_data(_to, {
                    "peer": _peer, "title": _title, "text": _text, "id": _msg_id})
                return self.send_json(_res, 200)
            if path == "/api/public/stickers":
                if not _rate_hit("sticker_publish", self.client_ip(), 20, 3600):
                    return self.send_json({"error": "rate_limited"}, 429)
                pack, pack_err = public_sticker_publish(body)
                if pack_err:
                    return self.send_json({"error": pack_err}, 400)
                return self.send_json({"id": pack["id"], "installs": 0, "description": pack.get("description") or ""})
            _sticker_install_match = re.fullmatch(r"/api/public/stickers/([a-z0-9]{6,32})/install", path)
            if _sticker_install_match:
                if not _rate_hit("sticker_install", self.client_ip(), 120, 3600):
                    return self.send_json({"error": "rate_limited"}, 429)
                n_installs = public_sticker_install(_sticker_install_match.group(1))
                if n_installs is None:
                    return self.send_json({"error": "not_found"}, 404)
                return self.send_json({"installs": n_installs})
            _user_sticker_install_match = re.fullmatch(
                r"/api/public/users/([a-z0-9@._-]{3,64})/stickers/([a-z0-9]{6,32})/(install|uninstall)", path)
            if _user_sticker_install_match:
                if not _rate_hit("user_sticker_install", self.client_ip(), 120, 3600):
                    return self.send_json({"error": "rate_limited"}, 429)
                _uid = urllib.parse.unquote(_user_sticker_install_match.group(1))
                _sid = _user_sticker_install_match.group(2)
                _action = _user_sticker_install_match.group(3)
                if _action == "install":
                    _res = public_user_sticker_install(_uid, _sid)
                else:
                    _res = public_user_sticker_uninstall(_uid, _sid)
                if _res is None:
                    return self.send_json({"error": "not_found"}, 404)
                return self.send_json(_res)
            _user_sticker_recent_match = re.fullmatch(
                r"/api/public/users/([a-z0-9@._-]{3,64})/stickers/recent", path)
            if _user_sticker_recent_match:
                if not _rate_hit("user_sticker_recent_add", self.client_ip(), 120, 3600):
                    return self.send_json({"error": "rate_limited"}, 429)
                _uid = urllib.parse.unquote(_user_sticker_recent_match.group(1))
                _sid = str(body.get("sticker_id") or body.get("sid") or "").strip()
                _res = public_user_stickers_recent_add(_uid, _sid)
                if _res is None:
                    return self.send_json({"error": "not_found"}, 404)
                return self.send_json(_res)
            _user_sticker_fav_toggle_match = re.fullmatch(
                r"/api/public/users/([a-z0-9@._-]{3,64})/stickers/favorites/toggle", path)
            if _user_sticker_fav_toggle_match:
                if not _rate_hit("user_sticker_fav_toggle", self.client_ip(), 120, 3600):
                    return self.send_json({"error": "rate_limited"}, 429)
                _uid = urllib.parse.unquote(_user_sticker_fav_toggle_match.group(1))
                _sid = str(body.get("sticker_id") or body.get("sid") or "").strip()
                _res = public_user_stickers_favorite_toggle(_uid, _sid)
                if _res is None:
                    return self.send_json({"error": "not_found"}, 404)
                return self.send_json(_res)
            _user_sticker_reorder_match = re.fullmatch(
                r"/api/public/users/([a-z0-9@._-]{3,64})/stickers/reorder", path)
            if _user_sticker_reorder_match:
                if not _rate_hit("user_sticker_reorder", self.client_ip(), 120, 3600):
                    return self.send_json({"error": "rate_limited"}, 429)
                _uid = urllib.parse.unquote(_user_sticker_reorder_match.group(1))
                _order = body.get("order")
                _res = public_user_stickers_reorder(_uid, _order)
                if _res is None or not (isinstance(_res, dict) and _res.get("ok")):
                    _err = (_res or {}).get("error", "bad_request") if isinstance(_res, dict) else "bad_request"
                    return self.send_json({"error": _err}, 400)
                return self.send_json(_res)
            _ma_rating_match = re.fullmatch(r"/api/public/miniapps/([a-z0-9_]+)/rating", path)
            if _ma_rating_match:
                if not _rate_hit("miniapp_rating", self.client_ip(), 60, 60):
                    return self.send_json({"error": "rate_limited"}, 429)
                app_id = _ma_rating_match.group(1)
                init_data = body.get("initData") or body.get("init_data") or ""
                ok, parsed = verify_init_data(init_data, expected_app_id=app_id)
                if not ok:
                    return self.send_json({"error": "bad_init_data"}, 401)
                user_id = parsed.get("user")
                score = body.get("score")
                res, err = miniapp_rating_set(app_id, user_id, score)
                if err:
                    return self.send_json({"error": err}, 400)
                return self.send_json({"ok": True, "score": res})
            _ma_review_match = re.fullmatch(r"/api/public/miniapps/([a-z0-9_]+)/review", path)
            if _ma_review_match:
                if not _rate_hit("miniapp_review", self.client_ip(), 30, 60):
                    return self.send_json({"error": "rate_limited"}, 429)
                app_id = _ma_review_match.group(1)
                init_data = body.get("initData") or body.get("init_data") or ""
                ok, parsed = verify_init_data(init_data, expected_app_id=app_id)
                if not ok:
                    return self.send_json({"error": "bad_init_data"}, 401)
                user_id = parsed.get("user")
                text = body.get("text") or body.get("comment") or ""
                res, err = miniapp_review_add(app_id, user_id, text)
                if err:
                    return self.send_json({"error": err}, 400)
                return self.send_json({"ok": True, "text": res})
            _ma_verify_match = re.fullmatch(r"/api/public/miniapps/verify", path)
            if _ma_verify_match:
                init_data = body.get("initData") or body.get("init_data") or ""
                ok, parsed = verify_init_data(init_data)
                if not ok:
                    return self.send_json({"ok": False, "error": "bad_signature"}, 401)
                if (str(parsed.get("signature_version") or "") != "2"
                        and not str(parsed.get("app_id") or "").strip()):
                    return self.send_json({"ok": False, "error": "bad_signature"}, 401)
                return self.send_json({"ok": True, "user": parsed.get("user"), "data": parsed})
            if path == "/api/v1/rooms/apps":
                _rme = ""
                try:
                    _rme = self._me_user_bare() or ""
                except Exception:
                    _rme = ""
                if not _rme:
                    return self.send_json({"error": "unauthorized"}, 401)
                _rqs = urllib.parse.parse_qs(parsed.query)
                _room = _normalize_room_app_jid(body.get("room") or (_rqs.get("room") or [""])[0])
                if not _room:
                    return self.send_json({"error": "bad_room"}, 400)
                _rrole = _room_app_role(_rme, _room)
                if _rrole not in ("owner", "admin"):
                    return self.send_json({"error": "forbidden"}, 403)
                if not _rate_hit("room_apps_set", self.client_ip(), 30, 60):
                    return self.send_json({"error": "rate_limited"}, 429)
                _raction = str(body.get("action") or "add").strip().lower()
                _ritem = str(body.get("item_id") or body.get("item") or "").strip().lower()
                if not _ritem:
                    return self.send_json({"error": "bad_item"}, 400)
                # Виджеты в канале/группе может добавлять и убирать только
                # создатель комнаты (owner). Мини-приложениями управляют
                # owner и admin, как и раньше.
                _ritem_type, _ = catalog_room_item_type(_ritem)
                if _ritem_type == "widget" and _rrole != "owner":
                    return self.send_json({"error": "forbidden"}, 403)
                if _raction == "add":
                    _rres, _rerr = catalog_room_app_add(_room, _ritem, _rme)
                elif _raction == "remove":
                    _rres, _rerr = catalog_room_app_remove(_room, _ritem, _rme)
                else:
                    return self.send_json({"error": "bad_action"}, 400)
                if _rerr == "not_found":
                    return self.send_json({"error": "not_found"}, 404)
                if _rerr == "not_miniapp":
                    return self.send_json({"error": "not_miniapp"}, 400)
                if _rerr:
                    return self.send_json({"error": _rerr}, 400)
                _rres = catalog_room_apps(
                    _room, viewer_uid=_rme,
                    can_manage=_rrole in ("owner", "admin"),
                    can_manage_widgets=(_rrole == "owner"))
                return self.send_json(_rres or {
                    "room": _room, "apps": [], "widgets": [], "total": 0,
                    "can_manage": _rrole in ("owner", "admin"),
                    "can_manage_widgets": _rrole == "owner",
                })

            _ca_match = re.fullmatch(r"/api/v1/catalog/([a-z0-9_]+)/(install|rating|comments|report)", path)
            if _ca_match:
                _item_id = _ca_match.group(1)
                _action = _ca_match.group(2)
                # Привязка операции к проверенному пользователю:
                # 1) HTTP Basic (логин/пароль XMPP, как у /api/me/bots) — основной путь нативного клиента;
                # 2) подписанный initData (веб-мини-приложения);
                # 3) переходный fallback на user_id из тела (будет удалён после обновления клиентов).
                _uid = ""
                _me = ""
                try:
                    _me = self._me_user_bare() or ""
                except Exception:
                    _me = ""
                if _me:
                    _uid = catalog_valid_user(_me)
                if not _uid:
                    _init_data = str(body.get("initData") or body.get("init_data") or "")
                    if _init_data:
                        _ok, _parsed = verify_init_data(_init_data)
                        if not _ok:
                            return self.send_json({"error": "bad_signature"}, 401)
                        if (str(_parsed.get("signature_version") or "") != "2"
                                and not str(_parsed.get("app_id") or "").strip()):
                            return self.send_json({"error": "bad_signature"}, 401)
                        _uid = catalog_valid_user(_parsed.get("user") or _parsed.get("user_id") or "")
                if not _uid:
                    return self.send_json({"error": "bad_user"}, 400)
                if not _rate_hit("catalog_" + _action, self.client_ip(), 30, 60):
                    return self.send_json({"error": "rate_limited"}, 429)
                if _action == "install":
                    _res, _err = catalog_install(_uid, _item_id)
                    if _err == "not_found":
                        return self.send_json({"error": "not_found"}, 404)
                    return self.send_json(_res)
                if _action == "rating":
                    try:
                        _score = int(body.get("score"))
                    except (TypeError, ValueError):
                        _score = None
                    if _score is None or not 1 <= _score <= 5:
                        return self.send_json({"error": "bad_score"}, 400)
                    _res, _err = catalog_rating(_item_id, _uid, _score)
                    if _err == "not_found":
                        return self.send_json({"error": "not_found"}, 404)
                    return self.send_json(_res)
                if _action == "comments":
                    _text = str(body.get("text") or body.get("comment") or "").strip()
                    _user_name = str(body.get("user_name") or _uid.split("@")[0])[:64]
                    _rating = body.get("rating")
                    _rating = int(_rating) if isinstance(_rating, (int, float)) or (isinstance(_rating, str) and _rating.isdigit()) else None
                    _res, _err = catalog_add_comment(_item_id, _uid, _user_name, _text, _rating)
                    if _err == "not_found":
                        return self.send_json({"error": "not_found"}, 404)
                    if _err == "empty":
                        return self.send_json({"error": "empty_text"}, 400)
                    return self.send_json({"ok": True, "comment": _res})
                if _action == "report":
                    _reason = str(body.get("reason") or "").strip()
                    if _reason not in ("spam", "illegal", "fraud", "other"):
                        return self.send_json({"error": "bad_reason"}, 400)
                    _res, _err = catalog_report(_item_id, _uid, _reason)
                    if _err == "not_found":
                        return self.send_json({"error": "not_found"}, 404)
                    if _err == "already_reported":
                        return self.send_json({"error": "already_reported"}, 409)
                    return self.send_json({"ok": True, "report": _res})
                return self.send_json({"error": "not_found"}, 404)

            # --- BotFather mini app (P3) ---
            if path == "/api/v1/miniapps/initdata":
                # Клиент не хранит MINIAPP_SECRET: подпись выдаёт сервер под
                # Basic-auth XMPP. ВАЖНО: ветка идёт раньше _mi_id, иначе
                # "initdata" поймал бы общий regex минии-приложений.
                _me = self._me_user_bare()
                if not _me:
                    return self.send_json({"error": "unauthorized"}, 401)
                if not _rate_hit("miniapps_initdata", self.client_ip(), 60, 60):
                    return self.send_json({"error": "rate_limited"}, 429)
                _res, _err = botfather_api.sign_init_data(
                    _me, auth_date=body.get("auth_date"),
                    bot=body.get("bot") or body.get("bot_id"),
                    app_id=body.get("app_id") or body.get("appId") or "")
                if _err == "bad_user":
                    return self.send_json({"error": _err}, 401)
                if _err == "forbidden":
                    return self.send_json({"error": _err}, 403)
                if _err:
                    return self.send_json({"error": _err}, 500)
                return self.send_json(_res)

            # --- BotFather management: фото ботов, создание/настройки/приватность
            # мини-приложений. Всё owner-scoped, фото сохраняется только после
            # проверки формата/размера/магических байтов.
            _bf_photo = re.fullmatch(r"/api/v1/botfather/bots/([a-z0-9_]+)/photo", path)
            _bf_mi_new = (path == "/api/v1/botfather/miniapps")
            _bf_mi_act = re.fullmatch(r"/api/v1/botfather/miniapps/([a-z0-9_]+)/(update|privacy|photo)", path)
            if _bf_photo or _bf_mi_new or _bf_mi_act:
                _uid, _uerr = self._miniapp_uid(body, legacy_apps=("botfather_app",))
                if _uerr:
                    return self.send_json({"error": _uerr}, 401 if _uerr == "bad_signature" else 400)
                if _bf_photo:
                    if not _rate_hit("botfather_photo", self.client_ip(), 20, 60):
                        return self.send_json({"error": "rate_limited"}, 429)
                    _res, _err = botfather_api.save_bot_photo(
                        _uid, _bf_photo.group(1),
                        data_url=body.get("data_url") or body.get("photo_data"),
                        remove=bool(body.get("remove")))
                    if _err:
                        return self.send_json({"error": _err}, _miniapp_error_code(_err))
                    self.audit("botfather.bot_photo", _bf_photo.group(1), user=_uid,
                               details="removed" if body.get("remove") else "uploaded")
                    invalidate_caches()
                    return self.send_json(_res)
                if _bf_mi_new:
                    if not _rate_hit("botfather_miniapp_create", self.client_ip(), 20, 60):
                        return self.send_json({"error": "rate_limited"}, 429)
                    _res, _err = botfather_api.create_miniapp(_uid, body)
                    if _err:
                        return self.send_json({"error": _err}, _miniapp_error_code(_err))
                    self.audit("botfather.miniapp_create",
                               str((_res.get("item") or {}).get("id") or ""), user=_uid)
                    invalidate_caches()
                    return self.send_json(_res)
                _miid, _miact = _bf_mi_act.group(1), _bf_mi_act.group(2)
                if _miact == "privacy":
                    if not _rate_hit("botfather_miniapp_privacy", self.client_ip(), 30, 60):
                        return self.send_json({"error": "rate_limited"}, 429)
                    _res, _err = botfather_api.set_miniapp_public(_uid, _miid, bool(body.get("public")))
                    if _err:
                        if str(_err).startswith("missing_fields"):
                            _missing = [x for x in str(_err).split(":", 1)[1].split(",") if x]
                            return self.send_json({"error": "missing_fields", "missing": _missing}, 400)
                        return self.send_json({"error": _err}, _miniapp_error_code(_err))
                    self.audit("botfather.miniapp_privacy", _miid, user=_uid,
                               details="public" if body.get("public") else "private")
                    invalidate_caches()
                    return self.send_json(_res)
                if _miact == "photo":
                    if not _rate_hit("botfather_photo", self.client_ip(), 20, 60):
                        return self.send_json({"error": "rate_limited"}, 429)
                    _res, _err = botfather_api.save_miniapp_photo(
                        _uid, _miid,
                        data_url=body.get("data_url") or body.get("photo_data"),
                        remove=bool(body.get("remove")))
                    if _err:
                        return self.send_json({"error": _err}, _miniapp_error_code(_err))
                    self.audit("botfather.miniapp_photo", _miid, user=_uid,
                               details="removed" if body.get("remove") else "uploaded")
                    invalidate_caches()
                    return self.send_json(_res)
                if not _rate_hit("botfather_miniapp_update", self.client_ip(), 30, 60):
                    return self.send_json({"error": "rate_limited"}, 429)
                _res, _err = botfather_api.update_miniapp(_uid, _miid, body)
                if _err:
                    return self.send_json({"error": _err}, _miniapp_error_code(_err))
                self.audit("botfather.miniapp_update", _miid, user=_uid)
                invalidate_caches()
                return self.send_json(_res)

            _bf_tok = re.fullmatch(r"/api/v1/botfather/bots/([a-z0-9_]+)/token", path)
            _bf_upd = re.fullmatch(r"/api/v1/botfather/bots/([a-z0-9_]+)/update", path)
            _bf_del = re.fullmatch(r"/api/v1/botfather/bots/([a-z0-9_]+)/delete", path)
            if path in ("/api/v1/botfather/bots", "/api/v1/botfather/apps", "/api/v1/botfather/widgets") or _bf_tok or _bf_upd or _bf_del:
                _uid, _uerr = self._miniapp_uid(body, legacy_apps=("botfather_app",))
                if _uerr:
                    return self.send_json({"error": _uerr}, 401 if _uerr == "bad_signature" else 400)
                if path == "/api/v1/botfather/bots":
                    if not _rate_hit("botfather_create", self.client_ip(), 10, 60):
                        return self.send_json({"error": "rate_limited"}, 429)
                    _res, _err = botfather_api.create_bot(
                        _uid, body.get("name"), body.get("description") or "")
                    if _err:
                        return self.send_json({"error": _err}, _miniapp_error_code(_err))
                    self.audit("botfather.bot_create", _res.get("name", ""), user=_uid)
                    invalidate_caches()
                    return self.send_json({"ok": True, **_res})
                if path == "/api/v1/botfather/apps":
                    if not _rate_hit("botfather_apps", self.client_ip(), 10, 60):
                        return self.send_json({"error": "rate_limited"}, 429)
                    _res, _err = botfather_api.publish_app(_uid, body)
                    if _err:
                        return self.send_json({"error": _err}, _miniapp_error_code(_err))
                    self.audit("botfather.app_publish", str(_res.get("id") or ""), user=_uid)
                    invalidate_caches()
                    return self.send_json({"ok": True, **_res})
                if path == "/api/v1/botfather/widgets":
                    if not _rate_hit("botfather_widgets", self.client_ip(), 10, 60):
                        return self.send_json({"error": "rate_limited"}, 429)
                    _res, _err = botfather_api.publish_widget(_uid, body)
                    if _err:
                        return self.send_json({"error": _err}, _miniapp_error_code(_err))
                    self.audit("botfather.widget_publish", str(_res.get("id") or ""), user=_uid)
                    invalidate_caches()
                    return self.send_json({"ok": True, **_res})
                if _bf_tok:
                    if not _rate_hit("botfather_token", self.client_ip(), 10, 60):
                        return self.send_json({"error": "rate_limited"}, 429)
                    _res, _err = botfather_api.bot_token(_uid, _bf_tok.group(1), reissue=True)
                    if _err:
                        return self.send_json({"error": _err}, _miniapp_error_code(_err))
                    self.audit("botfather.bot_token", _bf_tok.group(1), user=_uid)
                    return self.send_json({"ok": True, **_res})
                if _bf_del:
                    if not _rate_hit("botfather_delete", self.client_ip(), 10, 60):
                        return self.send_json({"error": "rate_limited"}, 429)
                    _res, _err = botfather_api.delete_bot(_uid, _bf_del.group(1))
                    if _err:
                        return self.send_json({"error": _err}, _miniapp_error_code(_err))
                    self.audit("botfather.bot_delete", _bf_del.group(1), user=_uid)
                    invalidate_caches()
                    return self.send_json({"ok": True, **_res})
                if not _rate_hit("botfather_update", self.client_ip(), 30, 60):
                    return self.send_json({"error": "rate_limited"}, 429)
                _res, _err = botfather_api.update_bot(_uid, _bf_upd.group(1), body)
                if _err:
                    return self.send_json({"error": _err}, _miniapp_error_code(_err))
                self.audit("botfather.bot_update", _bf_upd.group(1), user=_uid)
                if "public" in body:
                    self.audit("botfather.bot_privacy", _bf_upd.group(1), user=_uid,
                               details="public" if body.get("public") else "private")
                invalidate_caches()
                return self.send_json({"ok": True, "bot": _res})

            # --- Widgets v1: owner-scoped writes (same auth as miniapps). ---
            _wd_new = (path == "/api/v1/widgets")
            _wd_id = re.fullmatch(r"/api/v1/widgets/([a-z0-9_]+)", path)
            _wd_sub = re.fullmatch(r"/api/v1/widgets/([a-z0-9_]+)/(submit|withdraw|appeal)", path)
            if _wd_new or _wd_id or _wd_sub:
                _wuid, _werr = self._miniapp_uid(body, legacy_apps=("botfather_app",))
                if _werr:
                    return self.send_json({"error": _werr}, 401 if _werr == "bad_signature" else 400)
                if _wd_new:
                    if not _rate_hit("widgets_create", self.client_ip(), 30, 60):
                        return self.send_json({"error": "rate_limited"}, 429)
                    _wbody = dict(body) if isinstance(body, dict) else {}
                    _wbody["type"] = "widget"
                    _item, _werr = submissions.create_draft(_wuid, _wbody)
                    if _werr:
                        return self.send_json({"error": _werr}, _miniapp_error_code(_werr))
                    self.audit("widget.draft_create", str((_item or {}).get("id") or ""), user=_wuid)
                    return self.send_json({"ok": True, "item": _item})
                if _wd_id:
                    if not _rate_hit("widgets_update", self.client_ip(), 30, 60):
                        return self.send_json({"error": "rate_limited"}, 429)
                    _item, _werr = submissions.update_draft(_wuid, _wd_id.group(1), body)
                    if _werr:
                        return self.send_json({"error": _werr}, _miniapp_error_code(_werr))
                    self.audit("widget.draft_update", _wd_id.group(1), user=_wuid)
                    return self.send_json({"ok": True, "item": _item})
                _wid, _wact = _wd_sub.group(1), _wd_sub.group(2)
                if _wact in ("submit", "appeal"):
                    if not _rate_hit("widgets_" + _wact, self.client_ip(), 10, 60):
                        return self.send_json({"error": "rate_limited"}, 429)
                elif not _rate_hit("widgets_withdraw", self.client_ip(), 30, 60):
                    return self.send_json({"error": "rate_limited"}, 429)
                if _wact == "submit":
                    _res, _werr = submissions.submit(_wuid, _wid)
                    if _werr:
                        return self.send_json({"error": _werr}, _miniapp_error_code(_werr))
                    self.audit("widget.submit", _wid, user=_wuid)
                    return self.send_json({"ok": True, "submission": _res})
                if _wact == "withdraw":
                    _res, _werr = submissions.withdraw(_wuid, _wid)
                    if _werr:
                        return self.send_json({"error": _werr}, _miniapp_error_code(_werr))
                    self.audit("widget.withdraw", _wid, user=_wuid)
                    return self.send_json({"ok": True, "submission": _res})
                _text = str(body.get("text") or body.get("comment") or "").strip()
                _res, _werr = submissions.file_appeal(_wuid, _wid, _text)
                if _werr:
                    return self.send_json({"error": _werr}, _miniapp_error_code(_werr))
                self.audit("widget.appeal", _wid, user=_wuid)
                return self.send_json({"ok": True, "appeal": _res})

            # --- Catalog v1 miniapps (P1): owner-scoped writes (self-authenticated,
            # allowlisted in _check_auth — no admin session/CSRF).
            _mi_new = (path == "/api/v1/miniapps")
            _mi_id = re.fullmatch(r"/api/v1/miniapps/([a-z0-9_]+)", path)
            _mi_sub = re.fullmatch(r"/api/v1/miniapps/([a-z0-9_]+)/(submit|withdraw|appeal|delete)", path)
            if _mi_new or _mi_id or _mi_sub:
                _uid, _uerr = self._miniapp_uid(body, legacy_apps=("botfather_app",))
                if _uerr:
                    return self.send_json({"error": _uerr}, 401 if _uerr == "bad_signature" else 400)
                if _mi_new:
                    if not _rate_hit("miniapps_create", self.client_ip(), 30, 60):
                        return self.send_json({"error": "rate_limited"}, 429)
                    _item, _err = submissions.create_draft(_uid, body)
                    if _err:
                        return self.send_json({"error": _err}, _miniapp_error_code(_err))
                    self.audit("miniapp.draft_create", str((_item or {}).get("id") or ""), user=_uid)
                    return self.send_json({"ok": True, "item": _item})
                if _mi_id:
                    if not _rate_hit("miniapps_update", self.client_ip(), 30, 60):
                        return self.send_json({"error": "rate_limited"}, 429)
                    _item, _err = submissions.update_draft(_uid, _mi_id.group(1), body)
                    if _err:
                        return self.send_json({"error": _err}, _miniapp_error_code(_err))
                    self.audit("miniapp.draft_update", _mi_id.group(1), user=_uid)
                    return self.send_json({"ok": True, "item": _item})
                _mid, _mact = _mi_sub.group(1), _mi_sub.group(2)
                if _mact == "delete":
                    if not _rate_hit("miniapps_delete", self.client_ip(), 30, 60):
                        return self.send_json({"error": "rate_limited"}, 429)
                    _ok, _err = submissions.delete_item(_uid, _mid)
                    if _err:
                        return self.send_json({"error": _err}, _miniapp_error_code(_err))
                    self.audit("miniapp.delete", _mid, user=_uid)
                    invalidate_caches()
                    return self.send_json({"ok": True})
                if _mact in ("submit", "appeal"):
                    if not _rate_hit("miniapps_" + _mact, self.client_ip(), 10, 60):
                        return self.send_json({"error": "rate_limited"}, 429)
                elif not _rate_hit("miniapps_withdraw", self.client_ip(), 30, 60):
                    return self.send_json({"error": "rate_limited"}, 429)
                if _mact == "submit":
                    _res, _err = submissions.submit(_uid, _mid)
                    if _err:
                        return self.send_json({"error": _err}, _miniapp_error_code(_err))
                    self.audit("miniapp.submit", _mid, user=_uid)
                    return self.send_json({"ok": True, "submission": _res})
                if _mact == "withdraw":
                    _res, _err = submissions.withdraw(_uid, _mid)
                    if _err:
                        return self.send_json({"error": _err}, _miniapp_error_code(_err))
                    self.audit("miniapp.withdraw", _mid, user=_uid)
                    return self.send_json({"ok": True, "submission": _res})
                _text = str(body.get("text") or body.get("comment") or "").strip()
                _res, _err = submissions.file_appeal(_uid, _mid, _text)
                if _err:
                    return self.send_json({"error": _err}, _miniapp_error_code(_err))
                self.audit("miniapp.appeal", _mid, user=_uid)
                return self.send_json({"ok": True, "appeal": _res})

            # --- Catalog v1 moderation (P1): admin-only, session/CSRF enforced
            # by _check_auth above. actor — admin-пользователь из сессии.
            _actor = self._admin_actor()
            _bmod_app = re.fullmatch(r"/api/v1/botfather/admin/bots/([a-z0-9_]+)/approve", path)
            _bmod_rej = re.fullmatch(r"/api/v1/botfather/admin/bots/([a-z0-9_]+)/reject", path)
            if _bmod_app or _bmod_rej:
                _bname = (_bmod_app or _bmod_rej).group(1)
                _bnote = str(body.get("note") or "").strip()
                if _bmod_rej and not _bnote:
                    return self.send_json({"error": "note_required"}, 400)
                _bres, _berr = (bot_moderation.approve if _bmod_app
                                else bot_moderation.reject)(_actor, _bname, _bnote)
                if _berr:
                    return self.send_json({"error": _berr}, _miniapp_error_code(_berr))
                self.audit("botfather.bot_" + ("approve" if _bmod_app else "reject"),
                           _bname, details=("note=" + _bnote[:120]) if _bnote else "")
                invalidate_caches()
                try:
                    _catalog_mod_notify(
                        str((_bres or {}).get("owner") or ""),
                        "bot_approved" if _bmod_app else "bot_rejected",
                        item_id=_bname,
                        item_title=_bname,
                        note=_bnote,
                    )
                except Exception:
                    pass
                return self.send_json({"ok": True, "bot": _bres})
            _mod_c_app = re.fullmatch(r"/api/v1/catalog/admin/queue/comment/([A-Za-z0-9_-]+)/approve", path)
            _mod_c_rej = re.fullmatch(r"/api/v1/catalog/admin/queue/comment/([A-Za-z0-9_-]+)/reject", path)
            _mod_s_app = re.fullmatch(r"/api/v1/catalog/admin/queue/([A-Za-z0-9_-]+)/approve", path)
            _mod_s_rej = re.fullmatch(r"/api/v1/catalog/admin/queue/([A-Za-z0-9_-]+)/reject", path)
            _mod_i_status = re.fullmatch(r"/api/v1/catalog/admin/items/([a-z0-9_]+)/status", path)
            _mod_i_feature = re.fullmatch(r"/api/v1/catalog/admin/items/([a-z0-9_]+)/feature", path)
            _mod_appeal = re.fullmatch(r"/api/v1/catalog/admin/appeals/([A-Za-z0-9_-]+)/resolve", path)
            if _mod_c_app or _mod_c_rej:
                _cid = (_mod_c_app or _mod_c_rej).group(1)
                _note = str(body.get("note") or "").strip()
                if _mod_c_rej and not _note:
                    return self.send_json({"error": "note_required"}, 400)
                _res, _err = (submissions.approve_comment if _mod_c_app
                              else submissions.reject_comment)(_actor, _cid, _note)
                if _err:
                    return self.send_json({"error": _err}, _miniapp_error_code(_err))
                self.audit("catalog.comment_" + ("approve" if _mod_c_app else "reject"),
                           _cid, details=("note=" + _note[:120]) if _note else "")
                invalidate_caches()
                return self.send_json({"ok": True, "comment": _res})
            if _mod_s_app or _mod_s_rej:
                _sid = (_mod_s_app or _mod_s_rej).group(1)
                _note = str(body.get("note") or "").strip()
                if _mod_s_rej and not _note:
                    return self.send_json({"error": "note_required"}, 400)
                _res, _err = (submissions.approve if _mod_s_app
                              else submissions.reject)(_actor, _sid, _note)
                if _err:
                    return self.send_json({"error": _err}, _miniapp_error_code(_err))
                self.audit("catalog.submission_" + ("approve" if _mod_s_app else "reject"),
                           _sid, details=("note=" + _note[:120]) if _note else "")
                invalidate_caches()
                # P4.1: уведомление владельцу (best-effort, не ломает модерацию).
                try:
                    _catalog_mod_notify(
                        str((_res or {}).get("owner") or ""),
                        "approved" if _mod_s_app else "rejected",
                        item_id=str((_res or {}).get("item_id") or ""),
                        item_title=_catalog_item_title(str((_res or {}).get("item_id") or "")),
                        note=_note,
                    )
                except Exception:
                    pass
                return self.send_json({"ok": True, "submission": _res})
            if _mod_i_status:
                _iid = _mod_i_status.group(1)
                _status = str(body.get("status") or "").strip().lower()
                _note = str(body.get("note") or "").strip()
                _item, _err = submissions.set_item_status(_actor, _iid, _status, _note)
                if _err:
                    return self.send_json({"error": _err}, _miniapp_error_code(_err))
                self.audit("catalog.item_status", _iid, details="status=" + _status)
                invalidate_caches()
                # P4.1: уведомляем владельца о скрытии (важное решение модерации).
                if _status == "hidden":
                    try:
                        _catalog_mod_notify(
                            str((_item or {}).get("owner") or ""),
                            "hidden",
                            item_id=_iid,
                            item_title=str((_item or {}).get("title") or ""),
                            note=_note,
                        )
                    except Exception:
                        pass
                return self.send_json({"ok": True, "item": _item})
            if _mod_i_feature:
                _iid = _mod_i_feature.group(1)
                _feat = body.get("featured", body.get("is_featured"))
                _rec = body.get("recommended", body.get("is_recommended"))
                _item, _err = submissions.set_feature(_actor, _iid, featured=_feat, recommended=_rec)
                if _err:
                    return self.send_json({"error": _err}, _miniapp_error_code(_err))
                self.audit("catalog.item_feature", _iid,
                           details="featured=%s recommended=%s" % (_feat, _rec))
                invalidate_caches()
                return self.send_json({"ok": True, "item": _item})
            if _mod_appeal:
                _aid = _mod_appeal.group(1)
                _decision = str(body.get("decision") or "").strip().lower()
                _note = str(body.get("note") or "").strip()
                _res, _err = submissions.resolve_appeal(_actor, _aid, _decision, _note)
                if _err:
                    return self.send_json({"error": _err}, _miniapp_error_code(_err))
                self.audit("catalog.appeal_resolve", _aid, details="decision=" + _decision)
                invalidate_caches()
                # P4.1: уведомление владельцу о решении по апелляции.
                try:
                    _catalog_mod_notify(
                        str((_res or {}).get("owner") or ""),
                        "appeal_accepted" if _decision == "accepted" else "appeal_declined",
                        item_id=str((_res or {}).get("item_id") or ""),
                        item_title=_catalog_item_title(str((_res or {}).get("item_id") or "")),
                        note=_note,
                    )
                except Exception:
                    pass
                return self.send_json({"ok": True, "appeal": _res})

            invalidate_caches()
            _report_parts = [x for x in path.split("/") if x]
            if len(_report_parts) == 4 and _report_parts[:2] == ["api", "reports"] and _report_parts[3] == "status":
                report_id = urllib.parse.unquote(_report_parts[2])
                try:
                    item = set_report_status(report_id, body.get("status") or "")
                except ValueError as e:
                    return self.send_json({"error": str(e)}, 400 if str(e) == "bad_status" else 404)
                self.audit("report.status", report_id, details="status=" + item["status"])
                return self.send_json({"ok": True, "report": item})
            # Admin accounts (admin role only, enforced in _check_auth)
            _acct_parts = [x for x in path.split("/") if x]
            if path == "/api/admin/accounts":
                _name = str(body.get("username") or "").strip().lower()
                _role = str(body.get("role") or "viewer").strip().lower()
                _pw = str(body.get("password") or "")
                if not _ADMIN_NAME_RE.match(_name):
                    return self.send_json({"error": "bad_username"}, 400)
                if _role not in _ROLES:
                    return self.send_json({"error": "bad_role"}, 400)
                if len(_pw) < 8:
                    return self.send_json({"error": "weak_password"}, 400)
                if _name == ADMIN_USERNAME:
                    return self.send_json({"error": "builtin_account"}, 409)
                _users = _load_admin_accounts()
                if _name in _users:
                    return self.send_json({"error": "account_exists"}, 409)
                _users[_name] = {"pw": _hash_admin_pw(_pw), "role": _role,
                                  "created": int(time.time() * 1000)}
                _save_admin_accounts(_users)
                self.audit("admin.account_create", _name, details="role=" + _role)
                return self.send_json({"ok": True, "user": _name, "role": _role})
            if len(_acct_parts) >= 5 and _acct_parts[:3] == ["api", "admin", "accounts"]:
                _target = urllib.parse.unquote(_acct_parts[3]).strip().lower()
                _rest = "/".join(_acct_parts[4:])
                _users = _load_admin_accounts()
                _ent = _users.get(_target)
                if not isinstance(_ent, dict):
                    _ent = None
                _is_builtin = (_target == ADMIN_USERNAME)
                if _rest == "password":
                    if _is_builtin:
                        return self.send_json({"error": "builtin_password_managed_by_file"}, 403)
                    if _ent is None:
                        return self.send_json({"error": "account_not_found"}, 404)
                    _pw = str(body.get("password") or "")
                    if len(_pw) < 8:
                        return self.send_json({"error": "weak_password"}, 400)
                    _ent["pw"] = _hash_admin_pw(_pw)
                    _users[_target] = _ent
                    _save_admin_accounts(_users)
                    self.audit("admin.account_password", _target)
                    return self.send_json({"ok": True})
                if _rest == "totp/setup":
                    if _ent is None and not _is_builtin:
                        return self.send_json({"error": "account_not_found"}, 404)
                    if _ent is None:
                        _ent = {}
                    import base64 as _b64
                    _secret = _b64.b32encode(secrets.token_bytes(20)).decode()
                    _ent["totp_secret"] = _secret
                    _ent["totp_enabled"] = False
                    _ent["totp_last_counter"] = -1
                    _users[_target] = _ent
                    _save_admin_accounts(_users)
                    self.audit("admin.account_totp_setup", _target)
                    _otp_url = ("otpauth://totp/Hydra%20Admin:" + urllib.parse.quote(_target)
                                + "?secret=" + _secret + "&issuer=Hydra%20Admin&digits=6&period=30")
                    return self.send_json({"ok": True, "secret": _secret, "otpauthUrl": _otp_url})
                if _rest == "totp/verify":
                    if _ent is None or not _ent.get("totp_secret"):
                        return self.send_json({"error": "totp_not_setup"}, 400)
                    _counter = _totp_verify(_ent.get("totp_secret", ""),
                                             str(body.get("code") or ""),
                                             int(_ent.get("totp_last_counter") or -1))
                    if _counter < 0:
                        return self.send_json({"error": "invalid_totp"}, 400)
                    _ent["totp_enabled"] = True
                    # Do not burn the enabling code: the first login usually
                    # happens in the same 30s window with the same code.
                    _ent["totp_last_counter"] = _counter - 1
                    _users[_target] = _ent
                    _save_admin_accounts(_users)
                    self.audit("admin.account_totp_enable", _target)
                    return self.send_json({"ok": True})
                if _rest == "totp/disable":
                    if _ent is None:
                        return self.send_json({"ok": True, "disabled": False})
                    if _ent.get("totp_enabled"):
                        _counter = _totp_verify(_ent.get("totp_secret", ""),
                                                 str(body.get("code") or ""),
                                                 int(_ent.get("totp_last_counter") or -1))
                        if _counter < 0:
                            return self.send_json({"error": "invalid_totp"}, 403)
                    _ent["totp_enabled"] = False
                    _ent.pop("totp_secret", None)
                    _ent["totp_last_counter"] = -1
                    _users[_target] = _ent
                    _save_admin_accounts(_users)
                    self.audit("admin.account_totp_disable", _target)
                    return self.send_json({"ok": True, "disabled": True})
                return self.send_json({"error": "not_found"}, 404)
            if path == "/api/alerts/test":
                _test_det = {"Получателей": ", ".join(_alert_recipients()) or "не настроены"}
                text = _format_alert(
                    "Оповещение", "Тест доставки уведомлений",
                    _test_det,
                    ok=True,
                )
                deliveries = send_alert_now(text, {"status": "Оповещение", "title": "Тест доставки уведомлений",
                                                   "label": "Сервис", "ok": True, "details": _test_det,
                                                   "key": "test"}) if alerts_enabled() else []
                self.audit("alerts.test", ",".join(_alert_recipients()), details="deliveries=%d" % len(deliveries))
                ok = bool(deliveries) and all(d.get("ok") for d in deliveries)
                # The panel displays the per-recipient result, so return the
                # diagnostic payload with 200 whenever delivery was attempted.
                return self.send_json({"ok": ok, "deliveries": deliveries}, 200 if deliveries else 503)
            if path == "/api/logs/rotate":
                out, err, code = ej_result(["rotate_log"])
                if code != 0: return self.send_json({"error":"rotate_log_failed"},502)
                self.audit("logs.rotate", ""); return self.send_json({"ok":True})
            if path == "/api/logs/reopen":
                out, err, code = ej_result(["reopen_log"])
                if code != 0: return self.send_json({"error":"reopen_log_failed"},502)
                self.audit("logs.reopen", ""); return self.send_json({"ok":True})
            if path == "/api/logs/level":
                level = str(body.get("level") or "").strip().lower()
                allowed = {"debug","info","notice","warning","error","critical","alert","emergency"}
                if level not in allowed:
                    return self.send_json({"error":"bad_level"},400)
                out, err, code = ej_result(["set_loglevel", level])
                if code != 0:
                    return self.send_json({"error":"set_loglevel_failed","details":(err or out or "")[:200]},502)
                self.audit("logs.set_level", level)
                return self.send_json({"ok":True,"level":level})
            _pdns_parts = [x for x in path.split("/") if x]
            if path == "/api/powerdns/watcher/resync":
                _counts = dns_watcher_resync()
                self.audit("powerdns.watcher_resync", "member,channel,bot",
                           details="member=%d channel=%d bot=%d" % (_counts.get("member", 0), _counts.get("channel", 0), _counts.get("bot", 0)))
                return self.send_json({"ok": True, "counts": _counts, "watcher": dns_watcher_status()})
            if path == "/api/powerdns/zones":
                try:
                    zid = _pdns_zone_id(body.get("name") or "")
                except ValueError as e:
                    return self.send_json({"error": str(e)}, 400)
                ns_raw = body.get("nameservers") or ["ns1.h2onetwork.pro.", "ns2.h2onetwork.pro."]
                if isinstance(ns_raw, str):
                    ns_raw = [x.strip() for x in ns_raw.replace(",", "\n").splitlines() if x.strip()]
                if not isinstance(ns_raw, list) or not ns_raw or len(ns_raw) > 10:
                    return self.send_json({"error": "bad_nameservers"}, 400)
                try:
                    nameservers = [_pdns_zone_id(n) for n in ns_raw]
                except ValueError:
                    return self.send_json({"error": "bad_nameservers"}, 400)
                st, data = pdns_request("POST", "/api/v1/servers/localhost/zones",
                                        {"name": zid, "kind": "Native", "nameservers": nameservers})
                if st == 409:
                    return self.send_json({"error": "zone_exists"}, 409)
                if st >= 300:
                    return self.send_json({"error": "powerdns_zone_create_failed", "details": str((data or {}).get("error", ""))[:300]}, 502)
                _template = str(body.get("template") or "").strip().lower()
                if _template == "external-link":
                    _serial = (data or {}).get("serial") or 1
                    _tmpl_rrsets = [
                        {"name": zid, "type": "SOA", "ttl": 3600, "changetype": "REPLACE",
                         "records": [{"content": "ns1.h2onetwork.pro. hostmaster.hydrachat.online. %s 10800 3600 604800 600" % _serial, "disabled": False}]},
                        {"name": "*." + zid, "type": "A", "ttl": 3600, "changetype": "REPLACE",
                         "records": [{"content": DNS_EXTERNAL_IP, "disabled": False}]},
                    ]
                    _tst, _tdata = pdns_patch_rrsets(zid, _tmpl_rrsets)
                    if _tst not in (200, 204):
                        return self.send_json({"error": "zone_template_failed", "details": str((_tdata or {}).get("error", ""))[:300]}, 502)
                self.audit("powerdns.zone_create", zid, details="ns=" + ",".join(nameservers) + ((" template=" + _template) if _template else ""))
                return self.send_json({"ok": True, "name": zid, "template": _template or None})
            if path == "/api/powerdns/reload":
                st, data = pdns_zones()
                if st != 200:
                    return self.send_json({"error": "powerdns_request_failed", "details": str((data or {}).get("error", ""))[:300]}, 502)
                notified, failed = [], []
                for z in data.get("items") or []:
                    zid = z.get("id") or z.get("name") or ""
                    nst, _nd = pdns_request("PUT", "/api/v1/servers/localhost/zones/" + urllib.parse.quote(zid, safe="") + "/notify", {})
                    (notified if nst in (200, 204) else failed).append(zid)
                self.audit("powerdns.reload", ",".join(notified)[:300], details="failed=%d" % len(failed))
                return self.send_json({"ok": len(failed) == 0, "notified": notified, "failed": failed})
            if len(_pdns_parts) == 7 and _pdns_parts[:3] == ["api", "powerdns", "zones"] and _pdns_parts[4] == "history" and _pdns_parts[6] == "rollback":
                if str(body.get("confirm") or "").strip() != "ROLLBACK":
                    return self.send_json({"error": "bad_confirm", "details": "Введите ROLLBACK в поле подтверждения"}, 400)
                try:
                    _rzid = _pdns_zone_id(urllib.parse.unquote(_pdns_parts[3]))
                except ValueError as e:
                    return self.send_json({"error": str(e)}, 400)
                _rsnap = urllib.parse.unquote(_pdns_parts[5])
                try:
                    _actor = (self._auth_session()[1] or {}).get("user") or ""
                except Exception:
                    _actor = ""
                _res, _err = dns_history_rollback(_rzid, _rsnap, _actor)
                if _err:
                    self.audit("powerdns.history_rollback", _rzid, result="failed", details=str(_err)[:200])
                    return self.send_json({"error": str(_err).split(":")[0], "details": str(_err)[:300]},
                                          404 if _err == "snapshot_not_found" else 502)
                self.audit("powerdns.history_rollback", _rzid,
                           details="snapshot=%s applied=%d deleted=%d" % (_rsnap, _res.get("applied", 0), _res.get("deleted", 0)))
                return self.send_json({"ok": True, "snapshot": _rsnap, "applied": _res.get("applied"), "deleted": _res.get("deleted")})
            if len(_pdns_parts) == 5 and _pdns_parts[:3] == ["api", "powerdns", "zones"] and _pdns_parts[4] in ("rrset", "notify"):
                try:
                    zid = _pdns_zone_id(urllib.parse.unquote(_pdns_parts[3]))
                except ValueError as e:
                    return self.send_json({"error": str(e)}, 400)
                if _pdns_parts[4] == "notify":
                    st, data = pdns_request("PUT", "/api/v1/servers/localhost/zones/" + urllib.parse.quote(zid, safe="") + "/notify", {})
                    if st == 404:
                        return self.send_json({"error": "zone_not_found"}, 404)
                    if st not in (200, 204):
                        return self.send_json({"error": "powerdns_notify_failed", "details": str((data or {}).get("error", ""))[:300]}, 502)
                    self.audit("powerdns.notify", zid)
                    return self.send_json({"ok": True})
                action = str(body.get("action") or "replace").strip().lower()
                if action not in ("replace", "delete"):
                    return self.send_json({"error": "bad_action"}, 400)
                try:
                    rec_name, rec_type, rec_ttl, contents = _pdns_rrset_from_body(body, zid, require_contents=(action != "delete"))
                except ValueError as e:
                    return self.send_json({"error": str(e)}, 400)
                if action == "delete":
                    rrset = {"name": rec_name, "type": rec_type, "changetype": "DELETE", "records": []}
                else:
                    rrset = {"name": rec_name, "type": rec_type, "ttl": rec_ttl, "changetype": "REPLACE",
                             "records": [{"content": c, "disabled": False} for c in contents]}
                try:
                    _actor = (self._auth_session()[1] or {}).get("user") or ""
                except Exception:
                    _actor = ""
                dns_history_snapshot(zid, _actor, "rrset_" + action)
                st, data = pdns_patch_rrsets(zid, [rrset])
                if st == 404:
                    return self.send_json({"error": "zone_not_found"}, 404)
                if st not in (200, 204):
                    return self.send_json({"error": "powerdns_rrset_failed", "details": str((data or {}).get("error", ""))[:300]}, 502)
                self.audit("powerdns.rrset_" + action, zid, details="%s %s ttl=%s values=%d" % (rec_type, rec_name, rec_ttl, len(contents)))
                return self.send_json({"ok": True, "name": rec_name, "type": rec_type})
            if path == "/api/ejabberd/reload-config":
                _out, _err, _code = ej_result(["reload_config"], timeout=30)
                if _code != 0:
                    self.audit("ejabberd.reload_config", DOMAIN, result="failed", details=str(_err or _out or "")[:200])
                    return self.send_json({"error": "reload_config_failed", "details": str(_err or _out or "")[:300]}, 502)
                self.audit("ejabberd.reload_config", DOMAIN)
                return self.send_json({"ok": True})
            if path == "/api/backup":
                name, err = create_ejabberd_backup()
                if err:
                    return self.send_json({"error":"backup_failed","details":str(err)[:300]},502)
                self.audit("backup.create", name)
                return self.send_json({"ok":True,"name":name})
            if path == "/api/backup/restore":
                if str(body.get("confirm") or "").strip() != "RESTORE":
                    return self.send_json({"error":"bad_confirm","details":"Введите RESTORE в поле подтверждения"},400)
                _rname = safe_backup_name(body.get("name") or "")
                if not _rname or not _rname.startswith("ejabberd-") or not _rname.endswith(".backup"):
                    return self.send_json({"error":"bad_backup_name"},400)
                if not os.path.isfile(os.path.join(BACKUP_DIR, _rname)):
                    return self.send_json({"error":"backup_not_found"},404)
                _rerr = restore_ejabberd_backup(_rname)
                if _rerr:
                    self.audit("backup.restore", _rname, result="failed", details=str(_rerr)[:200])
                    return self.send_json({"error":"restore_failed","details":str(_rerr)[:300]},502)
                self.audit("backup.restore", _rname)
                invalidate_caches()
                return self.send_json({"ok":True,"name":_rname})
            if path == "/api/announce":
                _mode = str(body.get("mode") or "all").strip().lower()
                if _mode not in ("all", "online", "motd", "motd_delete"):
                    return self.send_json({"error":"bad_mode"},400)
                if _mode == "motd_delete":
                    _out, _err, _code = ej_result(["announce_motd_delete", DOMAIN], timeout=30)
                    if _code != 0:
                        return self.send_json({"error":"announce_failed","details":str(_err or _out or "")[:300]},502)
                    self.audit("announce.motd_delete", DOMAIN)
                    return self.send_json({"ok":True,"mode":_mode,"host":DOMAIN})
                _subject = " ".join(str(body.get("subject") or "Объявление Hydra").split())[:200] or "Объявление Hydra"
                _text = str(body.get("text") or body.get("body") or "").strip()
                if not _text or len(_text) > 2000:
                    return self.send_json({"error":"bad_text","details":"Текст объявления: 1–2000 символов"},400)
                _ctl_text = _text.replace("\r\n", "\n").replace("\r", "\n").replace("\n", "\\n")
                _cmd = {"all": "announce_send_all", "online": "announce_send_online",
                        "motd": "announce_motd_set_online"}[_mode]
                _out, _err, _code = ej_result([_cmd, DOMAIN, _subject, _ctl_text], timeout=120)
                if _code != 0:
                    self.audit("announce.send", _mode, result="failed", details=str(_err or _out or "")[:200])
                    return self.send_json({"error":"announce_failed","details":str(_err or _out or "")[:300]},502)
                self.audit("announce.send", _mode, details="subject=%s chars=%d" % (_subject[:80], len(_text)))
                return self.send_json({"ok":True,"mode":_mode,"host":DOMAIN,"subject":_subject})
            if path == "/api/admin/sessions/revoke":
                token, _sess = self._auth_session()
                sid = str(body.get("sid") or "").strip()
                all_except_current = bool(body.get("all_except_current"))
                _my_role = (_sess or {}).get("role") or "admin"
                _my_user = (_sess or {}).get("user") or ""
                revoked = 0
                with _auth_lock:
                    for t,s in list(_sessions.items()):
                        # Non-admins may only revoke their own sessions.
                        if _my_role != "admin" and s.get("user") != _my_user:
                            continue
                        if all_except_current and t != token:
                            _sessions.pop(t, None); revoked += 1
                        elif sid and s.get("sid") == sid:
                            _sessions.pop(t, None); revoked += 1
                self.audit("admin.sessions_revoke", sid or ("all_except_current" if all_except_current else ""), details="revoked=%d" % revoked)
                return self.send_json({"ok":True,"revoked":revoked})
            if path == "/api/export/snapshot":
                snap = {
                    "createdAt": int(time.time()*1000),
                    "users": cached("users", 10, user_rows),
                    "rooms": rooms_cached(),
                    "vhosts": cached("vhosts", 30, vhost_rows),
                    "acl": cached("acl", 120, acl_snapshot),
                }
                name = write_json_backup("export-snapshot", snap)
                self.audit("backup.export_snapshot", name)
                return self.send_json({"ok":True,"name":name})
            if path == "/api/maintenance/mam/purge":
                # preview by default
                dry = bool(body.get("dryRun", True))
                typ = str(body.get("type") or "all").strip().lower()
                if typ not in ("chat","groupchat","all"):
                    return self.send_json({"error":"bad_type"},400)
                try:
                    days = int(body.get("days", 0))
                except Exception:
                    days = 0
                days = max(0, min(36500, days))
                preview = {"mamCount": mam_count(force=True), "type": typ, "days": days}
                if dry:
                    return self.send_json({"ok":True,"dryRun":True,"preview":preview, "warning":"Удаление необратимо. Отправьте dryRun:false для выполнения."})
                out, err, code = ej_result(["delete_old_mam_messages", typ, str(days)], timeout=120)
                if code != 0:
                    return self.send_json({"error":"mam_purge_failed","details":(err or out or "")[:300]},502)
                self.audit("maintenance.mam_purge", "%s:%sd" % (typ, days), details=(out or "")[:200])
                return self.send_json({"ok":True,"dryRun":False,"result":(out or "").strip(),"preview":preview})
            if path == "/api/maintenance/offline/purge":
                dry = bool(body.get("dryRun", True))
                preview = {"offline": offline_count(force=True)}
                if dry:
                    return self.send_json({"ok":True,"dryRun":True,"preview":preview, "warning":"Удаление необратимо. Отправьте dryRun:false для выполнения."})
                out, err, code = ej_result(["delete_expired_messages"], timeout=120)
                if code != 0:
                    return self.send_json({"error":"offline_purge_failed","details":(err or out or "")[:300]},502)
                self.audit("maintenance.offline_purge", "expired", details=(out or "")[:200])
                return self.send_json({"ok":True,"dryRun":False,"result":(out or "").strip(),"preview":preview})
            if path == "/api/sessions/kick_user":
                try:
                    user, host, _ = session_target(body)
                except ValueError as e:
                    return self.send_json({"error": str(e)}, 400)
                kicked_sessions, ok = kick_user(user, host)
                if not ok: return self.send_json({"error":"kick_user_failed"}, 502)
                target = user + "@" + host
                self.audit("session.kick_user", target)
                return self.send_json({"ok": True, "kickedSessions": kicked_sessions})
            if path == "/api/sessions/kick_session":
                try:
                    user, host, jid_resource = session_target(body)
                    if "resource" in body:
                        resource = body.get("resource")
                    else:
                        resource = jid_resource
                    if not valid_resource(resource): raise ValueError("bad_resource")
                    reason = body.get("reason", "admin panel")
                    if reason is None: reason = "admin panel"
                    if not valid_reason(reason): raise ValueError("bad_reason")
                except ValueError as e:
                    return self.send_json({"error": str(e)}, 400)
                if not kick_session(user, host, resource, reason):
                    return self.send_json({"error":"kick_session_failed"}, 502)
                target = user + "@" + host + "/" + resource
                self.audit("session.kick_session", target)
                return self.send_json({"ok": True})
            if path in ("/api/rooms/maintenance/destroy-empty", "/api/rooms/maintenance/destroy-unused"):
                _unused = path.endswith("destroy-unused")
                if str(body.get("confirm") or "").strip() != "PURGE":
                    return self.send_json({"error":"bad_confirm","details":"Введите PURGE в поле подтверждения"},400)
                try:
                    _days = max(7, min(3650, int(body.get("days") or 90)))
                except Exception:
                    _days = 90
                if _unused:
                    _before = lines(ej(["rooms_unused_list", MUC_SERVICE, str(_days)], timeout=20))
                    _cmd_args = ["rooms_unused_destroy", MUC_SERVICE, str(_days)]
                    _audit_action = "room.destroy_unused"
                else:
                    _before = lines(ej(["rooms_empty_list", MUC_SERVICE], timeout=20))
                    _cmd_args = ["rooms_empty_destroy", MUC_SERVICE]
                    _audit_action = "room.destroy_empty"
                _out, _err, _code = ej_result(_cmd_args, timeout=180)
                if _code != 0:
                    return self.send_json({"error":"rooms_destroy_failed","details":str(_err or _out or "")[:300]},502)
                _gone_labels = []
                for _row in _before or []:
                    _label = str(_row).strip().split("@")[0].strip()
                    if _label:
                        _gone_labels.append(_label)
                if _gone_labels:
                    _dns_sync_batch("channel", _gone_labels, delete=True)
                invalidate_caches()
                self.audit(_audit_action, MUC_SERVICE, details="rooms=%d days=%d" % (len(_gone_labels), _days if _unused else 0))
                return self.send_json({"ok":True,"destroyed":len(_gone_labels),"days":_days if _unused else None,"result":(_out or "").strip()[:500]})
            if path == "/api/rooms":
                name=(body.get("name") or "").strip().lower(); title=(body.get("title") or name).strip(); desc=(body.get("description") or "").strip()
                if not safe_name(name): return self.send_json({"error":"bad_room_name"},400)
                ej(["create_room", name, MUC_SERVICE, DOMAIN])
                for k,v in [("title",title[:255]),("description",desc[:2000]),("public","true" if body.get("public",True) else "false"),("members_only","true" if body.get("membersOnly") else "false"),("persistent","true" if body.get("persistent",True) else "false"),("moderated","true" if body.get("moderated",True) else "false"),("mam","true" if body.get("mam",True) else "false")]:
                    ej(["change_room_option", name, MUC_SERVICE, k, v])
                owner=(body.get("owner") or "").strip().lower()
                if owner:
                    user, host = (owner.split("@",1)+[DOMAIN])[:2] if "@" in owner else (owner,DOMAIN)
                    if not valid_localpart(user) or not valid_host(host):
                        return self.send_json({"error":"bad_owner"},400)
                    ej(["set_room_affiliation", name, MUC_SERVICE, user, host, "owner"])
                self.audit("room.create", name); return self.send_json({"ok":True,"jid":name+"@"+MUC_SERVICE})
            if path == "/api/bots":
                name = (body.get("name") or "").strip().lower()
                owner = (body.get("owner") or "alice@localhost").strip().lower()
                if not BOT_NAME_RE.match(name):
                    return self.send_json({"error": "bad_bot_name"}, 400)
                bots = bots_load()
                if name in bots:
                    return self.send_json({"error": "bot_exists"}, 409)
                if name in lines(ej(["registered_users", DOMAIN], timeout=15)):
                    return self.send_json({"error": "user_exists"}, 409)
                owner = (body.get("owner") or "alice@localhost").strip().lower()
                if "@" in owner:
                    _ou, ohost = owner.split("@", 1)
                    if not valid_localpart(_ou) or not valid_host(ohost):
                        return self.send_json({"error": "bad_owner"}, 400)
                elif not valid_localpart(owner):
                    return self.send_json({"error": "bad_owner"}, 400)
                _bs = getattr(botfather_api, "botsecrets", None)
                xmpp_password = secrets.token_urlsafe(32)
                api_token = _bs.generate_api_token(name) if _bs else secrets.token_urlsafe(32)
                ej_secret(["register", name, DOMAIN], xmpp_password, timeout=15)
                if name not in lines(ej(["registered_users", DOMAIN], timeout=15)):
                    return self.send_json({"error": "register_failed"}, 502)
                if _bs:
                    try:
                        _bs.set_bot_secret(name, xmpp_password=xmpp_password,
                                           api_token=api_token)
                    except Exception:
                        return self.send_json({"error": "secret_store_failed"}, 500)
                bots[name] = {"owner": owner, "created": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
                              "token_sha256": hashlib.sha256(api_token.encode()).hexdigest(),
                              "api_token_sha256": hashlib.sha256(api_token.encode()).hexdigest(),
                              "xmpp_pass_sha256": hashlib.sha256(xmpp_password.encode()).hexdigest(),
                              "webhook_url": None, "webhook_secret": None,
                              "public": False, "moderation_status": "approved",
                              "tags": []}
                bots_save(bots)
                _dns_sync_batch("bot", [name])
                self.audit("bot.create", name)
                return self.send_json({"ok": True, "name": name, "jid": name + "@" + DOMAIN, "token": api_token})

            if path == "/api/users":
                user = (body.get("user") or body.get("localpart") or "").strip().lower(); password = body.get("password") or ""
                if not valid_localpart(user): return self.send_json({"error":"bad_localpart"},400)
                if not password or len(password) > 256: return self.send_json({"error":"bad_password"},400)
                ej_secret(["register", user, DOMAIN], password)
                _assign_default_avatar(user)
                self.audit("user.create", user); return self.send_json({"ok": True, "user": user})
            if path == "/api/users/bulk":
                action = (body.get("action") or "").strip().lower()
                users = body.get("users") or []
                reason = (body.get("reason") or "admin panel")
                if not isinstance(reason, str): reason = "admin panel"
                reason = reason[:200]
                if action not in ("ban", "unban", "delete", "kick"):
                    return self.send_json({"error": "bad_action"}, 400)
                if not isinstance(users, list) or not users:
                    return self.send_json({"error": "bad_users"}, 400)
                users = list(dict.fromkeys([str(u).strip().lower() for u in users if str(u).strip()]))[:200]
                results = []
                ok_count = 0
                for localpart in users:
                    if not valid_localpart(localpart):
                        results.append({"user": localpart, "ok": False, "error": "bad_localpart"})
                        continue
                    try:
                        if action == "ban":
                            out, err, code = ej_result(["ban_account", localpart, DOMAIN, reason])
                        elif action == "unban":
                            out, err, code = ej_result(["unban_account", localpart, DOMAIN])
                        elif action == "delete":
                            out, err, code = ej_result(["unregister", localpart, DOMAIN])
                        else:  # kick
                            _kicked, kicked_ok = kick_user(localpart, DOMAIN)
                            code = 0 if kicked_ok else 1
                            err = "" if kicked_ok else "kick_failed"
                        if code == 0:
                            ok_count += 1
                            if action == "delete":
                                _dns_sync_batch("member", [localpart], delete=True)
                            self.audit("user." + action, localpart, details="bulk")
                            results.append({"user": localpart, "ok": True})
                        else:
                            results.append({"user": localpart, "ok": False, "error": (err or "failed")[:120]})
                    except Exception as e:
                        results.append({"user": localpart, "ok": False, "error": str(e)[:120]})
                if ok_count:
                    try:
                        alert_event(
                            "Панель", "Массовая операция выполнена",
                            {"Действие": action, "Успешно": ok_count, "Всего": len(results)},
                            ok=True, label="Событие", cooldown=0,
                            key="bulk:%s:%d:%d" % (action, ok_count, int(time.time())),
                        )
                    except Exception:
                        pass
                return self.send_json({"ok": True, "action": action, "count": len(results), "okCount": ok_count, "results": results})
            parts = [x for x in path.split("/") if x]
            if len(parts)==4 and parts[:2]==["api","rooms"]:
                room=(parts[2] or "").strip().lower(); 
                if not safe_name(room): return self.send_json({"error":"bad_room_name"},400)
                if parts[3]=="destroy":
                    try:
                        detail = room_detail(room)
                        write_json_backup("room-" + room, {"room": detail, "deletedAt": int(time.time()*1000)})
                    except Exception:
                        pass
                    ej(["destroy_room",room,MUC_SERVICE]); self.audit("room.destroy",room); return self.send_json({"ok":True})
            if len(parts) == 4 and parts[:2] == ["api", "rooms"] and parts[3] == "options":
                room = (parts[2] or "").strip().lower()
                if not safe_name(room): return self.send_json({"error":"bad_room_name"},400)
                opts = []
                def add_bool(key, opt_name):
                    if key in body:
                        opts.append((opt_name, "true" if bool(body.get(key)) else "false"))
                if "title" in body:
                    opts.append(("title", str(body.get("title") or "")[:255]))
                if "description" in body:
                    opts.append(("description", str(body.get("description") or "")[:2000]))
                add_bool("public", "public")
                add_bool("membersOnly", "members_only")
                add_bool("members_only", "members_only")
                add_bool("moderated", "moderated")
                add_bool("persistent", "persistent")
                add_bool("mam", "mam")
                dedup = {}
                for k,v in opts: dedup[k]=v
                for k,v in dedup.items():
                    ej(["change_room_option", room, MUC_SERVICE, k, v])
                self.audit("room.options", room, details=",".join(dedup.keys()))
                return self.send_json({"ok": True, "updated": list(dedup.keys())})
            if len(parts)==4 and parts[:2]==["api","rooms"] and parts[3]=="affiliation":
                room=(parts[2] or "").strip().lower(); jid=(body.get("jid") or "").strip().lower(); aff=(body.get("affiliation") or "").strip().lower()
                if aff=="subscriber": aff="member"
                if aff not in ("owner","admin","member","none","outcast"): return self.send_json({"error":"bad_affiliation"},400)
                if not safe_name(room): return self.send_json({"error":"bad_room_name"},400)
                user, host=(jid.split("@",1)+[DOMAIN])[:2] if "@" in jid else (jid,DOMAIN)
                if not valid_localpart(user): return self.send_json({"error":"bad_user"},400)
                if not valid_host(host): return self.send_json({"error":"bad_host"},400)
                ej(["set_room_affiliation",room,MUC_SERVICE,user,host,aff]); self.audit("room.affiliation",room+":"+jid+":"+aff); return self.send_json({"ok":True})
            if len(parts)==5 and parts[:2]==["api","rooms"] and parts[3]=="invites":
                room=(parts[2] or "").strip().lower()
                if not safe_name(room): return self.send_json({"error":"bad_room_name"},400)
                room_full=_invite_room_full(room); action=parts[4]
                if action=="create":
                    creator=_invite_bare(body.get("creator") or "")
                    if not creator:
                        _t,_s=self._auth_session(); creator=((_s or {}).get("user") or "admin")+"@"+DOMAIN
                    try: days=max(0,min(3650,int(body.get("days") or 0)))
                    except Exception: return self.send_json({"error":"bad_days"},400)
                    try: maxuses=max(0,min(1000000,int(body.get("maxuses") or 0)))
                    except Exception: return self.send_json({"error":"bad_maxuses"},400)
                    req_needed=1 if body.get("requestneeded") else 0
                    out,err=_ej_call(["hg_invite_create",room_full,creator,days,maxuses,req_needed])
                    if out is None: return self.send_json({"error":"invite_create_failed","detail":err},502)
                    token=""
                    for ln in reversed(lines(out)):
                        if _INVITE_TOKEN_RE.match(ln.strip().lower()): token=ln.strip().lower(); break
                    if not token: return self.send_json({"error":"invite_create_bad_reply"},502)
                    self.audit("room.invite_create",room,details="creator="+creator+" days="+str(days)+" maxuses="+str(maxuses)+" requestneeded="+str(req_needed)+" hash="+hashlib.sha256(token.encode()).hexdigest()[:12])
                    return self.send_json({"ok":True,"token":token,"room":room_full})
                if action=="revoke":
                    token=_invite_token_ok(body.get("token") or "")
                    if not token: return self.send_json({"error":"bad_token"},400)
                    out,err=_ej_call(["hg_invite_revoke",token])
                    if out is None: return self.send_json({"error":"invite_revoke_failed","detail":err},502)
                    self.audit("room.invite_revoke",room,details="hash="+hashlib.sha256(token.encode()).hexdigest()[:12])
                    return self.send_json({"ok":True})
                if action=="redeem":
                    token=_invite_token_ok(body.get("token") or "")
                    user=_invite_bare(body.get("user") or "")
                    if not _INVITE_TOKEN_RE.match(token or ""): return self.send_json({"error":"bad_token"},400)
                    if not user: return self.send_json({"error":"bad_user"},400)
                    out,err=_ej_call(["hg_invite_redeem",token,user,room_full])
                    if out is None: return self.send_json({"error":"invite_redeem_failed","detail":err},502)
                    status=""
                    for ln in reversed(lines(out)):
                        if ln.strip().lower() in ("approved","pending"): status=ln.strip().lower(); break
                    if not status: return self.send_json({"error":"invite_redeem_bad_reply"},502)
                    self.audit("room.invite_redeem",room+":"+user,details="status="+status)
                    return self.send_json({"ok":True,"status":status})
                if action in ("approve","reject"):
                    user=_invite_bare(body.get("user") or "")
                    if not user: return self.send_json({"error":"bad_user"},400)
                    upart,uhost=(user.split("@",1)+[DOMAIN])[:2]
                    cmd="hg_invite_approve" if action=="approve" else "hg_invite_reject"
                    out,err=_ej_call([cmd,room_full,user])
                    if out is None: return self.send_json({"error":"invite_"+action+"_failed","detail":err},502)
                    if action=="approve":
                        ej(["set_room_affiliation",room,MUC_SERVICE,upart,uhost,"member"])
                    self.audit("room.invite_"+action,room+":"+user)
                    return self.send_json({"ok":True})
                return self.send_json({"error":"unknown_invite_action"},404)
            if len(parts)==4 and parts[:2]==["api","users"] and parts[3] in ("ban","unban"):
                user=(parts[2] or "").strip().lower(); 
                if not valid_localpart(user): return self.send_json({"error":"bad_localpart"},400)
                if parts[3]=="ban":
                    reason = body.get("reason","admin panel")
                    if not isinstance(reason, str): reason = "admin panel"
                    ej(["ban_account", user, DOMAIN, reason[:200]]); self.audit("user.ban", user, details=("reason=" + reason[:120]))
                else:
                    ej(["unban_account", user, DOMAIN]); self.audit("user.unban", user)
                return self.send_json({"ok": True})
            if len(parts)==4 and parts[:2]==["api","users"] and parts[3]=="kick":
                user=(parts[2] or "").strip().lower()
                if not valid_localpart(user): return self.send_json({"error":"bad_localpart"},400)
                kicked_sessions, ok = kick_user(user, DOMAIN)
                if not ok: return self.send_json({"error":"kick_user_failed"}, 502)
                self.audit("user.kick", user + "@" + DOMAIN, details=("sessions=" + str(kicked_sessions)))
                return self.send_json({"ok": True, "kickedSessions": kicked_sessions})
            if len(parts)==4 and parts[:2]==["api","users"] and parts[3]=="password":
                user=(parts[2] or "").strip().lower(); password=body.get("password") or ""
                if not valid_localpart(user): return self.send_json({"error":"bad_localpart"},400)
                if not password or len(password)>256: return self.send_json({"error":"bad_password"},400)
                ej_secret(["change_password", user, DOMAIN], password); self.audit("user.password", user); return self.send_json({"ok": True})
            if len(parts) == 4 and parts[:2] == ["api", "bots"] and parts[3] == "token":
                name = (parts[2] or "").strip().lower()
                bots = bots_load()
                if name not in bots:
                    return self.send_json({"error": "bot_not_found"}, 404)
                token = secrets.token_urlsafe(32)
                ej_secret(["change_password", name, DOMAIN], token, timeout=15)
                bots[name]["token"] = token
                bots[name]["token_sha256"] = hashlib.sha256(token.encode()).hexdigest()
                bots[name]["api_token_sha256"] = hashlib.sha256(token.encode()).hexdigest()
                try:
                    import botsecrets as _bsec
                    _bsec.set_bot_secret(name, xmpp_password=token, api_token=token)
                except Exception:
                    pass
                bots_save(bots)
                self.audit("bot.token", name)
                return self.send_json({"ok": True, "token": token})
            if len(parts) == 4 and parts[:2] == ["api", "bots"] and parts[3] == "webhook":
                name = (parts[2] or "").strip().lower()
                bots = bots_load()
                if name not in bots:
                    return self.send_json({"error": "bot_not_found"}, 404)
                url = (body.get("url") or "").strip()
                if url:
                    pu = urllib.parse.urlparse(url)
                    if pu.scheme not in ("http", "https") or not pu.netloc:
                        return self.send_json({"error": "bad_url"}, 400)
                bots[name]["webhook_url"] = url or None
                bots[name]["webhook_secret"] = (body.get("secret") or "").strip() or None
                bots_save(bots)
                self.audit("bot.webhook", name)
                return self.send_json({"ok": True})
            return self.send_json({"error":"not_found","path":path},404)
        except Exception as e:
            try:
                self.audit(path, "", result="error", details=str(e)[:300])
            except Exception:
                pass
            print(json.dumps({"time": int(time.time()*1000), "api_error": str(e)[:500], "path": path}, ensure_ascii=False), flush=True)
            return self.send_json({"error": "internal_error"}, 500)

    def do_DELETE(self):
        parsed=urllib.parse.urlparse(self.path); parts=[x for x in parsed.path.split("/") if x]
        path = parsed.path.rstrip("/")
        # Виджеты отключены в базовой версии продукта: публичный API закрыт.
        if path.startswith("/api/v1/widgets"):
            return self.send_json({"error": "widgets_disabled"}, 410)
        try:
            if not self._check_auth("DELETE", path if path.startswith("/api/") else "/api/" + "/".join(parts)):
                return
            invalidate_caches()
            if len(parts)==4 and parts[:3]==["api","admin","accounts"]:
                _target = urllib.parse.unquote(parts[3]).strip().lower()
                _tok, _sess = self._auth_session()
                if _target == ADMIN_USERNAME:
                    return self.send_json({"error": "builtin_account"}, 403)
                if _target == ((_sess or {}).get("user") or ""):
                    return self.send_json({"error": "cannot_delete_self"}, 400)
                _users = _load_admin_accounts()
                if _target not in _users:
                    return self.send_json({"error": "account_not_found"}, 404)
                _users.pop(_target, None)
                _save_admin_accounts(_users)
                with _auth_lock:
                    for _t, _s in list(_sessions.items()):
                        if _s.get("user") == _target:
                            _sessions.pop(_t, None)
                self.audit("admin.account_delete", _target)
                return self.send_json({"ok": True})
            if len(parts)==3 and parts[:2]==["api","rooms"]:
                room=(parts[2] or "").strip().lower(); 
                if not safe_name(room): return self.send_json({"error":"bad_room_name"},400)
                try:
                    detail = room_detail(room)
                    write_json_backup("room-" + room, {"room": detail, "deletedAt": int(time.time()*1000)})
                except Exception:
                    pass
                ej(["destroy_room",room,MUC_SERVICE]); _dns_sync_batch("channel", [room], delete=True); self.audit("room.destroy",room); return self.send_json({"ok":True})
            if len(parts)==3 and parts[:2]==["api","users"]:
                user=(parts[2] or "").strip().lower(); 
                if not valid_localpart(user): return self.send_json({"error":"bad_localpart"},400)
                ej(["unregister", user, DOMAIN]); _dns_sync_batch("member", [user], delete=True)
                try:
                    from hg_panel import mail_admin as _ma
                    _ma.delete_mailbox(user + "@" + DOMAIN)
                except Exception:
                    pass
                self.audit("user.delete", user); return self.send_json({"ok": True})
            if len(parts) == 3 and parts[:2] == ["api", "bots"]:
                name = (parts[2] or "").strip().lower()
                if not BOT_NAME_RE.match(name):
                    return self.send_json({"error": "bad_bot_name"}, 400)
                bots = bots_load()
                ej(["unregister", name, DOMAIN])
                bots.pop(name, None)
                bots_save(bots)
                _dns_sync_batch("bot", [name], delete=True)
                self.audit("bot.delete", name)
                return self.send_json({"ok": True})
            if len(parts) == 4 and parts[:3] == ["api", "powerdns", "zones"]:
                try:
                    zid = _pdns_zone_id(urllib.parse.unquote(parts[3]))
                except ValueError as e:
                    return self.send_json({"error": str(e)}, 400)
                try:
                    _actor = (self._auth_session()[1] or {}).get("user") or ""
                except Exception:
                    _actor = ""
                dns_history_snapshot(zid, _actor, "zone_delete")
                st, data = pdns_request("DELETE", "/api/v1/servers/localhost/zones/" + urllib.parse.quote(zid, safe=""))
                if st == 404:
                    return self.send_json({"error": "zone_not_found"}, 404)
                if st not in (200, 204):
                    return self.send_json({"error": "powerdns_zone_delete_failed", "details": str((data or {}).get("error", ""))[:300]}, 502)
                self.audit("powerdns.zone_delete", zid)
                return self.send_json({"ok": True})
            if len(parts) == 4 and parts[:2] == ["api", "bots"] and parts[3] == "webhook":
                name = (parts[2] or "").strip().lower()
                bots = bots_load()
                if name in bots:
                    bots[name]["webhook_url"] = None
                    bots[name]["webhook_secret"] = None
                    bots_save(bots)
                self.audit("bot.webhook_clear", name)
                return self.send_json({"ok": True})
            if re.fullmatch(r"/api/v1/catalog/([a-z0-9_]+)/install", path):
                if not _rate_hit("catalog_uninstall", self.client_ip(), 30, 60):
                    return self.send_json({"error": "rate_limited"}, 429)
                qs = urllib.parse.parse_qs(parsed.query)
                _uid = ""
                try:
                    _uid = catalog_valid_user(self._me_user_bare() or "")
                except Exception:
                    _uid = ""
                if not _uid:
                    return self.send_json({"error": "bad_user"}, 400)
                _item_id = path.rsplit("/", 2)[1]
                _res, _err = catalog_uninstall(_uid, _item_id)
                if _err == "not_found":
                    return self.send_json({"error": "not_found"}, 404)
                return self.send_json(_res)
            # --- Catalog v1 miniapps (P1): owner-scoped delete (self-authenticated).
            _md = re.fullmatch(r"/api/v1/miniapps/([a-z0-9_]+)", path)
            if _md:
                if not _rate_hit("miniapps_delete", self.client_ip(), 30, 60):
                    return self.send_json({"error": "rate_limited"}, 429)
                qs = urllib.parse.parse_qs(parsed.query)
                _uid, _uerr = self._miniapp_uid(legacy_apps=("botfather_app",))
                if _uerr:
                    return self.send_json({"error": _uerr}, 401 if _uerr == "bad_signature" else 400)
                _ok, _err = submissions.delete_item(_uid, _md.group(1))
                if _err:
                    return self.send_json({"error": _err}, _miniapp_error_code(_err))
                self.audit("miniapp.delete", _md.group(1), user=_uid)
                return self.send_json({"ok": True})
            return self.send_json({"error":"not_found"},404)
        except Exception as e:
            try:
                self.audit(path, "", result="error", details=str(e)[:300])
            except Exception:
                pass
            print(json.dumps({"time": int(time.time()*1000), "api_error": str(e)[:500], "path": path}, ensure_ascii=False), flush=True)
            return self.send_json({"error": "internal_error"}, 500)

if __name__ == "__main__":
    _load_admin_password()
    # P2: _load_admin_password присваивает ADMIN_PASSWORD в namespace
    # hg_panel.auth; Handler читает имя из этого модуля — синхронизируем.
    import hg_panel.auth as _auth_mod
    ADMIN_PASSWORD = _auth_mod.ADMIN_PASSWORD
    audit_init()
    metrics_init()
    try:
        kpi_init()
    except Exception:
        pass
    if WARM_ENABLED:
        threading.Thread(target=_warm_loop, name="admin-cache-warmer", daemon=True).start()
    ThreadingHTTPServer((HOST, PORT), Handler).serve_forever()
