#!/usr/bin/env python3
"""hydra-bridge service (MVP backend).

Local control-plane HTTP API for BridgeBot/mini-app.
- Binds to 127.0.0.1 by default.
- No real XMPP posting/sync worker yet (hooks/TODO), but login/dialog/mapping
  flows are implemented and testable (mock Telegram mode).

Endpoints (JSON POST unless noted):
- GET  /health
- GET  /status?owner_jid=...
- POST /link/start    {owner_jid, provider, phone}
- POST /link/code     {owner_jid, provider, code_hash, code}
- POST /link/password {owner_jid, provider, code_hash, password}
- POST /link/cancel   {owner_jid, provider}
- GET  /dialogs?owner_jid=&provider=&refresh=1
- POST /dialogs/select {owner_jid, provider, chat_ids:[...], enabled:true}
- POST /sync          {owner_jid, provider}
- POST /disconnect    {owner_jid, provider}
"""
from __future__ import annotations

import asyncio
import json
import os
import re
import sys
import threading
import time
import traceback
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any
from urllib.parse import parse_qs, urlparse

from bridge_crypto import BridgeCryptoError, decrypt_text, encrypt_text
from bridge_db import (
    clear_login_state,
    deterministic_room_jid,
    get_account_for_owner,
    get_login_state,
    get_or_create_account,
    get_room_mapping,
    get_session,
    list_accounts,
    list_dialog_cache,
    list_room_mappings,
    record_message,
    set_account_space,
    set_account_status,
    set_dialog_import_enabled,
    set_room_import_enabled,
    status_summary,
    update_account,
    upsert_dialog_cache,
    upsert_login_state,
    upsert_room_mapping,
    upsert_session,
    delete_session,
    init_db,
)
from tg_client import TgAuthError, TgClientError, TgPasswordNeeded, TelegramBridgeClient, phone_hash
try:
    from matrix_client import (  # type: ignore
        MatrixBridgeClient,
        MatrixBridgeError,
        MatrixAuthError,
    )
except Exception:  # pragma: no cover
    MatrixBridgeClient = None  # type: ignore
    MatrixBridgeError = Exception  # type: ignore
    MatrixAuthError = Exception  # type: ignore

BIND = os.environ.get("HG_BRIDGE_BIND", "127.0.0.1")
PORT = int(os.environ.get("HG_BRIDGE_PORT", "8790"))
SERVICE_NAME = "hydra-bridge"
VERSION = "0.2.0-mvp"
DOMAIN_MUC = os.environ.get("HG_MUC_DOMAIN", "conference.localhost")
# Serialize Telegram network/login/sync operations. Concurrent requests for the
# same account caused login-state races and 2FA SRP ID errors.
_TG_OP_LOCK = threading.Lock()


def _json(handler: BaseHTTPRequestHandler, code: int, payload: dict) -> None:
    body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    try:
        handler.send_response(code)
        handler.send_header("Content-Type", "application/json; charset=utf-8")
        handler.send_header("Content-Length", str(len(body)))
        handler.end_headers()
        handler.wfile.write(body)
    except (BrokenPipeError, ConnectionResetError):
        # Client (server-admin/browser) timed out and closed the connection.
        # The operation may still have completed server-side; nothing to do.
        return


def _run(coro):
    """Run async tg client call from sync HTTP handler."""
    return asyncio.run(coro)


AVATAR_DIR = os.environ.get("HG_BRIDGE_AVATAR_DIR", "/var/lib/hydra-bridge/avatars")
AVATAR_TTL_SEC = 7 * 86400


def _avatar_path(account_id: Any, chat_id: str) -> str:
    safe_id = re.sub(r"[^0-9_-]", "", str(account_id or "0")) or "0"
    safe_chat = re.sub(r"[^0-9_-]", "", str(chat_id or "")) or "0"
    return os.path.join(AVATAR_DIR, f"{safe_id}_{safe_chat}.img")


def _image_mime(raw: bytes) -> str:
    if raw.startswith(b"\x89PNG\r\n\x1a\n"):
        return "image/png"
    if raw.startswith(b"RIFF") and raw[8:12] == b"WEBP":
        return "image/webp"
    if raw.startswith(b"GIF87a") or raw.startswith(b"GIF89a"):
        return "image/gif"
    return "image/jpeg"


def _send_image(handler: BaseHTTPRequestHandler, raw: bytes, cache: str = "private, max-age=3600") -> None:
    try:
        handler.send_response(200)
        handler.send_header("Content-Type", _image_mime(raw))
        handler.send_header("Cache-Control", cache)
        handler.send_header("Content-Length", str(len(raw)))
        handler.end_headers()
        handler.wfile.write(raw)
    except (BrokenPipeError, ConnectionResetError):
        return


def _owner_provider(data: dict[str, Any], qs: dict[str, list[str]] | None = None) -> tuple[str, str]:
    qs = qs or {}
    owner = str(data.get("owner_jid") or (qs.get("owner_jid") or [""])[0] or "").strip().lower()
    provider = str(data.get("provider") or (qs.get("provider") or ["telegram"])[0] or "telegram").strip().lower()
    return owner, provider


