"""UnifiedPush endpoint registry for the bridge worker.

Stores the per-account UnifiedPush/ntfy endpoints registered by the Android
app in the bridge SQLite database. The panel authenticates the owner with
XMPP Basic credentials before calling these helpers; the bridge worker reads
the same table directly when dispatching a new Telegram message.
"""
from __future__ import annotations

import os
import sqlite3
import time
import urllib.parse

BRIDGE_DB = os.environ.get("HG_BRIDGE_DB") or os.environ.get("BRIDGE_DB", "/var/lib/hydra-bridge/bridge.db")
MAX_ENDPOINT_LEN = 2048
MAX_ENDPOINTS_PER_OWNER = 20

_SCHEMA = """
CREATE TABLE IF NOT EXISTS bridge_push_endpoints (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    owner_jid TEXT NOT NULL,
    endpoint TEXT NOT NULL,
    app_id TEXT NOT NULL DEFAULT '',
    created_at INTEGER NOT NULL,
    updated_at INTEGER NOT NULL,
    UNIQUE(owner_jid, endpoint)
);
CREATE INDEX IF NOT EXISTS idx_bridge_push_endpoints_owner
    ON bridge_push_endpoints(owner_jid);
"""


def _connect() -> sqlite3.Connection:
    db_dir = os.path.dirname(BRIDGE_DB)
    if db_dir:
        os.makedirs(db_dir, exist_ok=True)
    conn = sqlite3.connect(BRIDGE_DB, timeout=10)
    conn.row_factory = sqlite3.Row
    conn.execute("PRAGMA journal_mode=WAL")
    conn.execute("PRAGMA foreign_keys=ON")
    return conn


def valid_endpoint(endpoint: object) -> bool:
    """Accept only a reasonable http(s) push endpoint URL."""
    raw = str(endpoint or "").strip()
    if not raw or len(raw) > MAX_ENDPOINT_LEN:
        return False
    if any(ord(ch) < 0x20 or ch in "\r\n\t" for ch in raw):
        return False
    try:
        parsed = urllib.parse.urlparse(raw)
    except Exception:
        return False
    if parsed.scheme != "https" or not parsed.netloc:
        return False
    if parsed.username or parsed.password:
        return False
    try:
        import ipaddress as _ipaddress
        import socket as _socket
        host = str(parsed.hostname or "").strip().lower()
        if not host:
            return False
        infos = _socket.getaddrinfo(host, parsed.port or 443, proto=_socket.IPPROTO_TCP)
        if not infos:
            return False
        for info in infos:
            ip = _ipaddress.ip_address(info[4][0])
            if (ip.is_private or ip.is_loopback or ip.is_link_local or ip.is_reserved
                    or ip.is_multicast or ip.is_unspecified):
                return False
    except Exception:
        return False
    return True


def push_register(owner_jid: str, endpoint: str, app_id: str = "") -> bool:
    owner = str(owner_jid or "").strip().lower()
    ep = str(endpoint or "").strip()
    if not owner or not valid_endpoint(ep):
        return False
    now = int(time.time())
    conn = _connect()
    try:
        conn.executescript(_SCHEMA)
        conn.execute(
            """
            INSERT INTO bridge_push_endpoints(owner_jid, endpoint, app_id, created_at, updated_at)
            VALUES(?,?,?,?,?)
            ON CONFLICT(owner_jid, endpoint) DO UPDATE SET
                app_id=excluded.app_id, updated_at=excluded.updated_at
            """,
            (owner, ep, str(app_id or "")[:200], now, now),
        )
        # Cap the per-owner list so a broken client cannot grow it forever.
        rows = conn.execute(
            "SELECT id FROM bridge_push_endpoints WHERE owner_jid=? ORDER BY updated_at DESC, id DESC",
            (owner,),
        ).fetchall()
        for extra in rows[MAX_ENDPOINTS_PER_OWNER:]:
            conn.execute("DELETE FROM bridge_push_endpoints WHERE id=?", (extra["id"],))
        conn.commit()
        return True
    finally:
        conn.close()


