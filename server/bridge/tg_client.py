"""Telegram client wrapper for hydra-bridge (MVP).

Real mode: uses Telethon (MTProto user session) if installed.
Mock mode: enabled with BRIDGE_TG_MOCK=1 for tests/dev without network/SMS.

The wrapper keeps interface small and explicit so bridge_service can drive
login/dialog/send flows without knowing Telethon internals.
"""
from __future__ import annotations

import hashlib
import os
import time
from typing import Any
from urllib.parse import unquote, urlparse


class TgClientError(RuntimeError):
    pass


class TgAuthError(TgClientError):
    pass


class TgPasswordNeeded(TgAuthError):
    """Raised when 2FA password is required to complete login."""


def _mock_enabled() -> bool:
    v = (os.environ.get("BRIDGE_TG_MOCK") or "").strip().lower()
    return v in ("1", "true", "yes", "on")


def phone_hash(phone: str) -> str:
    """Hash phone for storage/log correlation (never store raw phone)."""
    norm = "".join(ch for ch in (phone or "").strip() if ch.isdigit() or ch == "+")
    return hashlib.sha256(norm.encode("utf-8")).hexdigest()


def _proxy_config() -> tuple | None:
    """Telethon proxy tuple from env (TG_PROXY=socks5://[user:pass@]host:port).

    Prod msc has unstable direct MTProto connectivity to some Telegram DCs,
    so the bridge routes Telegram traffic through the local SOCKS5 tunnel.
    Returns None when no proxy is configured.
    """
    raw = (os.environ.get("TG_PROXY") or "").strip()
    if raw:
        if "://" not in raw:
            raw = "socks5://" + raw
        parsed = urlparse(raw)
        scheme = (parsed.scheme or "socks5").lower()
        if scheme == "socks5h":
            scheme = "socks5"
        if scheme not in ("socks5", "socks4", "http"):
            raise TgClientError("unsupported_proxy_scheme")
        host = parsed.hostname or ""
        if not host:
            raise TgClientError("invalid_proxy_url")
        port = int(parsed.port or (1080 if scheme.startswith("socks") else 8080))
        username = unquote(parsed.username) if parsed.username else None
        password = unquote(parsed.password) if parsed.password else None
        return (scheme, host, port, True, username, password)
    host = (os.environ.get("TG_PROXY_HOST") or "").strip()
    if host:
        scheme = (os.environ.get("TG_PROXY_TYPE") or "socks5").strip().lower()
        port = int(os.environ.get("TG_PROXY_PORT") or "1080")
        username = os.environ.get("TG_PROXY_USER") or None
        password = os.environ.get("TG_PROXY_PASS") or None
        return (scheme, host, port, True, username, password)
    return None


def _load_telethon():
    try:
        from telethon import TelegramClient  # type: ignore
        from telethon.sessions import StringSession  # type: ignore
        from telethon.errors import SessionPasswordNeededError  # type: ignore
        return TelegramClient, StringSession, SessionPasswordNeededError
    except Exception as e:
        raise TgClientError(
            "Telethon is not installed. Install 'telethon' for real Telegram mode "
            "or set BRIDGE_TG_MOCK=1 for mock mode."
        ) from e


