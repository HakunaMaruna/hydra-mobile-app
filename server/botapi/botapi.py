#!/usr/bin/env python3
"""Hydra Bot API gateway (Telegram-style HTTP API over XMPP bot accounts).

URL shape: https://xmpp.h2onetwork.pro/bot<TOKEN>/<method>
TOKEN is the bot XMPP password issued by BotFather (or admin panel).
Methods: getMe sendMessage sendPhoto sendDocument deleteMessage
         forwardMessage answerCallbackQuery getUpdates editMessageText
         setWebhook deleteWebhook getWebhookInfo sendChatAction
Bots are plain XMPP accounts; this service keeps one persistent XMPP
connection per active bot and speaks the app crypto protocol
(HGKEY1:/HGENC1:) towards app users exactly like botfather.py.
"""
import asyncio
import base64
import hmac
import fcntl
import hashlib
import ipaddress
import json
import os
import re
import secrets
import socket
import sqlite3
import ssl
import threading
import time
import urllib.parse
import urllib.request
import uuid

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
from aiohttp import web

import botsecrets
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

BASE_DIR = "/opt/botapi"
BOTS_FILE = "/opt/botfather/bots.json"
KEYS_FILE = os.path.join(BASE_DIR, "keys.json")
DB_FILE = os.path.join(BASE_DIR, "updates.db")
HOST_CONNECT = "127.0.0.1"
XMPP_PORT = 5222
DOMAIN = "localhost"
MEDIA_UPLOAD = "https://hydra.h2onetwork.pro/upload"
MAX_FILE_BYTES = 100 * 1024 * 1024


# Retention (audit #17): sent rows store full bot message texts in
# plaintext (needed by forwardMessage/deleteMessage). Drop them after
# this many days; older forwards simply stop resolving.
SENT_RETENTION_DAYS = 30


# Per-token request rate limit (audit #18): a leaked token must not be
# able to flood messages/uploads unbounded. Keyed by token hash so raw
# tokens are never kept in this table.
_TOKEN_RATE_LIMIT = 120  # requests per minute per token
_token_rate = {}
_token_rate_lock = threading.Lock()


def _token_rate_ok(token):
    now = time.time()
    key = hashlib.sha256(str(token).encode()).hexdigest()
    with _token_rate_lock:
        lst = [t for t in _token_rate.get(key) or [] if now - t < 60]
        if len(lst) >= _TOKEN_RATE_LIMIT:
            _token_rate[key] = lst
            return False
        lst.append(now)
        _token_rate[key] = lst
        if len(_token_rate) > 10000:  # bound memory under token churn
            for stale in [k for k, v in _token_rate.items()
                          if not v or now - v[-1] >= 60]:
                del _token_rate[stale]
        return True


def log(*args):
    print("[botapi]", *args, flush=True)


def b64e(raw):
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


# --- bots registry -------------------------------------------------------
class Registry:
    def __init__(self):
        self.lock = threading.Lock()
        self.bots = {}
        self.mtime = 0.0
        self.reload(force=True)

    def reload(self, force=False):
        with self.lock:
            try:
                mt = os.path.getmtime(BOTS_FILE)
            except OSError:
                return
            if not force and mt == self.mtime:
                return
            self.mtime = mt
            self.bots = load_json(BOTS_FILE, {}) or {}

    def by_token(self, token):
        """Найти бота по токену.

        Основной путь — ``api_token_sha256`` (новый API-токен hbot_...).
        ``token_sha256`` оставлен для старых ботов до ротации токена.
        Сравнение constant-time по каждому кандидату.
        """
        self.reload()
        digest = hashlib.sha256(str(token or "").encode()).hexdigest()
        with self.lock:
            items = list(self.bots.items())
        for name, rec in items:
            for field in ("api_token_sha256", "token_sha256"):
                stored = rec.get(field) or ""
                if stored and hmac.compare_digest(stored, digest):
                    return name, rec
        return None, None

    def get(self, name):
        self.reload()
        with self.lock:
            return self.bots.get(name)

    def update_record(self, name, **fields):
        with self.lock:
            # Same advisory flock BotFather/TokenBot use, so writers serialize.
            lockf = open(BOTS_FILE + ".lock", "a+")
            try:
                fcntl.flock(lockf, fcntl.LOCK_EX)
                bots = load_json(BOTS_FILE, {}) or {}
                rec = bots.get(name)
                if rec is None:
                    return False
                rec.update(fields)
                bots[name] = rec
                save_json(BOTS_FILE, bots)
                self.bots = bots
                try:
                    self.mtime = os.path.getmtime(BOTS_FILE)
                except OSError:
                    pass
                return True
            finally:
                try:
                    fcntl.flock(lockf, fcntl.LOCK_UN)
                finally:
                    lockf.close()


