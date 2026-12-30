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
import base64
import binascii
import contextlib
import fcntl
import hashlib
import hmac
import html
import ipaddress
import json
import os
import re
import secrets
import socket
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid

from . import catalog
from . import miniapps
from . import submissions
from .core import BOTS_FILE, DOMAIN, ej_secret_result, invalidate_caches, registered_users
from .public_api import normalize_tags

import sys
for _p in ("/opt/botapi",
           os.path.abspath(os.path.join(os.path.dirname(__file__), "..", "..", "server", "botapi"))):
    if os.path.isdir(_p) and _p not in sys.path:
        sys.path.insert(0, _p)
try:
    import botsecrets
except Exception:  # pragma: no cover - деплой без модуля не должен ломать импорт
    botsecrets = None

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
PHOTO_MAX = 1000
CATEGORY_MAX = 32
COMMANDS_MAX = 100
COMMAND_NAME_MAX = 32
COMMAND_DESC_MAX = 256

# Фото/аватар: клиент уже режет квадрат и сжимает, сервер повторно проверяет
# формат, магические байты и размер, чтобы нельзя было прислать произвольный
# файл под видом картинки.
PHOTO_DATA_MAX_BYTES = 2 * 1024 * 1024
PHOTO_EXTS = (".png", ".jpg", ".jpeg", ".webp")
PHOTO_EXT_MIME = {".png": "image/png", ".jpg": "image/jpeg",
                  ".jpeg": "image/jpeg", ".webp": "image/webp"}


def _avatars_dir():
    return os.environ.get("BOT_AVATARS_DIR", "/opt/botfather/avatars")


def _miniapp_photos_dir():
    return os.environ.get("MINIAPP_PHOTOS_DIR", "/opt/botfather/miniapp_photos")


def _photo_file(directory, base):
    """-> (path, ext) первого существующего файла фото или (None, None)."""
    for ext in PHOTO_EXTS:
        path = os.path.join(directory, str(base) + ext)
        if os.path.isfile(path):
            return path, ext
    return None, None


def _remove_photo_files(directory, base):
    for ext in PHOTO_EXTS:
        path = os.path.join(directory, str(base) + ext)
        try:
            if os.path.isfile(path):
                os.remove(path)
        except Exception:
            pass


def _write_photo_file(directory, base, data, ext):
    """Atomic replace фото; старые расширения удаляются после успешной записи."""
    os.makedirs(directory, exist_ok=True)
    tmp = os.path.join(directory, ".%s.%d.tmp" % (base, os.getpid()))
    try:
        with open(tmp, "wb") as f:
            f.write(data)
        try:
            os.chmod(tmp, 0o644)
        except Exception:
            pass
        target = os.path.join(directory, str(base) + ext)
        os.replace(tmp, target)
    finally:
        try:
            if os.path.exists(tmp):
                os.remove(tmp)
        except Exception:
            pass
    for other in PHOTO_EXTS:
        if other == ext:
            continue
        p = os.path.join(directory, str(base) + other)
        try:
            if os.path.isfile(p):
                os.remove(p)
        except Exception:
            pass


