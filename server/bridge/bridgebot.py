#!/usr/bin/env python3
"""Hydra BridgeBot: control plane for external messenger bridges.

MVP: Telegram connect flow via local hydra-bridge HTTP API.
Commands over XMPP (loopback), with optional HGKEY1/HGENC1 encryption.

Commands:
  /start, /help
  /connect telegram
  /status
  /chats
  /import all|<id,id,...>
  /sync
  /disconnect [telegram]
  /cancel
"""
from __future__ import annotations

import asyncio
import base64
import hmac
import hashlib
import json
import os
import ssl
import threading
import time
import urllib.parse
import urllib.request
from typing import Any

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

from bridge_db import (
    clear_login_state,
    get_login_state,
    init_db,
    list_accounts,
    set_account_status,
    status_summary,
    upsert_login_state,
)

BASE_DIR = os.environ.get("HG_BRIDGE_DIR", "/opt/hydra-bridge")
CREDS_FILE = os.path.join(BASE_DIR, "creds.txt")
KEYS_FILE = os.path.join(BASE_DIR, "keys.json")
HOST = os.environ.get("HG_XMPP_HOST", "127.0.0.1")
PORT = int(os.environ.get("HG_XMPP_PORT", "5222"))
DOMAIN = os.environ.get("HG_XMPP_DOMAIN", "localhost")
JID = os.environ.get("HG_BRIDGE_BOT_JID", f"bridgebot@{DOMAIN}")
ALLOWED = {x.strip().lower() for x in os.environ.get("BRIDGE_ALLOWED_JIDS", "").split(",") if x.strip()}
BRIDGE_PORT = int(os.environ.get("HG_BRIDGE_PORT", "8790"))
BRIDGE_API = os.environ.get("HG_BRIDGE_API", f"http://127.0.0.1:{BRIDGE_PORT}")

HELP = (
    "BridgeBot (MVP)\n\n"
    "Команды:\n"
    "/connect telegram — подключить Telegram (номер → код → 2FA)\n"
    "/status — статус аккаунта/синхронизации\n"
    "/chats — список чатов Telegram (после подключения)\n"
    "/import all|<id,id,...> — выбрать чаты для синка\n"
    "/sync — синхронизировать выбранные чаты\n"
    "/disconnect [telegram] — отключить мост и сессию\n"
    "/cancel — отменить текущий шаг\n"
    "/help — помощь\n\n"
    "Важно: комнаты моста работают без сквозного E2EE. Сессия Telegram хранится на сервере в зашифрованном виде."
)


def log(*args: Any) -> None:
    print("[bridgebot]", *args, flush=True)


def b64e(raw: bytes) -> str:
    return base64.b64encode(raw).decode("ascii")


def b64d(s: str) -> bytes:
    return base64.b64decode(s.encode("ascii"))


def load_json(path: str, default: Any) -> Any:
    try:
        with open(path, "r", encoding="utf-8") as f:
            return json.load(f)
    except Exception:
        return default


def save_json(path: str, data: Any) -> None:
    tmp = path + ".tmp"
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(data, f, ensure_ascii=False, indent=2)
    os.replace(tmp, path)


def load_creds() -> tuple[str, str]:
    with open(CREDS_FILE, "r", encoding="utf-8") as f:
        line = f.read().strip().splitlines()[0].strip()
    if "\t" in line:
        jid, pwd = line.split("\t", 1)
    elif ":" in line:
        jid, pwd = line.split(":", 1)
    else:
        raise RuntimeError("Invalid creds.txt format")
    return jid.strip(), pwd.strip()


def api_request(method: str, path: str, payload: dict | None = None) -> dict[str, Any]:
    url = BRIDGE_API.rstrip("/") + path
    data = None
    headers = {"Accept": "application/json"}
    if payload is not None:
        data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        headers["Content-Type"] = "application/json"
    req = urllib.request.Request(url, data=data, headers=headers, method=method.upper())
    try:
        with urllib.request.urlopen(req, timeout=15) as resp:
            raw = resp.read().decode("utf-8", errors="replace")
            return json.loads(raw) if raw else {"ok": True}
    except urllib.error.HTTPError as e:
        raw = e.read().decode("utf-8", errors="replace")
        try:
            body = json.loads(raw)
        except Exception:
            body = {"ok": False, "error": raw or str(e)}
        body.setdefault("ok", False)
        body.setdefault("status", e.code)
        return body
    except Exception as e:
        return {"ok": False, "error": f"bridge_api_unavailable: {e}"}


