"""SQLite schema for hydra-bridge (MVP).

Separate DB by default to avoid coupling with spaces.db migrations.
Secrets are stored only as encrypted blobs (enc_blob/nonce/algo).
"""
from __future__ import annotations

import json
import os
import sqlite3
import threading
import contextlib
import time
from typing import Any

BRIDGE_DB = os.environ.get("HG_BRIDGE_DB") or os.environ.get("BRIDGE_DB", "/var/lib/hydra-bridge/bridge.db")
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


def _ensure_column(conn: sqlite3.Connection, table: str, col: str, ddl: str) -> None:
    cols = {r["name"] for r in conn.execute(f"PRAGMA table_info({table})").fetchall()}
    if col not in cols:
        conn.execute(f"ALTER TABLE {table} ADD COLUMN {col} {ddl}")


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

                CREATE TABLE IF NOT EXISTS bridge_dialog_cache (
                    account_id INTEGER NOT NULL,
                    external_chat_id TEXT NOT NULL,
                    external_chat_type TEXT NOT NULL DEFAULT '',
                    title TEXT NOT NULL DEFAULT '',
                    handle TEXT NOT NULL DEFAULT '',
                    import_enabled INTEGER NOT NULL DEFAULT 0,
                    last_msg_ts INTEGER NOT NULL DEFAULT 0,
                    meta_json TEXT NOT NULL DEFAULT '{}',
                    updated_at INTEGER NOT NULL,
                    PRIMARY KEY(account_id, external_chat_id),
                    FOREIGN KEY(account_id) REFERENCES bridge_accounts(id) ON DELETE CASCADE
                );
                CREATE INDEX IF NOT EXISTS idx_bridge_dialog_cache_account
                    ON bridge_dialog_cache(account_id, import_enabled, last_msg_ts DESC);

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
            )
            # MVP migrations for existing skeleton DBs.
            _ensure_column(conn, "bridge_accounts", "phone_hash", "TEXT NOT NULL DEFAULT ''")
            _ensure_column(conn, "bridge_accounts", "login_hash", "TEXT NOT NULL DEFAULT ''")
            _ensure_column(conn, "bridge_accounts", "last_error", "TEXT NOT NULL DEFAULT ''")
            _ensure_column(conn, "bridge_accounts", "meta_json_enc", "TEXT NOT NULL DEFAULT ''")
            _ensure_column(conn, "bridge_accounts", "meta_nonce", "TEXT NOT NULL DEFAULT ''")
            _ensure_column(conn, "bridge_accounts", "import_enabled", "INTEGER NOT NULL DEFAULT 1")
            _ensure_column(conn, "bridge_room_map", "import_enabled", "INTEGER NOT NULL DEFAULT 1")
            conn.execute(
                "INSERT OR IGNORE INTO bridge_meta(key, value) VALUES('schema_version','2')"
            )
            conn.commit()
            _READY = True
        finally:
            conn.close()


def _now() -> int:
    return int(time.time())


# --- login state ---

def upsert_login_state(owner_jid: str, provider: str, step: str,
                       temp_json_enc: str = "", temp_nonce: str = "",
                       ttl_sec: int = 600) -> None:
    init_db()
    now = _now()
    with _LOCK, contextlib.closing(_connect()) as conn:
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
    with _LOCK, contextlib.closing(_connect()) as conn:
        row = conn.execute(
            """
            SELECT owner_jid, provider, step, temp_json_enc, temp_nonce, expires_at, updated_at
            FROM bridge_login_state WHERE owner_jid=? AND provider=?
            """,
            (owner_jid, provider),
        ).fetchone()
        if not row:
            return None
        data = dict(row)
        if int(data["expires_at"]) < now:
            conn.execute("DELETE FROM bridge_login_state WHERE owner_jid=? AND provider=?",
                         (owner_jid, provider))
            conn.commit()
            return None
        return data


def clear_login_state(owner_jid: str, provider: str) -> None:
    init_db()
    with _LOCK, contextlib.closing(_connect()) as conn:
        conn.execute("DELETE FROM bridge_login_state WHERE owner_jid=? AND provider=?",
                     (owner_jid, provider))
        conn.commit()


# --- accounts ---