REG = Registry()


# --- updates DB ------------------------------------------------------------
class DB:
    def __init__(self):
        self.lock = threading.Lock()
        self.conn = sqlite3.connect(DB_FILE, check_same_thread=False)
        with self.lock:
            self.conn.executescript(
                """
                CREATE TABLE IF NOT EXISTS updates(
                    update_id INTEGER PRIMARY KEY AUTOINCREMENT,
                    bot TEXT, type TEXT, payload TEXT, chat TEXT,
                    message_id TEXT, delivered INTEGER DEFAULT 0, ts REAL);
                CREATE TABLE IF NOT EXISTS callbacks(
                    id TEXT PRIMARY KEY, bot TEXT, chat TEXT,
                    message_id TEXT, data TEXT, ts REAL);
                CREATE TABLE IF NOT EXISTS sent(
                    bot TEXT, message_id TEXT, chat TEXT, text TEXT, ts REAL);
                CREATE INDEX IF NOT EXISTS idx_updates_bot_id
                    ON updates(bot, update_id);
                CREATE INDEX IF NOT EXISTS idx_sent_ts
                    ON sent(ts);
                """)
            self.conn.commit()

    def add_update(self, bot, utype, payload, chat, message_id):
        with self.lock:
            cur = self.conn.execute(
                "INSERT INTO updates(bot,type,payload,chat,message_id,ts)"
                " VALUES(?,?,?,?,?,?)",
                (bot, utype, json.dumps(payload, ensure_ascii=False),
                 chat, message_id, time.time()))
            uid = cur.lastrowid
            self.conn.commit()
            return uid

    def add_callback(self, cid, bot, chat, message_id, data):
        with self.lock:
            self.conn.execute(
                "INSERT OR REPLACE INTO callbacks(id,bot,chat,message_id,data,ts)"
                " VALUES(?,?,?,?,?,?)",
                (cid, bot, chat, message_id, data, time.time()))
            self.conn.commit()

    def get_callback(self, cid):
        with self.lock:
            row = self.conn.execute(
                "SELECT bot,chat,message_id,data FROM callbacks WHERE id=?",
                (cid,)).fetchone()
        if not row:
            return None
        return {"bot": row[0], "chat": row[1], "message_id": row[2], "data": row[3]}

    def add_sent(self, bot, message_id, chat, text):
        with self.lock:
            self.conn.execute(
                "INSERT INTO sent(bot,message_id,chat,text,ts) VALUES(?,?,?,?,?)",
                (bot, message_id, chat, text, time.time()))
            self.conn.commit()

    def prune_sent(self):
        cutoff = time.time() - SENT_RETENTION_DAYS * 86400
        with self.lock:
            cur = self.conn.execute("DELETE FROM sent WHERE ts < ?", (cutoff,))
            self.conn.commit()
            return cur.rowcount

    def find_text(self, bot, message_id):
        with self.lock:
            row = self.conn.execute(
                "SELECT text FROM sent WHERE bot=? AND message_id=?",
                (bot, message_id)).fetchone()
            if row:
                return row[0]
            row = self.conn.execute(
                "SELECT payload FROM updates WHERE bot=? AND message_id=?"
                " ORDER BY update_id DESC LIMIT 1",
                (bot, message_id)).fetchone()
        if row:
            try:
                payload = json.loads(row[0])
                return payload.get("message", {}).get("text")
            except Exception:
                return None
        return None

    def get_updates(self, bot, offset, limit):
        with self.lock:
            rows = self.conn.execute(
                "SELECT update_id,payload FROM updates"
                " WHERE bot=? AND update_id>=? ORDER BY update_id LIMIT ?",
                (bot, offset, limit)).fetchall()
        out = []
        for uid, payload in rows:
            try:
                obj = json.loads(payload)
            except Exception:
                continue
            obj["update_id"] = uid
            out.append(obj)
        return out

    def pending_count(self, bot):
        with self.lock:
            row = self.conn.execute(
                "SELECT COUNT(*) FROM updates WHERE bot=? AND delivered=0",
                (bot,)).fetchone()
        return row[0] if row else 0

    def mark_delivered(self, uid):
        with self.lock:
            self.conn.execute(
                "UPDATE updates SET delivered=1 WHERE update_id=?", (uid,))
            self.conn.commit()


DBI = DB()


