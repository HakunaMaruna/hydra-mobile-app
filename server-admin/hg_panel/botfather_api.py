"""Серверный слой BotFather mini app (P3).

Веб-мини-приложение «BotFather» повторяет то, что умеет XMPP-бот: создание
ботов, выдача/перевыпуск токена, правку профиля и публикацию мини-приложений
на модерацию.

Почему отдельный модуль, а не прямой вызов ``server/botfather/botfather.py``:
тот живёт в процессе ejabberd-бота, в другом каталоге и со своим окружением.
Общее у них только файл ``bots.json`` — поэтому запись всегда идёт под общим
``flock`` и atomic replace. Без этого панель, BotFather и TokenBot затирали бы
друг другу токены (ровно та же причина, что в ``_mutate_bots`` у бота).

Хранилище ботов: ``/opt/botfather/bots.json`` (env ``BOTS_FILE``).
"""
import contextlib
import fcntl
import hashlib
import hmac
import json
import os
import re
import secrets
import time
import urllib.parse
import uuid

from . import catalog
from . import miniapps
from . import submissions
from .core import BOTS_FILE, DOMAIN, ej_secret_result, invalidate_caches, registered_users
from .public_api import normalize_tags

BOTS_LOCK = BOTS_FILE + ".lock"
# Публичный базовый адрес для ссылок «профиль бота».
PUBLIC_BASE = os.environ.get("MINIAPP_PUBLIC_BASE", "https://hydrachat.online")

BOT_NAME_RE = re.compile(r"^[a-z][a-z0-9_]{1,25}_bot$")

# Запрещённые имена. Основа списка должна совпадать с _RESERVED_STEMS в
# server/botfather/botfather.py (там же производятся <основа>_bot и системные
# боты; паритет проверяет tools/test_botname_rules_parity.py).
_RESERVED_STEMS = frozenset({
    "admin", "administrator", "alice", "bob", "botfather", "support",
    "system", "root", "xmpp", "server", "official", "help", "test", "null",
    "webmaster", "postmaster", "hydra", "haligali", "hali", "gali",
    "moderator", "mod", "owner", "api", "users", "user", "channels",
    "channel", "groups", "group", "chat", "chats", "search", "catalog",
    "settings", "profile", "news", "info", "about", "login", "register",
    "home", "welcome", "security", "abuse", "service", "staff", "team",
    "mail", "press", "office", "tokenbot",
})
RESERVED = _RESERVED_STEMS | frozenset(s + "_bot" for s in _RESERVED_STEMS) | frozenset({
    # системные боты, у которых нет одноимённого аккаунта-основы
    "hgmonitor_bot",
})

DESCRIPTION_MAX = 512
ABOUT_MAX = 120
DISPLAY_NAME_MAX = 64


def _env_int(name, default):
    try:
        return int(os.environ.get(name, "") or default)
    except Exception:
        return default


# Квоты совпадают с XMPP-ботом (см. server/botfather/botfather.py), иначе
# пользователь обходил бы лимиты через mini app.
BOT_QUOTA_PER_OWNER = _env_int("BOT_QUOTA_PER_OWNER", 5)
BOT_CREATE_WINDOW_SEC = _env_int("BOT_CREATE_WINDOW_SEC", 86400)
BOT_CREATE_MAX_PER_WINDOW = _env_int("BOT_CREATE_MAX_PER_WINDOW", 3)


# --- Storage (shared flock with the XMPP bot) --------------------------------

@contextlib.contextmanager
def _bots_lock():
    """Эксклюзивная блокировка общего bots.json (тот же .lock, что у бота)."""
    os.makedirs(os.path.dirname(BOTS_LOCK) or ".", exist_ok=True)
    lockf = open(BOTS_LOCK, "a+")
    try:
        fcntl.flock(lockf, fcntl.LOCK_EX)
        yield
    finally:
        try:
            fcntl.flock(lockf, fcntl.LOCK_UN)
        finally:
            lockf.close()


def _read_bots():
    """Прочитать bots.json. Вызывать только под _bots_lock (не обязательно для GET)."""
    try:
        with open(BOTS_FILE, "r", encoding="utf-8") as f:
            data = json.load(f)
        return data if isinstance(data, dict) else {}
    except Exception:
        return {}


def _write_bots(bots):
    """Atomic replace + 0600: файл содержит токены ботов."""
    tmp = BOTS_FILE + ".tmp-%d" % os.getpid()
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(bots, f, ensure_ascii=False, indent=1)
    os.chmod(tmp, 0o600)
    os.replace(tmp, BOTS_FILE)