def create_account(owner_jid: str, provider: str, external_user_id: str = "",
                   external_name: str = "", status: str = "pending") -> int:
    init_db()
    now = _now()
    with _LOCK, contextlib.closing(_connect()) as conn:
        cur = conn.execute(
            """
            INSERT INTO bridge_accounts(owner_jid, provider, external_user_id, external_name, status, created_at, updated_at)
            VALUES(?,?,?,?,?,?,?)
            """,
            (owner_jid, provider, external_user_id, external_name, status, now, now),
        )
        conn.commit()
        return int(cur.lastrowid)


def get_or_create_account(owner_jid: str, provider: str, external_user_id: str = "") -> dict[str, Any]:
    """Return existing account for owner+provider (+external_user_id if given) or create one."""
    init_db()
    with _LOCK, contextlib.closing(_connect()) as conn:
        if external_user_id:
            row = conn.execute(
                """SELECT * FROM bridge_accounts
                   WHERE owner_jid=? AND provider=? AND external_user_id=? ORDER BY id DESC LIMIT 1""",
                (owner_jid, provider, external_user_id),
            ).fetchone()
        else:
            row = conn.execute(
                """SELECT * FROM bridge_accounts
                   WHERE owner_jid=? AND provider=? ORDER BY id DESC LIMIT 1""",
                (owner_jid, provider),
            ).fetchone()
        if row:
            return dict(row)
    aid = create_account(owner_jid, provider, external_user_id=external_user_id, status="pending")
    acc = get_account(aid)
    assert acc is not None
    return acc


def list_accounts(owner_jid: str) -> list[dict[str, Any]]:
    init_db()
    with _LOCK, contextlib.closing(_connect()) as conn:
        rows = conn.execute(
            """
            SELECT id, owner_jid, provider, external_user_id, external_name, space_slug, status,
                   phone_hash, login_hash, last_error, import_enabled, created_at, updated_at
            FROM bridge_accounts WHERE owner_jid=? ORDER BY id DESC
            """,
            (owner_jid,),
        ).fetchall()
        return [dict(r) for r in rows]


def list_active_accounts() -> list[dict[str, Any]]:
    """All active bridge accounts across owners (for the relay worker)."""
    init_db()
    with _LOCK, contextlib.closing(_connect()) as conn:
        rows = conn.execute(
            "SELECT * FROM bridge_accounts WHERE status='active' ORDER BY id"
        ).fetchall()
        return [dict(r) for r in rows]


def list_enabled_mappings_for_active_accounts() -> list[dict[str, Any]]:
    """Enabled room mappings joined with their active account/owner info."""
    init_db()
    with _LOCK, contextlib.closing(_connect()) as conn:
        rows = conn.execute(
            """
            SELECT m.*, a.owner_jid AS owner_jid, a.external_user_id AS external_user_id
            FROM bridge_room_map m
            JOIN bridge_accounts a ON a.id = m.account_id
            WHERE a.status='active' AND m.import_enabled=1 AND m.sync_enabled=1
            ORDER BY m.id
            """
        ).fetchall()
        return [dict(r) for r in rows]


def get_account(account_id: int) -> dict[str, Any] | None:
    init_db()
    with _LOCK, contextlib.closing(_connect()) as conn:
        row = conn.execute("SELECT * FROM bridge_accounts WHERE id=?", (account_id,)).fetchone()
        return dict(row) if row else None


def get_account_for_owner(owner_jid: str, provider: str) -> dict[str, Any] | None:
    init_db()
    with _LOCK, contextlib.closing(_connect()) as conn:
        row = conn.execute(
            "SELECT * FROM bridge_accounts WHERE owner_jid=? AND provider=? ORDER BY id DESC LIMIT 1",
            (owner_jid, provider),
        ).fetchone()
        return dict(row) if row else None


def update_account(account_id: int, **fields: Any) -> None:
    if not fields:
        return
    init_db()
    allowed = {
        "external_user_id", "external_name", "space_slug", "status",
        "phone_hash", "login_hash", "last_error", "meta_json_enc", "meta_nonce", "import_enabled",
    }
    sets = []
    vals: list[Any] = []
    for k, v in fields.items():
        if k not in allowed:
            raise ValueError(f"unsupported field: {k}")
        sets.append(f"{k}=?")
        vals.append(v)
    sets.append("updated_at=?")
    vals.append(_now())
    vals.append(account_id)
    with _LOCK, contextlib.closing(_connect()) as conn:
        conn.execute(f"UPDATE bridge_accounts SET {', '.join(sets)} WHERE id=?", vals)
        conn.commit()


