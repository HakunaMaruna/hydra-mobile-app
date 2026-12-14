#!/usr/bin/env python3
"""Hydra BotFather: issues XMPP bot accounts/tokens over chat.

Speaks the app's custom ECDH protocol (see util/Crypto.java in the app):
  key announcement:  HGKEY1:<base64 SPKI DER P-256 pubkey>
  encrypted message: HGENC1:<base64 iv(12) || AES-256-GCM ct||tag>
  AES key = SHA-256(ECDH shared secret)
Plaintext messages are also accepted and displayed by the app.
"""
import base64
import fcntl
import hashlib
import json
import os
import re
import secrets
import ssl
import subprocess
import threading
import time
from datetime import datetime, timezone

import slixmpp
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

BASE_DIR = "/opt/botfather"
HOST_CONNECT = "127.0.0.1"          # ejabberd container is on host network
HOST_PUBLIC = "201.8.90.241"        # address external bots connect to
PORT = 5222
DOMAIN = "localhost"
OWN_JID = "botfather@localhost"
CREDS_FILE = os.path.join(BASE_DIR, "creds.txt")
KEYS_FILE = os.path.join(BASE_DIR, "keys.json")
BOTS_FILE = os.path.join(BASE_DIR, "bots.json")
BOTS_LOCK = BOTS_FILE + ".lock"
RATINGS_FILE = os.path.join(BASE_DIR, "ratings.json")
REPORTS_FILE = os.path.join(BASE_DIR, "reports.json")
OWNERS = set(x.strip() for x in os.environ.get("BOTFATHER_OWNERS", "alice@localhost").split(",") if x.strip())
RESERVED = {
    "admin", "alice", "bob", "botfather", "support", "system", "root", "xmpp",
    "server", "official", "help", "test", "null", "webmaster", "postmaster",
    "hydra", "haligali", "hali", "gali", "moderator", "mod", "owner", "api",
    "users", "user", "channels", "channel", "groups", "group", "chat", "chats",
    "search", "catalog", "settings", "profile", "news", "info", "about",
    "login", "register", "home", "welcome", "security", "abuse", "service",
    "staff", "team", "mail", "press", "office",
}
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