def _decode_photo_data_url(raw):
    """Проверить data URL картинки. -> (bytes, ext, mime, code).

    Принимаем только JPEG/PNG/WebP; расширение определяем по магическим
    байтам и сверяем с заявленным MIME, чтобы не сохранить HTML/SVG под
    видом изображения.
    """
    m = re.match(r"^data:image/(png|jpe?g|webp);base64,([A-Za-z0-9+/=\s]+)$",
                 str(raw or "").strip(), re.I)
    if not m:
        return None, None, None, "bad_photo_format"
    try:
        data = base64.b64decode(re.sub(r"\s+", "", m.group(2)), validate=True)
    except (binascii.Error, ValueError):
        return None, None, None, "bad_photo_format"
    if not data:
        return None, None, None, "bad_photo_format"
    if len(data) > PHOTO_DATA_MAX_BYTES:
        return None, None, None, "photo_too_large"
    if data[:8] == b"\x89PNG\r\n\x1a\n":
        ext, mime, declared = ".png", "image/png", "png"
    elif data[:3] == b"\xff\xd8\xff":
        ext, mime, declared = ".jpg", "image/jpeg", "jpeg"
    elif len(data) >= 12 and data[:4] == b"RIFF" and data[8:12] == b"WEBP":
        ext, mime, declared = ".webp", "image/webp", "webp"
    else:
        return None, None, None, "bad_photo_format"
    want = m.group(1).lower()
    if want == "jpg":
        want = "jpeg"
    if want != declared:
        return None, None, None, "bad_photo_format"
    return data, ext, mime, ""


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
    slug = str(name or "")
    if slug and not slug.endswith("_bot"):
        slug += "_bot"
    return PUBLIC_BASE.rstrip("/") + "/" + slug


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
    token = ""
    if botsecrets is not None:
        try:
            token = botsecrets.get_api_token(name) or ""
        except Exception:
            token = ""
    token = token or str(rec.get("token") or "")
    has_avatar = bool(_photo_file(_avatars_dir(), name)[0])
    version = str(rec.get("updated_at") or rec.get("created") or "")
    return {
        "name": name,
        "jid": name + "@" + DOMAIN,
        "username": name,
        "display_name": rec.get("display_name") or rec.get("displayName") or name,
        "owner": rec.get("owner") or "",
        "description": rec.get("description") or "",
        "about_text": rec.get("about_text") or rec.get("about") or "",
        "photo": str(rec.get("photo") or ""),
        "has_avatar": has_avatar,
        "avatar_url": ("/api/v1/botfather/bots/%s/photo?v=%s" % (name, urllib.parse.quote(version, safe=""))) if has_avatar else "",
        "category": str(rec.get("category") or ""),
        "commands": list(rec.get("commands") or []) if isinstance(rec.get("commands"), (list, tuple)) else [],
        "tags": normalize_tags(rec.get("tags")),
        # Fail-closed: бот публичен только после явного включения публикации.
        "public": rec.get("public") is True,
        # Модерация ботов: старые записи без поля считаются одобренными.
        "moderation_status": (str(rec.get("moderation_status") or "approved").strip().lower()
                              if str(rec.get("moderation_status") or "approved").strip().lower()
                              in ("pending", "approved", "rejected") else "approved"),
        "moderation_note": str(rec.get("moderation_note") or ""),
        "created": rec.get("created") or "",
        "updated_at": str(rec.get("updated_at") or rec.get("created") or ""),
        "last_modified": str(rec.get("updated_at") or rec.get("created") or ""),
        "profile_url": profile_url(name),
        "has_token": bool(token or rec.get("token_sha256") or rec.get("api_token_sha256")),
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

    xmpp_password = secrets.token_urlsafe(32)
    api_token = botsecrets.generate_api_token(name)
    _out, _err, rc = ej_secret_result(["register", name, DOMAIN], xmpp_password, timeout=15)
    if rc != 0:
        return None, "register_failed"
    # Проверяем rc-ом check_password, а не списком пользователей: список
    # кэшируется/может быть неконсистентным сразу после register.
    _out, _err, rc = ej_secret_result(["check_password", name, DOMAIN], xmpp_password, timeout=15)
    if rc != 0:
        return None, "register_failed"
    try:
        botsecrets.set_bot_secret(name, xmpp_password=xmpp_password,
                                  api_token=api_token)
    except Exception:
        return None, "register_failed"

    rec = {
        "owner": uid,
        "created": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
        "token_sha256": botsecrets.token_sha256(api_token),
        "api_token_sha256": botsecrets.token_sha256(api_token),
        "xmpp_pass_sha256": botsecrets.token_sha256(xmpp_password),
        "webhook_url": None,
        "webhook_secret": None,
        # Приватный по умолчанию: создание != публикация в каталоге.
        "public": False,
        # Модерация оставлена только для мини-приложений: бот сразу одобрен.
        "moderation_status": "approved",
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
        "token": api_token,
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
        token = ""
        if botsecrets is not None:
            try:
                token = botsecrets.get_api_token(name) or ""
            except Exception:
                token = ""
        token = token or str(rec.get("token") or "")
        # У части ботов хранится только хеш — честнее попросить перевыпуск.
        if not token:
            return None, "no_token"
        return {"name": name, "token": token}, None
    xmpp_password = secrets.token_urlsafe(32)
    api_token = botsecrets.generate_api_token(name)
    _out, _err, rc = ej_secret_result(["change_password", name, DOMAIN], xmpp_password, timeout=15)
    if rc != 0:
        return None, "register_failed"
    _out, _err, rc = ej_secret_result(["check_password", name, DOMAIN], xmpp_password, timeout=15)
    if rc != 0:
        return None, "register_failed"
    try:
        botsecrets.set_bot_secret(name, xmpp_password=xmpp_password,
                                  api_token=api_token)
    except Exception:
        return None, "register_failed"
    with _bots_lock():
        bots = _read_bots()
        rec = bots.get(name) or rec
        rec["api_token_sha256"] = botsecrets.token_sha256(api_token)
        rec["token_sha256"] = botsecrets.token_sha256(api_token)
        rec["xmpp_pass_sha256"] = botsecrets.token_sha256(xmpp_password)
        rec.pop("token", None)
        bots[name] = rec
        _write_bots(bots)
    return {"name": name, "token": api_token}, None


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
        if "photo" in payload:
            photo = str(payload.get("photo") or "").strip()[:PHOTO_MAX]
            if photo and not photo.startswith("https://"):
                return None, "bad_url"
            rec["photo"] = photo
        if "category" in payload:
            category = str(payload.get("category") or "").strip().lower()[:CATEGORY_MAX]
            if category and not re.match(r"^[a-z0-9_ -]{1,32}$", category):
                return None, "bad_category"
            rec["category"] = category
        if "commands" in payload:
            commands, code = _norm_commands(payload.get("commands"))
            if code:
                return None, code
            rec["commands"] = commands
        if "public" in payload:
            # Модерация ботов отключена: владелец сам решает, показывать ли
            # бота в каталоге (public on/off). Модерация — только для мини-приложений.
            rec["public"] = bool(payload.get("public"))
        rec["updated_at"] = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())
        bots[name] = rec
        _write_bots(bots)
    return bot_view(name, rec), None


def save_bot_photo(owner, name, data_url=None, remove=False):
    """Загрузить/заменить/удалить аватар бота.

    -> ({"ok","bot"}, None) | (None, code). Владелец проверяется под тем же
    flock, что и запись bots.json; файлы удаляются/заменяются атомарно.
    """
    uid = catalog.catalog_valid_user(owner)
    if not uid:
        return None, "bad_user"
    name = str(name or "").strip().lower().lstrip("@")
    with _bots_lock():
        bots = _read_bots()
        rec = bots.get(name)
        if not rec:
            return None, "not_found"
        if str(rec.get("owner") or "") != uid:
            return None, "forbidden"
        if remove:
            _remove_photo_files(_avatars_dir(), name)
            rec["photo"] = ""
            rec["avatar_updated"] = ""
            rec["updated_at"] = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())
            bots[name] = rec
            _write_bots(bots)
            return {"ok": True, "bot": bot_view(name, rec), "removed": True}, None
        data, ext, _mime, code = _decode_photo_data_url(data_url)
        if code:
            return None, code
        try:
            _write_photo_file(_avatars_dir(), name, data, ext)
        except Exception:
            return None, "photo_save_failed"
        rec["photo"] = ""
        rec["avatar_updated"] = str(int(time.time()))
        rec["updated_at"] = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())
        bots[name] = rec
        _write_bots(bots)
    return {"ok": True, "bot": bot_view(name, rec)}, None


