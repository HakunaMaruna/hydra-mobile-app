#!/usr/bin/env python3
"""Hydra Bridge relay worker.

Keeps Telegram user sessions online and mirrors messages both ways between
selected Telegram chats and their Hydra MUC rooms:

  Telegram new message -> MUC groupchat (as room participant)
  MUC user message     -> Telegram send_message (as the linked account)

The worker also joins every enabled room mapped in bridge_room_map and
backfills a few recent Telegram messages on first start per chat. It is
best-effort MVP: text messages only, no E2EE, no media upload yet.
"""
from __future__ import annotations

import asyncio
import base64
import collections
import os
import ssl
import time
from typing import Any

import slixmpp
from slixmpp import JID
from slixmpp.xmlstream import ET

BASE_DIR = os.environ.get("HG_BRIDGE_DIR", "/opt/hydra-bridge")
CREDS_FILE = os.path.join(BASE_DIR, "creds.txt")
HOST = os.environ.get("HG_XMPP_HOST", "127.0.0.1")
PORT = int(os.environ.get("HG_XMPP_PORT", "5222"))
DOMAIN = os.environ.get("HG_XMPP_DOMAIN", "localhost")
NICK = (os.environ.get("HG_BRIDGE_RELAY_NICK") or "telegram").strip() or "telegram"
BACKFILL_LIMIT = int(os.environ.get("BRIDGE_BACKFILL_LIMIT") or "10")
RELOAD_INTERVAL = float(os.environ.get("BRIDGE_RELOAD_INTERVAL_SEC") or "5")
OUTBOUND_SUPPRESS_TTL = 120.0

from bridge_crypto import decrypt_text
from bridge_db import (
    get_session,
    init_db,
    list_active_accounts,
    list_enabled_mappings_for_active_accounts,
    record_message,
    set_room_avatar,
    set_room_title,
)
from tg_client import TelegramBridgeClient, TgClientError


def log(*args: Any) -> None:
    print("[bridge-worker]", *args, flush=True)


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


class TelegramAccount:
    """One connected Telethon client for an active bridge account."""

    def __init__(self, acc: dict[str, Any], relay: "BridgeRelay"):
        self.acc = acc
        self.id = int(acc["id"])
        self.owner_jid = str(acc.get("owner_jid") or "")
        self.relay = relay
        self.wrapper: TelegramBridgeClient | None = None
        self.client = None
        self.ready = False
        self.entities: dict[str, Any] = {}
        self.chat_id_to_external: dict[int, str] = {}
        # external_chat_id -> deque of (text, expires_at) for messages sent from Hydra
        self.pending_outbound: dict[str, collections.deque] = collections.defaultdict(collections.deque)
        self._handler = None

    async def start(self) -> bool:
        sess = get_session(self.id)
        if not sess:
            log(f"account {self.id}: session missing, skipping")
            return False
        try:
            session_string = decrypt_text(sess["enc_blob"], sess["nonce"])
            self.wrapper = TelegramBridgeClient(session_string=session_string)
            self.client = self.wrapper._ensure_real_client()
            await self.client.connect()
            if not await self.client.is_user_authorized():
                log(f"account {self.id}: session is not authorized")
                await self.client.disconnect()
                return False
            from telethon import events  # lazy import keeps mock/test environments usable
            self._handler = self._on_new_message
            self.client.add_event_handler(self._handler, events.NewMessage())
            await self._load_entities()
            self.ready = True
            name = self.acc.get("external_name") or self.acc.get("external_user_id") or ""
            log(f"account {self.id}: Telegram connected ({name})")
            return True
        except Exception as e:
            log(f"account {self.id}: Telegram start failed: {e!r}")
            await self.stop()
            return False

    async def stop(self) -> None:
        self.ready = False
        if self.client is not None:
            try:
                if self._handler is not None:
                    self.client.remove_event_handler(self._handler)
            except Exception:
                pass
            try:
                await self.client.disconnect()
            except Exception:
                pass
        self.client = None
        self.wrapper = None

    async def _load_entities(self) -> None:
        from telethon import utils
        try:
            async for d in self.client.iter_dialogs(limit=300):
                entity = d.entity
                ext = str(getattr(entity, "id", ""))
                if not ext:
                    continue
                self.entities[ext] = entity
                try:
                    self.chat_id_to_external[int(utils.get_peer_id(entity))] = ext
                except Exception:
                    pass
        except Exception as e:
            log(f"account {self.id}: load dialogs failed: {e!r}")

    async def resolve_external(self, event) -> str:
        chat_id = getattr(event, "chat_id", None)
        if chat_id is not None:
            ext = self.chat_id_to_external.get(int(chat_id))
            if ext:
                return ext
        try:
            entity = await event.get_chat()
            ext = str(getattr(entity, "id", "") or "")
            if ext:
                self.entities[ext] = entity
            return ext
        except Exception:
            return ""

    def note_pending_outbound(self, external_id: str, text: str) -> None:
        dq = self.pending_outbound[str(external_id)]
        dq.append((text.strip(), time.time() + OUTBOUND_SUPPRESS_TTL))

    def consume_pending_outbound(self, external_id: str, text: str) -> bool:
        dq = self.pending_outbound.get(str(external_id))
        if not dq:
            return False
        now = time.time()
        text = text.strip()
        while dq and dq[0][1] < now:
            dq.popleft()
        for i, (pending_text, _exp) in enumerate(dq):
            if pending_text == text:
                del dq[i]
                return True
        return False

    async def send_text(self, external_id: str, text: str):
        entity = self.entities.get(str(external_id))
        if entity is None:
            try:
                entity = await self.client.get_entity(int(external_id))
                self.entities[str(external_id)] = entity
            except Exception:
                await self._load_entities()
                entity = self.entities.get(str(external_id))
        if entity is None:
            raise TgClientError(f"telegram_entity_not_found:{external_id}")
        return await self.client.send_message(entity, text)

    async def _on_new_message(self, event) -> None:
        try:
            await self.relay.handle_telegram_message(self, event)
        except Exception as e:
            log(f"account {self.id}: telegram message relay failed: {e!r}")


