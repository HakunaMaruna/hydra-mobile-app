"""Matrix client wrapper for hydra-bridge (MVP).

Client-style bridge from a single Matrix account (user access token) into Hydra.
Only open (unencrypted) rooms are synced; Matrix Spaces are excluded.

Real mode uses the Matrix Client-Server API over HTTPS via urllib.
Mock mode (MATRIX_MOCK=1 / BRIDGE_MX_MOCK=1) provides a deterministic demo
account and room list (including a Space to verify filtering) without network.
"""

from __future__ import annotations

import asyncio
import base64
import hashlib
import json
import os
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from typing import Any


def _mock_enabled() -> bool:
    for k in ("MATRIX_MOCK", "BRIDGE_MX_MOCK", "BRIDGE_MATRIX_MOCK"):
        if os.environ.get(k, "").strip().lower() in ("1", "true", "yes", "on"):
            return True
    return False


class MatrixBridgeError(RuntimeError):
    pass


class MatrixAuthError(MatrixBridgeError):
    pass


class MatrixBridgeClient:
    def __init__(self, session: dict[str, Any] | None = None):
        self.session = dict(session or {})
        self.homeserver = str(self.session.get("homeserver") or "").rstrip("/")
        self.user_id = str(self.session.get("user_id") or "")
        self.access_token = str(self.session.get("access_token") or "")
        self.device_id = str(self.session.get("device_id") or "")

    # ---------- helpers ----------

    def _url(self, path: str) -> str:
        if not path.startswith("/"):
            path = "/" + path
        return self.homeserver + path

    def _request(self, method: str, path: str, *, data: Any = None, timeout: float = 30.0,
                 token: str | None = None) -> tuple[dict[str, Any], int]:
        url = self._url(path)
        headers = {"Accept": "application/json"}
        tok = token if token is not None else self.access_token
        if tok:
            headers["Authorization"] = "Bearer " + tok
        body = None
        if data is not None:
            body = json.dumps(data, ensure_ascii=False).encode("utf-8")
            headers["Content-Type"] = "application/json; charset=utf-8"
        req = urllib.request.Request(url, data=body, method=method.upper(), headers=headers)
        try:
            with urllib.request.urlopen(req, timeout=timeout) as resp:
                raw = resp.read()
                try:
                    payload = json.loads(raw.decode("utf-8", errors="replace")) if raw else {}
                except Exception:
                    payload = {"raw": raw.decode("utf-8", errors="replace")}
                if not isinstance(payload, dict):
                    payload = {"data": payload}
                return payload, int(resp.status or 200)
        except urllib.error.HTTPError as e:
            try:
                raw = e.read()
            except Exception:
                raw = b""
            try:
                payload = json.loads(raw.decode("utf-8", errors="replace")) if raw else {}
            except Exception:
                payload = {"error": raw.decode("utf-8", errors="replace")}
            if not isinstance(payload, dict):
                payload = {"data": payload}
            payload.setdefault("http_status", int(getattr(e, "code", 500) or 500))
            return payload, int(getattr(e, "code", 500) or 500)
        except urllib.error.URLError as e:
            raise MatrixBridgeError(f"network_error:{e}") from e
        except TimeoutError as e:
            raise MatrixBridgeError("timeout") from e

    def _request_bytes(self, path: str, *, timeout: float = 30.0) -> tuple[bytes, str, int]:
        """Authenticated GET for media; returns (bytes, content-type, status)."""
        headers = {}
        if self.access_token:
            headers["Authorization"] = "Bearer " + self.access_token
        req = urllib.request.Request(self._url(path), method="GET", headers=headers)
        try:
            with urllib.request.urlopen(req, timeout=timeout) as resp:
                ctype = str(resp.headers.get("Content-Type") or "application/octet-stream")
                return resp.read(), ctype, int(resp.status or 200)
        except urllib.error.HTTPError as e:
            try:
                e.read()
            except Exception:
                pass
            return b"", "", int(getattr(e, "code", 500) or 500)
        except (urllib.error.URLError, TimeoutError) as e:
            raise MatrixBridgeError(f"network_error:{e}") from e

    async def download_mxc(self, mxc: str, thumbnail: bool = False) -> dict[str, Any]:
        """Download a Matrix mxc:// avatar into raw bytes + mime.

        Room avatars use a small thumbnail when available so room vCard
        stanzas stay small enough for ejabberd.
        """
        raw = str(mxc or "").strip()
        if not raw.startswith("mxc://"):
            return {"ok": False, "error": "bad_mxc"}
        host, _, media_id = raw[len("mxc://"):].partition("/")
        if not host or not media_id:
            return {"ok": False, "error": "bad_mxc"}
        q = urllib.parse.quote(host, safe="") + "/" + urllib.parse.quote(media_id, safe="")
        if thumbnail:
            # ejabberd drops oversized vCard stanzas; pick the largest
            # thumbnail that safely fits (roughly <= 28 KB raw).
            best: dict[str, Any] | None = None
            for size in (96, 64, 48, 32):
                qs = f"?width={size}&height={size}&method=scale"
                paths = (
                    f"/_matrix/client/v1/media/thumbnail/{q}{qs}",
                    f"/_matrix/media/v3/thumbnail/{q}{qs}",
                )
                for path in paths:
                    data, ctype, status = await asyncio.to_thread(self._request_bytes, path)
                    if status < 400 and data:
                        item = {"ok": True, "data": data, "mime": ctype or "image/jpeg"}
                        if best is None or len(data) < len(best["data"]):
                            best = item
                        if len(data) <= 28000:
                            return item
            if best is not None:
                return best
        paths = [
            f"/_matrix/client/v1/media/download/{q}",
            f"/_matrix/media/v3/download/{q}",
        ]
        for path in paths:
            data, ctype, status = await asyncio.to_thread(self._request_bytes, path)
            if status < 400 and data:
                return {"ok": True, "data": data, "mime": ctype or "image/jpeg"}
        return {"ok": False, "error": "download_failed"}

    async def get_room_state(self, room_id: str) -> dict[str, Any]:
        if _mock_enabled():
            return {"ok": True, "room_id": room_id, "title": room_id, "avatar_url": "",
                    "is_space": False, "encrypted": False, "member_names": {}}
        if not self.homeserver or not self.access_token:
            return {"ok": False, "error": "not_logged_in"}
        rid = urllib.parse.quote(str(room_id), safe="")
        data, status = await asyncio.to_thread(
            self._request, "GET", f"/_matrix/client/v3/rooms/{rid}/state")
        events: Any = data
        if isinstance(data, dict) and isinstance(data.get("data"), list):
            events = data["data"]
        if status >= 400 or not isinstance(events, list):
            return {"ok": False, "error": f"state_failed_http_{status}"}
        out: dict[str, Any] = {
            "ok": True, "room_id": room_id, "title": "", "avatar_url": "",
            "is_space": False, "encrypted": False, "member_names": {},
        }
        for ev in events:
            if not isinstance(ev, dict):
                continue
            et = str(ev.get("type") or "")
            content = ev.get("content") if isinstance(ev.get("content"), dict) else {}
            if et == "m.room.create":
                out["is_space"] = content.get("type") == "m.space"
            elif et == "m.room.name":
                out["title"] = str(content.get("name") or "").strip()
            elif et == "m.room.avatar":
                out["avatar_url"] = str(content.get("url") or "").strip()
            elif et == "m.room.encryption":
                out["encrypted"] = True
            elif et == "m.room.member" and content.get("membership") == "join":
                state_key = str(ev.get("state_key") or "")
                name = str(content.get("displayname") or "").strip()
                if state_key and name:
                    out["member_names"][state_key] = name
        return out

    async def get_room_messages(self, room_id: str, limit: int = 20) -> dict[str, Any]:
        if _mock_enabled():
            return {"ok": True, "messages": []}
        if not self.homeserver or not self.access_token:
            return {"ok": False, "error": "not_logged_in"}
        rid = urllib.parse.quote(str(room_id), safe="")
        params = {"dir": "b", "limit": str(max(1, min(int(limit or 20), 100)))}
        data, status = await asyncio.to_thread(
            self._request, "GET",
            f"/_matrix/client/v3/rooms/{rid}/messages?" + urllib.parse.urlencode(params))
        if status >= 400 or not isinstance(data, dict):
            return {"ok": False, "error": f"messages_failed_http_{status}"}
        out: list[dict[str, Any]] = []
        for ev in data.get("chunk") or []:
            if not isinstance(ev, dict) or ev.get("type") != "m.room.message":
                continue
            content = ev.get("content") if isinstance(ev.get("content"), dict) else {}
            msgtype = str(content.get("msgtype") or "")
            if msgtype not in ("m.text", "m.notice", "m.emote"):
                continue
            rel = content.get("m.relates_to") if isinstance(content.get("m.relates_to"), dict) else {}
            if rel.get("rel_type") == "m.replace":
                continue
            body = str(content.get("body") or "").strip()
            if not body:
                continue
            eid = str(ev.get("event_id") or "")
            try:
                ts = int(ev.get("origin_server_ts") or 0) // 1000
            except Exception:
                ts = 0
            out.append({
                "event_id": eid,
                "sender": str(ev.get("sender") or ""),
                "ts": ts,
                "body": body,
            })
        out.reverse()
        return {"ok": True, "messages": out}

    async def sync_once(self, since: str = "", timeout: int = 0) -> dict[str, Any]:
        if _mock_enabled():
            return {"ok": True, "next_batch": since or "mock-batch", "rooms": {"join": {}}}
        if not self.homeserver or not self.access_token:
            return {"ok": False, "error": "not_logged_in"}
        params: dict[str, str] = {"timeout": str(max(0, int(timeout or 0)))}
        if since:
            params["since"] = since
        data, status = await asyncio.to_thread(
            self._request, "GET",
            "/_matrix/client/v3/sync?" + urllib.parse.urlencode(params),
            timeout=max(30.0, float(timeout or 0) / 1000.0 + 15.0))
        if status >= 400 or not isinstance(data, dict):
            return {"ok": False, "error": f"sync_failed_http_{status}"}
        data["ok"] = True
        return data

    async def send_text(self, room_id: str, text: str) -> dict[str, Any]:
        if _mock_enabled():
            return {"ok": True, "event_id": "$mock-" + uuid.uuid4().hex, "mock": True}
        if not self.homeserver or not self.access_token:
            return {"ok": False, "error": "not_logged_in"}
        rid = urllib.parse.quote(str(room_id), safe="")
        txn = uuid.uuid4().hex
        data, status = await asyncio.to_thread(
            self._request, "PUT",
            f"/_matrix/client/v3/rooms/{rid}/send/m.room.message/{txn}",
            data={"msgtype": "m.text", "body": str(text)})
        if status >= 400 or not isinstance(data, dict) or not data.get("event_id"):
            return {"ok": False, "error": (data or {}).get("error") or f"http_{status}"}
        return {"ok": True, "event_id": str(data.get("event_id"))}

    def _mock_dialogs(self) -> list[dict[str, Any]]:
        # Includes a Space to verify filtering on the client side.
        return [
            {"id": "!room1:matrix.org", "external_chat_id": "!room1:matrix.org",
             "title": "Hydra Bridge Test", "type": "group", "external_chat_type": "group",
             "handle": "", "has_photo": False, "import_enabled": False, "synced": False},
            {"id": "!dm2:matrix.org", "external_chat_id": "!dm2:matrix.org",
             "title": "Alice (DM)", "type": "private", "external_chat_type": "private",
             "handle": "alice", "has_photo": False, "import_enabled": False, "synced": False},
            {"id": "!space3:matrix.org", "external_chat_id": "!space3:matrix.org",
             "title": "My Space (should be excluded)", "type": "space", "external_chat_type": "space",
             "handle": "", "has_photo": False, "import_enabled": False, "synced": False},
            {"id": "!chan4:matrix.org", "external_chat_id": "!chan4:matrix.org",
             "title": "Announcements", "type": "channel", "external_chat_type": "channel",
             "handle": "ann", "has_photo": False, "import_enabled": False, "synced": False},
        ]

    # ---------- async API (bridge_service uses _run()) ----------

    async def connect(self) -> None:
        # No-op: Matrix uses REST; session already carries token.
        return None

    async def disconnect(self) -> None:
        if _mock_enabled() or not self.homeserver or not self.access_token:
            return None
        try:
            await asyncio.to_thread(self._request, "POST", "/_matrix/client/v3/logout")
        except Exception:
            pass
        self.access_token = ""
        self.session["access_token"] = ""
        return None

    async def login_password(self, homeserver: str, username: str, password: str) -> dict[str, Any]:
        homeserver = str(homeserver or "").strip().rstrip("/")
        username = str(username or "").strip()
        password = str(password or "")
        if not homeserver or not username or not password:
            raise MatrixAuthError("missing_credentials")
        if _mock_enabled():
            uid = f"@{username}:{homeserver.split('/')[-1] or 'matrix.org'}"
            tok = "mx_mock_token_" + hashlib.sha256((username + password).encode()).hexdigest()[:16]
            self.homeserver = homeserver
            self.user_id = uid
            self.access_token = tok
            self.device_id = "MOCKDEVICE"
            self.session.update({
                "homeserver": homeserver, "user_id": uid, "access_token": tok,
                "device_id": "MOCKDEVICE", "username": username,
            })
            return {"ok": True, "mock": True, "user": {"id": uid, "name": username},
                    "user_id": uid, "device_id": "MOCKDEVICE", "access_token": tok}

        self.homeserver = homeserver
        payload = {
            "type": "m.login.password",
            "identifier": {"type": "m.id.user", "user": username},
            "password": password,
        }
        data, status = await asyncio.to_thread(self._request, "POST", "/_matrix/client/v3/login", data=payload)
        if status >= 400 or not isinstance(data, dict) or "access_token" not in data:
            err = data.get("error") or data.get("errcode") or "login_failed"
            raise MatrixAuthError(f"{err} (http {status})")
        self.user_id = str(data.get("user_id") or "")
        self.access_token = str(data.get("access_token") or "")
        self.device_id = str(data.get("device_id") or "")
        self.session.update({
            "homeserver": homeserver, "user_id": self.user_id,
            "access_token": self.access_token, "device_id": self.device_id,
            "username": username,
        })
        return {"ok": True, "mock": False, "user": {"id": self.user_id, "name": username},
                "user_id": self.user_id, "device_id": self.device_id,
                "access_token": self.access_token}

    async def list_dialogs(self, limit: int = 200, refresh: bool = False) -> list[dict[str, Any]]:
        if _mock_enabled():
            out = [d for d in self._mock_dialogs() if d.get("external_chat_type") != "space"]
            return out[:limit]

        if not self.homeserver or not self.access_token:
            raise MatrixAuthError("not_logged_in")

        # Initial (or incremental) sync. For MVP we do initial sync with a filter
        # excluding state we don't need; server returns joined rooms.
        params = {"timeout": "0"}
        # Request full state for joined rooms to detect spaces.
        path = "/_matrix/client/v3/sync?" + urllib.parse.urlencode(params)
        data, status = await asyncio.to_thread(self._request, "GET", path)
        if status >= 400 or not isinstance(data, dict):
            raise MatrixBridgeError(f"sync_failed (http {status})")

        joined = (data.get("rooms") or {}).get("join") or {}
        out: list[dict[str, Any]] = []
        for room_id, info in list(joined.items())[:limit]:
            if not isinstance(info, dict):
                continue
            state_events = []
            st = info.get("state") or {}
            if isinstance(st, dict):
                evs = st.get("events")
                if isinstance(evs, list):
                    state_events = evs
            # Also check timeline for create if state missing
            if not state_events:
                tl = info.get("timeline") or {}
                if isinstance(tl, dict) and isinstance(tl.get("events"), list):
                    state_events = tl.get("events") or []

            room_type = ""
            room_name = ""
            avatar_url = ""
            encrypted = False
            for ev in state_events:
                if not isinstance(ev, dict):
                    continue
                et = ev.get("type")
                content = ev.get("content") if isinstance(ev.get("content"), dict) else {}
                if et == "m.room.create":
                    room_type = str(content.get("type") or "")
                elif et == "m.room.name":
                    room_name = str(content.get("name") or "")
                elif et == "m.room.avatar":
                    avatar_url = str(content.get("url") or "")
                elif et == "m.room.encryption":
                    encrypted = True
            # Exclude Matrix Spaces (MSC1772) and encrypted rooms (unsupported).
            if room_type == "m.space" or encrypted:
                continue
            title = room_name.strip() or room_id
            # Heuristic kind mapping
            kind = "group"
            # DM detection: if room has 2 joined members? skip for MVP
            out.append({
                "id": room_id,
                "external_chat_id": room_id,
                "title": title,
                "type": kind,
                "external_chat_type": kind,
                "handle": "",
                "has_photo": bool(avatar_url),
                "import_enabled": False,
                "synced": False,
                "room_type": room_type,
            })
        return out[:limit]

    async def get_profile(self) -> dict[str, Any]:
        if _mock_enabled():
            return {"ok": True, "name": self.session.get("username") or "Matrix User",
                    "user_id": self.user_id, "data_b64": None}
        if not self.user_id:
            return {"ok": False, "error": "not_logged_in"}
        data, status = await asyncio.to_thread(
            self._request, "GET", f"/_matrix/client/v3/profile/{urllib.parse.quote(self.user_id, safe='')}"
        )
        name = ""
        avatar_url = ""
        if status < 400 and isinstance(data, dict):
            name = str(data.get("displayname") or "")
            avatar_url = str(data.get("avatar_url") or "")
        if not name:
            name = self.session.get("username") or self.user_id
        out: dict[str, Any] = {"ok": True, "name": name, "user_id": self.user_id,
                               "avatar_url": avatar_url, "data_b64": None}
        if avatar_url:
            dl = await self.download_mxc(avatar_url)
            if dl.get("ok"):
                out["data_b64"] = base64.b64encode(dl["data"]).decode("ascii")
                out["mime"] = dl.get("mime") or "image/jpeg"
        return out

    async def get_profile_photo(self) -> dict[str, Any]:
        prof = await self.get_profile()
        if not prof.get("ok") or not prof.get("data_b64"):
            return {"ok": False, "error": "no_photo"}
        return {"ok": True, "data_b64": prof["data_b64"],
                "mime": prof.get("mime") or "image/jpeg"}

    async def get_account_info(self) -> dict[str, Any]:
        if _mock_enabled():
            return {"ok": True, "user_id": self.user_id, "name": self.session.get("username") or "Matrix User"}
        if not self.access_token:
            return {"ok": False, "error": "not_logged_in"}
        data, status = await asyncio.to_thread(self._request, "GET", "/_matrix/client/v3/account/whoami")
        if status >= 400:
            return {"ok": False, "error": "whoami_failed"}
        return {"ok": True, "user_id": str(data.get("user_id") or self.user_id),
                "device_id": str(data.get("device_id") or self.device_id)}

    def session_dict(self) -> dict[str, Any]:
        return {
            "homeserver": self.homeserver,
            "user_id": self.user_id,
            "access_token": self.access_token,
            "device_id": self.device_id,
            "username": self.session.get("username") or "",
        }

    async def from_session(cls_or_self=None):
        return None


async def from_encrypted_session(enc_blob: str, nonce: str, crypto_mod) -> "MatrixBridgeClient":
    # crypto_mod: module with decrypt_text
    try:
        raw = crypto_mod.decrypt_text(enc_blob, nonce)
        sess = json.loads(raw) if raw else {}
    except Exception:
        sess = {}
    return MatrixBridgeClient(sess)


def restore_from_session_dict(sess: dict[str, Any]) -> MatrixBridgeClient:
    return MatrixBridgeClient(sess or {})
