"""Metrics history (SQLite): samples, downsampling, range queries.
Вынесено из api.py дословно (P2). _history/_lock — из core."""
import json
import os
import sqlite3
import threading
import time
from hg_panel.core import _history, _lock  # noqa: F401

# ---------------- Metrics history (SQLite) ----------------
# Dashboard samples used to live only in a 120-point in-memory deque, so the
# graphs reset on every restart and only advanced while someone had the page
# open. Persisting them keeps history across restarts and page closes.
METRICS_DB = os.environ.get("ADMIN_METRICS_DB", "/var/lib/hg-server-admin/metrics.db")
METRICS_INTERVAL = max(5, int(os.environ.get("ADMIN_METRICS_INTERVAL", "10")))
METRICS_RETENTION_DAYS = int(os.environ.get("ADMIN_METRICS_RETENTION_DAYS", "30"))
METRICS_RANGES = {"1h": 3600, "6h": 21600, "24h": 86400, "7d": 604800}
_metrics_lock = threading.Lock()
_metrics_ready = False
_metrics_writes = 0
_last_metrics_ts = 0

_METRICS_COLUMNS = ("cpu", "memoryPercent", "diskPercent", "load1", "load5", "load15",
                    "uptimeSeconds", "users", "online", "muc", "mamCount", "offline", "rxBps", "txBps")


def metrics_init():
    global _metrics_ready
    try:
        parent = os.path.dirname(METRICS_DB) or "."
        os.makedirs(parent, mode=0o700, exist_ok=True)
        conn = sqlite3.connect(METRICS_DB, timeout=5)
        try:
            conn.execute("PRAGMA journal_mode=WAL")
            conn.execute("""
                CREATE TABLE IF NOT EXISTS metrics (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    ts INTEGER NOT NULL,
                    cpu REAL, memoryPercent REAL, diskPercent REAL,
                    load1 REAL, load5 REAL, load15 REAL,
                    uptimeSeconds INTEGER, users INTEGER, online INTEGER,
                    muc INTEGER, mamCount INTEGER, offline INTEGER,
                    rxBps REAL, txBps REAL
                )""")
            for col in ("rxBps", "txBps"):
                try:
                    conn.execute(f"ALTER TABLE metrics ADD COLUMN {col} REAL")
                except Exception:
                    pass
            conn.execute("CREATE INDEX IF NOT EXISTS idx_metrics_ts ON metrics(ts)")
            conn.commit()
            metrics_prune(conn)
        finally:
            conn.close()
        try:
            os.chmod(METRICS_DB, 0o600)
        except OSError:
            pass
        _metrics_ready = True
    except Exception as e:
        _metrics_ready = False
        print(json.dumps({"time": int(time.time() * 1000), "metrics_init_error": str(e)}, ensure_ascii=False), flush=True)


def metrics_prune(conn=None):
    cutoff = int((time.time() - METRICS_RETENTION_DAYS * 86400) * 1000)
    own = conn is None
    if own:
        conn = sqlite3.connect(METRICS_DB, timeout=5)
    try:
        conn.execute("DELETE FROM metrics WHERE ts < ?", (cutoff,))
        conn.commit()
    finally:
        if own:
            conn.close()


def record_metrics(sample):
    """Persist a sample at most once per METRICS_INTERVAL seconds."""
    global _metrics_ready, _metrics_writes, _last_metrics_ts
    now = int(sample.get("time") or time.time() * 1000)
    if now - _last_metrics_ts < METRICS_INTERVAL * 1000:
        return
    if not _metrics_ready:
        metrics_init()
        if not _metrics_ready:
            return
    try:
        with _metrics_lock:
            if now - _last_metrics_ts < METRICS_INTERVAL * 1000:
                return
            conn = sqlite3.connect(METRICS_DB, timeout=5)
            try:
                cols = ", ".join(_METRICS_COLUMNS)
                placeholders = ", ".join(["?"] * (1 + len(_METRICS_COLUMNS)))
                conn.execute(
                    f"INSERT INTO metrics(ts, {cols}) VALUES({placeholders})",
                    (now,) + tuple(sample.get(k) for k in _METRICS_COLUMNS),
                )
                conn.commit()
                _last_metrics_ts = now
                _metrics_writes += 1
                if _metrics_writes % 500 == 0:
                    metrics_prune(conn)
            finally:
                conn.close()
    except Exception as e:
        print(json.dumps({"time": int(time.time() * 1000), "metrics_write_error": str(e)}, ensure_ascii=False), flush=True)


def _downsample(rows, points):
    if len(rows) <= points:
        return rows
    step = len(rows) / float(points)
    out = []
    for i in range(points):
        chunk = rows[int(i * step):int((i + 1) * step)] or [rows[-1]]
        item = {"time": chunk[-1].get("time")}
        for key in _METRICS_COLUMNS:
            vals = [r[key] for r in chunk if isinstance(r.get(key), (int, float))]
            item[key] = round(sum(vals) / len(vals), 2) if vals else 0
        out.append(item)
    return out


def history(range_key="1h", points=240):
    key = range_key if range_key in METRICS_RANGES else "1h"
    seconds = METRICS_RANGES[key]
    now = int(time.time() * 1000)
    since = now - seconds * 1000
    rows = []
    if _metrics_ready or METRICS_DB:
        if not _metrics_ready:
            metrics_init()
        if _metrics_ready:
            try:
                bucket = max(METRICS_INTERVAL * 1000, int(seconds * 1000 / points))
                conn = sqlite3.connect(METRICS_DB, timeout=5)
                conn.row_factory = sqlite3.Row
                try:
                    cur = conn.execute(
                        "SELECT (ts / ?) AS bucket, MAX(ts) AS ts,"
                        " AVG(cpu) AS cpu, AVG(memoryPercent) AS memoryPercent, AVG(diskPercent) AS diskPercent,"
                        " AVG(load1) AS load1, AVG(load5) AS load5, AVG(load15) AS load15,"
                        " MAX(uptimeSeconds) AS uptimeSeconds, AVG(users) AS users, AVG(online) AS online,"
                        " AVG(muc) AS muc, MAX(mamCount) AS mamCount, MAX(offline) AS offline,"
                        " AVG(rxBps) AS rxBps, AVG(txBps) AS txBps"
                        " FROM metrics WHERE ts >= ? GROUP BY bucket ORDER BY bucket ASC",
                        (bucket, since),
                    )
                    rows = [{k: (round(v, 2) if isinstance(v, float) else v) for k, v in dict(r).items() if k != "bucket"}
                            for r in cur.fetchall()]
                    for r in rows:
                        r["time"] = r.pop("ts")
                finally:
                    conn.close()
            except Exception as e:
                print(json.dumps({"time": now, "metrics_read_error": str(e)}, ensure_ascii=False), flush=True)
    source = "db"
    if not rows:
        with _lock:
            rows = [dict(r) for r in _history if r.get("time", 0) >= since]
        rows = _downsample(rows, points)
        source = "memory"
    updated = max([r.get("time") or 0 for r in rows] or [0])
    return {"range": key, "rangeSeconds": seconds, "since": since, "items": rows,
            "updatedAt": updated or None, "source": source, "points": len(rows)}
