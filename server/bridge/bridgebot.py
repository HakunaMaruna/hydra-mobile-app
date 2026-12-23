#!/usr/bin/env python3
"""Hydra BridgeBot: control plane for external messenger bridges.

MVP skeleton: no real Telegram MTProto sync yet.
Commands are handled over XMPP (same server, loopback), with optional
HGKEY1/HGENC1 encryption like other Hydra bots.

Commands:
  /start, /help
  /connect telegram
  /status
  /cancel
  /disconnect [telegram]
"""
from __future__ import annotations

import asyncio
import base64
import hashlib
import json
import os
import ssl
import threading
import time
from typing import Any

import slixmpp
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

from bridge_db import (
    clear_login_state,
    get_login_state,
    init_db,
    list_accounts,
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

HELP = (
    "BridgeBot (MVP skeleton)\n\n"
    "Команды:\n"
    "/connect telegram — начать подключение Telegram (пока каркас, без реального MTProto)\n"
    "/status — статус подключений\n"
    "/disconnect [telegram] — отключить мост (skeleton: помечает аккаунты disabled)\n"
    "/cancel — отменить текущий шаг\n"
    "/help — помощь\n\n"
    "Важно: мостовые комнаты будут без сквозного E2EE. Сессии хранятся на сервере в зашифрованном виде."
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
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(data, f, ensure_ascii=False, indent=2)
    os.replace(tmp, path)


def load_creds() -> tuple[str, str]:
    # creds.txt format: jid<TAB>password or jid:password (first line)
    with open(CREDS_FILE, "r", encoding="utf-8") as f:
        line = f.read().strip().splitlines()[0].strip()
    if "\t" in line:
        jid, pwd = line.split("\t", 1)
    elif ":" in line:
        jid, pwd = line.split(":", 1)
    else:
        raise RuntimeError("Invalid creds.txt format")
    return jid.strip(), pwd.strip()


class BridgeBot(slixmpp.ClientXMPP):
    def __init__(self, jid: str, password: str):
        super().__init__(jid, password)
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
            os.makedirs(os.path.dirname(KEYS_FILE), exist_ok=True)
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
        key = self.shared_key(bare)
        pt = AESGCM(key).decrypt(raw[:12], raw[12:], None)
        return pt.decode("utf-8", errors="replace")

    def send_text(self, bare: str, text: str) -> None:
        body = self.encrypt_for(bare, text)
        if body is None:
            # No secure session yet: send key + plain help hint.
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
            clear_login_state(bare, "telegram")
            return "Ок, текущий шаг подключения отменён."
        if low.startswith("/connect"):
            parts = t.split()
            provider = parts[1].lower() if len(parts) > 1 else "telegram"
            if provider != "telegram":
                return "Пока поддерживается только Telegram (MVP). Для Matrix/WhatsApp — позже."
            upsert_login_state(bare, "telegram", "awaiting_phone", ttl_sec=600)
            return (
                "Подключение Telegram (MVP skeleton).\n\n"
                "Сейчас это каркас: реальный MTProto login (номер→код→2FA) будет подключён на следующем этапе.\n"
                "Уже готово: бот, БД, state machine, /status, /disconnect.\n\n"
                "Следующий этап: ввод номера телефона и авторизация через мост."
            )
        if low.startswith("/disconnect"):
            parts = t.split()
            provider = parts[1].lower() if len(parts) > 1 else "telegram"
            changed = 0
            for acc in list_accounts(bare):
                if provider and acc.get("provider") != provider:
                    continue
                set_account_status(int(acc["id"]), "disabled")
                changed += 1
            clear_login_state(bare, provider)
            return f"Отключение принято ({provider}). Аккаунтов помечено disabled: {changed}. Реальный logout/wipe сессии будет на этапе data-plane."
        if low in ("/status", "status"):
            st = status_summary(bare)
            accounts = list_accounts(bare)
            login = get_login_state(bare, "telegram")
            lines = [
                "Статус моста (skeleton):",
                f"Владелец: {bare}",
                f"Аккаунтов: {st['total_accounts']}",
            ]
            if login:
                lines.append(f"Telegram login state: {login.get('step')} (до {time.strftime('%H:%M:%S UTC', time.gmtime(int(login['expires_at'])))})")
            else:
                lines.append("Telegram login state: нет активного подключения")
            if accounts:
                lines.append("Аккаунты:")
                for a in accounts[:10]:
                    lines.append(f"- #{a['id']} {a['provider']} status={a['status']} {a.get('external_name') or a.get('external_user_id') or ''}".strip())
            else:
                lines.append("Аккаунты: пока нет")
            lines.append("\nМини-приложение как точка входа будет оформлено на этапе UI (иконки Telegram/наши, скриншоты, описание).")
            return "\n".join(lines)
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

        # Key exchange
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
            # reply with our key if peer doesn't have it
            self.send_message(mto=bare, mbody="HGKEY1:" + self.pub_b64, mtype="chat")
            # don't return; some clients send key as standalone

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
