"""Helper for calling local hydra-bridge HTTP API.

Used by server-admin /api/me/bridge/* endpoints (owner-authenticated).
No secrets are logged or returned by this module.

The mini-app talks to a small stable contract (`status`, `account`, `chats`,
`synced_chat_ids`); this module maps it onto the local hydra-bridge endpoints
and never exposes Telegram session data.
"""

from __future__ import annotations

import json
import os
import urllib.error
import urllib.parse
import urllib.request
from typing import Any

BRIDGE_HOST = os.environ.get("HG_BRIDGE_HOST", "127.0.0.1").strip() or "127.0.0.1"
BRIDGE_PORT = int(os.environ.get("HG_BRIDGE_PORT", "8790") or "8790")
BRIDGE_TIMEOUT = float(os.environ.get("HG_BRIDGE_TIMEOUT_SEC", "10") or "10")
# Telegram MTProto calls (login/dialogs/sync) are slower than local status calls.
BRIDGE_TG_TIMEOUT = float(os.environ.get("HG_BRIDGE_TG_TIMEOUT_SEC", "50") or "50")


def _base_url() -> str:
    # Local service only; host is intentionally fixed to loopback by default.
    host = BRIDGE_HOST
    if host not in ("127.0.0.1", "localhost", "::1"):
        host = "127.0.0.1"
    return f"http://{host}:{BRIDGE_PORT}"


def _safe_json_loads(raw: bytes) -> dict[str, Any]:
    if not raw:
        return {}
    try:
        data = json.loads(raw.decode("utf-8", errors="replace"))
    except Exception:
        return {"ok": False, "error": "invalid_bridge_response"}
    if isinstance(data, dict):
        return data
    return {"ok": True, "data": data}


def _normalize(payload: dict[str, Any], status: int) -> tuple[dict[str, Any], int]:
    out = dict(payload) if isinstance(payload, dict) else {"data": payload}
    if status >= 400:
        out.setdefault("ok", False)
        out.setdefault("error", "bridge_error")
    else:
        out.setdefault("ok", True)
    return out, status


def bridge_request(
    method: str,
    path: str,
    *,
    owner_jid: str = "",
    query: dict[str, Any] | None = None,
    payload: dict[str, Any] | None = None,
    timeout: float | None = None,
) -> tuple[dict[str, Any], int]:
    """Call hydra-bridge local API and return (normalized_json, http_status)."""
    method = (method or "GET").upper()
    if not path.startswith("/"):
        path = "/" + path
    qs = dict(query or {})
    if owner_jid and "owner_jid" not in qs:
        qs["owner_jid"] = owner_jid
    url = _base_url() + path
    if qs:
        # Keep query values simple/scalar.
        clean = {k: v for k, v in qs.items() if v is not None and v != ""}
        if clean:
            url += "?" + urllib.parse.urlencode(clean)

    data = None
    headers = {"Accept": "application/json"}
    if method != "GET":
        body = dict(payload or {})
        if owner_jid:
            body.setdefault("owner_jid", owner_jid)
        data = json.dumps(body, ensure_ascii=False).encode("utf-8")
        headers["Content-Type"] = "application/json; charset=utf-8"
    req = urllib.request.Request(url, data=data, method=method, headers=headers)
    try:
        with urllib.request.urlopen(req, timeout=BRIDGE_TIMEOUT if timeout is None else timeout) as resp:
            raw = resp.read()
            return _normalize(_safe_json_loads(raw), int(resp.status or 200))
    except urllib.error.HTTPError as e:
        try:
            raw = e.read()
        except Exception:
            raw = b""
        payload_out = _safe_json_loads(raw)
        payload_out.setdefault("ok", False)
        payload_out.setdefault("error", "bridge_http_error")
        return _normalize(payload_out, int(getattr(e, "code", 500) or 500))
    except urllib.error.URLError as e:
        if isinstance(getattr(e, "reason", None), TimeoutError):
            return {"ok": False, "error": "bridge_timeout"}, 504
        return {"ok": False, "error": "bridge_unavailable"}, 503
    except TimeoutError:
        return {"ok": False, "error": "bridge_timeout"}, 504
    except Exception:
        return {"ok": False, "error": "bridge_request_failed"}, 500


# --- Mini-app contract helpers ------------------------------------------------