def _webhook_sign(secret, timestamp, body):
    """HMAC-SHA256 подпись доставки: hex(hmac(secret, "<ts>." + body))."""
    msg = str(timestamp).encode("ascii") + b"." + body
    return hmac.new(str(secret).encode("utf-8"), msg, hashlib.sha256).hexdigest()


def deliver_webhook(bot_name, update):
    rec = REG.get(bot_name) or {}
    url = rec.get("webhook_url")
    if not url:
        return
    body = json.dumps(update, ensure_ascii=False).encode("utf-8")
    timestamp = str(int(time.time()))
    headers = {"Content-Type": "application/json",
               "User-Agent": "HydraBotAPI/1.0",
               "X-Hydra-Timestamp": timestamp}
    secret = rec.get("webhook_secret") or ""
    if secret:
        headers["X-Hydra-Bot-Api-Secret-Token"] = secret
        # Совместимость с прежним заголовком Telegram-стиля.
        headers["X-Telegram-Bot-Api-Secret-Token"] = secret
        signing_key = secret
    else:
        # Без secret_token подписываем самим токеном бота: получатель может
        # проверить подпись, не передавая секрет по сети.
        signing_key = botsecrets.get_api_token(bot_name) or rec.get("token") or ""
    if signing_key:
        headers["X-Hydra-Signature"] = "sha256=" + _webhook_sign(
            signing_key, timestamp, body)
    for attempt in range(3):
        try:
            _assert_public_url(url)
            if urllib.parse.urlparse(url).scheme != "https":
                raise ValueError("webhook url must be https")
            req = urllib.request.Request(url, data=body, headers=headers, method="POST")
            with _guarded_opener().open(req, timeout=10) as resp:
                if 200 <= resp.status < 300:
                    DBI.mark_delivered(update["update_id"])
                    return
        except Exception as e:
            log("webhook attempt", attempt, "failed for", bot_name, repr(e))
        time.sleep(2)
    log("webhook delivery failed for", bot_name, "update", update.get("update_id"))


