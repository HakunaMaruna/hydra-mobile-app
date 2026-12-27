"""Shared core: config, caches, ejabberd runners/helpers, snapshots.
Вынесено из api.py дословно (P2); feature-модули импортируют отсюда.
BACKUP_DIR берётся из hg_panel.audit (единая точка определения)."""
from hg_panel.audit import BACKUP_DIR  # noqa: F401

#!/usr/bin/env python3
"""Hydra ejabberd admin dashboard API. Run on server; admin-only."""

from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import base64
import html as _html
import io
import json
import os
import shutil
import sqlite3
import ssl
import subprocess
import threading
import time
import urllib.parse
import urllib.request
import urllib.error
import re
from collections import deque
from concurrent.futures import ThreadPoolExecutor

MAX_JSON_BODY = 1 << 20  # 1 MiB: cap request bodies (DoS)
DOMAIN = os.environ.get("EJABBERD_DOMAIN", "localhost")
MUC_SERVICE = os.environ.get("EJABBERD_MUC", "conference." + DOMAIN)
CONTAINER = os.environ.get("EJABBERD_CONTAINER", "haligali-ejabberd")
PORT = int(os.environ.get("PORT", "8787"))
HOST = os.environ.get("HOST", "127.0.0.1")

_history = deque(maxlen=120)
_prev_cpu = None
_lock = threading.Lock()
# --- Caches ---------------------------------------------------------------
# Every ejabberdctl call is a `docker exec` + Erlang node connect (expensive).
# The dashboard used to run hundreds of them per request, every 5s, with no
# caching or coalescing, which saturated the CPU on prod. Read commands are
# cached briefly; whole endpoint snapshots are cached and computed once.
_cache_lock = threading.RLock()
_cache = {}          # endpoint key -> (expires_at, value)
_ej_cache = {}       # tuple(args) -> (expires_at, (stdout, stderr, code))

_EJ_READ_TTL = {
    "connected_users": 30,
    "connected_users_info": 60,
    "connected_users_number": 30,
    "connected_users_vhost": 60,
    "user_sessions_info": 30,
    "registered_users": 120,
    "registered_vhosts": 300,
    "list_banned": 120,
    "get_mam_count": 120,
    "get_offline_count": 120,
    "muc_online_rooms": 300,
    "get_room_occupants_number": 600,
    "get_room_occupants": 120,
    "get_room_affiliations": 600,
    "get_room_options": 1800,
    "get_loglevel": 300,
    "modules_installed": 900,
    "modules_available": 900,
    "status": 60,
}

def _cache_get(store, key):
    with _cache_lock:
        hit = store.get(key)
        if hit and hit[0] > time.time():
            return hit[1]
    return None

_EJ_FAIL_TTL = 30
ROOMS_CACHE_TTL = 300


def _cache_put(store, key, ttl, value):
    with _cache_lock:
        store[key] = (time.time() + ttl, value)

_inflight = {}  # endpoint key -> Event, while one thread computes it
_cache_generation = 0

def _refresh_in_background(key, ttl, fn, ev, gen):
    try:
        value = fn()
        with _cache_lock:
            if gen == _cache_generation:
                _cache[key] = (time.time() + ttl, value)
    except BaseException as e:
        print(json.dumps({"time": int(time.time() * 1000), "cache_refresh_error": key, "error": str(e)}, ensure_ascii=False), flush=True)
    finally:
        with _cache_lock:
            _inflight.pop(key, None)
        ev.set()

def cached(key, ttl, fn, allow_stale=True):
    """Return a cached snapshot. When allow_stale is true, expired values are
    served immediately while a background thread refreshes them. Health/status
    checks pass allow_stale=False so they never report a stale "all good"."""
    while True:
        now = time.time()
        with _cache_lock:
            gen = _cache_generation
            hit = _cache.get(key)
            if hit is not None and hit[0] > now:
                return hit[1]
            ev = _inflight.get(key)
            if ev is None:
                ev = threading.Event()
                _inflight[key] = ev
                owner = True
            else:
                owner = False
            stale = hit[1] if hit is not None else None

        if not owner:
            if stale is not None and allow_stale:
                return stale
            ev.wait()
            continue

        if stale is not None and allow_stale:
            threading.Thread(target=_refresh_in_background, args=(key, ttl, fn, ev, gen),
                             name="cache-refresh-" + str(key), daemon=True).start()
            return stale

        try:
            value = fn()  # no cached value yet: first caller pays the cold read once
        except BaseException:
            with _cache_lock:
                _inflight.pop(key, None)
            ev.set()
            raise
        with _cache_lock:
            if gen == _cache_generation:
                _cache[key] = (time.time() + ttl, value)
            _inflight.pop(key, None)
        ev.set()
        return value

def invalidate_caches():
    global _cache_generation
    with _cache_lock:
        _cache_generation += 1
        _cache.clear()
        # Keep the expensive ejabberdctl read cache: dropping it on every
        # panel action caused a fresh ejabberdctl storm (each call spawns an
        # Erlang VM). Only volatile mutation-sensitive entries are evicted.
        for key in list(_ej_cache.keys()):
            cmd = key[0] if key else ""
            if cmd in ("registered_users", "registered_users_for_host", "list_banned", "muc_online_rooms",
                       "get_room_options", "get_room_affiliations", "connected_users_info", "status"):
                _ej_cache.pop(key, None)
    try:
        with _message_totals_lock:
            _message_totals_cache["value"] = None
            _message_totals_cache["checked_at"] = 0
    except Exception:
        pass

def parallel_map(fn, items, workers=8):
    if not items:
        return []
    if len(items) == 1 or workers <= 1:
        return [fn(x) for x in items]
    with ThreadPoolExecutor(max_workers=min(workers, len(items))) as ex:
        return list(ex.map(fn, items))


def run(cmd, timeout=8):
    try:
        p = subprocess.run(cmd, text=True, capture_output=True, timeout=timeout, check=False)
        return (p.stdout or "").strip(), (p.stderr or "").strip(), p.returncode
    except Exception as e:
        return "", str(e), 1

def _ej_run(args, timeout=8):
    return run(["docker", "exec", CONTAINER, "ejabberdctl"] + args, timeout=timeout)


