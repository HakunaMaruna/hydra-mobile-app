"""Helper for calling local hydra-bridge HTTP API.

Used by server-admin /api/me/bridge/* endpoints (owner-authenticated).
No secrets are logged or returned by this module.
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
    except urllib.error.URLError:
        return {"ok": False, "error": "bridge_unavailable"}, 503
    except Exception:
        return {"ok": False, "error": "bridge_request_failed"}, 500


def get_accounts(owner_jid: str) -> tuple[dict[str, Any], int]:
    # Preferred future endpoint; fallback to skeleton /status for compatibility.
    resp, status = bridge_request("GET", "/accounts", owner_jid=owner_jid)
    if status == 404:
        resp2, status2 = bridge_request("GET", "/status", owner_jid=owner_jid)
        if status2 < 500:
            accounts = resp2.get("accounts")
            if not isinstance(accounts, list):
                accounts = []
            return {
                "ok": bool(resp2.get("ok", status2 < 400)),
                "accounts": accounts,
                "status": resp2.get("status"),
                "compat": "status_fallback",
            }, status2
        return resp2, status2
    if "accounts" not in resp and isinstance(resp.get("status"), dict):
        # normalize possible shapes
        maybe = resp["status"].get("accounts")
        if isinstance(maybe, list):
            resp["accounts"] = maybe
    if "accounts" not in resp and status < 400:
        resp["accounts"] = []
    return resp, status


def telegram_start(owner_jid: str, body: dict[str, Any] | None = None) -> tuple[dict[str, Any], int]:
    payload = {"provider": "telegram"}
    if isinstance(body, dict):
        # pass only non-secret operational fields if present
        for k in ("phone", "phone_number"):
            if body.get(k):
                payload[k] = str(body.get(k))
    # Future endpoint, fallback to skeleton /link/start.
    resp, status = bridge_request("POST", "/telegram/start", owner_jid=owner_jid, payload=payload)
    if status == 404:
        return bridge_request("POST", "/link/start", owner_jid=owner_jid, payload={"provider": "telegram"})
    return resp, status


def telegram_code(owner_jid: str, code: str) -> tuple[dict[str, Any], int]:
    return bridge_request("POST", "/telegram/code", owner_jid=owner_jid, payload={"code": str(code or "")})


def telegram_password(owner_jid: str, password: str) -> tuple[dict[str, Any], int]:
    # Password is forwarded to local bridge only; never logged/returned by this module.
    return bridge_request("POST", "/telegram/password", owner_jid=owner_jid, payload={"password": str(password or "")})


def telegram_dialogs(owner_jid: str, limit: Any = None) -> tuple[dict[str, Any], int]:
    q: dict[str, Any] = {}
    if limit is not None and str(limit) != "":
        q["limit"] = str(limit)
    return bridge_request("GET", "/telegram/dialogs", owner_jid=owner_jid, query=q)


def telegram_select(owner_jid: str, body: dict[str, Any] | None = None) -> tuple[dict[str, Any], int]:
    payload = dict(body or {})
    # owner_jid is enforced by bridge_request
    payload.pop("owner_jid", None)
    return bridge_request("POST", "/telegram/select", owner_jid=owner_jid, payload=payload)


def telegram_sync(owner_jid: str, body: dict[str, Any] | None = None) -> tuple[dict[str, Any], int]:
    payload = dict(body or {})
    payload.pop("owner_jid", None)
    return bridge_request("POST", "/telegram/sync", owner_jid=owner_jid, payload=payload)


def telegram_disconnect(owner_jid: str, body: dict[str, Any] | None = None) -> tuple[dict[str, Any], int]:
    payload = {"provider": "telegram"}
    if isinstance(body, dict):
        # allow optional non-secret selectors (e.g. account_id)
        for k in ("account_id", "external_user_id"):
            if body.get(k) is not None and body.get(k) != "":
                payload[k] = body.get(k)
    resp, status = bridge_request("POST", "/telegram/disconnect", owner_jid=owner_jid, payload=payload)
    if status == 404:
        return bridge_request("POST", "/disconnect", owner_jid=owner_jid, payload=payload)
    return resp, status