def _require_owner_provider(owner: str, provider: str) -> tuple[bool, dict | None]:
    if not owner:
        return False, {"ok": False, "error": "owner_jid_required"}
    if provider not in ("telegram", "matrix"):
        return False, {"ok": False, "error": "unsupported_provider", "provider": provider}
    return True, None


def _enc_temp(obj: dict[str, Any]) -> tuple[str, str]:
    return encrypt_text(json.dumps(obj, ensure_ascii=False, separators=(",", ":")))


def _dec_temp(enc: str, nonce: str) -> dict[str, Any]:
    if not enc or not nonce:
        return {}
    try:
        raw = decrypt_text(enc, nonce)
        obj = json.loads(raw)
        return obj if isinstance(obj, dict) else {}
    except Exception:
        return {}


def _safe_account(acc: dict[str, Any] | None) -> dict[str, Any] | None:
    if not acc:
        return None
    # Never expose encrypted blobs/nonces.
    keep = {
        "id", "owner_jid", "provider", "external_user_id", "external_name", "space_slug",
        "status", "phone_hash", "login_hash", "last_error", "import_enabled", "created_at", "updated_at",
    }
    return {k: acc.get(k) for k in keep if k in acc}


def _load_client_for_account(acc: dict[str, Any]):
    provider = str(acc.get("provider") or "telegram").strip().lower()
    sess = get_session(int(acc["id"]))
    if provider == "matrix":
        if not sess:
            if (os.environ.get("BRIDGE_MX_MOCK") or os.environ.get("BRIDGE_TG_MOCK") or "").strip().lower() in ("1", "true", "yes", "on"):
                return MatrixBridgeClient({})
            raise MatrixBridgeError("matrix_session_missing")
        try:
            sess_dict = json.loads(decrypt_text(sess["enc_blob"], sess["nonce"]))
        except Exception:
            sess_dict = {}
        return MatrixBridgeClient(sess_dict)
    # telegram
    if not sess:
        if (os.environ.get("BRIDGE_TG_MOCK") or "").strip().lower() in ("1", "true", "yes", "on"):
            return TelegramBridgeClient(session_string="")
        raise TgClientError("telegram_session_missing")
    return TelegramBridgeClient(session_string=decrypt_text(sess["enc_blob"], sess["nonce"]))


def _provider_prefix(provider: str) -> str:
    provider = (provider or "telegram").strip().lower()
    return {"telegram": "tg", "matrix": "mx", "whatsapp": "wa"}.get(provider, provider[:2] or "br")


def _space_slug_for_account(acc: dict[str, Any]) -> str:
    """Stable private-space slug for a bridge account (valid for spaces.py)."""
    provider = str(acc.get("provider") or "telegram").strip().lower()
    pfx = _provider_prefix(provider)
    existing = str(acc.get("space_slug") or "").strip().lower()
    if existing.startswith(pfx + "_") and existing.endswith("_space"):
        return existing
    return f"{pfx}_{int(acc.get('id') or 0)}_space"


def _space_name_for_provider(provider: str) -> str:
    return "Matrix" if (provider or "").strip().lower() == "matrix" else "Telegram"


def _resolve_space_slug(owner_jid: str, account: dict[str, Any]) -> str:
    """Pick one canonical private space per owner+provider and drop empty duplicates.

    Reuses the account's saved slug, then an existing owned bridge space for the
    same provider. This keeps account re-links / stale slugs from creating a
    second "Matrix"/"Telegram" space. Empty provider-prefixed duplicates owned by
    the same user are removed after a canonical space is found.
    """
    provider = str(account.get("provider") or "telegram").strip().lower()
    pfx = _provider_prefix(provider)
    space_name = _space_name_for_provider(provider)
    fallback = _space_slug_for_account(account)
    try:
        if "/opt/haligali-server-admin" not in sys.path:
            sys.path.insert(0, "/opt/haligali-server-admin")
        from hg_panel.spaces import list_spaces_for, remove_space  # type: ignore
        spaces = list_spaces_for(owner_jid) or []
    except Exception:
        return fallback
    owner_lower = (owner_jid or "").strip().lower()

    def owned(s: dict[str, Any]) -> bool:
        if str(s.get("owner") or "").strip().lower() != owner_lower:
            return False
        slug = str(s.get("slug") or "").strip().lower()
        return slug.startswith(pfx + "_") and slug.endswith("_space")

    def bridge_like(s: dict[str, Any]) -> bool:
        desc = str(s.get("description") or "").strip().lower()
        return "мост" in desc

    def slug_of(s: dict[str, Any]) -> str:
        return str(s.get("slug") or "").strip().lower()

    candidates = [s for s in spaces if owned(s)]
    saved = str(account.get("space_slug") or "").strip().lower()
    saved_space = next((s for s in candidates if slug_of(s) == saved), None)
    with_peers = [s for s in candidates if s.get("peers")]
    marked = [s for s in candidates if bridge_like(s)]
    chosen: dict[str, Any] | None = None
    if saved_space is not None and saved_space.get("peers"):
        chosen = saved_space
    if chosen is None and with_peers:
        chosen = next((s for s in with_peers if bridge_like(s)), with_peers[0])
    if chosen is None and saved_space is not None and bridge_like(saved_space):
        chosen = saved_space
    if chosen is None and marked:
        chosen = marked[0]
    if chosen is None and saved_space is not None:
        chosen = saved_space
    if chosen is None and candidates:
        chosen = candidates[0]
    canonical = slug_of(chosen) if chosen is not None else fallback

    # Remove own empty duplicate provider spaces only (never spaces with
    # chats, and never unrelated non-provider spaces like Design Lab).
    for s in candidates:
        slug = str(s.get("slug") or "").strip().lower()
        if slug == canonical:
            continue
        if s.get("peers"):
            continue
        try:
            remove_space(owner_jid, slug)
        except Exception:
            pass
    return canonical


