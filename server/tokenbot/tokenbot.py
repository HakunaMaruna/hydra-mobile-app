#!/usr/bin/env python3
"""Hydra tokenbot: per-owner bot token management over XMPP.

Reuses BotFather's store/mechanism exactly (see /opt/botfather/botfather.py):
  * bots registry: /opt/botfather/bots.json  name -> {owner, created, token,
    token_sha256, webhook_url, webhook_secret, ...}   (BotAPI gateway reads
    the same file and validates tokens by sha256(token) == token_sha256)
  * reissue = ejabberdctl change_password <name> localhost <newtoken>,
    verified with ejabberdctl check_password, then token/token_sha256 updated
  * revoke  = ejabberdctl unregister (same as BotFather /revoke: deletes bot)

Every command re-reads bots.json from disk under an advisory flock just
before acting, and writes atomically (unique tmp + os.replace, mode 600),
so we never clobber BotFather's concurrent updates with a stale cache.
BotFather itself does not take the lock, so a simultaneous BotFather
command could still race us; in practice only one admin drives both.

Auth: own account password from /opt/tokenbot/bot.env (chmod 600),
plain login to 127.0.0.1:5222 domain localhost (ejabberd has no STARTTLS
on c2s; SCRAM channel-binding fails, so unencrypted_plain is allowed --
same as BotFather, connection is loopback on this host).

Crypto: like BotFather, understands HGKEY1:/HGENC1: (ECDH P-256 +
AES-256-GCM, key = SHA-256(shared secret)); plaintext also works.
"""
import base64
import hmac
import fcntl
import hashlib
import html as _html
import json
import secrets
import os
import ssl
import subprocess
import threading
import time
from datetime import datetime, timezone

import slixmpp


_HKDF_SALT = b"Hydra/ECDH-HKDF/v1"
_HKDF_INFO = b"Hydra/ECDH/fallback"


def _hkdf_sha256(ikm: bytes, salt: bytes = _HKDF_SALT, info: bytes = _HKDF_INFO, length: int = 32) -> bytes:
    prk = hmac.new(salt, ikm, hashlib.sha256).digest()
    okm = b""
    t = b""
    counter = 1
    while len(okm) < length:
        t = hmac.new(prk, t + info + bytes([counter]), hashlib.sha256).digest()
        okm += t
        counter += 1
    return okm[:length]
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

BASE_DIR = "/opt/tokenbot"
ENV_FILE = os.path.join(BASE_DIR, "bot.env")
KEYS_FILE = os.path.join(BASE_DIR, "keys.json")
BOTS_FILE = "/opt/botfather/bots.json"          # shared with BotFather/BotAPI
BOTS_LOCK = BOTS_FILE + ".lock"
DOMAIN = "localhost"
HOST_CONNECT = "127.0.0.1"
PORT = 5222


def log(*args):
    print("[tokenbot]", *args, flush=True)


def load_env(path):
    env = {}
    try:
        with open(path, "r", encoding="utf-8") as f:
            for line in f:
                line = line.strip()
                if not line or line.startswith("#") or "=" not in line:
                    continue
                k, v = line.split("=", 1)
                env[k.strip()] = v.strip().strip('"').strip("'")
    except OSError as e:
        log("cannot read", path, e)
    return env


def load_json(path, default):
    try:
        with open(path, "r", encoding="utf-8") as f:
            return json.load(f)
    except Exception:
        return default


def save_json_atomic(path, data):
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


def b64e(raw: bytes) -> str:
    return base64.b64encode(raw).decode("ascii")


def normalize_botname(arg):
    name = (arg or "").strip().lower().lstrip("@")
    if "@" in name:
        name = name.split("@", 1)[0]
    return name.strip()


def at_name(jid):
    """Display form for a JID: @localpart (never the @localhost suffix)."""
    if not jid:
        return ""
    return "@" + str(jid).split("@")[0]


# Message formatting: the app renders chat text as HTML and copies the text of
# <code> on tap, so tokens go out in <code>. User data must pass through esc().
def esc(value):
    return _html.escape(str(value if value is not None else ""), quote=False)


def code(value):
    return "<code>%s</code>" % esc(value)