def _ui_account(acc: dict[str, Any] | None, phone: str | None = None) -> dict[str, Any] | None:
    if not isinstance(acc, dict):
        return None
    return {
        "id": acc.get("id"),
        "provider": acc.get("provider") or "telegram",
        "status": acc.get("status") or "",
        "name": acc.get("external_name") or acc.get("name") or "",
        "username": acc.get("username") or "",
        "external_user_id": acc.get("external_user_id") or "",
        "phone": phone or acc.get("phone") or "",
        "space_slug": acc.get("space_slug") or "",
    }


def _ui_status(account: dict[str, Any] | None, login_state: dict[str, Any] | None) -> str:
    step = str((login_state or {}).get("step") or "").strip().lower()
    if step == "awaiting_code":
        return "code_sent"
    if step == "awaiting_password":
        return "password_needed"
    status = str((account or {}).get("status") or "").strip().lower()
    if status == "active":
        return "connected"
    return "disconnected"


def _normalize_chats(payload: dict[str, Any]) -> tuple[list[dict[str, Any]], list[str]]:
    dialogs = payload.get("dialogs") if isinstance(payload.get("dialogs"), list) else []
    mappings = payload.get("mappings") if isinstance(payload.get("mappings"), list) else []
    by_chat: dict[str, dict[str, Any]] = {}
    for m in mappings:
        if not isinstance(m, dict):
            continue
        cid = str(m.get("external_chat_id") or m.get("id") or "").strip()
        if cid:
            by_chat[cid] = m
    chats: list[dict[str, Any]] = []
    synced_ids: list[str] = []
    for d in dialogs:
        if not isinstance(d, dict):
            continue
        cid = str(d.get("external_chat_id") or d.get("id") or d.get("chat_id") or "").strip()
        if not cid:
            continue
        raw_kind = str(d.get("external_chat_type") or d.get("type") or "chat").strip().lower()
        if raw_kind in ("user", "private", "dm"):
            kind, kind_label = "private", "личный чат"
        elif raw_kind == "channel":
            kind, kind_label = "channel", "канал"
        else:
            kind, kind_label = "group", "группа"
        mapping = by_chat.get(cid) or {}
        selected = bool(d.get("import_enabled")) or bool(mapping.get("import_enabled"))
        synced = bool(mapping.get("import_enabled")) and bool(mapping.get("sync_enabled", 1))
        if synced:
            synced_ids.append(cid)
        handle = str(d.get("handle") or "")
        title = str(d.get("title") or d.get("name") or "Без названия")
        meta = kind_label + ((" · @" + handle) if handle else "")
        chats.append({
            "id": cid,
            "external_chat_id": cid,
            "title": title,
            "kind": kind,
            "type": raw_kind,
            "meta": meta,
            "handle": handle,
            "has_photo": bool(d.get("has_photo")),
            "selected": selected,
            "synced": synced,
        })
    return chats, synced_ids


def _login_response(resp: dict[str, Any], status: int, phone: str = "") -> tuple[dict[str, Any], int]:
    if status >= 400 or not resp.get("ok", True):
        return resp, status
    step = str(resp.get("step") or "").strip().lower()
    if step == "awaiting_password":
        ui_status = "password_needed"
    elif step in ("authorized", "connected"):
        ui_status = "connected"
    elif step in ("awaiting_code", "code_sent"):
        ui_status = "code_sent"
    else:
        ui_status = str(resp.get("status") or "disconnected")
    out: dict[str, Any] = {
        "ok": True,
        "provider": resp.get("provider") or "telegram",
        "status": ui_status,
        "step": step,
    }
    acc = _ui_account(resp.get("account"), phone=phone or None)
    if acc:
        out["account"] = acc
    if "message" in resp:
        out["message"] = resp.get("message")
    if "mock" in resp:
        out["mock"] = bool(resp.get("mock"))
    return out, status


# --- Public bridge API --------------------------------------------------------

