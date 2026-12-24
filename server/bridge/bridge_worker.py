#!/usr/bin/env python3
"""Hydra Bridge relay worker.

Keeps Telegram user sessions online and mirrors messages both ways between
selected Telegram chats and their Hydra MUC rooms:

  Telegram new message -> MUC groupchat (as room participant)
  MUC user message     -> Telegram send_message (as the linked account)

The worker also joins every enabled room mapped in bridge_room_map and
backfills a few recent Telegram messages on first start per chat. Messages are
mirrored as plaintext (no E2EE in rooms); media blobs use the Hydra Android
client format: HGMEDIA1 JSON body + AES-GCM encrypted file on the media server.
"""
from __future__ import annotations

import asyncio
import base64
import collections
import io
import json
import os
import re
import ssl
import time
import urllib.request
from typing import Any

from cryptography.hazmat.primitives.ciphers.aead import AESGCM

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
MEDIA_PREFIX = "HGMEDIA1:"
MEDIA_UPLOAD_URL = os.environ.get("BRIDGE_MEDIA_UPLOAD_URL", "https://hydra.h2onetwork.pro/upload")
MEDIA_TIMEOUT = float(os.environ.get("BRIDGE_MEDIA_TIMEOUT_SEC") or "120")
# Hydra media server rejects files above 100MB; keep encrypted blob under that.
MEDIA_MAX_BYTES = int(os.environ.get("BRIDGE_MAX_MEDIA_BYTES") or str(95 * 1024 * 1024))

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


def sanitize_media_name(name: Any, fallback: str = "file") -> str:
    """Keep only a safe base filename; Telegram/Android names may contain paths."""
    raw = os.path.basename(str(name or "").replace("\\", "/")).strip()
    raw = re.sub(r"[\x00-\x1f\x7f]", "", raw)
    if not raw or raw in (".", ".."):
        return fallback
    return raw[:200]


def media_extension_for_mime(mime: str, kind: str = "file") -> str:
    mime = (mime or "").lower().split(";")[0].strip()
    table = {
        "image/jpeg": ".jpg", "image/png": ".png", "image/webp": ".webp",
        "image/gif": ".gif", "video/mp4": ".mp4", "video/webm": ".webm",
        "video/quicktime": ".mov", "audio/ogg": ".ogg", "audio/opus": ".opus",
        "audio/mpeg": ".mp3", "audio/mp4": ".m4a", "audio/x-m4a": ".m4a",
        "audio/aac": ".aac", "audio/wav": ".wav", "application/pdf": ".pdf",
    }
    if mime in table:
        return table[mime]
    if mime.startswith("image/"):
        return ".jpg"
    if mime.startswith("video/"):
        return ".mp4"
    if mime.startswith("audio/"):
        return ".mp3"
    return {"image": ".jpg", "video": ".mp4", "voice": ".ogg", "audio": ".mp3"}.get(kind, ".bin")


def default_media_name(kind: str, mime: str, prefix: str = "media") -> str:
    ext = media_extension_for_mime(mime, kind)
    return f"{prefix}_{int(time.time() * 1000)}{ext}"


def encrypt_media(plain: bytes) -> tuple[bytes, str]:
    """Match Hydra Android MediaStore.encrypt: IV(12) + AES-256-GCM ciphertext/tag."""
    key = os.urandom(32)
    iv = os.urandom(12)
    blob = iv + AESGCM(key).encrypt(iv, plain, None)
    return blob, base64.b64encode(key).decode("ascii")


def decrypt_media(blob: bytes, key_b64: str) -> bytes:
    """Reverse Hydra Android MediaStore.decrypt."""
    key = base64.b64decode(str(key_b64 or "").strip(), validate=True)
    if len(key) != 32:
        raise ValueError(f"invalid media key length: {len(key)}")
    if len(blob) < 12 + 16:
        raise ValueError("media blob too short")
    iv, ct = blob[:12], blob[12:]
    return AESGCM(key).decrypt(iv, ct, None)


def upload_media_blob(blob: bytes) -> str:
    req = urllib.request.Request(
        MEDIA_UPLOAD_URL, data=blob, method="POST",
        headers={"Content-Type": "application/octet-stream"},
    )
    with urllib.request.urlopen(req, timeout=MEDIA_TIMEOUT) as resp:
        url = resp.read().decode("utf-8", "replace").strip()
    if not url.startswith(("https://", "http://")):
        raise RuntimeError(f"media upload returned unexpected response: {url[:120]!r}")
    return url