# --- per-bot XMPP runtime ---------------------------------------------------
class BotRuntime:
    def __init__(self, name, xmpp_password, cred_hash=None):
        self.name = name
        self.jid = "%s@%s" % (name, DOMAIN)
        # XMPP-пароль нужен только TRANSPORT-у (slixmpp), наружу не отдаётся.
        self.token = xmpp_password
        self.cred_hash = cred_hash or hashlib.sha256(
            xmpp_password.encode()).hexdigest()
        self.client = None
        self.thread = None
        self.connected = threading.Event()
        self.stop_flag = False
        self._force_plain = False
        self.keys_lock = threading.Lock()
        allkeys = load_json(KEYS_FILE, {}) or {}
        entry = allkeys.get(self.jid, {}) or {}
        if entry.get("priv"):
            self.priv = serialization.load_der_private_key(
                base64.b64decode(entry["priv"]), password=None)
        else:
            self.priv = ec.generate_private_key(ec.SECP256R1())
            entry["priv"] = b64e(self.priv.private_bytes(
                serialization.Encoding.DER,
                serialization.PrivateFormat.PKCS8,
                serialization.NoEncryption()))
            entry.setdefault("peers", {})
            allkeys[self.jid] = entry
            save_json(KEYS_FILE, allkeys)
        self.peers = entry.get("peers", {}) or {}
        self.pub_b64 = b64e(self.priv.public_key().public_bytes(
            serialization.Encoding.DER,
            serialization.PublicFormat.SubjectPublicKeyInfo))

    def save_keys(self):
        with self.keys_lock:
            allkeys = load_json(KEYS_FILE, {}) or {}
            entry = allkeys.get(self.jid, {}) or {}
            entry["priv"] = b64e(self.priv.private_bytes(
                serialization.Encoding.DER,
                serialization.PrivateFormat.PKCS8,
                serialization.NoEncryption()))
            entry["peers"] = self.peers
            allkeys[self.jid] = entry
            save_json(KEYS_FILE, allkeys)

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

    def decrypt_wire(self, bare, wire_b64):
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

    # -- lifecycle --
    def start(self):
        if self.thread and self.thread.is_alive():
            return
        self.thread = threading.Thread(target=self._run, daemon=True,
                                       name="bot-" + self.name)
        self.thread.start()

    def stop(self):
        self.stop_flag = True
        if self.client is not None:
            try:
                self.client.disconnect()
            except Exception:
                pass
        lp = getattr(self, "_loop", None)
        if lp is not None:
            try:
                lp.call_soon_threadsafe(lp.stop)
            except Exception:
                pass

    def _run(self):
        log("bot thread start", self.name)
        while not self.stop_flag:
            loop = None
            try:
                # slixmpp >= 1.12 is pure asyncio: there is no blocking
                # ClientXMPP.process() anymore. Drive its loop explicitly.
                loop = asyncio.new_event_loop()
                asyncio.set_event_loop(loop)
                self._loop = loop
                client = slixmpp.ClientXMPP(
                    self.jid, self.token,
                    plugin_config={"feature_mechanisms": {"unencrypted_plain": True}})
                client.ssl_context = ssl._create_unverified_context()
                self.client = client
                client.add_event_handler("session_start", self._on_session)
                client.add_event_handler("message", self._on_message)
                client.add_event_handler("presence", self._on_presence)
                client.connect((HOST_CONNECT, XMPP_PORT))
                loop.run_forever()
            except Exception as e:
                log("bot", self.name, "loop error:", repr(e))
            finally:
                try:
                    if loop is not None:
                        pending = [t for t in asyncio.all_tasks(loop) if not t.done()]
                        for t in pending:
                            t.cancel()
                        if pending:
                            loop.run_until_complete(asyncio.gather(*pending, return_exceptions=True))
                        loop.close()
                except Exception:
                    pass
                try:
                    asyncio.set_event_loop(None)
                except Exception:
                    pass
                self._loop = None
                self.client = None
            self.connected.clear()
            if self.stop_flag:
                break
            time.sleep(3)

    def _on_session(self, event):
        self.client.send_presence()
        try:
            self.client.get_roster()
        except Exception:
            pass
        self.connected.set()
        log("bot connected", self.jid)

    def _on_presence(self, pres):
        if pres["type"] == "subscribe":
            frm = pres["from"].bare
            try:
                self.client.send_presence(pto=frm, ptype="subscribed")
                self.client.send_presence(pto=frm)
            except Exception as e:
                log("presence error", self.name, repr(e))

    def _send_plain(self, bare, text, stanza_id=None):
        msg = self.client.make_message(mto=bare, mbody=text, mtype="chat")
        if stanza_id:
            msg["id"] = stanza_id
        msg.send()
        return msg["id"]

    def _announce(self, bare):
        self._send_plain(bare, "HGKEY1:" + self.pub_b64)

    def _on_message(self, msg):
        try:
            if msg["type"] not in ("chat", "normal"):
                return
            bare = msg["from"].bare
            if bare == self.jid:
                return
            body = (msg["body"] or "").strip()
            if not body:
                return
            if body.startswith("HGKEY1:"):
                pub64 = body[len("HGKEY1:"):].strip()
                try:
                    serialization.load_der_public_key(base64.b64decode(pub64))
                except Exception as e:
                    log("invalid HGKEY1 from", bare, repr(e))
                    return
                if self.peers.get(bare) != pub64:
                    self.peers[bare] = pub64
                    self.save_keys()
                    log("stored peer key for", bare, "bot", self.name)
                self._announce(bare)
                return
            if body in ("HGENC1:on", "HGENC1:off"):
                return
            self._force_plain = not body.startswith("HGENC1:")
            text = body
            if body.startswith("HGENC1:"):
                if bare not in self.peers:
                    self._announce(bare)
                    return
                try:
                    text = self.decrypt_wire(bare, body[len("HGENC1:"):])
                except Exception as e:
                    log("decrypt failed", self.name, bare, repr(e))
                    self._send_plain(bare, "Не удалось расшифровать сообщение. Отправьте ещё раз.")
                    return
            stanza_id = msg.get("id") or uuid.uuid4().hex
            if text.startswith("HGCB1:"):
                rest = text[len("HGCB1:"):]
                parts = rest.split(":", 1)
                orig_id = parts[0]
                data = parts[1] if len(parts) > 1 else ""
                cid = uuid.uuid4().hex
                DBI.add_callback(cid, self.jid, bare, orig_id, data)
                payload = {"callback_query": {
                    "id": cid,
                    "from": {"id": bare, "type": "user"},
                    "message": {"message_id": orig_id,
                                "chat": {"id": bare, "type": "private"}},
                    "data": data,
                }}
                uid = DBI.add_update(self.jid, "callback_query", payload, bare, orig_id)
                payload["update_id"] = uid
                threading.Thread(target=deliver_webhook,
                                 args=(self.name, payload), daemon=True).start()
                return
            payload = {"message": {
                "message_id": stanza_id,
                "from": {"id": bare, "type": "user"},
                "chat": {"id": bare, "type": "private"},
                "date": int(time.time()),
                "text": text,
            }}
            uid = DBI.add_update(self.jid, "message", payload, bare, stanza_id)
            payload["update_id"] = uid
            threading.Thread(target=deliver_webhook,
                             args=(self.name, payload), daemon=True).start()
        except Exception as e:
            log("message handler error", self.name, repr(e))

    # -- outbound (called from HTTP threads; executed on client loop thread) --
    def send_message_sync(self, chat_jid, text, force_plain=False):
        """Send a message; must be called via loop.call_soon_threadsafe wrapper."""
        if force_plain or self._force_plain and False:
            body = text
        else:
            key = self.shared_key(chat_jid)
            if key is None:
                body = text
            else:
                iv = os.urandom(12)
                ct = AESGCM(key).encrypt(iv, text.encode("utf-8"), None)
                body = "HGENC1:" + b64e(iv + ct)
        sid = uuid.uuid4().hex
        self._send_plain(chat_jid, body, stanza_id=sid)
        return sid

    def send_control_sync(self, chat_jid, body):
        sid = uuid.uuid4().hex
        self._send_plain(chat_jid, body, stanza_id=sid)
        return sid

    def send_chatstate_sync(self, chat_jid, state):
        # XEP-0085 chatstate stanza, same shape the app sends/expects.
        from slixmpp.xmlstream import ET
        msg = self.client.make_message(mto=chat_jid, mtype="chat")
        msg.append(ET.Element("{http://jabber.org/protocol/chatstates}" + state))
        msg.send()
        return True

    async def chatstate(self, chat_jid, state):
        fut = _LoopFuture(self.client.loop)
        fut.schedule(lambda: self.send_chatstate_sync(chat_jid, state))
        return await fut.wait()

    async def send(self, chat_jid, text, plain=False):
        fut = _LoopFuture(self.client.loop)
        fut.schedule(lambda: self.send_message_sync(chat_jid, text, force_plain=plain))
        return await fut.wait()