def set_account_status(account_id: int, status: str, last_error: str | None = None) -> None:
    fields: dict[str, Any] = {"status": status}
    if last_error is not None:
        fields["last_error"] = last_error
    update_account(account_id, **fields)


def set_account_space(account_id: int, space_slug: str) -> None:
    update_account(account_id, space_slug=space_slug)


# --- sessions ---

def upsert_session(account_id: int, enc_blob: str, nonce: str, algo: str = "aes-256-gcm") -> None:
    init_db()
    with _LOCK, contextlib.closing(_connect()) as conn:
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


def get_session(account_id: int) -> dict[str, Any] | None:
    init_db()
    with _LOCK, contextlib.closing(_connect()) as conn:
        row = conn.execute(
            "SELECT account_id, enc_blob, nonce, algo, updated_at FROM bridge_sessions WHERE account_id=?",
            (account_id,),
        ).fetchone()
        return dict(row) if row else None


def delete_session(account_id: int) -> None:
    init_db()
    with _LOCK, contextlib.closing(_connect()) as conn:
        conn.execute("DELETE FROM bridge_sessions WHERE account_id=?", (account_id,))
        conn.commit()


# --- room mapping ---

def deterministic_room_jid(provider: str, chat_type: str, chat_id: str,
                           domain: str = "conference.localhost",
                           account_id: int | None = None) -> str:
    """Deterministic room JID for a bridged external chat.

    Examples (without account_id, legacy format):
      telegram/user/12345 -> hydra-tg-u12345@conference.localhost
      telegram/channel/777 -> hydra-tg-ch777@conference.localhost
    With account_id the localpart includes the bridge account and a short hash
    of the original chat id, so the same Matrix room linked to two accounts
    never collides in bridge_room_map.UNIQUE(room_jid).
    """
    provider = (provider or "").strip().lower()
    chat_type = (chat_type or "").strip().lower()
    chat_id = str(chat_id).strip()
    pfx = {"telegram": "tg", "matrix": "mx", "whatsapp": "wa"}.get(provider, provider[:2] or "br")
    tfx = {
        "user": "u", "private": "u", "dm": "u",
        "chat": "c", "group": "c", "supergroup": "s",
        "channel": "ch", "room": "r",
    }.get(chat_type, (chat_type[:1] or "x"))
    # Keep jid localpart safe: digits/letters/-/_ only.
    safe_id = "".join(ch for ch in chat_id if ch.isalnum() or ch in ("-", "_"))
    if not safe_id:
        safe_id = "unknown"
    if account_id is None:
        return f"hydra-{pfx}-{tfx}{safe_id}@{domain}"
    import hashlib
    digest = hashlib.sha256(f"{provider}:{chat_type}:{chat_id}".encode("utf-8")).hexdigest()[:10]
    return f"hydra-{pfx}-a{int(account_id)}-{tfx}{safe_id[:32]}-{digest}@{domain}"


def upsert_room_mapping(account_id: int, external_chat_id: str, room_jid: str,
                        external_chat_type: str = "", space_slug: str = "",
                        title: str = "", avatar_url: str = "",
                        import_enabled: int = 1) -> int:
    init_db()
    now = _now()
    with _LOCK, contextlib.closing(_connect()) as conn:
        existing = conn.execute(
            "SELECT * FROM bridge_room_map WHERE account_id=? AND external_chat_id=?",
            (account_id, str(external_chat_id)),
        ).fetchone()
        if existing:
            # Keep the account's existing GID stable: renaming it would orphan
            # the MUC room and break clients already joined to it.
            room_jid = str(existing["room_jid"] or room_jid)
            conn.execute(
                """
                UPDATE bridge_room_map SET
                    external_chat_type=?, space_slug=?, title=?,
                    avatar_url=CASE WHEN ? <> '' THEN ? ELSE avatar_url END,
                    import_enabled=?, updated_at=?
                WHERE id=?
                """,
                (external_chat_type, space_slug, title, avatar_url, avatar_url,
                 int(import_enabled), now, int(existing["id"])),
            )
            conn.commit()
            return int(existing["id"])
        clash = conn.execute(
            "SELECT id, account_id FROM bridge_room_map WHERE room_jid=?", (room_jid,)
        ).fetchone()
        if clash:
            # Never mutate another bridge account's mapping. Caller uses
            # account-scoped deterministic JIDs so this should not happen for
            # new mappings; surface it instead of silently losing a chat.
            raise ValueError(
                f"room_jid_conflict:{room_jid}:account={int(clash['account_id'])}"
            )
        cur = conn.execute(
            """
            INSERT INTO bridge_room_map(account_id, external_chat_id, external_chat_type, room_jid, space_slug,
                                        title, avatar_url, sync_enabled, import_enabled, last_sync_ts, created_at, updated_at)
            VALUES(?,?,?,?,?,?,?,?,?,0,?,?)
            """,
            (account_id, str(external_chat_id), external_chat_type, room_jid, space_slug,
             title, avatar_url, 1, int(import_enabled), now, now),
        )
        conn.commit()
        return int(cur.lastrowid or 0)


