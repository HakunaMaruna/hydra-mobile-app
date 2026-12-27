"""Reports (complaints): JSON store + status overrides + watcher events.
Вынесено из api.py дословно (P2). REPORTS_* и alert-хелперы — из alerts."""
import json
import os
import time
from hg_panel.alerts import (  # noqa: F401
    REPORTS_FILE, REPORT_STATUS_FILE, REPORTS_LOCK,
    _event_watch_lock, _event_watch_state, _panel_link, alert_event, alerts_enabled,
)
from hg_panel.core import rooms  # noqa: F401

# ---------------- Reports (complaints) ----------------
_REPORT_REASON_LABELS = {
    "spam": "Спам",
    "abuse": "Оскорбления/угрозы",
    "violence": "Насилие",
    "adult": "Взрослый контент",
    "fraud": "Мошенничество",
    "other": "Другое",
}

def _load_reports_raw():
    try:
        with open(REPORTS_FILE, encoding="utf-8") as f:
            data = json.load(f)
        return data if isinstance(data, list) else []
    except FileNotFoundError:
        return []
    except Exception:
        return []

def _load_report_status_overrides():
    try:
        with open(REPORT_STATUS_FILE, encoding="utf-8") as f:
            data = json.load(f)
        return data if isinstance(data, dict) else {}
    except Exception:
        return {}

def _save_report_status_overrides(overrides):
    parent = os.path.dirname(REPORT_STATUS_FILE) or "."
    os.makedirs(parent, mode=0o700, exist_ok=True)
    tmp = REPORT_STATUS_FILE + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(overrides, f, ensure_ascii=False, indent=1)
    os.chmod(tmp, 0o600)
    os.replace(tmp, REPORT_STATUS_FILE)

def _clean_report(raw, overrides=None):
    if not isinstance(raw, dict):
        return None
    rid = str(raw.get("id") or "").strip()
    if not rid:
        return None
    overrides = overrides or {}
    override = overrides.get(rid) if isinstance(overrides.get(rid), dict) else {}
    status = str(override.get("status") or raw.get("status") or "new").strip().lower()
    if status not in ("new", "resolved", "dismissed"):
        status = "new"
    return {
        "id": rid[:128],
        "ts": str(raw.get("ts") or "")[:64],
        "reporter": str(raw.get("reporter") or "")[:160],
        "targetJid": str(raw.get("targetJid") or "")[:160],
        "roomJid": str(raw.get("roomJid") or "")[:160],
        "messageId": str(raw.get("messageId") or "")[:128],
        "reason": str(raw.get("reason") or "other")[:32],
        "reasonLabel": _REPORT_REASON_LABELS.get(str(raw.get("reason") or "other"), "Другое"),
        "comment": str(raw.get("comment") or "")[:500],
        "preview": str(raw.get("preview") or "")[:300],
        "status": status,
        "statusUpdatedAt": override.get("updated_at") or None,
    }

def reports_snapshot(status="new", q="", limit=100, offset=0):
    with REPORTS_LOCK:
        overrides = _load_report_status_overrides()
        raw_items = _load_reports_raw()
    items = []
    for raw in raw_items:
        item = _clean_report(raw, overrides)
        if item:
            items.append(item)
    items.sort(key=lambda x: (x.get("ts") or "", x.get("id") or ""), reverse=True)
    counts = {"new": 0, "resolved": 0, "dismissed": 0, "total": len(items)}
    for item in items:
        counts[item["status"]] = counts.get(item["status"], 0) + 1
    wanted = str(status or "new").strip().lower()
    if wanted != "all":
        items = [x for x in items if x["status"] == wanted]
    needle = str(q or "").strip().lower()
    if needle:
        items = [x for x in items if needle in " ".join(
            str(x.get(k) or "") for k in ("id", "reporter", "targetJid", "roomJid", "reasonLabel", "comment", "preview")
        ).lower()]
    total = len(items)
    limit = max(1, min(500, int(limit or 100)))
    offset = max(0, int(offset or 0))
    return {"items": items[offset:offset + limit], "total": total, "limit": limit, "offset": offset, "counts": counts}

def set_report_status(report_id, status):
    report_id = str(report_id or "").strip()
    status = str(status or "").strip().lower()
    if status not in ("new", "resolved", "dismissed"):
        raise ValueError("bad_status")
    with REPORTS_LOCK:
        overrides = _load_report_status_overrides()
        found = None
        for raw in _load_reports_raw():
            item = _clean_report(raw, overrides)
            if item and item["id"] == report_id:
                found = item
                break
        if not found:
            raise ValueError("report_not_found")
        overrides[report_id] = {"status": status, "updated_at": int(time.time() * 1000)}
        _save_report_status_overrides(overrides)
        found["status"] = status
        return found

def watch_reports_events():
    if not alerts_enabled():
        return
    with REPORTS_LOCK:
        overrides = _load_report_status_overrides()
        raw_items = _load_reports_raw()
    current = {}
    ordered = []
    for raw in raw_items:
        item = _clean_report(raw, overrides)
        if item:
            current[item["id"]] = item
            ordered.append(item)
    with _event_watch_lock:
        previous = _event_watch_state.get("reports")
        _event_watch_state["reports"] = set(current.keys())
    if previous is None:
        return
    new_items = [x for x in ordered if x["id"] not in previous]
    for item in new_items:
        links = [("Открыть жалобу", _panel_link("reports", {"report": item["id"]}))] 
        target_local = item["targetJid"].split("@")[0].split("/")[0]
        room_local = item["roomJid"].split("@")[0].split("/")[0] if item["roomJid"] else ""
        if target_local and not item["roomJid"].startswith(item["targetJid"].split("@")[0]):
            links.append(("Открыть пользователя", _panel_link("users", {"user": target_local})))
        if room_local:
            links.append(("Открыть чат-комнату", _panel_link("rooms", {"room": room_local})))
        details = {
            "Причина": item["reasonLabel"],
            "На кого": item["targetJid"],
        }
        if item["roomJid"]:
            details["Где"] = item["roomJid"]
        details["От кого"] = item["reporter"]
        if item["preview"]:
            details["Сообщение"] = item["preview"]
        if item["comment"]:
            details["Комментарий"] = item["comment"]
        alert_event(
            "Жалоба", "Новая жалоба — нужна проверка", details,
            ok=False, label="Событие", cooldown=0, links=links,
            key="watch:report:" + item["id"],
        )

# ---------------- Background cache warmer (P2: hg_panel/warmer.py) ----------------
from hg_panel.warmer import (  # noqa: F401
    WARM_ENABLED, WARM_INTERVAL, WARM_TARGETS, _warm_state,
    _warm_once, _warm_loop, warm_status,
)

# ---------------- Audit log (SQLite) ----------------
