"""Защищённое хранилище секретов ботов Hydra.

Зачем отдельный модуль:
  * Bot API-токен и XMPP-пароль бота — разные секреты. В ``bots.json``
    хранятся только SHA-256 хеши для быстрого поиска/сверки, а сами значения
    лежат в ``secrets.json``, зашифрованные AES-256-GCM мастер-ключом
    (``master.key``, 0600). Так утечка ``bots.json`` не даёт токенов, а
    ``/show`` и перевыпуск работают без компромисса.
  * Модуль используют несколько процессов (BotFather, Bot API gateway,
    server-admin), поэтому доступ к файлу сериализуется через flock, а запись
    атомарная (tmp + fsync + replace).

Совместимость со старым форматом: раньше токен бота был равен XMPP-паролю
и лежал в ``bots.json`` полем ``token``. ``migrate_legacy_bots()`` переносит
его в шифрованное хранилище, сохраняя прежний токен рабочим (grace period).
"""
import base64
import fcntl
import hashlib
import json
import os
import secrets

from cryptography.hazmat.primitives.ciphers.aead import AESGCM

BASE_DIR = os.environ.get("HYDRA_BOTAPI_DIR", "/opt/botapi")
SECRETS_FILE = os.environ.get("HYDRA_BOT_SECRETS_FILE",
                              os.path.join(BASE_DIR, "secrets.json"))
MASTER_KEY_FILE = os.environ.get("HYDRA_BOT_MASTER_KEY_FILE",
                                 os.path.join(BASE_DIR, "master.key"))
LOCK_FILE = SECRETS_FILE + ".lock"
_AAD = b"hydra-bot-secret:v1"

_API_TOKEN_PREFIX = "hbot_"


def _ensure_parent(path):
    d = os.path.dirname(path) or "."
    os.makedirs(d, mode=0o700, exist_ok=True)


