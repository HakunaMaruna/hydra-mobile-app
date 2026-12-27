#!/usr/bin/env python3
"""Hydra supportbot: user -> ticket -> admins -> user relay over XMPP.

State: /opt/supportbot/state.json
  {"next_id": 1001,
   "tickets": {"1000": {"id": 1000, "owner": "alice@localhost",
                        "status": "open"|"closed",
                        "created": iso, "updated": iso,
                        "messages": [{"from":..., "text":..., "ts":..., "attachment":bool}]}}}
Ticket ids start at 1000 and increment.

Behaviour:
  * "/start" or "/help" (user or admin) -> welcome help only; no ticket
    is created. Unknown slash commands also only show guidance.
  * first real user message (text, photo or document) -> create/find their
    open ticket, reply "Тикет #N принят...", forward DM to each admin:
        Тикет #N от @<bare_jid>\n<text>      ("[вложение]" if body-less media)
  * admin DM to this bot "<ticketId>: <reply text>" -> relay to ticket owner:
        Поддержка (тикет #N): <text>
  * user "/close" closes their open ticket; admin "<id> close" closes by id.
  * body-less media (no body but an attachment-ish child element) is noted
    as "[вложение]" in the forward; truly empty/chatstate messages ignored.

Admins: $SUPPORT_ADMINS (comma-separated bare JIDs,
default alice@localhost,admin@localhost).
Auth: own account password from /opt/supportbot/bot.env (chmod 600),
plain login to 127.0.0.1:5222 domain localhost (same as BotFather).
Crypto: HGKEY1:/HGENC1: like BotFather; plaintext also works.
"""
import base64
import hmac
import hashlib
import json
import os
import re
import ssl
import threading
import time
from datetime import datetime, timedelta, timezone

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

BASE_DIR = "/opt/supportbot"
ENV_FILE = os.path.join(BASE_DIR, "bot.env")
KEYS_FILE = os.path.join(BASE_DIR, "keys.json")
STATE_FILE = os.path.join(BASE_DIR, "state.json")


def _ticket_retention_days():
    # Retention (audit #17): tickets hold full message texts in plaintext
    # on the server. Closed tickets untouched for this long are dropped;
    # open tickets are never auto-deleted. 0 disables pruning.
    try:
        return max(0, int(os.environ.get("SUPPORT_TICKET_RETENTION_DAYS", "90")))
    except Exception:
        return 90
DOMAIN = "localhost"
HOST_CONNECT = "127.0.0.1"
PORT = 5222
ADMINS = set(x.strip().lower() for x in
             os.environ.get("SUPPORT_ADMINS", "alice@localhost,admin@localhost").split(",")
             if x.strip())
FIRST_TICKET_ID = 1000

USER_WELCOME = ("Здравствуйте! Это поддержка Hydra.\n\n"
                "Чтобы отправить сообщение поддержке, просто напишите текст "
                "или прикрепите фото либо документ — мы создадим обращение "
                "(тикет) и ответим здесь же.\n\n"
                "Команды:\n"
                "/close — закрыть текущее обращение\n"
                "/help — показать эту справку")
# No angle-bracket placeholders: the app renders bot text as markup and
# silently eats "<...>" spans, which is how this hint lost its ticket id.
ADMIN_USAGE = ("Чтобы ответить пользователю, отправьте сюда: "
               "номер_тикета: текст ответа.\n"
               "Закрыть тикет: номер_тикета close")

ADMIN_REPLY_RE = re.compile(r"^\s*(\d+)\s*:\s*(.+?)\s*$", re.S)
ADMIN_CLOSE_RE = re.compile(r"^\s*(\d+)\s*:?\s*close\s*$", re.I)

# stanza children that do NOT count as an attachment (chat states, delays…)
BENIGN_LOCALS = {
    "body", "thread", "active", "paused", "composing", "inactive", "gone",
    "delay", "received", "displayed", "origin-id", "stanza-id", "id",
    "fallback", "markable", "request", "want-receipt", "store",
    "no-store", "no-copy", "replace", "correct", "apply-to",
}


def at_name(jid):
    """Display form for a JID: @localpart (never the @localhost suffix)."""
    if not jid:
        return ""
    return "@" + jid.split("@")[0]


