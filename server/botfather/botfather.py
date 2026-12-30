#!/usr/bin/env python3
"""Hydra BotFather: issues XMPP bot accounts/tokens over chat.

Speaks the app's custom ECDH protocol (see util/Crypto.java in the app):
  key announcement:  HGKEY1:<base64 SPKI DER P-256 pubkey>
  encrypted message: HGENC1:<base64 iv(12) || AES-256-GCM ct||tag>
  AES key = SHA-256(ECDH shared secret)
Plaintext messages are also accepted and displayed by the app.
"""
import asyncio
import base64
import fcntl
import hashlib
import hmac
import html as _html
import json
import os
import re
import secrets
import ssl
import subprocess
import sys
import threading
import time
from datetime import datetime, timezone

import slixmpp
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

# Общий модуль секретов ботов лежит рядом с Bot API gateway (/opt/botapi).
for _p in ("/opt/botapi", os.path.abspath(os.path.join(os.path.dirname(__file__), "..", "botapi"))):
    if os.path.isdir(_p) and _p not in sys.path:
        sys.path.insert(0, _p)
import botsecrets  # noqa: E402

BASE_DIR = "/opt/botfather"
HOST_CONNECT = "127.0.0.1"          # ejabberd container is on host network
HOST_PUBLIC = "201.8.90.241"        # address external bots connect to
PORT = 5222
DOMAIN = "localhost"
OWN_JID = "botfather_bot@localhost"
# BotFather переехал в мини-приложение botfather_app: команды из чата больше
# не выполняются (бот отвечает подсказкой). Служебные контролы HGRATE1,
# HGREVIEW1, HGREPORT1 и обмен ключами продолжают работать.
XMPP_COMMANDS_ENABLED = os.environ.get("BOTFATHER_XMPP_COMMANDS", "0") == "1"
REDIRECT_TEXT = ("BotFather переехал в мини-приложение. Откройте раздел «Боты» → "
                 "«Создать бота» или профиль @botfather_app: там создание, токены, "
                 "настройки и публикация.")
CREDS_FILE = os.path.join(BASE_DIR, "creds.txt")
KEYS_FILE = os.path.join(BASE_DIR, "keys.json")
BOTS_FILE = os.path.join(BASE_DIR, "bots.json")
BOTS_LOCK = BOTS_FILE + ".lock"
RATINGS_FILE = os.path.join(BASE_DIR, "ratings.json")
REVIEWS_FILE = os.path.join(BASE_DIR, "reviews.json")
REPORTS_FILE = os.path.join(BASE_DIR, "reports.json")
OWNERS = set(x.strip() for x in os.environ.get("BOTFATHER_OWNERS", "alice@localhost").split(",") if x.strip())
# Зарезервированные имена: основа слова (аккаунт/сервис) и производное
# <основа>_bot. Боты всегда заканчиваются на _bot, поэтому в RESERVED нужны
# именно полные имена — иначе проверка «имя занято системой» недостижима.
# Список основ должен совпадать с _RESERVED_STEMS в
# server-admin/hg_panel/botfather_api.py (паритет проверяет
# server-admin/tools/test_botname_rules_parity.py).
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
NAME_RE = re.compile(r"^[a-z][a-z0-9_]{1,25}_bot$")

# --- creation quota (pure helpers, unit-tested) ---
def _env_int(name, default):
    try:
        return int(os.environ.get(name, "") or default)
    except Exception:
        return default

BOT_QUOTA_PER_OWNER = _env_int("BOT_QUOTA_PER_OWNER", 5)
BOT_CREATE_WINDOW_SEC = _env_int("BOT_CREATE_WINDOW_SEC", 86400)
BOT_CREATE_MAX_PER_WINDOW = _env_int("BOT_CREATE_MAX_PER_WINDOW", 3)

# HKDF-SHA256 parameters MUST match the Android client (util/Crypto.java):
# HKDF_SALT = "Hydra/ECDH-HKDF/v1", HKDF_INFO = "Hydra/ECDH/fallback",
# output length 32 bytes (AES-256 key).
_HKDF_SALT = b"Hydra/ECDH-HKDF/v1"
_HKDF_INFO = b"Hydra/ECDH/fallback"
_HKDF_LEN = 32


def _hkdf_sha256(ikm: bytes, salt: bytes, info: bytes, length: int = _HKDF_LEN) -> bytes:
    """HKDF (RFC 5869) with SHA-256: PRK = HMAC(salt, ikm), OKM = Expand(PRK, info || 0x01)."""
    prk = hmac.new(salt, ikm, hashlib.sha256).digest()
    okm = b""
    t = b""
    counter = 1
    while len(okm) < length:
        mac = hmac.new(prk, t + info + bytes([counter]), hashlib.sha256)
        t = mac.digest()
        okm += t
        counter += 1
    return okm[:length]

# --- guided dialogue state (pure helpers, unit-tested) ---
# A command sent without its arguments starts a short dialogue: BotFather asks
# for the missing piece and the NEXT plain message is taken as the answer.
# Module-level so an XMPP reconnect (new BotFather instance) keeps the state.
PENDING_TTL_SEC = _env_int("BOTFATHER_PENDING_TTL_SEC", 600)
PENDING = {}  # bare JID -> {"flow": ..., "cmd": ..., "bot": ..., "ts": float}

# cmd -> (what it does, prompt for the value or None when only a bot is needed)
WIZARD_CMDS = {
    "/show": ("показать токен", None),
    "/token": ("перевыпустить токен", None),
    "/revoke": ("удалить", None),
    "/setname": ("изменить название", "Отправьте новое отображаемое название бота следующим сообщением (до 64 символов). @username не изменится."),
    "/setdescription": ("изменить описание", "Отправьте описание бота следующим сообщением (до 512 символов)."),
    "/setabouttext": ("изменить «о себе»", "Отправьте короткое «о себе» следующим сообщением (до 120 символов)."),
    "/settags": ("изменить теги", "Отправьте теги следующим сообщением через запятую (до 8, например: погода, утилиты). «-» очистит теги."),
    "/public": ("изменить видимость в каталоге", "Отправьте on — показывать бота в публичном каталоге, или off — скрыть."),
    "/transfer": ("передать другому аккаунту", "Отправьте @username нового владельца следующим сообщением (обычный аккаунт, не бот)."),
    "/setcommands": ("изменить команды", "Отправьте команды бота следующим сообщением: каждая с новой строки вида «команда описание». «-» очистит список."),
}
CMD_ALIASES = {"/newtoken": "/token", "/deletebot": "/revoke"}
CONFIRM_WORDS = {"да", "yes", "y", "+", "удалить", "ок", "ok"}


def pending_get(bare, now=None):
    st = PENDING.get(bare)
    if not st:
        return None
    now = time.time() if now is None else now
    if now - st.get("ts", 0) > PENDING_TTL_SEC:
        PENDING.pop(bare, None)
        return None
    return st


def pending_set(bare, now=None, **state):
    state["ts"] = time.time() if now is None else now
    PENDING[bare] = state
    return state


def pending_clear(bare):
    PENDING.pop(bare, None)


def name_problem(raw):
    """Empty string = the bot name is acceptable, otherwise a human reason."""
    name = (raw or "").strip().lower().lstrip("@")
    if not name:
        return "Имя пустое."
    # Зарезервированные имена — до проверки формы: системные боты (hgmonitor_bot)
    # и сервисные аккаунты получают честное «занято системой», а не «не подходит».
    if name in RESERVED:
        return "Это имя занято системой, выберите другое."
    if not re.fullmatch(r"[a-z0-9_]+", name):
        return "Можно только латиницу, цифры и _ (без пробелов и других символов)."
    if not name[0].isalpha():
        return "Имя должно начинаться с буквы."
    if not name.endswith("_bot"):
        base = name[:-3].rstrip("_") if name.endswith("bot") else name
        hint = (" Например: %s_bot" % base) if base else ""
        return "Имя обязательно должно заканчиваться на _bot." + hint
    if len(name) < 6:
        return "Слишком короткое: минимум 6 символов вместе с _bot."
    if len(name) > 30:
        return "Слишком длинное: максимум 30 символов вместе с _bot."
    if not NAME_RE.match(name):
        return "Имя не подходит. Пример: echo_bot."
    return ""


def masked(token):
    token = token or ""
    return "•••" + token[-4:] if len(token) >= 4 else "•••(нет токена)"


# --- message formatting (pure helpers, unit-tested) ---
# The app renders chat text as HTML (bold, links, <code>) and copies the text of
# <code> on tap, so tokens are sent in <code>. Everything user-controlled
# (bot names, titles, descriptions, server error output) must go through esc().
def esc(value):
    return _html.escape(str(value if value is not None else ""), quote=False)


def code(value):
    return "<code>%s</code>" % esc(value)


def html_markup(markup):
    """Formatted text -> wire form: newlines become <br> (HTML ignores them)."""
    return str(markup).replace("\r\n", "\n").replace("\n", "<br>")


def text_markup(text):
    """Plain text -> wire form: shown literally, line breaks kept."""
    return html_markup(esc(text))


def _created_ts(rec):
    raw = (rec or {}).get("created") or ""
    try:
        return datetime.fromisoformat(str(raw).replace("Z", "+00:00")).timestamp()
    except Exception:
        return 0.0

