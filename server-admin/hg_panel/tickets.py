"""Tickets system: create/read/update tickets from admin panel.
Вынесено из api.py (P2), following the reports pattern.
Statuses: open -> in_progress -> resolved -> closed.
Tickets can be assigned to admins and have a response field."""
import json
import os
import sqlite3
import threading
import time

TICKETS_DB = os.environ.get("TICKETS_DB", "/var/lib/hg-server-admin/tickets.db")
TICKETS_DIR = os.path.dirname(TICKETS_DB)

def _ensure_db():
    """Initialize the tickets SQLite database and create the table if needed."""
    os.makedirs(TICKETS_DIR, exist_ok=True)
    conn = sqlite3.connect(TICKETS_DB, timeout=5)
    try:
        conn.execute("PRAGMA journal_mode=WAL")
        conn.execute("""
            CREATE TABLE IF NOT EXISTS tickets (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                jid TEXT NOT NULL,
                subject TEXT NOT NULL,
                status TEXT NOT NULL DEFAULT 'open',
                response TEXT,
                created_at INTEGER NOT NULL,
                answered_at INTEGER,
                is_anon INTEGER NOT NULL DEFAULT 0
            )
        """)
        conn.execute("CREATE INDEX IF NOT EXISTS idx_tickets_status ON tickets(status)")
        conn.execute("CREATE INDEX IF NOT EXISTS idx_tickets_jid ON tickets(jid)")
        conn.commit()
    finally:
        conn.close()

def _get_conn():
    """Get a new connection with WAL mode."""
    conn = sqlite3.connect(TICKETS_DB, timeout=5)
    try:
        conn.execute("PRAGMA journal_mode=WAL")
        return conn
    except Exception:
        conn.close()
        return None

# Ensure table exists on import
_ensure_db()

def ticket_id_to_str(tid):
    """Convert ticket id integer to string for API compatibility."""
    return str(tid) if tid else ""

def tickets_list(status=None, q="", limit=50, offset=0):
    """Return list of tickets with pagination.
    status: filter by 'open'|'in_progress'|'resolved'|'closed'
    q: search in subject+jid (case-insensitive)
    limit: max items (clamped 1-500)
    offset: skip N items
    Returns: (items_list, total_count)
    """
    limit = max(1, min(500, int(limit or 50)))
    offset = max(0, int(offset or 0))
    conn = _get_conn()
    if conn is None:
        return [], 0
    try:
        base_q = "SELECT id, jid, subject, status, response, created_at, answered_at, is_anon FROM tickets WHERE 1=1"
        count_q = "SELECT COUNT(*) FROM tickets WHERE 1=1"
        params = []
        if status:
            base_q += " AND status = ?"
            count_q += " AND status = ?"
            params.append(status)
        if q:
            search = f"%{q.lower()}%"
            base_q += " AND (LOWER(jid) LIKE ? OR LOWER(subject) LIKE ?)"
            count_q += " AND (LOWER(jid) LIKE ? OR LOWER(subject) LIKE ?)"
            params.append(search)
            params.append(search)
        base_q += " ORDER BY id DESC LIMIT ? OFFSET ?"
        params.extend([limit, offset])
        cur = conn.execute(base_q, params)
        items = []
        for row in cur.fetchall():
            items.append({
                "id": row[0],
                "jid": row[1] or "",
                "subject": row[2] or "",
                "status": row[3] or "open",
                "response": row[4] or "",
                "created_at": row[5] or 0,
                "answered_at": row[6] or 0,
                "is_anon": bool(row[7]),
            })
        # Count total
        cur2 = conn.execute(count_q, params[:-2])
        total = cur2.fetchone()[0]
        return items, total
    except Exception as e:
        print(json.dumps({"time": int(time.time() * 1000), "tickets_error": str(e)[:200]}), flush=True)
        return [], 0
    finally:
        try:
            conn.close()
        except Exception:
            pass