class _LoopFuture:
    """Schedule a sync callable on a slixmpp loop thread, await its result."""

    def __init__(self, loop):
        self.loop = loop
        self._fut = None

    def schedule(self, fn):
        import concurrent.futures
        self._fut = concurrent.futures.Future()

        def runner():
            try:
                self._fut.set_result(fn())
            except Exception as e:
                self._fut.set_exception(e)

        self.loop.call_soon_threadsafe(runner)

    async def wait(self):
        return await asyncio.wrap_future(self._fut)


RUNTIMES = {}
RUNTIMES_LOCK = threading.Lock()


def bot_xmpp_password(name, rec=None):
    """XMPP-пароль бота из шифрованного хранилища (или legacy-поля)."""
    pw = botsecrets.get_xmpp_password(name)
    if pw:
        return pw
    rec = rec if isinstance(rec, dict) else (REG.get(name) or {})
    return str(rec.get("token") or "")


def ensure_runtime(name, xmpp_password):
    REG.reload()
    rec = REG.get(name)
    if not rec or not xmpp_password:
        return None
    want_hash = hashlib.sha256(xmpp_password.encode()).hexdigest()
    with RUNTIMES_LOCK:
        rt = RUNTIMES.get(name)
        if rt is not None and rt.cred_hash != want_hash:
            rt.stop()
            del RUNTIMES[name]
            rt = None
        if rt is None:
            rt = BotRuntime(name, xmpp_password, cred_hash=want_hash)
            RUNTIMES[name] = rt
            rt.start()
    return rt


def prune_runtimes():
    REG.reload()
    with RUNTIMES_LOCK:
        for name in list(RUNTIMES.keys()):
            if REG.get(name) is None:
                RUNTIMES[name].stop()
                del RUNTIMES[name]


# --- media upload (replicate app MediaStore.uploadEncrypted) ----------------
def media_upload(data_bytes):
    key = os.urandom(32)
    iv = os.urandom(12)
    blob = iv + AESGCM(key).encrypt(iv, data_bytes, None)
    req = urllib.request.Request(
        MEDIA_UPLOAD, data=blob,
        headers={"Content-Type": "application/octet-stream"}, method="POST")
    with urllib.request.urlopen(req, timeout=60) as resp:
        url = resp.read().decode("utf-8", "ignore").strip()
    if not url.startswith("http"):
        raise RuntimeError("media upload failed: %r" % url[:80])
    return url, b64e(key)


def _assert_public_url(url):
    """SSRF guard: only http(s) URLs whose host resolves exclusively to
    globally-routable addresses. Raises ValueError otherwise."""
    u = urllib.parse.urlparse(str(url))
    if u.scheme not in ("http", "https") or not u.hostname:
        raise ValueError("invalid url")
    try:
        infos = socket.getaddrinfo(u.hostname, None)
    except Exception as e:
        raise ValueError("cannot resolve host: %s" % e)
    if not infos:
        raise ValueError("cannot resolve host")
    for info in infos:
        ip = info[4][0]
        if not ipaddress.ip_address(ip).is_global:
            raise ValueError("non-public address blocked")