def _map_dialogs_to_rooms(acc: dict[str, Any], dialogs: list[dict[str, Any]],
                          space_slug: str = "", provider: str | None = None) -> list[dict[str, Any]]:
    provider = (provider or str(acc.get("provider") or "telegram")).strip().lower()
    aid = int(acc["id"])
    mappings = []
    for d in dialogs:
        chat_id = str(d.get("id") or d.get("external_chat_id") or "").strip()
        if not chat_id:
            continue
        chat_type = str(d.get("type") or d.get("external_chat_type") or "chat")
        existing = get_room_mapping(aid, chat_id)
        if existing and existing.get("room_jid"):
            room_jid = str(existing["room_jid"])
        else:
            room_jid = deterministic_room_jid(
                provider, chat_type, chat_id, DOMAIN_MUC, account_id=aid)
        upsert_room_mapping(
            account_id=aid,
            external_chat_id=chat_id,
            external_chat_type=chat_type,
            room_jid=room_jid,
            space_slug=space_slug or _space_slug_for_account(acc),
            title=str(d.get("title") or ""),
            import_enabled=1 if d.get("import_enabled") else 0,
        )
        mappings.append({
            "external_chat_id": chat_id,
            "type": chat_type,
            "title": str(d.get("title") or ""),
            "room_jid": room_jid,
            "import_enabled": 1 if d.get("import_enabled") else 0,
        })
    return mappings



def _sync_space_photo(owner_jid: str, slug: str, account: dict) -> str | None:
    """Copy the linked Telegram account's profile photo onto the space icon.

    Best-effort: returns an error string or None on success/no-photo. Called
    after the space exists so newly linked accounts get their avatar immediately.
    """
    try:
        client = _load_client_for_account(account)
        res = _run(client.get_profile_photo())
    except Exception as e:
        return f"photo_fetch:{e}"
    if not res or not res.get("ok") or not res.get("data_b64"):
        err = (res or {}).get("error") or "photo_unavailable"
        # No profile photo in Telegram is normal; not an error worth surfacing.
        return None if err == "no_photo" else f"photo:{err}"
    try:
        if "/opt/haligali-server-admin" not in sys.path:
            sys.path.insert(0, "/opt/haligali-server-admin")
        from hg_panel.spaces import set_space_photo
        _sp, err = set_space_photo(owner_jid, slug, res.get("data_b64") or "", res.get("mime") or "")
        if err:
            return f"space_photo:{err}"
        return None
    except Exception as e:
        return f"space_photo:{e}"


def _try_ensure_space_and_rooms(owner_jid: str, account: dict, mappings: list[dict]) -> dict:
    """Create/update the private bridge space, its MUC rooms and peers.

    Best-effort: errors are returned in `errors`, never raised.
    """
    result = {"space": None, "rooms_created": 0, "errors": []}
    provider = str(account.get("provider") or "telegram").strip().lower()
    slug = _resolve_space_slug(owner_jid, account)
    enabled_mappings = [m for m in mappings[:200] if m.get("import_enabled", True) and m.get("room_jid")]

    # 1) Ensure MUC rooms exist and are configured before adding them to the space.
    try:
        from bridge_xmpp import ensure_muc_room
        for m in enabled_mappings:
            r = ensure_muc_room(m["room_jid"], owner_jid, m.get("title") or "")
            if r.get("ok"):
                result["rooms_created"] += 1
            else:
                result["errors"].append(
                    f"room:{m.get('room_jid')}:{r.get('error') or r.get('out','')[:120]}"
                )
    except Exception as e:
        result["errors"].append(f"rooms:{e}")

    # 2) Create/update the owner's private bridge space with rooms as peers.
    try:
        if "/opt/haligali-server-admin" not in sys.path:
            sys.path.insert(0, "/opt/haligali-server-admin")
        from hg_panel.spaces import upsert_space
        room_peers = [str(m["room_jid"]) for m in enabled_mappings]
        if provider == "matrix":
            space_name = "Matrix"
            space_desc = "Импортированные чаты Matrix (мост). Комнаты без E2EE."
        else:
            space_name = "Telegram"
            space_desc = "Импортированные чаты Telegram (мост). Комнаты без E2EE."
        sp, err, _invite = upsert_space(owner_jid, {
            "slug": slug,
            "name": space_name,
            "description": space_desc,
            "visibility": "private",
            "joinMode": "approval",
            "listed": False,
            "peers": room_peers,
        })
        if err or not sp:
            result["errors"].append(f"space:{err or 'upsert_failed'}")
        else:
            result["space"] = sp
            set_account_space(int(account["id"]), slug)
            photo_err = _sync_space_photo(owner_jid, slug, account)
            if photo_err:
                result["errors"].append(photo_err)
    except Exception as e:
        result["errors"].append(f"space:{e}")
    return result

