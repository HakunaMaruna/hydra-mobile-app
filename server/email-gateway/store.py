#!/usr/bin/env python3
"""Persistent SQLite state for the Hydra email gateway.

Two small tables are enough for deterministic behaviour across restarts:
  - seen: Message-ID deduplication for inbound mail (postfix may retry).
  - threads: per (Hydra user, external email, normalized subject) mapping with
    the last Message-ID and References chain so outbound replies carry proper
    In-Reply-To/References headers and reuse the original subject.
"""

import os
import re
import sqlite3
import threading
import time

DEFAULT_DB = "/var/lib/hydra-email-gateway/gateway.db"
SEEN_TTL = 30 * 24 * 3600
MAX_REFERENCES = 30

_LOCK = threading.RLock()
_READY = set()

_REPLY_PREFIX_RE = re.compile(
    r"^\s*(?:(?:re|fw|fwd|aw|sv|ответ|отв)(?:\s*\[\d+\])?\s*:\s*)+",
    re.IGNORECASE,
)
_MSGID_RE = re.compile(r"<[^<>\s]+>")


def _db_path():
    return (os.environ.get("HG_EMAIL_DB") or DEFAULT_DB).strip()


def _connect():
    path = _db_path()
    parent = os.path.dirname(path)
    if parent and not os.path.isdir(parent):
        os.makedirs(parent, mode=0o700, exist_ok=True)
    conn = sqlite3.connect(path, timeout=15)
    conn.row_factory = sqlite3.Row
    conn.execute("PRAGMA busy_timeout=15000")
    return conn


def _ensure():
    path = _db_path()
    with _LOCK:
        if path in _READY:
            return
        conn = _connect()
        try:
            conn.execute("PRAGMA journal_mode=WAL")
            conn.executescript(
                """
                CREATE TABLE IF NOT EXISTS seen (
                    msg_key TEXT PRIMARY KEY,
                    ts INTEGER NOT NULL
                );
                CREATE INDEX IF NOT EXISTS idx_seen_ts ON seen(ts);
                CREATE TABLE IF NOT EXISTS threads (
                    hydra_user TEXT NOT NULL,
                    peer_email TEXT NOT NULL,
                    subject_key TEXT NOT NULL,
                    subject TEXT NOT NULL DEFAULT '',
                    last_message_id TEXT NOT NULL DEFAULT '',
                    refs TEXT NOT NULL DEFAULT '',
                    updated_at INTEGER NOT NULL,
                    PRIMARY KEY (hydra_user, peer_email, subject_key)
                );
                CREATE INDEX IF NOT EXISTS idx_threads_peer
                    ON threads(hydra_user, peer_email, updated_at);
                """
            )
            conn.commit()
        finally:
            conn.close()
        _READY.add(path)


def normalize_subject(subject):
    """Canonical key for fallback threading by address + subject."""
    s = " ".join(str(subject or "").split())
    for _ in range(8):
        nxt = _REPLY_PREFIX_RE.sub("", s).strip()
        if nxt == s:
            break
        s = nxt
    return s.lower()[:300]


def split_message_ids(value):
    """Extract normalised <id> tokens from In-Reply-To/References headers."""
    text = str(value or "")
    ids = _MSGID_RE.findall(text)
    if not ids and text.strip():
        # Some MUAs omit angle brackets; keep a bounded single token.
        token = text.strip().split()[0]
        if len(token) <= 300:
            ids = [token if token.startswith("<") else "<" + token + ">"]
    return ids


def _join_refs(*groups):
    out = []
    for group in groups:
        for item in group:
            if item and item not in out:
                out.append(item)
    if len(out) > MAX_REFERENCES:
        out = out[-MAX_REFERENCES:]
    return " ".join(out)


def _refs_list(refs):
    return split_message_ids(refs)


def mark_seen(msg_key):
    """Return True when msg_key is new, False for a duplicate."""
    if not msg_key:
        return True
    _ensure()
    now = int(time.time())
    with _LOCK:
        conn = _connect()
        try:
            try:
                conn.execute("INSERT INTO seen(msg_key, ts) VALUES (?,?)", (msg_key, now))
            except sqlite3.IntegrityError:
                return False
            # Best-effort pruning keeps the dedup table bounded.
            conn.execute("DELETE FROM seen WHERE ts < ?", (now - SEEN_TTL,))
            conn.commit()
            return True
        finally:
            conn.close()


def unmark_seen(msg_key):
    """Remove a dedup marker when delivery failed before reaching XMPP."""
    if not msg_key:
        return
    _ensure()
    with _LOCK:
        conn = _connect()
        try:
            conn.execute("DELETE FROM seen WHERE msg_key=?", (msg_key,))
            conn.commit()
        finally:
            conn.close()