def push_unregister(owner_jid: str, endpoint: str = "") -> int:
    owner = str(owner_jid or "").strip().lower()
    if not owner:
        return 0
    ep = str(endpoint or "").strip()
    conn = _connect()
    try:
        conn.executescript(_SCHEMA)
        if ep:
            cur = conn.execute(
                "DELETE FROM bridge_push_endpoints WHERE owner_jid=? AND endpoint=?",
                (owner, ep),
            )
        else:
            cur = conn.execute(
                "DELETE FROM bridge_push_endpoints WHERE owner_jid=?",
                (owner,),
            )
        conn.commit()
        return int(cur.rowcount or 0)
    finally:
        conn.close()


def push_list(owner_jid: str) -> list[dict]:
    owner = str(owner_jid or "").strip().lower()
    if not owner:
        return []
    conn = _connect()
    try:
        conn.executescript(_SCHEMA)
        rows = conn.execute(
            "SELECT endpoint, app_id, created_at, updated_at FROM bridge_push_endpoints WHERE owner_jid=? ORDER BY id",
            (owner,),
        ).fetchall()
        return [dict(r) for r in rows]
    finally:
        conn.close()

# ---- FCM HTTP v1 (data pushes for offline Android clients) ----

FCM_SA_FILE = os.environ.get("HG_FCM_SA", "/etc/haligali/fcm-service-account.json")
FCM_MAX_TOKENS_PER_OWNER = 20
_FCM_SCHEMA = """
CREATE TABLE IF NOT EXISTS bridge_fcm_tokens (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    owner_jid TEXT NOT NULL,
    token TEXT NOT NULL,
    app_id TEXT NOT NULL DEFAULT '',
    created_at INTEGER NOT NULL,
    updated_at INTEGER NOT NULL,
    UNIQUE(owner_jid, token)
);
CREATE INDEX IF NOT EXISTS idx_bridge_fcm_tokens_owner
    ON bridge_fcm_tokens(owner_jid);
"""
_fcm_token_cache = {"token": "", "exp": 0}
_fcm_token_lock = __import__("threading").Lock()


def valid_fcm_token(token: object) -> bool:
    t = str(token or "").strip()
    if len(t) < 20 or len(t) > 4096:
        return False
    return not any(ord(ch) < 0x21 or ch.isspace() for ch in t)


def fcm_register(owner_jid: str, token: str, app_id: str = "") -> bool:
    owner = str(owner_jid or "").strip().lower()
    tok = str(token or "").strip()
    if not owner or not valid_fcm_token(tok):
        return False
    now = int(time.time())
    conn = _connect()
    try:
        conn.executescript(_FCM_SCHEMA)
        conn.execute(
            """INSERT INTO bridge_fcm_tokens(owner_jid, token, app_id, created_at, updated_at)
               VALUES(?,?,?,?,?)
               ON CONFLICT(owner_jid, token) DO UPDATE SET
                   app_id=excluded.app_id, updated_at=excluded.updated_at""",
            (owner, tok, str(app_id or "")[:200], now, now),
        )
        rows = conn.execute(
            "SELECT id FROM bridge_fcm_tokens WHERE owner_jid=? ORDER BY updated_at DESC, id DESC",
            (owner,),
        ).fetchall()
        for extra in rows[FCM_MAX_TOKENS_PER_OWNER:]:
            conn.execute("DELETE FROM bridge_fcm_tokens WHERE id=?", (extra["id"],))
        conn.commit()
        return True
    finally:
        conn.close()


def fcm_unregister(owner_jid: str, token: str = "") -> int:
    owner = str(owner_jid or "").strip().lower()
    if not owner:
        return 0
    tok = str(token or "").strip()
    conn = _connect()
    try:
        conn.executescript(_FCM_SCHEMA)
        if tok:
            cur = conn.execute("DELETE FROM bridge_fcm_tokens WHERE owner_jid=? AND token=?", (owner, tok))
        else:
            cur = conn.execute("DELETE FROM bridge_fcm_tokens WHERE owner_jid=?", (owner,))
        conn.commit()
        return int(cur.rowcount or 0)
    finally:
        conn.close()