def _ej_secret_run(args, secret, timeout=8):
    """Run ejabberdctl with secret passed via stdin (not host argv).

    The secret is appended as the last argument inside the container shell,
    because ejabberdctl account commands require password as positional arg.
    Host process argv does not include the secret.
    """
    cmd = [
        "docker", "exec", "-i", CONTAINER,
        "sh", "-c", 'IFS= read -r pw || true; exec ejabberdctl "$@" "$pw"', "--",
    ] + [str(a) for a in args]
    try:
        p = subprocess.run(
            cmd,
            input=str(secret or ""),
            text=True,
            capture_output=True,
            timeout=timeout,
            check=False,
        )
        return (p.stdout or "").strip(), (p.stderr or "").strip(), p.returncode
    except Exception as e:
        return "", str(e), 1


def ej_secret_result(args, secret, timeout=8):
    """Like ej_result but appends secret via stdin; never cache/log secret."""
    return _ej_secret_run(args, secret, timeout=timeout)


def ej_secret(args, secret, timeout=8):
    out, _err, code = _ej_secret_run(args, secret, timeout=timeout)
    return out if code == 0 else ""

def ej(args, timeout=8):
    key = tuple(str(a) for a in args)
    ttl = _EJ_READ_TTL.get(key[0] if key else "")
    if ttl:
        hit = _cache_get(_ej_cache, key)
        if hit is not None:
            out, err, code = hit
            return out if code == 0 else ""
    out, err, code = _ej_run(args, timeout=timeout)
    # Successful reads are cached for the full TTL. Failures (usually an
    # ejabberdctl timeout while the server is busy) are cached briefly: without
    # this, every 10s room refresh retried every failed call, spawning more
    # Erlang VMs and turning an overload into a permanent storm.
    if ttl:
        _cache_put(_ej_cache, key, ttl if code == 0 else min(ttl, _EJ_FAIL_TTL), (out, err, code))
    return out if code == 0 else ""

def ej_result(args, timeout=8):
    key = tuple(str(a) for a in args)
    ttl = _EJ_READ_TTL.get(key[0] if key else "")
    if ttl:
        hit = _cache_get(_ej_cache, key)
        if hit is not None:
            return hit
    res = _ej_run(args, timeout=timeout)
    out, err, code = res
    # Negative-cache failures for a short window (see ej() above).
    if ttl:
        _cache_put(_ej_cache, key, ttl if code == 0 else min(ttl, _EJ_FAIL_TTL), res)
    return res

_LOG_NOISE_RE = re.compile(
    r"^\s*(=ERROR REPORT|inet_config:|Error:|Commands to start|Commands to interact|"
    r"Optional parameters|Usage:|ejabberdctl\b)",
    re.IGNORECASE,
)


def _is_log_noise(line):
    """Filter stderr/help text that can leak into ejabberdctl output."""
    s = (line or "").strip()
    if not s:
        return True
    if _LOG_NOISE_RE.match(s):
        return True
    if "ERROR REPORT" in s.upper() or "inet_config:" in s.lower():
        return True
    # A JID localpart / room name can never contain whitespace; lines with
    # spaces are almost always stderr or help text mixed into stdout.
    if any(c.isspace() for c in s):
        return True
    # ejabberdctl can leak the atom `error` as a host when a command fails;
    # passing it to SQL produces Q51436382 and a pgsql crash.
    if "@" in s:
        host = s.rsplit("@", 1)[1]
        if host.lower() in ("error", "false", "undefined"):
            return True
    return False


def lines(s):
    return [x.strip() for x in (s or "").splitlines() if x.strip() and not x.startswith("Unhandled exception")]

def raw_lines(s):
    return [x for x in (s or "").splitlines() if x.strip() and not x.startswith("Unhandled exception")]

import re

BOTS_FILE = "/opt/botfather/bots.json"
BOT_NAME_RE = re.compile(r"^[a-z][a-z0-9_]{2,29}$")


def bots_load():
    try:
        with open(BOTS_FILE) as f:
            d = json.load(f)
            return d if isinstance(d, dict) else {}
    except Exception:
        return {}


def bots_save(bots):
    import fcntl
    tmp = BOTS_FILE + ".tmp-%d" % os.getpid()
    lock_path = BOTS_FILE + ".lock"
    with open(lock_path, "a") as lockf:
        fcntl.flock(lockf.fileno(), fcntl.LOCK_EX)
        try:
            with open(tmp, "w") as f:
                json.dump(bots, f, ensure_ascii=False, indent=1)
                f.flush()
                os.fsync(f.fileno())
            os.chmod(tmp, 0o600)
            os.replace(tmp, BOTS_FILE)
        finally:
            try:
                if os.path.exists(tmp):
                    os.unlink(tmp)
            except Exception:
                pass
            fcntl.flock(lockf.fileno(), fcntl.LOCK_UN)


def bots_snapshot():
    bots = bots_load()
    out = []
    for name in sorted(bots):
        r = bots[name] or {}
        out.append({
            "name": name,
            "jid": name + "@" + DOMAIN,
            "owner": r.get("owner"),
            "created": r.get("created"),
            "webhook_url": r.get("webhook_url"),
            "has_secret": bool(r.get("webhook_secret")),
            "has_token": bool(r.get("token") or r.get("token_sha256")),
            "public": r.get("public") is True,
            "moderation_status": str(r.get("moderation_status") or "approved"),
            "moderation_note": str(r.get("moderation_note") or ""),
        })
    return {"bots": out}


def int_or_none(value):
    try:
        return int(str(value).strip())
    except Exception:
        return None

def tab_field(parts, index, strip=True):
    if index >= len(parts): return ""
    value = parts[index] or ""
    return value.strip() if strip else value

def session_lines(raw):
    out = []
    for line in raw_lines(raw):
        parts = line.split("\t")
        while len(parts) < 10: parts.append("")
        full_jid = tab_field(parts, 0)
        bare = full_jid.partition("/")[0]
        user, at, parsed_host = bare.partition("@")
        host = parsed_host if at else DOMAIN
        resource = tab_field(parts, 8, strip=False) or full_jid.partition("/")[2]
        full_with_resource = full_jid if full_jid.partition("/")[2] else (full_jid + "/" + resource if resource else full_jid)
        status_text = tab_field(parts, 9, strip=False)
        out.append({
            "jid": bare,
            "fullJid": full_with_resource,
            "user": user,
            "host": host,
            "resource": resource,
            "connection": tab_field(parts, 1),
            "ip": tab_field(parts, 2),
            "port": int_or_none(tab_field(parts, 3)),
            "priority": int_or_none(tab_field(parts, 4)),
            "node": tab_field(parts, 5),
            "uptime": int_or_none(tab_field(parts, 6)),
            "show": tab_field(parts, 7),
            "status": status_text,
            "statustext": status_text,
        })
    return out