def bot_photo(owner, name):
    """Фото бота для владельца (в т.ч. приватного). -> ((bytes,mime), None)|(None,code)."""
    uid = catalog.catalog_valid_user(owner)
    if not uid:
        return None, "bad_user"
    name = str(name or "").strip().lower()
    with _bots_lock():
        rec = _read_bots().get(name)
    if not rec:
        return None, "not_found"
    if str(rec.get("owner") or "") != uid:
        return None, "forbidden"
    path, ext = _photo_file(_avatars_dir(), name)
    if not path:
        return None, "not_found"
    try:
        with open(path, "rb") as f:
            return (f.read(), PHOTO_EXT_MIME.get(ext, "application/octet-stream")), None
    except Exception:
        return None, "not_found"


def _norm_commands(raw):
    """Нормализовать команды бота (список строк или {command, description}).

    -> (list[{"command", "description"}], "") | (None, code).
    """
    if raw is None:
        return [], ""
    if isinstance(raw, str):
        raw = [ln for ln in raw.splitlines() if ln.strip()]
    if not isinstance(raw, (list, tuple)):
        return None, "bad_commands"
    out = []
    for item in raw:
        if isinstance(item, dict):
            cmd = str(item.get("command") or "").strip().lstrip("/").lower()
            desc = str(item.get("description") or "").strip()
        else:
            line = str(item or "").strip().lstrip("/")
            parts = line.split(None, 1)
            cmd = parts[0].strip().lower() if parts else ""
            desc = parts[1].strip() if len(parts) > 1 else ""
        if not cmd and not desc:
            continue
        if not re.match(r"^[a-z0-9_]{1,32}$", cmd):
            return None, "bad_commands"
        if len(desc) > COMMAND_DESC_MAX:
            return None, "bad_commands"
        out.append({"command": cmd, "description": desc})
        if len(out) > COMMANDS_MAX:
            return None, "bad_commands"
    return out, ""


