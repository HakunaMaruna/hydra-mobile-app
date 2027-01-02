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
import uuid
from datetime import datetime, timezone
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
# Hydra-internal control bodies that the worker must never forward to Telegram
# as plain chat text. Supported ones are handled explicitly before this check;
# this catches the rest (polls, votes, views, reposts, channel/OMEMO config,
# clears, calls, key exchange). HGMEDIA1 is handled separately as media.
HG_CONTROL_RE = re.compile(r"^HG[A-Z0-9]{2,}(?::|\n)")
MEDIA_PREFIX = "HGMEDIA1:"
MEDIA_UPLOAD_URL = os.environ.get("BRIDGE_MEDIA_UPLOAD_URL", "https://hydra.h2onetwork.pro/upload")
MEDIA_TIMEOUT = float(os.environ.get("BRIDGE_MEDIA_TIMEOUT_SEC") or "120")
# Hydra media server rejects files above 100MB; keep encrypted blob under that.
MEDIA_MAX_BYTES = int(os.environ.get("BRIDGE_MAX_MEDIA_BYTES") or str(95 * 1024 * 1024))

from bridge_crypto import decrypt_text
from bridge_db import (
    get_external_msg_id_by_xmpp,
    get_latest_outgoing_xmpp_id_up_to,
    get_session,
    get_xmpp_id_by_external,
    has_message,
    init_db,
    list_active_accounts,
    list_enabled_mappings_for_active_accounts,
    list_push_endpoints,
    record_message,
    set_room_avatar,
    set_room_title,
)
from tg_client import TelegramBridgeClient, TgClientError
try:
    from matrix_client import MatrixBridgeClient, MatrixBridgeError, MatrixAuthError