def ticket_create(jid, subject, is_anon=False, response=None):
    """Create a new ticket. Returns ticket id."""
    conn = _get_conn()
    if conn is None:
        return None
    try:
        created_at = int(time.time() * 1000)
        conn.execute(
            "INSERT INTO tickets (jid, subject, status, response, created_at, answered_at, is_anon) VALUES (?, ?, 'open', ?, ?, 0, ?)",
            (jid, subject, response, created_at, 1 if is_anon else 0)
        )
        conn.commit()
        cur = conn.execute("SELECT last_insert_rowid()")
        tid = cur.fetchone()[0]
        return tid
    except Exception as e:
        print(json.dumps({"time": int(time.time() * 1000), "ticket_create_error": str(e)[:200]}), flush=True)
        return None
    finally:
        try:
            conn.close()
        except Exception:
            pass

def ticket_answer(tid, response, set_status="in_progress"):
    """Add a response to a ticket and optionally change status."""
    conn = _get_conn()
    if conn is None:
        return False
    try:
        now = int(time.time() * 1000)
        valid_statuses = {"open", "in_progress", "resolved", "closed"}
        if set_status not in valid_statuses:
            set_status = "open"
        cur = conn.execute(
            "UPDATE tickets SET response = ?, status = ?, answered_at = ? WHERE id = ?",
            (response, set_status, now, tid)
        )
        if cur.rowcount == 0:
            conn.rollback()
            return False
        if set_status in ("resolved", "closed") and not conn.execute(
            "SELECT answered_at FROM tickets WHERE id = ?", (tid,)
        ).fetchone()[0]:
            conn.execute("UPDATE tickets SET answered_at = ? WHERE id = ?", (now, tid))
        conn.commit()
        return True
    except Exception as e:
        print(json.dumps({"time": int(time.time() * 1000), "ticket_answer_error": str(e)[:200]}), flush=True)
        return False
    finally:
        try:
            conn.close()
        except Exception:
            pass

def ticket_get(tid):
    """Get a single ticket by id. Returns dict or None."""
    conn = _get_conn()
    if conn is None:
        return None
    try:
        cur = conn.execute(
            "SELECT id, jid, subject, status, response, created_at, answered_at, is_anon FROM tickets WHERE id = ?",
            (tid,)
        )
        row = cur.fetchone()
        if row is None:
            return None
        return {
            "id": row[0],
            "jid": row[1] or "",
            "subject": row[2] or "",
            "status": row[3] or "open",
            "response": row[4] or "",
            "created_at": row[5] or 0,
            "answered_at": row[6] or 0,
            "is_anon": bool(row[7]),
        }
    except Exception as e:
        print(json.dumps({"time": int(time.time() * 1000), "ticket_get_error": str(e)[:200]}), flush=True)
        return None
    finally:
        try:
            conn.close()
        except Exception:
            pass

def ticket_delete(tid):
    """Delete a ticket (admin only). Returns True if deleted."""
    conn = _get_conn()
    if conn is None:
        return False
    try:
        conn.execute("DELETE FROM tickets WHERE id = ?", (tid,))
        conn.commit()
        return conn.total_changes > 0
    except Exception as e:
        print(json.dumps({"time": int(time.time() * 1000), "ticket_delete_error": str(e)[:200]}), flush=True)
        return False
    finally:
        try:
            conn.close()
        except Exception:
            pass

def tickets_count(status=None):
    """Return total count of tickets, optionally filtered by status."""
    conn = _get_conn()
    if conn is None:
        return 0
    try:
        q = "SELECT COUNT(*) FROM tickets"
        params = []
        if status:
            q += " WHERE status = ?"
            params.append(status)
        cur = conn.execute(q, params)
        return cur.fetchone()[0]
    except Exception as e:
        print(json.dumps({"time": int(time.time() * 1000), "tickets_count_error": str(e)[:200]}), flush=True)
        return 0
    finally:
        try:
            conn.close()
        except Exception:
            pass