def html_markup(markup):
    return str(markup).replace("\r\n", "\n").replace("\n", "<br>")


def text_markup(text):
    return html_markup(esc(text))


def masked(token):
    token = token or ""
    return "•••" + token[-4:] if len(token) >= 4 else "•••(нет токена)"


HELP_TEXT = """Я tokenbot — управление токенами ваших ботов Hydra.

Команды:
 /start — мои боты (токены замаскированы)
 /show <имя> — показать полный токен моего бота
 /newtoken <имя> — перевыпустить токен (старый перестанет работать)
 /revoke <имя> — удалить бота и его токен (как BotFather /revoke)
 /help — эта справка

Доступ только к своим ботам: чужие боты не показываю и не меняю.
Полный токен (/show, /newtoken) виден только владельцу бота.
Адрес бота: @<имя> · профиль: https://hydrachat.online/<имя>_bot · в приложении: hydra://b/<имя>.
Документация: https://hydrachat.online/docs/ru/bots.html#tokenbot
Всё то же самое теперь есть прямо в BotFather: /newbot (бот спросит имя следующим сообщением), /mybots, /show, /token. TokenBot остаётся для совместимости."""


class TokenBot(slixmpp.ClientXMPP):
    def __init__(self, jid, password):
        super().__init__(jid, password,
                         plugin_config={'feature_mechanisms': {'unencrypted_plain': True}})
        self.ssl_context = ssl._create_unverified_context()
        self._connected = False
        self._current_bare = None
        self._current_plain = True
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
            save_json_atomic(KEYS_FILE, data)
        self.pub_b64 = b64e(self.priv.public_key().public_bytes(
            serialization.Encoding.DER,
            serialization.PublicFormat.SubjectPublicKeyInfo))
        self.peers = data.get("peers", {}) or {}
        self.own_jid = jid.split("/")[0].split("@")[0] + "@" + DOMAIN

    # --- crypto helpers (same protocol as BotFather) ---------------------
    def save_keys(self):
        save_json_atomic(KEYS_FILE, {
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
        return _hkdf_sha256(secret)

    def shared_key_legacy(self, bare):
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
        self.make_message(mto=bare, mbody=text, mtype="chat").send()

    def _deliver(self, bare, markup):
        # Encrypt only if this recipient has a key for us and (for the
        # current correspondent) they wrote encrypted.
        if bare == self._current_bare and self._current_plain:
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
        self._deliver(bare, html_markup(markup))

    def send_secret(self, bare, markup):
        """Credentials only encrypted; never plaintext fallback. `markup` is
        formatted text: escape user data with esc()."""
        key = self.shared_key(bare)
        if key is None:
            self.send_plain(bare, text_markup("🔒 Токен отправлю только в защищённом чате. Напишите мне любое сообщение из приложения Hydra (ключ подхватится автоматически), затем повторите команду."))
            return False
        iv = os.urandom(12)
        ct = AESGCM(key).encrypt(iv, html_markup(markup).encode("utf-8"), None)
        self.send_plain(bare, "HGENC1:" + b64e(iv + ct))
        return True

    def announce_key(self, bare):
        self.send_plain(bare, "HGKEY1:" + self.pub_b64)

    # --- bots.json access -------------------------------------------------
    def _load_bots_locked(self):
        bots = load_json(BOTS_FILE, {}) or {}
        return bots if isinstance(bots, dict) else {}

    def with_bots_lock(self, fn):
        """Run fn(bots_dict) -> (result, changed) under flock, re-reading
        bots.json from disk first; persist atomically if changed."""
        lockf = open(BOTS_LOCK, "a+")
        try:
            fcntl.flock(lockf, fcntl.LOCK_EX)
            bots = self._load_bots_locked()
            result, changed = fn(bots)
            if changed:
                save_json_atomic(BOTS_FILE, bots)
            return result
        finally:
            try:
                fcntl.flock(lockf, fcntl.LOCK_UN)
            finally:
                lockf.close()

    # --- xmpp events ------------------------------------------------------
    def on_session_start(self, event):
        self._connected = True
        self.send_presence()
        try:
            self.get_roster()
        except Exception as e:
            log("roster error:", e)
        log("connected as", self.own_jid)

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
            if bare == self.own_jid:
                return
            body = (msg["body"] or "").strip()
            if not body:
                return
            self._current_bare = bare
            self._current_plain = not body.startswith("HGENC1:")
            try:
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
                    self.announce_key(bare)
                    return
                if body in ("HGENC1:on", "HGENC1:off"):
                    return
                text = body
                if body.startswith("HGENC1:"):
                    if bare not in self.peers:
                        self.announce_key(bare)
                        log("no peer key yet for", bare)
                        return
                    try:
                        text = self.decrypt(bare, body[len("HGENC1:"):].strip())
                    except Exception as e:
                        log("decrypt failed from", bare, repr(e))
                        self.send_plain(bare, "Не удалось расшифровать сообщение (ключ изменился?). Отправьте его ещё раз.")
                        return
                self.handle_command(bare, text.strip())
            finally:
                self._current_bare = None
                self._current_plain = True
        except Exception as e:
            log("message handler error:", repr(e))

    # --- commands ---------------------------------------------------------
    def handle_command(self, bare, text):
        log("cmd from", bare, ":", text[:120])
        if not text.startswith("/"):
            if text:
                self.send_text(bare, "Я tokenbot. Напишите /start — ваши боты, /help — все команды.\nДокументация: https://hydrachat.online/docs/ru/bots.html#tokenbot")
            return
        parts = text.split()
        cmd = parts[0].lower()

        if cmd in ("/start", "/mybots", "/list", "/bots"):
            self.cmd_list(bare, help_hint=(cmd == "/start"))
        elif cmd == "/help":
            self.send_text(bare, HELP_TEXT)
        elif cmd == "/show":
            self.cmd_show(bare, parts)
        elif cmd in ("/newtoken", "/token"):
            self.cmd_newtoken(bare, parts)
        elif cmd in ("/revoke", "/deletebot"):
            self.cmd_revoke(bare, parts)
        else:
            self.send_text(bare, "Неизвестная команда. Напишите /help.")

    def cmd_list(self, bare, help_hint=False):
        def pick(bots):
            mine = sorted(n for n, rec in bots.items() if rec.get("owner") == bare)
            return (mine, bots), False
        mine, bots = self.with_bots_lock(pick)
        if not mine:
            self.send_text(bare, (
                "У вас пока нет ботов 🤖\n"
                "Создать бота можно у BotFather: напишите ему /newbot, и он спросит имя "
                "(например, echo_bot). Токены ботов BotFather тоже показывает: /mybots, /show."
            ))
            return
        lines = ["Ваши боты:"]
        for n in mine:
            rec = bots[n]
            extra = ""
            if rec.get("description"):
                extra += " — " + str(rec["description"])[:60]
            if rec.get("commands"):
                extra += f" ({len(rec['commands'])} команд)"
            lines.append(f"• @{n} — токен {masked(rec.get('token'))} "
                         f"(создан {str(rec.get('created', '?'))[:10]}){extra}")
        lines.append("\nПоказать полный токен: /show <имя>. Перевыпуск: /newtoken <имя>.")
        lines.append("Профили ботов: https://hydrachat.online/<имя>_bot · документация: https://hydrachat.online/docs/ru/bots.html#tokenbot")
        self.send_text(bare, "\n".join(lines))

    def _owned(self, bots, bare, parts, usage):
        """Return (name, rec) or (None, None); refusal already sent by caller via return reason."""
        if len(parts) < 2:
            return None, None, usage
        name = normalize_botname(parts[1])
        rec = bots.get(name)
        if not rec:
            return None, None, "❌ Бот с таким именем не найден среди ваших."
        if rec.get("owner") != bare:
            return None, None, "⛔ Это не ваш бот — показать/менять токены чужих ботов нельзя."
        return name, rec, None

    def cmd_show(self, bare, parts):
        def pick(bots):
            name, rec, err = self._owned(bots, bare, parts, "Укажите бота: /show <имя>")
            return (name, rec, err), False
        name, rec, err = self.with_bots_lock(pick)
        if err:
            self.send_text(bare, err)
            return
        token = rec.get("token") or ""
        if not token:
            self.send_text(bare, f"❌ У бота @{name} нет сохранённого токена (только хэш). Перевыпустите: /newtoken {name}")
            return
        self.send_secret(bare, (
            f"🔑 <b>Токен бота @{esc(name)}</b>\n"
            "Нажмите на токен, чтобы скопировать:\n"
            f"{code(token)}\n\n"
            f"Создан: {esc(str(rec.get('created', '?'))[:10])}\n"
            "⚠️ Токен — пароль бота. Никому его не передавайте."
        ))

    def cmd_newtoken(self, bare, parts):
        # Validate ownership first (cheap, no side effects).
        def pick(bots):
            name, rec, err = self._owned(bots, bare, parts, "Укажите бота: /newtoken <имя>")
            return (name, err), False
        name, err = self.with_bots_lock(pick)
        if err:
            self.send_text(bare, err)
            return
        if self.shared_key(bare) is None:
            self.send_plain(bare, text_markup("🔒 Новый токен отправлю только в защищённом чате. Напишите мне любое сообщение из приложения Hydra (ключ подхватится автоматически), затем повторите /newtoken."))
            return
        token = secrets_token()
        _rc, out = ejabberdctl("change_password", name, DOMAIN, token)
        _rc2, out2 = ejabberdctl("check_password", name, DOMAIN, token)
        if _rc2 != 0:
            log("newtoken verify failed for", name)
            self.send_text(bare, "❌ Не удалось сменить токен: " + ((out2 or out)[:200] or "ejabberdctl error"))
            return

        def apply(bots):
            rec = bots.get(name)
            if not rec or rec.get("owner") != bare:
                return False, False
            rec["token"] = token
            rec["token_sha256"] = hashlib.sha256(token.encode()).hexdigest()
            bots[name] = rec
            return True, True
        ok = self.with_bots_lock(apply)
        if not ok:
            log("newtoken: bot vanished/changed owner during reissue:", name)
            self.send_text(bare, "❌ Бот больше не найден среди ваших — токен не сохранён. Проверьте /start.")
            return
        self.send_secret(bare, (
            f"🔄 <b>Новый токен для @{esc(name)}</b>\n"
            "Нажмите на токен, чтобы скопировать:\n"
            f"{code(token)}\n\n"
            "Старый токен больше не работает. Шлюз Bot API подхватит новый автоматически."
        ))

    def cmd_revoke(self, bare, parts):
        def pick(bots):
            name, rec, err = self._owned(bots, bare, parts, "Укажите бота: /revoke <имя>")
            return (name, err), False
        name, err = self.with_bots_lock(pick)
        if err:
            self.send_text(bare, err)
            return
        _rc, out = ejabberdctl("unregister", name, DOMAIN)
        if name in registered_users():
            log("revoke: unregister did not take for", name)
            self.send_text(bare, "❌ Не удалось удалить бота: " + ((out[:200]) or "ejabberdctl error"))
            return

        def apply(bots):
            rec = bots.get(name)
            if not rec or rec.get("owner") != bare:
                return False, False
            bots.pop(name, None)
            return True, True
        self.with_bots_lock(apply)
        self.send_text(bare, f"🗑 Бот @{name} удалён, токен больше не работает.")


def secrets_token():
    import secrets
    return secrets.token_urlsafe(32)


def main():
    env = load_env(ENV_FILE)
    jid = env.get("XMPP_JID", "tokenbot@localhost")
    password = env.get("XMPP_PASSWORD", "")
    if not password:
        log("fatal: XMPP_PASSWORD missing in", ENV_FILE)
        raise SystemExit(2)
    global DOMAIN, HOST_CONNECT, PORT
    DOMAIN = env.get("XMPP_DOMAIN", DOMAIN) or DOMAIN
    HOST_CONNECT = env.get("XMPP_HOST", HOST_CONNECT) or HOST_CONNECT
    try:
        PORT = int(env.get("XMPP_PORT", PORT))
    except ValueError:
        pass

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
                log("watchdog: still disconnected, forcing reconnect")
                try:
                    bot.disconnect()
                except Exception:
                    pass
            if now - down_since >= 150:
                log("watchdog: forcing process restart")
                os._exit(75)
    threading.Thread(target=watchdog, daemon=True, name="tokenbot-watchdog").start()
    while True:
        bot = TokenBot(jid, password)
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