class Handler(BaseHTTPRequestHandler):
    server_version = "hydra-bridge/0.2"

    def log_message(self, fmt, *args):  # quieter; journald captures stderr/stdout
        return

    def _read_json(self) -> dict[str, Any]:
        length = int(self.headers.get("Content-Length") or "0")
        raw = self.rfile.read(length) if length > 0 else b"{}"
        try:
            data = json.loads(raw.decode("utf-8") or "{}")
        except Exception:
            raise ValueError("invalid_json")
        if not isinstance(data, dict):
            raise ValueError("invalid_json")
        return data

    def do_GET(self):  # noqa: N802
        parsed = urlparse(self.path)
        qs = parse_qs(parsed.query)
        try:
            if parsed.path == "/health":
                return _json(self, 200, {
                    "ok": True,
                    "service": SERVICE_NAME,
                    "version": VERSION,
                    "mode": "mock" if (os.environ.get("BRIDGE_TG_MOCK") or "").strip().lower() in ("1", "true", "yes", "on") else "real",
                })
            if parsed.path == "/status":
                owner, provider = _owner_provider({}, qs)
                if not owner:
                    return _json(self, 400, {"ok": False, "error": "owner_jid_required"})
                acc = get_account_for_owner(owner, provider)
                login = get_login_state(owner, provider)
                if acc and str(acc.get("status") or "").lower() == "active" and login:
                    # Stale login state left by an interrupted/overlapping login;
                    # the active account session is authoritative.
                    clear_login_state(owner, provider)
                    login = None
                provider_accounts = [
                    a for a in list_accounts(owner)
                    if str(a.get("provider") or "").strip().lower() == provider
                ]
                return _json(self, 200, {
                    "ok": True,
                    "status": status_summary(owner),
                    "accounts": [_safe_account(a) for a in provider_accounts],
                    "active_account": _safe_account(acc),
                    "login_state": {"step": login.get("step"), "expires_at": login.get("expires_at")} if login else None,
                })
            if parsed.path == "/dialogs":
                owner, provider = _owner_provider({}, qs)
                ok, err = _require_owner_provider(owner, provider)
                if not ok:
                    return _json(self, 400, err)
                acc = get_account_for_owner(owner, provider)
                if not acc:
                    return _json(self, 404, {"ok": False, "error": "account_not_found"})
                refresh = (qs.get("refresh") or ["0"])[0].strip().lower() in ("1", "true", "yes")
                dialogs = list_dialog_cache(int(acc["id"]), limit=int((qs.get("limit") or ["100"])[0]))
                missing_photo_flag = sum(1 for d in dialogs if "has_photo" not in d)
                if not refresh and dialogs and missing_photo_flag > max(5, len(dialogs) // 5):
                    # Old cache entries predate has_photo; refresh once so the
                    # mini-app knows which chats can show Telegram photos.
                    refresh = True
                if refresh:
                    with _TG_OP_LOCK:
                        client = _load_client_for_account(acc)
                        dialogs = _run(client.list_dialogs(limit=int((qs.get("limit") or ["50"])[0])))
                        upsert_dialog_cache(int(acc["id"]), dialogs)
                    dialogs = list_dialog_cache(int(acc["id"]), limit=int((qs.get("limit") or ["100"])[0]))
                mappings = list_room_mappings(int(acc["id"]))
                return _json(self, 200, {"ok": True, "account": _safe_account(acc), "dialogs": dialogs, "mappings": mappings})
            if parsed.path == "/dialogs/avatar":
                owner, provider = _owner_provider({}, qs)
                ok, err = _require_owner_provider(owner, provider)
                if not ok:
                    return _json(self, 400, err)
                acc = get_account_for_owner(owner, provider)
                if not acc:
                    return _json(self, 404, {"ok": False, "error": "account_not_found"})
                chat_id = str((qs.get("chat_id") or [""])[0] or "").strip()
                if not re.fullmatch(r"-?\d{1,20}", chat_id):
                    return _json(self, 400, {"ok": False, "error": "chat_id_required"})
                path = _avatar_path(acc["id"], chat_id)
                try:
                    if os.path.isfile(path) and (time.time() - os.path.getmtime(path)) < AVATAR_TTL_SEC:
                        with open(path, "rb") as f:
                            raw = f.read()
                        if raw:
                            return _send_image(self, raw)
                except OSError:
                    pass
                with _TG_OP_LOCK:
                    try:
                        client = _load_client_for_account(acc)
                        photo = _run(client.get_chat_photo(chat_id))
                    except Exception:
                        photo = None
                if not photo:
                    return _json(self, 404, {"ok": False, "error": "avatar_not_found"})
                try:
                    os.makedirs(AVATAR_DIR, exist_ok=True)
                    tmp = path + ".tmp"
                    with open(tmp, "wb") as f:
                        f.write(photo)
                    os.replace(tmp, path)
                except OSError:
                    pass
                return _send_image(self, photo)
            return _json(self, 404, {"ok": False, "error": "not_found"})
        except (TgClientError, TgAuthError, BridgeCryptoError) as e:
            return _json(self, 400, {"ok": False, "error": str(e)})
        except Exception:
            return _json(self, 500, {"ok": False, "error": "internal_error", "detail": "see_server_logs"})

    def do_POST(self):  # noqa: N802
        # One Telegram operation at a time keeps login/session state consistent.
        with _TG_OP_LOCK:
            return self._handle_post()

    def _handle_post(self):  # noqa: N802
        parsed = urlparse(self.path)
        try:
            data = self._read_json()
        except ValueError:
            return _json(self, 400, {"ok": False, "error": "invalid_json"})
        owner, provider = _owner_provider(data)
        ok, err = _require_owner_provider(owner, provider)
        if not ok:
            # allow cancel/disconnect to be idempotent for unknown provider? keep strict
            return _json(self, 400, err)

        try:
            if parsed.path == "/link/start":
                if provider == "matrix":
                    homeserver = str(data.get("homeserver") or data.get("homeserver_url") or "").strip().rstrip("/")
                    username = str(data.get("username") or data.get("user") or "").strip()
                    password = str(data.get("password") or "").strip()
                    if not homeserver or not username:
                        return _json(self, 400, {"ok": False, "error": "homeserver_and_username_required"})
                    acc = get_or_create_account(owner, provider)
                    update_account(int(acc["id"]), external_name=username, login_hash="", last_error="", status="pending")
                    if password:
                        client = MatrixBridgeClient({})
                        try:
                            res = _run(client.login_password(homeserver, username, password))
                        except Exception as e:
                            set_account_status(int(acc["id"]), "error", str(e))
                            return _json(self, 400, {"ok": False, "error": str(e), "provider": provider})
                        sess = client.session_dict()
                        if sess:
                            enc_s, nonce_s = encrypt_text(json.dumps(sess, ensure_ascii=False))
                            upsert_session(int(acc["id"]), enc_s, nonce_s)
                        user = res.get("user") or {}
                        update_account(int(acc["id"]),
                                       status="active",
                                       external_user_id=str(user.get("user_id") or user.get("id") or ""),
                                       external_name=str(user.get("name") or username),
                                       last_error="")
                        clear_login_state(owner, provider)
                        return _json(self, 200, {"ok": True, "provider": provider, "step": "authorized",
                                                 "account": _safe_account(get_account_for_owner(owner, provider)),
                                                 "mock": bool(res.get("mock"))})
                    # No password -> store temp state awaiting password
                    temp = {"homeserver": homeserver, "username": username}
                    enc, nonce = _enc_temp(temp)
                    upsert_login_state(owner, provider, "awaiting_password", enc, nonce, ttl_sec=600)
                    set_account_status(int(acc["id"]), "pending", "")
                    return _json(self, 200, {"ok": True, "provider": provider, "step": "awaiting_password",
                                             "account": _safe_account(acc),
                                             "message": "Введите пароль Matrix"})
                phone = str(data.get("phone") or "").strip()
                if not phone:
                    return _json(self, 400, {"ok": False, "error": "phone_required"})
                acc = get_or_create_account(owner, provider)
                update_account(int(acc["id"]), phone_hash=phone_hash(phone), login_hash="", last_error="", status="pending")
                client = TelegramBridgeClient()
                res = _run(client.start_login(phone))
                temp = {
                    "phone_hash": res.get("phone_hash") or phone_hash(phone),
                    "code_hash": res.get("code_hash"),
                    "pre_session": res.get("session_string") or "",
                    "phone": phone,  # encrypted in temp state; wiped on completion/cancel
                }
                enc, nonce = _enc_temp(temp)
                upsert_login_state(owner, provider, "awaiting_code", enc, nonce, ttl_sec=600)
                return _json(self, 200, {
                    "ok": True,
                    "provider": provider,
                    "step": "awaiting_code",
                    "account": _safe_account(get_account_for_owner(owner, provider)),
                    "code_hash": res.get("code_hash"),
                    "message": res.get("message"),
                    "mock": bool(res.get("mock")),
                })

            if parsed.path == "/link/code":
                if provider == "matrix":
                    return _json(self, 400, {"ok": False, "error": "not_supported_for_matrix"})
                code = str(data.get("code") or "").strip()
                password = str(data.get("password") or "")
                code_hash = str(data.get("code_hash") or "").strip()
                login = get_login_state(owner, provider)
                if not login or login.get("step") not in ("awaiting_code", "awaiting_password"):
                    return _json(self, 400, {"ok": False, "error": "login_not_started"})
                temp = _dec_temp(login.get("temp_json_enc") or "", login.get("temp_nonce") or "")
                stored_hash = str(temp.get("code_hash") or "").strip()
                if not code_hash:
                    code_hash = stored_hash
                if not code_hash:
                    return _json(self, 400, {"ok": False, "error": "code_hash_required"})
                if stored_hash and stored_hash != code_hash:
                    return _json(self, 400, {"ok": False, "error": "code_hash_mismatch"})
                password_step = login.get("step") == "awaiting_password" or (bool(password) and not code)
                if password_step and not password:
                    return _json(self, 400, {"ok": False, "error": "password_required"})
                if not password_step and not code:
                    return _json(self, 400, {"ok": False, "error": "code_required"})
                acc = get_or_create_account(owner, provider)
                pre_session = str(temp.get("pre_session") or "")
                client = TelegramBridgeClient(session_string=pre_session)
                # restore phone context for Telethon sign_in
                client._phone = str(temp.get("phone") or "")
                client._phone_code_hash = code_hash
                try:
                    if password_step:
                        res = _run(client.confirm_code(code_hash, code="", password=password))
                    else:
                        res = _run(client.confirm_code(code_hash, code, password=password or None))
                except TgPasswordNeeded:
                    # keep code_hash/pre_session for password step
                    temp["code_hash"] = code_hash
                    try:
                        if client._client is not None:
                            temp["pre_session"] = client._client.session.save()
                    except Exception:
                        pass
                    enc, nonce = _enc_temp(temp)
                    upsert_login_state(owner, provider, "awaiting_password", enc, nonce, ttl_sec=600)
                    set_account_status(int(acc["id"]), "pending", "2fa_password_required")
                    return _json(self, 200, {"ok": True, "step": "awaiting_password", "provider": provider,
                                             "account": _safe_account(acc),
                                             "message": "2FA password required"})
                # success
                sess = str(res.get("session_string") or "")
                if sess:
                    enc_s, nonce_s = encrypt_text(sess)
                    upsert_session(int(acc["id"]), enc_s, nonce_s)
                user = res.get("user") or {}
                update_account(int(acc["id"]),
                               status="active",
                               external_user_id=str(user.get("id") or ""),
                               external_name=str(user.get("name") or ""),
                               login_hash=code_hash,
                               last_error="")
                clear_login_state(owner, provider)
                return _json(self, 200, {"ok": True, "step": "authorized", "provider": provider,
                                         "account": _safe_account(get_account_for_owner(owner, provider)),
                                         "mock": bool(res.get("mock"))})

            if parsed.path == "/link/password":
                if provider == "matrix":
                    password = str(data.get("password") or "").strip()
                    if not password:
                        return _json(self, 400, {"ok": False, "error": "password_required"})
                    login = get_login_state(owner, provider)
                    if not login or login.get("step") not in ("awaiting_password",):
                        return _json(self, 400, {"ok": False, "error": "login_not_started"})
                    temp = _dec_temp(login.get("temp_json_enc") or "", login.get("temp_nonce") or "")
                    homeserver = str(temp.get("homeserver") or "").strip().rstrip("/")
                    username = str(temp.get("username") or "").strip()
                    if not homeserver or not username:
                        return _json(self, 400, {"ok": False, "error": "login_not_started"})
                    acc = get_or_create_account(owner, provider)
                    client = MatrixBridgeClient({})
                    try:
                        res = _run(client.login_password(homeserver, username, password))
                    except Exception as e:
                        set_account_status(int(acc["id"]), "error", str(e))
                        return _json(self, 400, {"ok": False, "error": str(e), "provider": provider})
                    sess = client.session_dict()
                    if sess:
                        enc_s, nonce_s = encrypt_text(json.dumps(sess, ensure_ascii=False))
                        upsert_session(int(acc["id"]), enc_s, nonce_s)
                    user = res.get("user") or {}
                    update_account(int(acc["id"]),
                                   status="active",
                                   external_user_id=str(user.get("user_id") or user.get("id") or ""),
                                   external_name=str(user.get("name") or username),
                                   login_hash="",
                                   last_error="")
                    clear_login_state(owner, provider)
                    return _json(self, 200, {"ok": True, "step": "authorized", "provider": provider,
                                             "account": _safe_account(get_account_for_owner(owner, provider)),
                                             "mock": bool(res.get("mock"))})
                code_hash = str(data.get("code_hash") or "").strip()
                password = str(data.get("password") or "")
                if not password:
                    return _json(self, 400, {"ok": False, "error": "password_required"})
                login = get_login_state(owner, provider)
                if not login or login.get("step") not in ("awaiting_password", "awaiting_code"):
                    return _json(self, 400, {"ok": False, "error": "login_not_started"})
                temp = _dec_temp(login.get("temp_json_enc") or "", login.get("temp_nonce") or "")
                stored_hash = str(temp.get("code_hash") or "").strip()
                if not code_hash:
                    code_hash = stored_hash
                if not code_hash:
                    return _json(self, 400, {"ok": False, "error": "code_hash_required"})
                if stored_hash and stored_hash != code_hash:
                    return _json(self, 400, {"ok": False, "error": "code_hash_mismatch"})
                acc = get_or_create_account(owner, provider)
                pre_session = str(temp.get("pre_session") or "")
                client = TelegramBridgeClient(session_string=pre_session)
                client._phone = str(temp.get("phone") or "")
                client._phone_code_hash = code_hash
                res = _run(client.confirm_code(code_hash, code="", password=password))
                sess = str(res.get("session_string") or "")
                if sess:
                    enc_s, nonce_s = encrypt_text(sess)
                    upsert_session(int(acc["id"]), enc_s, nonce_s)
                user = res.get("user") or {}
                update_account(int(acc["id"]),
                               status="active",
                               external_user_id=str(user.get("id") or ""),
                               external_name=str(user.get("name") or ""),
                               login_hash=code_hash,
                               last_error="")
                clear_login_state(owner, provider)
                return _json(self, 200, {"ok": True, "step": "authorized", "provider": provider,
                                         "account": _safe_account(get_account_for_owner(owner, provider)),
                                         "mock": bool(res.get("mock"))})

            if parsed.path == "/link/cancel":
                clear_login_state(owner, provider)
                return _json(self, 200, {"ok": True, "provider": provider, "cancelled": True})

            if parsed.path == "/dialogs/select":
                acc = get_account_for_owner(owner, provider)
                if not acc:
                    return _json(self, 404, {"ok": False, "error": "account_not_found"})
                enabled = bool(data.get("enabled", True))
                chat_ids = data.get("chat_ids") or []
                if data.get("all"):
                    dialogs = list_dialog_cache(int(acc["id"]), limit=500)
                    chat_ids = [str(d["external_chat_id"]) for d in dialogs]
                if not isinstance(chat_ids, list) or not chat_ids:
                    return _json(self, 400, {"ok": False, "error": "chat_ids_required"})
                updated = 0
                for cid in chat_ids:
                    cid_s = str(cid).strip()
                    if not cid_s:
                        continue
                    if set_dialog_import_enabled(int(acc["id"]), cid_s, enabled):
                        updated += 1
                    # also reflect in room_map if exists
                    set_room_import_enabled(int(acc["id"]), cid_s, enabled)
                return _json(self, 200, {"ok": True, "updated": updated, "enabled": enabled})

            if parsed.path == "/sync":
                # MVP: refresh dialogs + ensure room mappings for the selected chats.
                acc = get_account_for_owner(owner, provider)
                if not acc:
                    return _json(self, 404, {"ok": False, "error": "account_not_found"})
                client = _load_client_for_account(acc)
                limit = int(data.get("limit") or 100)
                dialogs = _run(client.list_dialogs(limit=limit))
                upsert_dialog_cache(int(acc["id"]), dialogs)
                cached = list_dialog_cache(int(acc["id"]), limit=500)
                cached_ids = [str(d.get("external_chat_id") or "").strip() for d in cached]
                cached_ids = [cid for cid in cached_ids if cid]
                raw_ids = data.get("chat_ids")
                explicit = isinstance(raw_ids, list)
                if explicit:
                    wanted = {str(x).strip() for x in raw_ids if str(x).strip()}
                    selected_ids = {cid for cid in cached_ids if cid in wanted}
                else:
                    # Preserve explicit checkbox selection; if nothing was selected
                    # yet (first sync from legacy clients), synchronize everything.
                    selected_ids = {
                        str(d.get("external_chat_id")) for d in cached if d.get("import_enabled")
                    }
                    if not selected_ids:
                        selected_ids = set(cached_ids)
                for cid in cached_ids:
                    enabled = cid in selected_ids
                    set_dialog_import_enabled(int(acc["id"]), cid, enabled)
                    set_room_import_enabled(int(acc["id"]), cid, enabled)
                selected_dialogs = []
                for d in cached:
                    cid = str(d.get("external_chat_id") or "")
                    if cid in selected_ids:
                        item = dict(d)
                        item["import_enabled"] = 1
                        selected_dialogs.append(item)
                space_slug = _space_slug_for_account(acc)
                mappings = _map_dialogs_to_rooms(acc, selected_dialogs, space_slug, provider=provider)
                side = _try_ensure_space_and_rooms(owner, acc, mappings)
                synced_chat_ids = [str(m.get("external_chat_id")) for m in mappings]
                return _json(self, 200, {
                    "ok": True,
                    "provider": provider,
                    "account": _safe_account(get_account_for_owner(owner, provider)),
                    "dialogs_count": len(dialogs),
                    "mappings_count": len(mappings),
                    "mappings": mappings,
                    "synced_chat_ids": synced_chat_ids,
                    "space": side.get("space"),
                    "rooms_created": side.get("rooms_created", 0),
                    "side_errors": side.get("errors", []),
                    "note": f"Sync: selected dialogs mapped to MUC rooms and private {space_slug}; relay worker mirrors messages both ways.",
                })

            if parsed.path in ("/dialogs/join", "/dialogs/create"):
                if provider == "matrix":
                    return _json(self, 400, {"ok": False, "error": "not_supported_for_matrix"})
                if not acc:
                    return _json(self, 404, {"ok": False, "error": "no_account"})
                aid = int(acc["id"])
                client = _load_client_for_account(acc)
                if parsed.path == "/dialogs/join":
                    target = str(data.get("target") or data.get("link") or "").strip()
                    if not target:
                        return _json(self, 400, {"ok": False, "error": "target_required"})
                    op_result = _run(client.join_chat(target))
                    op_name = "joined"
                else:
                    title = str(data.get("title") or "").strip()
                    if not title:
                        return _json(self, 400, {"ok": False, "error": "title_required"})
                    kind = str(data.get("kind") or "").strip().lower()
                    megagroup = data.get("megagroup", True)
                    if isinstance(megagroup, str):
                        megagroup = megagroup.strip().lower() not in ("0", "false", "no")
                    if kind in ("channel", "broadcast"):
                        megagroup = False
                    elif kind in ("group", "supergroup", "megagroup"):
                        megagroup = True
                    op_result = _run(client.create_group(
                        title, megagroup=bool(megagroup),
                        about=str(data.get("about") or "")))
                    op_name = "created"
                try:
                    dialogs = _run(client.list_dialogs(limit=200))
                except Exception:
                    dialogs = []
                if dialogs:
                    upsert_dialog_cache(aid, dialogs)
                cached = list_dialog_cache(aid, limit=500)
                target_id = str(op_result.get("chat_id") or "").strip()
                target_dialog = None
                if target_id:
                    for d in cached:
                        if str(d.get("id")) == target_id:
                            target_dialog = dict(d)
                            break
                if target_dialog is None:
                    # Fallback when Telegram did not echo chat_id: pick the
                    # matching handle/title, otherwise the freshest dialog.
                    needle = str(data.get("target") or data.get("title") or "").strip().lstrip("@").lower()
                    for d in cached:
                        t = str(d.get("title") or "").lower()
                        h = str(d.get("handle") or "").lower()
                        if needle and (needle in t or needle == h or needle in h):
                            target_dialog = dict(d)
                            target_id = str(d.get("id") or "")
                            break
                    if target_dialog is None and cached:
                        target_dialog = dict(cached[0])
                        target_id = str(target_dialog.get("id") or "")
                if target_dialog is None or not target_id:
                    return _json(self, 502, {
                        "ok": False, "error": "chat_not_found_after_sync",
                        "result": op_result,
                    })
                target_dialog["import_enabled"] = 1
                set_dialog_import_enabled(aid, target_id, 1)
                set_room_import_enabled(aid, target_id, 1)
                space_slug = _space_slug_for_account(acc)
                _map_dialogs_to_rooms(acc, [target_dialog], space_slug, provider=provider)
                side = _try_ensure_space_and_rooms(
                    owner, acc, list_room_mappings(aid))
                return _json(self, 200, {
                    "ok": True,
                    "provider": provider,
                    "account": _safe_account(acc),
                    op_name: op_result,
                    "chat": target_dialog,
                    "synced_chat_ids": [target_id],
                    "side_errors": side,
                })

            if parsed.path == "/dialogs/leave":
                if provider == "matrix":
                    return _json(self, 400, {"ok": False, "error": "not_supported_for_matrix"})
                if not acc:
                    return _json(self, 404, {"ok": False, "error": "no_account"})
                aid = int(acc["id"])
                chat_id = str(data.get("chat_id") or "").strip()
                if not chat_id:
                    return _json(self, 400, {"ok": False, "error": "chat_id_required"})
                client = _load_client_for_account(acc)
                op_result = _run(client.leave_chat(chat_id))
                try:
                    dialogs = _run(client.list_dialogs(limit=200))
                    if dialogs:
                        upsert_dialog_cache(aid, dialogs)
                except Exception:
                    pass
                set_dialog_import_enabled(aid, chat_id, 0)
                set_room_import_enabled(aid, chat_id, 0)
                side = _try_ensure_space_and_rooms(
                    owner, acc, list_room_mappings(aid))
                return _json(self, 200, {
                    "ok": True,
                    "provider": provider,
                    "account": _safe_account(acc),
                    "left": chat_id,
                    "result": op_result,
                    "side_errors": side,
                })

            if parsed.path == "/disconnect":
                acc = get_account_for_owner(owner, provider)
                changed = 0
                if acc:
                    # best-effort client disconnect; do not fail hard
                    try:
                        sess = get_session(int(acc["id"]))
                        if sess:
                            client = TelegramBridgeClient(session_string=decrypt_text(sess["enc_blob"], sess["nonce"]))
                        else:
                            client = TelegramBridgeClient()
                        _run(client.disconnect())
                    except Exception:
                        pass
                    delete_session(int(acc["id"]))
                    set_account_status(int(acc["id"]), "disabled", "")
                    changed = 1
                clear_login_state(owner, provider)
                return _json(self, 200, {"ok": True, "provider": provider, "disabled_accounts": changed})

            return _json(self, 404, {"ok": False, "error": "not_found"})

        except TgPasswordNeeded:
            return _json(self, 200, {"ok": True, "step": "awaiting_password", "provider": provider,
                                     "message": "2FA password required"})
        except (TgAuthError, TgClientError, BridgeCryptoError) as e:
            # store last error on account when possible
            acc = get_account_for_owner(owner, provider)
            if acc:
                try:
                    set_account_status(int(acc["id"]), "error", str(e)[:500])
                except Exception:
                    pass
            return _json(self, 400, {"ok": False, "error": str(e)})
        except Exception:
            # Do not leak traceback to client.
            traceback.print_exc()
            return _json(self, 500, {"ok": False, "error": "internal_error"})


def main() -> None:
    init_db()
    server = ThreadingHTTPServer((BIND, PORT), Handler)
    print(f"[{SERVICE_NAME}] listening on http://{BIND}:{PORT} ({VERSION})", flush=True)
    server.serve_forever()


if __name__ == "__main__":
    main()