def get_room_mapping(account_id: int, external_chat_id: str) -> dict[str, Any] | None:
    init_db()
    with _LOCK, contextlib.closing(_connect()) as conn:
        row = conn.execute(
            "SELECT * FROM bridge_room_map WHERE account_id=? AND external_chat_id=?",
            (account_id, str(external_chat_id)),
        ).fetchone()
        return dict(row) if row else None


def list_room_mappings(account_id: int, only_enabled: bool = False) -> list[dict[str, Any]]:
    init_db()
    q = "SELECT * FROM bridge_room_map WHERE account_id=?"
    args: list[Any] = [account_id]
    if only_enabled:
        q += " AND import_enabled=1 AND sync_enabled=1"
    q += " ORDER BY updated_at DESC, id DESC"
    with _LOCK, contextlib.closing(_connect()) as conn:
        rows = conn.execute(q, args).fetchall()
        return [dict(r) for r in rows]


def set_room_title(account_id: int, external_chat_id: str, title: str) -> bool:
    init_db()
    with _LOCK, contextlib.closing(_connect()) as conn:
        cur = conn.execute(
            "UPDATE bridge_room_map SET title=?, updated_at=? WHERE account_id=? AND external_chat_id=?",
            (str(title or ""), _now(), account_id, str(external_chat_id)),
        )
        conn.commit()
        return cur.rowcount > 0


def set_room_avatar(account_id: int, external_chat_id: str, avatar_url: str) -> bool:
    init_db()
    with _LOCK, contextlib.closing(_connect()) as conn:
        cur = conn.execute(
            "UPDATE bridge_room_map SET avatar_url=?, updated_at=? WHERE account_id=? AND external_chat_id=?",
            (str(avatar_url or ""), _now(), account_id, str(external_chat_id)),
        )
        conn.commit()
        return cur.rowcount > 0


def set_room_import_enabled(account_id: int, external_chat_id: str, enabled: bool) -> bool:
    init_db()
    with _LOCK, contextlib.closing(_connect()) as conn:
        cur = conn.execute(
            "UPDATE bridge_room_map SET import_enabled=?, updated_at=? WHERE account_id=? AND external_chat_id=?",
            (1 if enabled else 0, _now(), account_id, str(external_chat_id)),
        )
        conn.commit()
        return cur.rowcount > 0


# --- dialog cache ---

def upsert_dialog_cache(account_id: int, dialogs: list[dict[str, Any]]) -> int:
    """Replace/merge dialog cache entries for account. Returns count upserted."""
    init_db()
    now = _now()
    n = 0
    with _LOCK, contextlib.closing(_connect()) as conn:
        for d in dialogs:
            chat_id = str(d.get("id") or d.get("external_chat_id") or "").strip()
            if not chat_id:
                continue
            conn.execute(
                """
                INSERT INTO bridge_dialog_cache(account_id, external_chat_id, external_chat_type, title, handle,
                                                import_enabled, last_msg_ts, meta_json, updated_at)
                VALUES(?,?,?,?,?,?,?,?,?)
                ON CONFLICT(account_id, external_chat_id) DO UPDATE SET
                    external_chat_type=excluded.external_chat_type,
                    title=excluded.title,
                    handle=excluded.handle,
                    last_msg_ts=excluded.last_msg_ts,
                    meta_json=excluded.meta_json,
                    updated_at=excluded.updated_at
                """,
                (
                    account_id,
                    chat_id,
                    str(d.get("type") or d.get("external_chat_type") or ""),
                    str(d.get("title") or ""),
                    str(d.get("handle") or ""),
                    1 if d.get("import_enabled") else 0,
                    int(d.get("last_msg_ts") or 0),
                    json.dumps(d.get("meta") or {}, ensure_ascii=False),
                    now,
                ),
            )
            n += 1
        conn.commit()
    return n