def _sync_dns(name, delete=False):
    """DNS-запись бота в PowerDNS. Побочная операция: ошибку глотаем, чтобы
    недоступный DNS не ломал создание бота (запись пересоздастся при синке)."""
    try:
        from .alerts import _dns_sync_batch
        _dns_sync_batch("bot", [name], delete=delete)
    except Exception:
        pass


# --- Pure helpers (unit-tested) ----------------------------------------------

def name_problem(raw):
    """Код ошибки для имени бота или '' если имя допустимо.

    Держим коды (а не текст) — их маппит в HTTP ``_miniapp_error_code``,
    а человеческий текст показывает mini app.
    """
    name = str(raw or "").strip().lower().lstrip("@")
    if not name:
        return "bad_bot_name"
    # Запрещённые имена проверяем до формы: так системные аккаунты (tokenbot)
    # получают честный код "reserved", а не общий "bad_bot_name".
    if name in RESERVED:
        return "reserved"
    if not name.endswith("_bot"):
        return "bad_bot_name"
    if len(name) < 6 or len(name) > 30:
        return "bad_bot_name"
    if not BOT_NAME_RE.match(name):
        return "bad_bot_name"
    return ""


def creation_denied(bots, owner, now_ts=None):
    """Код отказа по квотам ('quota_exceeded') или '' если создавать можно."""
    now = time.time() if now_ts is None else float(now_ts)
    mine = [r for r in (bots or {}).values() if (r or {}).get("owner") == owner]
    if BOT_QUOTA_PER_OWNER > 0 and len(mine) >= BOT_QUOTA_PER_OWNER:
        return "quota_exceeded"
    if BOT_CREATE_MAX_PER_WINDOW > 0 and BOT_CREATE_WINDOW_SEC > 0:
        recent = sum(1 for r in mine if now - _created_ts(r) < BOT_CREATE_WINDOW_SEC)
        if recent >= BOT_CREATE_MAX_PER_WINDOW:
            return "quota_exceeded"
    return ""


def _created_ts(rec):
    raw = (rec or {}).get("created") or ""
    if not raw:
        return 0.0
    try:
        from datetime import datetime
        return datetime.fromisoformat(str(raw).replace("Z", "+00:00")).timestamp()
    except Exception:
        return 0.0


def profile_url(name):
    return PUBLIC_BASE.rstrip("/") + "/b/" + str(name or "")


def _masked(token):
    token = str(token or "")
    return "•••" + token[-4:] if len(token) >= 4 else ("•••" if token else "")


def _commands_count(rec):
    cmds = (rec or {}).get("commands")
    if isinstance(cmds, dict):
        return len(cmds)
    if isinstance(cmds, list):
        return len(cmds)
    return 0


def bot_view(name, rec):
    """Публичное представление бота. Токен НЕ отдаётся (только маска и флаг)."""
    rec = rec or {}
    token = str(rec.get("token") or "")
    return {
        "name": name,
        "jid": name + "@" + DOMAIN,
        "username": name,
        "display_name": rec.get("display_name") or rec.get("displayName") or name,
        "owner": rec.get("owner") or "",
        "description": rec.get("description") or "",
        "about_text": rec.get("about_text") or rec.get("about") or "",
        "tags": normalize_tags(rec.get("tags")),
        # Fail-closed: бот публичен только после явного включения публикации.
        "public": rec.get("public") is True,
        "created": rec.get("created") or "",
        "profile_url": profile_url(name),
        "has_token": bool(token or rec.get("token_sha256")),
        "token_masked": _masked(token),
        "commands_count": _commands_count(rec),
    }


# --- Owner-scoped operations -------------------------------------------------

def list_bots(owner):
    uid = catalog.catalog_valid_user(owner)
    if not uid:
        return {"bots": []}
    with _bots_lock():
        bots = _read_bots()
    return {"bots": [bot_view(n, r) for n, r in sorted(bots.items())
                     if (r or {}).get("owner") == uid]}


def get_bot(owner, name):
    """-> (bot_view, None) | (None, 'not_found'|'forbidden')."""
    uid = catalog.catalog_valid_user(owner)
    name = str(name or "").strip().lower()
    with _bots_lock():
        rec = _read_bots().get(name)
    if not rec:
        return None, "not_found"
    if str(rec.get("owner") or "") != uid:
        return None, "forbidden"
    return bot_view(name, rec), None