def delete_bot(owner, name):
    """Удалить бота владельца: аккаунт, секреты, запись и DNS.

    -> ({"name", "deleted": True}, None) | (None, 'bad_user'|'not_found'|'forbidden'|'delete_failed')
    """
    uid = catalog.catalog_valid_user(owner)
    if not uid:
        return None, "bad_user"
    name = str(name or "").strip().lower().lstrip("@")
    with _bots_lock():
        bots = _read_bots()
        rec = bots.get(name)
    if not isinstance(rec, dict):
        return None, "not_found"
    if str(rec.get("owner") or "") != uid:
        return None, "forbidden"
    _out, _err, rc = ej_secret_result(["unregister", name, DOMAIN], "", timeout=15)
    if rc != 0:
        return None, "delete_failed"
    if botsecrets is not None:
        try:
            botsecrets.delete_bot_secret(name)
        except Exception:
            pass
    with _bots_lock():
        bots = _read_bots()
        cur = bots.get(name)
        if isinstance(cur, dict) and str(cur.get("owner") or "") == uid:
            bots.pop(name, None)
            _write_bots(bots)
    _remove_photo_files(_avatars_dir(), name)
    _sync_dns(name, delete=True)
    invalidate_caches()
    return {"name": name, "deleted": True}, None


def _registered_locals():
    """Локальные части зарегистрированных XMPP-аккаунтов."""
    try:
        return {str(u).split("@")[0].lower() for u in (registered_users() or [])}
    except Exception:
        return set()


URL_PROBE_TIMEOUT = 6
URL_PROBE_MAX_BYTES = 256 * 1024
URL_PROBE_MAX_REDIRECTS = 4
URL_PROBE_UA = "HydraApp/1.0"


def _public_http_url(url):
    """Проверить, что URL ведёт на публичный HTTPS-хост (защита от SSRF)."""
    try:
        parsed = urllib.parse.urlsplit(str(url or "").strip())
    except Exception:
        return False, "bad_url"
    if parsed.scheme != "https" or not parsed.hostname:
        return False, "bad_url"
    if parsed.username or parsed.password:
        return False, "bad_url"
    host = parsed.hostname.lower().rstrip(".")
    if host in ("localhost",) or host.endswith(".localhost") or host.endswith(".local"):
        return False, "url_private"
    try:
        infos = socket.getaddrinfo(host, parsed.port or 443, type=socket.SOCK_STREAM)
    except Exception:
        return False, "url_unreachable"
    if not infos:
        return False, "url_unreachable"
    for info in infos:
        try:
            ip = ipaddress.ip_address(info[4][0])
        except ValueError:
            return False, "url_private"
        if (ip.is_private or ip.is_loopback or ip.is_link_local or ip.is_multicast
                or ip.is_unspecified or ip.is_reserved or getattr(ip, "is_site_local", False)):
            return False, "url_private"
    return True, ""


class _NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def _meta_content(page, key, is_name=False):
    attr = "name" if is_name else "property"
    pats = (
        r'<meta[^>]+' + attr + r'\s*=\s*["\']' + re.escape(key) + r'["\'][^>]+content\s*=\s*["\']([^"\']*)',
        r'<meta[^>]+content\s*=\s*["\']([^"\']*)["\'][^>]+' + attr + r'\s*=\s*["\']' + re.escape(key) + r'["\']',
    )
    for pat in pats:
        m = re.search(pat, page, re.I | re.S)
        if m:
            return html.unescape(m.group(1)).strip()
    return ""


def _parse_app_preview(page, final_url):
    title = _meta_content(page, "og:title") or ""
    if not title:
        m = re.search(r"<title[^>]*>(.*?)</title>", page, re.I | re.S)
        title = html.unescape(re.sub(r"<[^>]+>", " ", m.group(1))).strip() if m else ""
    description = (_meta_content(page, "og:description")
                   or _meta_content(page, "description", is_name=True)
                   or _meta_content(page, "twitter:description", is_name=True))
    image = (_meta_content(page, "og:image")
             or _meta_content(page, "twitter:image", is_name=True))
    if image:
        image = urllib.parse.urljoin(final_url, image)
    icon = ""
    m = re.search(r'<link[^>]+rel\s*=\s*["\'][^"\']*icon[^"\']*["\'][^>]+href\s*=\s*["\']([^"\']+)', page, re.I | re.S)
    if not m:
        m = re.search(r'<link[^>]+href\s*=\s*["\']([^"\']+)["\'][^>]+rel\s*=\s*["\'][^"\']*icon[^"\']*["\']', page, re.I | re.S)
    if m:
        icon = urllib.parse.urljoin(final_url, html.unescape(m.group(1)).strip())
    else:
        icon = urllib.parse.urljoin(final_url, "/favicon.ico")
    return {
        "title": re.sub(r"\s+", " ", title).strip()[:120],
        "description": re.sub(r"\s+", " ", description).strip()[:300],
        "image": image[:1000],
        "icon": icon[:1000],
    }