def list_dialog_cache(account_id: int, limit: int = 100) -> list[dict[str, Any]]:
    init_db()
    with _LOCK, contextlib.closing(_connect()) as conn:
        rows = conn.execute(
            """
            SELECT account_id, external_chat_id, external_chat_type, title, handle, import_enabled, last_msg_ts, meta_json, updated_at
            FROM bridge_dialog_cache WHERE account_id=?
            ORDER BY last_msg_ts DESC, updated_at DESC LIMIT ?
            """,
            (account_id, max(1, min(int(limit), 500))),
        ).fetchall()
        out = []
        for r in rows:
            d = dict(r)
            try:
                d["meta"] = json.loads(d.get("meta_json") or "{}")
            except Exception:
                d["meta"] = {}
            if isinstance(d.get("meta"), dict) and "has_photo" in d["meta"]:
                d["has_photo"] = bool(d["meta"].get("has_photo"))
            out.append(d)
        return out


def set_dialog_import_enabled(account_id: int, external_chat_id: str, enabled: bool) -> bool:
    init_db()
    with _LOCK, contextlib.closing(_connect()) as conn:
        cur = conn.execute(
            """UPDATE bridge_dialog_cache SET import_enabled=?, updated_at=?
               WHERE account_id=? AND external_chat_id=?""",
            (1 if enabled else 0, _now(), account_id, str(external_chat_id)),
        )
        conn.commit()
        return cur.rowcount > 0


# --- message dedup/mapping ---

def record_message(account_id: int, external_chat_id: str, external_msg_id: str,
                   direction: str, xmpp_id: str = "", sender_external: str = "",
                   ts: int | None = None) -> bool:
    """Returns True if inserted (new), False if duplicate."""
    init_db()
    with _LOCK, contextlib.closing(_connect()) as conn:
        try:
            conn.execute(
                """
                INSERT INTO bridge_messages(account_id, external_chat_id, external_msg_id, xmpp_id, sender_external, direction, ts)
                VALUES(?,?,?,?,?,?,?)
                """,
                (account_id, str(external_chat_id), str(external_msg_id), xmpp_id, sender_external,
                 direction, int(ts if ts is not None else _now())),
            )
            conn.commit()
            return True
        except sqlite3.IntegrityError:
            return False


def get_external_msg_id_by_xmpp(account_id: int, external_chat_id: str, xmpp_id: str) -> str:
    if not xmpp_id:
        return ""
    init_db()
    with _LOCK, contextlib.closing(_connect()) as conn:
        row = conn.execute(
            """SELECT external_msg_id FROM bridge_messages
               WHERE account_id=? AND external_chat_id=? AND xmpp_id=?
               ORDER BY id DESC LIMIT 1""",
            (account_id, str(external_chat_id), str(xmpp_id)),
        ).fetchone()
        return str(row["external_msg_id"]) if row else ""


def get_xmpp_id_by_external(account_id: int, external_chat_id: str, external_msg_id: str) -> str:
    init_db()
    with _LOCK, contextlib.closing(_connect()) as conn:
        row = conn.execute(
            """SELECT xmpp_id FROM bridge_messages
               WHERE account_id=? AND external_chat_id=? AND external_msg_id=? AND xmpp_id<>''
               ORDER BY id DESC LIMIT 1""",
            (account_id, str(external_chat_id), str(external_msg_id)),
        ).fetchone()
        return str(row["xmpp_id"]) if row else ""


def get_latest_outgoing_xmpp_id_up_to(account_id: int, external_chat_id: str, max_external_id: int) -> str:
    """Newest Hydra stanza id for an outgoing message up to a Telegram max id.

    Used to mirror Telegram read receipts back into the bridged room: Telegram
    reports only the highest read message id, while Hydra marks messages read
    by stanza id.
    """
    if max_external_id <= 0:
        return ""
    init_db()
    with _LOCK, contextlib.closing(_connect()) as conn:
        row = conn.execute(
            """SELECT xmpp_id FROM bridge_messages
               WHERE account_id=? AND external_chat_id=? AND direction='out'
                 AND xmpp_id<>'' AND CAST(external_msg_id AS INTEGER) <= ?
               ORDER BY CAST(external_msg_id AS INTEGER) DESC LIMIT 1""",
            (account_id, str(external_chat_id), int(max_external_id)),
        ).fetchone()
        return str(row["xmpp_id"]) if row else ""