def create_bot(owner, name, description=""):
    """Зарегистрировать бота и вернуть токен ОДИН раз.

    -> ({"name","jid","profile_url","token","bot"}, None) | (None, code)
    """
    uid = catalog.catalog_valid_user(owner)
    if not uid:
        return None, "bad_user"
    name = str(name or "").strip().lower().lstrip("@")
    code = name_problem(name)
    if code:
        return None, code
    description = str(description or "").strip()[:DESCRIPTION_MAX]

    # Проверки под блокировкой, но без внешних вызовов: ejabberdctl может
    # отвечать секунды, держать flock всё это время нельзя (заблокирует бота).
    # Поэтому список зарегистрированных аккаунтов читаем ДО лока (ejabberdctl
    # под flock остановил бы XMPP-бота), а внутри лока — только файл.
    invalidate_caches()  # свежий список пользователей, иначе реестр из кэша
    registered = _registered_locals()
    with _bots_lock():
        bots = _read_bots()
        rec = bots.get(name)
        if rec is not None and str((rec or {}).get("owner") or "") != uid:
            return None, "bot_exists"
        if name in registered:
            return None, "bot_exists"
        code = creation_denied(bots, uid)
        if code:
            return None, code

    token = secrets.token_urlsafe(32)
    _out, _err, rc = ej_secret_result(["register", name, DOMAIN], token, timeout=15)
    if rc != 0:
        return None, "register_failed"
    # Проверяем rc-ом check_password, а не списком пользователей: список
    # кэшируется/может быть неконсистентным сразу после register.
    _out, _err, rc = ej_secret_result(["check_password", name, DOMAIN], token, timeout=15)
    if rc != 0:
        return None, "register_failed"

    rec = {
        "owner": uid,
        "created": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
        "token": token,
        "token_sha256": hashlib.sha256(token.encode()).hexdigest(),
        "webhook_url": None,
        "webhook_secret": None,
        # Приватный по умолчанию: создание != публикация в каталоге.
        "public": False,
        "tags": [],
    }
    if description:
        rec["description"] = description
    with _bots_lock():
        bots = _read_bots()
        existing = bots.get(name)
        # Гонка: за время register имя мог занять другой владелец.
        if existing is not None and str((existing or {}).get("owner") or "") != uid:
            return None, "bot_exists"
        bots[name] = rec
        _write_bots(bots)
    invalidate_caches()
    _sync_dns(name)
    return {
        "name": name,
        "jid": name + "@" + DOMAIN,
        "profile_url": profile_url(name),
        "token": token,
        "bot": bot_view(name, rec),
    }, None


def bot_token(owner, name, reissue=False):
    """Показать сохранённый токен или выпустить новый. -> (dict, None) | (None, code)."""
    uid = catalog.catalog_valid_user(owner)
    name = str(name or "").strip().lower()
    with _bots_lock():
        rec = _read_bots().get(name)
    if not rec:
        return None, "not_found"
    if str(rec.get("owner") or "") != uid:
        return None, "forbidden"
    if not reissue:
        token = str(rec.get("token") or "")
        # У части ботов хранится только token_sha256 (наследие TokenBot):
        # показать нечего, честнее попросить перевыпуск.
        if not token:
            return None, "no_token"
        return {"name": name, "token": token}, None
    token = secrets.token_urlsafe(32)
    _out, _err, rc = ej_secret_result(["change_password", name, DOMAIN], token, timeout=15)
    if rc != 0:
        return None, "register_failed"
    _out, _err, rc = ej_secret_result(["check_password", name, DOMAIN], token, timeout=15)
    if rc != 0:
        return None, "register_failed"
    with _bots_lock():
        bots = _read_bots()
        rec = bots.get(name) or rec
        rec["token"] = token
        rec["token_sha256"] = hashlib.sha256(token.encode()).hexdigest()
        bots[name] = rec
        _write_bots(bots)
    return {"name": name, "token": token}, None


