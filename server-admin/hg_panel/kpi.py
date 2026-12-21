"""KPI aggregation for the admin dashboard (REMEDIATION_PLAN 9.2.2).

Stores client-side metric aggregates (no message content, no JIDs) and
computes dashboard KPIs: active users (approx), messages/day trend, OMEMO
decrypt failure rate.

The source of truth for server counters is the existing metrics.db samples
written by hg_panel.metrics.record_metrics(). Client aggregates are stored in
a separate table in the same DB.
"""
import json
import os
import sqlite3
import threading
import time
from typing import Any, Dict, List

from hg_panel.metrics import METRICS_DB, _metrics_lock, metrics_init

_kpi_ready = False
_kpi_lock = threading.Lock()

# Strict allow-list: only numeric counters, no free-form content.
_ALLOWED_METRIC_KEYS = {
    "omemo_decrypt_ok",
    "omemo_decrypt_fail",
    "msg_sent",
    "msg_delivered",
    "catalog_open_count",
    "catalog_open_avg_ms",
}
_MAX_STR = 64
_MAX_BODY_KEYS = 32


def _connect() -> sqlite3.Connection:
    conn = sqlite3.connect(METRICS_DB, timeout=5)
    conn.row_factory = sqlite3.Row
    return conn


def kpi_init() -> None:
    """Create KPI tables (idempotent). Safe to call repeatedly."""
    global _kpi_ready
    if _kpi_ready:
        return
    metrics_init()  # ensures DB directory exists
    try:
        with _kpi_lock:
            conn = _connect()
            try:
                conn.execute("PRAGMA journal_mode=WAL")
                conn.execute(
                    """
                    CREATE TABLE IF NOT EXISTS client_metrics_daily (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        day TEXT NOT NULL,
                        install_id TEXT NOT NULL DEFAULT '',
                        app_version TEXT NOT NULL DEFAULT '',
                        build INTEGER NOT NULL DEFAULT 0,
                        omemo_decrypt_ok INTEGER NOT NULL DEFAULT 0,
                        omemo_decrypt_fail INTEGER NOT NULL DEFAULT 0,
                        msg_sent INTEGER NOT NULL DEFAULT 0,
                        msg_delivered INTEGER NOT NULL DEFAULT 0,
                        catalog_open_count INTEGER NOT NULL DEFAULT 0,
                        catalog_open_avg_ms INTEGER NOT NULL DEFAULT 0,
                        updated_at INTEGER NOT NULL,
                        UNIQUE(day, install_id, app_version, build)
                    )
                    """
                )
                conn.execute(
                    "CREATE INDEX IF NOT EXISTS idx_client_metrics_day ON client_metrics_daily(day)"
                )
                conn.commit()
            finally:
                conn.close()
        _kpi_ready = True
    except Exception as e:
        _kpi_ready = False
        print(json.dumps({"time": int(time.time() * 1000), "kpi_init_error": str(e)}, ensure_ascii=False), flush=True)


def _safe_str(value: Any, max_len: int = _MAX_STR) -> str:
    if value is None:
        return ""
    s = str(value).strip()
    return s[:max_len]


def _safe_int(value: Any, default: int = 0, lo: int = 0, hi: int = 10 ** 9) -> int:
    try:
        n = int(value)
    except Exception:
        return default
    if n < lo:
        return lo
    if n > hi:
        return hi
    return n


