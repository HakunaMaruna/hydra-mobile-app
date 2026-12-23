"""SQLite schema for hydra-bridge (MVP skeleton).

Separate DB by default to avoid coupling with spaces.db migrations.
Secrets are stored only as encrypted blobs (enc_blob/nonce/algo).
"""
from __future__ import annotations

import os
import sqlite3
import threading
import time
from typing import Any

BRIDGE_DB = os.environ.get("BRIDGE_DB", "/var/lib/hydra-bridge/bridge.db")
_LOCK = threading.RLock()
_READY = False


def _connect() -> sqlite3.Connection:
    db_dir = os.path.dirname(BRIDGE_DB)
    if db_dir:
        os.makedirs(db_dir, exist_ok=True)
    conn = sqlite3.connect(BRIDGE_DB, timeout=10)
    conn.row_factory = sqlite3.Row
    conn.execute("PRAGMA journal_mode=WAL")
    conn.execute("PRAGMA foreign_keys=ON")
    return conn


def init_db() -> None:
    global _READY
    with _LOCK:
        if _READY:
            return
        conn = _connect()
        try:
            conn.executescript(
                """
                CREATE TABLE IF NOT EXISTS bridge_meta (
                    key TEXT PRIMARY KEY,
                    value TEXT NOT NULL
                );

                CREATE TABLE IF NOT EXISTS bridge_accounts (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    owner_jid TEXT NOT NULL,
                    provider TEXT NOT NULL,              -- telegram | matrix | whatsapp
                    external_user_id TEXT NOT NULL DEFAULT '',
                    external_name TEXT NOT NULL DEFAULT '',
                    space_slug TEXT NOT NULL DEFAULT '',
                    status TEXT NOT NULL DEFAULT 'pending', -- pending|active|reauth|paused|disabled|error
                    created_at INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL,
                    UNIQUE(owner_jid, provider, external_user_id)
                );
                CREATE INDEX IF NOT EXISTS idx_bridge_accounts_owner
                    ON bridge_accounts(owner_jid);
                CREATE INDEX IF NOT EXISTS idx_bridge_accounts_provider
                    ON bridge_accounts(provider, status);

                CREATE TABLE IF NOT EXISTS bridge_sessions (
                    account_id INTEGER PRIMARY KEY,
                    enc_blob TEXT NOT NULL,
                    nonce TEXT NOT NULL,
                    algo TEXT NOT NULL DEFAULT 'aes-256-gcm',
                    updated_at INTEGER NOT NULL,
                    FOREIGN KEY(account_id) REFERENCES bridge_accounts(id) ON DELETE CASCADE
                );

                CREATE TABLE IF NOT EXISTS bridge_room_map (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    account_id INTEGER NOT NULL,
                    external_chat_id TEXT NOT NULL,
                    external_chat_type TEXT NOT NULL DEFAULT '',
                    room_jid TEXT NOT NULL,
                    space_slug TEXT NOT NULL DEFAULT '',
                    title TEXT NOT NULL DEFAULT '',
                    avatar_url TEXT NOT NULL DEFAULT '',
                    sync_enabled INTEGER NOT NULL DEFAULT 1,
                    last_sync_ts INTEGER NOT NULL DEFAULT 0,
                    created_at INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL,
                    UNIQUE(account_id, external_chat_id),
                    UNIQUE(room_jid),
                    FOREIGN KEY(account_id) REFERENCES bridge_accounts(id) ON DELETE CASCADE
                );
                CREATE INDEX IF NOT EXISTS idx_bridge_room_map_account
                    ON bridge_room_map(account_id);

                CREATE TABLE IF NOT EXISTS bridge_messages (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    account_id INTEGER NOT NULL,
                    external_chat_id TEXT NOT NULL,
                    external_msg_id TEXT NOT NULL,
                    xmpp_id TEXT NOT NULL DEFAULT '',
                    sender_external TEXT NOT NULL DEFAULT '',
                    direction TEXT NOT NULL,             -- in|out
                    ts INTEGER NOT NULL,
                    UNIQUE(account_id, external_chat_id, external_msg_id, direction),
                    FOREIGN KEY(account_id) REFERENCES bridge_accounts(id) ON DELETE CASCADE
                );
                CREATE INDEX IF NOT EXISTS idx_bridge_messages_lookup
                    ON bridge_messages(account_id, external_chat_id, ts);

                CREATE TABLE IF NOT EXISTS bridge_sync_state (
                    account_id INTEGER PRIMARY KEY,
                    pts INTEGER NOT NULL DEFAULT 0,
                    qts INTEGER NOT NULL DEFAULT 0,
                    date INTEGER NOT NULL DEFAULT 0,
                    seq INTEGER NOT NULL DEFAULT 0,
                    updated_at INTEGER NOT NULL,
                    FOREIGN KEY(account_id) REFERENCES bridge_accounts(id) ON DELETE CASCADE
                );

                CREATE TABLE IF NOT EXISTS bridge_login_state (
                    owner_jid TEXT NOT NULL,
                    provider TEXT NOT NULL,
                    step TEXT NOT NULL,
                    temp_json_enc TEXT NOT NULL DEFAULT '',
                    temp_nonce TEXT NOT NULL DEFAULT '',
                    expires_at INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL,
                    PRIMARY KEY(owner_jid, provider)
                );
                """
            )
            conn.execute(
                "INSERT OR IGNORE INTO bridge_meta(key, value) VALUES('schema_version','1')"
            )
            conn.commit()
            _READY = True
        finally:
            conn.close()


