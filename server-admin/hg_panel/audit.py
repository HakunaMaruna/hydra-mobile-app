"""Audit log (SQLite): init/write/prune/query. Вынесено из api.py (P2), код дословный."""
import json
import os
import sqlite3
import threading
import time

# ---------------- Audit log (SQLite) ----------------
AUDIT_DB = os.environ.get("ADMIN_AUDIT_DB", "/var/lib/hg-server-admin/audit.db")
AUDIT_RETENTION_DAYS = int(os.environ.get("ADMIN_AUDIT_RETENTION_DAYS", "180"))
BACKUP_DIR = os.environ.get("ADMIN_BACKUP_DIR", "/var/lib/hg-server-admin/backups")
_audit_lock = threading.Lock()
_audit_ready = False
_audit_writes = 0


def audit_init():
    global _audit_ready
    try:
        parent = os.path.dirname(AUDIT_DB) or "."
        os.makedirs(parent, mode=0o700, exist_ok=True)
        conn = sqlite3.connect(AUDIT_DB, timeout=5)
        try:
            conn.execute("PRAGMA journal_mode=WAL")
            conn.execute("""
                CREATE TABLE IF NOT EXISTS audit (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    ts INTEGER NOT NULL,
                    action TEXT NOT NULL,
                    target TEXT NOT NULL DEFAULT '',
                    ip TEXT NOT NULL DEFAULT '',
                    user TEXT NOT NULL DEFAULT '',
                    result TEXT NOT NULL DEFAULT 'ok',
                    details TEXT NOT NULL DEFAULT ''
                )""")
            conn.execute("CREATE INDEX IF NOT EXISTS idx_audit_ts ON audit(ts DESC)")
            conn.execute("CREATE INDEX IF NOT EXISTS idx_audit_action ON audit(action)")
            conn.commit()
            audit_prune(conn)
        finally:
            conn.close()
        try:
            os.chmod(AUDIT_DB, 0o600)
        except OSError:
            pass
        _audit_ready = True
    except Exception as e:
        _audit_ready = False
        print(json.dumps({"time": int(time.time() * 1000), "audit_init_error": str(e)}, ensure_ascii=False), flush=True)


def audit_prune(conn=None):
    cutoff = int((time.time() - AUDIT_RETENTION_DAYS * 86400) * 1000)
    own = conn is None
    if own:
        conn = sqlite3.connect(AUDIT_DB, timeout=5)
    try:
        conn.execute("DELETE FROM audit WHERE ts < ?", (cutoff,))
        conn.commit()
    finally:
        if own:
            conn.close()


def audit_write(action, target="", result="ok", ip="", user="", details=""):
    global _audit_writes
    if not _audit_ready:
        audit_init()
        if not _audit_ready:
            return
    try:
        with _audit_lock:
            conn = sqlite3.connect(AUDIT_DB, timeout=5)
            try:
                conn.execute(
                    "INSERT INTO audit(ts, action, target, ip, user, result, details) VALUES(?,?,?,?,?,?,?)",
                    (int(time.time() * 1000), str(action)[:120], str(target)[:300], str(ip)[:64],
                     str(user)[:120], str(result)[:20], str(details)[:1000]),
                )
                conn.commit()
                _audit_writes += 1
                if _audit_writes % 500 == 0:
                    audit_prune(conn)
            finally:
                conn.close()
    except Exception as e:
        print(json.dumps({"time": int(time.time() * 1000), "audit_write_error": str(e)}, ensure_ascii=False), flush=True)


def audit_query(limit=100, offset=0, q="", result="", action="", since_ms=None):
    where, args = [], []
    if q:
        like = "%" + q + "%"
        where.append("(action LIKE ? OR target LIKE ? OR user LIKE ? OR ip LIKE ?)")
        args.extend([like, like, like, like])
    if result:
        where.append("result = ?")
        args.append(result)
    if action:
        where.append("action LIKE ?")
        args.append(action + "%")
    if since_ms:
        where.append("ts >= ?")
        args.append(int(since_ms))
    where_sql = (" WHERE " + " AND ".join(where)) if where else ""
    conn = sqlite3.connect(AUDIT_DB, timeout=5)
    conn.row_factory = sqlite3.Row
    try:
        total = conn.execute("SELECT COUNT(*) FROM audit" + where_sql, args).fetchone()[0]
        rows = conn.execute(
            "SELECT id, ts, action, target, ip, user, result, details FROM audit" + where_sql +
            " ORDER BY id DESC LIMIT ? OFFSET ?", args + [int(limit), int(offset)]
        ).fetchall()
    finally:
        conn.close()
    return {"items": [dict(r) for r in rows], "total": total, "limit": int(limit), "offset": int(offset)}