def update_bot(owner, name, payload):
    """Обновить профиль бота. -> (bot_view, None) | (None, code)."""
    uid = catalog.catalog_valid_user(owner)
    name = str(name or "").strip().lower()
    payload = payload if isinstance(payload, dict) else {}
    with _bots_lock():
        bots = _read_bots()
        rec = bots.get(name)
        if not rec:
            return None, "not_found"
        if str(rec.get("owner") or "") != uid:
            return None, "forbidden"
        if "display_name" in payload or "displayName" in payload:
            value = str(payload.get("display_name") or payload.get("displayName") or "").strip()
            if len(value) > DISPLAY_NAME_MAX:
                return None, "bad_display_name"
            rec["display_name"] = value
        if "description" in payload:
            rec["description"] = str(payload.get("description") or "").strip()[:DESCRIPTION_MAX]
        if "about_text" in payload or "about" in payload:
            value = str(payload.get("about_text") or payload.get("about") or "").strip()
            if len(value) > ABOUT_MAX:
                return None, "bad_about_text"
            rec["about_text"] = value
        if "tags" in payload:
            rec["tags"] = list(normalize_tags(payload.get("tags")) or [])
        if "public" in payload:
            # Публикация — явное действие владельца (on/off).
            rec["public"] = bool(payload.get("public"))
        bots[name] = rec
        _write_bots(bots)
    return bot_view(name, rec), None


def _registered_locals():
    """Локальные части зарегистрированных XMPP-аккаунтов."""
    try:
        return {str(u).split("@")[0].lower() for u in (registered_users() or [])}
    except Exception:
        return set()


def publish_app(owner, payload):
    """Опубликовать мини-приложение: черновик + отправка на модерацию.

    -> ({"id","status","item","submission"}, None) | (None, code)
    """
    uid = catalog.catalog_valid_user(owner)
    if not uid:
        return None, "bad_user"
    payload = payload if isinstance(payload, dict) else {}
    title = str(payload.get("title") or "").strip()
    if not title:
        return None, "bad_title"
    url = str(payload.get("url") or "").strip()
    if not url.startswith("https://"):
        return None, "bad_url"
    # short_name/id опциональны в форме: генерируем, если не пришли. id должен
    # подходить под ITEM_ID_RE каталога (^[a-z0-9_]{1,64}$), поэтому в префикс
    # добавляем суффикс _app.
    short_name = str(payload.get("short_name") or "").strip().lower()
    if not short_name:
        short_name = "app_" + uuid.uuid4().hex[:10]
    item_id = str(payload.get("id") or "").strip().lower()
    if not item_id:
        item_id = short_name if catalog.catalog_valid_item_id(short_name) else ("app_" + uuid.uuid4().hex[:10])
    draft = {
        "id": item_id,
        "type": "miniapp",
        "title": title,
        "url": url,
        "short_name": short_name,
        "description": payload.get("description") or "",
        "icon": payload.get("icon") or "",
        "category": payload.get("category") or "",
        "tags": payload.get("tags") or [],
    }
    item, err = submissions.create_draft(uid, draft)
    if err:
        return None, err
    submission, err = submissions.submit(uid, item["id"])
    if err:
        return None, err
    return {"id": item["id"], "status": "pending", "item": item, "submission": submission}, None


# --- initData signing (P3.5) -------------------------------------------------

def sign_init_data(user, auth_date=None, query_id=None):
    """Подписать Telegram-style initData серверным секретом.

    Клиент не должен хранить MINIAPP_SECRET, поэтому строку подписи выдаёт
    сервер (модель Telegram: платформа подписывает данные для мини-приложения).

    -> ({"initData","auth_date","user"}, None) | (None, 'no_secret'|'bad_user')
    """
    secret = str(miniapps.MINIAPP_SECRET or "").strip()
    if not secret or secret == "HydraMiniAppSecret":
        return None, "no_secret"
    uid = catalog.catalog_valid_user(user)
    if not uid:
        return None, "bad_user"
    auth_date = int(auth_date if auth_date is not None else time.time())
    query_id = str(query_id or uuid.uuid4().hex)
    data = {"user": uid, "auth_date": str(auth_date), "query_id": query_id}
    # data_check_string: "key=value" по отсортированным ключам через \n —
    # ровно то, что проверяет miniapps.verify_init_data.
    dcs = "\n".join("%s=%s" % (k, data[k]) for k in sorted(data))
    digest = hmac.new(secret.encode("utf-8"), dcs.encode("utf-8"), hashlib.sha256).hexdigest()
    init_data = urllib.parse.urlencode([
        ("user", data["user"]),
        ("auth_date", data["auth_date"]),
        ("query_id", data["query_id"]),
        ("hash", digest),
    ])
    return {"initData": init_data, "auth_date": auth_date, "user": uid}, None