def _probe_app_url(url):
    """Проверить доступность приложения и собрать OG-превью для ревью.

    Возвращает {ok, status, final_url, title, description, image, icon,
    checked_at, error}. Сеть синхронная (таймаут 6с), вызывается из
    publish_app и в тестах подменяется.
    """
    current = str(url or "").strip()
    checked_at = int(time.time())
    opener = urllib.request.build_opener(_NoRedirect)
    for _ in range(URL_PROBE_MAX_REDIRECTS + 1):
        ok, err = _public_http_url(current)
        if not ok:
            return {"ok": False, "status": 0, "final_url": current,
                    "title": "", "description": "", "image": "", "icon": "",
                    "checked_at": checked_at, "error": err}
        req = urllib.request.Request(current, headers={
            "User-Agent": URL_PROBE_UA,
            "Accept": "text/html,application/xhtml+xml;q=0.9,*/*;q=0.5",
        }, method="GET")
        try:
            with opener.open(req, timeout=URL_PROBE_TIMEOUT) as resp:
                status = int(getattr(resp, "status", 200) or 200)
                ctype = str(resp.headers.get("Content-Type") or "").lower()
                raw = resp.read(URL_PROBE_MAX_BYTES)
                final_url = resp.geturl() or current
        except urllib.error.HTTPError as e:
            status = int(e.code or 0)
            if status in (301, 302, 303, 307, 308):
                loc = e.headers.get("Location") if e.headers else None
                if not loc:
                    return {"ok": False, "status": status, "final_url": current,
                            "title": "", "description": "", "image": "", "icon": "",
                            "checked_at": checked_at, "error": "url_redirect"}
                current = urllib.parse.urljoin(current, loc.strip())
                continue
            return {"ok": False, "status": status, "final_url": current,
                    "title": "", "description": "", "image": "", "icon": "",
                    "checked_at": checked_at, "error": "url_http_%d" % status}
        except Exception:
            return {"ok": False, "status": 0, "final_url": current,
                    "title": "", "description": "", "image": "", "icon": "",
                    "checked_at": checked_at, "error": "url_unreachable"}
        if not (200 <= status < 300):
            return {"ok": False, "status": status, "final_url": current,
                    "title": "", "description": "", "image": "", "icon": "",
                    "checked_at": checked_at, "error": "url_http_%d" % status}
        page = raw.decode("utf-8", "replace") if ("html" in ctype or not ctype or "xml" in ctype) else ""
        meta = _parse_app_preview(page, final_url) if page else {
            "title": "", "description": "", "image": "", "icon": "",
        }
        return {"ok": True, "status": status, "final_url": final_url,
                "title": meta.get("title", ""), "description": meta.get("description", ""),
                "image": meta.get("image", ""), "icon": meta.get("icon", ""),
                "checked_at": checked_at, "error": ""}
    return {"ok": False, "status": 0, "final_url": current,
            "title": "", "description": "", "image": "", "icon": "",
            "checked_at": checked_at, "error": "url_too_many_redirects"}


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
    # Проверяем, что приложение реально открывается, и сразу собираем превью
    # для модератора: в заявку попадает рабочая ссылка, а не только манифест.
    preview = _probe_app_url(url)
    if not preview.get("ok"):
        return None, str(preview.get("error") or "url_unreachable")
    # short_name/id опциональны в форме: генерируем, если не пришли. id должен
    # подходить под ITEM_ID_RE каталога (^[a-z0-9_]{1,64}$), поэтому в префикс
    # добавляем суффикс _app.
    short_name = str(payload.get("short_name") or "").strip().lower()
    if not short_name:
        short_name = "app_" + uuid.uuid4().hex[:10] + "_app"
    elif not short_name.endswith("_app"):
        short_name += "_app"
    item_id = str(payload.get("id") or "").strip().lower()
    if not item_id:
        item_id = short_name if catalog.catalog_valid_item_id(short_name) else ("app_" + uuid.uuid4().hex[:10] + "_app")
    elif not item_id.endswith("_app"):
        item_id += "_app"
    permissions = []
    if "permissions" in payload:
        permissions, ok = submissions._norm_permissions(payload.get("permissions"))
        if not ok:
            return None, "bad_permissions"
    draft = {
        "id": item_id,
        "type": "miniapp",
        "title": title,
        "url": url,
        "short_name": short_name,
        "description": payload.get("description") or preview.get("description") or "",
        "icon": payload.get("icon") or preview.get("icon") or "",
        "photo": payload.get("photo") or preview.get("image") or "",
        "category": payload.get("category") or "",
        "tags": payload.get("tags") or [],
        "permissions": permissions or ["network"],
    }
    item, err = submissions.create_draft(uid, draft)
    if err:
        return None, err
    preview_saved = {
        "ok": True,
        "status": int(preview.get("status") or 0),
        "final_url": str(preview.get("final_url") or url),
        "title": str(preview.get("title") or ""),
        "description": str(preview.get("description") or ""),
        "image": str(preview.get("image") or ""),
        "icon": str(preview.get("icon") or ""),
        "checked_at": int(preview.get("checked_at") or int(time.time())),
    }
    submissions.set_url_preview(item["id"], preview_saved)
    item["preview"] = preview_saved
    submission, err = submissions.submit(uid, item["id"])
    if err:
        return None, err
    public_base = PUBLIC_BASE.rstrip("/")
    return {
        "id": item["id"],
        "status": "pending",
        "item": item,
        "submission": submission,
        "preview": preview_saved,
        "app_url": "%s/%s" % (public_base, item["id"]),
        "review_url": submissions._review_url(submission),
    }, None