def creation_denied(bots, owner, now_ts=None):
    """Empty string = creation allowed. Quota per owner + creations per window."""
    import time as _time
    now = _time.time() if now_ts is None else float(now_ts)
    mine = [(r or {}) for r in (bots or {}).values() if (r or {}).get("owner") == owner]
    if BOT_QUOTA_PER_OWNER > 0 and len(mine) >= BOT_QUOTA_PER_OWNER:
        return "⛔ Лимит ваших ботов исчерпан: у одного владельца может быть не более %d ботов. Удалите лишнего командой /revoke." % BOT_QUOTA_PER_OWNER
    if BOT_CREATE_MAX_PER_WINDOW > 0 and BOT_CREATE_WINDOW_SEC > 0:
        recent = sum(1 for r in mine if now - _created_ts(r) < BOT_CREATE_WINDOW_SEC)
        if recent >= BOT_CREATE_MAX_PER_WINDOW:
            return "⛔ Слишком частое создание: не более %d ботов за %d ч. Попробуйте позже." % (BOT_CREATE_MAX_PER_WINDOW, max(1, BOT_CREATE_WINDOW_SEC // 3600))
    return ""

HELP_HTML = """🤖 <b>BotFather — справка</b>

👋 Добро пожаловать! Я помогаю создавать и управлять ботами Hydra.

<b>Быстрый старт</b>
• <code>/newbot</code> — создать нового бота (например: <code>/newbot echo_bot</code>)
• <code>/mybots</code> — ваши боты и токены
• <code>/menu</code> — главное меню с кнопками

<b>Как это работает</b>
Напишите команду — недостающее я спрошу следующим сообщением.
Нажмите на команду, чтобы скопировать её.

<b>Все команды</b>
<code>/newbot</code> — создать бота (до 5, не более 3 в сутки)
<code>/mybots</code> — список ваших ботов
<code>/publishapp</code> — опубликовать мини-приложение (ссылка + превью на проверку)
<code>/publishwidget</code> — создать виджет (myname_widget или виджет мини-приложения)
<code>/show</code> — показать токен бота
<code>/token</code> — выпустить новый токен
<code>/setname</code> — название бота
<code>/setdescription</code> — описание (до 512 символов)
<code>/setabouttext</code> — «о себе» (до 120 символов)
<code>/setcommands</code> — меню команд бота
<code>/settags</code> — теги для поиска
<code>/public</code> — показать/скрыть в каталоге
<code>/transfer</code> — передать бота другому
<code>/revoke</code> — удалить бота
<code>/cancel</code> — отменить текущий вопрос
<code>/menu</code> — главное меню с кнопками
<code>/help</code> — эта справка

Имя бота всегда заканчивается на <code>_bot</code>.
Профиль: https://hydrachat.online/ИМЯ_bot
Документация: https://hydrachat.online/docs/ru/bots.html#botfather
Шифрование: ключи обмениваются через HGKEY1:, сообщения — HGENC1:"""


MENU_HTML = """🤖 <b>BotFather — главное меню</b>

Выберите действие кнопками ниже:

━━━━━━━━━━━━━━━━━━━━
🆕 <b>Создание</b> — новые боты
🔑 <b>Токены</b> — показать / выпустить токен
🎨 <b>Оформление</b> — название, описание, теги
🌐 <b>Каталог</b> — публикация бота
⚙️ <b>Управление</b> — передать, удалить, отменить
━━━━━━━━━━━━━━━━━━━━

Имя бота всегда заканчивается на <code>_bot</code>.
Профиль: https://hydrachat.online/ИМЯ_bot
Документация: https://hydrachat.online/docs/ru/bots.html#botfather"""


# Навигация, которая добавляется в конец каждого сообщения с кнопками.
NAV_BUTTONS = [
    [{"text": "🔙 В главное меню", "data": "/menu"}],
]

# Кнопки для диалогов (когда бот ждёт ответа): отмена + меню.
# Одна кнопка в ряд — клиент рендерит каждый ряд на всю ширину, так кнопки
# идут друг за другом сверху вниз и по ним удобно попадать пальцем.
DIALOG_BUTTONS = [
    [{"text": "❌ Отмена", "data": "/cancel"}],
    [{"text": "🔙 В меню", "data": "/menu"}],
]

MENU_BUTTONS = [
    [{"text": "🆕 Создать бота", "data": "/newbot"}],
    [{"text": "📱 Опубликовать мини-приложение", "data": "/publishapp"}],
    [{"text": "🧩 Создать виджет", "data": "/publishwidget"}],
    [{"text": "📋 Мои боты", "data": "/mybots"}],
    [{"text": "🔑 Показать токен", "data": "/show"}],
    [{"text": "🔄 Новый токен", "data": "/token"}],
    [{"text": "🌐 Каталог (on/off)", "data": "/public"}],
    [{"text": "✏️ Название", "data": "/setname"}],
    [{"text": "📝 Описание", "data": "/setdescription"}],
    [{"text": "🏷 Теги", "data": "/settags"}],
    [{"text": "🔄 Передать бота", "data": "/transfer"}],
    [{"text": "🗑 Удалить бота", "data": "/revoke"}],
    [{"text": "❓ Помощь", "data": "/help"}],
]
# Быстрые команды — постоянная клавиатура внизу экрана (как у Telegram).
QUICK_COMMANDS = [
    [{"text": "🛠️ Создать бота", "data": "/newbot"},
     {"text": "📋 Мои боты", "data": "/mybots"}],
    [{"text": "🔑 Показать токен", "data": "/show"},
     {"text": "🏠 В меню", "data": "/menu"}],
]

# Подтверждение destructive действий (Да / Отмена).
CONFIRM_BUTTONS = [
    [{"text": "✅ Да, удалить", "data": "/confirm_yes"},
     {"text": "❌ Отмена", "data": "/cancel"}],
]




def log(*args):
    print("[botfather]", *args, flush=True)


def b64e(raw: bytes) -> str:
    return base64.b64encode(raw).decode("ascii")


def load_json(path, default):
    try:
        with open(path, "r", encoding="utf-8") as f:
            return json.load(f)
    except Exception:
        return default


def save_json(path, data):
    tmp = "%s.tmp.%d.%s" % (path, os.getpid(), secrets.token_hex(4))
    fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w", encoding="utf-8") as f:
        json.dump(data, f, ensure_ascii=False, indent=1)
        f.flush()
        os.fsync(f.fileno())
    os.replace(tmp, path)


def _publish_miniapp(owner, payload):
    """Публикация мини-приложения через общий hg_panel.botfather_api.

    BotFather живёт в /opt/botfather и не видит пакет панели, поэтому путь
    добавляется лениво. Вызов синхронный (проверка URL до 6 с) — команда
    /publishapp выполняется редко, блокировка event loop на это время
    допустима. В тестах функция подменяется.
    """
    import sys
    here = os.path.dirname(os.path.abspath(__file__))
    candidates = [
        "/opt/haligali-server-admin",
        os.path.abspath(os.path.join(here, "..", "..", "server-admin")),
    ]
    for path in candidates:
        if os.path.isdir(path) and path not in sys.path:
            sys.path.insert(0, path)
    from hg_panel import botfather_api
    return botfather_api.publish_app(owner, payload)


def _publish_widget(owner, payload):
    """Создание виджета через общий hg_panel.botfather_api (как /publishapp)."""
    import sys
    here = os.path.dirname(os.path.abspath(__file__))
    candidates = [
        "/opt/haligali-server-admin",
        os.path.abspath(os.path.join(here, "..", "..", "server-admin")),
    ]
    for path in candidates:
        if os.path.isdir(path) and path not in sys.path:
            sys.path.insert(0, path)
    from hg_panel import botfather_api
    return botfather_api.publish_widget(owner, payload)


def ejabberdctl(*args):
    r = subprocess.run(
        ["docker", "exec", "haligali-ejabberd", "ejabberdctl", *args],
        capture_output=True, text=True, timeout=30,
    )
    return r.returncode, (r.stdout + r.stderr).strip()


def registered_users():
    _rc, out = ejabberdctl("registered_users", DOMAIN)
    return set(line.strip() for line in out.splitlines() if line.strip())


class BotFather(slixmpp.ClientXMPP):
    def __init__(self, jid, password):
        # ejabberd has no STARTTLS on c2s; SCRAM channel-binding
        # then fails, so allow PLAIN (daemon connects via 127.0.0.1 on same host).
        super().__init__(jid, password,
                         plugin_config={'feature_mechanisms': {'unencrypted_plain': True}})
        self.ssl_context = ssl._create_unverified_context()
        self._connected = False
        self.add_event_handler("session_start", self.on_session_start)
        self.add_event_handler("message", self.on_message)
        self.add_event_handler("presence", self.on_presence)
        self.add_event_handler("disconnected", self.on_disconnected)

        data = load_json(KEYS_FILE, {})
        if data.get("priv"):
            self.priv = serialization.load_der_private_key(
                base64.b64decode(data["priv"]), password=None)
        else:
            self.priv = ec.generate_private_key(ec.SECP256R1())
            data["priv"] = b64e(self.priv.private_bytes(
                serialization.Encoding.DER,
                serialization.PrivateFormat.PKCS8,
                serialization.NoEncryption()))
            save_json(KEYS_FILE, data)
        self.pub_b64 = b64e(self.priv.public_key().public_bytes(
            serialization.Encoding.DER,
            serialization.PublicFormat.SubjectPublicKeyInfo))
        self.peers = data.get("peers", {}) or {}
        self.bots = load_json(BOTS_FILE, {}) or {}
        self.ratings = load_json(RATINGS_FILE, {}) or {}
        self.reviews = load_json(REVIEWS_FILE, {}) or {}
        if not isinstance(self.reviews, dict):
            self.reviews = {}
        self.reports = load_json(REPORTS_FILE, []) or []
        if not isinstance(self.reports, list):
            self.reports = []
        self._report_times = {}
        # user_state[bare] = list of previous screens (command strings) for 'Назад' navigation
        self.user_state = {}

    # --- navigation helpers -------------------------------------------------

    def push_state(self, bare, state):
        stack = self.user_state.get(bare, [])
        if not stack or stack[-1] != state:
            stack.append(state)
        self.user_state[bare] = stack[-10:]

    def pop_state(self, bare):
        stack = self.user_state.get(bare, [])
        if len(stack) > 1:
            stack.pop()
            self.user_state[bare] = stack
            return stack[-1] if stack else None
        return None

    def nav_buttons(self, bare):
        stack = self.user_state.get(bare, [])
        has_back = len(stack) > 1
        rows = []
        if has_back:
            rows.append([{"text": "🔙 Назад", "data": "/back"},
                         {"text": "🏠 В главное меню", "data": "/menu"}])
        else:
            rows.append([{"text": "🏠 В главное меню", "data": "/menu"}])
        return rows

    def menu_html(self, bare):
        mine = self._my_bots(bare)
        count = len(mine)
        quota = BOT_QUOTA_PER_OWNER
        return ("🤖 <b>BotFather — главное меню</b>\n\n"
                "\u0412ыберите действие кнопками ниже:\n\n"
                "\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\n"
                "\U0001f1f4 ✅ <b>Создание</b> \u2014 новые боты\n"
                "\U0001f511 ✑ <b>Токены</b> \u2014 показать / выпустить токен\n"
                "\u2728 ✮ <b>Оформление</b> \u2014 название, описание, теги\n"
                "\U0001f310 ❏ <b>Каталог</b> \u2014 публикация бота\n"
                "\u2757 ✍ <b>Управление</b> \u2014 передать, удалить, отменить\n"
                "\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\u2501\n\n"
                "\U0001f4cb Ваши боты: <b>%d/%d</b>\n"
                "\u0418мя бота всегда заканчивается на <code>_bot</code>\n"
                "\u041fрофиль: https://hydrachat.online/\u0418МЯ_bot\n"
                "\u0414окументация: https://hydrachat.online/docs/ru/bots.html#botfather" % (count, quota))

    # --- crypto helpers -------------------------------------------------
    def save_keys(self):
        save_json(KEYS_FILE, {
            "priv": b64e(self.priv.private_bytes(
                serialization.Encoding.DER,
                serialization.PrivateFormat.PKCS8,
                serialization.NoEncryption())),
            "peers": self.peers,
        })

    def peer_pubkey(self, bare):
        pub64 = self.peers.get(bare)
        if not pub64:
            return None
        try:
            return serialization.load_der_public_key(base64.b64decode(pub64))
        except Exception:
            return None

    # HKDF salt/info must match the app's util/Crypto.java exactly, otherwise
    # the two sides derive different AES keys and every message fails to
    # decrypt ("ключ изменился?").
    HKDF_SALT = b"Hydra/ECDH-HKDF/v1"
    HKDF_INFO = b"Hydra/ECDH/fallback"

    def _hkdf_sha256(self, ikm):
        import hmac as _hmac
        prk = _hmac.new(self.HKDF_SALT, ikm, hashlib.sha256).digest()
        t = b""
        okm = b""
        counter = 1
        while len(okm) < 32:
            t = _hmac.new(prk, t + self.HKDF_INFO + bytes([counter]), hashlib.sha256).digest()
            okm += t
            counter += 1
        return okm[:32]

    def shared_key(self, bare):
        """Primary (HKDF) shared key, matching current app builds."""
        pub = self.peer_pubkey(bare)
        if pub is None:
            return None
        secret = self.priv.exchange(ec.ECDH(), pub)
        return self._hkdf_sha256(secret)

    def shared_key_legacy(self, bare):
        """Pre-HKDF (SHA-256) key, for messages from older app builds."""
        pub = self.peer_pubkey(bare)
        if pub is None:
            return None
        secret = self.priv.exchange(ec.ECDH(), pub)
        return hashlib.sha256(secret).digest()

    def decrypt(self, bare, wire_b64):
        raw = base64.b64decode(wire_b64)
        last = None
        for key in (self.shared_key(bare), self.shared_key_legacy(bare)):
            if key is None:
                continue
            try:
                return AESGCM(key).decrypt(raw[:12], raw[12:], None).decode("utf-8")
            except Exception as e:
                last = e
        if last is not None:
            raise last
        return None

    def send_plain(self, bare, text):
        """Raw wire message (key announcements, ciphertext). Not formatted."""
        self.make_message(mto=bare, mbody=text, mtype="chat").send()

    def _deliver(self, bare, markup):
        """Send already-formatted markup, encrypted when a secure chat exists."""
        if getattr(self, "_force_plain", False):
            self.send_plain(bare, markup)
            return
        key = self.shared_key(bare)
        if key is None:
            self.send_plain(bare, markup)
            return
        iv = os.urandom(12)
        ct = AESGCM(key).encrypt(iv, markup.encode("utf-8"), None)
        self.send_plain(bare, "HGENC1:" + b64e(iv + ct))

    def send_text(self, bare, text):
        """Plain text: shown literally (escaped), line breaks kept."""
        self._deliver(bare, text_markup(text))

    def send_html(self, bare, markup):
        """Formatted message. Interpolated user data must go through esc()."""
        self._deliver(bare, html_markup(markup))

    def notice_plain(self, bare, text):
        """Unencrypted notice that must never carry credentials."""
        self.send_plain(bare, text_markup(text))

    def send_secret(self, bare, markup):
        """Send credentials ONLY encrypted; never fall back to plaintext.

        `markup` is formatted text (see html_markup); escape user data."""
        key = self.shared_key(bare)
        if key is None:
            self.notice_plain(bare, "🔒 Не отправлю токен открытым текстом. Откройте защищённый чат со мной в приложении Hydra (напишите любое сообщение), затем повторите команду.")
            return False
        iv = os.urandom(12)
        ct = AESGCM(key).encrypt(iv, html_markup(markup).encode("utf-8"), None)
        self.send_plain(bare, "HGENC1:" + b64e(iv + ct))
        return True

    def send_with_buttons(self, bare, text, buttons):
        """Send a formatted message with inline buttons (Telegram-style).

        buttons: list of rows, each row is a list of {"text": ..., "data": ...}.
        Button "data" is the command executed on tap (e.g. "/newbot").
        """
        import json as _json
        # The app renders this text as HTML (Html.fromHtml), so raw newlines
        # would collapse into spaces. Convert them to <br> like other markup.
        payload = {"text": html_markup(text), "buttons": buttons}
        markup = "HGBTN1:" + _json.dumps(payload, ensure_ascii=False)
        if getattr(self, "_force_plain", False):
            self.send_plain(bare, markup)
            return
        key = self.shared_key(bare)
        if key is None:
            self.send_plain(bare, markup)
            return
        iv = os.urandom(12)
        ct = AESGCM(key).encrypt(iv, markup.encode("utf-8"), None)
        self.send_plain(bare, "HGENC1:" + b64e(iv + ct))

    def _mutate_bots(self, fn):
        """Reload bots.json under the shared flock, apply fn(bots), persist.

        BotFather previously overwrote the whole file from its in-memory
        copy, rolling back TokenBot/BotAPI changes (token rotations).
        """
        lockf = open(BOTS_LOCK, "a+")
        try:
            fcntl.flock(lockf, fcntl.LOCK_EX)
            bots = load_json(BOTS_FILE, {}) or {}
            if not isinstance(bots, dict):
                bots = {}
            result = fn(bots)
            save_json(BOTS_FILE, bots)
            self.bots = bots
            return result
        finally:
            try:
                fcntl.flock(lockf, fcntl.LOCK_UN)
            finally:
                lockf.close()

    def announce_key(self, bare):
        self.send_plain(bare, "HGKEY1:" + self.pub_b64)

    # --- xmpp events ----------------------------------------------------
    def on_session_start(self, event):
        self._connected = True
        self.send_presence()
        try:
            self.get_roster()
        except Exception as e:
            log("roster error:", e)
        log("connected as", OWN_JID, "owners:", ",".join(sorted(OWNERS)))

    def on_presence(self, pres):
        if pres["type"] == "subscribe":
            frm = pres["from"].bare
            try:
                self.send_presence(pto=frm, ptype="subscribed")
                self.send_presence(pto=frm)
                log("accepted subscription from", frm)
            except Exception as e:
                log("presence error:", e)

    def on_disconnected(self, event):
        self._connected = False
        log("disconnected from XMPP server")

    def on_message(self, msg):
        try:
            if msg["type"] not in ("chat", "normal"):
                return
            bare = msg["from"].bare
            if bare == OWN_JID:
                return
            body = (msg["body"] or "").strip()
            if not body:
                return

            if body.startswith("HGKEY1:"):
                pub64 = body[len("HGKEY1:"):].strip()
                try:
                    serialization.load_der_public_key(base64.b64decode(pub64))
                except Exception as e:
                    log("invalid HGKEY1 from", bare, e)
                    return
                if self.peers.get(bare) != pub64:
                    self.peers[bare] = pub64
                    self.save_keys()
                    log("stored peer key for", bare)
                # Always announce our own key back: the peer may have lost
                # ours (contact-key wipe on app update) while their key is
                # unchanged, so announcing only on change would deadlock.
                self.announce_key(bare)
                return

            if body in ("HGENC1:on", "HGENC1:off"):
                return

            # Reply in the same mode the sender used: if they have no key
            # for us yet (plain text), an encrypted reply is unreadable.
            self._force_plain = not body.startswith("HGENC1:")
            text = body
            if body.startswith("HGENC1:"):
                if bare not in self.peers:
                    self.announce_key(bare)
                    log("no peer key yet for", bare)
                    return
                try:
                    text = self.decrypt(bare, body[len("HGENC1:"):].strip())
                except Exception as e:
                    log("decrypt failed from", bare, repr(e), "cipherlen=", len(body), "storedprefix=", self.peers.get(bare, "")[:48])
                    # Trigger a key re-exchange: the client replies to our
                    # announcement with its (possibly new) key, then the user
                    # can resend the message.
                    self.announce_key(bare)
                    self.send_plain(bare, "Не удалось расшифровать сообщение (ключ изменился?). Отправьте его ещё раз.")
                    return

            text = text.strip()

            # HGCB1:<msgId>:<data> — inline keyboard button tap from the app.
            # The button's data field IS the command to run (e.g. "/newbot").
            # ВАЖНО: проверяем уже расшифрованный текст. Раньше проверка стояла
            # до decrypt() и смотрела в сырое тело, поэтому шифрованное
            # нажатие кнопки (HGENC1 после HGKEY-обмена) не распознавалось и
            # бот отвечал обычным приветствием вместо команды.
            if text.startswith("HGCB1:"):
                rest = text[len("HGCB1:"):]
                sep = rest.find(":")
                if sep < 0:
                    log("malformed HGCB1 from", bare, repr(text))
                    return
                msg_id = rest[:sep]
                data = rest[sep + 1:]
                log("button tap from", bare, "msgId=", msg_id, "data=", data)
                # Execute the button data as a command.
                if data.startswith("/"):
                    self.handle_command(bare, data)
                else:
                    # Non-slash data: treat as plain text for pending dialogues.
                    st = pending_get(bare)
                    if st:
                        self.continue_pending(bare, data, st)
                    elif data:
                        self.send_text(bare, "👋 Я BotFather. Напишите /menu — кнопками можно управлять ботом, не вводя команды.")
                return

            self.handle_command(bare, text)
        except Exception as e:
            log("message handler error:", repr(e))

    # --- commands ---------------------------------------------------------
    def handle_command(self, bare, text):
        # Страховка: HGCB1 мог долететь в обход on_message (повторная
        # доставка/очередь) — разворачиваем его здесь в саму команду.
        if text.startswith("HGCB1:"):
            rest = text[len("HGCB1:"):]
            sep = rest.find(":")
            if sep >= 0:
                text = rest[sep + 1:]
        log("cmd from", bare, ":", text[:120])
        if text.startswith("HGRATE1:"):
            self.cmd_rate(bare, text)
            return
        if text.startswith("HGREVIEW1:"):
            self.cmd_review(bare, text)
            return
        if text.startswith("HGREPORT1:"):
            self.cmd_report(bare, text)
            return
        if not XMPP_COMMANDS_ENABLED:
            self.send_text(bare, REDIRECT_TEXT)
            return
        self._reload_bots()
        if not text.startswith("/"):
            st = pending_get(bare)
            if st:
                self.continue_pending(bare, text, st)
            elif text:
                self.send_text(bare, "👋 Здравствуйте! Я BotFather. Чтобы создать бота, напишите /newbot — дальше я подскажу. Все команды: /help.")
            return
        parts = text.split()
        cmd = parts[0].lower()
        cmd = CMD_ALIASES.get(cmd, cmd)

        if cmd == "/cancel":
            had = pending_get(bare) is not None
            pending_clear(bare)
            self.send_text(bare, "Отменено." if had else "Отменять нечего.")
            return
        if cmd == "/back":
            pending_clear(bare)
            prev = self.pop_state(bare)
            if prev:
                # Re-run the previous command to restore that screen.
                self.handle_command(bare, prev)
            else:
                self.send_with_buttons(bare, self.menu_html(bare), MENU_BUTTONS)
            return
        if cmd == "/confirm_yes":
            st = pending_get(bare)
            pending_clear(bare)
            if st and st.get("flow") == "confirm":
                self.cmd_revoke(bare, ["/revoke", st.get("bot")])
            else:
                self.send_with_buttons(bare, "Нечего подтверждать.", MENU_BUTTONS)
            return
        # A new command always replaces an unfinished dialogue.
        pending_clear(bare)

        if cmd in ("/start", "/help", "/menu"):
            # Clients resend an unacked /start at every login; do not spam
            # the same reply each reconnect (seen 2026-12-14). /menu and /help
            # can be tapped by the user at any time, so never drop them.
            if cmd == "/start":
                import time as _time
                now = _time.time()
                last = getattr(self, "_last_start", {}).get(bare, 0)
                if now - last < 600:
                    return
                self._last_start = getattr(self, "_last_start", {})
                self._last_start[bare] = now
            # Announce our public key so the client can encrypt replies
            # (tokens via /show /token, and any future HGENC1: messages).
            # Without this the client never gets our key: BotFather only
            # sends HGKEY1: in response to an encrypted message the client
            # cannot send without already having our key ("курица и яйцо").
            try:
                self.announce_key(bare)
            except Exception:
                pass
            # Show beautiful menu with buttons for quick access.
            self.push_state(bare, "/menu")
            text = self.menu_html(bare) if cmd == "/menu" else HELP_HTML
            self.send_with_buttons(bare, text, MENU_BUTTONS + self.nav_buttons(bare))
            return

        # Creation is open to every signed-in user (quota in creation_denied);
        # management commands below enforce per-bot ownership via _owned_bot,
        # so any owner can manage THEIR bots (TokenBot already worked this way).
        if cmd == "/newbot":
            deny = creation_denied(self.bots, bare)
            if deny:
                self.send_text(bare, deny)
                return
            self.cmd_newbot(bare, parts)
            return
        if cmd == "/publishapp":
            self.cmd_publishapp(bare, parts)
            return
        if cmd == "/publishwidget":
            self.cmd_publishwidget(bare, parts)
            return
        if cmd in WIZARD_CMDS and self.begin_wizard(bare, cmd, parts, text):
            return
        if cmd == "/mybots":
            self.cmd_mybots(bare)
        elif cmd == "/show":
            self.cmd_show(bare, parts)
        elif cmd == "/token":
            self.cmd_token(bare, parts)
        elif cmd in ("/setdescription", "/setabouttext"):
            field = "description" if cmd == "/setdescription" else "about_text"
            limit = 512 if field == "description" else 120
            self.cmd_set_field(bare, parts, field, limit)
        elif cmd == "/setcommands":
            self.cmd_setcommands(bare, text)
        elif cmd == "/setname":
            self.cmd_setname(bare, parts)
        elif cmd == "/setphoto":
            self.cmd_setphoto(bare, parts)
        elif cmd == "/public":
            self.cmd_public(bare, parts)
        elif cmd == "/transfer":
            self.cmd_transfer(bare, parts)
        elif cmd == "/settags":
            self.cmd_settags(bare, parts)
        elif cmd in ("/revoke", "/deletebot"):
            self.cmd_revoke(bare, parts)
        else:
            self.send_text(bare, "Неизвестная команда. Напишите /help.")

    # --- guided dialogue ----------------------------------------------------
    def _reload_bots(self):
        """Refresh the in-memory registry: TokenBot/BotAPI also write bots.json."""
        fresh = load_json(BOTS_FILE, None)
        if isinstance(fresh, dict):
            self.bots = fresh

    def _my_bots(self, bare):
        return sorted(n for n, rec in self.bots.items() if (rec or {}).get("owner") == bare)

    # --- публикация мини-приложений (/publishapp) --------------------------

    def cmd_publishapp(self, bare, parts):
        """Начать диалог публикации мини-приложения: URL -> название -> описание."""
        if len(parts) >= 2:
            url = parts[1].strip()
            if not url.lower().startswith("https://"):
                self.send_with_buttons(bare, "❌ Нужна HTTPS-ссылка вида <code>https://example.com/app</code>. Отправьте адрес приложения ещё раз.", DIALOG_BUTTONS)
                pending_set(bare, flow="publishapp", step="url")
                self.push_state(bare, "/publishapp")
                return
            self._publishapp_step(bare, url, {"flow": "publishapp", "step": "url"})
            return
        pending_set(bare, flow="publishapp", step="url")
        self.push_state(bare, "/publishapp")
        self.send_with_buttons(
            bare,
            "📱 <b>Публикация мини-приложения</b>\n\n"
            "Отправьте HTTPS-ссылку на <b>рабочее приложение</b> (например <code>https://example.com/app</code>).\n"
            "Я проверю, что страница открывается, и добавлю ссылку с превью в заявку на модерацию.\n\n"
            "Отмена — /cancel",
            DIALOG_BUTTONS)

    def _publishapp_step(self, bare, text, st):
        step = st.get("step") or "url"
        raw = str(text or "").strip()
        if step == "url":
            if not raw.lower().startswith("https://"):
                pending_set(bare, flow="publishapp", step="url")
                self.push_state(bare, "/publishapp")
                self.send_with_buttons(bare, "❌ Нужна HTTPS-ссылка (начинается с https://). Отправьте адрес приложения ещё раз.", DIALOG_BUTTONS)
                return
            pending_set(bare, flow="publishapp", step="title", url=raw)
            self.push_state(bare, "/publishapp")
            self.send_with_buttons(bare, "Теперь отправьте название приложения (до 64 символов).", DIALOG_BUTTONS)
            return
        if step == "title":
            title = raw[:64]
            if not title.strip():
                pending_set(bare, flow="publishapp", step="title", url=st.get("url"))
                self.send_with_buttons(bare, "Название не должно быть пустым. Отправьте название приложения.", DIALOG_BUTTONS)
                return
            pending_set(bare, flow="publishapp", step="desc", url=st.get("url"), title=title.strip())
            self.push_state(bare, "/publishapp")
            self.send_with_buttons(bare, "Отправьте короткое описание приложения (до 512 символов) или «-», чтобы пропустить.", DIALOG_BUTTONS)
            return
        # step == "desc"
        desc = "" if raw in ("-", "—", "skip", "/skip") else raw[:512]
        pending_clear(bare)
        res, err = _publish_miniapp(bare, {
            "title": st.get("title") or "",
            "url": st.get("url") or "",
            "description": desc,
        })
        if err:
            if str(err).startswith("url_http_"):
                reason = "Приложение ответило ошибкой HTTP %s. Проверьте, что ссылка открывается без входа." % str(err).split("_")[-1]
            else:
                reason = {
                    "bad_url": "Нужна корректная HTTPS-ссылка.",
                    "url_private": "Ссылка ведёт на локальный или приватный адрес — нужен публичный HTTPS-адрес.",
                    "url_unreachable": "Не удалось открыть ссылку. Проверьте, что приложение доступно с сервера и не требует входа.",
                    "url_redirect": "Ссылка редиректит без адреса назначения — проверьте адрес приложения.",
                    "url_too_many_redirects": "Слишком много редиректов по ссылке — укажите прямой адрес приложения.",
                    "bad_title": "Некорректное название приложения.",
                    "exists": "Приложение с таким именем/id уже существует.",
                }.get(str(err), "Не удалось отправить приложение: " + str(err))
            self.send_with_buttons(bare, "❌ " + esc(reason) + "\n\nПопробовать ещё раз: /publishapp", DIALOG_BUTTONS)
            return
        preview = (res or {}).get("preview") or {}
        lines = [
            "✅ <b>Заявка отправлена на модерацию</b>",
            "",
            "Название: " + esc(str((res or {}).get("id") or "")),
        ]
        if preview.get("title"):
            lines.append("Заголовок со страницы: " + esc(str(preview.get("title"))))
        if preview.get("description"):
            lines.append("Описание: " + esc(str(preview.get("description"))[:200]))
        lines += [
            "Ссылка на приложение: " + esc(str(st.get("url") or "")),
            "",
            "Модератор сразу видит рабочую ссылку и превью.",
            "Открыть предпросмотр для проверки: " + esc(str((res or {}).get("review_url") or "")),
        ]
        self.send_text(bare, "\n".join(lines))

    # --- создание виджетов (/publishwidget) ---------------------------------

    def cmd_publishwidget(self, bare, parts):
        """Диалог создания виджета: URL -> название -> slug -> приложение -> разрешения."""
        if len(parts) >= 2 and parts[1].strip().lower().startswith("https://"):
            self._publishwidget_step(bare, parts[1].strip(), {"flow": "publishwidget", "step": "url"})
            return
        pending_set(bare, flow="publishwidget", step="url")
        self.push_state(bare, "/publishwidget")
        self.send_with_buttons(
            bare,
            "🧩 <b>Создание виджета</b>\n\n"
            "Виджет — отдельная сущность: <code>myname_widget</code> или виджет у вашего мини-приложения.\n\n"
            "Отправьте HTTPS-ссылку на <b>страницу виджета</b> (HTML/JS, например <code>https://example.com/widget.html</code>).\n\nОтмена — /cancel",
            DIALOG_BUTTONS)

    def _publishwidget_step(self, bare, text, st):
        step = st.get("step") or "url"
        raw = str(text or "").strip()
        if step == "url":
            if not raw.lower().startswith("https://"):
                pending_set(bare, flow="publishwidget", step="url")
                self.push_state(bare, "/publishwidget")
                self.send_with_buttons(bare, "❌ Нужна HTTPS-ссылка (начинается с https://). Отправьте адрес страницы виджета ещё раз.", DIALOG_BUTTONS)
                return
            pending_set(bare, flow="publishwidget", step="title", url=raw)
            self.push_state(bare, "/publishwidget")
            self.send_with_buttons(bare, "Отправьте название виджета (до 64 символов).", DIALOG_BUTTONS)
            return
        if step == "title":
            title = raw[:64]
            if not title.strip():
                pending_set(bare, flow="publishwidget", step="title", url=st.get("url"))
                self.send_with_buttons(bare, "Название не должно быть пустым. Отправьте название виджета.", DIALOG_BUTTONS)
                return
            pending_set(bare, flow="publishwidget", step="slug", url=st.get("url"), title=title.strip())
            self.push_state(bare, "/publishwidget")
            self.send_with_buttons(bare, "Отправьте slug виджета (например <b>myname</b>, получится <b>myname_widget</b>; 3–32 символа: латиница, цифры, _).", DIALOG_BUTTONS)
            return
        if step == "slug":
            slug = raw.lower().strip()
            if slug.endswith("_widget"):
                slug = slug[:-7]
            pending_set(bare, flow="publishwidget", step="miniapp", url=st.get("url"),
                        title=st.get("title"), slug=slug)
            self.push_state(bare, "/publishwidget")
            self.send_with_buttons(bare, "Укажите id вашего опубликованного мини-приложения для варианта «виджет у приложения» или отправьте <b>-</b> для самостоятельного виджета.", DIALOG_BUTTONS)
            return
        if step == "miniapp":
            mid = "" if raw in ("-", "—", "нет", "skip") else raw.lower()
            pending_set(bare, flow="publishwidget", step="perms", url=st.get("url"),
                        title=st.get("title"), slug=st.get("slug"), miniapp_id=mid)
            self.push_state(bare, "/publishwidget")
            self.send_with_buttons(bare, "Разрешения через запятую: <code>network</code>, <code>vpn_status</code>, <code>storage</code>, <code>chat</code> (или <b>-</b> для network).", DIALOG_BUTTONS)
            return
        # step == "perms" -> создаём
        perms = [] if raw in ("-", "—", "skip") else [p.strip().lower() for p in raw.split(",") if p.strip()]
        pending_clear(bare)
        res, err = _publish_widget(bare, {
            "name": st.get("slug") or "",
            "title": st.get("title") or "",
            "url": st.get("url") or "",
            "miniapp_id": st.get("miniapp_id") or "",
            "permissions": perms,
        })
        if err:
            reason = {
                "bad_url": "Нужна корректная HTTPS-ссылка.",
                "url_private": "Ссылка ведёт на локальный или приватный адрес — нужен публичный HTTPS-адрес.",
                "url_unreachable": "Не удалось открыть ссылку. Проверьте, что страница виджета доступна с сервера.",
                "bad_short_name": "Slug должен быть 3–32 символа: латиница, цифры и _.",
                "bad_permissions": "Недопустимое разрешение. Доступны: network, vpn_status, storage, chat.",
                "miniapp_not_found": "Мини-приложение не найдено.",
                "miniapp_forbidden": "Это мини-приложение принадлежит другому владельцу.",
                "miniapp_not_published": "Мини-приложение ещё не опубликовано.",
                "exists": "Виджет с таким id уже существует.",
            }.get(str(err), "Не удалось создать виджет: " + str(err))
            self.send_with_buttons(bare, "❌ " + esc(reason) + "\n\nПопробовать ещё раз: /publishwidget", DIALOG_BUTTONS)
            return
        lines = [
            "✅ <b>Виджет отправлен на модерацию</b>",
            "",
            "ID: " + esc(str((res or {}).get("id") or "")),
            "Страница виджета: " + esc(str(st.get("url") or "")),
            ("Мини-приложение: " + esc(str(st.get("miniapp_id") or ""))) if st.get("miniapp_id") else "Вариант: самостоятельный myname_widget",
            "API: " + esc(str((res or {}).get("api_url") or "")),
            "",
            "После одобрения виджет появится в GET /api/v1/widgets и в списке «+» на экране чатов.",
            "Проверка: " + esc(str((res or {}).get("review_url") or "")),
        ]
        self.send_text(bare, "\n".join(lines))

    def start_newbot(self, bare):
        pending_set(bare, flow="newbot")
        self.push_state(bare, "/newbot")
        self.send_with_buttons(bare,
            "🤖 <b>Создаём нового бота</b>\n\n"
            "Отправьте адрес бота <b>следующим сообщением</b>.\n"
            "В конце обязательно <code>_bot</code>, например: <code>echo_bot</code>\n\n"
            "• латиница в нижнем регистре, цифры и _\n"
            "• начинается с буквы\n"
            "• от 6 до 30 символов вместе с _bot\n\n"
            "Отмена — /cancel",
            DIALOG_BUTTONS)

    def finish_newbot(self, bare, text):
        name = text.strip().lower().lstrip("@")
        problem = name_problem(name)
        if problem:
            pending_set(bare, flow="newbot")
            self.push_state(bare, "/newbot")
            self.send_with_buttons(bare, "❌ <b>Имя не подходит</b>\n" + esc(problem) + "\n\nОтправьте адрес бота ещё раз — в конце обязательно <code>_bot</code>.", DIALOG_BUTTONS)
            return
        deny = creation_denied(self.bots, bare)
        if deny:
            pending_clear(bare)
            self.send_text(bare, deny)
            return
        if self._create_bot(bare, name):
            pending_clear(bare)
        else:
            pending_set(bare, flow="newbot")

    def begin_wizard(self, bare, cmd, parts, text):
        """Command sent without all its arguments: ask for them step by step.

        Returns False when the one-line form is complete, so the classic
        handlers (and the app, which always sends full commands) keep working.
        """
        _action, value_prompt = WIZARD_CMDS[cmd]
        has_bot = len(parts) >= 2
        if cmd == "/setcommands":
            has_value = len(text.strip().splitlines()) > 1
        else:
            has_value = len(parts) >= 3
        if has_bot and (has_value or value_prompt is None):
            return False
        mine = self._my_bots(bare)
        if not mine:
            self.send_text(bare, "У вас пока нет ботов. Создать: /newbot")
            return True
        if has_bot:
            name = parts[1].strip().lower().lstrip("@")
            if name not in mine:
                self.send_text(bare, "❌ Бот с таким именем не найден среди ваших. Ваши боты: /mybots")
                return True
            self._after_bot_chosen(bare, cmd, name)
            return True
        if len(mine) == 1:
            self._after_bot_chosen(bare, cmd, mine[0])
            return True
        self._ask_pick_bot(bare, cmd, mine)
        return True

    def _ask_pick_bot(self, bare, cmd, mine):
        pending_set(bare, flow="pick", cmd=cmd)
        self.push_state(bare, "/pick")
        action = WIZARD_CMDS[cmd][0]
        lines = ["🤖 <b>Какого бота %s?</b>" % esc(action), "Отправьте номер или адрес следующим сообщением:\n"]
        lines += ["%d. @%s" % (i, esc(n)) for i, n in enumerate(mine, 1)]
        lines.append("\nОтмена — /cancel")
        self.send_with_buttons(bare, "\n".join(lines), DIALOG_BUTTONS)

    def _after_bot_chosen(self, bare, cmd, name):
        value_prompt = WIZARD_CMDS[cmd][1]
        if cmd == "/revoke":
            pending_set(bare, flow="confirm", cmd=cmd, bot=name)
            self.push_state(bare, "/revoke")
            self.send_with_buttons(bare, "🗑 <b>Удалить @%s?</b>\nТокен перестанет работать, отменить это нельзя.\n\nПодтвердите удаление:" % esc(name), CONFIRM_BUTTONS)
        elif value_prompt is None:
            if not self.run_with_value(bare, cmd, name, ""):
                self.send_text(bare, "Когда будет готово, повторите: " + cmd)
        else:
            pending_set(bare, flow="value", cmd=cmd, bot=name)
            self.push_state(bare, cmd)
            self.send_with_buttons(bare, "✏️ <b>Бот @%s</b>\n%s" % (esc(name), esc(value_prompt)), DIALOG_BUTTONS)

    def continue_pending(self, bare, text, st):
        flow = st.get("flow")
        if flow == "newbot":
            self.finish_newbot(bare, text)
        elif flow == "pick":
            mine = self._my_bots(bare)
            choice = text.strip()
            name = None
            if choice.isdigit() and 1 <= int(choice) <= len(mine):
                name = mine[int(choice) - 1]
            elif choice.lower().lstrip("@") in mine:
                name = choice.lower().lstrip("@")
            if not name:
                pending_set(bare, flow="pick", cmd=st.get("cmd"))
                self.push_state(bare, "/pick")
                self.send_with_buttons(bare, "❌ Не нашёл такого среди ваших ботов. Отправьте номер или адрес из списка.", DIALOG_BUTTONS)
                return
            pending_clear(bare)
            self._after_bot_chosen(bare, st.get("cmd"), name)
        elif flow == "value":
            if self.run_with_value(bare, st.get("cmd"), st.get("bot"), text):
                pending_clear(bare)
            else:
                pending_set(bare, flow="value", cmd=st.get("cmd"), bot=st.get("bot"))
                self.push_state(bare, st.get("cmd"))
                self.send_with_buttons(bare, "Попробуйте ещё раз.", DIALOG_BUTTONS)
        elif flow == "confirm":
            pending_clear(bare)
            if text.strip().lower() in CONFIRM_WORDS:
                self.cmd_revoke(bare, ["/revoke", st.get("bot")])
            else:
                self.send_with_buttons(bare, "Отменено, бот @%s не тронут." % st.get("bot"), DIALOG_BUTTONS)
        elif flow == "publishapp":
            self._publishapp_step(bare, text, st)
        elif flow == "publishwidget":
            self._publishwidget_step(bare, text, st)
        else:
            pending_clear(bare)

    def run_with_value(self, bare, cmd, name, value):
        """Run a management command from dialogue answers. True = it worked."""
        words = value.split()
        cleared = value.strip() in ("-", "—")
        if cmd == "/show":
            return bool(self.cmd_show(bare, ["/show", name]))
        if cmd == "/token":
            return bool(self.cmd_token(bare, ["/token", name]))
        if cmd == "/revoke":
            return bool(self.cmd_revoke(bare, ["/revoke", name]))
        if cmd == "/setname":
            return bool(self.cmd_setname(bare, ["/setname", name] + words))
        if cmd == "/setdescription":
            return bool(self.cmd_set_field(bare, ["/setdescription", name] + words, "description", 512))
        if cmd == "/setabouttext":
            return bool(self.cmd_set_field(bare, ["/setabouttext", name] + words, "about_text", 120))
        if cmd == "/settags":
            return bool(self.cmd_settags(bare, ["/settags", name] + ([] if cleared else words)))
        if cmd == "/public":
            return bool(self.cmd_public(bare, ["/public", name, (words[0].lower() if words else "")]))
        if cmd == "/transfer":
            return bool(self.cmd_transfer(bare, ["/transfer", name, (words[0] if words else "")]))
        if cmd == "/setcommands":
            body = "" if cleared else value
            return bool(self.cmd_setcommands(bare, "/setcommands %s\n%s" % (name, body)))
        return False

    def cmd_newbot(self, bare, parts):
        if len(parts) < 2:
            self.start_newbot(bare)
            return
        name = parts[1].strip().lower().lstrip("@")
        problem = name_problem(name)
        if problem:
            self.send_html(bare, "❌ <b>Имя не подходит</b>\n" + esc(problem) + "\n\nПример: <code>/newbot echo_bot</code> — или просто <code>/newbot</code>, и я спрошу имя.")
            return
        if not self._create_bot(bare, name):
            pending_set(bare, flow="newbot")

    def _create_bot(self, bare, name):
        """Register the bot and hand over the token. True = dialogue is over,
        False = the name has to be re-sent (taken / reserved / no secure chat)."""
        if name in RESERVED:
            self.send_text(bare, "❌ Это имя занято системой, выберите другое.")
            return False
        if name in registered_users():
            if name in self.bots and self.bots[name].get("owner") == bare:
                self.send_text(bare, "ℹ️ Бот с таким именем уже существует и принадлежит вам. Токен: /show " + name + ", новый токен: /token " + name + ", список: /mybots.")
                return True
            self.send_text(bare, "❌ Это имя уже занято, выберите другое.")
            return False
        if self.shared_key(bare) is None:
            # The token must only leave encrypted; do not create a bot whose
            # token could not be delivered.
            self.notice_plain(bare, "🔒 Токен отправляю только в защищённом чате. Откройте защищённый чат со мной в приложении Hydra (напишите любое сообщение, ключ подхватится автоматически), затем отправьте имя бота ещё раз.")
            return False
        # XMPP-пароль и API-токен — разные секреты. В bots.json только хеши,
        # сами значения лежат в шифрованном хранилище gateway (botsecrets).
        xmpp_password = secrets.token_urlsafe(32)
        api_token = botsecrets.generate_api_token(name)
        _rc, out = ejabberdctl("register", name, DOMAIN, xmpp_password)
        if name not in registered_users():
            self.send_text(bare, "❌ Не удалось зарегистрировать бота: " + (out[:200] or "ejabberdctl error"))
            return True
        try:
            botsecrets.set_bot_secret(name, xmpp_password=xmpp_password,
                                      api_token=api_token)
        except Exception as e:
            self.send_text(bare, "❌ Не удалось сохранить секреты бота: " + str(e)[:120])
            return True
        new_rec = {
            "owner": bare,
            "created": datetime.now(timezone.utc).isoformat(),
            "token_sha256": botsecrets.token_sha256(api_token),
            "api_token_sha256": botsecrets.token_sha256(api_token),
            "xmpp_pass_sha256": botsecrets.token_sha256(xmpp_password),
            "webhook_url": None,
            "webhook_secret": None,
            # Private by default: a new bot enters the public catalog only
            # after the owner explicitly publishes it. Модерация оставлена
            # только для мини-приложений, бот создаётся одобренным.
            "public": False,
            "moderation_status": "approved",
            "tags": [],
        }
        self._mutate_bots(lambda bots: bots.__setitem__(name, new_rec))
        web_slug = name if str(name).endswith("_bot") else str(name) + "_bot"
        reply = (
            "🎉 <b>Бот создан!</b>\n\n"
            f"<b>Адрес:</b> @{esc(name)}\n"
            f"<b>Профиль:</b> https://hydrachat.online/{esc(web_slug)}\n\n"
            "🔑 <b>Bot API токен</b> — нажмите, чтобы скопировать:\n"
            f"{code(api_token)}\n\n"
            "<b>Подключение</b>\n"
            f"База API: {code('https://api.hydrachat.online/v1/bot')}\n"
            "Заголовок: <code>Authorization: Bearer &lt;токен&gt;</code>\n"
            "Пример: <code>GET /getMe</code>\n\n"
            "⚠️ Токен никому не передавайте. "
            f"<code>/show {esc(name)}</code> покажет его снова, "
            f"<code>/token {esc(name)}</code> выпустит новый (старый сразу перестанет работать).\n"
            "🔒 Бот <b>не опубликован</b> в каталоге: его видно только вам в /mybots. "
            "Включите публикацию командой "
            f"<code>/public {esc(name)} on</code> или на странице бота в приложении.\n"
            "Документация: https://api.hydrachat.online/"
        )
        self.send_secret(bare, reply)
        return True

    def cmd_mybots(self, bare):
        mine = self._my_bots(bare)
        if not mine:
            self.send_text(bare, "У вас пока нет ботов. Создать: /newbot")
            return
        lines = ["🤖 <b>Ваши боты</b> (%d)" % len(mine)]
        for n in mine:
            rec = self.bots[n]
            _tok = botsecrets.get_api_token(n)
            facts = ["токен " + (masked(_tok) if _tok else "скрыт"),
                     "создан " + str(rec.get("created", "?"))[:10]]
            # Publish state must be visible here: private is the default.
            _mod = str(rec.get("moderation_status") or "approved").lower()
            if _mod == "pending":
                facts.append("⏳ на модерации")
            elif _mod == "rejected":
                facts.append("⛔ отклонён модератором")
            elif rec.get("public"):
                facts.append("🌐 в каталоге")
            else:
                facts.append("🔒 скрыт из каталога")
            if rec.get("commands"):
                facts.append("команд: %d" % len(rec["commands"]))
            block = "\n<b>@%s</b>" % esc(n)
            if rec.get("description"):
                block += " — " + esc(str(rec["description"])[:60])
            block += "\n" + esc(" · ".join(facts))
            lines.append(block)
        lines.append("\n<code>/show</code> — показать токен · <code>/token</code> — выпустить новый · <code>/public &lt;имя&gt; on|off</code> — публикация в каталоге · <code>/help</code> — все команды")
        self.send_with_buttons(bare, "\n".join(lines), self.nav_buttons(bare))

    def cmd_show(self, bare, parts):
        name, rec = self._owned_bot(bare, parts, "Укажите бота: /show <имя>")
        if not name:
            return False
        token = botsecrets.get_api_token(name)
        if not token:
            self.send_text(bare, f"❌ У бота @{name} нет сохранённого токена. Перевыпустите: /token {name}")
            return False
        return bool(self.send_secret(bare, (
            f"🔑 <b>Bot API токен @{esc(name)}</b>\n"
            "Нажмите на токен, чтобы скопировать:\n"
            f"{code(token)}\n\n"
            f"API: {code('https://api.hydrachat.online/v1/bot')}\n"
            "Заголовок: <code>Authorization: Bearer &lt;токен&gt;</code>\n"
            "⚠️ Токен никому не передавайте."
        )))

    def cmd_public(self, bare, parts):
        name, rec = self._owned_bot(bare, parts, "Укажите бота: /public <имя> on|off")
        if not name:
            return
        val = (parts[2].lower() if len(parts) > 2 else "")
        if val not in ("on", "off", "1", "0", "true", "false"):
            self.send_text(bare, "Укажите on или off: /public " + name + " on|off")
            return
        pub = val in ("on", "1", "true")
        if pub:
            _mod = str((rec or {}).get("moderation_status") or "approved").lower()
            if _mod == "pending":
                self.send_text(bare, "⏳ Бот @" + name + " ещё на модерации — публикация в каталоге станет доступна после одобрения.")
                return True
            if _mod == "rejected":
                note = str((rec or {}).get("moderation_note") or "").strip()
                self.send_text(bare, "⛔ Бот @" + name + " отклонён модератором" + (": " + note if note else "") + ". Исправьте профиль и обратитесь к администрации.")
                return True
        def _apply(bots):
            fresh = bots.get(name)
            if not fresh:
                return "missing"
            if pub:
                # Перепроверяем статус под flock: пока шла команда, модератор
                # мог отклонить бота, и публиковать его уже нельзя.
                _fresh_mod = str(fresh.get("moderation_status") or "approved").lower()
                if _fresh_mod in ("pending", "rejected"):
                    return _fresh_mod
            fresh["public"] = pub
            bots[name] = fresh
            return "ok"
        _res = self._mutate_bots(_apply)
        if _res == "pending":
            self.send_text(bare, "⏳ Бот @" + name + " ещё на модерации — публикация в каталоге станет доступна после одобрения.")
            return True
        if _res == "rejected":
            _fresh = (self.bots.get(name) or {})
            _note = str(_fresh.get("moderation_note") or "").strip()
            self.send_text(bare, "⛔ Бот @" + name + " отклонён модератором" + (": " + _note if _note else "") + ". Публикация недоступна.")
            return True
        if _res != "ok":
            self.send_text(bare, "Бот @" + name + " не найден.")
            return True
        self.send_text(bare, ("🌐 Бот @" + name + " теперь в публичном каталоге.") if pub else ("🔒 Бот @" + name + " убран из публичного каталога. Он останется в вашем списке /mybots."))
        return True

    def cmd_settags(self, bare, parts):
        name, rec = self._owned_bot(bare, parts, "Укажите бота: /settags <имя> <теги через запятую>")
        if not name:
            return
        raw = " ".join(parts[2:]) if len(parts) > 2 else ""
        tags = []
        for t in re.split(r"[,\s]+", raw.lower()):
            t = t.strip().lstrip("#").rstrip(".,!?;:")
            # \w is unicode-aware for str patterns: Cyrillic tags promised
            # by the wizard prompt must actually save.
            if re.fullmatch(r"[\w-]{1,24}", t) and t not in tags:
                tags.append(t)
            if len(tags) >= 8:
                break
        def _apply(bots):
            fresh = bots.get(name)
            if fresh:
                fresh["tags"] = tags
                bots[name] = fresh
        self._mutate_bots(_apply)
        self.send_text(bare, ("🏷 Теги бота @" + name + ": " + ", ".join(tags)) if tags else ("🏷 Теги бота @" + name + " очищены."))
        return True

    def cmd_transfer(self, bare, parts):
        name, rec = self._owned_bot(bare, parts, "Укажите бота: /transfer <имя> @новый_владелец")
        if not name:
            return
        target = (parts[2] if len(parts) > 2 else "").strip().lower().lstrip("@")
        if not re.fullmatch(r"[a-z0-9_]{3,30}", target) or target.endswith("_bot"):
            self.send_text(bare, "❌ Новый владелец должен быть обычным аккаунтом (не ботом): /transfer " + name + " @username")
            return
        target_bare = target + "@" + DOMAIN
        if target_bare == bare:
            self.send_text(bare, "ℹ️ Бот уже принадлежит вам.")
            return
        if target not in registered_users():
            self.send_text(bare, "❌ Аккаунт @" + target + " не найден на сервере.")
            return
        def _apply(bots):
            fresh = bots.get(name)
            if fresh:
                fresh["owner"] = target_bare
                bots[name] = fresh
        self._mutate_bots(_apply)
        log("bot transfer", name, bare, "->", target_bare)
        self.send_text(bare, "✅ Бот @" + name + " передан аккаунту @" + target + ". Токен при этом не меняется — передайте его новому владельцу лично или через TokenBot.")
        try:
            self.send_text(target_bare, "🤖 Вам передали бота @" + name + ". Он появится в вашем /mybots; токен можно посмотреть там же: /show " + name + ".")
        except Exception:
            pass
        return True

    def _owned_bot(self, bare, parts, usage):
        if len(parts) < 2:
            self.send_text(bare, usage)
            return None, None
        name = parts[1].strip().lower().lstrip("@")
        rec = self.bots.get(name)
        if not rec or rec.get("owner") != bare:
            self.send_text(bare, "❌ Бот с таким именем не найден среди ваших.")
            return None, None
        return name, rec

    def cmd_token(self, bare, parts):
        name, rec = self._owned_bot(bare, parts, "Укажите бота: /token <имя>")
        if not name:
            return
        if self.shared_key(bare) is None:
            self.notice_plain(bare, "🔒 Токен отправляю только в защищённом чате. Напишите мне любое сообщение из приложения Hydra (ключ подхватится автоматически), затем повторите /token.")
            return
        xmpp_password = secrets.token_urlsafe(32)
        api_token = botsecrets.generate_api_token(name)
        _rc, out = ejabberdctl("change_password", name, DOMAIN, xmpp_password)
        _rc2, out2 = ejabberdctl("check_password", name, DOMAIN, xmpp_password)
        # ejabberdctl check_password prints nothing on success (rc=0),
        # "Error: false" with rc=1 on mismatch — verify by returncode.
        if _rc2 != 0:
            self.send_text(bare, "❌ Не удалось сменить токен: " + ((out2 or out)[:200] or "ejabberdctl error"))
            return
        botsecrets.set_bot_secret(name, xmpp_password=xmpp_password,
                                  api_token=api_token)
        def _apply(bots):
            fresh = bots.get(name) or rec
            fresh["api_token_sha256"] = botsecrets.token_sha256(api_token)
            fresh["token_sha256"] = botsecrets.token_sha256(api_token)
            fresh["xmpp_pass_sha256"] = botsecrets.token_sha256(xmpp_password)
            fresh.pop("token", None)
            bots[name] = fresh
        self._mutate_bots(_apply)
        self.send_secret(bare, (
            f"🔄 <b>Новый Bot API токен для @{esc(name)}</b>\n"
            "Нажмите на токен, чтобы скопировать:\n"
            f"{code(api_token)}\n\n"
            "Старый токен больше не работает. Шлюз Bot API переподключится автоматически."
        ))
        return True

    def cmd_set_field(self, bare, parts, field, limit):
        label = "Описание" if field == "description" else "«О себе»"
        command = "/setdescription" if field == "description" else "/setabouttext"
        name, rec = self._owned_bot(bare, parts, f"Укажите бота: {command} <имя> <текст>")
        if not name:
            return
        text = " ".join(parts[2:]).strip()
        if not text:
            self.send_text(bare, f"Укажите текст: {command} {name} <текст> (до {limit} символов)")
            return
        if len(text) > limit:
            self.send_text(bare, f"❌ {label} слишком длинное: {len(text)} символов, максимум {limit}.")
            return
        def _apply_field(bots):
            fresh = bots.get(name)
            if fresh is not None:
                fresh[field] = text
                bots[name] = fresh
        self._mutate_bots(_apply_field)
        self.send_text(bare, f"✅ {label} бота @{name} сохранено.")
        return True

    def cmd_setcommands(self, bare, text):
        lines = [ln.strip() for ln in text.strip().splitlines() if ln.strip()]
        first = lines[0].split() if lines else []
        if len(first) < 2:
            self.send_text(bare, "Укажите бота: /setcommands <имя> и дальше команды с новой строки вида «/команда описание».")
            return
        name = first[1].strip().lower().lstrip("@")
        rec = self.bots.get(name)
        if not rec or rec.get("owner") != bare:
            self.send_text(bare, "❌ Бот с таким именем не найден среди ваших.")
            return
        commands = []
        for ln in lines[1:]:
            tokens = ln.lstrip("/").split(None, 1)
            cmd = tokens[0].strip().lower() if tokens else ""
            desc = tokens[1].strip() if len(tokens) > 1 else ""
            if not re.fullmatch(r"[a-z0-9_]{1,32}", cmd):
                self.send_text(bare, f"❌ Неверная команда «{cmd[:32]}»: только латиница/цифры/_, до 32 символов.")
                return
            if len(desc) > 256:
                self.send_text(bare, f"❌ Описание команды /{cmd} длиннее 256 символов.")
                return
            commands.append({"command": cmd, "description": desc})
            if len(commands) > 100:
                self.send_text(bare, "❌ Максимум 100 команд.")
                return
        def _apply_cmds(bots):
            fresh = bots.get(name)
            if fresh is not None:
                fresh["commands"] = commands
                bots[name] = fresh
        self._mutate_bots(_apply_cmds)
        if commands:
            self.send_text(bare, f"✅ Команды бота @{name} сохранены: {len(commands)} шт. Посмотреть можно через Bot API getMyCommands.")
        else:
            self.send_text(bare, f"✅ Список команд бота @{name} очищен.")
        return True

    def cmd_report(self, bare, text):
        # HGREPORT1:{json} — in-app complaint. Stored for the admin panel queue.
        try:
            payload = json.loads(text[len("HGREPORT1:"):].strip())
        except Exception:
            return
        if not isinstance(payload, dict):
            return
        target = str(payload.get("targetJid") or "").strip().lower()
        room = str(payload.get("roomJid") or "").strip().lower()
        if not target or target == bare:
            return
        reason = str(payload.get("reason") or "other").strip().lower()
        allowed = {"spam", "abuse", "violence", "adult", "fraud", "other"}
        if reason not in allowed:
            reason = "other"
        preview = str(payload.get("preview") or "").replace("\n", " ").strip()[:200]
        comment = str(payload.get("comment") or "").strip()[:500]
        message_id = str(payload.get("messageId") or "").strip()[:128]
        now = time.time()
        times = [t for t in self._report_times.get(bare, []) if now - t < 3600]
        if len(times) >= 20:
            self.send_text(bare, "⛔ Слишком много жалоб за последний час.")
            return
        for r in self.reports:
            if (r.get("status") == "new" and r.get("reporter") == bare
                    and r.get("targetJid") == target and r.get("messageId") == message_id
                    and message_id):
                self.send_text(bare, "ℹ️ Эта жалоба уже принята и ждёт рассмотрения.")
                return
        times.append(now)
        self._report_times[bare] = times
        report = {
            "id": "%d-%s" % (int(now * 1000), secrets.token_hex(3)),
            "ts": datetime.now(timezone.utc).isoformat(),
            "reporter": bare,
            "targetJid": target,
            "roomJid": room,
            "messageId": message_id,
            "reason": reason,
            "comment": comment,
            "preview": preview,
            "status": "new",
        }
        self.reports.append(report)
        try:
            save_json(REPORTS_FILE, self.reports[-1000:])
        except Exception as e:
            log("reports save failed:", repr(e))
            return
        log("report accepted", report["id"], "target=", target, "reason=", reason)
        self.send_text(bare, "✅ Жалоба принята. Модераторы рассмотрят её в панели.")
        self._notify_report(report)

    def _room_managers(self, room_jid):
        """Owner/admin bare JIDs of a MUC room via ejabberdctl affiliations."""
        try:
            name, _, service = (room_jid or "").partition("@")
            if not name or not service:
                return []
            _rc, out = ejabberdctl("get_room_affiliations", name, service)
            managers = []
            for line in (out or "").splitlines():
                parts = line.split("\t")
                if len(parts) >= 2 and parts[1].strip().lower() in ("owner", "admin"):
                    jid = parts[0].strip().lower()
                    if jid and jid not in managers:
                        managers.append(jid)
            return managers
        except Exception as e:
            log("report: room managers lookup failed:", repr(e))
            return []

    def _notify_report(self, report):
        """DM the complaint to the server owners and the room's owner/admins.

        The report used to land only in the admin-panel queue file: nobody
        actually learned about it, so channel owners waited for a bot DM
        that never came. Notify OWNERS (deployment admins) plus the target
        room's managers; the reporter is excluded.
        """
        try:
            targets = set(OWNERS)
            room = report.get("roomJid") or ""
            if room:
                targets.update(self._room_managers(room))
            targets.discard(report.get("reporter") or "")
            targets.discard(OWN_JID)
            if not targets:
                return
            labels = {"spam": "Спам", "abuse": "Оскорбления",
                      "violence": "Угрозы или насилие", "adult": "Контент 18+",
                      "fraud": "Мошенничество", "other": "Другая причина"}
            reason = labels.get(report.get("reason") or "other", "Другая причина")
            if room:
                lines = ["🚨 Новая жалоба на канал " + room]
            else:
                lines = ["🚨 Новая жалоба на пользователя " + (report.get("targetJid") or "?")]
            lines.append("Причина: " + reason)
            if report.get("preview"):
                lines.append("Текст сообщения: «" + report["preview"] + "»")
            if report.get("comment"):
                lines.append("Комментарий заявителя: " + report["comment"])
            lines.append("Заявитель: " + (report.get("reporter") or "?"))
            text = "\n".join(lines)
            for bare in sorted(targets):
                try:
                    self.send_text(bare, text)
                    log("report notified", bare, "report=", report.get("id"))
                except Exception as e:
                    log("report notify failed:", bare, repr(e))
        except Exception as e:
            log("report notify failed:", repr(e))

    def cmd_review(self, bare, text):
        # HGREVIEW1:<bot>:<text> — user comment for a bot. Stored server-side;
        # one review per user per bot (latest wins). Moderation of content is
        # done in the admin panel later; here we only enforce length.
        try:
            rest = text[len("HGREVIEW1:"):].strip()
            name, review_text = rest.split(":", 1)
            name = name.strip().lower().lstrip("@")
            review_text = review_text.strip()
        except Exception:
            return
        if not name or not review_text:
            return
        known = set(self.bots.keys()) | {"botfather", "botfather_bot"}
        if name not in known:
            return
        if bare == "%s@%s" % (name, DOMAIN):
            return
        rec = self.bots.get(name) or {}
        if (rec.get("owner") or "") == bare:
            return
        if len(review_text) > 500:
            review_text = review_text[:500]
        per_bot = self.reviews.get(name)
        if not isinstance(per_bot, dict):
            per_bot = {}
        per_user = per_bot.get("reviews")
        if not isinstance(per_user, dict):
            per_user = {}
        per_user[bare] = review_text
        per_bot["reviews"] = per_user
        per_bot["updated"] = time.time()
        self.reviews[name] = per_bot
        try:
            save_json(REVIEWS_FILE, self.reviews)
        except Exception as e:
            log("reviews save failed:", repr(e))
            return
        log("review accepted", name, "by", bare)

    def cmd_rate(self, bare, text):
        # HGRATE1:<bot>:<1..5> — one rating per user, from any account (not only owners).
        try:
            rest = text[len("HGRATE1:"):].strip()
            name, score_s = rest.rsplit(":", 1)
            name = name.strip().lower().lstrip("@")
            score = int(score_s.strip())
        except Exception:
            return
        known = set(self.bots.keys()) | {"botfather", "botfather_bot"}
        if name not in known or not (1 <= score <= 5) or bare == f"{name}@{DOMAIN}":
            return
        # Owners must not rate their own bots (inflated stars); the catalog
        # generator also excludes owner votes defensively.
        rec = self.bots.get(name) or {}
        if (rec.get("owner") or "") == bare:
            self.send_text(bare, "❌ Владелец не может оценивать своего бота.")
            return
        per_user = self.ratings.get(name)
        if not isinstance(per_user, dict):
            per_user = {}
        per_user[bare] = score
        self.ratings[name] = per_user
        try:
            save_json(RATINGS_FILE, self.ratings)
        except Exception as e:
            log("ratings save failed:", repr(e))
            return
        self.send_text(bare, f"⭐ Спасибо! Оценка бота {name} принята: {score}/5.")

    def cmd_setname(self, bare, parts):
        name, rec = self._owned_bot(bare, parts, "Укажите бота: /setname <имя> <название>")
        if not name:
            return
        title = " ".join(parts[2:]).strip().replace("\n", " ")
        if not title:
            self.send_text(bare, "Укажите название: /setname " + name + " <название>")
            return
        if len(title) > 64:
            self.send_text(bare, "❌ Название длиннее 64 символов.")
            return
        def _apply_name(bots):
            fresh = bots.get(name)
            if fresh is not None:
                fresh["display_name"] = title
                bots[name] = fresh
        self._mutate_bots(_apply_name)
        try:
            ejabberdctl("set_vcard", name, DOMAIN, "FN", title)
        except Exception as e:
            log("set_vcard FN failed:", repr(e))
        self.send_text(bare, f"✅ Название бота @{name} изменено на «{title}». @username не меняется.")
        return True

    def cmd_setphoto(self, bare, parts):
        name, rec = self._owned_bot(bare, parts, "Укажите бота: /setphoto <имя> <base64>")
        if not name:
            return
        if len(parts) < 3:
            self.send_text(bare, "❌ Нет данных фото.")
            return
        b64 = "".join(parts[2:]).strip()
        try:
            raw = base64.b64decode(b64, validate=True)
        except Exception:
            self.send_text(bare, "❌ Не получилось прочитать фото (base64).")
            return
        if not raw or len(raw) > 64 * 1024:
            self.send_text(bare, "❌ Фото пустое или больше 64 КБ.")
            return
        if raw.startswith(b"\xff\xd8"):
            mime = "image/jpeg"
        elif raw.startswith(b"\x89PNG\r\n\x1a\n"):
            mime = "image/png"
        else:
            self.send_text(bare, "❌ Поддерживаются только JPEG и PNG.")
            return
        rc1, out1 = ejabberdctl("set_vcard2", name, DOMAIN, "PHOTO", "TYPE", mime)
        rc2, out2 = ejabberdctl("set_vcard2", name, DOMAIN, "PHOTO", "BINVAL", b64)
        if rc1 != 0 or rc2 != 0:
            self.send_text(bare, "❌ Не удалось сохранить фото: " + ((out2 or out1)[:200] or "ejabberdctl error"))
            return
        self.send_text(bare, f"✅ Фото бота @{name} обновлено.")

    def cmd_revoke(self, bare, parts):
        if len(parts) < 2:
            self.send_text(bare, "Укажите бота: /revoke <имя>")
            return
        name = parts[1].strip().lower().lstrip("@")
        rec = self.bots.get(name)
        if not rec or rec.get("owner") != bare:
            self.send_text(bare, "❌ Бот с таким именем не найден среди ваших.")
            return
        _rc, out = ejabberdctl("unregister", name, DOMAIN)
        if name in registered_users():
            self.send_text(bare, "❌ Не удалось удалить бота: " + (out[:200] or "ejabberdctl error"))
            return
        self._mutate_bots(lambda bots: bots.pop(name, None))
        try:
            botsecrets.delete_bot_secret(name)
        except Exception:
            pass
        self.send_text(bare, f"🗑 Бот @{name} удалён, токен больше не работает.")
        return True


def main():
    try:
        moved = botsecrets.migrate_legacy_bots(BOTS_FILE)
        if moved:
            log("migrated legacy bot secrets:", moved)
    except Exception as e:
        log("migrate legacy bots failed:", repr(e))
    with open(CREDS_FILE, "r", encoding="utf-8") as f:
        password = f.read().strip().splitlines()[0].strip()
    current = {}
    def watchdog():
        down_since = None
        while True:
            time.sleep(15)
            bot = current.get("bot")
            if bot is None:
                continue
            now = time.time()
            if getattr(bot, "_connected", False):
                down_since = None
                continue
            if down_since is None:
                down_since = now
                continue
            if now - down_since >= 75:
                log("watchdog: BotFather still disconnected, forcing reconnect")
                try:
                    loop = current.get("loop")
                    if loop is not None and loop.is_running():
                        loop.call_soon_threadsafe(bot.disconnect)
                    else:
                        bot.disconnect()
                except Exception:
                    pass
            if now - down_since >= 150:
                # Last resort for a zombie slixmpp loop that did not wake up
                # on disconnect(): exit nonzero so systemd restarts us.
                log("watchdog: forcing process r" + "estart")
                os._exit(75)
    threading.Thread(target=watchdog, daemon=True, name="botfather-watchdog").start()

    async def run():
        loop = asyncio.get_running_loop()
        current["loop"] = loop
        while True:
            bot = BotFather(OWN_JID, password)
            current["bot"] = bot
            try:
                bot.connect(HOST_CONNECT, PORT)
                await bot.disconnected
            except Exception as e:
                log("connection loop error:", repr(e))
            current["bot"] = None
            bot._connected = False
            log("disconnected, reconnect in 5s")
            await asyncio.sleep(5)

    asyncio.run(run())


if __name__ == "__main__":
    main()