def has_message(account_id: int, external_chat_id: str, external_msg_id: str, direction: str) -> bool:
    init_db()
    with _LOCK, contextlib.closing(_connect()) as conn:
        row = conn.execute(
            """SELECT 1 FROM bridge_messages
               WHERE account_id=? AND external_chat_id=? AND external_msg_id=? AND direction=? LIMIT 1""",
            (account_id, str(external_chat_id), str(external_msg_id), direction),
        ).fetchone()
        return row is not None


# --- sync state ---

def get_sync_state(account_id: int) -> dict[str, Any] | None:
    init_db()
    with _LOCK, contextlib.closing(_connect()) as conn:
        row = conn.execute("SELECT * FROM bridge_sync_state WHERE account_id=?", (account_id,)).fetchone()
        return dict(row) if row else None


def upsert_sync_state(account_id: int, *, pts: int = 0, qts: int = 0, date: int = 0, seq: int = 0) -> None:
    init_db()
    with _LOCK, contextlib.closing(_connect()) as conn:
        conn.execute(
            """
            INSERT INTO bridge_sync_state(account_id, pts, qts, date, seq, updated_at)
            VALUES(?,?,?,?,?,?)
            ON CONFLICT(account_id) DO UPDATE SET
                pts=excluded.pts, qts=excluded.qts, date=excluded.date, seq=excluded.seq, updated_at=excluded.updated_at
            """,
            (account_id, int(pts), int(qts), int(date), int(seq), _now()),
        )
        conn.commit()


# --- push endpoints (UnifiedPush / ntfy) ---

def register_push_endpoint(owner_jid: str, endpoint: str, app_id: str = "") -> bool:
    """Upsert one UnifiedPush endpoint for an account owner."""
    owner_jid = str(owner_jid or "").strip().lower()
    endpoint = str(endpoint or "").strip()
    if not owner_jid or not endpoint:
        return False
    init_db()
    now = _now()
    with _LOCK, contextlib.closing(_connect()) as conn:
        conn.execute(
            """
            INSERT INTO bridge_push_endpoints(owner_jid, endpoint, app_id, created_at, updated_at)
            VALUES(?,?,?,?,?)
            ON CONFLICT(owner_jid, endpoint) DO UPDATE SET
                app_id=excluded.app_id, updated_at=excluded.updated_at
            """,
            (owner_jid, endpoint, str(app_id or "")[:200], now, now),
        )
        conn.commit()
        return True


def unregister_push_endpoint(owner_jid: str, endpoint: str = "") -> int:
    """Delete one endpoint, or all endpoints for the owner when endpoint is empty."""
    owner_jid = str(owner_jid or "").strip().lower()
    if not owner_jid:
        return 0
    endpoint = str(endpoint or "").strip()
    init_db()
    with _LOCK, contextlib.closing(_connect()) as conn:
        if endpoint:
            cur = conn.execute(
                "DELETE FROM bridge_push_endpoints WHERE owner_jid=? AND endpoint=?",
                (owner_jid, endpoint),
            )
        else:
            cur = conn.execute(
                "DELETE FROM bridge_push_endpoints WHERE owner_jid=?",
                (owner_jid,),
            )
        conn.commit()
        return int(cur.rowcount or 0)


def list_push_endpoints(owner_jid: str) -> list[dict[str, Any]]:
    owner_jid = str(owner_jid or "").strip().lower()
    if not owner_jid:
        return []
    init_db()
    with _LOCK, contextlib.closing(_connect()) as conn:
        rows = conn.execute(
            """SELECT endpoint, app_id, created_at, updated_at
               FROM bridge_push_endpoints WHERE owner_jid=? ORDER BY id""",
            (owner_jid,),
        ).fetchall()
        return [dict(r) for r in rows]


# --- summary ---

def status_summary(owner_jid: str) -> dict[str, Any]:
    init_db()
    with _LOCK, contextlib.closing(_connect()) as conn:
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