class _GuardedRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        _assert_public_url(newurl)
        return super().redirect_request(req, fp, code, msg, headers, newurl)


def _guarded_opener():
    return urllib.request.build_opener(_GuardedRedirect)


def fetch_url(url):
    _assert_public_url(url)
    req = urllib.request.Request(url, headers={"User-Agent": "hydra-botapi"})
    with _guarded_opener().open(req, timeout=60) as resp:
        data = resp.read(MAX_FILE_BYTES + 1)
    if len(data) > MAX_FILE_BYTES:
        raise ValueError("file too large")
    return data


# --- HTTP API ---------------------------------------------------------------
def ok(result):
    return web.json_response({"ok": True, "result": result})


def err(code, description):
    return web.json_response(
        {"ok": False, "error_code": code, "description": description}, status=code)


async def parse_params(request):
    params = {}
    ctype = request.content_type or ""
    if "multipart/form-data" in ctype:
        form = await request.post()
        for k, v in form.items():
            params[k] = v
        return params, form
    if request.method == "POST":
        try:
            body = await request.json()
            if isinstance(body, dict):
                params = body
        except Exception:
            pass
    for k, v in request.query.items():
        params.setdefault(k, v)
    return params, None


def _request_token(request):
    """Токен из заголовка (канонический путь) или legacy-пути /bot<token>/."""
    auth = request.headers.get("Authorization", "") or ""
    if auth.lower().startswith("bearer "):
        return auth[7:].strip()
    hdr = (request.headers.get("X-Bot-Token") or "").strip()
    if hdr:
        return hdr
    return request.match_info.get("token", "")


