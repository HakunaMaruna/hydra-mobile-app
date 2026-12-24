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
    if parsed.scheme not in ("http", "https") or not parsed.netloc:
        return False
    if parsed.username or parsed.password:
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