def connected_sessions():
    out, err, code = ej_result(["connected_users_info"])
    if code != 0:
        raise RuntimeError("ejabberdctl_connected_users_info_failed")
    return session_lines(out)

def valid_localpart(name):
    if not name or len(name) > 64: return False
    import re
    return bool(re.fullmatch(r"[a-zA-Z0-9._-]+", name))

def valid_host(value):
    if not isinstance(value, str): return False
    host = value.strip().lower()
    if not host or len(host) > 255 or host != value.lower(): return False
    if any(ch.isspace() or ord(ch) < 32 or ch in ("@", "/") for ch in host): return False
    if host == "localhost": return True
    try:
        import ipaddress
        ipaddress.ip_address(host); return True
    except Exception:
        pass
    if host.startswith("[") and host.endswith("]"):
        try:
            import ipaddress
            ipaddress.ip_address(host[1:-1]); return True
        except Exception:
            return False
    import re
    labels = host.split(".")
    return all(bool(re.fullmatch(r"[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?", label)) for label in labels)

def valid_resource(value):
    if not isinstance(value, str): return False
    if not value or len(value) > 1024 or value != value.strip(): return False
    if any(ord(ch) < 32 or ch in ("\x00", "\r", "\n") for ch in value): return False
    return True

def valid_reason(value):
    if not isinstance(value, str): return False
    if len(value) > 256 or any(ch in value for ch in ("\x00", "\r", "\n")): return False
    return True

def session_target(body):
    if not isinstance(body, dict): raise ValueError("bad_json")
    raw_jid = body.get("jid") or body.get("fullJid") or ""
    if not isinstance(raw_jid, str): raw_jid = ""
    raw_jid = raw_jid.strip()
    bare, _, jid_resource = raw_jid.partition("/")
    parsed_user, at, parsed_host = bare.partition("@")
    user_value = body.get("user") or body.get("localpart") or parsed_user
    if "host" in body:
        provided_host = body.get("host")
        if provided_host == "" or provided_host is None:
            if at and parsed_host: host_value = parsed_host
            else: raise ValueError("bad_host")
        else:
            host_value = provided_host
    else:
        host_value = parsed_host if at else DOMAIN
    if not isinstance(user_value, str) or not isinstance(host_value, str): raise ValueError("bad_user_host")
    user = user_value.strip().lower(); host = host_value.strip().lower()
    if not valid_localpart(user): raise ValueError("bad_user")
    if not valid_host(host): raise ValueError("bad_host")
    return user, host, jid_resource

def kick_user(user, host):
    out, err, code = ej_result(["kick_user", user, host])
    if code != 0: return None, False
    kicked_sessions = None
    import re
    match = re.search(r"Kicked sessions:\s*(\d+)", out or "")
    if match: kicked_sessions = int(match.group(1))
    return kicked_sessions, True

def kick_session(user, host, resource, reason):
    out, err, code = ej_result(["kick_session", user, host, resource, reason])
    return code == 0

def read_cpu():
    try:
        with open("/proc/stat") as f: first = f.readline().split()
        vals = [int(x) for x in first[1:]]
        idle = vals[3] + (vals[4] if len(vals) > 4 else 0)
        total = sum(vals)
        return total, idle
    except Exception:
        return 0, 0

_net_prev = None

def net_bytes():
    rx = tx = 0
    try:
        with open('/proc/net/dev') as f:
            for line in f.readlines()[2:]:
                if ':' not in line:
                    continue
                iface, rest = line.split(':', 1)
                iface = iface.strip()
                if iface == 'lo':
                    continue
                parts = rest.split()
                if len(parts) >= 16:
                    rx += int(parts[0])
                    tx += int(parts[8])
    except Exception:
        pass
    return rx, tx

def net_rate():
    global _net_prev
    now = time.time()
    rx, tx = net_bytes()
    if _net_prev is None:
        _net_prev = (now, rx, tx)
        return {"rxBytes": rx, "txBytes": tx, "rxBps": 0.0, "txBps": 0.0}
    pt, prx, ptx = _net_prev
    dt = max(0.001, now - pt)
    rx_bps = max(0.0, (rx - prx) / dt)
    tx_bps = max(0.0, (tx - ptx) / dt)
    _net_prev = (now, rx, tx)
    return {"rxBytes": rx, "txBytes": tx, "rxBps": round(rx_bps, 2), "txBps": round(tx_bps, 2)}

_cpu_smooth = [None, 0.0]  # [wall time of baseline, smoothed percent]
def cpu_percent():
    # Short deltas lie: one ejabberdctl VM boot inside a 3s sampling window
    # reads as ~99% CPU and fired false alerts (2026-12-14). Only blend a
    # new instant sample when the window is >= 15s, with EMA smoothing;
    # otherwise report the smoothed value and keep the baseline so the
    # next window dilutes the burst with idle time.
    global _prev_cpu
    total, idle = read_cpu()
    if total <= 0: return 0.0
    now = time.time()
    if _prev_cpu is None:
        _prev_cpu = (total, idle)
        _cpu_smooth[0] = now
        return 0.0
    if _cpu_smooth[0] is not None and now - _cpu_smooth[0] < 15:
        return round(_cpu_smooth[1], 1)
    pt, pi = _prev_cpu; _prev_cpu = (total, idle)
    _cpu_smooth[0] = now
    dt = total - pt; di = idle - pi
    if dt <= 0: return round(_cpu_smooth[1], 1)
    instant = max(0.0, min(100.0, (1.0 - di / dt) * 100.0))
    _cpu_smooth[1] = instant if _cpu_smooth[1] == 0.0 else 0.65 * _cpu_smooth[1] + 0.35 * instant
    return round(_cpu_smooth[1], 1)

def mem():
    info = {}
    try:
        with open("/proc/meminfo") as f:
            for line in f:
                k, rest = line.split(":", 1)
                info[k] = int(rest.strip().split()[0]) * 1024
    except Exception: pass
    total = info.get("MemTotal", 0); avail = info.get("MemAvailable", info.get("MemFree", 0))
    used = max(0, total - avail)
    return {"total": total, "used": used, "free": avail, "percent": round(used / total * 100, 1) if total else 0}