async def bot_method(request):
    token = _request_token(request)
    method = request.match_info.get("method", "")
    name, rec = REG.by_token(token)
    if name is None:
        return err(401, "Unauthorized: invalid token")
    if not _token_rate_ok(token):
        return err(429, "Too Many Requests: rate limit exceeded")
    params, form = await parse_params(request)
    chat_id = params.get("chat_id")
    if chat_id and "@" not in str(chat_id):
        chat_id = "%s@%s" % (chat_id, DOMAIN)

    if method == "getMe":
        me = {"id": "%s@%s" % (name, DOMAIN), "is_bot": True,
              "first_name": name, "username": name,
              "can_join_groups": False, "can_read_all_group_messages": False,
              "supports_inline_queries": True, "api_version": "1.0"}
        if rec.get("description"):
            me["description"] = rec["description"]
        if rec.get("about_text"):
            me["about_text"] = rec["about_text"]
            me["short_description"] = rec["about_text"]
        return ok(me)

    if method == "getMyCommands":
        return ok(rec.get("commands") or [])

    if method == "setMyCommands":
        raw = params.get("commands")
        if isinstance(raw, str):
            try:
                raw = json.loads(raw)
            except Exception:
                return err(400, "Bad Request: invalid commands")
        if not isinstance(raw, list) or len(raw) > 100:
            return err(400, "Bad Request: commands must be a list of at most 100 items")
        clean = []
        for item in raw:
            if not isinstance(item, dict):
                return err(400, "Bad Request: each command must be an object")
            cmd = str(item.get("command") or "").lstrip("/").lower()
            desc = str(item.get("description") or "")
            if not re.fullmatch(r"[a-z0-9_]{1,32}", cmd):
                return err(400, "Bad Request: invalid command name")
            if len(desc) > 256:
                return err(400, "Bad Request: description too long (max 256)")
            clean.append({"command": cmd, "description": desc})
        REG.update_record(name, commands=clean)
        return ok(True)

    if method == "deleteMyCommands":
        REG.update_record(name, commands=[])
        return ok(True)

    if method == "getUpdates":
        if rec.get("webhook_url"):
            return err(409, "Conflict: can't use getUpdates method when webhook is set")
        try:
            offset = int(params.get("offset") or 0)
        except ValueError:
            offset = 0
        try:
            timeout = int(params.get("timeout") or 0)
        except ValueError:
            timeout = 0
        timeout = max(0, min(timeout, 30))
        try:
            limit = int(params.get("limit") or 100)
        except ValueError:
            limit = 100
        deadline = time.time() + timeout
        while True:
            updates = DBI.get_updates("%s@%s" % (name, DOMAIN), offset, limit)
            if updates or time.time() >= deadline:
                return ok(updates)
            await asyncio.sleep(0.25)

    if method == "setWebhook":
        url = params.get("url") or ""
        if not str(url).startswith("https://"):
            return err(400, "Bad Request: webhook URL must use https")
        try:
            _assert_public_url(url)
        except Exception as e:
            return err(400, "Bad Request: invalid webhook URL (%s)" % e)
        secret = params.get("secret_token") or params.get("secret") or None
        if secret is not None:
            secret = str(secret)
            if not re.fullmatch(r"[A-Za-z0-9_\-]{1,256}", secret):
                return err(400, "Bad Request: invalid secret_token")
        REG.update_record(name, webhook_url=url, webhook_secret=secret)
        return ok(True)

    if method == "deleteWebhook":
        REG.update_record(name, webhook_url=None, webhook_secret=None)
        return ok(True)

    if method == "getWebhookInfo":
        return ok({"url": rec.get("webhook_url") or "",
                   "pending_update_count": DBI.pending_count("%s@%s" % (name, DOMAIN))})

    xmpp_password = bot_xmpp_password(name, rec)
    rt = ensure_runtime(name, xmpp_password)
    if rt is None:
        return err(503, "Bot credentials are not configured")
    if not rt.connected.wait(timeout=0):
        # give the lazy connection a moment
        for _ in range(30):
            if rt.connected.is_set():
                break
            await asyncio.sleep(0.25)
        if not rt.connected.is_set():
            return err(503, "Bot is connecting, retry shortly")

    if method == "sendMessage":
        text = params.get("text") or ""
        if not chat_id or not text:
            return err(400, "Bad Request: chat_id and text are required")
        body_out = str(text)
        markup = params.get("reply_markup")
        if markup:
            try:
                if isinstance(markup, str):
                    markup = json.loads(markup)
                inline = markup.get("inline_keyboard") if isinstance(markup, dict) else None
                if inline:
                    kb = [[{"text": str(b.get("text", "")), "data": str(b.get("callback_data", ""))} for b in row] for row in inline]
                    body_out = "HGBTN1:" + json.dumps({"text": str(text), "buttons": kb}, ensure_ascii=False)
            except Exception:
                pass
        sid = await rt.send(chat_id, body_out)
        DBI.add_sent(rt.jid, sid, chat_id, str(text))
        return ok({"message_id": sid, "from": {"id": rt.jid},
                   "chat": {"id": chat_id, "type": "private"},
                   "date": int(time.time()), "text": str(text)})

    if method in ("sendPhoto", "sendDocument"):
        kind = "image" if method == "sendPhoto" else "file"
        field = "photo" if method == "sendPhoto" else "document"
        data = None
        filename = params.get("filename") or (field + ".bin")
        mime = params.get("mime") or "application/octet-stream"
        if form is not None and field in form:
            f = form[field]
            if hasattr(f, "file"):
                # Bounded read (audit #18): never pull an unbounded upload
                # into memory before the size check below.
                try:
                    f.file.seek(0)
                except Exception:
                    pass
                data = f.file.read(MAX_FILE_BYTES + 1)
            else:
                data = None
            filename = getattr(f, "filename", filename) or filename
            mime = getattr(f, "type", None) or mime
        url_param = params.get(field + "_url") or params.get("url")
        if data is None and url_param:
            try:
                data = await asyncio.get_running_loop().run_in_executor(
                    None, fetch_url, str(url_param))
            except Exception as e:
                return err(400, "Bad Request: cannot fetch file: %s" % e)
            filename = str(url_param).rsplit("/", 1)[-1].split("?")[0] or filename
        if not data:
            return err(400, "Bad Request: missing file data")
        if len(data) > MAX_FILE_BYTES:
            return err(400, "Bad Request: file too large")
        if not chat_id:
            return err(400, "Bad Request: chat_id is required")
        try:
            murl, key_b64 = await asyncio.get_running_loop().run_in_executor(
                None, media_upload, data)
        except Exception as e:
            return err(502, "Bad Gateway: media upload failed: %s" % e)
        caption = params.get("caption") or ""
        desc = {"v": 1, "kind": kind, "url": murl, "key": key_b64,
                "mime": mime, "name": filename}
        if caption:
            desc["caption"] = str(caption)
        body = "HGMEDIA1:" + json.dumps(desc, ensure_ascii=False, separators=(",", ":"))
        sid = await rt.send(chat_id, body)
        DBI.add_sent(rt.jid, sid, chat_id, body)
        return ok({"message_id": sid, "from": {"id": rt.jid},
                   "chat": {"id": chat_id, "type": "private"},
                   "date": int(time.time()), "caption": caption,
                   field: {"file_id": murl, "file_url": murl}})

    if method == "deleteMessage":
        message_id = params.get("message_id")
        if not chat_id or not message_id:
            return err(400, "Bad Request: chat_id and message_id are required")
        fut = _LoopFuture(rt.client.loop)
        fut.schedule(lambda: rt.send_control_sync(
            chat_id, "HGDEL1:" + str(message_id)))
        await fut.wait()
        return ok(True)

    if method == "forwardMessage":
        message_id = params.get("message_id")
        if not chat_id or not message_id:
            return err(400, "Bad Request: chat_id and message_id are required")
        text = DBI.find_text(rt.jid, str(message_id))
        if text is None:
            return err(400, "Bad Request: original message not found")
        sid = await rt.send(chat_id, text)
        DBI.add_sent(rt.jid, sid, chat_id, text)
        return ok({"message_id": sid, "from": {"id": rt.jid},
                   "chat": {"id": chat_id, "type": "private"},
                   "date": int(time.time()), "text": text})

    if method == "answerCallbackQuery":
        cbid = params.get("callback_query_id")
        cb = DBI.get_callback(str(cbid)) if cbid else None
        if not cb:
            return err(400, "Bad Request: callback_query not found")
        text = params.get("text") or ""
        if text:
            sid = await rt.send(cb["chat"], str(text))
            DBI.add_sent(rt.jid, sid, cb["chat"], str(text))
        return ok(True)

    if method == "sendChatAction":
        if not chat_id:
            return err(400, "Bad Request: chat_id is required")
        action = str(params.get("action") or "")
        state_map = {
            "typing": "composing", "record_video": "composing",
            "record_voice": "composing", "edit_message_text": "composing",
            "choose_sticker": "paused", "upload_photo": "paused",
            "upload_video": "paused", "upload_voice": "paused",
            "upload_document": "paused", "find_location": "inactive",
        }
        state = state_map.get(action)
        if state is None:
            return err(400, "Bad Request: unknown action")
        try:
            await rt.chatstate(chat_id, state)
        except Exception as e:
            return err(502, "Bad Gateway: chatstate failed: %s" % e)
        return ok(True)

    if method == "editMessageText":
        message_id = params.get("message_id")
        text = params.get("text")
        if not chat_id or not message_id or not text:
            return err(400, "Bad Request: chat_id, message_id and text are required")
        body_out = "HGEDIT1:" + json.dumps({"id": str(message_id), "text": str(text)}, ensure_ascii=False)
        await rt.send(chat_id, body_out)
        return ok({"message_id": str(message_id), "from": {"id": rt.jid},
                   "chat": {"id": chat_id, "type": "private"},
                   "date": int(time.time()), "text": str(text), "edited": True})

    return err(404, "Not Found: unknown method")