def fcm_list(owner_jid: str) -> list[str]:
    owner = str(owner_jid or "").strip().lower()
    if not owner:
        return []
    conn = _connect()
    try:
        conn.executescript(_FCM_SCHEMA)
        rows = conn.execute(
            "SELECT token FROM bridge_fcm_tokens WHERE owner_jid=? ORDER BY updated_at DESC, id DESC",
            (owner,),
        ).fetchall()
        return [str(r["token"]) for r in rows if str(r["token"] or "").strip()]
    finally:
        conn.close()


def _fcm_access_token(sa: dict) -> str:
    import json as _json
    import jwt as _jwt
    import urllib.request as _urlreq
    now = int(time.time())
    with _fcm_token_lock:
        if _fcm_token_cache["token"] and _fcm_token_cache["exp"] - 60 > now:
            return _fcm_token_cache["token"]
        token_uri = sa.get("token_uri") or "https://oauth2.googleapis.com/token"
        assertion = _jwt.encode(
            {
                "iss": sa["client_email"],
                "scope": "https://www.googleapis.com/auth/firebase.messaging",
                "aud": token_uri,
                "iat": now,
                "exp": now + 3600,
            },
            sa["private_key"],
            algorithm="RS256",
        )
        body = urllib.parse.urlencode({
            "grant_type": "urn:ietf:params:oauth:grant-type:jwt-bearer",
            "assertion": assertion,
        }).encode()
        req = _urlreq.Request(token_uri, data=body, headers={"Content-Type": "application/x-www-form-urlencoded"})
        with _urlreq.urlopen(req, timeout=10) as resp:
            data = _json.loads(resp.read().decode("utf-8"))
        _fcm_token_cache["token"] = str(data.get("access_token") or "")
        _fcm_token_cache["exp"] = now + int(data.get("expires_in") or 3600)
        return _fcm_token_cache["token"]


def fcm_send_data(owner_jid: str, data: dict) -> dict:
    """Send one data-only FCM message to every token registered for owner_jid."""
    import json as _json
    import urllib.error as _urlerr
    import urllib.request as _urlreq
    owner = str(owner_jid or "").strip().lower()
    tokens = fcm_list(owner)
    if not tokens:
        return {"ok": False, "reason": "no_tokens", "sent": 0, "failed": 0}
    try:
        with open(FCM_SA_FILE, "r", encoding="utf-8") as f:
            sa = _json.load(f)
        access = _fcm_access_token(sa)
    except Exception as e:
        return {"ok": False, "reason": "fcm_auth_failed", "error": str(e)[:200], "sent": 0, "failed": len(tokens)}
    project = str(sa.get("project_id") or "").strip()
    if not project or not access:
        return {"ok": False, "reason": "fcm_config", "sent": 0, "failed": len(tokens)}
    payload = {str(k): str(v) for k, v in (data or {}).items() if v is not None}
    url = "https://fcm.googleapis.com/v1/projects/%s/messages:send" % project
    sent = 0
    failed = 0
    dead: list[str] = []
    for tok in tokens:
        msg = _json.dumps({
            "message": {
                "token": tok,
                "data": payload,
                "android": {"priority": "high"},
            }
        }).encode("utf-8")
        req = _urlreq.Request(url, data=msg, headers={
            "Authorization": "Bearer " + access,
            "Content-Type": "application/json",
        })
        try:
            with _urlreq.urlopen(req, timeout=10) as resp:
                resp.read()
            sent += 1
        except _urlerr.HTTPError as e:
            failed += 1
            try:
                err = e.read().decode("utf-8", "replace")
            except Exception:
                err = ""
            if e.code == 404 or "UNREGISTERED" in err or "NOT_FOUND" in err:
                dead.append(tok)
        except Exception:
            failed += 1
    for tok in dead:
        try:
            fcm_unregister(owner, tok)
        except Exception:
            pass
    return {"ok": sent > 0, "sent": sent, "failed": failed}