class XmppRelay(slixmpp.ClientXMPP):
    """XMPP connection used for MUC joins and relay messages."""

    def __init__(self, jid: str, password: str, relay: "BridgeRelay"):
        super().__init__(jid, password)
        # XMPP подключается по loopback к ejabberd, сертификат выписан на домен,
        # поэтому не проверяем hostname для локального соединения.
        self.ssl_context.check_hostname = False
        self.ssl_context.verify_mode = ssl.CERT_NONE
        self.relay = relay
        self.joined: set[str] = set()
        self.ready = asyncio.Event()
        self.register_plugin("xep_0045")
        self.add_event_handler("session_start", self.on_start)
        self.add_event_handler("disconnected", self.on_disconnected)
        self.add_event_handler("groupchat_message", self.on_groupchat_message)

    async def on_start(self, event=None):
        self.send_presence()
        self.ready.set()
        log("XMPP connected as", str(self.boundjid))
        if self.relay is not None:
            asyncio.ensure_future(self.relay.safe_reload())

    def on_disconnected(self, event=None):
        self.ready.clear()
        self.joined.clear()
        log("XMPP disconnected")

    async def join_room(self, room_jid: str) -> bool:
        if not self.ready.is_set():
            return False
        room = room_jid.strip().lower()
        if room in self.joined:
            return True
        loop = asyncio.get_running_loop()
        result: asyncio.Future = loop.create_future()

        def _on_presence(pres):
            if not result.done():
                result.set_result(pres)

        def _on_groupchat_presence(pres):
            # xep_0045 не эмитит muc::...::self-presence, если комната не
            # прошла его внутреннюю проверку, поэтому ловим общее событие
            # groupchat_presence и ищем своё присутствие по status 110.
            if str(pres["from"].bare).lower() != room:
                return
            if pres["type"] == "error":
                _on_presence(pres)
                return
            if 110 in pres["muc"]["status_codes"]:
                _on_presence(pres)

        self_pres_event = "groupchat_presence"
        error_event = "muc::%s::presence-error" % room
        self.add_event_handler(self_pres_event, _on_groupchat_presence)
        self.add_event_handler(error_event, _on_presence)
        muc_plugin = self.plugin["xep_0045"]
        muc_plugin.rooms[JID(room)] = {}
        muc_plugin.our_nicks[JID(room)] = NICK
        try:
            # join_muc_wait в slixmpp 1.8.5 зависает на ожидании темы комнаты,
            # поэтому отправляем presence входа вручную и ждём только своё
            # присутствие (status 110) либо ошибку MUC.
            stanza = self.make_presence(pto="%s/%s" % (room, NICK))
            stanza.enable("muc_join")
            stanza.send()
            pres = await asyncio.wait_for(result, timeout=15)
            if pres["type"] == "error":
                log("join MUC error", room, pres["error"]["condition"])
                return False
            self.joined.add(room)
            log("joined MUC", room, "as", NICK)
            return True
        except Exception as e:
            log("join MUC failed", room, repr(e))
            return False
        finally:
            self.del_event_handler(self_pres_event, _on_presence)
            self.del_event_handler(error_event, _on_presence)

    async def set_room_vcard_photo(self, room_jid: str, photo_bytes: bytes | None) -> bool:
        """Publish/clear MUC room vCard-temp PHOTO (owner-only on ejabberd)."""
        if not self.ready.is_set():
            return False
        room = room_jid.strip().lower()
        try:
            iq = self.make_iq_set(ito=room)
            vcard = ET.Element("{vcard-temp}vCard")
            if photo_bytes:
                photo = ET.SubElement(vcard, "{vcard-temp}PHOTO")
                ptype = ET.SubElement(photo, "{vcard-temp}TYPE")
                ptype.text = "image/jpeg"
                binval = ET.SubElement(photo, "{vcard-temp}BINVAL")
                binval.text = base64.b64encode(photo_bytes).decode("ascii")
            iq.append(vcard)
            res = await asyncio.wait_for(iq.send(), timeout=15)
            ok = str(res["type"]) == "result"
            if not ok:
                log("room vcard set failed", room, str(res["type"]))
            return ok
        except Exception as e:
            log("room vcard set failed", room, repr(e))
            return False

    async def send_room(self, room_jid: str, body: str) -> bool:
        if not self.ready.is_set():
            return False
        room = room_jid.strip().lower()
        if room not in self.joined:
            await self.join_room(room)
        if room not in self.joined:
            return False
        try:
            self.send_message(mto=room, mbody=body, mtype="groupchat")
            return True
        except Exception as e:
            log("send MUC failed", room, repr(e))
            return False

    def on_groupchat_message(self, msg):
        # History replayed by the room on join carries <delay>; never relay it back.
        if msg.xml.find("{urn:xmpp:delay}delay") is not None:
            return
        room = str(msg["from"].bare or "").lower()
        try:
            nick = str(msg["mucnick"] or "")
        except Exception:
            nick = ""
        if nick == NICK:
            return  # own echoed message
        body = (msg.get("body") or "").strip()
        if not body:
            return
        stanza_id = str(msg.get("id") or "")
        if self.relay is not None:
            asyncio.ensure_future(self.relay.handle_xmpp_message(room, nick, body, stanza_id))