def disk():
    try: u = shutil.disk_usage("/")
    except Exception: return {"total":0,"used":0,"free":0,"percent":0}
    return {"total": u.total, "used": u.used, "free": u.free, "percent": round(u.used / u.total * 100, 1) if u.total else 0}

def uptime():
    try:
        with open("/proc/uptime") as f: sec = float(f.read().split()[0])
    except Exception: sec = 0
    return int(sec)

def loadavg():
    try: return list(os.getloadavg())
    except Exception: return [0,0,0]

def connected_users():
    users = lines(ej(["connected_users"]))
    return users

def registered_users():
    users = [u for u in lines(ej(["registered_users", DOMAIN])) if not _is_log_noise(u)]
    return [u if "@" in u else u + "@" + DOMAIN for u in users]


def user_rows():
    online = connected_users(); onlineBare = {x.split("/")[0].lower() for x in online};
    bannedOut = ej(["list_banned", DOMAIN])
    if not bannedOut:
        bannedOut = ej(["list_banned"])  # fallback for older ejabberd
    banned = set()
    for line in lines(bannedOut):
        v = line.strip().lower()
        if not v or v.startswith("command name") or v.startswith("arguments") or v.startswith("result"):
            continue
        # format: user@host or user@host/reason-like; take bare jid localpart
        bare = v.split("/")[0]
        local = bare.split("@")[0] if "@" in bare else bare
        if local:
            banned.add(local)
            banned.add(bare)
    # One call for every session instead of one ejabberdctl per user.
    sessions_by_bare = {}
    try:
        for s in connected_sessions():
            bare = (s.get("jid") or "").lower()
            if bare:
                sessions_by_bare[bare] = sessions_by_bare.get(bare, 0) + 1
    except Exception:
        sessions_by_bare = {}
    rows=[]
    for u in registered_users():
        bare = u.split("/")[0].lower(); user = bare.split("@")[0]; host = u.split("@",1)[1] if "@" in u else DOMAIN
        n_sessions = sessions_by_bare.get(bare, 0)
        rows.append({
            "jid": u.split("/")[0], "localpart": user, "host": host,
            "online": bare in onlineBare, "sessions": n_sessions,
            "resources": n_sessions, "banned": user.lower() in banned or u.lower() in banned,
            "registered": True, "role": "admin" if u.split("@")[0].lower()=="admin" else "user",
        })
    rows.sort(key=lambda r: (not r["online"], r["localpart"]))
    return rows