def publish_widget(owner, payload):
    """Опубликовать виджет как отдельную сущность (черновик + модерация).

    Два варианта:
      * standalone — id = "<slug>_widget", miniapp_id пустой;
      * виджет мини-приложения — miniapp_id = собственное опубликованное
        мини-приложение владельца (тогда widget_kind="miniapp").
    URL — HTTPS-страница виджета, которая исполняется в WebView-карточке.
    -> ({"id","status","item","submission","preview",...}, None) | (None, code)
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
    raw_slug = str(payload.get("short_name") or payload.get("name") or "").strip().lower()
    if raw_slug.endswith("_widget"):
        raw_slug = raw_slug[:-len("_widget")]
    if not submissions.SHORT_NAME_RE.match(raw_slug):
        return None, "bad_short_name"
    widget_id = raw_slug + "_widget"
    if not catalog.catalog_valid_item_id(widget_id):
        return None, "bad_short_name"
    miniapp_id = str(payload.get("miniapp_id") or payload.get("miniappId") or "").strip().lower()
    if miniapp_id:
        if not catalog.catalog_valid_item_id(miniapp_id):
            return None, "bad_miniapp_id"
        with catalog._CATALOG_LOCK:
            items = catalog._load_items_locked()
            parent = items.get(miniapp_id)
        if not isinstance(parent, dict) or str(parent.get("type") or "").lower() != "miniapp":
            return None, "miniapp_not_found"
        if str(parent.get("owner") or "") != uid:
            return None, "miniapp_forbidden"
        if parent.get("status") != "published":
            return None, "miniapp_not_published"
    permissions, ok = submissions._norm_permissions(payload.get("permissions"))
    if not ok:
        return None, "bad_permissions"
    preview = _probe_app_url(url)
    if not preview.get("ok"):
        return None, str(preview.get("error") or "url_unreachable")
    draft = {
        "id": widget_id,
        "type": "widget",
        "title": title,
        "url": url,
        "short_name": raw_slug,
        "description": payload.get("description") or preview.get("description") or "",
        "icon": payload.get("icon") or preview.get("icon") or "",
        "photo": payload.get("photo") or preview.get("image") or "",
        "category": payload.get("category") or "",
        "tags": payload.get("tags") or [],
        "permissions": permissions,
        "miniapp_id": miniapp_id,
        "open_url": str(payload.get("open_url") or "").strip(),
        "default_visible": bool(payload.get("default_visible", False)),
    }
    item, err = submissions.create_draft(uid, draft)
    if err:
        return None, err
    preview_saved = {
        "ok": True,
        "status": int(preview.get("status") or 0),
        "final_url": str(preview.get("final_url") or url),
        "title": str(preview.get("title") or ""),
        "description": str(preview.get("description") or ""),
        "image": str(preview.get("image") or ""),
        "icon": str(preview.get("icon") or ""),
        "checked_at": int(preview.get("checked_at") or int(time.time())),
    }
    submissions.set_url_preview(item["id"], preview_saved)
    item["preview"] = preview_saved
    submission, err = submissions.submit(uid, item["id"])
    if err:
        return None, err
    public_base = PUBLIC_BASE.rstrip("/")
    return {
        "id": item["id"],
        "status": "pending",
        "item": item,
        "submission": submission,
        "preview": preview_saved,
        "widget_url": url,
        "api_url": "%s/api/v1/widgets/%s" % (public_base, item["id"]),
        "review_url": submissions._review_url(submission),
    }, None


# --- Управление мини-приложениями владельцем (панель BotFather) ---------------

def _decorate_miniapp(item, submission=None):
    """Дополнить запись каталога полями, нужными панели управления."""
    it = dict(item or {})
    iid = str(it.get("id") or "")
    has_file = bool(_photo_file(_miniapp_photos_dir(), iid)[0])
    has_photo = bool(it.get("has_photo")) or has_file
    version = str(it.get("photo_updated") or it.get("updated_at") or "")
    it["public"] = submissions.is_item_public(it)
    it["has_photo"] = has_photo
    it["photo_owner_url"] = (
        "/api/v1/botfather/miniapps/%s/photo?v=%s" %
        (iid, urllib.parse.quote(version, safe=""))) if has_photo else ""
    it["missing"] = submissions.miniapp_missing_fields(it)
    it["last_modified"] = str(it.get("updated_at") or it.get("created_at") or "")
    if submission is not None:
        it["submission"] = submission
    return it


def list_miniapps(owner):
    """Мои мини-приложения для панели управления (без виджетов)."""
    entries, err = submissions.list_mine(owner)
    if err:
        return None, err
    out = []
    for entry in entries or []:
        raw = entry.get("item") if isinstance(entry, dict) and "item" in entry else entry
        if not isinstance(raw, dict):
            continue
        if str(raw.get("type") or "").lower() not in ("miniapp", ""):
            continue
        out.append(_decorate_miniapp(raw, entry.get("submission") if isinstance(entry, dict) else None))
    return {"ok": True, "items": out}, None


def create_miniapp(owner, payload):
    """Создать приватное мини-приложение (по умолчанию public=False).

    Публикация — отдельным явным переключателем set_miniapp_public после
    заполнения обязательных полей. -> ({"ok","item"}, None) | (None, code).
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
    short_name = str(payload.get("short_name") or payload.get("id") or "").strip().lower()
    if short_name:
        if not submissions.SHORT_NAME_RE.match(short_name):
            return None, "bad_short_name"
        item_id = short_name
    else:
        short_name = "app_" + uuid.uuid4().hex[:10] + "_app"
        item_id = short_name
    if not catalog.catalog_valid_item_id(item_id):
        return None, "bad_short_name"
    draft = {
        "id": item_id,
        "type": "miniapp",
        "title": title,
        "url": url,
        "short_name": short_name,
        "description": payload.get("description") or "",
        "icon": payload.get("icon") or "",
        "photo": "",
        "category": payload.get("category") or "",
        "tags": payload.get("tags") or [],
    }
    if "permissions" in payload:
        draft["permissions"] = payload.get("permissions")
    item, err = submissions.create_draft(uid, draft)
    if err:
        return None, err
    # Явно фиксируем private-состояние; в каталог элемент не попадает.
    item, err = submissions.set_item_public(uid, item_id, False)
    if err:
        return None, err
    return {"ok": True, "item": _decorate_miniapp(item)}, None