def ingest_client_metrics(payload: Dict[str, Any], now_ms: int = None) -> Dict[str, Any]:
    """Validate and upsert a client metrics aggregate.

    Returns {"ok": True, "day": ...} on success or {"error": ...} on validation failure.
    """
    if not isinstance(payload, dict):
        return {"error": "bad_payload"}
    if len(payload) > _MAX_BODY_KEYS:
        return {"error": "too_many_fields"}

    schema = _safe_int(payload.get("schema"), default=0)
    if schema != 1:
        return {"error": "unsupported_schema"}

    metrics = payload.get("metrics")
    if not isinstance(metrics, dict) or not metrics:
        return {"error": "missing_metrics"}
    # Reject unknown keys to prevent accidental PII/content leakage.
    for k in metrics.keys():
        if k not in _ALLOWED_METRIC_KEYS:
            return {"error": "unknown_metric_key", "key": _safe_str(k, 40)}

    now_ms = int(now_ms or time.time() * 1000)
    day = time.strftime("%Y-%m-%d", time.gmtime(now_ms / 1000.0))
    install_id = _safe_str(payload.get("installId") or payload.get("install_id") or "", 64)
    app_version = _safe_str(payload.get("appVersion") or payload.get("app_version") or "", 32)
    build = _safe_int(payload.get("build"), default=0, lo=0, hi=10 ** 7)

    values = {k: _safe_int(metrics.get(k), default=0) for k in _ALLOWED_METRIC_KEYS}

    kpi_init()
    if not _kpi_ready:
        return {"error": "storage_unavailable"}

    with _kpi_lock:
        conn = _connect()
        try:
            conn.execute(
                """
                INSERT INTO client_metrics_daily (
                    day, install_id, app_version, build,
                    omemo_decrypt_ok, omemo_decrypt_fail, msg_sent, msg_delivered,
                    catalog_open_count, catalog_open_avg_ms, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(day, install_id, app_version, build) DO UPDATE SET
                    omemo_decrypt_ok = excluded.omemo_decrypt_ok,
                    omemo_decrypt_fail = excluded.omemo_decrypt_fail,
                    msg_sent = excluded.msg_sent,
                    msg_delivered = excluded.msg_delivered,
                    catalog_open_count = excluded.catalog_open_count,
                    catalog_open_avg_ms = excluded.catalog_open_avg_ms,
                    updated_at = excluded.updated_at
                """,
                (
                    day,
                    install_id,
                    app_version,
                    build,
                    values["omemo_decrypt_ok"],
                    values["omemo_decrypt_fail"],
                    values["msg_sent"],
                    values["msg_delivered"],
                    values["catalog_open_count"],
                    values["catalog_open_avg_ms"],
                    now_ms,
                ),
            )
            conn.commit()
        finally:
            conn.close()
    return {"ok": True, "day": day}