def download_media_blob(url: str, max_bytes: int = MEDIA_MAX_BYTES) -> bytes:
    with urllib.request.urlopen(url, timeout=MEDIA_TIMEOUT) as resp:
        chunks: list[bytes] = []
        total = 0
        while True:
            chunk = resp.read(256 * 1024)
            if not chunk:
                break
            total += len(chunk)
            if total > max_bytes:
                raise ValueError(f"media file too large (> {max_bytes} bytes)")
            chunks.append(chunk)
    return b"".join(chunks)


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

    async def resolve_entity(self, external_id: str):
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
        return entity

    async def send_text(self, external_id: str, text: str):
        entity = await self.resolve_entity(external_id)
        return await self.client.send_message(entity, text)

    async def send_media(
        self, external_id: str, kind: str, data: bytes, mime: str,
        name: str, caption: str = "", duration_ms: int = 0,
        width: int = 0, height: int = 0,
    ):
        """Send a Hydra media message (already decrypted) to Telegram."""
        from telethon.tl.types import (
            DocumentAttributeAudio,
            DocumentAttributeFilename,
            DocumentAttributeVideo,
        )
        entity = await self.resolve_entity(external_id)
        kind = (kind or "file").lower()
        if kind not in ("image", "voice", "video", "audio", "file"):
            kind = "file"
        mime = (mime or "application/octet-stream").split(";")[0].strip().lower()
        fname = sanitize_media_name(name, default_media_name(kind, mime))
        if "." not in fname:
            fname += media_extension_for_mime(mime, kind)
        bio = io.BytesIO(data)
        bio.name = fname
        kwargs: dict[str, Any] = {"caption": caption or None, "mime_type": mime or None}
        if kind == "image":
            kwargs["force_document"] = False
        elif kind == "video":
            duration = max(0.0, float(duration_ms or 0) / 1000.0)
            kwargs["attributes"] = [
                DocumentAttributeVideo(
                    duration=duration,
                    w=max(1, int(width or 0)),
                    h=max(1, int(height or 0)),
                    supports_streaming=True,
                ),
                DocumentAttributeFilename(fname),
            ]
            kwargs["supports_streaming"] = True
            kwargs["force_document"] = False
        elif kind == "voice":
            dur = max(0, int(round(float(duration_ms or 0) / 1000.0)))
            is_ogg = ("ogg" in mime or "opus" in mime or fname.lower().endswith((".ogg", ".opus")))
            attrs = [DocumentAttributeFilename(fname)]
            if dur > 0:
                attrs.append(DocumentAttributeAudio(duration=dur, voice=is_ogg))
            kwargs["attributes"] = attrs
            if is_ogg:
                kwargs["voice_note"] = True
            kwargs["force_document"] = False
        elif kind == "audio":
            dur = max(0, int(round(float(duration_ms or 0) / 1000.0)))
            title = fname.rsplit(".", 1)[0] if "." in fname else fname
            kwargs["attributes"] = [
                DocumentAttributeAudio(duration=dur, voice=False, title=title),
                DocumentAttributeFilename(fname),
            ]
            kwargs["force_document"] = False
        else:
            kwargs["force_document"] = True
            kwargs["attributes"] = [DocumentAttributeFilename(fname)]
        return await self.client.send_file(entity, bio, **kwargs)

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
            self.del_event_handler(self_pres_event, _on_groupchat_presence)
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

    def _telegram_media_info(self, msg) -> dict[str, Any] | None:
        """Classify Telegram media into Hydra media kinds (image/voice/video/audio/file)."""
        if msg is None:
            return None
        f = getattr(msg, "file", None)
        mime = str(getattr(f, "mime_type", "") or "").split(";")[0].strip().lower()
        name = getattr(f, "name", None)
        duration = getattr(f, "duration", None) or 0
        width = getattr(f, "width", None) or 0
        height = getattr(f, "height", None) or 0
        mid = getattr(msg, "id", "") or ""
        kind = None
        if getattr(msg, "photo", None):
            kind = "image"
            mime = mime or "image/jpeg"
            name = name or f"photo_{mid}.jpg"
        elif getattr(msg, "video_note", None) or getattr(msg, "gif", None) or getattr(msg, "video", None):
            kind = "video"
            mime = mime or "video/mp4"
            name = name or f"video_{mid}.mp4"
        elif getattr(msg, "voice", None):
            kind = "voice"
            mime = mime or "audio/ogg"
            name = name or f"voice_{mid}.ogg"
        elif getattr(msg, "audio", None):
            kind = "audio"
            mime = mime or "audio/mpeg"
            name = name or f"audio_{mid}.mp3"
        elif getattr(msg, "sticker", None):
            mime = mime or "image/webp"
            name = name or f"sticker_{mid}.webp"
            kind = "image" if mime.startswith("image/") and not str(name).lower().endswith(".tgs") else "file"
        elif getattr(msg, "document", None):
            kind = "file"
            mime = mime or "application/octet-stream"
            name = name or f"file_{mid}.bin"
        if kind is None:
            return None
        try:
            duration_ms = int(float(duration) * 1000) if duration else 0
        except Exception:
            duration_ms = 0
        return {
            "kind": kind,
            "mime": mime,
            "name": sanitize_media_name(name, default_media_name(kind, mime)),
            "duration_ms": duration_ms,
            "width": int(width or 0),
            "height": int(height or 0),
        }

    def _telegram_fallback_text(self, msg) -> str:
        """Readable text for Telegram types that have no downloadable file."""
        try:
            if getattr(msg, "geo", None) is not None:
                geo = msg.geo
                return f"[Геолокация: {getattr(geo, 'lat', '?')}, {getattr(geo, 'long', '?')}]"
            if getattr(msg, "contact", None) is not None:
                c = msg.contact
                first = getattr(c, "first_name", "") or ""
                last = getattr(c, "last_name", "") or ""
                phone = getattr(c, "phone_number", "") or ""
                return f"[Контакт: {' '.join(p for p in (first, last) if p).strip()} {phone}]".strip()
            if getattr(msg, "poll", None) is not None:
                poll = getattr(msg.poll, "poll", None) or msg.poll
                q = getattr(poll, "question", "") or ""
                return f"[Опрос: {q}]" if q else "[Опрос]"
            if getattr(msg, "media", None) is not None:
                return "[Медиа]"
        except Exception:
            pass
        return ""

    async def _telegram_sender_name(self, msg) -> str:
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
        return name

    async def format_telegram_caption(self, msg, mapping: dict[str, Any]) -> str:
        caption = (getattr(msg, "message", None) or "").strip()
        kind = str(mapping.get("external_chat_type") or "").strip().lower()
        if kind not in ("chat", "group", "supergroup"):
            return caption
        name = await self._telegram_sender_name(msg)
        if caption:
            return f"{name}: {caption}" if name else caption
        return name or ""

    async def build_telegram_media_body(
        self, ta: TelegramAccount, msg, mapping: dict[str, Any],
        info: dict[str, Any] | None = None,
    ) -> str | None:
        """Download Telegram media, upload encrypted blob, return HGMEDIA1 body."""
        info = info or self._telegram_media_info(msg)
        if not info:
            return None
        try:
            data = await ta.client.download_media(msg, file=bytes)
        except Exception as e:
            log(f"account {ta.id}: media download failed {getattr(msg, 'id', '')}: {e!r}")
            return None
        if not data:
            log(f"account {ta.id}: media empty for {getattr(msg, 'id', '')}")
            return None
        if isinstance(data, str):
            return None
        data = bytes(data)
        if len(data) > MEDIA_MAX_BYTES:
            log(f"account {ta.id}: media too large ({len(data)} bytes), skipping {getattr(msg, 'id', '')}")
            return None
        try:
            blob, key_b64 = encrypt_media(data)
            url = await asyncio.to_thread(upload_media_blob, blob)
        except Exception as e:
            log(f"account {ta.id}: media upload failed {getattr(msg, 'id', '')}: {e!r}")
            return None
        caption = await self.format_telegram_caption(msg, mapping)
        desc: dict[str, Any] = {
            "v": 1,
            "kind": info["kind"],
            "url": url,
            "key": key_b64,
            "mime": info["mime"],
            "name": info["name"],
            "caption": caption,
            "orig": True,
        }
        if info.get("duration_ms"):
            desc["dur"] = int(info["duration_ms"])
        if info.get("width"):
            desc["w"] = int(info["width"])
        if info.get("height"):
            desc["h"] = int(info["height"])
        log(f"account {ta.id}: media {info['kind']} {getattr(msg, 'id', '')} -> {url} ({len(data)} bytes)")
        return MEDIA_PREFIX + json.dumps(desc, ensure_ascii=False, separators=(",", ":"))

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
            info = self._telegram_media_info(msg)
            fallback = self._telegram_fallback_text(msg) if not text and not info else ""
            if not text and not info and not fallback:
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
            body = None
            if info:
                body = await self.build_telegram_media_body(ta, msg, mapping, info)
            if not body:
                body = await self.format_telegram_body(msg, mapping)
            if body and await self.xmpp.send_room(room, body):
                sent += 1
        if sent:
            log(f"account {ta.id}: backfilled {sent} message(s) into {room}")

    async def format_telegram_body(self, msg, mapping: dict[str, Any]) -> str:
        text = (getattr(msg, "message", None) or "").strip()
        kind = str(mapping.get("external_chat_type") or "").strip().lower()
        if not text:
            text = self._telegram_fallback_text(msg) or "[медиа]"
        if kind not in ("chat", "group", "supergroup"):
            return text
        name = await self._telegram_sender_name(msg)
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
        info = self._telegram_media_info(msg)
        fallback = self._telegram_fallback_text(msg) if not text and not info else ""
        if not text and not info and not fallback:
            return
        suppress_key = text or fallback or "@media"
        if getattr(msg, "out", False) and ta.consume_pending_outbound(ext, suppress_key):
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
        body = None
        if info:
            body = await self.build_telegram_media_body(ta, msg, mapping, info)
        if not body:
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
        if text.startswith(MEDIA_PREFIX):
            await self.handle_xmpp_media_message(room, nick, mapping, ta, text[len(MEDIA_PREFIX):], stanza_id)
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

    async def handle_xmpp_media_message(
        self, room: str, nick: str, mapping: dict[str, Any], ta: TelegramAccount,
        raw_json: str, stanza_id: str = "",
    ) -> None:
        try:
            payload = json.loads(raw_json)
        except Exception as e:
            log(f"XMPP media parse failed ({room}): {e!r}")
            return
        if not isinstance(payload, dict):
            return
        aid = ta.id
        ext = str(mapping.get("external_chat_id") or "").strip()
        items = payload.get("items")
        if isinstance(items, list) and items:
            entries = items
        else:
            entries = [payload]
        base_caption = str(payload.get("caption") or "").strip()
        sent = 0
        for idx, item in enumerate(entries):
            if not isinstance(item, dict):
                continue
            kind = str(item.get("kind") or payload.get("kind") or "file").lower()
            if kind not in ("image", "voice", "video", "audio", "file"):
                kind = "file"
            url = str(item.get("url") or "").strip()
            key_b64 = str(item.get("key") or "").strip()
            if not url or not key_b64:
                log(f"XMPP media missing url/key ({room})")
                continue
            if url.startswith("/"):
                url = "https://hydrachat.online" + url
            mime = str(item.get("mime") or "application/octet-stream").split(";")[0].strip().lower()
            name = sanitize_media_name(item.get("name"), default_media_name(kind, mime))
            item_caption = str(item.get("caption") or "").strip()
            if idx == 0:
                caption = item_caption or base_caption
            else:
                caption = item_caption if (item_caption and item_caption != base_caption) else ""
            try:
                duration_ms = int(float(item.get("dur") or 0))
            except Exception:
                duration_ms = 0
            try:
                width = int(float(item.get("w") or 0))
                height = int(float(item.get("h") or 0))
            except Exception:
                width = height = 0
            try:
                blob = await asyncio.to_thread(download_media_blob, url)
                data = decrypt_media(blob, key_b64)
            except Exception as e:
                log(f"XMPP->Telegram media fetch/decrypt failed ({room}): {e!r}")
                continue
            if len(data) > MEDIA_MAX_BYTES:
                log(f"XMPP->Telegram media too large ({len(data)} bytes), skipping ({room})")
                continue
            ta.note_pending_outbound(ext, caption or "@media")
            try:
                msg = await ta.send_media(
                    ext, kind, data, mime, name, caption,
                    duration_ms=duration_ms, width=width, height=height,
                )
            except Exception as e:
                log(f"XMPP->Telegram media send failed ({room} -> {ext}): {e!r}")
                continue
            try:
                record_message(
                    aid, ext, str(getattr(msg, "id", "") or ""), "out",
                    xmpp_id=stanza_id, sender_external=str(getattr(msg, "sender_id", "") or ""),
                )
            except Exception:
                pass
            sent += 1
            log(f"XMPP->Telegram {room} -> {ext}: media {kind} message {getattr(msg, 'id', '')} (from {nick or '?'})")
        if sent:
            log(f"XMPP->Telegram {room}: sent {sent} media item(s)")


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