class TelegramBridgeClient:
    def __init__(self, session_string: str = "", *, api_id: int | None = None, api_hash: str | None = None):
        self.mock = _mock_enabled()
        self.session_string = session_string or ""
        self.api_id = api_id if api_id is not None else int(os.environ.get("TG_API_ID") or "0")
        self.api_hash = api_hash if api_hash is not None else (os.environ.get("TG_API_HASH") or "")
        self._client = None
        self._phone_code_hash: str | None = None
        self._phone: str | None = None

    # --- mock helpers ---
    def _mock_dialogs(self) -> list[dict[str, Any]]:
        return [
            {"id": "u1001", "type": "user", "title": "Alice Mock", "handle": "alice", "last_msg_ts": 1700000001,
             "meta": {"username": "alice"}},
            {"id": "c2002", "type": "chat", "title": "Hydra Test Chat", "handle": "", "last_msg_ts": 1700000002,
             "meta": {"members": 3}},
            {"id": "ch3003", "type": "channel", "title": "Hydra News", "handle": "hydra_news", "last_msg_ts": 1700000003,
             "meta": {"broadcast": True}},
        ]

    def _ensure_real_client(self):
        if self.mock:
            return None
        if not self.api_id or not self.api_hash:
            raise TgClientError("TG_API_ID/TG_API_HASH are required for real Telegram mode")
        TelegramClient, StringSession, _ = _load_telethon()
        if self._client is None:
            kwargs: dict[str, Any] = {}
            proxy = _proxy_config()
            if proxy is not None:
                kwargs["proxy"] = proxy
            # Keep worst-case connect/retry budget bounded so HTTP handlers
            # can return a deterministic error instead of hanging.
            timeout = int(os.environ.get("TG_CONNECT_TIMEOUT_SEC") or "15")
            retries = int(os.environ.get("TG_CONNECTION_RETRIES") or "3")
            kwargs["timeout"] = timeout
            kwargs["connection_retries"] = retries
            self._client = TelegramClient(StringSession(self.session_string), self.api_id, self.api_hash, **kwargs)
        return self._client

    async def connect(self) -> None:
        if self.mock:
            return
        client = self._ensure_real_client()
        await client.connect()

    async def disconnect(self) -> None:
        if self.mock:
            return
        if self._client is not None:
            try:
                await self._client.disconnect()
            finally:
                self._client = None

    async def start_login(self, phone: str) -> dict[str, Any]:
        """Start MTProto phone login. Returns dict with code_hash/next_step."""
        phone = (phone or "").strip()
        if not phone:
            raise TgAuthError("phone_required")
        if self.mock:
            # Deterministic mock code hash for tests.
            code_hash = "mock-code-hash-" + hashlib.sha256(phone.encode("utf-8")).hexdigest()[:12]
            self._phone_code_hash = code_hash
            self._phone = phone
            return {
                "ok": True,
                "mock": True,
                "phone_hash": phone_hash(phone),
                "code_hash": code_hash,
                "next_step": "code",
                "session_string": "",
                "message": "Mock login started. Use code 12345 (or any in mock).",
            }
        client = self._ensure_real_client()
        await client.connect()
        sent = await client.send_code_request(phone)
        self._phone_code_hash = sent.phone_code_hash
        self._phone = phone
        # Save pre-auth session so confirm_code can continue in stateless HTTP mode.
        pre_session = ""
        try:
            pre_session = client.session.save()
        except Exception:
            pre_session = ""
        return {
            "ok": True,
            "mock": False,
            "phone_hash": phone_hash(phone),
            "code_hash": sent.phone_code_hash,
            "next_step": "code",
            "session_string": pre_session,
            "message": "Code sent by Telegram.",
        }

    async def confirm_code(self, code_hash: str, code: str, password: str | None = None) -> dict[str, Any]:
        """Confirm login code; may require 2FA password."""
        if not code_hash:
            raise TgAuthError("code_hash_required")
        if not code and not password:
            raise TgAuthError("code_required")
        if self.mock:
            if self._phone_code_hash and code_hash != self._phone_code_hash:
                raise TgAuthError("code_hash_mismatch")
            # Mock rule: code "000000" -> password required; "999999" -> invalid; else ok.
            if password:
                session = "mock-session:password-ok:" + hashlib.sha256((code_hash + ":pwd").encode()).hexdigest()[:16]
                return {"ok": True, "mock": True, "authorized": True, "session_string": session,
                        "user": {"id": "mock-1", "name": "Mock User"}}
            if code.strip() == "000000":
                raise TgPasswordNeeded("2fa_password_required")
            if code.strip() == "999999":
                raise TgAuthError("invalid_code")
            session = "mock-session:" + hashlib.sha256((code_hash + ":" + code.strip()).encode()).hexdigest()[:16]
            return {"ok": True, "mock": True, "authorized": True, "session_string": session,
                    "user": {"id": "mock-1", "name": "Mock User"}}

        _, StringSession, SessionPasswordNeededError = _load_telethon()
        client = self._ensure_real_client()
        await client.connect()
        try:
            if password and not code:
                await client.sign_in(password=password)
            else:
                try:
                    await client.sign_in(phone=self._phone, code=(code or "").strip(), phone_code_hash=code_hash)
                except SessionPasswordNeededError as e:
                    if password:
                        await client.sign_in(password=password)
                    else:
                        raise TgPasswordNeeded("2fa_password_required") from e
        except TgPasswordNeeded:
            raise
        except Exception as e:
            msg = str(e) or "telegram_auth_failed"
            raise TgAuthError(msg) from e
        me = await client.get_me()
        session_string = client.session.save()
        user = {
            "id": str(getattr(me, "id", "") or ""),
            "name": " ".join(x for x in [getattr(me, "first_name", ""), getattr(me, "last_name", "")] if x).strip()
                    or str(getattr(me, "username", "") or "Telegram User"),
            "username": str(getattr(me, "username", "") or ""),
        }
        return {"ok": True, "mock": False, "authorized": True, "session_string": session_string, "user": user}

    async def list_dialogs(self, limit: int = 50) -> list[dict[str, Any]]:
        if self.mock:
            return self._mock_dialogs()[: max(1, min(int(limit), 200))]
        client = self._ensure_real_client()
        await client.connect()
        dialogs = []
        async for d in client.iter_dialogs(limit=max(1, min(int(limit), 200))):
            entity = d.entity
            chat_id = str(getattr(entity, "id", ""))
            # classify
            kind = "chat"
            if getattr(entity, "broadcast", False) or getattr(entity, "megagroup", False) is False and d.is_channel:
                # channel vs megagroup: broadcast flag is decisive
                pass
            if d.is_user:
                kind = "user"
            elif d.is_channel:
                kind = "channel" if getattr(entity, "broadcast", False) else "supergroup"
            elif d.is_group:
                kind = "chat"
            title = getattr(d, "name", None) or getattr(entity, "title", None) or ""
            handle = getattr(entity, "username", "") or ""
            last_ts = 0
            if getattr(d, "date", None):
                try:
                    last_ts = int(d.date.timestamp())
                except Exception:
                    last_ts = 0
            dialogs.append({
                "id": chat_id,
                "type": kind,
                "title": str(title),
                "handle": str(handle),
                "last_msg_ts": last_ts,
                "has_photo": bool(getattr(entity, "photo", None)),
                "meta": {"has_photo": bool(getattr(entity, "photo", None))},
            })
        return dialogs

    async def send_message(self, peer: str, text: str) -> dict[str, Any]:
        if not str(peer).strip():
            raise TgClientError("peer_required")
        if text is None or str(text) == "":
            raise TgClientError("text_required")
        if self.mock:
            return {"ok": True, "mock": True, "peer": str(peer), "message_id": f"mock-msg-{int(time.time()*1000)}"}
        client = self._ensure_real_client()
        await client.connect()
        # peer can be username/id; Telethon resolves common forms.
        target = peer
        try:
            if str(peer).lstrip("-").isdigit():
                target = int(peer)
        except Exception:
            target = peer
        msg = await client.send_message(target, text)
        return {"ok": True, "mock": False, "peer": str(peer), "message_id": str(getattr(msg, "id", ""))}

    @staticmethod
    def _invite_hash(target: str) -> str:
        raw = str(target or "").strip()
        if not raw:
            return ""
        low = raw.lower()
        if "://" not in raw and ("t.me/" in low or "telegram.me/" in low):
            raw = "https://" + raw
        if "://" in raw:
            try:
                path = unquote(urlparse(raw).path or "").strip("/")
            except Exception:
                return ""
            if path.startswith("joinchat/"):
                return path.split("/", 1)[1].strip()
            if path.startswith("+"):
                return path[1:].strip()
            return ""
        if raw.startswith("joinchat/"):
            return raw.split("/", 1)[1].strip()
        if raw.startswith("+"):
            return raw[1:].strip()
        return ""

    async def join_chat(self, target: str) -> dict[str, Any]:
        """Join a public chat/channel by @username or link, or a private invite link."""
        raw = str(target or "").strip()
        if not raw:
            raise TgClientError("target_required")
        if self.mock:
            return {"ok": True, "mock": True, "target": raw}
        from telethon.tl.functions.channels import JoinChannelRequest
        from telethon.tl.functions.messages import ImportChatInviteRequest
        from telethon import utils
        client = self._ensure_real_client()
        await client.connect()
        invite = self._invite_hash(raw)
        try:
            if invite:
                result = await client(ImportChatInviteRequest(invite))
            else:
                name = raw
                for prefix in ("https://t.me/", "http://t.me/", "t.me/",
                               "https://telegram.me/", "telegram.me/"):
                    if name.lower().startswith(prefix):
                        name = name[len(prefix):]
                        break
                name = name.strip().strip("/").lstrip("@")
                if not name:
                    raise TgClientError("bad_target")
                peer: Any = int(name) if name.lstrip("-").isdigit() else name
                result = await client(JoinChannelRequest(peer))
            chat_id = ""
            try:
                chats = getattr(result, "chats", None) or []
                if chats:
                    chat_id = str(utils.get_peer_id(chats[0]))
            except Exception:
                chat_id = ""
            return {"ok": True, "mock": False, "target": raw, "chat_id": chat_id}
        except TgClientError:
            raise
        except Exception as e:
            raise TgClientError(str(e) or "join_failed") from e

    async def leave_chat(self, chat_id: str) -> dict[str, Any]:
        """Leave a Telegram chat/channel (removes it from the account's dialogs)."""
        raw = str(chat_id or "").strip()
        if not raw:
            raise TgClientError("chat_id_required")
        if self.mock:
            return {"ok": True, "mock": True, "chat_id": raw}
        from telethon.tl.functions.channels import LeaveChannelRequest
        from telethon.tl.functions.messages import DeleteChatUserRequest
        from telethon.tl.types import Channel
        from telethon import utils
        client = self._ensure_real_client()
        await client.connect()
        try:
            peer: Any = int(raw) if raw.lstrip("-").isdigit() else raw
            entity = await client.get_entity(peer)
            if isinstance(entity, Channel):
                await client(LeaveChannelRequest(entity))
            else:
                me = await client.get_me()
                await client(DeleteChatUserRequest(
                    chat_id=utils.get_peer_id(entity), user_id=me.id))
            return {"ok": True, "mock": False, "chat_id": raw}
        except Exception as e:
            raise TgClientError(str(e) or "leave_failed") from e

    async def create_group(self, title: str, megagroup: bool = True,
                           about: str = "") -> dict[str, Any]:
        """Create a Telegram supergroup (megagroup=True) or broadcast channel."""
        name = str(title or "").strip()
        if not name:
            raise TgClientError("title_required")
        if len(name) > 128:
            raise TgClientError("title_too_long")
        desc = str(about or "").strip()[:255]
        if self.mock:
            return {"ok": True, "mock": True, "title": name,
                    "type": "supergroup" if megagroup else "channel"}
        from telethon.tl.functions.channels import CreateChannelRequest
        from telethon import utils
        client = self._ensure_real_client()
        await client.connect()
        try:
            kwargs: dict[str, Any] = {"title": name, "about": desc}
            if megagroup:
                kwargs["megagroup"] = True
            else:
                kwargs["broadcast"] = True
            result = await client(CreateChannelRequest(**kwargs))
            chat_id = ""
            try:
                chats = getattr(result, "chats", None) or []
                if chats:
                    chat_id = str(utils.get_peer_id(chats[0]))
            except Exception:
                chat_id = ""
            return {"ok": True, "mock": False, "title": name, "chat_id": chat_id,
                    "type": "supergroup" if megagroup else "channel"}
        except Exception as e:
            raise TgClientError(str(e) or "create_failed") from e

    async def get_chat_photo(self, chat_id: str) -> bytes | None:
        """Download a small profile photo for a Telegram dialog (chat_id)."""
        cid = str(chat_id or "").strip()
        if not cid:
            return None
        if self.mock:
            return None
        client = self._ensure_real_client()
        await client.connect()
        entity = None
        try:
            async for d in client.iter_dialogs(limit=300):
                e = getattr(d, "entity", None)
                if e is not None and str(getattr(e, "id", "")) == cid:
                    entity = e
                    break
        except Exception:
            entity = None
        if entity is None:
            try:
                entity = await client.get_entity(int(cid))
            except Exception:
                entity = None
        if entity is None:
            return None
        try:
            data = await client.download_profile_photo(entity, file=bytes, download_big=False)
        except Exception:
            return None
        if isinstance(data, (bytes, bytearray)) and data:
            return bytes(data)
        return None

    async def get_profile_photo(self) -> dict[str, Any]:
        """Return the account's Telegram profile photo as base64 for the space icon."""
        if self.mock:
            # 1x1 transparent PNG; enough to exercise the upload path in tests.
            png = ("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk"
                   "YPhfDwAChwGA60e6kgAAAABJRU5ErkJggg==")
            return {"ok": True, "mock": True, "data_b64": png, "mime": "image/png"}
        client = self._ensure_real_client()
        await client.connect()
        me = await client.get_me()
        if me is None:
            return {"ok": False, "error": "me_unavailable"}
        raw = await client.download_profile_photo(me, file=bytes, download_big=True)
        if not raw:
            return {"ok": False, "error": "no_photo"}
        mime = "image/jpeg"
        if raw[:8] == b"\x89PNG\r\n\x1a\n":
            mime = "image/png"
        elif raw[:4] == b"RIFF" and raw[8:12] == b"WEBP":
            mime = "image/webp"
        elif raw[:6] in (b"GIF87a", b"GIF89a"):
            mime = "image/gif"
        import base64
        return {"ok": True, "mock": False, "data_b64": base64.b64encode(raw).decode("ascii"), "mime": mime}


async def from_encrypted_session(enc_blob: str, nonce: str) -> TelegramBridgeClient:
    """Build client from encrypted session string (bridge_crypto)."""
    from bridge_crypto import decrypt_text

    session_string = decrypt_text(enc_blob, nonce)
    client = TelegramBridgeClient(session_string=session_string)
    return client