def log(*args):
    print("[supportbot]", *args, flush=True)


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
    tmp = "%s.tmp.%d" % (path, os.getpid())
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(data, f, ensure_ascii=False, indent=1)
    os.chmod(tmp, 0o600)
    os.replace(tmp, path)


def b64e(raw: bytes) -> str:
    return base64.b64encode(raw).decode("ascii")


def now_iso():
    return datetime.now(timezone.utc).isoformat()


def has_attachment(msg):
    """Body-less media detection: any non-benign child element (oob/file/
    media/reference/…) or url-ish attribute in the stanza."""
    try:
        root = msg.xml
    except Exception:
        return False
    for el in root.iter():
        tag = el.tag if isinstance(el.tag, str) else ""
        local = tag.split("}", 1)[-1].lower() if tag else ""
        if not local or local == "message":
            continue
        if local in BENIGN_LOCALS:
            continue
        return True
    xml_str = ""
    try:
        import xml.etree.ElementTree as _ET
        xml_str = _ET.tostring(root, encoding="unicode") if root is not None else ""
    except Exception:
        pass
    if xml_str and ("jabber:x:oob" in xml_str or "<oob" in xml_str
                    or "urn:xmpp:reference" in xml_str or "<media" in xml_str
                    or "<file" in xml_str):
        return True
    return False


class TicketStore:
    def __init__(self, path):
        self.path = path
        self.lock = threading.Lock()
        self.state = self._load()
        try:
            if self._prune_closed_locked():
                self.save_locked()
        except Exception:
            pass

    def _prune_closed_locked(self):
        days = _ticket_retention_days()
        if days <= 0:
            return 0
        cutoff = datetime.now(timezone.utc) - timedelta(days=days)
        tickets = self.state.get("tickets") or {}
        stale = []
        for tid, t in tickets.items():
            if t.get("status") != "closed":
                continue
            try:
                upd = datetime.fromisoformat(str(t.get("updated") or ""))
            except Exception:
                continue
            if upd.tzinfo is None:
                upd = upd.replace(tzinfo=timezone.utc)
            if upd < cutoff:
                stale.append(tid)
        for tid in stale:
            del tickets[tid]
        return len(stale)

    def _load(self):
        data = load_json(self.path, {}) or {}
        if not isinstance(data, dict):
            data = {}
        tickets = data.get("tickets") if isinstance(data.get("tickets"), dict) else {}
        nxt = data.get("next_id")
        if not isinstance(nxt, int) or nxt < FIRST_TICKET_ID:
            try:
                nxt = max((int(k) for k in tickets.keys()), default=FIRST_TICKET_ID - 1) + 1
            except Exception:
                nxt = FIRST_TICKET_ID
            nxt = max(nxt, FIRST_TICKET_ID)
        return {"next_id": nxt, "tickets": tickets}

    def reload_locked(self):
        self.state = self._load()

    def save_locked(self):
        self._prune_closed_locked()
        save_json_atomic(self.path, self.state)

    def get_or_create_open(self, owner, text, attachment):
        """Returns (ticket_copy, is_new). Appends the user message."""
        with self.lock:
            self.reload_locked()
            tickets = self.state["tickets"]
            open_ticket = None
            for t in tickets.values():
                if t.get("owner") == owner and t.get("status") == "open":
                    open_ticket = t
                    break
            is_new = open_ticket is None
            if is_new:
                tid = int(self.state["next_id"])
                self.state["next_id"] = tid + 1
                open_ticket = {
                    "id": tid,
                    "owner": owner,
                    "status": "open",
                    "created": now_iso(),
                    "updated": now_iso(),
                    "messages": [],
                }
                tickets[str(tid)] = open_ticket
            open_ticket.setdefault("messages", []).append({
                "from": owner,
                "text": text,
                "ts": now_iso(),
                "attachment": bool(attachment),
            })
            open_ticket["updated"] = now_iso()
            self.save_locked()
            return dict(open_ticket), is_new

    def close_open_for_owner(self, owner):
        with self.lock:
            self.reload_locked()
            for t in self.state["tickets"].values():
                if t.get("owner") == owner and t.get("status") == "open":
                    t["status"] = "closed"
                    t["updated"] = now_iso()
                    self.save_locked()
                    return dict(t)
            return None

    def get(self, tid):
        with self.lock:
            self.reload_locked()
            t = self.state["tickets"].get(str(int(tid)))
            return dict(t) if t else None

    def close_by_id(self, tid):
        """Returns (ticket_copy_or_None, error_or_None)."""
        with self.lock:
            self.reload_locked()
            t = self.state["tickets"].get(str(int(tid)))
            if not t:
                return None, "not_found"
            if t.get("status") != "open":
                return dict(t), "already_closed"
            t["status"] = "closed"
            t["updated"] = now_iso()
            self.save_locked()
            return dict(t), None

    def append_admin_message(self, tid, admin, text):
        with self.lock:
            self.reload_locked()
            t = self.state["tickets"].get(str(int(tid)))
            if not t:
                return None
            t.setdefault("messages", []).append({
                "from": admin, "text": text, "ts": now_iso(), "attachment": False,
            })
            t["updated"] = now_iso()
            self.save_locked()
            return dict(t)