def get_accounts(owner_jid: str, provider: str = "telegram") -> tuple[dict[str, Any], int]:
    """Return normalized bridge state for the mini-app."""
    provider = (provider or "telegram").strip().lower()
    resp, status = bridge_request("GET", "/status", owner_jid=owner_jid, query={"provider": provider})
    if status >= 400 or not resp.get("ok", True):
        return resp, status
    accounts_raw = resp.get("accounts") if isinstance(resp.get("accounts"), list) else []
    active_raw = resp.get("active_account")
    if not isinstance(active_raw, dict) and accounts_raw:
        active_raw = accounts_raw[0]
    login_state = resp.get("login_state") if isinstance(resp.get("login_state"), dict) else None
    ui_status = _ui_status(active_raw if isinstance(active_raw, dict) else None, login_state)
    accounts = [_ui_account(a) for a in accounts_raw if isinstance(a, dict)]
    chats: list[dict[str, Any]] = []
    synced_ids: list[str] = []
    if ui_status == "connected" and isinstance(active_raw, dict):
        dialogs_resp, dialogs_status = bridge_request(
            "GET", "/dialogs", owner_jid=owner_jid, query={"provider": provider, "limit": "200"}
        )
        if dialogs_status < 400 and isinstance(dialogs_resp, dict):
            chats, synced_ids = _normalize_chats(dialogs_resp)
    return {
        "ok": True,
        "provider": provider,
        "status": ui_status,
        "account": _ui_account(active_raw if isinstance(active_raw, dict) else None),
        "accounts": accounts,
        "chats": chats,
        "synced_chat_ids": synced_ids,
        "login_state": login_state,
    }, status


def telegram_start(owner_jid: str, body: dict[str, Any] | None = None) -> tuple[dict[str, Any], int]:
    body = body if isinstance(body, dict) else {}
    phone = str(body.get("phone") or body.get("phone_number") or "").strip()
    if not phone:
        return {"ok": False, "error": "phone_required"}, 400
    payload = {"provider": "telegram", "phone": phone}
    resp, status = bridge_request("POST", "/link/start", owner_jid=owner_jid, payload=payload,
                                  timeout=BRIDGE_TG_TIMEOUT)
    return _login_response(resp, status, phone=phone)


def telegram_code(
    owner_jid: str,
    code: str,
    password: str = "",
    code_hash: str = "",
) -> tuple[dict[str, Any], int]:
    code = str(code or "").strip()
    password = str(password or "")
    if not code and not password:
        return {"ok": False, "error": "code_required"}, 400
    payload: dict[str, Any] = {"provider": "telegram"}
    if code:
        payload["code"] = code
    if password:
        payload["password"] = password
    if code_hash:
        payload["code_hash"] = str(code_hash)
    resp, status = bridge_request("POST", "/link/code", owner_jid=owner_jid, payload=payload,
                                  timeout=BRIDGE_TG_TIMEOUT)
    return _login_response(resp, status)


def telegram_password(owner_jid: str, password: str, code_hash: str = "") -> tuple[dict[str, Any], int]:
    password = str(password or "")
    if not password:
        return {"ok": False, "error": "password_required"}, 400
    payload: dict[str, Any] = {"provider": "telegram", "password": password}
    if code_hash:
        payload["code_hash"] = str(code_hash)
    resp, status = bridge_request("POST", "/link/password", owner_jid=owner_jid, payload=payload,
                                  timeout=BRIDGE_TG_TIMEOUT)
    return _login_response(resp, status)


def telegram_dialogs(owner_jid: str, limit: Any = None, refresh: Any = False) -> tuple[dict[str, Any], int]:
    q: dict[str, Any] = {}
    if limit is not None and str(limit) != "":
        q["limit"] = str(limit)
    if str(refresh or "").strip().lower() in ("1", "true", "yes"):
        q["refresh"] = "1"
    resp, status = bridge_request("GET", "/dialogs", owner_jid=owner_jid, query=q,
                                  timeout=BRIDGE_TG_TIMEOUT)
    if status >= 400 or not resp.get("ok", True):
        return resp, status
    chats, synced_ids = _normalize_chats(resp)
    return {
        "ok": True,
        "provider": "telegram",
        "status": "connected",
        "account": _ui_account(resp.get("account")),
        "chats": chats,
        "synced_chat_ids": synced_ids,
    }, status


def telegram_select(owner_jid: str, body: dict[str, Any] | None = None) -> tuple[dict[str, Any], int]:
    body = body if isinstance(body, dict) else {}
    payload: dict[str, Any] = {"provider": "telegram"}
    if "chat_ids" in body and isinstance(body.get("chat_ids"), list):
        payload["chat_ids"] = [str(x).strip() for x in body.get("chat_ids") if str(x).strip()]
    if "enabled" in body:
        payload["enabled"] = bool(body.get("enabled"))
    if "all" in body:
        payload["all"] = bool(body.get("all"))
    return bridge_request("POST", "/dialogs/select", owner_jid=owner_jid, payload=payload)