def record_inbound(hydra_user, peer_email, subject, message_id, in_reply_to="", references=""):
    """Record an inbound message and return the thread metadata.

    The returned dict has keys subject, last_message_id and refs; callers use
    it to keep the reply chain consistent.
    """
    user = (hydra_user or "").strip().lower()
    peer = (peer_email or "").strip().lower()
    sid = (message_id or "").strip()
    if not user or not peer:
        return {"subject": subject or "", "last_message_id": sid, "refs": sid}
    subject_raw = " ".join(str(subject or "").split())[:500]
    skey = normalize_subject(subject_raw) or "no-subject"
    inbound_refs = split_message_ids(references)
    reply_to = split_message_ids(in_reply_to)
    now = int(time.time())
    _ensure()
    with _LOCK:
        conn = _connect()
        try:
            row = conn.execute(
                "SELECT * FROM threads WHERE hydra_user=? AND peer_email=? AND subject_key=?",
                (user, peer, skey),
            ).fetchone()
            if row is None:
                lookup = reply_to + inbound_refs
                if lookup:
                    placeholders = ",".join("?" for _ in lookup)
                    row = conn.execute(
                        "SELECT * FROM threads WHERE hydra_user=? AND peer_email=?"
                        " AND last_message_id IN (" + placeholders + ")"
                        " ORDER BY updated_at DESC LIMIT 1",
                        [user, peer] + lookup,
                    ).fetchone()
            existing_refs = _refs_list(row["refs"]) if row else []
            chain = _join_refs(existing_refs, inbound_refs, reply_to, [sid] if sid else [])
            if row is not None:
                conn.execute(
                    "UPDATE threads SET subject=?, last_message_id=?, refs=?, updated_at=?"
                    " WHERE hydra_user=? AND peer_email=? AND subject_key=?",
                    (
                        row["subject"] or subject_raw,
                        sid or row["last_message_id"],
                        chain,
                        now,
                        user,
                        peer,
                        row["subject_key"],
                    ),
                )
                subject_out = row["subject"] or subject_raw
            else:
                conn.execute(
                    "INSERT INTO threads(hydra_user, peer_email, subject_key, subject,"
                    " last_message_id, refs, updated_at) VALUES (?,?,?,?,?,?,?)",
                    (user, peer, skey, subject_raw, sid, chain, now),
                )
                subject_out = subject_raw
            conn.commit()
            return {"subject": subject_out, "last_message_id": sid, "refs": chain}
        finally:
            conn.close()


def prepare_outbound(hydra_user, peer_email, fallback_subject="Hydra message"):
    """Return reply metadata for an outbound message to an external peer.

    Uses the most recently active thread for this user+peer. The subject is
    kept human-readable: ``Re: <original>`` unless already a reply prefix.
    """
    user = (hydra_user or "").strip().lower()
    peer = (peer_email or "").strip().lower()
    fallback = " ".join(str(fallback_subject or "Hydra message").split()) or "Hydra message"
    _ensure()
    with _LOCK:
        conn = _connect()
        try:
            row = conn.execute(
                "SELECT * FROM threads WHERE hydra_user=? AND peer_email=?"
                " ORDER BY updated_at DESC LIMIT 1",
                (user, peer),
            ).fetchone()
            if row is None:
                return {
                    "subject": fallback,
                    "in_reply_to": None,
                    "references": None,
                    "subject_key": normalize_subject(fallback) or "no-subject",
                    "subject_raw": fallback,
                    "thread_exists": False,
                }
            raw = (row["subject"] or "").strip()
            if not raw:
                out_subject = fallback
            elif _REPLY_PREFIX_RE.match(raw):
                out_subject = raw
            else:
                out_subject = "Re: " + raw
            last_id = (row["last_message_id"] or "").strip() or None
            refs = " ".join(_refs_list(row["refs"])) or None
            return {
                "subject": out_subject,
                "in_reply_to": last_id,
                "references": refs,
                "subject_key": row["subject_key"],
                "subject_raw": row["subject"],
                "thread_exists": True,
            }
        finally:
            conn.close()


def record_outbound(hydra_user, peer_email, thread, message_id):
    """Update the existing thread with the Message-ID we just sent."""
    user = (hydra_user or "").strip().lower()
    peer = (peer_email or "").strip().lower()
    sid = (message_id or "").strip()
    if not user or not peer or not sid:
        return
    # Reply-only policy: never create a thread from an outbound message.
    if not thread or not thread.get("thread_exists"):
        return
    now = int(time.time())
    _ensure()
    with _LOCK:
        conn = _connect()
        try:
            if thread.get("thread_exists"):
                row = conn.execute(
                    "SELECT * FROM threads WHERE hydra_user=? AND peer_email=? AND subject_key=?",
                    (user, peer, thread.get("subject_key") or ""),
                ).fetchone()
                if row is not None:
                    chain = _join_refs(_refs_list(row["refs"]), [sid])
                    conn.execute(
                        "UPDATE threads SET last_message_id=?, refs=?, updated_at=?"
                        " WHERE hydra_user=? AND peer_email=? AND subject_key=?",
                        (sid, chain, now, user, peer, row["subject_key"]),
                    )
                    conn.commit()
                    return
            skey = thread.get("subject_key") or normalize_subject(thread.get("subject")) or "no-subject"
            subject_raw = " ".join(str(thread.get("subject_raw") or thread.get("subject") or "Hydra message").split())[:500]
            chain = _join_refs([sid])
            conn.execute(
                "INSERT INTO threads(hydra_user, peer_email, subject_key, subject,"
                " last_message_id, refs, updated_at) VALUES (?,?,?,?,?,?,?)"
                " ON CONFLICT(hydra_user, peer_email, subject_key) DO UPDATE SET"
                " last_message_id=excluded.last_message_id, refs=excluded.refs,"
                " updated_at=excluded.updated_at",
                (user, peer, skey, subject_raw, sid, chain, now),
            )
            conn.commit()
        finally:
            conn.close()