class SupportBot(slixmpp.ClientXMPP):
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
        self.store = TicketStore(STATE_FILE)
        if not os.path.exists(STATE_FILE):
            with self.store.lock:
                self.store.save_locked()
        log("admins:", ",".join(sorted(ADMINS)))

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

    def send_text(self, bare, text):
        if bare == self._current_bare and self._current_plain:
            self.send_plain(bare, text)
            return
        key = self.shared_key(bare)
        if key is None:
            self.send_plain(bare, text)
            return
        iv = os.urandom(12)
        ct = AESGCM(key).encrypt(iv, text.encode("utf-8"), None)
        self.send_plain(bare, "HGENC1:" + b64e(iv + ct))

    def announce_key(self, bare):
        self.send_plain(bare, "HGKEY1:" + self.pub_b64)

    def notify_admins(self, text, exclude=None):
        for adm in sorted(ADMINS):
            if adm == exclude or adm == self.own_jid:
                continue
            try:
                self.send_text(adm, text)
                log("forwarded to admin", adm)
            except Exception as e:
                log("forward to admin failed:", adm, repr(e))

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
            attachment = False
            if not body:
                attachment = has_attachment(msg)
                if not attachment:
                    # chatstate / truly empty: ignore. NOTE: this ejabberd
                    # drops body-less <message> stanzas before delivery
                    # (verified live), so the [вложение] path below is
                    # defensive; media arriving with any body forwards as text.
                    log("ignored empty message from", bare)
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
                text = text.strip()
                if bare.lower() in ADMINS:
                    self.handle_admin(bare, text, attachment)
                else:
                    self.handle_user(bare, text, attachment)
            finally:
                self._current_bare = None
                self._current_plain = True
        except Exception as e:
            log("message handler error:", repr(e))

    # --- admin flow -------------------------------------------------------
    def handle_admin(self, bare, text, attachment):
        log("admin msg from", bare, ":", (text[:120] if text else "[attachment]"))
        usage = ADMIN_USAGE
        first_word = (text or "").strip().split(None, 1)[0].lower() if text else ""
        if first_word in ("/start", "/help") or first_word.startswith("/start@"):
            # Admins also press /start as users (e.g. the app's start button
            # after clearing the chat). Greet them as users first, then add
            # the operator hint — instead of dumping bare usage on /start.
            self.send_text(bare, USER_WELCOME + "\n\n" + ADMIN_USAGE)
            return
        if attachment and not text:
            self.send_text(bare, usage)
            return
        m = ADMIN_CLOSE_RE.match(text or "")
        if m:
            tid = int(m.group(1))
            ticket, err = self.store.close_by_id(tid)
            if err == "not_found":
                self.send_text(bare, f"Тикет #{tid} не найден.")
            elif err == "already_closed":
                self.send_text(bare, f"Тикет #{tid} уже закрыт.")
            else:
                self.send_text(bare, f"Тикет #{tid} закрыт.")
                try:
                    self.send_text(ticket["owner"], f"Тикет #{tid} закрыт. Спасибо за обращение!")
                except Exception as e:
                    log("notify owner about close failed:", repr(e))
            return
        m = ADMIN_REPLY_RE.match(text or "")
        if m:
            tid = int(m.group(1))
            reply = m.group(2).strip()
            if not reply:
                self.send_text(bare, usage)
                return
            ticket = self.store.get(tid)
            if not ticket:
                self.send_text(bare, f"Тикет #{tid} не найден.")
                return
            if ticket.get("status") != "open":
                self.send_text(bare, f"Тикет #{tid} уже закрыт — ответ не отправлен.")
                return
            self.store.append_admin_message(tid, bare, reply)
            self.send_text(ticket["owner"], f"Поддержка (тикет #{tid}): {reply}")
            self.send_text(bare, f"Ответ по тикету #{tid} отправлен пользователю {at_name(ticket['owner'])}.")
            return
        if (text or "").lower() == "/close":
            self.send_text(bare, "Админ закрывает тикет так: номер_тикета close (например: 1000 close).")
            return
        self.send_text(bare, usage)

    # --- user flow --------------------------------------------------------
    def handle_user(self, bare, text, attachment):
        log("user msg from", bare, ":", (text[:120] if text else "[attachment]"))
        # /start (and /help, unknown slash commands) only show the welcome
        # help — they must NOT create a ticket. A ticket is opened by the
        # first real message (text, photo or document) below.
        first_word = (text or "").strip().split(None, 1)[0].lower() if text else ""
        if first_word in ("/start", "/help") or first_word.startswith("/start@"):
            self.send_text(bare, USER_WELCOME)
            return
        if first_word.startswith("/") and first_word != "/close":
            self.send_text(bare,
                           "Неизвестная команда. Просто напишите текст или прикрепите "
                           "фото/документ, чтобы обратиться в поддержку, или отправьте "
                           "/close, чтобы закрыть текущее обращение.")
            return
        if text and text.lower() == "/close":
            ticket = self.store.close_open_for_owner(bare)
            if not ticket:
                self.send_text(bare, "У вас нет открытых тикетов. Если нужна помощь — просто напишите сообщение, и мы создадим тикет.")
                return
            tid = ticket["id"]
            self.send_text(bare, f"Тикет #{tid} закрыт. Спасибо за обращение! Если понадобится помощь ещё — напишите нам снова.")
            self.notify_admins(f"Тикет #{tid} от {at_name(bare)} закрыт пользователем.", exclude=bare)
            return

        forward_text = text if text else "[вложение]"
        ticket, is_new = self.store.get_or_create_open(bare, forward_text, attachment)
        tid = ticket["id"]
        # Forward to admins first, then ack the user.
        self.notify_admins(f"Тикет #{tid} от {at_name(bare)}\n{forward_text}", exclude=bare)
        if is_new:
            self.send_text(bare, f"Тикет #{tid} принят. Мы ответим вам здесь, как только рассмотрим обращение.\nПодробнее о поддержке: https://hydrachat.online/docs/ru/bots.html#support")
        else:
            self.send_text(bare, f"Тикет #{tid} принят — сообщение добавлено к вашему открытому обращению.")


def main():
    env = load_env(ENV_FILE)
    jid = env.get("XMPP_JID", "support@localhost")
    password = env.get("XMPP_PASSWORD", "")
    if not password:
        log("fatal: XMPP_PASSWORD missing in", ENV_FILE)
        raise SystemExit(2)
    global DOMAIN, HOST_CONNECT, PORT, ADMINS
    DOMAIN = env.get("XMPP_DOMAIN", DOMAIN) or DOMAIN
    HOST_CONNECT = env.get("XMPP_HOST", HOST_CONNECT) or HOST_CONNECT
    try:
        PORT = int(env.get("XMPP_PORT", PORT))
    except ValueError:
        pass
    # systemd unit env wins over bot.env (operational override, e.g. drop-ins)
    env_admins = os.environ.get("SUPPORT_ADMINS", "").strip() or env.get("SUPPORT_ADMINS", "").strip()
    if env_admins:
        ADMINS = set(x.strip().lower() for x in env_admins.split(",") if x.strip())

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
    threading.Thread(target=watchdog, daemon=True, name="supportbot-watchdog").start()
    while True:
        bot = SupportBot(jid, password)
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