def telegram_sync(owner_jid: str, body: dict[str, Any] | None = None) -> tuple[dict[str, Any], int]:
    body = body if isinstance(body, dict) else {}
    payload: dict[str, Any] = {"provider": "telegram"}
    if isinstance(body.get("chat_ids"), list):
        payload["chat_ids"] = [str(x).strip() for x in body.get("chat_ids") if str(x).strip()]
    if body.get("limit") is not None and str(body.get("limit")) != "":
        payload["limit"] = body.get("limit")
    resp, status = bridge_request("POST", "/sync", owner_jid=owner_jid, payload=payload,
                                  timeout=BRIDGE_TG_TIMEOUT)
    if status >= 400 or not resp.get("ok", True):
        return resp, status
    synced = resp.get("synced_chat_ids")
    if not isinstance(synced, list):
        synced = [
            str(m.get("external_chat_id"))
            for m in (resp.get("mappings") or [])
            if isinstance(m, dict) and m.get("external_chat_id") is not None
        ]
    out = dict(resp)
    out["ok"] = True
    out["status"] = "connected"
    out["synced_chat_ids"] = synced
    return out, status


def telegram_disconnect(owner_jid: str, body: dict[str, Any] | None = None) -> tuple[dict[str, Any], int]:
    body = body if isinstance(body, dict) else {}
    payload: dict[str, Any] = {"provider": "telegram"}
    for k in ("account_id", "external_user_id"):
        if body.get(k) is not None and body.get(k) != "":
            payload[k] = body.get(k)
    resp, status = bridge_request("POST", "/disconnect", owner_jid=owner_jid, payload=payload)
    if status < 400 and resp.get("ok", True):
        out = dict(resp)
        out["status"] = "disconnected"
        return out, status
    return resp, status


def _telegram_chat_action(action: str, owner_jid: str, body: dict[str, Any] | None = None) -> tuple[dict[str, Any], int]:
    body = body if isinstance(body, dict) else {}
    payload: dict[str, Any] = {"provider": "telegram"}
    for k in ("account_id", "external_user_id", "target", "link", "chat_id", "title", "about", "kind", "megagroup"):
        if body.get(k) is not None and body.get(k) != "":
            payload[k] = body.get(k)
    resp, status = bridge_request(
        "POST", f"/dialogs/{action}", owner_jid=owner_jid, payload=payload, timeout=BRIDGE_TG_TIMEOUT,
    )
    if status < 400 and resp.get("ok", True):
        out = dict(resp)
        try:
            chats, synced_ids = _normalize_chats(resp)
            out["chats"] = chats
            out["synced_chat_ids"] = synced_ids
        except Exception:
            pass
        return out, status
    return resp, status


def telegram_join(owner_jid: str, body: dict[str, Any] | None = None) -> tuple[dict[str, Any], int]:
    return _telegram_chat_action("join", owner_jid, body)


def telegram_leave(owner_jid: str, body: dict[str, Any] | None = None) -> tuple[dict[str, Any], int]:
    return _telegram_chat_action("leave", owner_jid, body)


def telegram_create(owner_jid: str, body: dict[str, Any] | None = None) -> tuple[dict[str, Any], int]:
    return _telegram_chat_action("create", owner_jid, body)


def telegram_avatar(owner_jid: str, chat_id: str) -> tuple[bytes | None, str, int]:
    """Fetch a cached Telegram dialog photo from the local bridge service."""
    qs = urllib.parse.urlencode({"owner_jid": owner_jid, "provider": "telegram", "chat_id": str(chat_id or "")})
    url = _base_url() + "/dialogs/avatar?" + qs
    req = urllib.request.Request(url, headers={"Accept": "image/*"})
    try:
        with urllib.request.urlopen(req, timeout=BRIDGE_TIMEOUT) as resp:
            raw = resp.read()
            mime = resp.headers.get("Content-Type") or "image/jpeg"
            return raw, mime, int(resp.status or 200)
    except urllib.error.HTTPError as e:
        return None, "", int(getattr(e, "code", 404) or 404)
    except urllib.error.URLError as e:
        if isinstance(getattr(e, "reason", None), TimeoutError):
            return None, "", 504
        return None, "", 503
    except Exception:
        return None, "", 500