async def healthz(request):
    return web.json_response({"ok": True, "service": "hydra-bot-api",
                              "version": "1.0"})


def main():
    # Перенести legacy-токены из bots.json в шифрованное хранилище.
    try:
        moved = botsecrets.migrate_legacy_bots(BOTS_FILE)
        if moved:
            log("migrated legacy bot secrets:", moved)
    except Exception as e:
        log("migrate legacy bots failed:", repr(e))
    # Cap the whole request body slightly above the max file size so an
    # oversized upload is rejected by the framework, not buffered (audit #18).
    app = web.Application(client_max_size=MAX_FILE_BYTES + 10 * 1024 * 1024)
    # Канонический путь: Authorization: Bearer hbot_... (токена нет в URL).
    app.router.add_route("*", "/v1/bot/{method}", bot_method)
    # Legacy-совместимость: /bot<TOKEN>/<method> (токен в пути, log_skip в Caddy).
    app.router.add_route("*", "/bot{token}/{method}", bot_method)
    app.router.add_get("/healthz", healthz)
    app.router.add_get("/v1/healthz", healthz)

    async def _prune_task():
        while True:
            prune_runtimes()
            try:
                DBI.prune_sent()
            except Exception:
                pass
            await asyncio.sleep(30)

    async def _kick(a):
        # aiosignal awaits handler coroutines; spawn the never-ending prune
        # task and return immediately (awaiting the task itself would hang startup).
        asyncio.create_task(_prune_task())

    app.on_startup.append(_kick)
    # Bind only to the docker bridge gateway: external clients reach the API
    # through Caddy (https://xmpp.h2onetwork.pro/bot<token>/...), never directly.
    # access_log=None: legacy-путь /bot<token>/... не должен попадать в логи.
    web.run_app(app, host="172.17.0.1", port=8789, print=None,
                access_log=None)


if __name__ == "__main__":
    main()