def fmt_status(owner: str) -> str:
    data = api_request("GET", "/status?" + urllib.parse.urlencode({"owner_jid": owner, "provider": "telegram"}))
    if not data.get("ok"):
        return f"Не удалось получить статус: {data.get('error','unknown')}"
    st = data.get("status") or status_summary(owner)
    accounts = data.get("accounts") or list_accounts(owner)
    login = get_login_state(owner, "telegram")
    lines = [
        "Статус моста:",
        f"Владелец: {owner}",
        f"Аккаунтов: {st.get('total_accounts', len(accounts))}",
    ]
    if login:
        lines.append(f"Шаг подключения Telegram: {login.get('step')}")
    else:
        lines.append("Активного шага подключения нет")
    if accounts:
        lines.append("Аккаунты:")
        for a in accounts[:10]:
            name = a.get("external_name") or a.get("external_user_id") or ""
            lines.append(f"- #{a.get('id')} {a.get('provider')} status={a.get('status')} {name}".strip())
    else:
        lines.append("Аккаунты: пока нет")
    lines.append("\nВажно: комнаты моста без сквозного E2EE.")
    return "\n".join(lines)


class BridgeBot(slixmpp.ClientXMPP):
    def __init__(self, jid: str, password: str):
        super().__init__(jid, password)
        # Локальный ejabberd на loopback: сертификат для домена, не для localhost.
        self.ssl_context.check_hostname = False
        self.ssl_context.verify_mode = ssl.CERT_NONE
        self.add_event_handler("session_start", self.on_start)
        self.add_event_handler("message", self.on_message)
        self.register_plugin("xep_0030")
        self.register_plugin("xep_0199", {"keepalive": True, "interval": 30, "timeout": 15})

        self.keys_lock = threading.Lock()
        allkeys = load_json(KEYS_FILE, {}) or {}
        entry = allkeys.get(jid, {}) or {}
        if entry.get("priv"):
            self.priv = serialization.load_der_private_key(b64d(entry["priv"]), password=None)
        else:
            self.priv = ec.generate_private_key(ec.SECP256R1())
            entry["priv"] = b64e(
                self.priv.private_bytes(
                    serialization.Encoding.DER,
                    serialization.PrivateFormat.PKCS8,
                    serialization.NoEncryption(),
                )
            )
            entry.setdefault("peers", {})
            allkeys[jid] = entry
            save_json(KEYS_FILE, allkeys)
        self.peers = entry.get("peers", {}) or {}
        self.pub_b64 = b64e(
            self.priv.public_key().public_bytes(
                serialization.Encoding.DER,
                serialization.PublicFormat.SubjectPublicKeyInfo,
            )
        )

    async def on_start(self, event):
        self.send_presence()
        self.get_roster()
        log("session started as", self.boundjid)

    def is_allowed(self, bare: str) -> bool:
        if not ALLOWED:
            return True
        return bare in ALLOWED

    def save_peer(self, bare: str, pub_b64: str) -> None:
        with self.keys_lock:
            self.peers[bare] = pub_b64
            allkeys = load_json(KEYS_FILE, {}) or {}
            entry = allkeys.get(str(self.boundjid.bare), {}) or {}
            entry["priv"] = b64e(
                self.priv.private_bytes(
                    serialization.Encoding.DER,
                    serialization.PrivateFormat.PKCS8,
                    serialization.NoEncryption(),
                )
            )
            entry["peers"] = self.peers
            allkeys[str(self.boundjid.bare)] = entry
            save_json(KEYS_FILE, allkeys)

    def shared_key(self, bare: str) -> bytes:
        pub = serialization.load_der_public_key(b64d(self.peers[bare]))
        shared = self.priv.exchange(ec.ECDH(), pub)
        return _hkdf_sha256(shared)

    def shared_key_legacy(self, bare: str) -> bytes:
        pub = serialization.load_der_public_key(b64d(self.peers[bare]))
        shared = self.priv.exchange(ec.ECDH(), pub)
        return hashlib.sha256(shared).digest()

    def encrypt_for(self, bare: str, text: str) -> str | None:
        if bare not in self.peers:
            return None
        key = self.shared_key(bare)
        iv = os.urandom(12)
        ct = AESGCM(key).encrypt(iv, text.encode("utf-8"), None)
        return "HGENC1:" + b64e(iv + ct)

    def decrypt_from(self, bare: str, body: str) -> str | None:
        if not body.startswith("HGENC1:") or bare not in self.peers:
            return None
        raw = b64d(body[len("HGENC1:"):])
        last = None
        for key in (self.shared_key(bare), self.shared_key_legacy(bare)):
            try:
                pt = AESGCM(key).decrypt(raw[:12], raw[12:], None)
                return pt.decode("utf-8", errors="replace")
            except Exception as e:
                last = e
        if last is not None:
            raise last
        return None

    def send_text(self, bare: str, text: str) -> None:
        body = self.encrypt_for(bare, text)
        if body is None:
            self.send_message(mto=bare, mbody="HGKEY1:" + self.pub_b64, mtype="chat")
            self.send_message(mto=bare, mbody=text, mtype="chat")
            return
        self.send_message(mto=bare, mbody=body, mtype="chat")

    def handle_cmd(self, bare: str, text: str) -> str:
        t = (text or "").strip()
        low = t.lower()

        if low in ("/start", "/help", "start", "help"):
            return HELP

        if low in ("/cancel", "cancel"):
            api_request("POST", "/link/cancel", {"owner_jid": bare, "provider": "telegram"})
            clear_login_state(bare, "telegram")
            return "Ок, текущий шаг подключения отменён."

        if low.startswith("/connect"):
            parts = t.split()
            provider = parts[1].lower() if len(parts) > 1 else "telegram"
            if provider != "telegram":
                return "Пока поддерживается только Telegram (MVP)."
            # put local state into awaiting_phone; real call happens when user sends number
            upsert_login_state(bare, "telegram", "awaiting_phone", ttl_sec=600)
            return (
                "Подключение Telegram.\n"
                "Отправьте номер телефона в международном формате (например +79991234567).\n"
                "Отправка номера означает согласие на подключение личного аккаунта (MTProto). Комнаты моста без E2EE.\n"
                "Для отмены: /cancel"
            )

        if low.startswith("/disconnect"):
            parts = t.split()
            provider = parts[1].lower() if len(parts) > 1 else "telegram"
            resp = api_request("POST", "/disconnect", {"owner_jid": bare, "provider": provider})
            # also local state cleanup
            clear_login_state(bare, provider)
            for acc in list_accounts(bare):
                if provider and acc.get("provider") != provider:
                    continue
                set_account_status(int(acc["id"]), "disabled")
            if resp.get("ok"):
                return f"Мост {provider} отключён. Сессия будет удалена на стороне сервиса."
            return f"Запрос на отключение отправлен, но сервис ответил ошибкой: {resp.get('error','unknown')}"

        if low in ("/status", "status"):
            return fmt_status(bare)

        if low in ("/chats", "/dialogs", "/list", "chats", "list"):
            resp = api_request("GET", "/dialogs?" + urllib.parse.urlencode({"owner_jid": bare, "provider": "telegram", "refresh": "1"}))
            if not resp.get("ok"):
                return f"Не удалось получить чаты: {resp.get('error','unknown')}. Сначала подключите аккаунт (/connect telegram)."
            dialogs = resp.get("dialogs") or []
            if not dialogs:
                return "Чаты не найдены. Попробуйте /sync позже."
            lines = ["Чаты Telegram (первые 30):"]
            for d in dialogs[:30]:
                mark = "☑" if d.get("import_enabled") else "☐"
                title = d.get("title") or d.get("name") or d.get("id")
                lines.append(f"{mark} {d.get('id')} — {title}")
            lines.append("\nВыбрать чаты: /import all или /import 123,456")
            return "\n".join(lines)

        if low.startswith("/import") or low.startswith("/select"):
            parts = t.replace(",", " ").split()
            if len(parts) < 2:
                return "Формат: /import all или /import 123,456"
            arg = parts[1].strip().lower()
            if arg == "all":
                # ask service to enable all by sending special flag
                resp = api_request("POST", "/dialogs/select", {"owner_jid": bare, "provider": "telegram", "all": True, "enabled": True})
            else:
                ids = [p for p in parts[1:] if p]
                resp = api_request("POST", "/dialogs/select", {"owner_jid": bare, "provider": "telegram", "chat_ids": ids, "enabled": True})
            if resp.get("ok"):
                return "Выбор чатов сохранён. Запустите /sync."
            return f"Не удалось сохранить выбор: {resp.get('error','unknown')}"

        if low in ("/sync", "sync"):
            resp = api_request("POST", "/sync", {"owner_jid": bare, "provider": "telegram"})
            if resp.get("ok"):
                count = resp.get("rooms_created", resp.get("mapped", resp.get("count", 0)))
                return f"Синхронизация запущена/выполнена (MVP). Обработано: {count}."
            return f"Ошибка синхронизации: {resp.get('error','unknown')}"

        if low.startswith("/remove_chat") or low.startswith("/pause_chat") or low.startswith("/resume_chat"):
            return "Эта команда будет подключена на следующем этапе (per-chat управление). Сейчас используйте /chats и /import."

        # State-driven plain text input
        login = get_login_state(bare, "telegram")
        step = (login or {}).get("step")
        if step == "awaiting_phone":
            phone = t
            resp = api_request("POST", "/link/start", {"owner_jid": bare, "provider": "telegram", "phone": phone})
            if resp.get("ok"):
                upsert_login_state(bare, "telegram", "awaiting_code", ttl_sec=600)
                return "Код отправлен Telegram. Введите код из сообщения/SMS. (/cancel для отмены)"
            # keep state for retry on transient error
            err = resp.get("error", "unknown")
            return f"Не удалось начать подключение: {err}. Проверьте номер и попробуйте ещё раз."
        if step == "awaiting_code":
            code = t.replace(" ", "")
            code_hash = (login or {}).get("temp_json_enc") and None  # not used; service keeps by owner
            resp = api_request("POST", "/link/code", {"owner_jid": bare, "provider": "telegram", "code": code})
            if resp.get("ok"):
                if resp.get("step") == "awaiting_password" or resp.get("need_password"):
                    upsert_login_state(bare, "telegram", "awaiting_password", ttl_sec=600)
                    return "Нужен пароль 2FA Telegram. Введите пароль (сообщение будет обработано как пароль)."
                clear_login_state(bare, "telegram")
                return "Telegram подключён (MVP). Теперь используйте /chats затем /import all и /sync."
            err = resp.get("error", "unknown")
            if "password" in str(err).lower() or resp.get("need_password"):
                upsert_login_state(bare, "telegram", "awaiting_password", ttl_sec=600)
                return "Нужен пароль 2FA Telegram. Введите пароль."
            return f"Код не принят: {err}. Попробуйте ещё раз или /cancel."
        if step == "awaiting_password":
            password = t
            resp = api_request("POST", "/link/password", {"owner_jid": bare, "provider": "telegram", "password": password})
            if resp.get("ok"):
                clear_login_state(bare, "telegram")
                return "Telegram подключён (MVP). Теперь используйте /chats затем /import all и /sync."
            return f"Пароль не принят: {resp.get('error','unknown')}. Попробуйте ещё раз или /cancel."

        return "Не понял команду. Напишите /help."

    async def on_message(self, msg):
        if msg["type"] not in ("chat", "normal"):
            return
        bare = str(msg["from"].bare).lower()
        if bare == str(self.boundjid.bare).lower():
            return
        if not self.is_allowed(bare):
            self.send_message(mto=bare, mbody="Доступ ограничен (MVP allowlist).", mtype="chat")
            return
        body = msg.get("body") or ""
        if not body:
            return

        if body.startswith("HGKEY1:"):
            peer_pub = body[len("HGKEY1:"):].strip()
            if peer_pub:
                try:
                    serialization.load_der_public_key(b64d(peer_pub))
                    self.save_peer(bare, peer_pub)
                    log("stored peer key", bare)
                except Exception as e:
                    log("bad peer key", bare, repr(e))
                    return
            self.send_message(mto=bare, mbody="HGKEY1:" + self.pub_b64, mtype="chat")
            # continue only if message contains more than key

        text = body
        if body.startswith("HGENC1:"):
            try:
                dec = self.decrypt_from(bare, body)
                if dec is None:
                    self.send_message(mto=bare, mbody="HGKEY1:" + self.pub_b64, mtype="chat")
                    self.send_message(mto=bare, mbody="Не могу расшифровать сообщение. Обновите ключ и повторите.", mtype="chat")
                    return
                text = dec
            except Exception as e:
                log("decrypt failed", bare, repr(e))
                self.send_message(mto=bare, mbody="HGKEY1:" + self.pub_b64, mtype="chat")
                self.send_message(mto=bare, mbody="Ошибка расшифровки. Отправьте сообщение ещё раз.", mtype="chat")
                return

        text = (text or "").strip()
        if not text or text.startswith("HGKEY1:"):
            return
        log("cmd from", bare, ":", text[:120])
        reply = self.handle_cmd(bare, text)
        self.send_text(bare, reply)


async def main() -> None:
    init_db()
    jid, password = load_creds()
    while True:
        xmpp = BridgeBot(jid, password)
        try:
            xmpp.connect((HOST, PORT))
            await xmpp.disconnected
        except Exception as e:
            log("connection loop error:", repr(e))
        log("disconnected, reconnect in 5s")
        await asyncio.sleep(5)


if __name__ == "__main__":
    asyncio.run(main())
