"""Matrix client wrapper for hydra-bridge (MVP).

Client-style bridge from a single Matrix account (user access token) into Hydra.
Only open (unencrypted) rooms are synced; Matrix Spaces are excluded.

Real mode uses the Matrix Client-Server API over HTTPS via urllib.
Mock mode (MATRIX_MOCK=1 / BRIDGE_MX_MOCK=1) provides a deterministic demo
account and room list (including a Space to verify filtering) without network.
"""

from __future__ import annotations

import asyncio
import hashlib
import json
import os
import time
import urllib.error
import urllib.parse
import urllib.request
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
            for ev in state_events:
                if not isinstance(ev, dict):
                    continue
                et = ev.get("type")
                content = ev.get("content") if isinstance(ev.get("content"), dict) else {}
                if et == "m.room.create":
                    room_type = str(content.get("type") or "")
                elif et == "m.room.name":
                    room_name = str(content.get("name") or "")
            # Exclude Matrix Spaces (MSC1772): type == m.space
            if room_type == "m.space":
                continue
            # Also exclude rooms whose create type indicates space
            title = room_name.strip() or room_id
            # Heuristic kind mapping
            kind = "group"
            if room_type == "m.space":
                kind = "space"
            # DM detection: if room has 2 joined members? skip for MVP
            out.append({
                "id": room_id,
                "external_chat_id": room_id,
                "title": title,
                "type": kind,
                "external_chat_type": kind,
                "handle": "",
                "has_photo": False,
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
            self._request, "GET", f"/_matrix/client/v3/profile/{urllib.parse.quote(self.user_id, safe='')}/displayname"
        )
        name = ""
        if isinstance(data, dict):
            name = str(data.get("displayname") or "")
        if not name:
            name = self.session.get("username") or self.user_id
        return {"ok": True, "name": name, "user_id": self.user_id, "data_b64": None}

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