except Exception:  # pragma: no cover
    MatrixBridgeClient = None  # type: ignore
    MatrixBridgeError = Exception  # type: ignore
    MatrixAuthError = Exception  # type: ignore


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
        self._handlers: list[tuple[Any, Any]] = []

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
            from telethon.tl.types import UpdateMessageReactions
            self._handlers = [
                (self._on_new_message, events.NewMessage()),
                (self._on_edited_message, events.MessageEdited()),
                (self._on_deleted_messages, events.MessageDeleted()),
                (self._on_reactions, events.Raw(types=[UpdateMessageReactions])),
                # Telegram read receipts for our outgoing messages (outbox).
                (self._on_message_read, events.MessageRead(inbox=False)),
            ]
            for callback, event_builder in self._handlers:
                self.client.add_event_handler(callback, event_builder)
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
            for callback, _event_builder in self._handlers:
                try:
                    self.client.remove_event_handler(callback)
                except Exception:
                    pass
            self._handlers = []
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

    def discard_pending_outbound(self, external_id: str, text: str) -> None:
        """Drop a pending marker when the Hydra->Telegram send itself failed."""
        dq = self.pending_outbound.get(str(external_id))
        if not dq:
            return
        text = text.strip()
        now = time.time()
        while dq and dq[0][1] < now:
            dq.popleft()
        for i, (pending_text, _exp) in enumerate(dq):
            if pending_text == text:
                del dq[i]
                return

    async def resolve_external_from_peer(self, peer: Any) -> str:
        """Map a Telethon Peer object (reaction/read update) to external chat id."""
        if peer is None:
            return ""
        from telethon import utils
        try:
            chat_id = int(utils.get_peer_id(peer))
        except Exception:
            return ""
        return self.resolve_external_from_chat_id(chat_id)

    def resolve_external_from_chat_id(self, chat_id: Any) -> str:
        try:
            cid = int(chat_id)
        except Exception:
            return ""
        ext = self.chat_id_to_external.get(cid)
        if ext:
            return ext
        if not self.entities:
            return ""
        from telethon import utils
        for cached_ext, entity in self.entities.items():
            try:
                if int(utils.get_peer_id(entity)) == cid:
                    self.chat_id_to_external[cid] = cached_ext
                    return cached_ext
            except Exception:
                continue
        return ""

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

    async def send_text(self, external_id: str, text: str, reply_to: int | None = None):
        entity = await self.resolve_entity(external_id)
        if reply_to:
            return await self.client.send_message(entity, text, reply_to=int(reply_to))
        return await self.client.send_message(entity, text)

    async def send_poll(
        self, external_id: str, question: str, options: list[str],
        multiple: bool = False, reply_to: int | None = None,
    ):
        """Send a native Telegram poll (Hydra HGPOLL1 -> InputMediaPoll)."""
        entity = await self.resolve_entity(external_id)
        if self.mock:
            from types import SimpleNamespace
            return SimpleNamespace(id=f"mock-poll-{uuid.uuid4().hex[:8]}")
        from telethon.tl.types import InputMediaPoll, Poll, PollAnswer, TextWithEntities
        answers = []
        for idx, opt in enumerate(options[:10]):
            answers.append(PollAnswer(
                text=TextWithEntities(text=str(opt), entities=[]),
                option=str(idx).encode("ascii"),
            ))
        poll = Poll(
            id=0,
            question=TextWithEntities(text=str(question), entities=[]),
            answers=answers,
            hash=0,
            multiple_choice=bool(multiple),
            quiz=False,
        )
        media = InputMediaPoll(poll=poll)
        if reply_to:
            return await self.client.send_message(entity, file=media, reply_to=int(reply_to))
        return await self.client.send_message(entity, file=media)

    async def vote_poll(self, external_id: str, message_id: int, options: list[int]):
        """Vote in a Telegram poll; options are zero-based answer indices."""
        if self.mock:
            return {"ok": True, "mock": True, "message_id": int(message_id), "options": options}
        entity = await self.resolve_entity(external_id)
        from telethon.tl.functions.messages import SendVoteRequest
        await self.client(SendVoteRequest(
            peer=entity,
            msg_id=int(message_id),
            options=[str(i).encode("ascii") for i in options],
        ))
        return {"ok": True, "message_id": int(message_id), "options": options}

    async def send_media(
        self, external_id: str, kind: str, data: bytes, mime: str,
        name: str, caption: str = "", duration_ms: int = 0,
        width: int = 0, height: int = 0, reply_to: int | None = None,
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
        if reply_to:
            kwargs["reply_to"] = int(reply_to)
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

    async def _on_edited_message(self, event) -> None:
        try:
            await self.relay.handle_telegram_edited(self, event)
        except Exception as e:
            log(f"account {self.id}: telegram edit relay failed: {e!r}")

    async def _on_deleted_messages(self, event) -> None:
        try:
            await self.relay.handle_telegram_deleted(self, event)
        except Exception as e:
            log(f"account {self.id}: telegram delete relay failed: {e!r}")

    async def _on_reactions(self, event) -> None:
        try:
            await self.relay.handle_telegram_reactions(self, event)
        except Exception as e:
            log(f"account {self.id}: telegram reaction relay failed: {e!r}")

    async def _on_message_read(self, event) -> None:
        try:
            await self.relay.handle_telegram_read(self, event)
        except Exception as e:
            log(f"account {self.id}: telegram read relay failed: {e!r}")


class MatrixAccount:
    """One active Matrix bridge account driven via Client-Server API."""

    def __init__(self, acc: dict[str, Any], relay: "BridgeRelay"):
        self.acc = acc
        self.id = int(acc["id"])
        self.owner_jid = str(acc.get("owner_jid") or "")
        self.relay = relay
        self.client: Any = None
        self.ready = False
        self.since = ""
        self.member_names: dict[str, dict[str, str]] = {}
        self.last_sync = 0.0

    async def start(self) -> bool:
        if MatrixBridgeClient is None:
            return False
        sess = get_session(self.id)
        if not sess:
            log(f"account {self.id}: matrix session missing, skipping")
            return False
        try:
            sess_dict = json.loads(decrypt_text(sess["enc_blob"], sess["nonce"]))
            self.client = MatrixBridgeClient(sess_dict)
            info = await self.client.get_account_info()
            if not info.get("ok"):
                log(f"account {self.id}: matrix not authorized: {info.get('error')}")
                return False
            self.ready = True
            log(f"account {self.id}: Matrix connected ({self.acc.get('external_user_id') or info.get('user_id')})")
            return True
        except Exception as e:
            log(f"account {self.id}: Matrix start failed: {e!r}")
            await self.stop()
            return False

    async def stop(self) -> None:
        self.ready = False
        self.client = None

    async def send_text(self, ext: str, text: str) -> dict[str, Any]:
        if not self.ready or self.client is None:
            return {"ok": False, "error": "not_ready"}
        return await self.client.send_text(ext, text)


class XmppRelay(slixmpp.ClientXMPP):
    """XMPP connection used for MUC joins and relay messages."""

    def __init__(self, jid: str, password: str, relay: "BridgeRelay"):
        super().__init__(jid, password)
        # XMPP подключается по loopback к ejabberd, сертификат выписан на домен,
        # поэтому не проверяем hostname для локального соединения.
        self.ssl_context.check_hostname = False
        self.ssl_context.verify_mode = ssl.CERT_NONE
        # Disable channel binding SASL mechanisms (PLUS variants) —
        # they fail when TLS context is modified for hostname bypass.
        from slixmpp.util.sasl import client as sasl_client
        for name in list(sasl_client.MECHANISMS.keys()):
            if "PLUS" in name:
                del sasl_client.MECHANISMS[name]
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

    async def send_room(
        self, room_jid: str, body: str, stanza_id: str = "",
        reply_to: str = "", reply_preview: str = "",
        delay_ts: int | None = None, author_name: str = "",
    ) -> bool:
        if not self.ready.is_set():
            return False
        room = room_jid.strip().lower()
        if room not in self.joined:
            await self.join_room(room)
        if room not in self.joined:
            return False
        try:
            msg = self.make_message(mto=room, mbody=body, mtype="groupchat")
            if stanza_id:
                msg["id"] = stanza_id
            if reply_to:
                # XEP-0461 reply + Hydra preview extension, same format the app sends.
                r = ET.SubElement(msg.xml, "reply", {"xmlns": "urn:xmpp:reply:0", "id": reply_to, "to": room})
                if reply_preview:
                    ET.SubElement(msg.xml, "hg-reply", {
                        "xmlns": "urn:haligali:reply:0", "id": reply_to, "preview": reply_preview,
                    })
            if author_name:
                # Telegram sender display name for Hydra's group author header.
                # Kept as an extension so old clients still get the text body.
                ET.SubElement(msg.xml, "{urn:haligali:bridge:0}hg-author", {
                    "name": str(author_name).strip()[:80],
                })
            if delay_ts:
                # History backfill: mark the stanza with its original Telegram
                # timestamp so Hydra stores it in the right place and does not
                # notify/unread it. <delay> is standard; hg-ts is a fallback in
                # case the MUC service strips client-supplied delays.
                stamp = datetime.fromtimestamp(int(delay_ts), timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
                ET.SubElement(msg.xml, "{urn:xmpp:delay}delay", {"from": room, "stamp": stamp})
                ET.SubElement(msg.xml, "{urn:haligali:bridge:0}hg-ts", {"ts": str(int(delay_ts) * 1000)})
            if body.startswith(("HGREAD1:", "HGBERR1:")):
                # Live-only metadata; never archive into MUC MAM history.
                ET.SubElement(msg.xml, "{urn:xmpp:hints}no-store")
                ET.SubElement(msg.xml, "{urn:xmpp:hints}no-permanent-store")
            msg.send()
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
        reply_id = ""
        try:
            el = msg.xml.find("{urn:xmpp:reply:0}reply")
            if el is None:
                el = msg.xml.find("{urn:haligali:reply:0}hg-reply")
            if el is not None:
                reply_id = str(el.get("id") or "")
        except Exception:
            reply_id = ""
        if self.relay is not None:
            asyncio.ensure_future(
                self.relay.handle_xmpp_message(room, nick, body, stanza_id, reply_id)
            )


class BridgeRelay:
    def __init__(self):
        self.xmpp: XmppRelay | None = None
        self.accounts: dict[int, TelegramAccount] = {}
        self.matrix_accounts: dict[int, MatrixAccount] = {}
        self.room_map: dict[str, dict[str, Any]] = {}
        self.mappings_by_account: dict[int, list[dict[str, Any]]] = collections.defaultdict(list)
        self.backfilled: set[tuple[int, str]] = set()
        self.matrix_backfilled: set[tuple[int, str]] = set()
        self.matrix_meta_checked: dict[tuple[int, str], float] = {}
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
            active_matrix_ids = {
                int(a["id"]) for a in accounts if str(a.get("provider") or "") == "matrix"
            }
            # Stop accounts that are no longer active / were disconnected.
            for aid in list(self.accounts):
                if aid not in active_telegram_ids:
                    log(f"account {aid}: stopping (not active)")
                    await self.accounts.pop(aid).stop()
                    for key in [k for k in self.backfilled if k[0] == aid]:
                        self.backfilled.discard(key)
            for aid in list(self.matrix_accounts):
                if aid not in active_matrix_ids:
                    log(f"account {aid}: stopping matrix (not active)")
                    await self.matrix_accounts.pop(aid).stop()
                    for key in [k for k in self.matrix_backfilled if k[0] == aid]:
                        self.matrix_backfilled.discard(key)
                    for key in [k for k in self.matrix_meta_checked if k[0] == aid]:
                        self.matrix_meta_checked.pop(key, None)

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

            # Ensure Matrix clients are connected.
            for acc in accounts:
                if str(acc.get("provider") or "") != "matrix":
                    continue
                aid = int(acc["id"])
                if aid in self.matrix_accounts:
                    continue
                ma = MatrixAccount(acc, self)
                if await ma.start():
                    self.matrix_accounts[aid] = ma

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

            # Matrix: title/avatar metadata, recent history, then live sync.
            if xmpp is not None and xmpp.ready.is_set():
                for aid, ma in list(self.matrix_accounts.items()):
                    if not ma.ready:
                        continue
                    for m in by_account.get(aid, []):
                        room = str(m.get("room_jid") or "").strip().lower()
                        if room not in xmpp.joined:
                            continue
                        ext = str(m.get("external_chat_id") or "").strip()
                        key = (aid, ext)
                        now = time.monotonic()
                        if now - self.matrix_meta_checked.get(key, 0.0) < 300.0:
                            continue
                        try:
                            await self.sync_matrix_room_metadata(ma, m)
                        except Exception as e:
                            log(f"account {aid}: matrix metadata {ext} failed: {e!r}")
                        # Throttle even failures so a slow/broken vCard store
                        # cannot stall the whole relay loop.
                        self.matrix_meta_checked[key] = now
                    if BACKFILL_LIMIT > 0:
                        for m in by_account.get(aid, []):
                            room = str(m.get("room_jid") or "").strip().lower()
                            if room not in xmpp.joined:
                                continue
                            ext = str(m.get("external_chat_id") or "").strip()
                            key = (aid, ext)
                            if not ext or key in self.matrix_backfilled:
                                continue
                            self.matrix_backfilled.add(key)
                            try:
                                await self.backfill_matrix(ma, m)
                            except Exception as e:
                                log(f"account {aid}: matrix backfill {ext} failed: {e!r}")
                    try:
                        await self.sync_matrix_live(ma)
                    except Exception as e:
                        log(f"account {aid}: matrix sync failed: {e!r}")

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
        # Telegram voice/audio attributes live on the document; waveform lets
        # Hydra draw the same voice bars as Telegram (bytes 0..31 -> 0..100).
        audio_attr = None
        doc = getattr(getattr(msg, "media", None), "document", None)
        for attr in (getattr(doc, "attributes", None) or []):
            if hasattr(attr, "waveform") or (
                hasattr(attr, "voice") and hasattr(attr, "duration")
            ):
                audio_attr = attr
                break
        if not duration and audio_attr is not None:
            duration = getattr(audio_attr, "duration", 0) or 0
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
        wave = ""
        if kind == "voice" and audio_attr is not None:
            raw_wave = getattr(audio_attr, "waveform", None) or b""
            if raw_wave:
                # Telegram stores 5-bit amplitudes; Hydra expects 0..100 CSV.
                wave = ",".join(
                    str(max(0, min(100, int(round((b & 31) * 100 / 31)))))
                    for b in raw_wave[:120]
                )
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
            "wave": wave,
        }

    def _poll_text(self, value: Any) -> str:
        """Extract plain text from Telethon TextWithEntities / str values."""
        if value is None:
            return ""
        text = getattr(value, "text", None)
        if text is not None:
            value = text
        return str(value).replace("\r", " ").replace("\n", " ").strip()

    def _telegram_poll_data(self, msg) -> dict[str, Any] | None:
        """Return poll question/options from a Telethon poll message."""
        media = getattr(msg, "poll", None)
        if media is None:
            return None
        poll = getattr(media, "poll", None) or media
        question = self._poll_text(getattr(poll, "question", ""))
        answers = list(getattr(poll, "answers", None) or [])
        options = [self._poll_text(getattr(a, "text", "")) for a in answers]
        options = [o for o in options if o]
        if not question or len(options) < 2:
            return None
        return {
            "question": question,
            "options": options[:10],
            "multiple": bool(getattr(poll, "multiple_choice", False)),
        }

    def _build_poll_body(self, poll_data: dict[str, Any]) -> str:
        payload = {
            "q": str(poll_data.get("question") or "")[:300],
            "o": [str(o)[:100] for o in (poll_data.get("options") or [])[:10]],
            "m": 1 if poll_data.get("multiple") else 0,
        }
        return "HGPOLL1\n" + json.dumps(payload, ensure_ascii=False, separators=(",", ":"))

    def _poll_preview(self, poll_data: dict[str, Any]) -> str:
        return "📊 Опрос: " + str(poll_data.get("question") or "")

    def _telegram_fallback_text(self, msg) -> str:
        """Readable text for Telegram types that have no downloadable file."""
        try:
            if getattr(msg, "geo", None) is not None:
                geo = msg.geo
                lat = getattr(geo, "lat", "?")
                lon = getattr(geo, "long", "?")
                return f"📍 Геолокация: https://maps.google.com/?q={lat},{lon}"
            if getattr(msg, "contact", None) is not None:
                c = msg.contact
                first = getattr(c, "first_name", "") or ""
                last = getattr(c, "last_name", "") or ""
                phone = getattr(c, "phone_number", "") or ""
                name = " ".join(p for p in (first, last) if p).strip()
                return f"👤 Контакт: {name} {phone}".strip()
            if getattr(msg, "poll", None) is not None:
                poll = getattr(msg.poll, "poll", None) or msg.poll
                q = getattr(poll, "question", "") or ""
                lines = [f"📊 Опрос: {q}" if q else "📊 Опрос"]
                answers = getattr(poll, "answers", None) or []
                for i, ans in enumerate(answers, 1):
                    txt = getattr(ans, "text", None) or ""
                    if txt:
                        lines.append(f"{i}. {txt}")
                return "\n".join(lines)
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
        # Caption text only: sender attribution comes from hg-author on the stanza.
        return (getattr(msg, "message", None) or "").strip()

    def _mapping_for_account(self, aid: int, ext: str) -> dict[str, Any] | None:
        for m in self.mappings_by_account.get(aid, []):
            if str(m.get("external_chat_id") or "") == str(ext):
                return m
        return None

    async def _telegram_reply_context(
        self, ta: TelegramAccount, msg, mapping: dict[str, Any],
    ) -> tuple[str, str]:
        """Return (xmpp_id of replied message, preview) for a Telegram reply."""
        reply_to_id = getattr(msg, "reply_to_msg_id", None)
        if not reply_to_id:
            return "", ""
        ext = str(mapping.get("external_chat_id") or "").strip()
        xmpp_id = get_xmpp_id_by_external(ta.id, ext, str(reply_to_id))
        if not xmpp_id:
            return "", ""
        preview = ""
        try:
            replied = await msg.get_reply_message()
            if replied is not None:
                rtext = (getattr(replied, "message", None) or "").strip()
                if not rtext:
                    rinfo = self._telegram_media_info(replied)
                    rtext = self._telegram_fallback_text(replied) or (
                        f"[{rinfo['kind']}]" if rinfo else "[медиа]"
                    )
                rname = await self._telegram_sender_name(replied)
                rtext = rtext[:160]
                preview = f"{rname}\u241F{rtext}" if rname else rtext
        except Exception:
            preview = ""
        return xmpp_id, preview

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
        if info.get("wave"):
            desc["wave"] = info["wave"]
        if info.get("width"):
            desc["w"] = int(info["width"])
        if info.get("height"):
            desc["h"] = int(info["height"])
        reply_id, reply_preview = await self._telegram_reply_context(ta, msg, mapping)
        if reply_id:
            desc["reply"] = reply_id
            if reply_preview:
                desc["replyPreview"] = reply_preview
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
            if has_message(ta.id, ext, str(msg.id), "in"):
                continue
            body = None
            if info:
                body = await self.build_telegram_media_body(ta, msg, mapping, info)
            if not body:
                body = await self.format_telegram_body(msg, mapping)
            stanza_id = uuid.uuid4().hex
            author_name = ""
            if str(mapping.get("external_chat_type") or "").strip().lower() in ("chat", "group", "supergroup"):
                author_name = await self._telegram_sender_name(msg)
            if body and await self.xmpp.send_room(room, body, stanza_id=stanza_id, delay_ts=ts, author_name=author_name):
                record_message(
                    ta.id, ext, str(msg.id), "in", xmpp_id=stanza_id,
                    sender_external=str(getattr(msg, "sender_id", "") or ""), ts=ts,
                )
                sent += 1
        if sent:
            log(f"account {ta.id}: backfilled {sent} message(s) into {room}")

    async def sync_matrix_room_metadata(self, ma: MatrixAccount, mapping: dict[str, Any]) -> bool:
        """Mirror Matrix room title/avatar into the corresponding MUC room."""
        ext = str(mapping.get("external_chat_id") or "").strip()
        room = str(mapping.get("room_jid") or "").strip().lower()
        if not ext or not room or ma.client is None:
            return False
        state = await ma.client.get_room_state(ext)
        if not state.get("ok"):
            log(f"account {ma.id}: matrix room state failed {ext}: {state.get('error')}")
            return False
        if state.get("is_space") or state.get("encrypted"):
            # Only unencrypted regular rooms are bridged.
            return True
        names = state.get("member_names")
        if isinstance(names, dict):
            ma.member_names[ext] = {str(k): str(v) for k, v in names.items()}
        title = str(state.get("title") or "").strip()
        if title and title != str(mapping.get("title") or ""):
            try:
                from bridge_xmpp import ensure_muc_room
                await asyncio.to_thread(ensure_muc_room, room, ma.owner_jid, title)
                set_room_title(ma.id, ext, title)
                mapping["title"] = title
                log(f"account {ma.id}: matrix room title updated {ext}: {title!r}")
            except Exception as e:
                log(f"account {ma.id}: matrix title update failed {ext}: {e!r}")
        avatar_url = str(state.get("avatar_url") or "").strip()
        marker = f"mx:{avatar_url}" if avatar_url else "mx:none"
        if marker == str(mapping.get("avatar_url") or ""):
            return True
        data: bytes | None = None
        if avatar_url:
            dl = await ma.client.download_mxc(avatar_url, thumbnail=True)
            if not dl.get("ok") or not dl.get("data"):
                log(f"account {ma.id}: matrix avatar download failed {ext}: {dl.get('error')}")
                return False
            data = dl["data"]
        log(f"account {ma.id}: matrix room photo {ext} bytes={len(data) if data else 0}")
        if self.xmpp is not None and await self.xmpp.set_room_vcard_photo(room, data):
            set_room_avatar(ma.id, ext, marker)
            mapping["avatar_url"] = marker
            log(f"account {ma.id}: matrix room photo updated {ext} bytes={len(data) if data else 0}")
            return True
        return False

    async def backfill_matrix(self, ma: MatrixAccount, mapping: dict[str, Any]) -> None:
        ext = str(mapping.get("external_chat_id") or "").strip()
        room = str(mapping.get("room_jid") or "").strip().lower()
        if not ext or not room or ma.client is None:
            return
        res = await ma.client.get_room_messages(ext, limit=max(1, BACKFILL_LIMIT))
        if not res.get("ok"):
            log(f"account {ma.id}: matrix history failed {ext}: {res.get('error')}")
            return
        names = ma.member_names.get(ext, {})
        sent = 0
        for msg in res.get("messages") or []:
            event_id = str(msg.get("event_id") or "").strip()
            body = str(msg.get("body") or "").strip()
            if not event_id or not body:
                continue
            if has_message(ma.id, ext, event_id, "in"):
                continue
            sender = str(msg.get("sender") or "")
            ts = int(msg.get("ts") or 0) or None
            author = names.get(sender) or sender.split(":", 1)[0].lstrip("@")
            stanza_id = uuid.uuid4().hex
            if await self.xmpp.send_room(room, body, stanza_id=stanza_id,
                                         delay_ts=ts, author_name=author):
                record_message(ma.id, ext, event_id, "in", xmpp_id=stanza_id,
                               sender_external=sender, ts=ts)
                sent += 1
        if sent:
            log(f"account {ma.id}: matrix backfilled {sent} message(s) into {room}")

    async def sync_matrix_live(self, ma: MatrixAccount) -> None:
        now = time.monotonic()
        if now - ma.last_sync < 2.0:
            return
        ma.last_sync = now
        if ma.client is None:
            return
        res = await ma.client.sync_once(ma.since, timeout=0)
        if not res.get("ok"):
            log(f"account {ma.id}: matrix sync error: {res.get('error')}")
            return
        next_batch = str(res.get("next_batch") or "")
        if not ma.since:
            # First sync establishes the cursor; history is handled by backfill.
            ma.since = next_batch
            return
        ma.since = next_batch or ma.since
        joined = (res.get("rooms") or {}).get("join") or {}
        mappings = {str(m.get("external_chat_id") or ""): m
                    for m in self.mappings_by_account.get(ma.id, [])}
        for room_id, info in joined.items():
            mapping = mappings.get(str(room_id))
            if mapping is None or not isinstance(info, dict):
                continue
            room = str(mapping.get("room_jid") or "").strip().lower()
            timeline = info.get("timeline") if isinstance(info.get("timeline"), dict) else {}
            events = timeline.get("events") if isinstance(timeline.get("events"), list) else []
            names = ma.member_names.get(str(room_id), {})
            for ev in events:
                if not isinstance(ev, dict) or ev.get("type") != "m.room.message":
                    continue
                content = ev.get("content") if isinstance(ev.get("content"), dict) else {}
                msgtype = str(content.get("msgtype") or "")
                if msgtype not in ("m.text", "m.notice", "m.emote"):
                    continue
                rel = content.get("m.relates_to") if isinstance(content.get("m.relates_to"), dict) else {}
                if rel.get("rel_type") == "m.replace":
                    continue
                sender = str(ev.get("sender") or "")
                if sender == ma.client.user_id:
                    continue
                body = str(content.get("body") or "").strip()
                event_id = str(ev.get("event_id") or "").strip()
                if not body or not event_id:
                    continue
                if has_message(ma.id, str(room_id), event_id, "in"):
                    continue
                ts = int(ev.get("origin_server_ts") or 0) // 1000 or None
                author = names.get(sender) or sender.split(":", 1)[0].lstrip("@")
                stanza_id = uuid.uuid4().hex
                if await self.xmpp.send_room(room, body, stanza_id=stanza_id,
                                             author_name=author):
                    record_message(ma.id, str(room_id), event_id, "in",
                                   xmpp_id=stanza_id, sender_external=sender, ts=ts)

    async def format_telegram_body(self, msg, mapping: dict[str, Any]) -> str:
        text = (getattr(msg, "message", None) or "").strip()
        if not text:
            text = self._telegram_fallback_text(msg) or "[медиа]"
        # Sender name is carried by the hg-author extension for group chats,
        # so the body itself stays clean like a native Telegram bubble.
        return text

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
        poll_data = self._telegram_poll_data(msg) if getattr(msg, "poll", None) is not None else None
        fallback = (
            self._poll_preview(poll_data) if poll_data
            else (self._telegram_fallback_text(msg) if not text and not info else "")
        )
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
        stanza_id = uuid.uuid4().hex
        if not record_message(
            ta.id, ext, str(msg.id), "in", xmpp_id=stanza_id,
            sender_external=str(getattr(msg, "sender_id", "") or ""), ts=ts,
        ):
            return
        body = self._build_poll_body(poll_data) if poll_data else None
        if info:
            body = await self.build_telegram_media_body(ta, msg, mapping, info)
        if not body:
            body = await self.format_telegram_body(msg, mapping)
        room = str(mapping.get("room_jid") or "").strip().lower()
        author_name = ""
        if str(mapping.get("external_chat_type") or "").strip().lower() in ("chat", "group", "supergroup"):
            author_name = await self._telegram_sender_name(msg)
        if info and body and body.startswith(MEDIA_PREFIX):
            # Reply metadata for media travels inside HGMEDIA1 JSON.
            await self.xmpp.send_room(room, body, stanza_id=stanza_id, author_name=author_name)
        else:
            reply_id, reply_preview = await self._telegram_reply_context(ta, msg, mapping)
            await self.xmpp.send_room(
                room, body, stanza_id=stanza_id,
                reply_to=reply_id, reply_preview=reply_preview,
                author_name=author_name,
            )
        # Push only for genuinely new incoming messages (not own echoes or history).
        if not getattr(msg, "out", False):
            await self._dispatch_push(ta, mapping, text, info, fallback, author_name, stanza_id)

    async def _dispatch_push(
        self, ta: TelegramAccount, mapping: dict[str, Any],
        text: str, info: dict[str, Any] | None, fallback: str,
        author_name: str, stanza_id: str,
    ) -> None:
        """Best-effort UnifiedPush/ntfy delivery for a new Telegram message."""
        try:
            endpoints = list_push_endpoints(ta.owner_jid)
            if not endpoints:
                return
            kind = str((info or {}).get("kind") or "")
            preview = (text or "").strip()
            if not preview:
                preview = (fallback or "").strip()
            if not preview and kind:
                preview = {
                    "image": "📷 Фото",
                    "video": "🎬 Видео",
                    "voice": "🎤 Голосовое сообщение",
                    "audio": "🎵 Аудио",
                    "file": "📎 Файл",
                }.get(kind, "Вложение")
            if not preview:
                preview = "Новое сообщение"
            if len(preview) > 300:
                preview = preview[:300] + "…"
            kind_chat = str(mapping.get("external_chat_type") or "").strip().lower()
            if author_name and kind_chat in ("chat", "group", "supergroup"):
                preview = f"{author_name}: {preview}"
            title = str(mapping.get("title") or "").strip() or author_name or "Telegram"
            payload = json.dumps({
                "peer": str(mapping.get("room_jid") or ""),
                "title": title,
                "text": preview,
                "id": stanza_id,
            }, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
            results = await asyncio.gather(*[
                asyncio.to_thread(self._post_push_endpoint, ep.get("endpoint") or "", payload)
                for ep in endpoints], return_exceptions=True)
            for ep, res in zip(endpoints, results):
                if isinstance(res, Exception) or res is False:
                    log("push failed", str(ep.get("endpoint") or "")[:80], repr(res))
        except Exception as e:
            log("push dispatch failed", repr(e))

    @staticmethod
    def _post_push_endpoint(endpoint: str, payload: bytes) -> bool:
        url = str(endpoint or "").strip()
        if not url:
            return False
        req = urllib.request.Request(
            url, data=payload, method="POST",
            headers={"Content-Type": "application/json; charset=utf-8"},
        )

        class _NoRedirect(urllib.request.HTTPRedirectHandler):
            # Redirects must not be followed: a registered public endpoint
            # could otherwise bounce the worker to an internal address.
            def redirect_request(self, req, fp, code, msg, headers, newurl):
                return None

        try:
            opener = urllib.request.build_opener(_NoRedirect)
            with opener.open(req, timeout=8) as resp:
                # ntfy answers 200 with a JSON object; any 2xx means accepted.
                return 200 <= int(getattr(resp, "status", 200) or 200) < 300
        except Exception:
            return False

    async def handle_telegram_edited(self, ta: TelegramAccount, event) -> None:
        msg = event.message
        if msg is None:
            return
        ext = await ta.resolve_external(event)
        if not ext:
            return
        mapping = self._mapping_for_account(ta.id, ext)
        if mapping is None:
            return
        if self._telegram_media_info(msg) is not None:
            return  # Hydra client does not support editing media captions
        xmpp_id = get_xmpp_id_by_external(ta.id, ext, str(msg.id))
        if not xmpp_id:
            return
        new_text = await self.format_telegram_body(msg, mapping)
        if not new_text:
            return
        room = str(mapping.get("room_jid") or "").strip().lower()
        payload = json.dumps({"id": xmpp_id, "text": new_text}, ensure_ascii=False, separators=(",", ":"))
        await self.xmpp.send_room(room, "HGEDIT1:" + payload)
        log(f"Telegram->XMPP edit {ext}/{msg.id} -> {xmpp_id}")

    async def handle_telegram_deleted(self, ta: TelegramAccount, event) -> None:
        chat_id = getattr(event, "chat_id", None)
        if chat_id is None:
            return
        ext = ta.chat_id_to_external.get(int(chat_id)) or ""
        if not ext:
            return
        mapping = self._mapping_for_account(ta.id, ext)
        if mapping is None:
            return
        room = str(mapping.get("room_jid") or "").strip().lower()
        for deleted_id in list(getattr(event, "deleted_ids", None) or []):
            xmpp_id = get_xmpp_id_by_external(ta.id, ext, str(deleted_id))
            if not xmpp_id:
                continue
            await self.xmpp.send_room(room, "HGDEL1:" + xmpp_id)
            log(f"Telegram->XMPP delete {ext}/{deleted_id} -> {xmpp_id}")

    async def handle_telegram_reactions(self, ta: TelegramAccount, event) -> None:
        """Relay Telegram reaction updates (Raw UpdateMessageReactions) to MUC.

        Hydra keeps one emoji per room occupant key, so the bridge posts the
        account's current top reaction as the "telegram" occupant. Clearing all
        reactions sends an empty emoji, which removes it on the client.
        """
        ext = await ta.resolve_external_from_peer(getattr(event, "peer", None))
        if not ext:
            return
        mapping = self._mapping_for_account(ta.id, ext)
        if mapping is None:
            return
        try:
            msg_id = int(getattr(event, "msg_id", 0) or 0)
        except Exception:
            msg_id = 0
        if msg_id <= 0:
            return
        xmpp_id = get_xmpp_id_by_external(ta.id, ext, str(msg_id))
        if not xmpp_id:
            return
        emoji = ""
        reactions = getattr(event, "reactions", None)
        for rc in (getattr(reactions, "reactions", None) or []):
            r = getattr(rc, "reaction", None)
            em = getattr(r, "emoticon", None)
            if em:
                emoji = str(em)
                break
        # Guard against ':'/newlines breaking the HGREACT1:id:emoji wire format.
        emoji = emoji.replace("\n", "").replace("\r", "").strip()
        room = str(mapping.get("room_jid") or "").strip().lower()
        await self.xmpp.send_room(room, f"HGREACT1:{xmpp_id}:{emoji}")
        log(f"Telegram->XMPP reaction {ext}/{msg_id} emoji={emoji!r} -> {xmpp_id}")

    async def handle_telegram_read(self, ta: TelegramAccount, event) -> None:
        """Mirror Telegram outbox read receipts into the bridged room."""
        if not getattr(event, "outbox", False):
            return
        chat_id = getattr(event, "chat_id", None)
        if chat_id is None:
            peer = getattr(getattr(event, "original_update", None), "peer", None)
            ext = await ta.resolve_external_from_peer(peer)
        else:
            ext = ta.resolve_external_from_chat_id(chat_id)
        if not ext:
            return
        mapping = self._mapping_for_account(ta.id, ext)
        if mapping is None:
            return
        try:
            max_id = int(getattr(event, "max_id", 0) or 0)
        except Exception:
            max_id = 0
        if max_id <= 0:
            return
        xmpp_id = get_latest_outgoing_xmpp_id_up_to(ta.id, ext, max_id)
        if not xmpp_id:
            return
        room = str(mapping.get("room_jid") or "").strip().lower()
        await self.xmpp.send_room(room, "HGREAD1:" + xmpp_id)
        log(f"Telegram->XMPP read {ext}/{max_id} -> {xmpp_id}")

    async def _send_bridge_error(
        self, room: str, stanza_id: str, op: str, error: Any,
    ) -> None:
        payload = json.dumps({
            "id": stanza_id or "",
            "op": op,
            "error": str(error)[:300],
        }, ensure_ascii=False, separators=(",", ":"))
        await self.xmpp.send_room(room, "HGBERR1:" + payload)

    async def handle_xmpp_message(
        self, room: str, nick: str, body: str, stanza_id: str = "", reply_id: str = "",
    ) -> None:
        mapping = self.room_map.get(room)
        if not mapping:
            return
        aid = int(mapping.get("account_id") or 0)
        ta = self.accounts.get(aid)
        ext = str(mapping.get("external_chat_id") or "").strip()
        text = body.strip()
        if not ext or not text:
            return
        is_media = text.startswith(MEDIA_PREFIX)
        op = "send"
        if is_media:
            op = "media"
        elif text.startswith("HGDEL1:"):
            op = "delete"
        elif text.startswith("HGEDIT1:"):
            op = "edit"
        elif text.startswith("HGREACT1:"):
            op = "react"
        elif text.startswith("HGREAD1:"):
            op = "read"
        elif text.startswith("HGPOLL1\n"):
            op = "poll"
        elif text.startswith("HGVOTE1:"):
            op = "vote"
        ma = self.matrix_accounts.get(aid)
        if ta is None and ma is not None and ma.ready:
            if is_media or HG_CONTROL_RE.match(text):
                log(f"XMPP->Matrix ignored unsupported control/media ({room})")
                return
            res = await ma.send_text(ext, text)
            if not res.get("ok"):
                log(f"XMPP->Matrix failed ({room} -> {ext}): {res.get('error')}")
                await self._send_bridge_error(room, stanza_id, op, res.get("error") or "send_failed")
                return
            try:
                record_message(aid, ext, str(res.get("event_id") or ""), "out",
                               xmpp_id=stanza_id)
            except Exception:
                pass
            return
        if ta is None or not ta.ready:
            log(f"XMPP message for {room} ignored: account {aid} is not ready")
            if op != "read":
                try:
                    await self._send_bridge_error(room, stanza_id, op, "bridge_not_connected")
                except Exception:
                    pass
            return
        if is_media:
            await self.handle_xmpp_media_message(
                room, nick, mapping, ta, text[len(MEDIA_PREFIX):], stanza_id, reply_id,
            )
            return
        if text.startswith("HGDEL1:"):
            await self._xmpp_delete_to_telegram(
                ta, ext, text[len("HGDEL1:"):].strip(),
                room=room, stanza_id=stanza_id,
            )
            return
        if text.startswith("HGEDIT1:"):
            await self._xmpp_edit_to_telegram(
                ta, ext, text[len("HGEDIT1:"):].strip(),
                room=room, stanza_id=stanza_id,
            )
            return
        if text.startswith("HGREACT1:"):
            await self._xmpp_react_to_telegram(
                ta, ext, text[len("HGREACT1:"):].strip(),
                room=room, stanza_id=stanza_id,
            )
            return
        if text.startswith("HGREAD1:"):
            await self._xmpp_read_receipt_to_telegram(ta, ext, text[len("HGREAD1:"):].strip())
            return
        if text.startswith("HGPOLL1\n"):
            await self._xmpp_poll_to_telegram(
                ta, ext, text[len("HGPOLL1\n"):].strip(),
                room=room, stanza_id=stanza_id,
            )
            return
        if text.startswith("HGVOTE1:"):
            await self._xmpp_vote_to_telegram(
                ta, ext, text[len("HGVOTE1:"):].strip(),
                room=room, stanza_id=stanza_id,
            )
            return
        if HG_CONTROL_RE.match(text):
            log(f"XMPP->Telegram ignored internal control ({room}): {text[:24]!r}")
            return
        reply_to_ext = 0
        if reply_id:
            ext_target = get_external_msg_id_by_xmpp(aid, ext, reply_id)
            if ext_target.isdigit():
                reply_to_ext = int(ext_target)
        ta.note_pending_outbound(ext, text)
        try:
            msg = await ta.send_text(ext, text, reply_to=reply_to_ext or None)
        except Exception as e:
            ta.discard_pending_outbound(ext, text)
            log(f"XMPP->Telegram failed ({room} -> {ext}): {e!r}")
            await self._send_bridge_error(room, stanza_id, "send", e)
            return
        try:
            record_message(
                aid, ext, str(getattr(msg, "id", "") or ""), "out",
                xmpp_id=stanza_id, sender_external=str(getattr(msg, "sender_id", "") or ""),
            )
        except Exception:
            pass
        log(f"XMPP->Telegram {room} -> {ext}: message {getattr(msg, 'id', '')} (from {nick or '?'})")

    async def _xmpp_read_receipt_to_telegram(
        self, ta: TelegramAccount, ext: str, xmpp_id: str,
    ) -> None:
        if not xmpp_id:
            return
        ext_target = get_external_msg_id_by_xmpp(ta.id, ext, xmpp_id)
        if not ext_target.isdigit():
            return
        try:
            entity = await ta.resolve_entity(ext)
            await ta.client.send_read_acknowledge(entity, max_id=int(ext_target))
            log(f"XMPP->Telegram read {ext}/{ext_target} (xmpp {xmpp_id})")
        except Exception as e:
            log(f"XMPP->Telegram read failed ({ext}/{ext_target}): {e!r}")

    async def _xmpp_delete_to_telegram(
        self, ta: TelegramAccount, ext: str, xmpp_id: str,
        room: str = "", stanza_id: str = "",
    ) -> None:
        if not xmpp_id:
            return
        ext_target = get_external_msg_id_by_xmpp(ta.id, ext, xmpp_id)
        if not ext_target.isdigit():
            return
        try:
            entity = await ta.resolve_entity(ext)
            await ta.client.delete_messages(entity, [int(ext_target)], revoke=True)
            log(f"XMPP->Telegram delete {ext}/{ext_target} (xmpp {xmpp_id})")
        except Exception as e:
            log(f"XMPP->Telegram delete failed ({ext}/{ext_target}): {e!r}")
            if room:
                await self._send_bridge_error(room, stanza_id, "delete", e)

    async def _xmpp_edit_to_telegram(
        self, ta: TelegramAccount, ext: str, raw_json: str,
        room: str = "", stanza_id: str = "",
    ) -> None:
        try:
            payload = json.loads(raw_json)
        except Exception as e:
            log(f"XMPP edit parse failed ({ext}): {e!r}")
            if room:
                await self._send_bridge_error(room, stanza_id, "edit", "bad_payload")
            return
        xmpp_id = str(payload.get("id") or "").strip()
        new_text = str(payload.get("text") or "").strip()
        if not xmpp_id or not new_text:
            return
        ext_target = get_external_msg_id_by_xmpp(ta.id, ext, xmpp_id)
        if not ext_target.isdigit():
            return
        try:
            entity = await ta.resolve_entity(ext)
            await ta.client.edit_message(entity, int(ext_target), new_text)
            log(f"XMPP->Telegram edit {ext}/{ext_target} (xmpp {xmpp_id})")
        except Exception as e:
            log(f"XMPP->Telegram edit failed ({ext}/{ext_target}): {e!r}")
            if room:
                await self._send_bridge_error(room, stanza_id, "edit", e)

    async def _xmpp_poll_to_telegram(
        self, ta: TelegramAccount, ext: str, raw_payload: str,
        room: str, stanza_id: str,
    ) -> None:
        try:
            payload = json.loads(raw_payload)
            question = str(payload.get("q") or "").replace("\r", " ").replace("\n", " ").strip()[:300]
            options = [str(o).replace("\r", " ").replace("\n", " ").strip()[:100]
                       for o in (payload.get("o") or []) if str(o).strip()][:10]
            if not question or len(options) < 2:
                raise ValueError("bad_poll_payload")
            multiple = bool(payload.get("m"))
            marker = "📊 Опрос: " + question
            ta.note_pending_outbound(ext, marker)
            msg = await ta.send_poll(ext, question, options, multiple=multiple)
            try:
                record_message(
                    ta.id, ext, str(getattr(msg, "id", "") or ""), "out",
                    xmpp_id=stanza_id,
                    sender_external=str(getattr(msg, "sender_id", "") or ""),
                )
            except Exception:
                pass
            log(f"XMPP->Telegram poll {room} -> {ext}: message {getattr(msg, 'id', '')} ({len(options)} options)")
        except Exception as e:
            if 'marker' in locals():
                ta.discard_pending_outbound(ext, marker)
            log(f"XMPP->Telegram poll failed ({room} -> {ext}): {e!r}")
            await self._send_bridge_error(room, stanza_id, "poll", e)

    async def _xmpp_vote_to_telegram(
        self, ta: TelegramAccount, ext: str, rest: str,
        room: str, stanza_id: str,
    ) -> None:
        try:
            sep = rest.find(":")
            if sep <= 0:
                raise ValueError("bad_vote_payload")
            target_xmpp = rest[:sep].strip()
            csv = rest[sep + 1:].strip()
            ext_target = get_external_msg_id_by_xmpp(ta.id, ext, target_xmpp)
            if not ext_target.isdigit():
                raise ValueError("unknown_poll_message")
            indices = []
            for part in csv.split(","):
                part = part.strip()
                if not part:
                    continue
                idx = int(part)
                if idx < 0 or idx >= 10:
                    raise ValueError("bad_option_index")
                if idx not in indices:
                    indices.append(idx)
            if not indices:
                raise ValueError("empty_vote")
            await ta.vote_poll(ext, int(ext_target), indices)
            log(f"XMPP->Telegram vote {room} -> {ext}/{ext_target}: {indices}")
        except Exception as e:
            log(f"XMPP->Telegram vote failed ({room} -> {ext}): {e!r}")
            await self._send_bridge_error(room, stanza_id, "vote", e)

    async def _xmpp_react_to_telegram(
        self, ta: TelegramAccount, ext: str, rest: str,
        room: str = "", stanza_id: str = "",
    ) -> None:
        sep = rest.find(":")
        if sep <= 0:
            return
        xmpp_id = rest[:sep].strip()
        emoji = rest[sep + 1:].strip()
        ext_target = get_external_msg_id_by_xmpp(ta.id, ext, xmpp_id)
        if not ext_target.isdigit():
            return
        try:
            from telethon.tl.functions.messages import SendReactionRequest
            from telethon.tl.types import ReactionEmoji
            entity = await ta.resolve_entity(ext)
            reaction = [ReactionEmoji(emoticon=emoji)] if emoji else []
            await ta.client(SendReactionRequest(peer=entity, msg_id=int(ext_target), reaction=reaction))
            log(f"XMPP->Telegram reaction {ext}/{ext_target} emoji={emoji!r}")
        except Exception as e:
            log(f"XMPP->Telegram reaction failed ({ext}/{ext_target}): {e!r}")
            if room:
                await self._send_bridge_error(room, stanza_id, "react", e)

    async def handle_xmpp_media_message(
        self, room: str, nick: str, mapping: dict[str, Any], ta: TelegramAccount,
        raw_json: str, stanza_id: str = "", stanza_reply_id: str = "",
    ) -> None:
        try:
            payload = json.loads(raw_json)
        except Exception as e:
            log(f"XMPP media parse failed ({room}): {e!r}")
            await self._send_bridge_error(room, stanza_id, "media", "bad_payload")
            return
        if not isinstance(payload, dict):
            await self._send_bridge_error(room, stanza_id, "media", "bad_payload")
            return
        aid = ta.id
        ext = str(mapping.get("external_chat_id") or "").strip()
        items = payload.get("items")
        if isinstance(items, list) and items:
            entries = items
        else:
            entries = [payload]
        base_caption = str(payload.get("caption") or "").strip()
        reply_xmpp_id = str(payload.get("reply") or stanza_reply_id or "").strip()
        reply_to_ext = 0
        if reply_xmpp_id:
            ext_target = get_external_msg_id_by_xmpp(aid, ext, reply_xmpp_id)
            if ext_target.isdigit():
                reply_to_ext = int(ext_target)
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
                await self._send_bridge_error(room, stanza_id, "media", "missing_url_or_key")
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
                await self._send_bridge_error(room, stanza_id, "media", "download_failed")
                continue
            if len(data) > MEDIA_MAX_BYTES:
                log(f"XMPP->Telegram media too large ({len(data)} bytes), skipping ({room})")
                await self._send_bridge_error(room, stanza_id, "media", "file_too_large")
                continue
            ta.note_pending_outbound(ext, caption or "@media")
            try:
                msg = await ta.send_media(
                    ext, kind, data, mime, name, caption,
                    duration_ms=duration_ms, width=width, height=height,
                    reply_to=(reply_to_ext if idx == 0 and reply_to_ext else None),
                )
            except Exception as e:
                ta.discard_pending_outbound(ext, caption or "@media")
                log(f"XMPP->Telegram media send failed ({room} -> {ext}): {e!r}")
                await self._send_bridge_error(room, stanza_id, "media", e)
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
            xmpp.connect(host=HOST, port=PORT)
            await xmpp.disconnected
        except Exception as e:
            log("XMPP connection loop error:", repr(e))
        relay.xmpp = None
        log("XMPP disconnected, reconnect in 5s")
        await asyncio.sleep(5)


if __name__ == "__main__":
    asyncio.run(main())