class BridgeRelay:
    def __init__(self):
        self.xmpp: XmppRelay | None = None
        self.accounts: dict[int, TelegramAccount] = {}
        self.room_map: dict[str, dict[str, Any]] = {}
        self.mappings_by_account: dict[int, list[dict[str, Any]]] = collections.defaultdict(list)
        self.backfilled: set[tuple[int, str]] = set()
        self._reload_lock = asyncio.Lock()

    async def safe_reload(self) -> None:
        try:
            await self.reload()
        except Exception as e:
            log("reload failed:", repr(e))

    async def reload(self) -> None:
        async with self._reload_lock:
            accounts = list_active_accounts()
            mappings = list_enabled_mappings_for_active_accounts()
            by_account: dict[int, list[dict[str, Any]]] = collections.defaultdict(list)
            room_map: dict[str, dict[str, Any]] = {}
            for m in mappings:
                aid = int(m["account_id"])
                by_account[aid].append(m)
                room_map[str(m["room_jid"]).strip().lower()] = m

            active_telegram_ids = {
                int(a["id"]) for a in accounts if str(a.get("provider") or "") == "telegram"
            }
            # Stop accounts that are no longer active / were disconnected.
            for aid in list(self.accounts):
                if aid not in active_telegram_ids:
                    log(f"account {aid}: stopping (not active)")
                    await self.accounts.pop(aid).stop()
                    for key in [k for k in self.backfilled if k[0] == aid]:
                        self.backfilled.discard(key)

            self.room_map = room_map
            self.mappings_by_account = by_account

            xmpp = self.xmpp
            if xmpp is not None and xmpp.ready.is_set():
                for room in room_map:
                    if room not in xmpp.joined:
                        await xmpp.join_room(room)

            # Ensure Telegram clients are connected.
            for acc in accounts:
                if str(acc.get("provider") or "") != "telegram":
                    continue
                aid = int(acc["id"])
                if aid in self.accounts:
                    continue
                ta = TelegramAccount(acc, self)
                if await ta.start():
                    self.accounts[aid] = ta

            # Keep room titles and photos in sync with Telegram (same name/avatar).
            if xmpp is not None and xmpp.ready.is_set():
                for aid, ta in list(self.accounts.items()):
                    if not ta.ready:
                        continue
                    for m in by_account.get(aid, []):
                        room = str(m.get("room_jid") or "").strip().lower()
                        if room not in xmpp.joined:
                            continue
                        try:
                            await self.sync_room_metadata(ta, m)
                        except Exception as e:
                            log(f"account {aid}: metadata {m.get('external_chat_id')} failed: {e!r}")

            # Backfill recent messages once per chat after room join + account ready.
            if xmpp is not None and xmpp.ready.is_set() and BACKFILL_LIMIT > 0:
                for aid, ta in list(self.accounts.items()):
                    if not ta.ready:
                        continue
                    for m in by_account.get(aid, []):
                        room = str(m.get("room_jid") or "").strip().lower()
                        ext = str(m.get("external_chat_id") or "").strip()
                        key = (aid, ext)
                        if not ext or key in self.backfilled:
                            continue
                        if room not in xmpp.joined:
                            continue
                        self.backfilled.add(key)
                        try:
                            await self.backfill(ta, m)
                        except Exception as e:
                            log(f"account {aid}: backfill {ext} failed: {e!r}")

    @staticmethod
    def _entity_title(entity: Any) -> str:
        title = getattr(entity, "title", None)
        if title:
            return str(title).strip()
        parts = [getattr(entity, "first_name", "") or "", getattr(entity, "last_name", "") or ""]
        name = " ".join(p for p in parts if p).strip()
        if name:
            return name
        return str(getattr(entity, "username", "") or getattr(entity, "id", "") or "").strip()

    async def sync_room_metadata(self, ta: TelegramAccount, mapping: dict[str, Any]) -> None:
        """Mirror Telegram chat title and profile photo into the MUC room."""
        ext = str(mapping.get("external_chat_id") or "").strip()
        room = str(mapping.get("room_jid") or "").strip().lower()
        entity = ta.entities.get(ext)
        if entity is None or not room:
            return
        title = self._entity_title(entity)
        if title and title != str(mapping.get("title") or ""):
            try:
                from bridge_xmpp import ensure_muc_room
                await asyncio.to_thread(ensure_muc_room, room, ta.owner_jid, title)
                set_room_title(ta.id, ext, title)
                mapping["title"] = title
                log(f"account {ta.id}: room title updated {ext}: {title!r}")
            except Exception as e:
                log(f"account {ta.id}: room title update failed {ext}: {e!r}")

        photo = getattr(entity, "photo", None)
        photo_id = getattr(photo, "photo_id", None) if photo is not None else None
        marker = f"tg:{photo_id}" if photo_id else "tg:none"
        if marker == str(mapping.get("avatar_url") or ""):
            return
        data: bytes | None = None
        if photo_id:
            try:
                data = await ta.client.download_profile_photo(entity, file=bytes, download_big=False)
            except Exception as e:
                log(f"account {ta.id}: photo download failed {ext}: {e!r}")
                return
            if not data:
                log(f"account {ta.id}: empty photo for {ext}, will retry")
                return
        if await self.xmpp.set_room_vcard_photo(room, data):
            set_room_avatar(ta.id, ext, marker)
            mapping["avatar_url"] = marker
            log(f"account {ta.id}: room photo updated {ext} bytes={len(data) if data else 0}")

    async def backfill(self, ta: TelegramAccount, mapping: dict[str, Any]) -> None:
        ext = str(mapping.get("external_chat_id") or "").strip()
        room = str(mapping.get("room_jid") or "").strip().lower()
        entity = ta.entities.get(ext)
        if entity is None:
            return
        messages = await ta.client.get_messages(entity, limit=max(1, BACKFILL_LIMIT))
        sent = 0
        for msg in reversed(list(messages or [])):
            if msg is None:
                continue
            text = (getattr(msg, "message", None) or "").strip()
            if not text:
                continue
            ts = None
            try:
                if getattr(msg, "date", None):
                    ts = int(msg.date.timestamp())
            except Exception:
                ts = None
            if not record_message(
                ta.id, ext, str(msg.id), "in",
                sender_external=str(getattr(msg, "sender_id", "") or ""), ts=ts,
            ):
                continue
            body = await self.format_telegram_body(msg, mapping)
            if await self.xmpp.send_room(room, body):
                sent += 1
        if sent:
            log(f"account {ta.id}: backfilled {sent} message(s) into {room}")

    async def format_telegram_body(self, msg, mapping: dict[str, Any]) -> str:
        text = (getattr(msg, "message", None) or "").strip()
        kind = str(mapping.get("external_chat_type") or "").strip().lower()
        if kind not in ("chat", "group", "supergroup"):
            return text if text else "[медиа]"
        sender = getattr(msg, "sender", None)
        if sender is None:
            try:
                sender = await msg.get_sender()
            except Exception:
                sender = None
        name = ""
        if sender is not None:
            parts = [getattr(sender, "first_name", "") or "", getattr(sender, "last_name", "") or ""]
            name = " ".join(p for p in parts if p).strip()
            if not name:
                name = str(getattr(sender, "title", "") or getattr(sender, "username", "") or "")
        if not name:
            name = str(getattr(msg, "sender_id", "") or "")
        if not text:
            text = "[медиа]"
        return f"{name}: {text}" if name else text

    async def handle_telegram_message(self, ta: TelegramAccount, event) -> None:
        msg = event.message
        if msg is None:
            return
        ext = await ta.resolve_external(event)
        if not ext:
            return
        mapping = None
        for m in self.mappings_by_account.get(ta.id, []):
            if str(m.get("external_chat_id") or "") == ext:
                mapping = m
                break
        if mapping is None:
            return  # chat not selected for bridge
        text = (getattr(msg, "message", None) or "").strip()
        if not text:
            return
        if getattr(msg, "out", False) and ta.consume_pending_outbound(ext, text):
            # Message was sent by this relay from Hydra; already mirrored.
            return
        ts = None
        try:
            if getattr(msg, "date", None):
                ts = int(msg.date.timestamp())
        except Exception:
            ts = None
        if not record_message(
            ta.id, ext, str(msg.id), "in",
            sender_external=str(getattr(msg, "sender_id", "") or ""), ts=ts,
        ):
            return
        body = await self.format_telegram_body(msg, mapping)
        room = str(mapping.get("room_jid") or "").strip().lower()
        await self.xmpp.send_room(room, body)

    async def handle_xmpp_message(self, room: str, nick: str, body: str, stanza_id: str = "") -> None:
        mapping = self.room_map.get(room)
        if not mapping:
            return
        aid = int(mapping.get("account_id") or 0)
        ta = self.accounts.get(aid)
        if ta is None or not ta.ready:
            log(f"XMPP message for {room} ignored: Telegram account {aid} is not ready")
            return
        ext = str(mapping.get("external_chat_id") or "").strip()
        text = body.strip()
        if not ext or not text:
            return
        ta.note_pending_outbound(ext, text)
        try:
            msg = await ta.send_text(ext, text)
        except Exception as e:
            log(f"XMPP->Telegram failed ({room} -> {ext}): {e!r}")
            return
        try:
            record_message(
                aid, ext, str(getattr(msg, "id", "") or ""), "out",
                xmpp_id=stanza_id, sender_external=str(getattr(msg, "sender_id", "") or ""),
            )
        except Exception:
            pass
        log(f"XMPP->Telegram {room} -> {ext}: message {getattr(msg, 'id', '')} (from {nick or '?'})")


async def main() -> None:
    init_db()
    jid, password = load_creds()
    jid_full = jid if "/" in jid else f"{jid}/relay"
    relay = BridgeRelay()

    async def reload_loop():
        while True:
            await relay.safe_reload()
            await asyncio.sleep(max(1.0, RELOAD_INTERVAL))

    asyncio.ensure_future(reload_loop())
    while True:
        xmpp = XmppRelay(jid_full, password, relay)
        relay.xmpp = xmpp
        try:
            xmpp.connect((HOST, PORT))
            await xmpp.disconnected
        except Exception as e:
            log("XMPP connection loop error:", repr(e))
        relay.xmpp = None
        log("XMPP disconnected, reconnect in 5s")
        await asyncio.sleep(5)


if __name__ == "__main__":
    asyncio.run(main())