def _day_start_ms(days_ago: int, now_ms: int) -> int:
    # Start of UTC day N days ago.
    now_s = now_ms / 1000.0
    day_s = int(now_s // 86400) * 86400 - days_ago * 86400
    return day_s * 1000


def _query_rows(query: str, args: tuple = ()) -> List[Dict[str, Any]]:
    conn = _connect()
    try:
        cur = conn.execute(query, args)
        return [dict(r) for r in cur.fetchall()]
    finally:
        conn.close()


def kpi_summary(days: int = 30, now_ms: int = None) -> Dict[str, Any]:
    """Return KPI dashboard payload.

    - active users: approximation from metrics samples (peak online per day; users count).
      Exact DAU/WAU/MAU requires server session logs; this is honest and cheap.
    - messages per day: delta of (mamCount+offline) between last and first sample of day.
    - omemo errors: aggregated from client_metrics_daily.
    """
    kpi_init()
    now_ms = int(now_ms or time.time() * 1000)
    days = max(1, min(int(days or 30), 90))
    since_ms = _day_start_ms(days - 1, now_ms)

    # Messages/users from server metric samples.
    samples = _query_rows(
        """
        SELECT ts, users, online, mamCount, offline
        FROM metrics
        WHERE ts >= ?
        ORDER BY ts ASC
        """,
        (since_ms,),
    )

    by_day: Dict[str, Dict[str, Any]] = {}
    for s in samples:
        day = time.strftime("%Y-%m-%d", time.gmtime(int(s["ts"]) / 1000.0))
        slot = by_day.setdefault(
            day,
            {
                "day": day,
                "peak_online": 0,
                "users": 0,
                "messages_total_first": None,
                "messages_total_last": None,
            },
        )
        online = _safe_int(s.get("online"), 0)
        users = _safe_int(s.get("users"), 0)
        total_msgs = _safe_int(s.get("mamCount"), 0) + _safe_int(s.get("offline"), 0)
        if online > slot["peak_online"]:
            slot["peak_online"] = online
        if users > slot["users"]:
            slot["users"] = users
        if slot["messages_total_first"] is None:
            slot["messages_total_first"] = total_msgs
        slot["messages_total_last"] = total_msgs

    # Fill missing days with zeros so charts are stable.
    days_out: List[Dict[str, Any]] = []
    for i in range(days - 1, -1, -1):
        day = time.strftime("%Y-%m-%d", time.gmtime(_day_start_ms(i, now_ms) / 1000.0))
        slot = by_day.get(day)
        if not slot:
            days_out.append({"day": day, "peak_online": 0, "users": 0, "messages": 0})
        else:
            first = slot["messages_total_first"] or 0
            last = slot["messages_total_last"] or 0
            delta = last - first
            if delta < 0:
                # Counter reset: don't show negative, use last as lower-bound.
                delta = last
            days_out.append(
                {
                    "day": day,
                    "peak_online": slot["peak_online"],
                    "users": slot["users"],
                    "messages": delta,
                }
            )

    # OMEMO/client aggregates.
    omemo_rows = _query_rows(
        """
        SELECT day,
               SUM(omemo_decrypt_ok) AS ok,
               SUM(omemo_decrypt_fail) AS fail,
               SUM(msg_sent) AS msg_sent,
               SUM(msg_delivered) AS msg_delivered,
               SUM(catalog_open_count) AS catalog_open_count,
               SUM(catalog_open_avg_ms * catalog_open_count) AS catalog_open_total_ms
        FROM client_metrics_daily
        WHERE day >= ?
        GROUP BY day
        ORDER BY day ASC
        """,
        (time.strftime("%Y-%m-%d", time.gmtime(since_ms / 1000.0)),),
    )
    omemo_by_day = {r["day"]: r for r in omemo_rows}
    omemo_out = []
    for d in days_out:
        r = omemo_by_day.get(d["day"], {})
        ok = _safe_int(r.get("ok"), 0)
        fail = _safe_int(r.get("fail"), 0)
        total = ok + fail
        fail_pct = round((fail * 100.0 / total), 2) if total > 0 else 0.0
        omemo_out.append({"day": d["day"], "ok": ok, "fail": fail, "fail_pct": fail_pct})

    today = days_out[-1] if days_out else {"day": "", "peak_online": 0, "users": 0, "messages": 0}
    today_omemo = omemo_out[-1] if omemo_out else {"ok": 0, "fail": 0, "fail_pct": 0.0}

    # WAU/MAU approximation: max peak_online over window as "seen online" proxy,
    # and also report registered users. Honest labeling in response.
    wau_window = days_out[-7:] if len(days_out) >= 7 else days_out
    mau_window = days_out
    wau_peak = max((d["peak_online"] for d in wau_window), default=0)
    mau_peak = max((d["peak_online"] for d in mau_window), default=0)

    return {
        "generatedAt": now_ms,
        "days": days,
        "activeUsers": {
            "dau_peak_online": today.get("peak_online", 0),
            "wau_peak_online": wau_peak,
            "mau_peak_online": mau_peak,
            "registered_users": today.get("users", 0),
            "source": "approximation_from_metrics_samples",
            "note": "Точный DAU/WAU/MAU требует серверных логов сессий; здесь peak online по выборкам метрик.",
        },
        "messagesToday": today.get("messages", 0),
        "omemoToday": today_omemo,
        "series": {
            "messagesPerDay": [{"day": d["day"], "messages": d["messages"]} for d in days_out],
            "activeUsersPerDay": [
                {"day": d["day"], "peak_online": d["peak_online"], "registered_users": d["users"]}
                for d in days_out
            ],
            "omemoPerDay": omemo_out,
        },
    }