HELP_TEXT = """Я BotFather — выдаю токены ботам Hydra.

Команды:
 /newbot <имя> — создать бота и получить токен (лимит: 5 ботов, не более 3 за сутки)
 /mybots — мои боты
 /token <имя> — перевыпустить токен (старый перестанет работать)
 /setdescription <имя> <текст> — описание бота (до 512 символов)
 /setabouttext <имя> <текст> — короткое «о себе» (до 120 символов)
 /setcommands <имя> — команды бота: каждая с новой строки вида «/команда описание» (пустой список — без команд)
 /setname <имя> <название> — отображаемое имя бота в каталоге (@username не меняется)
 /setphoto <имя> <base64 JPEG/PNG> — фото бота (служебная команда из приложения)
 /public <имя> on|off — показывать бота в публичном каталоге
 /transfer <имя> @username — передать бота другому аккаунту
 /settags <имя> <теги через запятую> — теги для поиска в каталоге
 /revoke <имя> — удалить бота (токен перестанет работать)
 /deletebot <имя> — то же, что /revoke
 /help — эта справка

Адрес бота: @<имя> · профиль: https://hydrachat.online/b/<имя> · в приложении: hydra://b/<имя>.
Документация: https://hydrachat.online/docs/ru/bots.html#botfather
Шифрование с приложением: после создания бот может объявлять ключ сообщением HGKEY1:<base64 P-256 публичный ключ в DER>, дальше приложение само пришлёт свой ключ, и сообщения пойдут шифрованными HGENC1:<base64 iv+AES-GCM>. Обычные открытые сообщения тоже работают — приложение их покажет как есть."""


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
        self.reports = load_json(REPORTS_FILE, []) or []
        if not isinstance(self.reports, list):
            self.reports = []
        self._report_times = {}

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

    def shared_key(self, bare):
        pub = self.peer_pubkey(bare)
        if pub is None:
            return None
        secret = self.priv.exchange(ec.ECDH(), pub)
        return hashlib.sha256(secret).digest()

    def decrypt(self, bare, wire_b64):
        raw = base64.b64decode(wire_b64)
        key = self.shared_key(bare)
        return AESGCM(key).decrypt(raw[:12], raw[12:], None).decode("utf-8")

    def send_plain(self, bare, text):
        self.make_message(mto=bare, mbody=text, mtype="chat").send()

    def send_text(self, bare, text):
        if getattr(self, "_force_plain", False):
            self.send_plain(bare, text)
            return
        key = self.shared_key(bare)
        if key is None:
            self.send_plain(bare, text)
            return
        iv = os.urandom(12)
        ct = AESGCM(key).encrypt(iv, text.encode("utf-8"), None)
        self.send_plain(bare, "HGENC1:" + b64e(iv + ct))

    def send_secret(self, bare, text):
        """Send credentials ONLY encrypted; never fall back to plaintext."""
        key = self.shared_key(bare)
        if key is None:
            self.send_plain(bare, "🔒 Не отправлю токен открытым текстом. Откройте защищённый чат со мной в приложении Hydra (напишите любое сообщение), затем повторите команду.")
            return False
        iv = os.urandom(12)
        ct = AESGCM(key).encrypt(iv, text.encode("utf-8"), None)
        self.send_plain(bare, "HGENC1:" + b64e(iv + ct))
        return True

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
        try:
            self.disconnect()
        except Exception:
            pass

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
                    self.send_plain(bare, "Не удалось расшифровать сообщение (ключ изменился?). Отправьте его ещё раз.")
                    return

            self.handle_command(bare, text.strip())
        except Exception as e:
            log("message handler error:", repr(e))

    # --- commands ---------------------------------------------------------
    def handle_command(self, bare, text):
        log("cmd from", bare, ":", text[:120])
        if text.startswith("HGRATE1:"):
            self.cmd_rate(bare, text)
            return
        if text.startswith("HGREPORT1:"):
            self.cmd_report(bare, text)
            return
        if not text.startswith("/"):
            if text:
                self.send_text(bare, "Я BotFather. Напишите /help — там команды для создания ботов.")
            return
        parts = text.split()
        cmd = parts[0].lower()

        if cmd in ("/start", "/help"):
            # Clients resend unacked commands at every login; do not spam
            # the same HELP reply each reconnect (seen 2026-12-14).
            import time as _time
            now = _time.time()
            last = getattr(self, "_last_help", {}).get(bare, 0)
            if now - last < 600:
                return
            self._last_help = getattr(self, "_last_help", {})
            self._last_help[bare] = now
            self.send_text(bare, HELP_TEXT)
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
        elif cmd == "/mybots":
            self.cmd_mybots(bare)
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

    def cmd_newbot(self, bare, parts):
        if len(parts) < 2:
            self.send_text(bare, "Укажите имя бота: /newbot <имя> (латиница, строчные, 3-30 символов, можно цифры и _).")
            return
        name = parts[1].strip().lower().lstrip("@")
        if not NAME_RE.match(name):
            self.send_text(bare, "❌ Имя не подходит: имя бота обязательно должно заканчиваться на _bot (латиница с буквы, цифры и _, всего до 30 символов). Пример: /newbot echo_bot")
            return
        if name in RESERVED:
            self.send_text(bare, "❌ Это имя занято системой, выберите другое.")
            return
        if name in registered_users():
            if name in self.bots and self.bots[name].get("owner") == bare:
                self.send_text(bare, "ℹ️ Бот с таким именем уже существует и принадлежит вам. Используйте /token " + name + " чтобы получить новый токен, или /mybots для списка.")
            else:
                self.send_text(bare, "❌ Пользователь с таким именем уже существует на сервере.")
            return
        token = secrets.token_urlsafe(32)
        _rc, out = ejabberdctl("register", name, DOMAIN, token)
        if name not in registered_users():
            self.send_text(bare, "❌ Не удалось зарегистрировать бота: " + (out[:200] or "ejabberdctl error"))
            return
        new_rec = {
            "owner": bare,
            "created": datetime.now(timezone.utc).isoformat(),
            "token": token,
            "token_sha256": hashlib.sha256(token.encode()).hexdigest(),
            "webhook_url": None,
            "webhook_secret": None,
            "public": True,
            "tags": [],
        }
        self._mutate_bots(lambda bots: bots.__setitem__(name, new_rec))
        reply = (
            "✅ Бот создан!\n"
            f"Адрес бота: @{name} · профиль: https://hydrachat.online/b/{name} · в приложении: hydra://b/{name}\n"
            f"Токен (пароль): {token}\n"
            f"Сервер: {HOST_PUBLIC}:{PORT}\n"
            "\n⚠️ Токен показан один раз. Он записан в закрытый файл сервера (нужен Bot API-шлюзу) — никому не передавайте и сохраните у себя.\n"
            "Подключение: сервер выше, логин — адрес бота (@имя), пароль = токен.\n"
            "Шифрование с приложением Hydra: бот объявляет ключ сообщением HGKEY1:<base64 SPKI DER P-256>, "
            "получает ключ собеседника таким же сообщением, дальше AES-256-GCM (ключ = SHA-256 от ECDH), "
            "тело сообщения: HGENC1:<base64 iv12+шифротекст>. Открытый текст тоже работает."
            "\n\nВ приложении боты с именем, заканчивающимся на _bot (напр. echo_bot), помечаются тегом «Бот»."
        )
        self.send_secret(bare, reply)

    def cmd_mybots(self, bare):
        mine = sorted(n for n, rec in self.bots.items() if rec.get("owner") == bare)
        if not mine:
            self.send_text(bare, "У вас пока нет ботов. Создать: /newbot <имя>")
            return
        lines = ["Ваши боты:"]
        for n in mine:
            rec = self.bots[n]
            extra = ""
            if rec.get("description"):
                extra += " — " + str(rec["description"])[:60]
            if rec.get("commands"):
                extra += f" ({len(rec['commands'])} команд)"
            lines.append(f"• @{n} (создан {rec.get('created', '?')[:10]}){extra}")
        self.send_text(bare, "\n".join(lines))

    def cmd_public(self, bare, parts):
        name, rec = self._owned_bot(bare, parts, "Укажите бота: /public <имя> on|off")
        if not name:
            return
        val = (parts[2].lower() if len(parts) > 2 else "")
        if val not in ("on", "off", "1", "0", "true", "false"):
            self.send_text(bare, "Укажите on или off: /public " + name + " on|off")
            return
        pub = val in ("on", "1", "true")
        def _apply(bots):
            fresh = bots.get(name)
            if fresh:
                fresh["public"] = pub
                bots[name] = fresh
        self._mutate_bots(_apply)
        self.send_text(bare, ("🌐 Бот @" + name + " теперь в публичном каталоге.") if pub else ("🔒 Бот @" + name + " убран из публичного каталога. Он останется в вашем списке /mybots."))

    def cmd_settags(self, bare, parts):
        name, rec = self._owned_bot(bare, parts, "Укажите бота: /settags <имя> <теги через запятую>")
        if not name:
            return
        raw = " ".join(parts[2:]) if len(parts) > 2 else ""
        tags = []
        for t in re.split(r"[,\s]+", raw.lower()):
            t = t.strip().lstrip("#")
            if re.fullmatch(r"[a-z0-9_-]{1,24}", t) and t not in tags:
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
            self.send_text(target_bare, "🤖 Вам передали бота @" + name + ". Он появится в вашем /mybots; токен спросите у прежнего владельца в защищённом чате.")
        except Exception:
            pass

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
            self.send_plain(bare, "🔒 Токен отправляю только в защищённом чате. Напишите мне любое сообщение из приложения Hydra (ключ подхватится автоматически), затем повторите /token.")
            return
        token = secrets.token_urlsafe(32)
        _rc, out = ejabberdctl("change_password", name, DOMAIN, token)
        _rc2, out2 = ejabberdctl("check_password", name, DOMAIN, token)
        # ejabberdctl check_password prints nothing on success (rc=0),
        # "Error: false" with rc=1 on mismatch — verify by returncode.
        if _rc2 != 0:
            self.send_text(bare, "❌ Не удалось сменить токен: " + ((out2 or out)[:200] or "ejabberdctl error"))
            return
        def _apply(bots):
            fresh = bots.get(name) or rec
            fresh["token"] = token
            fresh["token_sha256"] = hashlib.sha256(token.encode()).hexdigest()
            bots[name] = fresh
        self._mutate_bots(_apply)
        self.send_secret(bare, (
            f"🔑 Токен бота @{name} перевыпущен.\n"
            f"Новый токен: {token}\n"
            "Старый токен больше не работает. Bot API-шлюз подхватит новый автоматически при следующем запросе."
        ))

    def cmd_set_field(self, bare, parts, field, limit):
        label = "Описание" if field == "description" else "«О себе»"
        name, rec = self._owned_bot(bare, parts, f"Укажите бота: /set{field} <имя> <текст>")
        if not name:
            return
        text = " ".join(parts[2:]).strip()
        if not text:
            self.send_text(bare, f"Укажите текст: /set{field} {name} <текст> (до {limit} символов)")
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

    def cmd_rate(self, bare, text):
        # HGRATE1:<bot>:<1..5> — one rating per user, from any account (not only owners).
        try:
            rest = text[len("HGRATE1:"):].strip()
            name, score_s = rest.rsplit(":", 1)
            name = name.strip().lower().lstrip("@")
            score = int(score_s.strip())
        except Exception:
            return
        known = set(self.bots.keys()) | {"botfather", "hydra_updates_bot"}
        if name not in known or not (1 <= score <= 5) or bare == f"{name}@{DOMAIN}":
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
        self.send_text(bare, f"🗑 Бот @{name} удалён, токен больше не работает.")


def main():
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
                    bot.disconnect()
                except Exception:
                    pass
            if now - down_since >= 150:
                # Last resort for a zombie slixmpp loop that did not wake up
                # on disconnect(): exit nonzero so systemd restarts us.
                log("watchdog: forcing process restart")
                os._exit(75)
    threading.Thread(target=watchdog, daemon=True, name="botfather-watchdog").start()
    while True:
        bot = BotFather(OWN_JID, password)
        current["bot"] = bot
        try:
            bot.connect((HOST_CONNECT, PORT))
            bot.process(forever=True)
        except Exception as e:
            log("connection loop error:", repr(e))
        bot._connected = False
        log("disconnected, reconnect in 5s")
        time.sleep(5)


if __name__ == "__main__":
    main()
