"""Background cache warmer: periodic snapshot/user/room/status refresh.
Вынесено из api.py дословно (P2). WARM_TARGETS ссылается на функции
core/health при импорте модуля (порядок: api.py импортирует core и
health до warmer)."""
import json
import os
import threading
import time
from hg_panel.core import cached, rooms_cached, snapshot, user_rows  # noqa: F401
from hg_panel.health import status_snapshot  # noqa: F401

# ---------------- Background cache warmer ----------------
# Expensive reads are `docker exec ejabberdctl` calls (~1s each). Warming the
# main snapshots in the background keeps the dashboard instant on first open
# instead of paying the cold cost in the request path.
WARM_ENABLED = os.environ.get("ADMIN_WARM_ENABLED", "1") == "1"
WARM_INTERVAL = max(2.0, float(os.environ.get("ADMIN_WARM_INTERVAL", "5")))
WARM_TARGETS = (
    ("snapshot", 10, snapshot, True),
    ("users", 10, user_rows, True),
    ("rooms", 300, rooms_cached, True),
    ("status", 30, status_snapshot, False),
)

_warm_state = {"lastRun": 0, "lastOk": 0, "lastError": None, "runs": 0, "failures": 0}


def _warm_once():
    for key, ttl, fn, allow_stale in WARM_TARGETS:
        try:
            cached(key, ttl, fn, allow_stale=allow_stale)
            _warm_state["lastOk"] = int(time.time())
        except Exception as e:
            _warm_state["failures"] += 1
            _warm_state["lastError"] = {"key": key, "error": str(e), "time": int(time.time())}
            print(json.dumps({"time": int(time.time() * 1000), "warm_error": key, "error": str(e)}, ensure_ascii=False), flush=True)
        # Stagger targets so parallel cold work does not spike CPU.
        time.sleep(0.2)
    _warm_state["runs"] += 1
    _warm_state["lastRun"] = int(time.time())


def _warm_loop():
    # Let the HTTP server bind first; requests coalesce with the first warm.
    time.sleep(1)
    while True:
        _warm_once()
        time.sleep(WARM_INTERVAL)


def warm_status():
    return dict(_warm_state, interval=WARM_INTERVAL, enabled=WARM_ENABLED)