def _master_key():
    """Вернуть 32-байтный мастер-ключ; при первом запуске сгенерировать 0600."""
    _ensure_parent(MASTER_KEY_FILE)
    try:
        with open(MASTER_KEY_FILE, "r", encoding="utf-8") as f:
            raw = base64.b64decode(f.read().strip())
        if len(raw) != 32:
            raise ValueError("bad master key length")
        return raw
    except FileNotFoundError:
        pass
    key = secrets.token_bytes(32)
    data = base64.b64encode(key).decode("ascii")
    # O_EXCL защищает от гонки двух процессов при первом запуске.
    try:
        fd = os.open(MASTER_KEY_FILE, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        with os.fdopen(fd, "w", encoding="utf-8") as f:
            f.write(data)
            f.flush()
            os.fsync(f.fileno())
        return key
    except FileExistsError:
        with open(MASTER_KEY_FILE, "r", encoding="utf-8") as f:
            raw = base64.b64decode(f.read().strip())
        if len(raw) != 32:
            raise ValueError("bad master key length")
        return raw


def _encrypt(value):
    if not value:
        return ""
    nonce = os.urandom(12)
    ct = AESGCM(_master_key()).encrypt(nonce, str(value).encode("utf-8"), _AAD)
    return "v1:" + base64.b64encode(nonce + ct).decode("ascii")


def _decrypt(token):
    if not token:
        return ""
    raw = str(token)
    if raw.startswith("v1:"):
        raw = raw[3:]
    blob = base64.b64decode(raw)
    nonce, ct = blob[:12], blob[12:]
    return AESGCM(_master_key()).decrypt(nonce, ct, _AAD).decode("utf-8")


def _load_raw():
    try:
        with open(SECRETS_FILE, "r", encoding="utf-8") as f:
            data = json.load(f)
        if isinstance(data, dict) and isinstance(data.get("bots"), dict):
            return data
    except Exception:
        pass
    return {"version": 1, "bots": {}}


def _save_raw(data):
    _ensure_parent(SECRETS_FILE)
    tmp = "%s.tmp.%d.%s" % (SECRETS_FILE, os.getpid(), secrets.token_hex(4))
    fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w", encoding="utf-8") as f:
        json.dump(data, f, ensure_ascii=False, indent=1, sort_keys=True)
        f.flush()
        os.fsync(f.fileno())
    os.replace(tmp, SECRETS_FILE)


class _SecretsLock:
    def __init__(self):
        self._f = None

    def __enter__(self):
        _ensure_parent(LOCK_FILE)
        self._f = open(LOCK_FILE, "a+")
        fcntl.flock(self._f, fcntl.LOCK_EX)
        return self

    def __exit__(self, exc_type, exc, tb):
        try:
            fcntl.flock(self._f, fcntl.LOCK_UN)
        finally:
            self._f.close()
            self._f = None


def get_bot_secret(name):
    """Вернуть расшифрованный словарь секретов бота или {}."""
    name = str(name or "").strip().lower()
    if not name:
        return {}
    with _SecretsLock():
        rec = (_load_raw().get("bots") or {}).get(name)
    if not isinstance(rec, dict):
        return {}
    out = {}
    try:
        if rec.get("xmpp_password"):
            out["xmpp_password"] = _decrypt(rec["xmpp_password"])
        if rec.get("api_token"):
            out["api_token"] = _decrypt(rec["api_token"])
    except Exception:
        # Повреждённый/чужой ключ не должен ронять процесс: секрета просто нет.
        return {}
    return out


def set_bot_secret(name, xmpp_password=None, api_token=None):
    """Обновить секреты бота (переданные поля; None — не менять)."""
    name = str(name or "").strip().lower()
    if not name:
        raise ValueError("empty bot name")
    with _SecretsLock():
        data = _load_raw()
        bots = data.setdefault("bots", {})
        rec = bots.get(name)
        if not isinstance(rec, dict):
            rec = {}
        if xmpp_password is not None:
            rec["xmpp_password"] = _encrypt(xmpp_password)
        if api_token is not None:
            rec["api_token"] = _encrypt(api_token)
        bots[name] = rec
        _save_raw(data)


def delete_bot_secret(name):
    name = str(name or "").strip().lower()
    with _SecretsLock():
        data = _load_raw()
        bots = data.setdefault("bots", {})
        if name in bots:
            del bots[name]
            _save_raw(data)


def get_api_token(name):
    return (get_bot_secret(name) or {}).get("api_token") or ""


def get_xmpp_password(name):
    return (get_bot_secret(name) or {}).get("xmpp_password") or ""


def generate_api_token(name):
    """Новый API-токен: hbot_<имя>_<256 бит случайности>.

    Имя в токене — только для удобства отладки и поиска в логах (сам токен
    в логи не пишем); проверка всё равно идёт по SHA-256.
    """
    name = str(name or "").strip().lower()
    safe = "".join(ch for ch in name if ch.isalnum() or ch == "_")[:32]
    return "%s%s_%s" % (_API_TOKEN_PREFIX, safe, secrets.token_urlsafe(32))


def token_sha256(token):
    return hashlib.sha256(str(token or "").encode("utf-8")).hexdigest()


def _read_bots(bots_file):
    try:
        with open(bots_file, "r", encoding="utf-8") as f:
            data = json.load(f)
        return data if isinstance(data, dict) else {}
    except Exception:
        return {}


def _write_bots(bots_file, bots):
    tmp = "%s.tmp.%d.%s" % (bots_file, os.getpid(), secrets.token_hex(4))
    fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w", encoding="utf-8") as f:
        json.dump(bots, f, ensure_ascii=False, indent=1)
        f.flush()
        os.fsync(f.fileno())
    os.replace(tmp, bots_file)


def migrate_legacy_bots(bots_file):
    """Перенести plaintext ``token`` из bots.json в шифрованное хранилище.

    Старый токен (он же XMPP-пароль) остаётся рабочим: он сохраняется как
    ``api_token`` и ``xmpp_password``, а в записи бота остаются только хеши
    ``api_token_sha256``/``token_sha256``/``xmpp_pass_sha256``. Идемпотентно.
    Возвращает число мигрированных ботов.
    """
    bots_file = str(bots_file or "")
    if not bots_file or not os.path.exists(bots_file):
        return 0
    lock_path = bots_file + ".lock"
    _ensure_parent(lock_path)
    changed = 0
    with open(lock_path, "a+") as lockf:
        fcntl.flock(lockf, fcntl.LOCK_EX)
        try:
            bots = _read_bots(bots_file)
            for name, rec in list(bots.items()):
                if not isinstance(rec, dict):
                    continue
                bot_changed = False
                legacy = str(rec.get("token") or "")
                sec = get_bot_secret(name)
                if legacy:
                    # Старый токен был и API-токеном, и XMPP-паролем.
                    set_bot_secret(name,
                                   xmpp_password=sec.get("xmpp_password") or legacy,
                                   api_token=sec.get("api_token") or legacy)
                    sec = get_bot_secret(name)
                    rec.pop("token", None)
                    # token_sha256 оставляем для совместимости со старым auth.
                    rec.setdefault("token_sha256",
                                   hashlib.sha256(legacy.encode("utf-8")).hexdigest())
                    bot_changed = True
                if sec.get("api_token") and not rec.get("api_token_sha256"):
                    rec["api_token_sha256"] = \
                        hashlib.sha256(sec["api_token"].encode("utf-8")).hexdigest()
                    bot_changed = True
                if sec.get("xmpp_password"):
                    xh = hashlib.sha256(sec["xmpp_password"].encode("utf-8")).hexdigest()
                    if rec.get("xmpp_pass_sha256") != xh:
                        rec["xmpp_pass_sha256"] = xh
                        bot_changed = True
                # Убираем устаревший plaintext, если он вдруг остался.
                if "token" in rec:
                    rec.pop("token", None)
                    bot_changed = True
                bots[name] = rec
                if bot_changed:
                    changed += 1
            if changed:
                _write_bots(bots_file, bots)
        finally:
            fcntl.flock(lockf, fcntl.LOCK_UN)
    return changed