def users_snapshot(q="", status="all", sort="jid", direction="asc", page=1, limit=50):
    rows = cached("users", 10, user_rows)
    total_all = len(rows)
    counts = {
        "total": total_all,
        "online": sum(1 for r in rows if r.get("online")),
        "offline": sum(1 for r in rows if not r.get("online")),
        "banned": sum(1 for r in rows if r.get("banned")),
    }
    q = (q or "").strip().lower()
    if q:
        rows = [r for r in rows if q in (r.get("jid") or "").lower() or q in (r.get("localpart") or "").lower()]
    if status == "online":
        rows = [r for r in rows if r.get("online")]
    elif status == "offline":
        rows = [r for r in rows if not r.get("online")]
    elif status == "banned":
        rows = [r for r in rows if r.get("banned")]
    reverse = str(direction).lower() == "desc"
    sort_key = {
        "jid": lambda r: (r.get("localpart") or "").lower(),
        "online": lambda r: (1 if r.get("online") else 0, r.get("sessions") or 0),
        "sessions": lambda r: (r.get("sessions") or 0),
        "status": lambda r: (1 if r.get("banned") else 0, r.get("localpart") or ""),
    }.get(sort, lambda r: (r.get("localpart") or "").lower())
    rows = sorted(rows, key=sort_key, reverse=reverse)
    total = len(rows)
    page = max(1, int(page or 1))
    limit = max(1, min(500, int(limit or 50)))
    pages = max(1, (total + limit - 1) // limit)
    page = min(page, pages)
    start = (page - 1) * limit
    items = rows[start:start + limit]
    return {"items": items, "total": total, "page": page, "pages": pages, "limit": limit,
            "counts": counts, "q": q, "status": status, "sort": sort, "dir": "desc" if reverse else "asc"}


def user_card(localpart):
    if not valid_localpart(localpart):
        raise ValueError("bad_localpart")
    user = localpart.strip().lower()
    host = DOMAIN
    bare = (user + "@" + host).lower()
    rows = cached("users", 10, user_rows)
    base = next((r for r in rows if (r.get("jid") or "").lower() == bare), None)
    if not base:
        base = {"jid": bare, "localpart": user, "host": host, "online": False, "sessions": 0,
                "resources": 0, "banned": False, "registered": False, "role": "user"}
    try:
        sessions = [s for s in connected_sessions() if (s.get("jid") or "").lower() == bare]
    except Exception:
        sessions = []
    mam = ejabberd_int(["get_mam_count", user, host])
    offline = ejabberd_int(["get_offline_count", user, host])
    last = {"status": "unknown", "last": None, "text": None}
    out, err, code = ej_result(["get_last", user, host], timeout=8)
    if code == 0:
        txt = (out or "").strip()
        last["text"] = txt[:300]
        if not txt or txt.lower().startswith("never") or txt == "0":
            last["status"] = "never"
            last["last"] = None
        else:
            last["status"] = "ok"
            last["last"] = txt
    else:
        last = {"status": "unavailable", "last": None, "text": (err or out or "")[:200]}
    # rooms where user has an affiliation (best effort, bounded by room count)
    rooms_in = []
    try:
        for room in rooms_cached():
            rname = room.get("name") or (room.get("jid") or "").split("@")[0]
            if not rname:
                continue
            aff_out = ej(["get_room_affiliations", rname, MUC_SERVICE])
            for line in lines(aff_out):
                parts = line.split()
                if parts and parts[0].lower() == bare:
                    rooms_in.append({"name": rname, "jid": room.get("jid") or (rname + "@" + MUC_SERVICE), "affiliation": parts[1] if len(parts) > 1 else ""})
                    break
    except Exception:
        rooms_in = []
    # vCard fields (one batched docker exec; missing fields come back as
    # error_no_value_found_in_vcard and are dropped)
    vcard = {}
    try:
        import shlex as _shlex
        fields = ["FN", "NICKNAME", "BDAY", "TITLE", "ROLE", "URL", "EMAIL", "ORG", "DESC"]
        loop = "; ".join(
            "v=$(ejabberdctl get_vcard %s %s %s 2>/dev/null | head -1); "
            "printf '%%s\\t%%s\\n' %s \"$v\"" % (_shlex.quote(user), _shlex.quote(host), f, _shlex.quote(f))
            for f in fields)
        vout, _verr, _vcode = run(["docker", "exec", CONTAINER, "sh", "-c", loop], timeout=30)
        for ln in (vout or "").splitlines():
            if "\t" not in ln:
                continue
            k, v = ln.split("\t", 1)
            k, v = k.strip(), v.strip()
            if k and v and not v.startswith("error_"):
                vcard[k] = v[:300]
    except Exception:
        vcard = {}
    # roster (contacts of this user)
    roster = []
    try:
        for ln in lines(ej(["get_roster", user, host], timeout=15)):
            parts = ln.split("\t")
            if not parts or not parts[0].strip():
                continue
            roster.append({
                "jid": parts[0].strip(),
                "nick": (parts[1].strip() if len(parts) > 1 else ""),
                "subscription": (parts[2].strip() if len(parts) > 2 else ""),
                "groups": (parts[4].strip() if len(parts) > 4 else ""),
            })
            if len(roster) >= 200:
                break
    except Exception:
        roster = []
    return {
        "user": {**base, "jid": bare},
        "sessions": sessions,
        "mamCount": mam,
        "offlineCount": offline,
        "lastActivity": last,
        "rooms": rooms_in,
        "vcard": vcard,
        "roster": roster,
        "rosterCount": len(roster),
    }


def bans_snapshot():
    out = ej(["list_banned", DOMAIN])
    if not out:
        out = ej(["list_banned"])  # fallback
    items = []
    for line in lines(out):
        v = line.strip()
        if not v or v.lower().startswith("command name") or v.lower().startswith("arguments") or v.lower().startswith("result"):
            continue
        bare = v.split()[0].strip().lower()
        if "@" not in bare:
            # skip help/noise
            if not valid_localpart(bare):
                continue
            bare = bare + "@" + DOMAIN
        user, host = bare.split("@", 1)
        detail = {"jid": bare, "localpart": user, "host": host, "reason": "", "banDate": None, "lastDate": None, "lastReason": ""}
        dout = ej(["get_ban_details", user, host])
        for dline in lines(dout):
            if "\t" in dline:
                k, val = dline.split("\t", 1)
            else:
                parts = dline.split(None, 1)
                if len(parts) < 2:
                    continue
                k, val = parts[0], parts[1]
            k = k.strip().lower(); val = val.strip()
            if k == "reason": detail["reason"] = val
            elif k in ("bandate", "ban_date"): detail["banDate"] = val
            elif k in ("lastdate", "last_date"): detail["lastDate"] = val
            elif k in ("lastreason", "last_reason"): detail["lastReason"] = val
        items.append(detail)
    items.sort(key=lambda r: (r.get("banDate") or "", r.get("jid") or ""), reverse=True)
    return {"items": items, "total": len(items)}


def ensure_backup_dir():
    os.makedirs(BACKUP_DIR, mode=0o700, exist_ok=True)
    return BACKUP_DIR

def list_backups():
    ensure_backup_dir()
    items = []
    for name in sorted(os.listdir(BACKUP_DIR), reverse=True):
        p = os.path.join(BACKUP_DIR, name)
        if not os.path.isfile(p): continue
        st = os.stat(p)
        items.append({"name": name, "size": st.st_size, "mtime": int(st.st_mtime * 1000)})
    return {"items": items[:200], "total": len(items)}

def safe_backup_name(name):
    name = os.path.basename((name or "").strip())
    if not name or "/" in name or "\\" in name or name in (".",".."):
        return None
    import re
    if not re.fullmatch(r"[A-Za-z0-9._-]+", name):
        return None
    return name

def write_json_backup(prefix, payload):
    ensure_backup_dir()
    name = "%s-%s.json" % (prefix, time.strftime("%Y%m%d-%H%M%S"))
    path = os.path.join(BACKUP_DIR, name)
    with open(path, "w", encoding="utf-8") as f:
        json.dump(payload, f, ensure_ascii=False, indent=2)
    os.chmod(path, 0o600)
    return name

def restore_ejabberd_backup(name):
    """Restore a panel-created ejabberd-*.backup (same mechanism as backup:
    ejabberdctl restore inside the container). Returns error string or None."""
    if not name or not name.endswith(".backup") or not name.startswith("ejabberd-"):
        return "bad_backup_name"
    host_path = os.path.join(BACKUP_DIR, name)
    if not os.path.isfile(host_path):
        return "backup_not_found"
    container_tmp = "/tmp/" + name
    cp_out, cp_err, cp_code = run(["docker", "cp", host_path, CONTAINER + ":" + container_tmp], timeout=60)
    if cp_code != 0:
        return (cp_err or cp_out or "copy_failed")[:300]
    try:
        out, err, code = ej_result(["restore", container_tmp], timeout=300)
    finally:
        run(["docker", "exec", CONTAINER, "rm", "-f", container_tmp], timeout=10)
    if code != 0:
        return (err or out or "restore_failed")[:300]
    return None

def connected_count():
    s = ej(["connected_users_number"]); 
    try: return int(lines(s)[-1])
    except Exception: return len(connected_users())

def parse_opts(raw):
    opts={}
    for line in lines(raw):
        parts=line.split("\t")
        if len(parts)>=2: opts[parts[0].strip()] = parts[1].strip()
    return opts


def rooms_cached():
    """Cached room list. Each refresh spawns ejabberdctl VMs for every room,
    so keep this coarse (ROOMS_CACHE_TTL) instead of refreshing every 10s."""
    return cached("rooms", ROOMS_CACHE_TTL, rooms)


def rooms():
    raw = ej(["muc_online_rooms", MUC_SERVICE])
    def one_room(r):
        r = r.strip()
        if _is_log_noise(r) or "@" not in r:
            return None
        jid = r.split("\t")[0].strip(); name=jid.split("@")[0]
        if not name or _is_log_noise(name):
            return None
        occupants = None
        # count only if server command succeeds
        cnt = ej(["get_room_occupants_number", name, MUC_SERVICE])
        try: occupants = int(lines(cnt)[-1])
        except Exception: occupants = None
        # Subscribers are room affiliations (owner/admin/member), not only
        # occupants who are online right now. The public catalog needs the
        # total, so ej() caches this per room for 60s.
        subscribers = 0
        for line in lines(ej(["get_room_affiliations", name, MUC_SERVICE])):
            parts = line.split("\t")
            if not parts or "@" not in parts[0]:
                continue
            aff = parts[1].strip().lower() if len(parts) > 1 else ""
            if aff in ("", "none", "remove"):
                continue
            subscribers += 1
        opts=parse_opts(ej(["get_room_options", name, MUC_SERVICE]))
        return {"jid": jid, "name": name, "title": opts.get("title") or name,
                "description": opts.get("description") or "", "occupants": occupants,
                "subscribers": subscribers,
                "public": opts.get("public")=="true", "membersOnly": opts.get("members_only")=="true",
                "persistent": opts.get("persistent")=="true",
                "moderated": opts.get("moderated")=="true", "mam": opts.get("mam")=="true"}
    return [r for r in parallel_map(one_room, lines(raw)) if r is not None]


def room_detail(name):
    if not safe_name(name):
        raise ValueError("bad_room_name")
    jid = name + "@" + MUC_SERVICE
    opts = parse_opts(ej(["get_room_options", name, MUC_SERVICE]))
    # occupants: lines like "jid\tnick\trole" (format may vary)
    occ = []
    for line in lines(ej(["get_room_occupants", name, MUC_SERVICE])):
        parts = line.split("\t")
        if not parts or not parts[0].strip():
            continue
        occ.append({
            "jid": parts[0].strip(),
            "nick": (parts[1].strip() if len(parts) > 1 else ""),
            "role": (parts[2].strip() if len(parts) > 2 else ""),
        })
    affs = []
    for line in lines(ej(["get_room_affiliations", name, MUC_SERVICE])):
        parts = line.split()
        if not parts:
            continue
        affs.append({"jid": parts[0].strip(), "affiliation": (parts[1].strip() if len(parts) > 1 else "")})
    return {
        "jid": jid, "name": name,
        "title": opts.get("title") or name,
        "description": opts.get("description") or "",
        "options": {
            "title": opts.get("title") or "",
            "description": opts.get("description") or "",
            "public": opts.get("public") == "true",
            "members_only": opts.get("members_only") == "true",
            "moderated": opts.get("moderated") == "true",
            "persistent": opts.get("persistent") == "true",
            "mam": opts.get("mam") == "true",
            "max_users": opts.get("max_users") or "",
        },
        "occupants": occ,
        "occupantsCount": len(occ),
        "affiliations": affs,
    }

def safe_name(name):
    if not name or len(name)>64: return False
    import re
    return bool(re.fullmatch(r"[a-zA-Z0-9._-]+", name))

# The built-in statistics commands do not expose archive/offline totals, so
# the dashboard totals still need per-account counts. Recomputing them on
# every snapshot is O(users) docker-exec calls; keep the pair cached for two
# minutes and recompute both counters in one parallel pass. The dedicated
# messages page still computes exact per-account rows on demand.
MESSAGE_TOTALS_TTL = max(0, int(os.environ.get("ADMIN_MESSAGE_TOTALS_TTL", "1800")))
_message_totals_lock = threading.Lock()
_message_totals_cache = {"value": None, "checked_at": 0}

def _message_totals(force=False):
    now = time.time()
    if not force and MESSAGE_TOTALS_TTL > 0:
        with _message_totals_lock:
            if _message_totals_cache["value"] is not None and now - _message_totals_cache["checked_at"] < MESSAGE_TOTALS_TTL:
                return _message_totals_cache["value"]
    def one(u):
        user, host = u.split("@",1) if "@" in u else (u, DOMAIN)
        vals = []
        for command in ("get_mam_count", "get_offline_count"):
            try:
                vals.append(int(lines(ej([command, user, host]))[-1]))
            except Exception:
                vals.append(0)
        return tuple(vals)
    pairs = parallel_map(one, registered_users(), workers=2)
    total = (sum(x[0] for x in pairs), sum(x[1] for x in pairs))
    if MESSAGE_TOTALS_TTL > 0:
        with _message_totals_lock:
            _message_totals_cache["value"] = total
            _message_totals_cache["checked_at"] = now
    return total

def mam_count(force=False):
    return _message_totals(force=force)[0]

def offline_count(force=False):
    return _message_totals(force=force)[1]

def ejabberd_int(args):
    out = ej(args)
    try: return int(lines(out)[-1])
    except Exception: return 0

def message_rows():
    online = connected_users(); online_bare = {x.split("/")[0].lower() for x in online}
    def one(u):
        bare = u.split("/")[0]; user, host = bare.split("@",1) if "@" in bare else (bare,DOMAIN)
        mam = ejabberd_int(["get_mam_count", user, host]); offline = ejabberd_int(["get_offline_count", user, host])
        return {"jid": bare, "user": user, "host": host, "online": bare.lower() in online_bare,
                "mamCount": mam, "offline": offline, "total": mam + offline}
    rows = parallel_map(one, registered_users())
    rows.sort(key=lambda r: r["total"], reverse=True)
    return rows

def messages_snapshot():
    rows = message_rows(); mam_total = sum(r["mamCount"] for r in rows); offline_total = sum(r["offline"] for r in rows)
    room_list = rooms(); room_mam = [r for r in room_list if r.get("mam")]
    return {
        "mamCount": mam_total, "mamTotal": mam_total,
        "offline": offline_total, "offlineTotal": offline_total,
        "total": mam_total + offline_total, "messages": mam_total + offline_total,
        "users": len(rows), "accounts": rows, "userRows": rows,
        "mamRooms": len(room_mam), "mamRoomsList": room_mam,
        "contentsExposed": False,
    }

def registered_users_for_host(host):
    users = [x for x in lines(ej(["registered_users", host])) if not _is_log_noise(x)]
    return [x if "@" in x else x + "@" + host for x in users]

def vhost_rows():
    def one(vhost):
        registered = registered_users_for_host(vhost); connected = lines(ej(["connected_users_vhost", vhost]))
        online_bare = {x.split("/")[0].lower() for x in connected}
        return {"vhost": vhost, "host": vhost, "registered": len(registered), "registeredUsers": len(registered),
                "online": len(online_bare), "onlineSessions": len(connected), "connected": len(connected),
                "jid": vhost}
    return parallel_map(one, lines(ej(["registered_vhosts"])))

def modules_snapshot():
    installed = lines(ej(["modules_installed"])); available = lines(ej(["modules_available"]))
    return {"installed": installed, "available": available, "installedCount": len(installed), "availableCount": len(available)}

def ejabberd_certificates():
    """TLS certificates used by ejabberd (mod_acme is not enabled on this
    deployment, so inspect the PEM files from the container config dir)."""
    import datetime as _dt
    script = (
        "for f in /opt/ejabberd/conf/server.pem /opt/ejabberd/conf/cacert.pem; do "
        "[ -f \"$f\" ] || continue; echo \"==FILE== $f\"; "
        "openssl x509 -in \"$f\" -noout -subject -issuer -dates 2>/dev/null; "
        "openssl x509 -in \"$f\" -noout -ext subjectAltName 2>/dev/null; done"
    )
    out, err, code = run(["docker", "exec", CONTAINER, "sh", "-c", script], timeout=25)
    items = []
    cur = None
    for raw in (out or "").splitlines():
        line = raw.strip()
        if line.startswith("==FILE=="):
            if cur:
                items.append(cur)
            cur = {"file": line.split(" ", 1)[1].strip() if " " in line else line,
                   "subject": "", "issuer": "", "notBefore": "", "notAfter": "",
                   "sans": [], "daysLeft": None}
            continue
        if cur is None:
            continue
        if line.startswith("subject="):
            cur["subject"] = line[len("subject="):].strip()
        elif line.startswith("issuer="):
            cur["issuer"] = line[len("issuer="):].strip()
        elif line.startswith("notBefore="):
            cur["notBefore"] = line[len("notBefore="):].strip()
        elif line.startswith("notAfter="):
            cur["notAfter"] = line[len("notAfter="):].strip()
            try:
                norm = " ".join(cur["notAfter"].split())
                exp = _dt.datetime.strptime(norm, "%b %d %H:%M:%S %Y %Z").replace(tzinfo=_dt.timezone.utc)
                cur["daysLeft"] = int((exp - _dt.datetime.now(_dt.timezone.utc)).total_seconds() // 86400)
            except Exception:
                cur["daysLeft"] = None
        elif "DNS:" in line or "IP Address:" in line:
            for part in line.split(","):
                part = part.strip()
                if part.startswith("DNS:"):
                    cur["sans"].append(part[4:].strip())
                elif part.startswith("IP Address:"):
                    cur["sans"].append(part[len("IP Address:"):].strip())
    if cur:
        items.append(cur)
    return {"items": items, "count": len(items), "error": (err or "")[:200] if code != 0 else None}

ALLOWED_LOG_FILES = {"ejabberd.log", "error.log", "crash.log", "erlang.log"}

def logs_snapshot(lines_count=200, q="", level_filter="", file_name="ejabberd.log"):
    level = (ej(["get_loglevel"]) or "").strip()
    file_name = os.path.basename((file_name or "ejabberd.log").strip()) or "ejabberd.log"
    if file_name not in ALLOWED_LOG_FILES:
        file_name = "ejabberd.log"
    lines_count = max(20, min(1000, int(lines_count or 200)))
    out, err, code = run(["docker", "exec", CONTAINER, "tail", "-n", str(lines_count), "/home/ejabberd/logs/" + file_name], timeout=8)
    raw = (out or "")
    if code != 0 and not raw:
        raw = (err or "").strip()
    rows = []
    ql = (q or "").strip().lower()
    ll = (level_filter or "").strip().lower()
    for line in raw.splitlines():
        if ql and ql not in line.lower():
            continue
        if ll:
            # crude level match: [info], [warning], [error], [critical], [debug], [notice]
            tag = line.lower()
            if ("[" + ll + "]") not in tag and (" " + ll + " ") not in tag and not tag.startswith(ll):
                # also accept common erlang logger format like "warning:"
                if (ll + ":") not in tag:
                    continue
        rows.append(line[:4000])
    return {
        "loglevel": level, "level": level,
        "file": file_name,
        "files": sorted(ALLOWED_LOG_FILES),
        "lines": rows[-lines_count:],
        "count": len(rows[-lines_count:]),
        "contentsExposed": True,
    }

def settings_snapshot():
    vhosts = lines(ej(["registered_vhosts"])); online = connected_users(); registered = registered_users(); modules = modules_snapshot()
    return {
        "domain": DOMAIN, "mucService": MUC_SERVICE, "muc": MUC_SERVICE,
        "loglevel": (ej(["get_loglevel"]) or "").strip(),
        "vhosts": vhosts, "vhostCount": len(vhosts),
        "registeredUsers": len(registered), "onlineSessions": len(online),
        "modulesInstalled": modules["installedCount"], "modulesAvailable": modules["availableCount"],
        "mamCount": mam_count(), "offline": offline_count(),
        "secretsExposed": False, "configExposed": False,
    }

def sensitive_config_key(key):
    k = str(key).lower()
    sensitive = ("password","passwd","secret","token","credential","cert","private_key","keyfile","certfile","hash","oauth","jwt","pki","sql","ldap")
    return any(part in k for part in sensitive)

def sanitize_config(value, key=""):
    if sensitive_config_key(key): return None
    if isinstance(value, dict):
        out={}
        for k,v in value.items():
            if sensitive_config_key(k): continue
            cleaned=sanitize_config(v,k)
            if cleaned is not None or v is None: out[k]=cleaned
        return out
    if isinstance(value, list): return [sanitize_config(x,key) for x in value]
    return value

def _ejabberd_config_dump():
    import tempfile
    tmp_host_fd, tmp_host = tempfile.mkstemp(prefix="hg-admin-cfg-", suffix=".yml"); os.close(tmp_host_fd)
    try: os.unlink(tmp_host)
    except FileNotFoundError: pass
    tmp_container = "/tmp/hg-admin-cfg-" + os.urandom(8).hex() + ".yml"
    try:
        out, err, code = ej_result(["dump_config", tmp_container], timeout=30)
        if code != 0: raise RuntimeError("ejabberdctl_dump_config_failed")
        out, err, code = run(["docker","cp",CONTAINER + ":" + tmp_container, tmp_host], timeout=20)
        if code != 0: raise RuntimeError("docker_cp_dump_config_failed")
        try:
            import yaml
        except ImportError:
            raise RuntimeError("yaml_not_available")
        with open(tmp_host, encoding="utf-8") as f: return yaml.safe_load(f.read()) or {}
    finally:
        run(["docker","exec",CONTAINER,"rm","-f",tmp_container], timeout=5)
        try: os.unlink(tmp_host)
        except FileNotFoundError: pass

def acl_snapshot():
    config = _ejabberd_config_dump()
    return {
        "acl": sanitize_config(config.get("acl", []), "acl"),
        "access_rules": sanitize_config(config.get("access_rules", {}), "access_rules"),
        "api_permissions": sanitize_config(config.get("api_permissions", []), "api_permissions"),
        "contentsExposed": False, "editable": False,
    }

def builtin_modules_snapshot():
    """Built-in ejabberd modules from the config `modules:` section
    (names only — option values may contain secrets and are not exposed)."""
    config = _ejabberd_config_dump()
    mods = config.get("modules") or {}
    enabled, disabled = [], []
    if isinstance(mods, dict):
        for name in sorted(mods.keys()):
            (disabled if mods.get(name) is False else enabled).append(str(name))
    return {"enabled": enabled, "disabled": disabled,
            "enabledCount": len(enabled), "disabledCount": len(disabled)}

def backup_metrics():
    try:
        items = list_backups()
        if isinstance(items, dict):
            items = items.get("items", [])
    except Exception:
        items = []
    total_size = sum(int(x.get("size") or 0) for x in items)
    last = items[0] if items else None
    last_age = None
    if last and last.get("mtime"):
        try:
            mt = last["mtime"]
            if isinstance(mt, (int, float)):
                last_age = int(time.time() - (mt / 1000.0))
            else:
                last_age = int(time.time() - time.mktime(time.strptime(str(mt), "%Y-%m-%dT%H:%M:%SZ")))
        except Exception:
            last_age = None
    # disk for backup dir
    path = BACKUP_DIR
    bdisk = {"total":0,"used":0,"free":0,"percent":0}
    try:
        u = shutil.disk_usage(path if os.path.exists(path) else "/")
        bdisk = {"total": u.total, "used": u.used, "free": u.free, "percent": round(u.used / u.total * 100, 1) if u.total else 0}
    except Exception:
        pass
    return {"count": len(items), "totalSize": total_size, "last": last, "lastAgeSec": last_age, "path": path, "disk": bdisk}

def snapshot():
    online = connected_users(); registered = registered_users(); muc = rooms()
    cpu = cpu_percent(); m = mem(); d = disk(); l = loadavg(); up = uptime()
    net = net_rate()
    bkp = backup_metrics()
    metrics = {
        "cpu": cpu, "memoryPercent": m["percent"], "diskPercent": d["percent"],
        "load1": round(l[0],2), "load5": round(l[1],2), "load15": round(l[2],2),
        "uptimeSeconds": up, "users": len(registered), "online": len(online),
        "muc": len(muc), "mamCount": mam_count(), "offline": offline_count(),
        "rxBps": net.get("rxBps", 0.0), "txBps": net.get("txBps", 0.0),
    }
    sample = {"time": int(time.time() * 1000), **metrics}
    with _lock: _history.append(sample)
    try:
        from hg_panel.metrics import record_metrics
        record_metrics(sample)
    except Exception:
        pass
    try:
        from hg_panel.alerts import watch_snapshot_events
        watch_snapshot_events(registered, muc)
    except Exception:
        pass
    try:
        from hg_panel.reports import watch_reports_events
        watch_reports_events()
    except Exception:
        pass
    online_bare = {x.split("/")[0].lower() for x in online}
    return {
        "generatedAt": sample["time"],
        "server": {"domain": DOMAIN, "muc": MUC_SERVICE, "online": len(online) > 0},
        "cards": {"users": len(registered), "online": len(online), "muc": len(muc), "messages": sample["mamCount"] + sample["offline"]},
        "system": {"cpu": {"percent": cpu, "load": l}, "memory": m, "disk": d, "uptimeSeconds": up, "net": net},
        "xmpp": {"mamCount": sample["mamCount"], "offline": sample["offline"], "mucOccupants": sum(x.get("occupants") or 0 for x in muc)},
        "backups": bkp,
        "channels": muc,
        "users": [{"jid": u, "online": u.split("/")[0].lower() in online_bare} for u in registered],
        "onlineSessions": online,
    }

__all__ = ['ALLOWED_LOG_FILES', 'BOTS_FILE', 'BOT_NAME_RE', 'CONTAINER', 'DOMAIN', 'HOST', 'MAX_JSON_BODY', 'MESSAGE_TOTALS_TTL', 'MUC_SERVICE', 'PORT', '_EJ_READ_TTL', '_cache', '_cache_generation', '_cache_get', '_cache_lock', '_cache_put', '_cpu_smooth', '_ej_cache', '_ej_run', '_ejabberd_config_dump', '_history', '_inflight', '_lock', '_message_totals', '_message_totals_cache', '_message_totals_lock', '_net_prev', '_prev_cpu', '_refresh_in_background', 'acl_snapshot', 'backup_metrics', 'bans_snapshot', 'bots_load', 'bots_save', 'bots_snapshot', 'builtin_modules_snapshot', 'cached', 'connected_count', 'connected_sessions', 'connected_users', 'cpu_percent', 'disk', 'ej', 'ej_result', 'ej_secret', 'ej_secret_result', 'ejabberd_certificates', 'ejabberd_int', 'ensure_backup_dir', 'int_or_none', 'invalidate_caches', 'kick_session', 'kick_user', 'lines', 'list_backups', 'loadavg', 'logs_snapshot', 'mam_count', 'mem', 'message_rows', 'messages_snapshot', 'modules_snapshot', 'net_bytes', 'net_rate', 'offline_count', 'parallel_map', 'parse_opts', 'raw_lines', 'read_cpu', 'registered_users', 'registered_users_for_host', 'restore_ejabberd_backup', 'room_detail', 'rooms', 'rooms_cached', 'run', 'safe_backup_name', 'safe_name', 'sanitize_config', 'sensitive_config_key', 'session_lines', 'session_target', 'settings_snapshot', 'snapshot', 'tab_field', 'uptime', 'user_card', 'user_rows', 'users_snapshot', 'valid_host', 'valid_localpart', 'valid_reason', 'valid_resource', 'vhost_rows', 'write_json_backup']