def _now() -> int:
    return int(time.time())


def upsert_login_state(owner_jid: str, provider: str, step: str,
                       temp_json_enc: str = "", temp_nonce: str = "",
                       ttl_sec: int = 600) -> None:
    init_db()
    now = _now()
    with _LOCK, _connect() as conn:
        conn.execute(
            """
            INSERT INTO bridge_login_state(owner_jid, provider, step, temp_json_enc, temp_nonce, expires_at, updated_at)
            VALUES(?,?,?,?,?,?,?)
            ON CONFLICT(owner_jid, provider) DO UPDATE SET
                step=excluded.step,
                temp_json_enc=excluded.temp_json_enc,
                temp_nonce=excluded.temp_nonce,
                expires_at=excluded.expires_at,
                updated_at=excluded.updated_at
            """,
            (owner_jid, provider, step, temp_json_enc, temp_nonce, now + ttl_sec, now),
        )
        conn.commit()


def get_login_state(owner_jid: str, provider: str) -> dict[str, Any] | None:
    init_db()
    now = _now()
    with _LOCK, _connect() as conn:
        row = conn.execute(
            "SELECT owner_jid, provider, step, temp_json_enc, temp_nonce, expires_at, updated_at FROM bridge_login_state WHERE owner_jid=? AND provider=?",
            (owner_jid, provider),
        ).fetchone()
        if not row:
            return None
        data = dict(row)
        if int(data["expires_at"]) < now:
            conn.execute("DELETE FROM bridge_login_state WHERE owner_jid=? AND provider=?", (owner_jid, provider))
            conn.commit()
            return None
        return data


def clear_login_state(owner_jid: str, provider: str) -> None:
    init_db()
    with _LOCK, _connect() as conn:
        conn.execute("DELETE FROM bridge_login_state WHERE owner_jid=? AND provider=?", (owner_jid, provider))
        conn.commit()


def create_account(owner_jid: str, provider: str, external_user_id: str = "",
                   external_name: str = "", status: str = "pending") -> int:
    init_db()
    now = _now()
    with _LOCK, _connect() as conn:
        cur = conn.execute(
            """
            INSERT INTO bridge_accounts(owner_jid, provider, external_user_id, external_name, status, created_at, updated_at)
            VALUES(?,?,?,?,?,?,?)
            """,
            (owner_jid, provider, external_user_id, external_name, status, now, now),
        )
        conn.commit()
        return int(cur.lastrowid)


def list_accounts(owner_jid: str) -> list[dict[str, Any]]:
    init_db()
    with _LOCK, _connect() as conn:
        rows = conn.execute(
            """
            SELECT id, owner_jid, provider, external_user_id, external_name, space_slug, status, created_at, updated_at
            FROM bridge_accounts WHERE owner_jid=? ORDER BY id DESC
            """,
            (owner_jid,),
        ).fetchall()
        return [dict(r) for r in rows]


def get_account(account_id: int) -> dict[str, Any] | None:
    init_db()
    with _LOCK, _connect() as conn:
        row = conn.execute(
            """
            SELECT id, owner_jid, provider, external_user_id, external_name, space_slug, status, created_at, updated_at
            FROM bridge_accounts WHERE id=?
            """,
            (account_id,),
        ).fetchone()
        return dict(row) if row else None


def set_account_status(account_id: int, status: str) -> None:
    init_db()
    with _LOCK, _connect() as conn:
        conn.execute(
            "UPDATE bridge_accounts SET status=?, updated_at=? WHERE id=?",
            (status, _now(), account_id),
        )
        conn.commit()


def set_account_space(account_id: int, space_slug: str) -> None:
    init_db()
    with _LOCK, _connect() as conn:
        conn.execute(
            "UPDATE bridge_accounts SET space_slug=?, updated_at=? WHERE id=?",
            (space_slug, _now(), account_id),
        )
        conn.commit()


def upsert_session(account_id: int, enc_blob: str, nonce: str, algo: str = "aes-256-gcm") -> None:
    init_db()
    with _LOCK, _connect() as conn:
        conn.execute(
            """
            INSERT INTO bridge_sessions(account_id, enc_blob, nonce, algo, updated_at)
            VALUES(?,?,?,?,?)
            ON CONFLICT(account_id) DO UPDATE SET
                enc_blob=excluded.enc_blob,
                nonce=excluded.nonce,
                algo=excluded.algo,
                updated_at=excluded.updated_at
            """,
            (account_id, enc_blob, nonce, algo, _now()),
        )
        conn.commit()


def delete_session(account_id: int) -> None:
    init_db()
    with _LOCK, _connect() as conn:
        conn.execute("DELETE FROM bridge_sessions WHERE account_id=?", (account_id,))
        conn.commit()


def status_summary(owner_jid: str) -> dict[str, Any]:
    init_db()
    with _LOCK, _connect() as conn:
        accounts = conn.execute(
            "SELECT provider, status, COUNT(*) as c FROM bridge_accounts WHERE owner_jid=? GROUP BY provider, status",
            (owner_jid,),
        ).fetchall()
        total = conn.execute("SELECT COUNT(*) FROM bridge_accounts WHERE owner_jid=?", (owner_jid,)).fetchone()[0]
        return {
            "owner_jid": owner_jid,
            "total_accounts": int(total or 0),
            "by_provider_status": [dict(r) for r in accounts],
        }