def update_miniapp(owner, item_id, payload):
    """Обновить настройки мини-приложения владельца (без смены приватности)."""
    item, err = submissions.get_owned_item(owner, item_id)
    if err:
        return None, err
    if str(item.get("type") or "").lower() not in ("miniapp", ""):
        return None, "bad_type"
    updated, err = submissions.update_owned_item(owner, item_id, payload)
    if err:
        return None, err
    return {"ok": True, "item": _decorate_miniapp(updated)}, None


def set_miniapp_public(owner, item_id, make_public):
    """Переключить приватность мини-приложения. -> ({"ok","item"}, None)|(None, code)."""
    item, err = submissions.get_owned_item(owner, item_id)
    if err:
        return None, err
    if str(item.get("type") or "").lower() not in ("miniapp", ""):
        return None, "bad_type"
    item, err = submissions.set_item_public(owner, item_id, bool(make_public))
    if err:
        return None, err
    return {"ok": True, "item": _decorate_miniapp(item)}, None


def save_miniapp_photo(owner, item_id, data_url=None, remove=False):
    """Загрузить/заменить/удалить фото мини-приложения (owner-scoped)."""
    item, err = submissions.get_owned_item(owner, item_id)
    if err:
        return None, err
    if str(item.get("type") or "").lower() not in ("miniapp", ""):
        return None, "bad_type"
    if remove:
        _remove_photo_files(_miniapp_photos_dir(), item_id)
        updated, err = submissions.set_item_photo(owner, item_id, "", False)
        if err:
            return None, err
        return {"ok": True, "item": _decorate_miniapp(updated)}, None
    data, ext, _mime, code = _decode_photo_data_url(data_url)
    if code:
        return None, code
    try:
        _write_photo_file(_miniapp_photos_dir(), item_id, data, ext)
    except Exception:
        return None, "photo_save_failed"
    version = str(int(time.time()))
    public_url = "%s/api/public/miniapps/%s/photo?v=%s" % (
        PUBLIC_BASE.rstrip("/"), item_id, version)
    updated, err = submissions.set_item_photo(owner, item_id, public_url, True, version)
    if err:
        return None, err
    return {"ok": True, "item": _decorate_miniapp(updated)}, None