def matrix_start(owner_jid: str, body: dict[str, Any] | None = None) -> tuple[dict[str, Any], int]:
    body = body if isinstance(body, dict) else {}
    homeserver = str(body.get("homeserver") or body.get("homeserver_url") or "").strip()
    username = str(body.get("username") or body.get("user") or "").strip()
    password = str(body.get("password") or "").strip()
    if not homeserver or not username:
        return {"ok": False, "error": "homeserver_and_username_required"}, 400
    payload: dict[str, Any] = {"provider": "matrix", "homeserver": homeserver, "username": username}
    if password:
        payload["password"] = password
    resp, status = bridge_request("POST", "/link/start", owner_jid=owner_jid, payload=payload,
                                  timeout=BRIDGE_TG_TIMEOUT)
    return _login_response(resp, status)


def matrix_password(owner_jid: str, password: str, homeserver: str = "", username: str = "") -> tuple[dict[str, Any], int]:
    password = str(password or "").strip()
    if not password:
        return {"ok": False, "error": "password_required"}, 400
    payload: dict[str, Any] = {"provider": "matrix", "password": password}
    if homeserver:
        payload["homeserver"] = homeserver
    if username:
        payload["username"] = username
    resp, status = bridge_request("POST", "/link/password", owner_jid=owner_jid, payload=payload,
                                  timeout=BRIDGE_TG_TIMEOUT)
    return _login_response(resp, status)


def matrix_dialogs(owner_jid: str, limit: Any = None, refresh: Any = False) -> tuple[dict[str, Any], int]:
    q: dict[str, Any] = {"provider": "matrix"}
    if limit is not None and str(limit) != "":
        q["limit"] = str(limit)
    if str(refresh or "").strip().lower() in ("1", "true", "yes"):
        q["refresh"] = "1"
    resp, status = bridge_request("GET", "/dialogs", owner_jid=owner_jid, query=q,
                                  timeout=BRIDGE_TG_TIMEOUT)
    if status >= 400 or not resp.get("ok", True):
        return resp, status
    chats, synced_ids = _normalize_chats(resp)
    return {
        "ok": True,
        "provider": "matrix",
        "status": "connected",
        "account": _ui_account(resp.get("account")),
        "chats": chats,
        "synced_chat_ids": synced_ids,
    }, status


def matrix_select(owner_jid: str, body: dict[str, Any] | None = None) -> tuple[dict[str, Any], int]:
    body = body if isinstance(body, dict) else {}
    payload: dict[str, Any] = {"provider": "matrix"}
    if "chat_ids" in body and isinstance(body.get("chat_ids"), list):
        payload["chat_ids"] = [str(x).strip() for x in body.get("chat_ids") if str(x).strip()]
    if "enabled" in body:
        payload["enabled"] = bool(body.get("enabled"))
    if "all" in body:
        payload["all"] = bool(body.get("all"))
    resp, status = bridge_request("POST", "/dialogs/select", owner_jid=owner_jid, payload=payload)
    return resp, status


def matrix_sync(owner_jid: str, body: dict[str, Any] | None = None) -> tuple[dict[str, Any], int]:
    body = body if isinstance(body, dict) else {}
    payload: dict[str, Any] = {"provider": "matrix"}
    if isinstance(body.get("chat_ids"), list):
        payload["chat_ids"] = [str(x).strip() for x in body.get("chat_ids") if str(x).strip()]
    if body.get("limit") is not None and str(body.get("limit")) != "":
        payload["limit"] = body.get("limit")
    resp, status = bridge_request("POST", "/sync", owner_jid=owner_jid, payload=payload,
                                  timeout=BRIDGE_TG_TIMEOUT)
    return resp, status


def matrix_disconnect(owner_jid: str, body: dict[str, Any] | None = None) -> tuple[dict[str, Any], int]:
    body = body if isinstance(body, dict) else {}
    payload: dict[str, Any] = {"provider": "matrix"}
    resp, status = bridge_request("POST", "/disconnect", owner_jid=owner_jid, payload=payload)
    if status < 400 and isinstance(resp, dict) and resp.get("ok", True):
        out = dict(resp)
        out["status"] = "disconnected"
        return out, status
    return resp, status