def miniapp_photo(owner, item_id):
    """Фото мини-приложения для владельца. -> ((bytes,mime), None)|(None,code)."""
    item, err = submissions.get_owned_item(owner, item_id)
    if err:
        return None, err
    if str(item.get("type") or "").lower() not in ("miniapp", ""):
        return None, "bad_type"
    path, ext = _photo_file(_miniapp_photos_dir(), item_id)
    if not path:
        return None, "not_found"
    try:
        with open(path, "rb") as f:
            return (f.read(), PHOTO_EXT_MIME.get(ext, "application/octet-stream")), None
    except Exception:
        return None, "not_found"


def public_miniapp_photo(item_id):
    """Публичное фото только для опубликованного и не приватного элемента."""
    item_id = str(item_id or "")
    if not catalog.catalog_valid_item_id(item_id):
        return None
    with catalog._CATALOG_LOCK:
        item = catalog._load_items_locked().get(item_id)
        if not isinstance(item, dict):
            return None
        if str(item.get("type") or "").lower() not in ("miniapp", ""):
            return None
        if not submissions.is_item_public(item):
            return None
    path, ext = _photo_file(_miniapp_photos_dir(), item_id)
    if not path:
        return None
    try:
        with open(path, "rb") as f:
            return (f.read(), PHOTO_EXT_MIME.get(ext, "application/octet-stream"))
    except Exception:
        return None


# --- initData signing (P3.5) -------------------------------------------------

def sign_init_data(user, auth_date=None, query_id=None, bot=None, app_id=""):
    """Подписать Telegram-style initData для мини-приложения.

    Два режима (dual-mode переходного периода):
      * ``bot`` указан — per-bot подпись (signature_version=2, ключ из
        API-токена бота, аудитория ``bot``/``app_id``). Требует, чтобы
        пользователь был владельцем бота.
      * ``bot`` не указан — legacy-подпись общим MINIAPP_SECRET (с
        добавленным ``app_id``, если клиент его передал).

    -> ({"initData","auth_date","user",...}, None)
       | (None, 'no_secret'|'bad_user'|'forbidden')
    """
    uid = catalog.catalog_valid_user(user)
    if not uid:
        return None, "bad_user"
    auth_date = int(auth_date if auth_date is not None else time.time())
    query_id = str(query_id or uuid.uuid4().hex)
    bot_name = str(bot or "").strip().lower()
    app = str(app_id or "").strip()[:64]
    if bot_name:
        with _bots_lock():
            rec = _read_bots().get(bot_name)
        if not rec or str(rec.get("owner") or "") != uid:
            return None, "forbidden"
        bot_token = ""
        if botsecrets is not None:
            try:
                bot_token = botsecrets.get_api_token(bot_name) or ""
            except Exception:
                bot_token = ""
        if not bot_token:
            return None, "no_secret"
        init_data, data = miniapps.sign_init_data_v2(
            bot_token, uid, bot_name, app_id=app,
            auth_date=auth_date, query_id=query_id)
        return {"initData": init_data, "auth_date": auth_date, "user": uid,
                "bot": bot_name, "app_id": app, "signature_version": 2}, None
    # Legacy-подпись (общий секрет) обязана быть привязана к аудитории:
    # без app_id токен можно было бы переиспользовать из любого мини-приложения.
    if not app or not miniapps._valid_app(app):
        return None, "bad_app_id"
    secret = str(miniapps.MINIAPP_SECRET or "").strip()
    if not secret or secret == "HydraMiniAppSecret":
        return None, "no_secret"
    data = {"user": uid, "auth_date": str(auth_date), "query_id": query_id,
            "app_id": app}
    # data_check_string: "key=value" по отсортированным ключам через \n —
    # ровно то, что проверяет miniapps.verify_init_data.
    dcs = "\n".join("%s=%s" % (k, data[k]) for k in sorted(data))
    digest = hmac.new(secret.encode("utf-8"), dcs.encode("utf-8"), hashlib.sha256).hexdigest()
    pairs = [(k, data[k]) for k in sorted(data)] + [("hash", digest)]
    init_data = urllib.parse.urlencode(pairs)
    out = {"initData": init_data, "auth_date": auth_date, "user": uid,
           "signature_version": 1, "app_id": app}
    return out, None
