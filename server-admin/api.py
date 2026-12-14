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
    "muc_online_rooms": 60,
    "get_room_occupants_number": 60,
    "get_room_options": 300,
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
        _ej_cache.clear()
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

def ej(args, timeout=8):
    key = tuple(str(a) for a in args)
    ttl = _EJ_READ_TTL.get(key[0] if key else "")
    if ttl:
        hit = _cache_get(_ej_cache, key)
        if hit is not None:
            out, err, code = hit
            return out if code == 0 else ""
    out, err, code = _ej_run(args, timeout=timeout)
    if ttl:
        _cache_put(_ej_cache, key, ttl, (out, err, code))
    return out if code == 0 else ""

def ej_result(args, timeout=8):
    key = tuple(str(a) for a in args)
    ttl = _EJ_READ_TTL.get(key[0] if key else "")
    if ttl:
        hit = _cache_get(_ej_cache, key)
        if hit is not None:
            return hit
    res = _ej_run(args, timeout=timeout)
    if ttl:
        _cache_put(_ej_cache, key, ttl, res)
    return res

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
    tmp = BOTS_FILE + ".tmp"
    with open(tmp, "w") as f:
        json.dump(bots, f, ensure_ascii=False, indent=1)
    os.chmod(tmp, 0o600)
    os.replace(tmp, BOTS_FILE)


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
    users = lines(ej(["registered_users", DOMAIN]))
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
        for room in cached("rooms", 10, rooms):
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

def create_ejabberd_backup():
    ensure_backup_dir()
    ts = time.strftime("%Y%m%d-%H%M%S")
    name = "ejabberd-%s.backup" % ts
    host_path = os.path.join(BACKUP_DIR, name)
    # copy into container, run backup, copy back
    container_tmp = "/tmp/" + name
    out, err, code = ej_result(["backup", container_tmp], timeout=120)
    if code != 0:
        return None, (err or out or "backup_failed")
    cp_out, cp_err, cp_code = run(["docker", "cp", CONTAINER + ":" + container_tmp, host_path], timeout=60)
    run(["docker", "exec", CONTAINER, "rm", "-f", container_tmp], timeout=10)
    if cp_code != 0:
        return None, (cp_err or cp_out or "copy_failed")
    try: os.chmod(host_path, 0o600)
    except OSError: pass
    try:
        pruned = prune_ejabberd_backups()
        if pruned:
            print(json.dumps({"time": int(time.time() * 1000), "backup_pruned": pruned}, ensure_ascii=False), flush=True)
    except Exception:
        pass
    return name, None

def prune_ejabberd_backups():
    """Retention for panel-made ejabberd-*.backup files only (JSON exports and
    room backups are never touched): keep the newest ADMIN_BACKUP_KEEP files
    and drop copies older than ADMIN_BACKUP_MAX_AGE_DAYS (always keep >=1)."""
    try:
        keep = max(1, int(os.environ.get("ADMIN_BACKUP_KEEP", "14")))
    except Exception:
        keep = 14
    try:
        max_age_days = max(1, int(os.environ.get("ADMIN_BACKUP_MAX_AGE_DAYS", "30")))
    except Exception:
        max_age_days = 30
    ensure_backup_dir()
    now = time.time()
    files = []
    for name in os.listdir(BACKUP_DIR):
        if not (name.startswith("ejabberd-") and name.endswith(".backup")):
            continue
        p = os.path.join(BACKUP_DIR, name)
        try:
            files.append((os.stat(p).st_mtime, p))
        except OSError:
            continue
    files.sort(reverse=True)
    pruned = 0
    for idx, (mtime, p) in enumerate(files):
        too_many = idx >= keep
        too_old = idx > 0 and (now - mtime) > max_age_days * 86400
        if too_many or too_old:
            try:
                os.unlink(p); pruned += 1
            except OSError:
                pass
    return pruned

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


def rooms():
    raw = ej(["muc_online_rooms", MUC_SERVICE])
    def one_room(r):
        jid = r.split("\t")[0].strip(); name=jid.split("@")[0]
        occupants = None
        # count only if server command succeeds
        cnt = ej(["get_room_occupants_number", name, MUC_SERVICE])
        try: occupants = int(lines(cnt)[-1])
        except Exception: occupants = None
        opts=parse_opts(ej(["get_room_options", name, MUC_SERVICE]))
        return {"jid": jid, "name": name, "title": opts.get("title") or name,
                "description": opts.get("description") or "", "occupants": occupants,
                "public": opts.get("public")=="true", "membersOnly": opts.get("members_only")=="true",
                "persistent": opts.get("persistent")=="true",
                "moderated": opts.get("moderated")=="true", "mam": opts.get("mam")=="true"}
    return parallel_map(one_room, lines(raw))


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
MESSAGE_TOTALS_TTL = max(0, int(os.environ.get("ADMIN_MESSAGE_TOTALS_TTL", "120")))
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
    pairs = parallel_map(one, registered_users())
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
    users = lines(ej(["registered_users", host]))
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
    record_metrics(sample)
    try:
        watch_snapshot_events(registered, muc)
    except Exception:
        pass
    try:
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

# ---------------- Health / status checks ----------------
PUBLIC_DOMAIN = os.environ.get("ADMIN_PUBLIC_DOMAIN", "panel.hydrachat.online")
TLS_CERT = os.environ.get("ADMIN_TLS_CERT", "")
DB_HOST = os.environ.get("ADMIN_DB_HOST", "127.0.0.1")
DB_PORT = os.environ.get("ADMIN_DB_PORT", "5432")

_tls_cache = {"checked": 0}


def _read_cert_expiry(path):
    if not path or not os.path.isfile(path) or not shutil.which("openssl"):
        return None
    out, err, code = run(["openssl", "x509", "-in", path, "-noout", "-enddate"], timeout=5)
    if code != 0:
        return None
    import re as _re
    from email.utils import parsedate_to_datetime
    m = _re.search(r"notAfter=(.+)", out or "")
    if not m:
        return None
    try:
        return parsedate_to_datetime(m.group(1).strip()).timestamp()
    except Exception:
        return None


def tls_health():
    now = time.time()
    if now - _tls_cache.get("checked", 0) < 300:
        return dict(_tls_cache)
    path = TLS_CERT
    if not path:
        import glob
        pattern = "/var/lib/docker/volumes/hg_caddy_data/_data/caddy/certificates/*/" + PUBLIC_DOMAIN + "/*.crt"
        matches = glob.glob(pattern)
        path = max(matches, key=os.path.getmtime) if matches else ""
    info = {"ok": None, "path": path, "daysLeft": None, "expires": None, "domain": PUBLIC_DOMAIN}
    expires = _read_cert_expiry(path)
    if expires:
        days = (expires - now) / 86400.0
        info.update({"ok": days > 0, "daysLeft": int(days), "expires": int(expires)})
    info["checked"] = now
    _tls_cache.update(info)
    return info


def db_health():
    if not shutil.which("pg_isready"):
        return {"ok": None, "detail": "pg_isready not found"}
    t0 = time.time()
    out, err, code = run(["pg_isready", "-h", DB_HOST, "-p", str(DB_PORT)], timeout=3)
    return {
        "ok": code == 0,
        "latencyMs": int((time.time() - t0) * 1000),
        "detail": (out or err or "")[:200],
    }


def status_snapshot():
    problems = []
    components = {"api": {"ok": True}}

    # ejabberd node
    try:
        out, err, code = ej_result(["status"])
        ej_ok = code == 0 and "started" in (out or "").lower()
        import re as _re
        m = _re.search(r"ejabberd (\S+) is running", out or "")
        components["ejabberd"] = {
            "ok": ej_ok,
            "version": m.group(1) if m else None,
            "detail": ((out or err or "").splitlines() or [""])[0][:200],
        }
    except Exception as e:
        ej_ok = False
        components["ejabberd"] = {"ok": False, "error": str(e)}
    if not ej_ok:
        problems.append({"code": "ejabberd", "title": "Сервер Hydra недоступен", "severity": "critical"})

    # PostgreSQL
    try:
        db = db_health()
    except Exception as e:
        db = {"ok": False, "error": str(e)}
    components["db"] = db
    if db.get("ok") is False:
        problems.append({"code": "db", "title": "База данных недоступна", "severity": "critical"})

    # MUC service (only meaningful when ejabberd itself is up)
    try:
        _mout, _merr, mcode = ej_result(["muc_online_rooms", MUC_SERVICE])
        muc_ok = mcode == 0
    except Exception:
        muc_ok = False
    components["muc"] = {"ok": muc_ok, "service": MUC_SERVICE}
    if not muc_ok and ej_ok:
        problems.append({"code": "muc", "title": "MUC-сервис недоступен", "severity": "critical"})

    # TLS certificate
    try:
        tls = tls_health()
    except Exception as e:
        tls = {"ok": None, "error": str(e)}
    components["tls"] = {k: v for k, v in tls.items() if k != "checked"}
    if tls.get("daysLeft") is not None and tls["daysLeft"] < 14:
        problems.append({"code": "tls", "title": "TLS-сертификат истекает через %d дн." % tls["daysLeft"], "severity": "warning"})

    # Host resources
    try:
        m = mem(); d = disk(); cpu = cpu_percent(); net = net_rate()
    except Exception:
        m = {"percent": 0}; d = {"percent": 0}; cpu = 0; net = {"rxBps":0,"txBps":0}
    components["memory"] = {"ok": m.get("percent", 0) < 90, "percent": m.get("percent", 0)}
    components["disk"] = {"ok": d.get("percent", 0) < 90, "percent": d.get("percent", 0)}
    components["cpu"] = {"ok": cpu < 95, "percent": cpu}
    components["net"] = {"ok": True, "rxBps": net.get("rxBps", 0), "txBps": net.get("txBps", 0)}
    try:
        bkp = backup_metrics()
        components["backup"] = {"ok": bkp.get("count", 0) > 0, "count": bkp.get("count", 0), "lastAgeSec": bkp.get("lastAgeSec"), "totalSize": bkp.get("totalSize")}
    except Exception:
        components["backup"] = {"ok": None}
    if m.get("percent", 0) >= 90:
        problems.append({"code": "memory", "title": "Память: %s%%" % m.get("percent"), "severity": "critical"})
    if d.get("percent", 0) >= 90:
        problems.append({"code": "disk", "title": "Диск: %s%%" % d.get("percent"), "severity": "critical"})
    if cpu >= 95:
        problems.append({"code": "cpu", "title": "CPU: %s%%" % cpu, "severity": "warning"})

    result = {
        "ok": not problems,
        "checkedAt": int(time.time() * 1000),
        "problems": problems,
        "components": components,
    }
    try:
        check_alerts(result)
    except Exception:
        pass
    return result

# ---------------- Alerts (Hydra bot / webhook / Telegram) ----------------
ALERT_WEBHOOK_URL = os.environ.get("ADMIN_ALERT_WEBHOOK_URL", "").strip()
ALERT_TELEGRAM_TOKEN = os.environ.get("ADMIN_ALERT_TELEGRAM_TOKEN", "").strip()
ALERT_TELEGRAM_CHAT_ID = os.environ.get("ADMIN_ALERT_TELEGRAM_CHAT_ID", "").strip()
ALERT_BOT_TOKEN = os.environ.get("ADMIN_ALERT_BOT_TOKEN", "").strip()
ALERT_BOT_NAME = os.environ.get("ADMIN_ALERT_BOT_NAME", "").strip()  # read token from /opt/botfather/bots.json
ALERT_CHAT_ID = os.environ.get("ADMIN_ALERT_CHAT_ID", "admin@localhost").strip()  # recipient JID in our messenger
# Optional comma/semicolon separated list. This is important in practice:
# alerts sent only to an account that is not open in the messenger remain in
# the offline queue, so the operator may never see them.
ALERT_CHAT_IDS_RAW = os.environ.get("ADMIN_ALERT_CHAT_IDS", "").strip()
ALERT_BOT_API = os.environ.get("ADMIN_ALERT_BOT_API", "http://172.17.0.1:8789").strip().rstrip("/")
ALERT_COOLDOWN = max(30, int(os.environ.get("ADMIN_ALERT_COOLDOWN", "300")))
PANEL_URL = os.environ.get("ADMIN_PANEL_URL", "https://" + PUBLIC_DOMAIN).strip().rstrip("/")
REPORTS_FILE = os.environ.get("ADMIN_REPORTS_FILE", "/opt/botfather/reports.json")
REPORT_STATUS_FILE = os.environ.get("ADMIN_REPORT_STATUS_FILE", "/var/lib/hg-server-admin/report-status.json")
REPORTS_LOCK = threading.Lock()
_alert_lock = threading.Lock()
_alert_state = {
    "problems": {}, "last_sent": {}, "last_fail_login": 0,
    "last_delivery_at": 0, "last_delivery_ok": False, "last_delivery_error": "",
    "deliveries_ok": 0, "deliveries_failed": 0,
}
_event_watch_lock = threading.Lock()
_event_watch_state = {"users": None, "rooms": None, "reports": None}

# ---------------- Alert history (persisted in the metrics SQLite DB) ----------------
ALERT_HISTORY_KEEP = 1000
_alert_history_lock = threading.Lock()
_alert_history_ready = False

def _alert_history_init():
    """Create the alert_events table on first use (same DB file/pattern as
    metrics; history must survive restarts, unlike in-memory _alert_state)."""
    global _alert_history_ready
    if _alert_history_ready:
        return True
    try:
        parent = os.path.dirname(METRICS_DB) or "."
        os.makedirs(parent, mode=0o700, exist_ok=True)
        conn = sqlite3.connect(METRICS_DB, timeout=5)
        try:
            conn.execute("PRAGMA journal_mode=WAL")
            conn.execute("""
                CREATE TABLE IF NOT EXISTS alert_events (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    ts INTEGER NOT NULL,
                    status TEXT, title TEXT, label TEXT,
                    ok INTEGER, details TEXT,
                    delivered INTEGER, channels TEXT, error TEXT
                )""")
            conn.execute("CREATE INDEX IF NOT EXISTS idx_alert_events_ts ON alert_events(ts)")
            conn.commit()
        finally:
            conn.close()
        try:
            os.chmod(METRICS_DB, 0o600)
        except OSError:
            pass
        _alert_history_ready = True
    except Exception as e:
        print(json.dumps({"time": int(time.time() * 1000), "alert_history_init_error": str(e)[:200]}, ensure_ascii=False), flush=True)
    return _alert_history_ready

def _alert_delivery_summary(deliveries):
    delivered = any(d.get("ok") for d in deliveries)
    channels = []
    for d in deliveries:
        ch = d.get("channel") or ""
        if ch and ch not in channels:
            channels.append(ch)
    error = ""
    if not delivered:
        for d in deliveries:
            if d.get("error"):
                error = str(d["error"])[:300]
                break
    return delivered, channels, error

def _alert_history_record(meta, deliveries):
    """Persist one actually-sent alert (best-effort; never raises)."""
    if not meta:
        return
    try:
        if not _alert_history_init():
            return
        delivered, channels, error = _alert_delivery_summary(deliveries or [])
        details = meta.get("details") or {}
        details_json = json.dumps(
            {str(k): str(v)[:300] for k, v in details.items() if v not in (None, "")},
            ensure_ascii=False)
        with _alert_history_lock:
            conn = sqlite3.connect(METRICS_DB, timeout=5)
            try:
                conn.execute(
                    "INSERT INTO alert_events (ts, status, title, label, ok, details, delivered, channels, error)"
                    " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    (int(time.time() * 1000),
                     str(meta.get("status") or "")[:60],
                     str(meta.get("title") or "")[:300],
                     str(meta.get("label") or "")[:60],
                     1 if meta.get("ok") else 0,
                     details_json,
                     1 if delivered else 0,
                     ",".join(channels)[:200],
                     error[:300]))
                conn.execute(
                    "DELETE FROM alert_events WHERE id NOT IN"
                    " (SELECT id FROM alert_events ORDER BY id DESC LIMIT ?)",
                    (ALERT_HISTORY_KEEP,))
                conn.commit()
            finally:
                conn.close()
    except Exception as e:
        print(json.dumps({"time": int(time.time() * 1000), "alert_history_error": str(e)[:200]}, ensure_ascii=False), flush=True)

def alerts_history(limit=50, offset=0):
    limit = max(1, min(200, int(limit or 50)))
    offset = max(0, int(offset or 0))
    items = []
    total = 0
    if _alert_history_init():
        try:
            conn = sqlite3.connect(METRICS_DB, timeout=5)
            conn.row_factory = sqlite3.Row
            try:
                total = conn.execute("SELECT COUNT(*) FROM alert_events").fetchone()[0]
                rows = conn.execute(
                    "SELECT ts, status, title, label, ok, details, delivered, channels, error"
                    " FROM alert_events ORDER BY id DESC LIMIT ? OFFSET ?",
                    (limit, offset)).fetchall()
                for r in rows:
                    try:
                        details = json.loads(r["details"] or "{}")
                    except Exception:
                        details = {}
                    items.append({
                        "ts": r["ts"], "status": r["status"] or "", "title": r["title"] or "",
                        "label": r["label"] or "", "ok": bool(r["ok"]), "details": details,
                        "delivered": bool(r["delivered"]),
                        "channels": [c for c in (r["channels"] or "").split(",") if c],
                        "error": r["error"] or "",
                    })
            finally:
                conn.close()
        except Exception as e:
            print(json.dumps({"time": int(time.time() * 1000), "alert_history_error": str(e)[:200]}, ensure_ascii=False), flush=True)
    return {"items": items, "total": total, "limit": limit, "offset": offset}

def _alert_bot_token():
    if ALERT_BOT_TOKEN:
        return ALERT_BOT_TOKEN
    if ALERT_BOT_NAME:
        try:
            bots = bots_load()
            rec = bots.get(ALERT_BOT_NAME) or {}
            tok = (rec.get("token") or "").strip()
            if tok:
                return tok
        except Exception:
            pass
    return ""

def _alert_recipients():
    raw = ALERT_CHAT_IDS_RAW or ALERT_CHAT_ID
    out = []
    for part in raw.replace(";", ",").split(","):
        value = part.strip().lower()
        if value and value not in out:
            out.append(value)
    return out

def alerts_enabled():
    return bool(ALERT_WEBHOOK_URL or (ALERT_TELEGRAM_TOKEN and ALERT_TELEGRAM_CHAT_ID) or (_alert_bot_token() and _alert_recipients()))

def _panel_link(page, query=None):
    url = PANEL_URL + "/"
    if query:
        url += "?" + urllib.parse.urlencode(query)
    return url + "#" + page

def _format_alert(status, title, details=None, ok=False, label="Сервис", links=None):
    # The messenger renders a small HTML subset (bold/links). Dynamic values
    # are escaped first; webhook/Telegram deliveries receive a plain-text
    # conversion in _deliver_alert.
    def esc(v):
        return _html.escape(str(v), quote=True).replace("\n", "<br/>")
    icon = "✅" if ok else "🔴"
    state = "OK" if ok else "DOWN"
    ts = time.strftime("%Y-%m-%d %H:%M:%S", time.localtime())
    lines = [
        f"<b>{icon} {esc(status)}</b> | Hydra — панель",
        "━━━━━━━━━━━━━━━━━━",
        f"<b>{esc(label)}:</b> {esc(title)}",
        f"<b>Статус:</b> {state}",
    ]
    if details:
        for k, v in details.items():
            if v is None or v == "":
                continue
            lines.append(f"<b>{esc(k)}:</b> {esc(v)}")
    link_items = list(links or [])
    link_items.append(("Открыть панель", _panel_link("dashboard")))
    lines.append(
        "<b>🔗 Быстрые ссылки:</b> " + " · ".join(
            '<a href="%s">%s</a>' % (esc(url), esc(text)) for text, url in link_items
        )
    )
    lines.append(f"<b>Время:</b> {ts}")
    return "<br/>".join(lines)

def _plain_alert_text(text):
    text = re.sub(r'<a href="([^"]+)">(.*?)</a>', r"\2 (\1)", text or "", flags=re.S)
    text = re.sub(r"<[^>]+>", "", text)
    return _html.unescape(text)

def _deliver_alert(text, meta=None):
    """Deliver one alert synchronously. Returns sanitized delivery results.
    When structured meta is given, the sent alert is recorded to history."""
    import urllib.error
    import urllib.request
    deliveries = []

    def _target_name(url):
        try:
            return urllib.parse.urlparse(url).netloc or "local"
        except Exception:
            return "local"

    def _attempt(channel, target, url, payload):
        item = {"channel": channel, "target": target, "ok": False}
        try:
            req = urllib.request.Request(
                url, data=json.dumps(payload, ensure_ascii=False).encode("utf-8"),
                headers={"Content-Type": "application/json"}, method="POST")
            with urllib.request.urlopen(req, timeout=10) as resp:
                body = resp.read().decode("utf-8", errors="replace")
                if resp.status >= 400:
                    raise RuntimeError(body[:200] or ("HTTP %s" % resp.status))
                # The local bot gateway is Telegram-shaped; do not treat a
                # well-formed {"ok": false} body as a delivered alert.
                try:
                    parsed = json.loads(body or "{}")
                    if isinstance(parsed, dict) and parsed.get("ok") is False:
                        raise RuntimeError(str(parsed.get("description") or parsed)[:200])
                except RuntimeError:
                    raise
                except Exception:
                    pass
            item["ok"] = True
        except Exception as e:
            detail = str(e)[:300]
            try:
                detail += " " + e.read().decode("utf-8", errors="replace")[:200]
            except Exception:
                pass
            item["error"] = detail.strip()
            print(json.dumps({
                "time": int(time.time() * 1000), "alert_error": item["error"],
                "channel": channel, "target": target,
            }, ensure_ascii=False), flush=True)
        with _alert_lock:
            _alert_state["last_delivery_at"] = int(time.time())
            _alert_state["last_delivery_ok"] = bool(item["ok"])
            _alert_state["last_delivery_error"] = "" if item["ok"] else item.get("error", "")
            if item["ok"]:
                _alert_state["deliveries_ok"] += 1
            else:
                _alert_state["deliveries_failed"] += 1
        deliveries.append(item)
        return item

    plain_text = _plain_alert_text(text)
    if ALERT_WEBHOOK_URL:
        _attempt("webhook", _target_name(ALERT_WEBHOOK_URL), ALERT_WEBHOOK_URL, {"text": plain_text})
    if ALERT_TELEGRAM_TOKEN and ALERT_TELEGRAM_CHAT_ID:
        _attempt(
            "telegram", ALERT_TELEGRAM_CHAT_ID,
            "https://api.telegram.org/bot%s/sendMessage" % ALERT_TELEGRAM_TOKEN,
            {"chat_id": ALERT_TELEGRAM_CHAT_ID, "text": plain_text},
        )
    bot_token = _alert_bot_token()
    if bot_token and ALERT_BOT_API:
        for recipient in _alert_recipients():
            _attempt(
                "haligali_bot", recipient,
                "%s/bot%s/sendMessage" % (ALERT_BOT_API, bot_token),
                {"chat_id": recipient, "text": text},
            )
    _alert_history_record(meta, deliveries)
    return deliveries

def _alert_send(text, meta=None):
    # best-effort; never raise
    try:
        _deliver_alert(text, meta)
    except Exception as e:
        print(json.dumps({"time": int(time.time() * 1000), "alert_error": str(e)[:300]}, ensure_ascii=False), flush=True)

def send_alert_now(text, meta=None):
    return _deliver_alert(text, meta)

def alerts_status():
    with _alert_lock:
        state = dict(_alert_state)
    return {
        "enabled": alerts_enabled(),
        "botConfigured": bool(_alert_bot_token()),
        "botName": ALERT_BOT_NAME or None,
        "recipients": _alert_recipients(),
        "cooldownSeconds": ALERT_COOLDOWN,
        "webhookConfigured": bool(ALERT_WEBHOOK_URL),
        "telegramConfigured": bool(ALERT_TELEGRAM_TOKEN and ALERT_TELEGRAM_CHAT_ID),
        "lastDeliveryAt": state.get("last_delivery_at") or None,
        "lastDeliveryOk": bool(state.get("last_delivery_ok")),
        "lastDeliveryError": state.get("last_delivery_error") or "",
        "deliveriesOk": state.get("deliveries_ok") or 0,
        "deliveriesFailed": state.get("deliveries_failed") or 0,
        "reportsNew": reports_snapshot(status="new", limit=1).get("counts", {}).get("new", 0),
    }

def alert_event(status, title, details=None, ok=False, label="Событие", cooldown=None, key=None, links=None):
    """Send a throttled operational event alert in a background thread."""
    if not alerts_enabled():
        return False
    now = time.time()
    guard = cooldown if cooldown is not None else 60
    guard_key = "event:" + (key or (status + ":" + title))
    with _alert_lock:
        last = _alert_state["last_sent"].get(guard_key, 0)
        if guard > 0 and now - last < guard:
            return False
        _alert_state["last_sent"][guard_key] = now
    msg = _format_alert(status, title, details, ok=ok, label=label, links=links)
    meta = {"status": status, "title": title, "label": label, "ok": ok,
            "details": details or {}, "key": guard_key}
    threading.Thread(target=_alert_send, args=(msg, meta), daemon=True).start()
    return True

_PANEL_ALERT_TITLES = {
    "user.ban": "Заблокирован аккаунт",
    "user.unban": "Разблокирован аккаунт",
    "user.delete": "Удалён аккаунт",
    "user.password": "Изменён пароль аккаунта",
    "session.kick_user": "Выполнен принудительный выход пользователя",
    "session.kick_session": "Закрыта сессия пользователя",
    "room.destroy": "Удалена чат-комната",
    "room.options": "Изменены настройки чат-комнаты",
    "room.affiliation": "Изменена роль участника чат-комнаты",
    "bot.delete": "Удалён бот",
    "bot.token": "Перевыпущен секретный токен бота",
    "bot.webhook": "Настроены уведомления бота по HTTPS",
    "bot.webhook_clear": "Удалены HTTPS-уведомления бота",
    "backup.create": "Создан backup сервера",
    "backup.export_snapshot": "Создан экспортный снимок",
    "logs.rotate": "Выполнена ротация журнала сервера",
    "logs.reopen": "Журнал сервера переоткрыт",
    "logs.set_level": "Изменён уровень подробности журнала",
    "maintenance.mam_purge": "Очищен архив сообщений",
    "maintenance.offline_purge": "Очищена очередь недоставленных сообщений",
    "admin.sessions_revoke": "Отозваны сессии панели администратора",
    "auth.csrf_failed": "Отклонён запрос панели с неверной защитной меткой",
    "report.status": "Изменён статус жалобы",
    "powerdns.zone_create": "Создана DNS-зона",
    "powerdns.zone_delete": "Удалена DNS-зона",
    "powerdns.rrset_replace": "Изменены DNS-записи",
    "powerdns.rrset_delete": "Удалены DNS-записи",
    "powerdns.notify": "Отправлено уведомление secondaries (notify)",
    "powerdns.reload": "Перечитаны DNS-зоны (notify all)",
    "powerdns.watcher_resync": "Ручная синхронизация внешних DNS-ссылок",
    "backup.restore": "Восстановлен backup сервера",
    "announce.send": "Объявление пользователям",
    "announce.motd_delete": "Удалён MOTD",
    "room.destroy_empty": "Удалены пустые комнаты",
    "room.destroy_unused": "Удалены неиспользуемые комнаты",
    "ejabberd.reload_config": "Перечитан конфиг ejabberd",
    "powerdns.history_rollback": "Откат DNS-зоны к снапшоту",
}

def alert_panel_action(action, target="", result="ok", details=""):
    if result != "ok" or (details or "") == "bulk":
        return False
    title = _PANEL_ALERT_TITLES.get(action)
    if not title:
        return False
    detail_map = {}
    if target:
        detail_map["Объект"] = str(target)[:300]
    if details:
        detail_map["Подробности"] = str(details)[:300]
    key = "panel:%s:%s" % (action, str(target or "").lower())
    urgent = action in {
        "user.ban", "user.password", "session.kick_user", "session.kick_session",
        "admin.sessions_revoke", "auth.csrf_failed",
    }
    links = []
    action_name = action
    localpart = str(target or "").split("@")[0].split("/")[0]
    if action_name.startswith("user.") or action_name.startswith("session."):
        if localpart:
            links.append(("Открыть пользователя", _panel_link("users", {"user": localpart})))
    elif action_name.startswith("room."):
        if localpart:
            links.append(("Открыть чат-комнату", _panel_link("rooms", {"room": localpart})))
    elif action_name == "report.status":
        links.append(("Открыть жалобу", _panel_link("reports", {"report": str(target or "")})))
    elif action_name.startswith("bot."):
        links.append(("Боты", _panel_link("bots")))
    elif action_name.startswith("backup."):
        links.append(("Настройки и backup", _panel_link("settings")))
    elif action_name.startswith("logs."):
        links.append(("Журналы", _panel_link("logs")))
    elif action_name.startswith("maintenance."):
        links.append(("Обслуживание", _panel_link("settings")))
    elif action_name.startswith("powerdns."):
        links.append(("DNS / PowerDNS", _panel_link("powerdns")))
    return alert_event(
        "Панель", title, detail_map, ok=not urgent, label="Событие",
        cooldown=120, key=key, links=links,
    )

def _short_list(values, limit=20):
    vals = [str(v) for v in values if str(v)]
    if len(vals) > limit:
        return ", ".join(vals[:limit]) + " и ещё %d" % (len(vals) - limit)
    return ", ".join(vals)

_dns_sync_state = {}
_dns_sync_state_lock = threading.Lock()

def _dns_sync_note(kind, action, count, status, error=None):
    with _dns_sync_state_lock:
        ent = _dns_sync_state.setdefault(kind, {"lastSyncAt": None, "lastAction": None,
                                                "lastCount": 0, "lastStatus": None,
                                                "lastError": None, "totalBatches": 0})
        ent["lastSyncAt"] = int(time.time() * 1000)
        ent["lastAction"] = action
        ent["lastCount"] = int(count or 0)
        ent["lastStatus"] = status
        ent["lastError"] = (str(error)[:200] if error else None)
        ent["totalBatches"] = int(ent.get("totalBatches") or 0) + 1

def dns_watcher_status():
    with _dns_sync_state_lock:
        zones = {}
        for kind, zone in DNS_EXTERNAL_ZONES.items():
            ent = dict(_dns_sync_state.get(kind) or {})
            ent.setdefault("lastSyncAt", None); ent.setdefault("lastAction", None)
            ent.setdefault("lastCount", 0); ent.setdefault("lastStatus", None)
            ent.setdefault("lastError", None); ent.setdefault("totalBatches", 0)
            ent["zone"] = zone
            ent["kind"] = kind
            zones[kind] = ent
    stamps = [z["lastSyncAt"] for z in zones.values() if z.get("lastSyncAt")]
    return {"zones": zones, "externalIp": DNS_EXTERNAL_IP,
            "updatedAt": max(stamps) if stamps else None}

def dns_watcher_resync():
    """Force a full backfill of external-link A-records from current
    ejabberd state (same selection rules as the startup backfill)."""
    users_now = []
    for value in registered_users() or []:
        bare = str(value or "").split("/")[0].strip().lower()
        if bare:
            users_now.append(bare)
    try:
        known_bots = set((bots_load() or {}).keys())
    except Exception:
        known_bots = set()
    people = [u.split("@")[0] for u in users_now if not u.split("@")[0].endswith("_bot")]
    bots = [u.split("@")[0] for u in users_now
            if u.split("@")[0].endswith("_bot") or u.split("@")[0] == "botfather"
            or u.split("@")[0] in known_bots]
    room_names = []
    for room in rooms() or []:
        if isinstance(room, dict):
            jid = str(room.get("jid") or "").split("/")[0].strip().lower()
            label = jid.split("@")[0] if jid else str(room.get("name") or "").strip()
            if label:
                room_names.append(label)
    _dns_sync_batch("member", people)
    _dns_sync_batch("channel", room_names)
    _dns_sync_batch("bot", bots)
    return {"member": len(people), "channel": len(room_names), "bot": len(bots)}

def _dns_sync_batch(kind, names, delete=False):
    """Best-effort A-record sync for external username/channel links.

    Every person gets <localpart>.member.hydrachat.online and every chat-room
    gets <name>.channel.hydrachat.online pointing at this host, created in
    PowerDNS automatically when the entity appears (registration / room
    creation in any client, not only through this panel).
    """
    zone = DNS_EXTERNAL_ZONES.get(kind)
    if not zone:
        return
    rrsets = []
    seen = set()
    for raw in names or []:
        name = str(raw or "").split("@")[0].strip().lower()
        if not name or name in seen or not _dns_label_ok(name):
            continue
        seen.add(name)
        fqdn = name + "." + zone
        if delete:
            rrsets.append({"name": fqdn, "type": "A", "changetype": "DELETE", "records": []})
        else:
            rrsets.append({"name": fqdn, "type": "A", "ttl": 3600, "changetype": "REPLACE",
                           "records": [{"content": DNS_EXTERNAL_IP, "disabled": False}]})
    if not rrsets:
        _dns_sync_note(kind, "delete" if delete else "create", 0, "empty")
        return
    try:
        st, data = pdns_patch_rrsets(zone, rrsets)
        _dns_sync_note(kind, "delete" if delete else "create", len(rrsets),
                       "ok" if st in (200, 204) else "failed",
                       None if st in (200, 204) else str((data or {}).get("error", ""))[:200])
        print(json.dumps({"time": int(time.time() * 1000), "dns_sync": kind,
                          "action": "delete" if delete else "create",
                          "count": len(rrsets), "status": st}, ensure_ascii=False), flush=True)
    except Exception as e:
        _dns_sync_note(kind, "delete" if delete else "create", len(rrsets), "error", str(e)[:200])
        print(json.dumps({"time": int(time.time() * 1000), "dns_sync_error": str(e)[:200]}, ensure_ascii=False), flush=True)

def watch_snapshot_events(registered, muc_rooms):
    """Detect accounts/bots and chat rooms that appeared since the last snapshot.

    The first snapshot after startup only establishes the baseline, so a
    restart never replays the whole user/room list as alerts. It does backfill
    external DNS links (<name>.channel…, <user>.member…) once, and later diffs
    keep those A-records in PowerDNS in sync with new registrations/rooms.
    This catches registrations made in the mobile app (not only through the
    admin panel) and chat rooms created through any client.
    """
    users_now = []
    for value in registered or []:
        bare = str(value or "").split("/")[0].strip().lower()
        if bare:
            users_now.append(bare)
    rooms_now = {}
    for room in muc_rooms or []:
        if not isinstance(room, dict):
            continue
        jid = str(room.get("jid") or "").split("/")[0].strip().lower()
        name = str(room.get("name") or "").strip()
        if not jid and name:
            jid = (name.lower() + "@" + MUC_SERVICE).lower()
        if jid:
            label = str(room.get("title") or name or jid).strip() or jid
            if label.lower() != jid.lower():
                label = "%s (%s)" % (label, jid)
            rooms_now[jid] = label

    with _event_watch_lock:
        previous_users = _event_watch_state.get("users")
        previous_rooms = _event_watch_state.get("rooms")
        _event_watch_state["users"] = set(users_now)
        _event_watch_state["rooms"] = set(rooms_now.keys())
    if previous_users is None or previous_rooms is None:
        # First snapshot after startup: backfill external DNS links once.
        _dns_sync_batch("member", [u.split("@")[0] for u in users_now
                                   if not u.split("@")[0].endswith("_bot")])
        _dns_sync_batch("channel", [j.split("@")[0] for j in rooms_now.keys()])
        try:
            _known_bots = set((bots_load() or {}).keys())
        except Exception:
            _known_bots = set()
        _dns_sync_batch("bot", [u.split("@")[0] for u in users_now
                                if u.split("@")[0].endswith("_bot")
                                or u.split("@")[0] == "botfather"
                                or u.split("@")[0] in _known_bots])
        return

    new_users = sorted(set(users_now) - previous_users)
    deleted_users = sorted(previous_users - set(users_now))
    new_bots = [u for u in new_users if u.split("@")[0].endswith("_bot")]
    new_people = [u for u in new_users if u not in new_bots]
    # Keep external DNS links in sync (independent of alert settings).
    if new_people:
        _dns_sync_batch("member", [u.split("@")[0] for u in new_people])
    _deleted_bots = [u for u in deleted_users if u.split("@")[0].endswith("_bot")
                     or u.split("@")[0] == "botfather"]
    if new_bots:
        _dns_sync_batch("bot", [u.split("@")[0] for u in new_bots])
    if _deleted_bots:
        _dns_sync_batch("bot", [u.split("@")[0] for u in _deleted_bots], delete=True)
    if deleted_users:
        _dns_sync_batch("member", [u.split("@")[0] for u in deleted_users], delete=True)
    _new_room_ids_early = sorted(set(rooms_now.keys()) - previous_rooms)
    if _new_room_ids_early:
        _dns_sync_batch("channel", [j.split("@")[0] for j in _new_room_ids_early])
    if not alerts_enabled():
        return
    if new_people:
        links = []
        if len(new_people) == 1:
            links.append(("Открыть пользователя", _panel_link("users", {"user": new_people[0].split("@")[0]})))
        else:
            links.append(("Пользователи", _panel_link("users")))
        alert_event(
            "Регистрация", "Новый аккаунт",
            {"Аккаунты": _short_list(new_people), "Всего аккаунтов": len(users_now)},
            ok=True, label="Событие", cooldown=0, links=links,
            key="watch:users:%d:%s" % (len(new_people), ",".join(new_people[:3])),
        )
    if new_bots:
        alert_event(
            "Бот", "Создан новый бот",
            {"Боты": _short_list(new_bots), "Всего аккаунтов": len(users_now)},
            ok=True, label="Событие", cooldown=0,
            links=[("Боты", _panel_link("bots"))],
            key="watch:bots:%d:%s" % (len(new_bots), ",".join(new_bots[:3])),
        )

    new_room_ids = sorted(set(rooms_now.keys()) - previous_rooms)
    if new_room_ids:
        labels = [rooms_now[jid] for jid in new_room_ids]
        # One alert per room, with a one-hour guard against online/offline flapping.
        for jid in new_room_ids:
            room_name = jid.split("@")[0]
            alert_event(
                "Чат-комната", "Создана новая чат-комната",
                {"Название и адрес": rooms_now[jid], "Всего чат-комнат онлайн": len(rooms_now)},
                ok=True, label="Событие", cooldown=3600,
                links=[("Открыть чат-комнату", _panel_link("rooms", {"room": room_name}))],
                key="watch:room:" + jid,
            )

def check_alerts(status):
    if not alerts_enabled():
        return
    now = time.time()
    problems = {p.get("code") or p.get("title") or "unknown": p for p in (status.get("problems") or [])}
    to_send = []
    with _alert_lock:
        prev = _alert_state["problems"]
        # new problems
        for code, p in problems.items():
            if code not in prev:
                # Shared bucket for problem+recovery stops alert storms when a
                # metric oscillates around its threshold (for example CPU at
                # 95%): problem/recovery/problem no longer repeats every few
                # seconds just because the two transitions used separate keys.
                last_any = _alert_state["last_sent"].get("any:" + code, 0)
                if now - last_any >= ALERT_COOLDOWN:
                    _det = {"Код": code, "Severity": p.get("severity", "critical")}
                    to_send.append((_format_alert("Проблема", p.get("title") or code, _det, ok=False,
                                                 links=[("Дашборд", _panel_link("dashboard"))]),
                                    {"status": "Проблема", "title": p.get("title") or code,
                                     "label": "Сервис", "ok": False, "details": _det, "key": "any:" + code}))
                    _alert_state["last_sent"]["any:" + code] = now
        # recovered
        for code in list(prev.keys()):
            if code not in problems:
                last_any = _alert_state["last_sent"].get("any:" + code, 0)
                if now - last_any >= ALERT_COOLDOWN:
                    _det = {"Код": code}
                    to_send.append((_format_alert("Восстановлено", code, _det, ok=True,
                                                 links=[("Дашборд", _panel_link("dashboard"))]),
                                    {"status": "Восстановлено", "title": code,
                                     "label": "Сервис", "ok": True, "details": _det, "key": "any:" + code}))
                    _alert_state["last_sent"]["any:" + code] = now
        _alert_state["problems"] = problems
    for msg, meta in to_send:
        threading.Thread(target=_alert_send, args=(msg, meta), daemon=True).start()

def alert_failed_login_burst(ip, username):
    if not alerts_enabled():
        return
    now = time.time()
    with _alert_lock:
        # simple cooldown to avoid spam
        if now - _alert_state.get("last_fail_login", 0) < ALERT_COOLDOWN:
            return
        _alert_state["last_fail_login"] = now
    _det = {"IP": ip, "Пользователь": username, "Действие": "проверьте журнал"}
    msg = _format_alert("Безопасность", "Всплеск неудачных логинов", _det, ok=False)
    meta = {"status": "Безопасность", "title": "Всплеск неудачных логинов",
            "label": "Сервис", "ok": False, "details": _det, "key": "fail_login_burst"}
    threading.Thread(target=_alert_send, args=(msg, meta), daemon=True).start()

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

# ---------------- Background cache warmer ----------------
# Expensive reads are `docker exec ejabberdctl` calls (~1s each). Warming the
# main snapshots in the background keeps the dashboard instant on first open
# instead of paying the cold cost in the request path.
WARM_ENABLED = os.environ.get("ADMIN_WARM_ENABLED", "1") == "1"
WARM_INTERVAL = max(2.0, float(os.environ.get("ADMIN_WARM_INTERVAL", "5")))
WARM_TARGETS = (
    ("snapshot", 10, snapshot, True),
    ("users", 10, user_rows, True),
    ("rooms", 10, rooms, True),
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

# ---------------- PowerDNS (authoritative DNS, docker container "powerdns") ----------------
POWERDNS_API_URL = os.environ.get("POWERDNS_API_URL", "http://127.0.0.1:18081").rstrip("/")
POWERDNS_API_KEY_FILE = os.environ.get("POWERDNS_API_KEY_FILE", "/etc/hg-server-admin/powerdns-api-key").strip()
POWERDNS_API_KEY = os.environ.get("POWERDNS_API_KEY", "").strip()
_PDNS_ZONE_RE = re.compile(r"^([a-z0-9_]([a-z0-9_-]*[a-z0-9_])?\.)+$")
PDNS_RRTYPES = {"A", "AAAA", "CNAME", "MX", "TXT", "NS", "SOA", "SRV", "CAA", "PTR", "DS", "TLSA", "SSHFP", "NAPTR", "SVCB", "HTTPS"}

def _pdns_key():
    global POWERDNS_API_KEY
    if POWERDNS_API_KEY:
        return POWERDNS_API_KEY
    if POWERDNS_API_KEY_FILE:
        try:
            with open(POWERDNS_API_KEY_FILE, "r", encoding="utf-8") as f:
                POWERDNS_API_KEY = f.read().strip()
        except Exception:
            POWERDNS_API_KEY = ""
    return POWERDNS_API_KEY

def pdns_request(method, path, body=None):
    key = _pdns_key()
    if not key:
        return 0, {"error": "powerdns_not_configured"}
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(POWERDNS_API_URL + path, data=data, method=method,
                                 headers={"X-API-Key": key, "Content-Type": "application/json",
                                          "Accept": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=15) as resp:
            raw = resp.read().decode("utf-8", "replace")
            return resp.status, (json.loads(raw) if raw else {})
    except urllib.error.HTTPError as e:
        raw = e.read().decode("utf-8", "replace")
        try:
            parsed = json.loads(raw)
        except Exception:
            parsed = {"error": raw[:300]}
        return e.code, parsed
    except Exception as e:
        return 0, {"error": str(e)[:300]}

def _pdns_zone_id(name):
    z = str(name or "").strip().lower().rstrip(".") + "."
    if len(z) > 254 or ".." in z or not _PDNS_ZONE_RE.match(z):
        raise ValueError("bad_zone")
    return z

def _pdns_fqdn(name, zone_id):
    n = str(name or "").strip().lower()
    if n in ("", "@"):
        return zone_id
    if n.endswith("."):
        return n
    if n == zone_id.rstrip(".") or n.endswith("." + zone_id.rstrip(".")):
        return n + "."
    return n.rstrip(".") + "." + zone_id

def pdns_status():
    st, data = pdns_request("GET", "/api/v1/servers/localhost")
    return {"ok": st == 200, "configured": bool(_pdns_key()), "apiUrl": POWERDNS_API_URL,
            "version": (data or {}).get("version") if isinstance(data, dict) else None,
            "daemonType": (data or {}).get("daemon_type") if isinstance(data, dict) else None,
            "error": None if st == 200 else ((data or {}).get("error") if isinstance(data, dict) else str(data))}

def pdns_zones():
    st, data = pdns_request("GET", "/api/v1/servers/localhost/zones")
    if st != 200:
        return st, data
    items = [{"id": z.get("id"), "name": z.get("name"), "kind": z.get("kind"),
              "serial": z.get("serial"), "dnssec": bool(z.get("dnssec"))} for z in (data or [])]
    items.sort(key=lambda z: z.get("name") or "")
    return 200, {"items": items, "total": len(items)}

def pdns_zone(name):
    zid = _pdns_zone_id(name)
    return pdns_request("GET", "/api/v1/servers/localhost/zones/" + urllib.parse.quote(zid, safe=""))

def pdns_patch_rrsets(zone_id, rrsets):
    return pdns_request("PATCH", "/api/v1/servers/localhost/zones/" + urllib.parse.quote(zone_id, safe=""), {"rrsets": rrsets})

def _pdns_rrset_from_body(body, zone_id, require_contents=True):
    name = _pdns_fqdn(body.get("name") or "", zone_id)
    if len(name) > 254 or ".." in name or not _PDNS_ZONE_RE.match(name):
        raise ValueError("bad_record_name")
    rtype = str(body.get("type") or "").strip().upper()
    if rtype not in PDNS_RRTYPES:
        raise ValueError("bad_record_type")
    if rtype == "SOA":
        raise ValueError("protected_type")
    try:
        ttl = int(body.get("ttl") or 3600)
    except Exception:
        raise ValueError("bad_ttl")
    if ttl < 60 or ttl > 604800:
        raise ValueError("bad_ttl")
    contents = body.get("contents")
    if contents is None and body.get("content") is not None:
        contents = body.get("content")
    if isinstance(contents, str):
        contents = [c.strip() for c in contents.replace(";", "\n").splitlines()]
    if contents is None and not require_contents:
        contents = []
    if not isinstance(contents, list):
        raise ValueError("bad_contents")
    contents = [str(c).strip() for c in contents if str(c).strip()]
    if rtype == "TXT":
        # PowerDNS API wants TXT character-strings quoted; panel users type plain text.
        contents = [c if (len(c) >= 2 and c[0] == '"' and c[-1] == '"') else '"' + c.replace("\\", "\\\\").replace('"', '\\"') + '"' for c in contents]
    if len(contents) > 100 or any(len(c) > 1024 or "\n" in c or "\r" in c for c in contents) or (require_contents and not contents):
        raise ValueError("bad_contents")
    return name, rtype, ttl, contents

# External per-name links: <user>.member.hydrachat.online, <room>.channel.hydrachat.online
DNS_EXTERNAL_ZONES = {"member": "member.hydrachat.online.", "channel": "channel.hydrachat.online.",
                      "bot": "bot.hydrachat.online.", "app": "app.hydrachat.online."}
DNS_EXTERNAL_IP = os.environ.get("POWERDNS_EXTERNAL_IP", "201.8.90.241")
DNS_SKIP_LABELS = {"www", "panel", "ns1", "ns2", "mail", "autoconfig", "api", "bot", "bots", "test", "tmpcheck"}
_DNS_LABEL_RE = re.compile(r"^[a-z0-9]([a-z0-9._-]*[a-z0-9])?$")

def _dns_label_ok(name):
    n = str(name or "").strip().lower()
    if not n or len(n) > 100 or ".." in n or n in DNS_SKIP_LABELS:
        return False
    if any(len(part) > 63 for part in n.split(".")):
        return False
    return bool(_DNS_LABEL_RE.match(n))

def _caddy_ask_ok(domain):
    """On-demand TLS gate for Caddy: allow only external-link names that
    actually exist as A-records in PowerDNS (created by the watcher above)."""
    d = str(domain or "").strip().lower().rstrip(".")
    for zone in DNS_EXTERNAL_ZONES.values():
        z = zone.rstrip(".")
        suffix = "." + z
        if d.endswith(suffix):
            name = d[: -len(suffix)]
            if not _dns_label_ok(name):
                return False
            st, data = pdns_zone(zone)
            if st != 200 or not isinstance(data, dict):
                return False
            fqdn = name + "." + zone
            return any(rr.get("name") == fqdn and rr.get("type") == "A" for rr in (data.get("rrsets") or []))
    return False

def pdns_health():
    """Per-zone delegation/DNSSEC health for the panel checklist.

    Delegation is verified locally when the parent zone is also hosted here
    (e.g. member.hydrachat.online inside hydrachat.online); for top zones the
    parent is a registrar/external DNS, so we only list the expected NS
    records to publish there."""
    st, data = pdns_zones()
    if st != 200:
        return {"ok": False, "error": "powerdns_request_failed", "items": [], "watcher": dns_watcher_status()}
    full = {}
    for z in data.get("items") or []:
        zid = z.get("id") or z.get("name") or ""
        zst, zdata = pdns_zone(zid)
        if zst == 200 and isinstance(zdata, dict):
            full[zid] = zdata
    zone_ids = set(full.keys())
    def ns_rrset(zdata):
        for rr in zdata.get("rrsets") or []:
            if rr.get("type") == "NS" and (rr.get("name") or "").lower() == (zdata.get("name") or "").lower():
                vals = [str(r.get("content") or "").strip().lower() for r in (rr.get("records") or []) if r.get("content")]
                return vals, rr.get("ttl")
        return [], None
    def parent_of(zid):
        labels = zid.rstrip(".").split(".")
        for i in range(1, len(labels)):
            cand = ".".join(labels[i:]) + "."
            if cand in zone_ids:
                return cand
        return None
    items = []
    for z in sorted(data.get("items") or [], key=lambda x: x.get("name") or ""):
        zid = z.get("id") or z.get("name") or ""
        zdata = full.get(zid) or {}
        ns_vals, ns_ttl = ns_rrset(zdata)
        parent = parent_of(zid)
        delegated = None
        delegation = "external"
        if parent:
            delegation = "parent"
            parent_ns = []
            for rr in (full.get(parent) or {}).get("rrsets") or []:
                if rr.get("type") == "NS" and (rr.get("name") or "").lower() == zid.lower():
                    parent_ns = [str(r.get("content") or "").strip().lower() for r in (rr.get("records") or []) if r.get("content")]
            delegated = bool(parent_ns) and (not ns_vals or set(parent_ns) == set(ns_vals))
        expected = ["%s %s IN NS %s" % (zid, int(ns_ttl or 3600), v) for v in ns_vals]
        items.append({
            "name": zid, "kind": z.get("kind"), "serial": z.get("serial"),
            "dnssec": bool(z.get("dnssec")), "rrsets": len(zdata.get("rrsets") or []),
            "parent": parent, "delegation": delegation, "delegated": delegated,
            "nameservers": ns_vals, "expectedRecords": expected,
        })
    return {
        "ok": True,
        "items": items,
        "total": len(items),
        "notDelegated": [i["name"] for i in items if i["delegated"] is False],
        "delegatedCount": sum(1 for i in items if i["delegated"] is True),
        "dnssecOn": [i["name"] for i in items if i["dnssec"]],
        "watcher": dns_watcher_status(),
    }

def announce_motd():
    out, err, code = ej_result(["announce_motd_get", DOMAIN], timeout=15)
    if code != 0:
        return {"ok": False, "host": DOMAIN, "raw": "", "error": (err or out or "motd_failed")[:300]}
    return {"ok": True, "host": DOMAIN, "raw": (out or "").strip()[:4000]}

def rooms_maintenance(days=90):
    try:
        days = int(days or 90)
    except Exception:
        days = 90
    days = max(7, min(3650, days))
    empty_raw = lines(ej(["rooms_empty_list", MUC_SERVICE], timeout=20))
    unused_raw = lines(ej(["rooms_unused_list", MUC_SERVICE, str(days)], timeout=20))
    def clean(rows):
        return [str(r).strip() for r in (rows or []) if str(r).strip()]
    empty, unused = clean(empty_raw), clean(unused_raw)
    return {
        "service": MUC_SERVICE, "unusedDays": days,
        "empty": empty[:200], "emptyCount": len(empty),
        "unused": unused[:200], "unusedCount": len(unused),
    }

DNS_HISTORY_DIR = os.environ.get("ADMIN_DNS_HISTORY_DIR", "/var/lib/hg-server-admin/dns-history")
_DNS_SNAP_RE = re.compile(r"^\d+-[a-z0-9]+$")

def _dns_history_dir(zone_id):
    safe = re.sub(r"[^a-z0-9.\-]", "_", (zone_id or "").lower())
    return os.path.join(DNS_HISTORY_DIR, safe)

def dns_history_snapshot(zone_id, actor, action):
    """Save current zone state (called BEFORE a change) for diff/rollback."""
    try:
        st, data = pdns_zone(zone_id)
        if st != 200 or not isinstance(data, dict):
            return None
        snap = {
            "zone": data.get("name") or zone_id,
            "ts": int(time.time() * 1000),
            "actor": str(actor or "")[:64],
            "action": str(action or "")[:64],
            "kind": data.get("kind") or "Native",
            "serial": data.get("serial"),
            "rrsets": [{"name": r.get("name"), "type": r.get("type"), "ttl": r.get("ttl"),
                        "records": [{"content": rec.get("content") or "", "disabled": bool(rec.get("disabled"))}
                                    for rec in (r.get("records") or [])]}
                       for r in (data.get("rrsets") or [])],
        }
        d = _dns_history_dir(zone_id)
        os.makedirs(d, mode=0o700, exist_ok=True)
        sid = "%d-%s" % (snap["ts"], secrets.token_hex(3))
        path = os.path.join(d, sid + ".json")
        with open(path, "w", encoding="utf-8") as f:
            json.dump(snap, f, ensure_ascii=False)
        try: os.chmod(path, 0o600)
        except OSError: pass
        try:
            names = sorted(n for n in os.listdir(d) if n.endswith(".json"))
            for old in names[:-50]:
                try: os.unlink(os.path.join(d, old))
                except OSError: pass
        except Exception:
            pass
        return sid
    except Exception:
        return None

def dns_history_list(zone_id):
    d = _dns_history_dir(zone_id)
    items = []
    try:
        names = sorted(os.listdir(d), reverse=True)
    except OSError:
        return {"items": [], "count": 0}
    for n in names:
        if not n.endswith(".json"):
            continue
        sid = n[:-5]
        try:
            with open(os.path.join(d, n), encoding="utf-8") as f:
                s = json.load(f)
            items.append({"id": sid, "ts": s.get("ts"), "actor": s.get("actor"),
                          "action": s.get("action"), "serial": s.get("serial"),
                          "rrsets": len(s.get("rrsets") or [])})
        except Exception:
            continue
        if len(items) >= 100:
            break
    return {"items": items, "count": len(items)}

def dns_history_load(zone_id, snap_id):
    if not _DNS_SNAP_RE.match(str(snap_id or "")):
        return None
    p = os.path.join(_dns_history_dir(zone_id), snap_id + ".json")
    if not os.path.isfile(p):
        return None
    try:
        with open(p, encoding="utf-8") as f:
            return json.load(f)
    except Exception:
        return None

def _rrset_key(r):
    return ((r.get("name") or "").lower(), (r.get("type") or "").upper())

def _rrset_contents(r):
    return sorted(str(rec.get("content") or "") for rec in (r.get("records") or []))

def dns_history_diff(zone_id, snap):
    st, data = pdns_zone(zone_id)
    cur = {}
    if st == 200 and isinstance(data, dict):
        for r in data.get("rrsets") or []:
            cur[_rrset_key(r)] = r
    old = {_rrset_key(r): r for r in (snap.get("rrsets") or [])}
    added, removed, changed = [], [], []
    for k in sorted(set(cur) - set(old)):
        r = cur[k]
        added.append({"name": r.get("name"), "type": r.get("type"), "ttl": r.get("ttl"), "contents": _rrset_contents(r)})
    for k in sorted(set(old) - set(cur)):
        r = old[k]
        removed.append({"name": r.get("name"), "type": r.get("type"), "ttl": r.get("ttl"), "contents": _rrset_contents(r)})
    for k in sorted(set(old) & set(cur)):
        o, c = old[k], cur[k]
        if _rrset_contents(o) != _rrset_contents(c) or (o.get("ttl") or 0) != (c.get("ttl") or 0):
            changed.append({"name": c.get("name"), "type": c.get("type"),
                            "beforeTtl": o.get("ttl"), "afterTtl": c.get("ttl"),
                            "before": _rrset_contents(o), "after": _rrset_contents(c)})
    return {"zoneExists": st == 200, "added": added[:200], "removed": removed[:200],
            "changed": changed[:200], "addedCount": len(added), "removedCount": len(removed),
            "changedCount": len(changed)}

def dns_history_rollback(zone_id, snap_id, actor):
    snap = dns_history_load(zone_id, snap_id)
    if not snap:
        return None, "snapshot_not_found"
    st, cur = pdns_zone(zone_id)
    if st == 200:
        dns_history_snapshot(zone_id, actor, "pre-rollback")
        cur_keys = {_rrset_key(r) for r in (cur.get("rrsets") or [])}
    elif st == 404:
        ns_vals = []
        for r in snap.get("rrsets") or []:
            if (r.get("type") or "").upper() == "NS" and (r.get("name") or "").lower() == zone_id.lower():
                ns_vals = _rrset_contents(r)
        cst, cdata = pdns_request("POST", "/api/v1/servers/localhost/zones",
                                  {"name": zone_id, "kind": snap.get("kind") or "Native",
                                   "nameservers": ns_vals or ["ns1.h2onetwork.pro.", "ns2.h2onetwork.pro."]})
        if cst not in (200, 201, 204):
            return None, "zone_recreate_failed: %s" % str((cdata or {}).get("error", ""))[:200]
        cur_keys = set()
    else:
        return None, "powerdns_request_failed"
    snap_keys = set()
    changes = []
    for r in snap.get("rrsets") or []:
        snap_keys.add(_rrset_key(r))
        changes.append({"name": r.get("name"), "type": r.get("type"), "ttl": r.get("ttl") or 3600,
                        "changetype": "REPLACE",
                        "records": [{"content": rec.get("content") or "", "disabled": bool(rec.get("disabled"))}
                                    for rec in (r.get("records") or [])]})
    for name, rtype in sorted(cur_keys - snap_keys):
        if rtype == "SOA":
            continue
        changes.append({"name": name, "type": rtype, "changetype": "DELETE", "records": []})
    pst, pdata = pdns_patch_rrsets(zone_id, changes)
    if pst not in (200, 204):
        return None, "rollback_patch_failed: %s" % str((pdata or {}).get("error", ""))[:200]
    return {"applied": len(changes), "deleted": len(cur_keys - snap_keys)}, None

# ---------------- Public API (unauthenticated, rate-limited, safe fields only) ----------------
# Read-only directory/catalog endpoints used by the mobile app and landing
# pages, plus captcha + registration (accounts are created only here; raw
# XMPP in-band registration stays disabled), and sticker-pack publishing.
_pub_rate = {}
_pub_rate_lock = threading.Lock()

def _rate_hit(bucket, ip, limit, window):
    now = time.time()
    key = (bucket, ip or "unknown")
    with _pub_rate_lock:
        lst = [t for t in _pub_rate.get(key, []) if now - t < window]
        lst.append(now)
        _pub_rate[key] = lst
        return len(lst) <= limit

ROLES_FILE = os.environ.get("ADMIN_ROLES_FILE", "/var/lib/hg-server-admin/roles.json")
STICKERS_DIR = os.environ.get("ADMIN_STICKERS_DIR", "/var/lib/hg-server-admin/stickers")
_sticker_lock = threading.Lock()
_STICKER_ID_RE = re.compile(r"^[a-z0-9]{6,32}$")
_USERNAME_RE = re.compile(r"^[a-z][a-z0-9_]{2,29}$")
_RESERVED_USERNAMES = {
    "admin", "administrator", "botfather", "support", "system", "root", "owner",
    "xmpp", "server", "official", "help", "test", "null", "webmaster", "postmaster",
    "haligali", "hydra", "moderator", "mod", "api", "users", "user", "channels",
    "channel", "groups", "group", "chat", "chats", "search", "catalog", "settings",
    "profile", "news", "info", "about", "login", "register", "home", "welcome",
    "security", "abuse", "service", "staff", "team", "mail", "press", "office",
}

def public_roles():
    try:
        with open(ROLES_FILE, "r", encoding="utf-8") as f:
            data = json.load(f)
        roles = data.get("roles") if isinstance(data, dict) else data
    except Exception:
        roles = []
    out = []
    for r in roles or []:
        if isinstance(r, dict) and r.get("jid") and r.get("role"):
            out.append({"role": str(r["role"])[:32], "jid": str(r["jid"]).lower()[:120]})
    return {"roles": out}

def _public_bot_entry(name, r):
    r = r or {}
    return {
        "name": name,
        "jid": name + "@" + DOMAIN,
        "username": name,
        "displayName": r.get("displayName") or r.get("display_name") or name,
        "owner": r.get("owner") or "",
        "system": name == "botfather",
        "featured": bool(r.get("featured")),
        "description": r.get("description") or "",
        "about": r.get("about_text") or r.get("about") or "",
        "commands": r.get("commands") or [],
        "created": r.get("created") or "",
    }

def public_bots():
    bots = bots_load()
    entries = [_public_bot_entry(name, bots[name]) for name in bots]
    if "botfather" not in bots:
        # System BotFather lives outside bots.json but is part of the catalog.
        entries.append(_public_bot_entry("botfather", {
            "owner": "system", "featured": True,
            "description": "Создаёт ботов Hydra, выдаёт токены и помогает управлять ими.",
        }))
    entries.sort(key=lambda e: (e["name"] != "botfather", e["name"]))
    return {"bots": entries}

def public_bot_avatar(name):
    if not BOT_NAME_RE.match(name or "") and name != "botfather":
        return None
    for ext, ctype in ((".png", "image/png"), (".jpg", "image/jpeg"),
                       (".jpeg", "image/jpeg"), (".webp", "image/webp")):
        path = "/opt/botfather/avatars/%s%s" % (name, ext)
        try:
            with open(path, "rb") as f:
                return f.read(), ctype
        except Exception:
            continue
    return None

def public_users(q):
    q = str(q or "").strip().lower().lstrip("@")
    if len(q) < 2:
        return {"users": []}
    out = []
    for raw in registered_users():
        local = str(raw or "").strip().lower().split("/")[0].split("@")[0]
        if local and q in local:
            out.append({"jid": local + "@" + DOMAIN, "username": local})
        if len(out) >= 50:
            break
    return {"users": out}

def public_rooms():
    rows = cached("rooms", 10, rooms)
    out = []
    for r in rows or []:
        if not r.get("public"):
            continue
        out.append({
            "name": r.get("name"), "title": r.get("title") or r.get("name"),
            "description": r.get("description") or "",
            "moderated": bool(r.get("moderated")),
            "occupants": r.get("occupants"),
            "membersOnly": bool(r.get("membersOnly")),
        })
    return {"rooms": out}

def _sticker_path(sid):
    if not _STICKER_ID_RE.match(sid or ""):
        return None
    return os.path.join(STICKERS_DIR, sid + ".json")

def _sticker_load(sid):
    path = _sticker_path(sid)
    if not path:
        return None
    try:
        with open(path, "r", encoding="utf-8") as f:
            return json.load(f)
    except Exception:
        return None

def _sticker_save(pack):
    os.makedirs(STICKERS_DIR, exist_ok=True)
    path = _sticker_path(pack.get("id") or "")
    if not path:
        return False
    tmp = path + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(pack, f, ensure_ascii=False)
    os.replace(tmp, path)
    return True

def public_sticker_list():
    out = []
    try:
        names = sorted(os.listdir(STICKERS_DIR))
    except Exception:
        names = []
    for fn in names:
        if not fn.endswith(".json"):
            continue
        pack = _sticker_load(fn[:-5])
        if pack:
            out.append({"id": pack.get("id"), "name": pack.get("name"),
                        "description": pack.get("description") or "",
                        "installs": int(pack.get("installs") or 0)})
    return {"stickers": out}

def public_sticker_publish(body):
    name = str(body.get("name") or "").strip()
    desc = str(body.get("description") or "").strip()
    items = body.get("items")
    if not name or len(name) > 120 or len(desc) > 500:
        return None, "bad_pack"
    if not isinstance(items, list) or not items or len(items) > 500:
        return None, "bad_pack"
    clean = []
    for it in items:
        if not isinstance(it, dict):
            return None, "bad_pack"
        entry = {}
        for k in ("type", "value", "url", "key", "mime", "name"):
            v = it.get(k)
            if v is None:
                continue
            if not isinstance(v, str) or len(v) > 2048:
                return None, "bad_pack"
            entry[k] = v
        if entry.get("type") and entry["type"] not in ("emoji", "image", "video"):
            return None, "bad_pack"
        if entry.get("url") and not entry["url"].startswith(("http://", "https://")):
            return None, "bad_pack"
        if not entry:
            return None, "bad_pack"
        clean.append(entry)
    alphabet = "abcdefghijklmnopqrstuvwxyz0123456789"
    with _sticker_lock:
        for _attempt in range(5):
            sid = "".join(secrets.choice(alphabet) for _i in range(12))
            if _sticker_load(sid) is None:
                break
        pack = {"id": sid, "name": name, "description": desc, "items": clean,
                "installs": 0, "created": int(time.time())}
        if not _sticker_save(pack):
            return None, "pack_failed"
    return pack, None

def public_sticker_install(sid):
    with _sticker_lock:
        pack = _sticker_load(sid)
        if not pack:
            return None
        pack["installs"] = int(pack.get("installs") or 0) + 1
        _sticker_save(pack)
        return pack["installs"]

# --- image captcha (PIL; deterministic slots so humans can read it easily) ---
_captcha_store = {}
_captcha_lock = threading.Lock()
CAPTCHA_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"

def _captcha_png(code):
    from PIL import Image, ImageDraw, ImageFont
    img = Image.new("RGB", (180, 64), (245, 245, 240))
    d = ImageDraw.Draw(img)
    _rand = secrets.SystemRandom()
    for _i in range(40):
        x, y = _rand.randrange(180), _rand.randrange(64)
        d.ellipse([x, y, x + 2, y + 2], fill=(190, 190, 200))
    for _i in range(3):
        x1, y1 = _rand.randrange(180), _rand.randrange(64)
        d.line([x1, y1, _rand.randrange(180), _rand.randrange(64)], fill=(200, 200, 210), width=1)
    font = None
    for path in ("/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf",
                 "/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf"):
        try:
            font = ImageFont.truetype(path, 30)
            break
        except Exception:
            continue
    if font is None:
        try:
            font = ImageFont.load_default(size=30)
        except TypeError:
            font = ImageFont.load_default()
    for i, ch in enumerate(code):
        d.text((14 + i * 32, 15 + _rand.randrange(3)), ch, fill=(25, 25, 35), font=font)
    buf = io.BytesIO()
    img.save(buf, format="PNG")
    return buf.getvalue()

def make_captcha(ip):
    code = "".join(secrets.choice(CAPTCHA_ALPHABET) for _i in range(5))
    cid = secrets.token_urlsafe(18)
    now = time.time()
    with _captcha_lock:
        for k in [k for k, v in _captcha_store.items() if v[1] < now]:
            _captcha_store.pop(k, None)
        _captcha_store[cid] = (code, now + 300)
    return cid, base64.b64encode(_captcha_png(code)).decode()

def verify_captcha(cid, code):
    with _captcha_lock:
        item = _captcha_store.pop(str(cid or ""), None)  # one-time use
    if not item or item[1] < time.time():
        return False
    return secrets.compare_digest(str(code or "").strip().upper(), item[0])

def register_public(body):
    """Returns (error_key_or_None, username). Mirrors the app's error keys."""
    user = str(body.get("username") or "").strip().lower().split("@")[0]
    password = body.get("password") or ""
    if not _USERNAME_RE.match(user) or user.endswith("_bot") or user in _RESERVED_USERNAMES:
        return "bad_username", user
    if not password or len(password) < 6 or len(password) > 256:
        return "bad_password", user
    if not verify_captcha(body.get("captcha_id"), body.get("captcha")):
        return "bad_captcha", user
    def _known_locals():
        return [str(u).strip().lower().split("/")[0].split("@")[0] for u in registered_users()]
    if user in _known_locals():
        return "login_taken", user
    ej(["register", user, DOMAIN, password], timeout=15)
    invalidate_caches()
    if user not in _known_locals():
        return "register_failed", user
    return None, user

# ---------------- Admin auth (single admin, no registration) ----------------
import secrets
import hashlib

ADMIN_USERNAME = os.environ.get("ADMIN_USERNAME", "admin").strip() or "admin"
ADMIN_ACCOUNTS_FILE = os.environ.get("ADMIN_ACCOUNTS_FILE", "/etc/hg-server-admin/admin-accounts.json").strip()
ADMIN_PASSWORD_FILE = os.environ.get("ADMIN_PASSWORD_FILE", "").strip()
ADMIN_PASSWORD = os.environ.get("ADMIN_PASSWORD", "")
SESSION_TTL = int(os.environ.get("ADMIN_SESSION_TTL", str(60 * 60 * 12)))
COOKIE_NAME = "hg_admin_session"
REQUIRE_SECURE_COOKIE = os.environ.get("ADMIN_COOKIE_SECURE", "0") == "1"
SERVE_STATIC = os.environ.get("SERVE_STATIC", "0") == "1"
STATIC_ROOT = os.path.dirname(os.path.abspath(__file__))
LOGIN_RATE_LIMIT = int(os.environ.get("ADMIN_LOGIN_RATE_LIMIT", "8"))
LOGIN_RATE_WINDOW = int(os.environ.get("ADMIN_LOGIN_RATE_WINDOW", "300"))

def _load_admin_password():
    global ADMIN_PASSWORD
    if ADMIN_PASSWORD_FILE:
        try:
            with open(ADMIN_PASSWORD_FILE, "r", encoding="utf-8") as f:
                pw = f.read().strip()
            if pw:
                ADMIN_PASSWORD = pw
        except Exception as e:
            print(json.dumps({"time": int(time.time()*1000), "admin_password_file_error": str(e)}, ensure_ascii=False), flush=True)

_sessions = {}
_pending_logins = {}
_login_attempts = {}
_auth_lock = threading.Lock()

# ---------------- Multi-admin accounts, roles, TOTP (P3.13) ----------------
# The built-in ADMIN_USERNAME/ADMIN_PASSWORD account always exists (role
# admin) so migrating can never lock the owner out. Additional accounts
# (viewer/operator/admin) live in ADMIN_ACCOUNTS_FILE (JSON, 600) with
# PBKDF2 password hashes; the built-in account may also carry a TOTP secret
# in that file. Roles: viewer = read-only (no exports/backups download),
# operator = operations except deletions, password resets and account
# management, admin = everything.
import hmac as _hmac

_ROLES = ("viewer", "operator", "admin")
_ADMIN_NAME_RE = re.compile(r"^[a-z0-9_.\-]{3,32}$")

def _load_admin_accounts():
    try:
        with open(ADMIN_ACCOUNTS_FILE, "r", encoding="utf-8") as f:
            data = json.load(f)
        users = data.get("users") if isinstance(data, dict) else None
        return users if isinstance(users, dict) else {}
    except Exception:
        return {}

def _save_admin_accounts(users):
    path = ADMIN_ACCOUNTS_FILE
    parent = os.path.dirname(path)
    if parent:
        os.makedirs(parent, exist_ok=True)
    tmp = path + ".tmp"
    fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w", encoding="utf-8") as f:
        json.dump({"users": users}, f, ensure_ascii=False, indent=2)
    os.replace(tmp, path)
    try:
        os.chmod(path, 0o600)
    except Exception:
        pass

def _hash_admin_pw(password):
    import base64 as _b64
    salt = secrets.token_bytes(16)
    iterations = 240000
    dk = hashlib.pbkdf2_hmac("sha256", str(password or "").encode(), salt, iterations)
    return "pbkdf2$%d$%s$%s" % (iterations, _b64.b64encode(salt).decode(), _b64.b64encode(dk).decode())

def _check_admin_pw(password, stored):
    try:
        import base64 as _b64
        algo, iterations, salt_b64, hash_b64 = str(stored).split("$", 3)
        if algo != "pbkdf2":
            return False
        dk = hashlib.pbkdf2_hmac("sha256", str(password or "").encode(),
                                 _b64.b64decode(salt_b64), int(iterations))
        return secrets.compare_digest(dk, _b64.b64decode(hash_b64))
    except Exception:
        return False

def _totp_code_for(secret_b32, counter):
    import base64 as _b64
    import struct
    s = str(secret_b32 or "").replace(" ", "").upper()
    s += "=" * (-len(s) % 8)
    key = _b64.b32decode(s)
    digest = _hmac.new(key, struct.pack(">Q", int(counter)), hashlib.sha1).digest()
    offset = digest[-1] & 0x0F
    value = struct.unpack(">I", digest[offset:offset + 4])[0] & 0x7FFFFFFF
    return "%06d" % (value % 1000000)

def _totp_verify(secret_b32, code, last_counter=-1):
    code = str(code or "").replace(" ", "").strip()
    if len(code) != 6 or not code.isdigit():
        return -1
    now_counter = int(time.time()) // 30
    for counter in (now_counter - 1, now_counter, now_counter + 1):
        if counter <= last_counter:
            continue
        try:
            if secrets.compare_digest(_totp_code_for(secret_b32, counter), code):
                return counter
        except Exception:
            return -1
    return -1

def _admin_account(username):
    """Resolve a login account or None. check(pw) verifies the password."""
    name = str(username or "").strip()
    if not name:
        return None
    users = _load_admin_accounts()
    entry = users.get(name)
    if not isinstance(entry, dict):
        entry = {}
    if _user_match(name):
        if not ADMIN_PASSWORD:
            return None
        return {
            "user": ADMIN_USERNAME, "role": "admin", "builtin": True,
            "check": lambda pw: _pw_match(pw, ADMIN_PASSWORD),
            "totp_secret": entry.get("totp_secret", ""),
            "totp_enabled": bool(entry.get("totp_enabled")),
            "totp_last": int(entry.get("totp_last_counter") or -1),
        }
    if name not in users:
        return None
    stored = entry.get("pw", "")
    role = entry.get("role") if entry.get("role") in _ROLES else "viewer"
    return {
        "user": name, "role": role, "builtin": False,
        "check": lambda pw, s=stored: _check_admin_pw(pw, s),
        "totp_secret": entry.get("totp_secret", ""),
        "totp_enabled": bool(entry.get("totp_enabled")),
        "totp_last": int(entry.get("totp_last_counter") or -1),
    }


def _pw_match(candidate, actual):
    if not actual:
        return False
    try:
        return secrets.compare_digest(str(candidate or ""), str(actual or ""))
    except Exception:
        return False


def _user_match(candidate):
    try:
        return secrets.compare_digest(str(candidate or "").strip(), ADMIN_USERNAME)
    except Exception:
        return False


def _cookie_token(header_value, name=COOKIE_NAME):
    if not header_value:
        return None
    for part in header_value.split(";"):
        k, _, v = part.strip().partition("=")
        if k == name:
            return urllib.parse.unquote(v.strip())
    return None


def _session(token):
    if not token:
        return None
    with _auth_lock:
        s = _sessions.get(token)
        if not s:
            return None
        if s.get("expires", 0) < time.time():
            _sessions.pop(token, None)
            return None
        return dict(s)


def _new_session(user, ip="", ua="", role="admin"):
    token = secrets.token_urlsafe(32)
    csrf = secrets.token_urlsafe(32)
    sid = secrets.token_hex(8)
    with _auth_lock:
        _sessions[token] = {
            "user": user,
            "role": role if role in _ROLES else "admin",
            "csrf": csrf,
            "expires": time.time() + SESSION_TTL,
            "created": time.time(),
            "ip": (ip or "")[:64],
            "ua": (ua or "")[:200],
            "sid": sid,
        }
    return token, csrf


def _drop_session(token):
    if not token:
        return
    with _auth_lock:
        _sessions.pop(token, None)


def _rate_limited(ip):
    now = time.time()
    key = ip or "unknown"
    with _auth_lock:
        attempts = [t for t in _login_attempts.get(key, []) if now - t < LOGIN_RATE_WINDOW]
        _login_attempts[key] = attempts
        if len(attempts) >= LOGIN_RATE_LIMIT:
            return True
    return False


def _record_attempt(ip):
    key = ip or "unknown"
    with _auth_lock:
        _login_attempts.setdefault(key, []).append(time.time())


def _record_audit(action, target):
    print(json.dumps({"time": int(time.time()*1000), "action": action, "target": target}, ensure_ascii=False), flush=True)


class Handler(BaseHTTPRequestHandler):
    timeout = 60  # drop connections that stall (slowloris)
    def log_message(self, fmt, *args): pass
    def send_json(self, obj, status=200):
        body = json.dumps(obj, ensure_ascii=False).encode()
        self.send_response(status); self.send_header("Content-Type","application/json; charset=utf-8")
        self.send_header("Cache-Control","no-store"); self.send_header("Content-Length",str(len(body))); self.end_headers(); self.wfile.write(body)

    def _csv_safe(self, v):
        s = str(v if v is not None else "")
        return "'" + s if s[:1] in ("=", "+", "-", "@", "\t", "\r") else s

    def send_csv_rows(self, filename, headers, rows):
        import csv, io
        buf = io.StringIO()
        buf.write("\ufeff")
        w = csv.writer(buf)
        w.writerow(headers)
        for r in rows:
            w.writerow([self._csv_safe(r.get(h, "")) for h in headers])
        body = buf.getvalue().encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "text/csv; charset=utf-8")
        self.send_header("Content-Disposition", 'attachment; filename="%s"' % filename)
        self.send_header("Cache-Control", "no-store")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers(); self.wfile.write(body)

    def send_csv(self, filename, rows):
        headers = ["id", "ts", "time", "action", "target", "user", "ip", "result", "details"]
        out = []
        for r in rows:
            ts = int(r.get("ts") or 0)
            out.append({
                "id": r.get("id", ""), "ts": ts,
                "time": time.strftime("%Y-%m-%d %H:%M:%S", time.localtime(ts / 1000)) if ts else "",
                "action": r.get("action", ""), "target": r.get("target", ""), "user": r.get("user", ""),
                "ip": r.get("ip", ""), "result": r.get("result", ""), "details": r.get("details", ""),
            })
        self.send_csv_rows(filename, headers, out)

    def send_prometheus(self):
        snap = cached("snapshot", 10, snapshot)
        st = cached("status", 30, status_snapshot, allow_stale=False)
        lines = []
        def add(name, value, help_text=None, typ="gauge", labels=None):
            if help_text:
                lines.append("# HELP %s %s" % (name, help_text))
                lines.append("# TYPE %s %s" % (name, typ))
            if labels:
                lab = ",".join('%s="%s"' % (k, str(v).replace('\\','\\\\').replace('"','\\"')) for k,v in labels.items())
                lines.append("%s{%s} %s" % (name, lab, value))
            else:
                lines.append("%s %s" % (name, value))
        # health
        add("ejabberd_admin_up", 1 if st.get("ok") else 0, "Admin/API health status (1=ok)", "gauge")
        comps = st.get("components") or {}
        for k,v in comps.items():
            if isinstance(v, dict) and "ok" in v:
                val = 1 if v.get("ok") else 0
                add("ejabberd_component_ok", val, "Component health (1=ok)", "gauge", {"component": k})
        # users/sessions/rooms
        cards = snap.get("cards") or {}
        add("ejabberd_users_registered", int(cards.get("users") or 0), "Registered users", "gauge")
        add("ejabberd_sessions_online", int(cards.get("online") or 0), "Online sessions", "gauge")
        add("ejabberd_muc_rooms_online", int(cards.get("muc") or 0), "Online MUC rooms", "gauge")
        xmpp = snap.get("xmpp") or {}
        add("ejabberd_mam_messages", int(xmpp.get("mamCount") or 0), "MAM messages total count (sum)", "gauge")
        add("ejabberd_offline_messages", int(xmpp.get("offline") or 0), "Offline messages queued", "gauge")
        add("ejabberd_muc_occupants", int(xmpp.get("mucOccupants") or 0), "MUC occupants total", "gauge")
        # system
        sysm = snap.get("system") or {}
        cpu = (sysm.get("cpu") or {}).get("percent")
        if cpu is not None: add("ejabberd_host_cpu_percent", cpu, "Host CPU percent", "gauge")
        mem = sysm.get("memory") or {}
        if mem.get("percent") is not None: add("ejabberd_host_memory_percent", mem.get("percent"), "Host memory percent", "gauge")
        if mem.get("used") is not None: add("ejabberd_host_memory_used_bytes", int(mem.get("used") or 0), "Host memory used bytes", "gauge")
        disk = sysm.get("disk") or {}
        if disk.get("percent") is not None: add("ejabberd_host_disk_percent", disk.get("percent"), "Host disk percent", "gauge")
        if disk.get("used") is not None: add("ejabberd_host_disk_used_bytes", int(disk.get("used") or 0), "Host disk used bytes", "gauge")
        if sysm.get("uptimeSeconds") is not None: add("ejabberd_host_uptime_seconds", int(sysm.get("uptimeSeconds") or 0), "Host uptime seconds", "gauge")
        net = sysm.get("net") or {}
        if net.get("rxBps") is not None: add("ejabberd_host_net_rx_bps", float(net.get("rxBps") or 0), "Host network RX bytes/sec", "gauge")
        if net.get("txBps") is not None: add("ejabberd_host_net_tx_bps", float(net.get("txBps") or 0), "Host network TX bytes/sec", "gauge")
        if net.get("rxBytes") is not None: add("ejabberd_host_net_rx_bytes_total", int(net.get("rxBytes") or 0), "Host network RX bytes total", "counter")
        if net.get("txBytes") is not None: add("ejabberd_host_net_tx_bytes_total", int(net.get("txBytes") or 0), "Host network TX bytes total", "counter")
        bkp = snap.get("backups") or {}
        if bkp.get("count") is not None: add("ejabberd_backups_count", int(bkp.get("count") or 0), "Backup files count", "gauge")
        if bkp.get("totalSize") is not None: add("ejabberd_backups_total_bytes", int(bkp.get("totalSize") or 0), "Backup files total size bytes", "gauge")
        if bkp.get("lastAgeSec") is not None: add("ejabberd_backup_last_age_seconds", int(bkp.get("lastAgeSec") or 0), "Seconds since last backup", "gauge")
        # cert
        tls = comps.get("tls") or {}
        if tls.get("daysLeft") is not None:
            add("ejabberd_tls_cert_days_left", int(tls.get("daysLeft") or 0), "TLS certificate days left", "gauge")
        body = ("\n".join(lines) + "\n").encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "text/plain; version=0.0.4; charset=utf-8")
        self.send_header("Cache-Control", "no-store")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers(); self.wfile.write(body)

    def client_ip(self):
        # X-Forwarded-For may be spoofed by the client. The rightmost entry is
        # the one added by the closest proxy (Caddy), so it is the trustworthy one.
        xff = (self.headers.get("X-Forwarded-For") or "").strip()
        if xff:
            entries = [x.strip() for x in xff.split(",") if x.strip()]
            if entries:
                return entries[-1]
        return self.client_address[0] if self.client_address else ""
    def _auth_session(self):
        token = _cookie_token(self.headers.get("Cookie"), COOKIE_NAME)
        return token, _session(token)

    def _reject_unauthorized(self):
        self.send_json({"error": "unauthorized"}, 401)

    def _check_auth(self, method, path):
        """Return True if request is allowed. Handles /api/login, /api/session, /api/health publicly."""
        if not path.startswith("/api/"):
            return True
        public = {"/api/health", "/api/login", "/api/session", "/api/caddy/ask", "/api/auth/captcha"}
        if path in public and method == "GET":
            return True
        if method == "GET" and path.startswith("/api/public/"):
            return True
        if path in ("/api/login", "/api/login/totp") and method == "POST":
            return True
        if path == "/api/auth/register" and method == "POST":
            return True
        if method == "POST" and (path == "/api/public/stickers"
                                 or re.fullmatch(r"/api/public/stickers/[a-z0-9]{6,32}/install", path)):
            return True
        _token, sess = self._auth_session()
        if not sess:
            self._reject_unauthorized()
            return False
        # Role gate (P3.13): viewer read-only, operator no deletions /
        # password resets / account management, accounts admin-only.
        _role = sess.get("role") or "admin"
        if _role not in _ROLES:
            _role = "admin"
        _sensitive_get = (path in ("/api/admin/sessions", "/api/audit",
                                   "/api/backups/download")
                          or path.startswith("/api/export/"))
        if _role == "viewer" and (method != "GET" or _sensitive_get):
            self.send_json({"error": "forbidden_role"}, 403)
            return False
        if path.startswith("/api/admin/accounts") and _role != "admin":
            self.send_json({"error": "forbidden_role"}, 403)
            return False
        _admin_only_post = ("/api/backup/restore", "/api/announce",
                            "/api/rooms/maintenance/destroy-empty",
                            "/api/rooms/maintenance/destroy-unused")
        if method == "POST" and path in _admin_only_post and _role != "admin":
            self.send_json({"error": "forbidden_role"}, 403)
            return False
        if method == "POST" and path.endswith("/rollback") and "/history/" in path and _role != "admin":
            self.send_json({"error": "forbidden_role"}, 403)
            return False
        if _role == "operator":
            _parts = [p for p in path.split("/") if p]
            _is_pw_change = (len(_parts) == 4 and _parts[0] == "api"
                             and _parts[1] == "users" and _parts[3] == "password")
            if method == "DELETE" or _is_pw_change:
                self.send_json({"error": "forbidden_role"}, 403)
                return False
        if method in ("POST", "DELETE", "PUT", "PATCH"):
            csrf_header = (self.headers.get("X-CSRF-Token") or "").strip()
            expected = sess.get("csrf") or ""
            try:
                ok = secrets.compare_digest(csrf_header, expected)
            except Exception:
                ok = False
            if not ok:
                self.audit("auth.csrf_failed", path, result="failed", details="bad_csrf")
                self.send_json({"error": "csrf_failed"}, 403)
                return False
            # Origin check when provided
            origin = self.headers.get("Origin")
            host = self.headers.get("Host")
            if origin and host:
                try:
                    o = urllib.parse.urlparse(origin)
                    if o.netloc and o.netloc != host:
                        self.send_json({"error": "bad_origin"}, 403)
                        return False
                except Exception:
                    pass
        return True

    def _set_session_cookie(self, token, max_age):
        parts = [f"{COOKIE_NAME}={urllib.parse.quote(token)}", "Path=/", "HttpOnly", "SameSite=Strict", f"Max-Age={int(max_age)}"]
        if REQUIRE_SECURE_COOKIE:
            parts.append("Secure")
        return "; ".join(parts)

    def serve_static(self, path):
        if not SERVE_STATIC:
            return self.send_json({"error": "not_found", "path": path}, 404)
        rel = urllib.parse.unquote(path).lstrip("/")
        if not rel or rel.endswith("/"):
            rel += "index.html"
        base = os.path.realpath(STATIC_ROOT)
        target = os.path.realpath(os.path.join(base, rel))
        if target != base and not target.startswith(base + os.sep):
            return self.send_json({"error": "forbidden"}, 403)
        if os.path.isdir(target):
            target = os.path.join(target, "index.html")
        if not os.path.isfile(target):
            return self.send_json({"error": "not_found", "path": path}, 404)
        ctype = "text/html; charset=utf-8"
        if target.endswith(".css"): ctype = "text/css; charset=utf-8"
        elif target.endswith(".js"): ctype = "application/javascript; charset=utf-8"
        elif target.endswith(".json"): ctype = "application/json; charset=utf-8"
        elif target.endswith(".png"): ctype = "image/png"
        elif target.endswith(".jpg") or target.endswith(".jpeg"): ctype = "image/jpeg"
        elif target.endswith(".svg"): ctype = "image/svg+xml"
        with open(target, "rb") as f: body = f.read()
        self.send_response(200); self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body))); self.send_header("Cache-Control", "no-store"); self.end_headers(); self.wfile.write(body)

    def do_GET(self):
        parsed = urllib.parse.urlparse(self.path)
        path = parsed.path.rstrip("/") or "/"
        try:
            if not self._check_auth("GET", path):
                return
            if path == "/api/session":
                _token, sess = self._auth_session()
                if not sess:
                    return self.send_json({"authenticated": False})
                return self.send_json({"authenticated": True, "user": sess.get("user"), "role": sess.get("role") or "admin", "csrfToken": sess.get("csrf")})
            if path == "/api/dashboard": self.send_json(cached("snapshot", 10, snapshot))
            elif path == "/api/dashboard/history":
                qs = urllib.parse.parse_qs(parsed.query)
                rk = ((qs.get("range") or ["1h"])[0] or "1h").strip()
                self.send_json(history(rk))
            elif path == "/api/users":
                qs = urllib.parse.parse_qs(parsed.query)
                def _q(name, default=""):
                    return (qs.get(name) or [default])[0]
                fmt = (_q("format") or "").strip().lower()
                try:
                    page = int(_q("page", "1") or 1)
                    limit = int(_q("limit", "10000" if fmt == "csv" else "50") or 50)
                except ValueError:
                    page, limit = 1, 50
                if fmt == "csv":
                    page, limit = 1, 50000
                args = dict(
                    q=(_q("q") or "").strip()[:100],
                    status=(_q("status") or "all").strip().lower(),
                    sort=(_q("sort") or "jid").strip().lower(),
                    direction=(_q("dir") or "asc").strip().lower(),
                    page=page,
                    limit=limit,
                )
                data = users_snapshot(**args)
                if fmt == "csv":
                    rows = []
                    for r in data.get("items", []):
                        rows.append({"jid": r.get("jid",""), "localpart": r.get("localpart",""), "host": r.get("host",""),
                                     "online": "yes" if r.get("online") else "no", "sessions": r.get("sessions",0),
                                     "banned": "yes" if r.get("banned") else "no", "role": r.get("role","")})
                    return self.send_csv_rows("users-" + time.strftime("%Y%m%d-%H%M%S") + ".csv",
                                              ["jid","localpart","host","online","sessions","banned","role"], rows)
                self.send_json(data)
            elif path.startswith("/api/users/") and path.endswith("/card"):
                localpart = urllib.parse.unquote(path[len("/api/users/"):-len("/card")].strip("/"))
                if not valid_localpart(localpart):
                    return self.send_json({"error": "bad_localpart"}, 400)
                self.send_json(user_card(localpart))
            elif path == "/api/rooms": self.send_json(cached("rooms", 10, rooms))
            elif path == "/api/rooms/maintenance":
                _qs = urllib.parse.parse_qs(parsed.query)
                self.send_json(rooms_maintenance((_qs.get("days") or ["90"])[0]))
            elif path.startswith("/api/rooms/") and len(path.split("/")) == 4:
                room = urllib.parse.unquote(path.split("/")[3]).strip().lower()
                if not safe_name(room):
                    return self.send_json({"error":"bad_room_name"},400)
                self.send_json(room_detail(room))
            elif path == "/api/bans": self.send_json(cached("bans", 10, bans_snapshot))
            elif path == "/api/reports":
                qs = urllib.parse.parse_qs(parsed.query)
                def _rq(name, default=""):
                    return (qs.get(name) or [default])[0]
                try:
                    _limit = int(_rq("limit", "100") or 100)
                    _offset = int(_rq("offset", "0") or 0)
                except ValueError:
                    _limit, _offset = 100, 0
                self.send_json(reports_snapshot(
                    status=(_rq("status", "new") or "new").strip().lower(),
                    q=(_rq("q", "") or "")[:100], limit=_limit, offset=_offset))
            elif path == "/api/backups":
                self.send_json(list_backups())
            elif path == "/api/backups/download":
                qs = urllib.parse.parse_qs(parsed.query)
                name = safe_backup_name((qs.get("name") or [""])[0])
                if not name:
                    return self.send_json({"error":"bad_name"},400)
                full = os.path.join(BACKUP_DIR, name)
                if not os.path.isfile(full):
                    return self.send_json({"error":"not_found"},404)
                with open(full, "rb") as f: body = f.read()
                ctype = "application/json; charset=utf-8" if name.endswith('.json') else "application/octet-stream"
                self.send_response(200)
                self.send_header("Content-Type", ctype)
                self.send_header("Content-Disposition", 'attachment; filename="%s"' % name)
                self.send_header("Content-Length", str(len(body)))
                self.send_header("Cache-Control", "no-store")
                self.end_headers(); self.wfile.write(body)
                return
            elif path == "/api/export/users":
                qs = urllib.parse.parse_qs(parsed.query)
                fmt = ((qs.get("format") or ["json"])[0] or "json").lower()
                rows = cached("users", 10, user_rows)
                if fmt == "csv":
                    return self.send_csv_rows("users-export-" + time.strftime("%Y%m%d-%H%M%S") + ".csv",
                                              ["jid","localpart","host","online","sessions","banned","role"],
                                              [{**r, "online":"yes" if r.get("online") else "no", "banned":"yes" if r.get("banned") else "no"} for r in rows])
                self.send_json({"items": rows, "total": len(rows)})
            elif path == "/api/export/rooms":
                rows = cached("rooms", 10, rooms)
                self.send_json({"items": rows, "total": len(rows)})
            elif path == "/api/export/acl":
                self.send_json(cached("acl", 120, acl_snapshot))
            elif path == "/api/sessions": self.send_json(cached("sessions", 5, connected_sessions))
            elif path == "/api/messages": self.send_json(cached("messages", 15, messages_snapshot))
            elif path == "/api/mam": self.send_json(cached("messages", 15, messages_snapshot))
            elif path == "/api/offline": self.send_json(cached("messages", 15, messages_snapshot))
            elif path == "/api/vhosts": self.send_json(cached("vhosts", 30, vhost_rows))
            elif path == "/api/modules": self.send_json(cached("modules", 300, modules_snapshot))
            elif path == "/api/modules/builtin": self.send_json(cached("modules-builtin", 300, builtin_modules_snapshot))
            elif path == "/api/ejabberd/update-list":
                _mods = [m for m in lines(ej(["update_list"], timeout=20)) if m]
                self.send_json({"items": _mods[:200], "count": len(_mods)})
            elif path == "/api/certificates": self.send_json(cached("certificates", 60, ejabberd_certificates))
            elif path == "/api/logs":
                qs = urllib.parse.parse_qs(parsed.query)
                def _q(name, default=""):
                    return (qs.get(name) or [default])[0]
                try:
                    n = int(_q("lines", "200") or 200)
                except ValueError:
                    n = 200
                data = logs_snapshot(lines_count=n, q=_q("q", ""), level_filter=_q("level", ""), file_name=_q("file", "ejabberd.log"))
                if (_q("format") or "").strip().lower() == "text":
                    body = ("\n".join(data.get("lines", [])) + "\n").encode("utf-8", errors="replace")
                    self.send_response(200)
                    self.send_header("Content-Type", "text/plain; charset=utf-8")
                    self.send_header("Content-Disposition", 'attachment; filename="%s"' % data.get("file", "ejabberd.log"))
                    self.send_header("Content-Length", str(len(body)))
                    self.send_header("Cache-Control", "no-store")
                    self.end_headers(); self.wfile.write(body)
                    return
                self.send_json(data)
            elif path == "/api/settings": self.send_json(cached("settings", 30, settings_snapshot))
            elif path == "/api/acl": self.send_json(cached("acl", 120, acl_snapshot))
            elif path == "/api/bots": self.send_json(bots_snapshot())
            elif path == "/api/caddy/ask":
                qs = urllib.parse.parse_qs(parsed.query)
                domain = (qs.get("domain") or [""])[0]
                if _caddy_ask_ok(domain):
                    self.send_json({})
                else:
                    self.send_json({"error": "ask_denied"}, 404)
            elif path == "/api/auth/captcha":
                if not _rate_hit("captcha", self.client_ip(), 60, 3600):
                    return self.send_json({"error": "rate_limited"}, 429)
                try:
                    cid, image_b64 = make_captcha(self.client_ip())
                except Exception as e:
                    return self.send_json({"error": "captcha_failed", "details": str(e)[:200]}, 500)
                self.send_json({"id": cid, "image": image_b64})
            elif path.startswith("/api/public/"):
                if not _rate_hit("public_read", self.client_ip(), 300, 60):
                    return self.send_json({"error": "rate_limited"}, 429)
                rest = path[len("/api/public/"):]
                if rest == "roles":
                    self.send_json(public_roles())
                elif rest == "bots":
                    self.send_json(public_bots())
                elif rest.startswith("bots/") and rest.endswith("/avatar"):
                    bot_name = urllib.parse.unquote(rest[len("bots/"):-len("/avatar")])
                    got = public_bot_avatar(bot_name)
                    if not got:
                        return self.send_json({"error": "not_found"}, 404)
                    data_bytes, ctype = got
                    self.send_response(200)
                    self.send_header("Content-Type", ctype)
                    self.send_header("Cache-Control", "public, max-age=3600")
                    self.send_header("Content-Length", str(len(data_bytes)))
                    self.end_headers(); self.wfile.write(data_bytes)
                elif rest.startswith("bots/"):
                    bot_name = urllib.parse.unquote(rest[len("bots/"):])
                    entry = next((b for b in public_bots()["bots"] if b["name"] == bot_name), None)
                    if entry is None:
                        return self.send_json({"error": "not_found"}, 404)
                    self.send_json({"bot": entry})
                elif rest == "users":
                    qs = urllib.parse.parse_qs(parsed.query)
                    self.send_json(public_users((qs.get("q") or [""])[0]))
                elif rest == "rooms":
                    self.send_json(public_rooms())
                elif rest == "stickers":
                    self.send_json(public_sticker_list())
                elif rest.startswith("stickers/"):
                    sid = urllib.parse.unquote(rest[len("stickers/"):])
                    pack = _sticker_load(sid)
                    if pack is None:
                        return self.send_json({"error": "not_found"}, 404)
                    self.send_json(pack)
                else:
                    self.send_json({"error": "not_found"}, 404)
            elif path == "/api/powerdns/status": self.send_json(pdns_status())
            elif path == "/api/powerdns/health": self.send_json(pdns_health())
            elif path == "/api/powerdns/watcher/status": self.send_json(dns_watcher_status())
            elif path == "/api/announce/motd": self.send_json(announce_motd())
            elif path == "/api/powerdns/zones":
                st, data = pdns_zones()
                if st != 200:
                    self.send_json({"error": "powerdns_request_failed", "details": str((data or {}).get("error", ""))[:300]}, 502)
                else:
                    self.send_json(data)
            elif path.startswith("/api/powerdns/zones/") and path.endswith("/bind"):
                _bzone = urllib.parse.unquote(path[len("/api/powerdns/zones/"):-len("/bind")])
                try:
                    _st, _data = pdns_zone(_bzone)
                except ValueError as e:
                    return self.send_json({"error": str(e)}, 400)
                if _st == 404:
                    return self.send_json({"error": "zone_not_found"}, 404)
                if _st != 200:
                    return self.send_json({"error": "powerdns_request_failed", "details": str((_data or {}).get("error", ""))[:300]}, 502)
                _zname = _data.get("name") or _bzone
                _lines = ["; Hydra panel zone export (BIND format)",
                          "; zone: %s serial: %s" % (_zname, _data.get("serial")),
                          "$ORIGIN %s" % _zname, ""]
                _rrs = sorted(_data.get("rrsets") or [],
                              key=lambda r: (0 if r.get("type") == "SOA" else 1 if r.get("type") == "NS" else 2,
                                             r.get("name") or "", r.get("type") or ""))
                for _rr in _rrs:
                    for _rec in _rr.get("records") or []:
                        _lines.append("%s\t%s\tIN\t%s\t%s" % (_rr.get("name") or "", _rr.get("ttl") or 3600,
                                                              _rr.get("type") or "", _rec.get("content") or ""))
                _body = ("\n".join(_lines) + "\n").encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "text/plain; charset=utf-8")
                self.send_header("Content-Disposition", "attachment; filename=\"%s.zone\"" % _zname.rstrip(".").replace("/", "_"))
                self.send_header("Content-Length", str(len(_body)))
                self.end_headers(); self.wfile.write(_body)
            elif path.startswith("/api/powerdns/zones/") and "/history" in path:
                _rest = urllib.parse.unquote(path[len("/api/powerdns/zones/"):])
                _segs = [s for s in _rest.split("/") if s]
                if len(_segs) == 2 and _segs[1] == "history":
                    self.send_json(dns_history_list(_segs[0]))
                elif len(_segs) == 3 and _segs[1] == "history":
                    _snap = dns_history_load(_segs[0], _segs[2])
                    if not _snap:
                        return self.send_json({"error": "snapshot_not_found"}, 404)
                    self.send_json({"id": _segs[2], "zone": _snap.get("zone"), "ts": _snap.get("ts"),
                                    "actor": _snap.get("actor"), "action": _snap.get("action"),
                                    "serial": _snap.get("serial"), "rrsets": _snap.get("rrsets") or [],
                                    "diff": dns_history_diff(_segs[0], _snap)})
                else:
                    self.send_json({"error": "not_found"}, 404)
            elif path.startswith("/api/powerdns/zones/"):
                zone_name = urllib.parse.unquote(path[len("/api/powerdns/zones/"):])
                try:
                    st, data = pdns_zone(zone_name)
                except ValueError as e:
                    return self.send_json({"error": str(e)}, 400)
                if st == 404:
                    return self.send_json({"error": "zone_not_found"}, 404)
                if st != 200:
                    return self.send_json({"error": "powerdns_request_failed", "details": str((data or {}).get("error", ""))[:300]}, 502)
                _all_rrsets = data.get("rrsets") or []
                _zqs = urllib.parse.parse_qs(parsed.query)
                _q = str((_zqs.get("q") or [""])[0]).strip().lower()
                _rtype = str((_zqs.get("type") or [""])[0]).strip().upper()
                try:
                    _offset = max(0, int((_zqs.get("offset") or ["0"])[0] or 0))
                except Exception:
                    _offset = 0
                try:
                    _limit_raw = str((_zqs.get("limit") or [""])[0]).strip()
                    _limit = max(1, min(500, int(_limit_raw))) if _limit_raw else 0
                except Exception:
                    _limit = 0
                def _rr_matches(rr):
                    if _rtype and str(rr.get("type") or "").upper() != _rtype:
                        return False
                    if _q:
                        hay = ((rr.get("name") or "") + " " + (rr.get("type") or "") + " " +
                               " ".join(str(r.get("content") or "") for r in (rr.get("records") or []))).lower()
                        if _q not in hay:
                            return False
                    return True
                _filtered = [rr for rr in _all_rrsets if _rr_matches(rr)]
                _type_counts = {}
                for rr in _all_rrsets:
                    _t = str(rr.get("type") or "?").upper()
                    _type_counts[_t] = _type_counts.get(_t, 0) + 1
                _page = _filtered[_offset:_offset + _limit] if _limit else _filtered[_offset:]
                self.send_json({"id": data.get("id"), "name": data.get("name"), "kind": data.get("kind"),
                                "serial": data.get("serial"), "dnssec": bool(data.get("dnssec")),
                                "rrsets": _page, "totalRrsets": len(_filtered),
                                "totalAllRrsets": len(_all_rrsets), "offset": _offset,
                                "limit": _limit or None, "typeCounts": _type_counts,
                                "q": _q, "type": _rtype})
            elif path == "/api/warm": self.send_json(warm_status())
            elif path == "/api/alerts/status": self.send_json(alerts_status())
            elif path == "/api/alerts/history":
                _qs = urllib.parse.parse_qs(parsed.query)
                try: _lim = int((_qs.get("limit") or ["50"])[0])
                except Exception: _lim = 50
                try: _off = int((_qs.get("offset") or ["0"])[0])
                except Exception: _off = 0
                self.send_json(alerts_history(_lim, _off))
            elif path == "/api/admin/accounts":
                users = _load_admin_accounts()
                builtin_ent = users.get(ADMIN_USERNAME)
                items = [{"user": ADMIN_USERNAME, "role": "admin", "builtin": True,
                          "totpEnabled": bool(isinstance(builtin_ent, dict) and builtin_ent.get("totp_enabled")),
                          "created": None}]
                for _name in sorted(users.keys()):
                    if _name == ADMIN_USERNAME:
                        continue
                    _ent = users.get(_name)
                    if not isinstance(_ent, dict):
                        continue
                    items.append({
                        "user": _name,
                        "role": _ent.get("role") if _ent.get("role") in _ROLES else "viewer",
                        "builtin": False,
                        "totpEnabled": bool(_ent.get("totp_enabled")),
                        "created": _ent.get("created"),
                    })
                self.send_json({"items": items, "total": len(items)})
            elif path == "/api/admin/sessions":
                token, sess = self._auth_session()
                now = time.time()
                with _auth_lock:
                    items = []
                    for t,s in list(_sessions.items()):
                        if s.get("expires",0) < now:
                            _sessions.pop(t, None); continue
                        items.append({
                            "sid": s.get("sid") or "",
                            "user": s.get("user") or "",
                            "role": s.get("role") or "admin",
                            "ip": s.get("ip") or "",
                            "ua": s.get("ua") or "",
                            "created": int((s.get("created") or 0) * 1000),
                            "expires": int((s.get("expires") or 0) * 1000),
                            "current": t == token,
                        })
                if (sess.get("role") or "admin") != "admin":
                    _me = sess.get("user") or ""
                    items = [x for x in items if x.get("user") == _me]
                items.sort(key=lambda x: x.get("created") or 0, reverse=True)
                self.send_json({"items": items, "total": len(items)})
            elif path == "/api/metrics":
                return self.send_prometheus()
            elif path == "/api/status": self.send_json(cached("status", 30, status_snapshot, allow_stale=False))
            elif path == "/api/audit":
                qs = urllib.parse.parse_qs(parsed.query)
                def _p(name, default=""):
                    return (qs.get(name) or [default])[0]
                fmt = (_p("format") or "").strip().lower()
                try:
                    limit = int(_p("limit", "10000" if fmt == "csv" else "100"))
                    offset = int(_p("offset", "0"))
                except ValueError:
                    limit, offset = (10000 if fmt == "csv" else 100), 0
                limit = max(1, min(50000 if fmt == "csv" else 500, limit))
                offset = max(0, offset)
                since = (_p("since") or "").strip()
                since_ms = None
                if since:
                    try:
                        v = float(since)
                        since_ms = int(v) if v >= 10**12 else int(v * 1000)
                    except ValueError:
                        since_ms = None
                data = audit_query(limit=limit, offset=offset, q=(_p("q") or "").strip()[:100],
                                   result=(_p("result") or "").strip()[:20],
                                   action=(_p("action") or "").strip()[:60], since_ms=since_ms)
                if fmt == "csv":
                    return self.send_csv("audit-" + time.strftime("%Y%m%d-%H%M%S") + ".csv", data["items"])
                self.send_json(data)
            elif path == "/api/health":
                st = cached("status", 30, status_snapshot, allow_stale=False)
                self.send_json({"ok": bool(st.get("ok")), "checkedAt": st.get("checkedAt"), "problems": len(st.get("problems") or [])})
            elif path.startswith("/api/"): self.send_json({"error":"not_found","path":path},404)
            elif SERVE_STATIC: self.serve_static(path)
            else: self.send_json({"error":"not_found","path":path},404)
        except Exception as e: self.send_json({"error": str(e)},500)

    def read_json(self):
        n = int(self.headers.get("Content-Length", "0") or "0")
        if n < 0 or n > MAX_JSON_BODY:
            raise ValueError("body_too_large")
        try:
            raw = self.rfile.read(n) if n > 0 else b""
            return json.loads(raw.decode("utf-8") or "{}")
        except Exception:
            return {}

    def audit(self, action, target="", result="ok", details="", user=None):
        ip = self.client_ip()
        if user is None:
            _token, sess = self._auth_session()
            user = (sess or {}).get("user") or ""
        audit_write(action, target, result, ip, user, details)
        print(json.dumps({"time": int(time.time()*1000), "action": action, "target": target,
                          "ip": ip, "user": user, "result": result}, ensure_ascii=False), flush=True)
        try:
            alert_panel_action(action, target, result, details)
        except Exception:
            pass

    def do_POST(self):
        parsed = urllib.parse.urlparse(self.path); path = parsed.path.rstrip("/")
        try:
            body = self.read_json()
        except ValueError:
            return self.send_json({"error": "body_too_large"}, 413)
        try:
            if path == "/api/login":
                ip = self.client_ip()
                username = (body.get("username") or body.get("user") or "").strip()
                password = body.get("password") or ""
                if _rate_limited(ip):
                    self.audit("admin.login_blocked", username[:32], result="failed", details="rate_limited", user=username[:120])
                    try: alert_failed_login_burst(ip, username[:32])
                    except Exception: pass
                    return self.send_json({"error": "rate_limited"}, 429)
                _record_attempt(ip)
                if not ADMIN_PASSWORD and not _load_admin_accounts():
                    self.audit("admin.login_failed", username[:32], result="failed", details="admin_password_not_set", user=username[:120])
                    return self.send_json({"error": "admin_password_not_set"}, 503)
                account = _admin_account(username)
                if account is not None and account["check"](password):
                    if account["totp_enabled"] and account["totp_secret"]:
                        pending = secrets.token_urlsafe(32)
                        with _auth_lock:
                            _pending_logins[pending] = {
                                "user": account["user"], "role": account["role"],
                                "expires": time.time() + 300,
                            }
                        self.audit("admin.login_totp_pending", account["user"], user=account["user"])
                        return self.send_json({"ok": False, "totpRequired": True, "pendingToken": pending})
                    token, csrf = _new_session(account["user"], ip=ip, ua=self.headers.get("User-Agent", ""), role=account["role"])
                    body = json.dumps({"ok": True, "user": account["user"], "role": account["role"], "csrfToken": csrf}, ensure_ascii=False).encode()
                    self.send_response(200); self.send_header("Content-Type","application/json; charset=utf-8")
                    self.send_header("Cache-Control","no-store"); self.send_header("Content-Length",str(len(body)))
                    self.send_header("Set-Cookie", self._set_session_cookie(token, SESSION_TTL)); self.end_headers(); self.wfile.write(body)
                    self.audit("admin.login", account["user"], user=account["user"]); return
                self.audit("admin.login_failed", username[:32], result="failed", details="invalid_credentials", user=username[:120])
                return self.send_json({"error": "invalid_credentials"}, 401)
            if path == "/api/login/totp":
                ip = self.client_ip()
                pending_token = str(body.get("pendingToken") or "")
                code = str(body.get("code") or "")
                if _rate_limited(ip):
                    self.audit("admin.login_blocked", "", result="failed", details="rate_limited_totp")
                    return self.send_json({"error": "rate_limited"}, 429)
                _record_attempt(ip)
                with _auth_lock:
                    pend = _pending_logins.pop(pending_token, None) if pending_token else None
                if not pend or pend.get("expires", 0) < time.time():
                    return self.send_json({"error": "totp_expired"}, 401)
                account = _admin_account(pend.get("user") or "")
                if account is None or not account["totp_enabled"] or not account["totp_secret"]:
                    return self.send_json({"error": "totp_unavailable"}, 403)
                counter = _totp_verify(account["totp_secret"], code, account["totp_last"])
                if counter < 0:
                    self.audit("admin.login_totp_failed", account["user"], result="failed", user=account["user"])
                    return self.send_json({"error": "invalid_totp"}, 401)
                try:
                    users = _load_admin_accounts()
                    ent = users.get(account["user"])
                    if not isinstance(ent, dict):
                        ent = {}
                    ent["totp_last_counter"] = counter
                    users[account["user"]] = ent
                    _save_admin_accounts(users)
                except Exception:
                    pass
                token, csrf = _new_session(account["user"], ip=ip, ua=self.headers.get("User-Agent", ""), role=account["role"])
                body = json.dumps({"ok": True, "user": account["user"], "role": account["role"], "csrfToken": csrf}, ensure_ascii=False).encode()
                self.send_response(200); self.send_header("Content-Type","application/json; charset=utf-8")
                self.send_header("Cache-Control","no-store"); self.send_header("Content-Length",str(len(body)))
                self.send_header("Set-Cookie", self._set_session_cookie(token, SESSION_TTL)); self.end_headers(); self.wfile.write(body)
                self.audit("admin.login", account["user"], user=account["user"]); return
            if path == "/api/logout":
                token, _sess = self._auth_session()
                self.audit("admin.logout", (_sess or {}).get("user") or "", user=(_sess or {}).get("user") or "")
                _drop_session(token)
                body = json.dumps({"ok": True}).encode()
                self.send_response(200); self.send_header("Content-Type","application/json; charset=utf-8")
                self.send_header("Cache-Control","no-store"); self.send_header("Content-Length",str(len(body)))
                self.send_header("Set-Cookie", self._set_session_cookie("", 0)); self.end_headers(); self.wfile.write(body); return
            if not self._check_auth("POST", path):
                return
            if path == "/api/auth/register":
                if not _rate_hit("register", self.client_ip(), 5, 3600):
                    return self.send_json({"error": "rate_limited"}, 429)
                err_key, reg_user = register_public(body)
                if err_key:
                    code = 409 if err_key == "login_taken" else (429 if err_key == "rate_limited" else 400)
                    return self.send_json({"error": err_key}, code)
                self.audit("user.register_public", reg_user)
                return self.send_json({"ok": True, "username": reg_user})
            if path == "/api/public/stickers":
                if not _rate_hit("sticker_publish", self.client_ip(), 20, 3600):
                    return self.send_json({"error": "rate_limited"}, 429)
                pack, pack_err = public_sticker_publish(body)
                if pack_err:
                    return self.send_json({"error": pack_err}, 400)
                return self.send_json({"id": pack["id"], "installs": 0, "description": pack.get("description") or ""})
            _sticker_install_match = re.fullmatch(r"/api/public/stickers/([a-z0-9]{6,32})/install", path)
            if _sticker_install_match:
                if not _rate_hit("sticker_install", self.client_ip(), 120, 3600):
                    return self.send_json({"error": "rate_limited"}, 429)
                n_installs = public_sticker_install(_sticker_install_match.group(1))
                if n_installs is None:
                    return self.send_json({"error": "not_found"}, 404)
                return self.send_json({"installs": n_installs})
            invalidate_caches()
            _report_parts = [x for x in path.split("/") if x]
            if len(_report_parts) == 4 and _report_parts[:2] == ["api", "reports"] and _report_parts[3] == "status":
                report_id = urllib.parse.unquote(_report_parts[2])
                try:
                    item = set_report_status(report_id, body.get("status") or "")
                except ValueError as e:
                    return self.send_json({"error": str(e)}, 400 if str(e) == "bad_status" else 404)
                self.audit("report.status", report_id, details="status=" + item["status"])
                return self.send_json({"ok": True, "report": item})
            # Admin accounts (admin role only, enforced in _check_auth)
            _acct_parts = [x for x in path.split("/") if x]
            if path == "/api/admin/accounts":
                _name = str(body.get("username") or "").strip().lower()
                _role = str(body.get("role") or "viewer").strip().lower()
                _pw = str(body.get("password") or "")
                if not _ADMIN_NAME_RE.match(_name):
                    return self.send_json({"error": "bad_username"}, 400)
                if _role not in _ROLES:
                    return self.send_json({"error": "bad_role"}, 400)
                if len(_pw) < 8:
                    return self.send_json({"error": "weak_password"}, 400)
                if _name == ADMIN_USERNAME:
                    return self.send_json({"error": "builtin_account"}, 409)
                _users = _load_admin_accounts()
                if _name in _users:
                    return self.send_json({"error": "account_exists"}, 409)
                _users[_name] = {"pw": _hash_admin_pw(_pw), "role": _role,
                                  "created": int(time.time() * 1000)}
                _save_admin_accounts(_users)
                self.audit("admin.account_create", _name, details="role=" + _role)
                return self.send_json({"ok": True, "user": _name, "role": _role})
            if len(_acct_parts) >= 5 and _acct_parts[:3] == ["api", "admin", "accounts"]:
                _target = urllib.parse.unquote(_acct_parts[3]).strip().lower()
                _rest = "/".join(_acct_parts[4:])
                _users = _load_admin_accounts()
                _ent = _users.get(_target)
                if not isinstance(_ent, dict):
                    _ent = None
                _is_builtin = (_target == ADMIN_USERNAME)
                if _rest == "password":
                    if _is_builtin:
                        return self.send_json({"error": "builtin_password_managed_by_file"}, 403)
                    if _ent is None:
                        return self.send_json({"error": "account_not_found"}, 404)
                    _pw = str(body.get("password") or "")
                    if len(_pw) < 8:
                        return self.send_json({"error": "weak_password"}, 400)
                    _ent["pw"] = _hash_admin_pw(_pw)
                    _users[_target] = _ent
                    _save_admin_accounts(_users)
                    self.audit("admin.account_password", _target)
                    return self.send_json({"ok": True})
                if _rest == "totp/setup":
                    if _ent is None and not _is_builtin:
                        return self.send_json({"error": "account_not_found"}, 404)
                    if _ent is None:
                        _ent = {}
                    import base64 as _b64
                    _secret = _b64.b32encode(secrets.token_bytes(20)).decode()
                    _ent["totp_secret"] = _secret
                    _ent["totp_enabled"] = False
                    _ent["totp_last_counter"] = -1
                    _users[_target] = _ent
                    _save_admin_accounts(_users)
                    self.audit("admin.account_totp_setup", _target)
                    _otp_url = ("otpauth://totp/Hydra%20Admin:" + urllib.parse.quote(_target)
                                + "?secret=" + _secret + "&issuer=Hydra%20Admin&digits=6&period=30")
                    return self.send_json({"ok": True, "secret": _secret, "otpauthUrl": _otp_url})
                if _rest == "totp/verify":
                    if _ent is None or not _ent.get("totp_secret"):
                        return self.send_json({"error": "totp_not_setup"}, 400)
                    _counter = _totp_verify(_ent.get("totp_secret", ""),
                                             str(body.get("code") or ""),
                                             int(_ent.get("totp_last_counter") or -1))
                    if _counter < 0:
                        return self.send_json({"error": "invalid_totp"}, 400)
                    _ent["totp_enabled"] = True
                    # Do not burn the enabling code: the first login usually
                    # happens in the same 30s window with the same code.
                    _ent["totp_last_counter"] = _counter - 1
                    _users[_target] = _ent
                    _save_admin_accounts(_users)
                    self.audit("admin.account_totp_enable", _target)
                    return self.send_json({"ok": True})
                if _rest == "totp/disable":
                    if _ent is None:
                        return self.send_json({"ok": True, "disabled": False})
                    if _ent.get("totp_enabled"):
                        _counter = _totp_verify(_ent.get("totp_secret", ""),
                                                 str(body.get("code") or ""),
                                                 int(_ent.get("totp_last_counter") or -1))
                        if _counter < 0:
                            return self.send_json({"error": "invalid_totp"}, 403)
                    _ent["totp_enabled"] = False
                    _ent.pop("totp_secret", None)
                    _ent["totp_last_counter"] = -1
                    _users[_target] = _ent
                    _save_admin_accounts(_users)
                    self.audit("admin.account_totp_disable", _target)
                    return self.send_json({"ok": True, "disabled": True})
                return self.send_json({"error": "not_found"}, 404)
            if path == "/api/alerts/test":
                _test_det = {"Получателей": ", ".join(_alert_recipients()) or "не настроены"}
                text = _format_alert(
                    "Оповещение", "Тест доставки уведомлений",
                    _test_det,
                    ok=True,
                )
                deliveries = send_alert_now(text, {"status": "Оповещение", "title": "Тест доставки уведомлений",
                                                   "label": "Сервис", "ok": True, "details": _test_det,
                                                   "key": "test"}) if alerts_enabled() else []
                self.audit("alerts.test", ",".join(_alert_recipients()), details="deliveries=%d" % len(deliveries))
                ok = bool(deliveries) and all(d.get("ok") for d in deliveries)
                # The panel displays the per-recipient result, so return the
                # diagnostic payload with 200 whenever delivery was attempted.
                return self.send_json({"ok": ok, "deliveries": deliveries}, 200 if deliveries else 503)
            if path == "/api/logs/rotate":
                out, err, code = ej_result(["rotate_log"])
                if code != 0: return self.send_json({"error":"rotate_log_failed"},502)
                self.audit("logs.rotate", ""); return self.send_json({"ok":True})
            if path == "/api/logs/reopen":
                out, err, code = ej_result(["reopen_log"])
                if code != 0: return self.send_json({"error":"reopen_log_failed"},502)
                self.audit("logs.reopen", ""); return self.send_json({"ok":True})
            if path == "/api/logs/level":
                level = str(body.get("level") or "").strip().lower()
                allowed = {"debug","info","notice","warning","error","critical","alert","emergency"}
                if level not in allowed:
                    return self.send_json({"error":"bad_level"},400)
                out, err, code = ej_result(["set_loglevel", level])
                if code != 0:
                    return self.send_json({"error":"set_loglevel_failed","details":(err or out or "")[:200]},502)
                self.audit("logs.set_level", level)
                return self.send_json({"ok":True,"level":level})
            _pdns_parts = [x for x in path.split("/") if x]
            if path == "/api/powerdns/watcher/resync":
                _counts = dns_watcher_resync()
                self.audit("powerdns.watcher_resync", "member,channel,bot",
                           details="member=%d channel=%d bot=%d" % (_counts.get("member", 0), _counts.get("channel", 0), _counts.get("bot", 0)))
                return self.send_json({"ok": True, "counts": _counts, "watcher": dns_watcher_status()})
            if path == "/api/powerdns/zones":
                try:
                    zid = _pdns_zone_id(body.get("name") or "")
                except ValueError as e:
                    return self.send_json({"error": str(e)}, 400)
                ns_raw = body.get("nameservers") or ["ns1.h2onetwork.pro.", "ns2.h2onetwork.pro."]
                if isinstance(ns_raw, str):
                    ns_raw = [x.strip() for x in ns_raw.replace(",", "\n").splitlines() if x.strip()]
                if not isinstance(ns_raw, list) or not ns_raw or len(ns_raw) > 10:
                    return self.send_json({"error": "bad_nameservers"}, 400)
                try:
                    nameservers = [_pdns_zone_id(n) for n in ns_raw]
                except ValueError:
                    return self.send_json({"error": "bad_nameservers"}, 400)
                st, data = pdns_request("POST", "/api/v1/servers/localhost/zones",
                                        {"name": zid, "kind": "Native", "nameservers": nameservers})
                if st == 409:
                    return self.send_json({"error": "zone_exists"}, 409)
                if st >= 300:
                    return self.send_json({"error": "powerdns_zone_create_failed", "details": str((data or {}).get("error", ""))[:300]}, 502)
                _template = str(body.get("template") or "").strip().lower()
                if _template == "external-link":
                    _serial = (data or {}).get("serial") or 1
                    _tmpl_rrsets = [
                        {"name": zid, "type": "SOA", "ttl": 3600, "changetype": "REPLACE",
                         "records": [{"content": "ns1.h2onetwork.pro. hostmaster.hydrachat.online. %s 10800 3600 604800 600" % _serial, "disabled": False}]},
                        {"name": "*." + zid, "type": "A", "ttl": 3600, "changetype": "REPLACE",
                         "records": [{"content": DNS_EXTERNAL_IP, "disabled": False}]},
                    ]
                    _tst, _tdata = pdns_patch_rrsets(zid, _tmpl_rrsets)
                    if _tst not in (200, 204):
                        return self.send_json({"error": "zone_template_failed", "details": str((_tdata or {}).get("error", ""))[:300]}, 502)
                self.audit("powerdns.zone_create", zid, details="ns=" + ",".join(nameservers) + ((" template=" + _template) if _template else ""))
                return self.send_json({"ok": True, "name": zid, "template": _template or None})
            if path == "/api/powerdns/reload":
                st, data = pdns_zones()
                if st != 200:
                    return self.send_json({"error": "powerdns_request_failed", "details": str((data or {}).get("error", ""))[:300]}, 502)
                notified, failed = [], []
                for z in data.get("items") or []:
                    zid = z.get("id") or z.get("name") or ""
                    nst, _nd = pdns_request("PUT", "/api/v1/servers/localhost/zones/" + urllib.parse.quote(zid, safe="") + "/notify", {})
                    (notified if nst in (200, 204) else failed).append(zid)
                self.audit("powerdns.reload", ",".join(notified)[:300], details="failed=%d" % len(failed))
                return self.send_json({"ok": len(failed) == 0, "notified": notified, "failed": failed})
            if len(_pdns_parts) == 7 and _pdns_parts[:3] == ["api", "powerdns", "zones"] and _pdns_parts[4] == "history" and _pdns_parts[6] == "rollback":
                if str(body.get("confirm") or "").strip() != "ROLLBACK":
                    return self.send_json({"error": "bad_confirm", "details": "Введите ROLLBACK в поле подтверждения"}, 400)
                try:
                    _rzid = _pdns_zone_id(urllib.parse.unquote(_pdns_parts[3]))
                except ValueError as e:
                    return self.send_json({"error": str(e)}, 400)
                _rsnap = urllib.parse.unquote(_pdns_parts[5])
                try:
                    _actor = (self._auth_session()[1] or {}).get("user") or ""
                except Exception:
                    _actor = ""
                _res, _err = dns_history_rollback(_rzid, _rsnap, _actor)
                if _err:
                    self.audit("powerdns.history_rollback", _rzid, result="failed", details=str(_err)[:200])
                    return self.send_json({"error": str(_err).split(":")[0], "details": str(_err)[:300]},
                                          404 if _err == "snapshot_not_found" else 502)
                self.audit("powerdns.history_rollback", _rzid,
                           details="snapshot=%s applied=%d deleted=%d" % (_rsnap, _res.get("applied", 0), _res.get("deleted", 0)))
                return self.send_json({"ok": True, "snapshot": _rsnap, "applied": _res.get("applied"), "deleted": _res.get("deleted")})
            if len(_pdns_parts) == 5 and _pdns_parts[:3] == ["api", "powerdns", "zones"] and _pdns_parts[4] in ("rrset", "notify"):
                try:
                    zid = _pdns_zone_id(urllib.parse.unquote(_pdns_parts[3]))
                except ValueError as e:
                    return self.send_json({"error": str(e)}, 400)
                if _pdns_parts[4] == "notify":
                    st, data = pdns_request("PUT", "/api/v1/servers/localhost/zones/" + urllib.parse.quote(zid, safe="") + "/notify", {})
                    if st == 404:
                        return self.send_json({"error": "zone_not_found"}, 404)
                    if st not in (200, 204):
                        return self.send_json({"error": "powerdns_notify_failed", "details": str((data or {}).get("error", ""))[:300]}, 502)
                    self.audit("powerdns.notify", zid)
                    return self.send_json({"ok": True})
                action = str(body.get("action") or "replace").strip().lower()
                if action not in ("replace", "delete"):
                    return self.send_json({"error": "bad_action"}, 400)
                try:
                    rec_name, rec_type, rec_ttl, contents = _pdns_rrset_from_body(body, zid, require_contents=(action != "delete"))
                except ValueError as e:
                    return self.send_json({"error": str(e)}, 400)
                if action == "delete":
                    rrset = {"name": rec_name, "type": rec_type, "changetype": "DELETE", "records": []}
                else:
                    rrset = {"name": rec_name, "type": rec_type, "ttl": rec_ttl, "changetype": "REPLACE",
                             "records": [{"content": c, "disabled": False} for c in contents]}
                try:
                    _actor = (self._auth_session()[1] or {}).get("user") or ""
                except Exception:
                    _actor = ""
                dns_history_snapshot(zid, _actor, "rrset_" + action)
                st, data = pdns_patch_rrsets(zid, [rrset])
                if st == 404:
                    return self.send_json({"error": "zone_not_found"}, 404)
                if st not in (200, 204):
                    return self.send_json({"error": "powerdns_rrset_failed", "details": str((data or {}).get("error", ""))[:300]}, 502)
                self.audit("powerdns.rrset_" + action, zid, details="%s %s ttl=%s values=%d" % (rec_type, rec_name, rec_ttl, len(contents)))
                return self.send_json({"ok": True, "name": rec_name, "type": rec_type})
            if path == "/api/ejabberd/reload-config":
                _out, _err, _code = ej_result(["reload_config"], timeout=30)
                if _code != 0:
                    self.audit("ejabberd.reload_config", DOMAIN, result="failed", details=str(_err or _out or "")[:200])
                    return self.send_json({"error": "reload_config_failed", "details": str(_err or _out or "")[:300]}, 502)
                self.audit("ejabberd.reload_config", DOMAIN)
                return self.send_json({"ok": True})
            if path == "/api/backup":
                name, err = create_ejabberd_backup()
                if err:
                    return self.send_json({"error":"backup_failed","details":str(err)[:300]},502)
                self.audit("backup.create", name)
                return self.send_json({"ok":True,"name":name})
            if path == "/api/backup/restore":
                if str(body.get("confirm") or "").strip() != "RESTORE":
                    return self.send_json({"error":"bad_confirm","details":"Введите RESTORE в поле подтверждения"},400)
                _rname = safe_backup_name(body.get("name") or "")
                if not _rname or not _rname.startswith("ejabberd-") or not _rname.endswith(".backup"):
                    return self.send_json({"error":"bad_backup_name"},400)
                if not os.path.isfile(os.path.join(BACKUP_DIR, _rname)):
                    return self.send_json({"error":"backup_not_found"},404)
                _rerr = restore_ejabberd_backup(_rname)
                if _rerr:
                    self.audit("backup.restore", _rname, result="failed", details=str(_rerr)[:200])
                    return self.send_json({"error":"restore_failed","details":str(_rerr)[:300]},502)
                self.audit("backup.restore", _rname)
                invalidate_caches()
                return self.send_json({"ok":True,"name":_rname})
            if path == "/api/announce":
                _mode = str(body.get("mode") or "all").strip().lower()
                if _mode not in ("all", "online", "motd", "motd_delete"):
                    return self.send_json({"error":"bad_mode"},400)
                if _mode == "motd_delete":
                    _out, _err, _code = ej_result(["announce_motd_delete", DOMAIN], timeout=30)
                    if _code != 0:
                        return self.send_json({"error":"announce_failed","details":str(_err or _out or "")[:300]},502)
                    self.audit("announce.motd_delete", DOMAIN)
                    return self.send_json({"ok":True,"mode":_mode,"host":DOMAIN})
                _subject = " ".join(str(body.get("subject") or "Объявление Hydra").split())[:200] or "Объявление Hydra"
                _text = str(body.get("text") or body.get("body") or "").strip()
                if not _text or len(_text) > 2000:
                    return self.send_json({"error":"bad_text","details":"Текст объявления: 1–2000 символов"},400)
                _ctl_text = _text.replace("\r\n", "\n").replace("\r", "\n").replace("\n", "\\n")
                _cmd = {"all": "announce_send_all", "online": "announce_send_online",
                        "motd": "announce_motd_set_online"}[_mode]
                _out, _err, _code = ej_result([_cmd, DOMAIN, _subject, _ctl_text], timeout=120)
                if _code != 0:
                    self.audit("announce.send", _mode, result="failed", details=str(_err or _out or "")[:200])
                    return self.send_json({"error":"announce_failed","details":str(_err or _out or "")[:300]},502)
                self.audit("announce.send", _mode, details="subject=%s chars=%d" % (_subject[:80], len(_text)))
                return self.send_json({"ok":True,"mode":_mode,"host":DOMAIN,"subject":_subject})
            if path == "/api/admin/sessions/revoke":
                token, _sess = self._auth_session()
                sid = str(body.get("sid") or "").strip()
                all_except_current = bool(body.get("all_except_current"))
                _my_role = (_sess or {}).get("role") or "admin"
                _my_user = (_sess or {}).get("user") or ""
                revoked = 0
                with _auth_lock:
                    for t,s in list(_sessions.items()):
                        # Non-admins may only revoke their own sessions.
                        if _my_role != "admin" and s.get("user") != _my_user:
                            continue
                        if all_except_current and t != token:
                            _sessions.pop(t, None); revoked += 1
                        elif sid and s.get("sid") == sid:
                            _sessions.pop(t, None); revoked += 1
                self.audit("admin.sessions_revoke", sid or ("all_except_current" if all_except_current else ""), details="revoked=%d" % revoked)
                return self.send_json({"ok":True,"revoked":revoked})
            if path == "/api/export/snapshot":
                snap = {
                    "createdAt": int(time.time()*1000),
                    "users": cached("users", 10, user_rows),
                    "rooms": cached("rooms", 10, rooms),
                    "vhosts": cached("vhosts", 30, vhost_rows),
                    "acl": cached("acl", 120, acl_snapshot),
                }
                name = write_json_backup("export-snapshot", snap)
                self.audit("backup.export_snapshot", name)
                return self.send_json({"ok":True,"name":name})
            if path == "/api/maintenance/mam/purge":
                # preview by default
                dry = bool(body.get("dryRun", True))
                typ = str(body.get("type") or "all").strip().lower()
                if typ not in ("chat","groupchat","all"):
                    return self.send_json({"error":"bad_type"},400)
                try:
                    days = int(body.get("days", 0))
                except Exception:
                    days = 0
                days = max(0, min(36500, days))
                preview = {"mamCount": mam_count(force=True), "type": typ, "days": days}
                if dry:
                    return self.send_json({"ok":True,"dryRun":True,"preview":preview, "warning":"Удаление необратимо. Отправьте dryRun:false для выполнения."})
                out, err, code = ej_result(["delete_old_mam_messages", typ, str(days)], timeout=120)
                if code != 0:
                    return self.send_json({"error":"mam_purge_failed","details":(err or out or "")[:300]},502)
                self.audit("maintenance.mam_purge", "%s:%sd" % (typ, days), details=(out or "")[:200])
                return self.send_json({"ok":True,"dryRun":False,"result":(out or "").strip(),"preview":preview})
            if path == "/api/maintenance/offline/purge":
                dry = bool(body.get("dryRun", True))
                preview = {"offline": offline_count(force=True)}
                if dry:
                    return self.send_json({"ok":True,"dryRun":True,"preview":preview, "warning":"Удаление необратимо. Отправьте dryRun:false для выполнения."})
                out, err, code = ej_result(["delete_expired_messages"], timeout=120)
                if code != 0:
                    return self.send_json({"error":"offline_purge_failed","details":(err or out or "")[:300]},502)
                self.audit("maintenance.offline_purge", "expired", details=(out or "")[:200])
                return self.send_json({"ok":True,"dryRun":False,"result":(out or "").strip(),"preview":preview})
            if path == "/api/sessions/kick_user":
                try:
                    user, host, _ = session_target(body)
                except ValueError as e:
                    return self.send_json({"error": str(e)}, 400)
                kicked_sessions, ok = kick_user(user, host)
                if not ok: return self.send_json({"error":"kick_user_failed"}, 502)
                target = user + "@" + host
                self.audit("session.kick_user", target)
                return self.send_json({"ok": True, "kickedSessions": kicked_sessions})
            if path == "/api/sessions/kick_session":
                try:
                    user, host, jid_resource = session_target(body)
                    if "resource" in body:
                        resource = body.get("resource")
                    else:
                        resource = jid_resource
                    if not valid_resource(resource): raise ValueError("bad_resource")
                    reason = body.get("reason", "admin panel")
                    if reason is None: reason = "admin panel"
                    if not valid_reason(reason): raise ValueError("bad_reason")
                except ValueError as e:
                    return self.send_json({"error": str(e)}, 400)
                if not kick_session(user, host, resource, reason):
                    return self.send_json({"error":"kick_session_failed"}, 502)
                target = user + "@" + host + "/" + resource
                self.audit("session.kick_session", target)
                return self.send_json({"ok": True})
            if path in ("/api/rooms/maintenance/destroy-empty", "/api/rooms/maintenance/destroy-unused"):
                _unused = path.endswith("destroy-unused")
                if str(body.get("confirm") or "").strip() != "PURGE":
                    return self.send_json({"error":"bad_confirm","details":"Введите PURGE в поле подтверждения"},400)
                try:
                    _days = max(7, min(3650, int(body.get("days") or 90)))
                except Exception:
                    _days = 90
                if _unused:
                    _before = lines(ej(["rooms_unused_list", MUC_SERVICE, str(_days)], timeout=20))
                    _cmd_args = ["rooms_unused_destroy", MUC_SERVICE, str(_days)]
                    _audit_action = "room.destroy_unused"
                else:
                    _before = lines(ej(["rooms_empty_list", MUC_SERVICE], timeout=20))
                    _cmd_args = ["rooms_empty_destroy", MUC_SERVICE]
                    _audit_action = "room.destroy_empty"
                _out, _err, _code = ej_result(_cmd_args, timeout=180)
                if _code != 0:
                    return self.send_json({"error":"rooms_destroy_failed","details":str(_err or _out or "")[:300]},502)
                _gone_labels = []
                for _row in _before or []:
                    _label = str(_row).strip().split("@")[0].strip()
                    if _label:
                        _gone_labels.append(_label)
                if _gone_labels:
                    _dns_sync_batch("channel", _gone_labels, delete=True)
                invalidate_caches()
                self.audit(_audit_action, MUC_SERVICE, details="rooms=%d days=%d" % (len(_gone_labels), _days if _unused else 0))
                return self.send_json({"ok":True,"destroyed":len(_gone_labels),"days":_days if _unused else None,"result":(_out or "").strip()[:500]})
            if path == "/api/rooms":
                name=(body.get("name") or "").strip().lower(); title=(body.get("title") or name).strip(); desc=(body.get("description") or "").strip()
                if not safe_name(name): return self.send_json({"error":"bad_room_name"},400)
                ej(["create_room", name, MUC_SERVICE, DOMAIN])
                for k,v in [("title",title[:255]),("description",desc[:2000]),("public","true" if body.get("public",True) else "false"),("members_only","true" if body.get("membersOnly") else "false"),("persistent","true" if body.get("persistent",True) else "false"),("moderated","true" if body.get("moderated",True) else "false"),("mam","true" if body.get("mam",True) else "false")]:
                    ej(["change_room_option", name, MUC_SERVICE, k, v])
                owner=(body.get("owner") or "").strip().lower()
                if owner:
                    user, host = (owner.split("@",1)+[DOMAIN])[:2] if "@" in owner else (owner,DOMAIN)
                    if not valid_localpart(user) or not valid_host(host):
                        return self.send_json({"error":"bad_owner"},400)
                    ej(["set_room_affiliation", name, MUC_SERVICE, user, host, "owner"])
                self.audit("room.create", name); return self.send_json({"ok":True,"jid":name+"@"+MUC_SERVICE})
            if path == "/api/bots":
                name = (body.get("name") or "").strip().lower()
                owner = (body.get("owner") or "alice@localhost").strip().lower()
                if not BOT_NAME_RE.match(name):
                    return self.send_json({"error": "bad_bot_name"}, 400)
                bots = bots_load()
                if name in bots:
                    return self.send_json({"error": "bot_exists"}, 409)
                if name in lines(ej(["registered_users", DOMAIN], timeout=15)):
                    return self.send_json({"error": "user_exists"}, 409)
                owner = (body.get("owner") or "alice@localhost").strip().lower()
                if "@" in owner:
                    _ou, ohost = owner.split("@", 1)
                    if not valid_localpart(_ou) or not valid_host(ohost):
                        return self.send_json({"error": "bad_owner"}, 400)
                elif not valid_localpart(owner):
                    return self.send_json({"error": "bad_owner"}, 400)
                token = secrets.token_urlsafe(32)
                ej(["register", name, DOMAIN, token], timeout=15)
                if name not in lines(ej(["registered_users", DOMAIN], timeout=15)):
                    return self.send_json({"error": "register_failed"}, 502)
                bots[name] = {"owner": owner, "created": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()), "token": token, "token_sha256": hashlib.sha256(token.encode()).hexdigest(), "webhook_url": None, "webhook_secret": None}
                bots_save(bots)
                _dns_sync_batch("bot", [name])
                self.audit("bot.create", name)
                return self.send_json({"ok": True, "name": name, "jid": name + "@" + DOMAIN, "token": token})

            if path == "/api/users":
                user = (body.get("user") or body.get("localpart") or "").strip().lower(); password = body.get("password") or ""
                if not valid_localpart(user): return self.send_json({"error":"bad_localpart"},400)
                if not password or len(password) > 256: return self.send_json({"error":"bad_password"},400)
                ej(["register", user, DOMAIN, password]); self.audit("user.create", user); return self.send_json({"ok": True, "user": user})
            if path == "/api/users/bulk":
                action = (body.get("action") or "").strip().lower()
                users = body.get("users") or []
                reason = (body.get("reason") or "admin panel")
                if not isinstance(reason, str): reason = "admin panel"
                reason = reason[:200]
                if action not in ("ban", "unban", "delete", "kick"):
                    return self.send_json({"error": "bad_action"}, 400)
                if not isinstance(users, list) or not users:
                    return self.send_json({"error": "bad_users"}, 400)
                users = list(dict.fromkeys([str(u).strip().lower() for u in users if str(u).strip()]))[:200]
                results = []
                ok_count = 0
                for localpart in users:
                    if not valid_localpart(localpart):
                        results.append({"user": localpart, "ok": False, "error": "bad_localpart"})
                        continue
                    try:
                        if action == "ban":
                            out, err, code = ej_result(["ban_account", localpart, DOMAIN, reason])
                        elif action == "unban":
                            out, err, code = ej_result(["unban_account", localpart, DOMAIN])
                        elif action == "delete":
                            out, err, code = ej_result(["unregister", localpart, DOMAIN])
                        else:  # kick
                            _kicked, kicked_ok = kick_user(localpart, DOMAIN)
                            code = 0 if kicked_ok else 1
                            err = "" if kicked_ok else "kick_failed"
                        if code == 0:
                            ok_count += 1
                            if action == "delete":
                                _dns_sync_batch("member", [localpart], delete=True)
                            self.audit("user." + action, localpart, details="bulk")
                            results.append({"user": localpart, "ok": True})
                        else:
                            results.append({"user": localpart, "ok": False, "error": (err or "failed")[:120]})
                    except Exception as e:
                        results.append({"user": localpart, "ok": False, "error": str(e)[:120]})
                if ok_count:
                    try:
                        alert_event(
                            "Панель", "Массовая операция выполнена",
                            {"Действие": action, "Успешно": ok_count, "Всего": len(results)},
                            ok=True, label="Событие", cooldown=0,
                            key="bulk:%s:%d:%d" % (action, ok_count, int(time.time())),
                        )
                    except Exception:
                        pass
                return self.send_json({"ok": True, "action": action, "count": len(results), "okCount": ok_count, "results": results})
            parts = [x for x in path.split("/") if x]
            if len(parts)==4 and parts[:2]==["api","rooms"]:
                room=(parts[2] or "").strip().lower(); 
                if not safe_name(room): return self.send_json({"error":"bad_room_name"},400)
                if parts[3]=="destroy":
                    try:
                        detail = room_detail(room)
                        write_json_backup("room-" + room, {"room": detail, "deletedAt": int(time.time()*1000)})
                    except Exception:
                        pass
                    ej(["destroy_room",room,MUC_SERVICE]); self.audit("room.destroy",room); return self.send_json({"ok":True})
            if len(parts) == 4 and parts[:2] == ["api", "rooms"] and parts[3] == "options":
                room = (parts[2] or "").strip().lower()
                if not safe_name(room): return self.send_json({"error":"bad_room_name"},400)
                opts = []
                def add_bool(key, opt_name):
                    if key in body:
                        opts.append((opt_name, "true" if bool(body.get(key)) else "false"))
                if "title" in body:
                    opts.append(("title", str(body.get("title") or "")[:255]))
                if "description" in body:
                    opts.append(("description", str(body.get("description") or "")[:2000]))
                add_bool("public", "public")
                add_bool("membersOnly", "members_only")
                add_bool("members_only", "members_only")
                add_bool("moderated", "moderated")
                add_bool("persistent", "persistent")
                add_bool("mam", "mam")
                dedup = {}
                for k,v in opts: dedup[k]=v
                for k,v in dedup.items():
                    ej(["change_room_option", room, MUC_SERVICE, k, v])
                self.audit("room.options", room, details=",".join(dedup.keys()))
                return self.send_json({"ok": True, "updated": list(dedup.keys())})
            if len(parts)==4 and parts[:2]==["api","rooms"] and parts[3]=="affiliation":
                room=(parts[2] or "").strip().lower(); jid=(body.get("jid") or "").strip().lower(); aff=(body.get("affiliation") or "").strip().lower()
                if aff=="subscriber": aff="member"
                if aff not in ("owner","admin","member","none","outcast"): return self.send_json({"error":"bad_affiliation"},400)
                if not safe_name(room): return self.send_json({"error":"bad_room_name"},400)
                user, host=(jid.split("@",1)+[DOMAIN])[:2] if "@" in jid else (jid,DOMAIN)
                if not valid_localpart(user): return self.send_json({"error":"bad_user"},400)
                if not valid_host(host): return self.send_json({"error":"bad_host"},400)
                ej(["set_room_affiliation",room,MUC_SERVICE,user,host,aff]); self.audit("room.affiliation",room+":"+jid+":"+aff); return self.send_json({"ok":True})
            if len(parts)==4 and parts[:2]==["api","users"] and parts[3] in ("ban","unban"):
                user=(parts[2] or "").strip().lower(); 
                if not valid_localpart(user): return self.send_json({"error":"bad_localpart"},400)
                if parts[3]=="ban":
                    reason = body.get("reason","admin panel")
                    if not isinstance(reason, str): reason = "admin panel"
                    ej(["ban_account", user, DOMAIN, reason[:200]]); self.audit("user.ban", user, details=("reason=" + reason[:120]))
                else:
                    ej(["unban_account", user, DOMAIN]); self.audit("user.unban", user)
                return self.send_json({"ok": True})
            if len(parts)==4 and parts[:2]==["api","users"] and parts[3]=="kick":
                user=(parts[2] or "").strip().lower()
                if not valid_localpart(user): return self.send_json({"error":"bad_localpart"},400)
                kicked_sessions, ok = kick_user(user, DOMAIN)
                if not ok: return self.send_json({"error":"kick_user_failed"}, 502)
                self.audit("user.kick", user + "@" + DOMAIN, details=("sessions=" + str(kicked_sessions)))
                return self.send_json({"ok": True, "kickedSessions": kicked_sessions})
            if len(parts)==4 and parts[:2]==["api","users"] and parts[3]=="password":
                user=(parts[2] or "").strip().lower(); password=body.get("password") or ""
                if not valid_localpart(user): return self.send_json({"error":"bad_localpart"},400)
                if not password or len(password)>256: return self.send_json({"error":"bad_password"},400)
                ej(["change_password", user, DOMAIN, password]); self.audit("user.password", user); return self.send_json({"ok": True})
            if len(parts) == 4 and parts[:2] == ["api", "bots"] and parts[3] == "token":
                name = (parts[2] or "").strip().lower()
                bots = bots_load()
                if name not in bots:
                    return self.send_json({"error": "bot_not_found"}, 404)
                token = secrets.token_urlsafe(32)
                ej(["change_password", name, DOMAIN, token], timeout=15)
                bots[name]["token"] = token
                bots[name]["token_sha256"] = hashlib.sha256(token.encode()).hexdigest()
                bots_save(bots)
                self.audit("bot.token", name)
                return self.send_json({"ok": True, "token": token})
            if len(parts) == 4 and parts[:2] == ["api", "bots"] and parts[3] == "webhook":
                name = (parts[2] or "").strip().lower()
                bots = bots_load()
                if name not in bots:
                    return self.send_json({"error": "bot_not_found"}, 404)
                url = (body.get("url") or "").strip()
                if url:
                    pu = urllib.parse.urlparse(url)
                    if pu.scheme not in ("http", "https") or not pu.netloc:
                        return self.send_json({"error": "bad_url"}, 400)
                bots[name]["webhook_url"] = url or None
                bots[name]["webhook_secret"] = (body.get("secret") or "").strip() or None
                bots_save(bots)
                self.audit("bot.webhook", name)
                return self.send_json({"ok": True})
            return self.send_json({"error":"not_found","path":path},404)
        except Exception as e:
            try:
                self.audit(path, "", result="error", details=str(e)[:300])
            except Exception:
                pass
            return self.send_json({"error":str(e)},500)

    def do_DELETE(self):
        parsed=urllib.parse.urlparse(self.path); parts=[x for x in parsed.path.split("/") if x]
        path = parsed.path.rstrip("/")
        try:
            if not self._check_auth("DELETE", path if path.startswith("/api/") else "/api/" + "/".join(parts)):
                return
            invalidate_caches()
            if len(parts)==4 and parts[:3]==["api","admin","accounts"]:
                _target = urllib.parse.unquote(parts[3]).strip().lower()
                _tok, _sess = self._auth_session()
                if _target == ADMIN_USERNAME:
                    return self.send_json({"error": "builtin_account"}, 403)
                if _target == ((_sess or {}).get("user") or ""):
                    return self.send_json({"error": "cannot_delete_self"}, 400)
                _users = _load_admin_accounts()
                if _target not in _users:
                    return self.send_json({"error": "account_not_found"}, 404)
                _users.pop(_target, None)
                _save_admin_accounts(_users)
                with _auth_lock:
                    for _t, _s in list(_sessions.items()):
                        if _s.get("user") == _target:
                            _sessions.pop(_t, None)
                self.audit("admin.account_delete", _target)
                return self.send_json({"ok": True})
            if len(parts)==3 and parts[:2]==["api","rooms"]:
                room=(parts[2] or "").strip().lower(); 
                if not safe_name(room): return self.send_json({"error":"bad_room_name"},400)
                try:
                    detail = room_detail(room)
                    write_json_backup("room-" + room, {"room": detail, "deletedAt": int(time.time()*1000)})
                except Exception:
                    pass
                ej(["destroy_room",room,MUC_SERVICE]); _dns_sync_batch("channel", [room], delete=True); self.audit("room.destroy",room); return self.send_json({"ok":True})
            if len(parts)==3 and parts[:2]==["api","users"]:
                user=(parts[2] or "").strip().lower(); 
                if not valid_localpart(user): return self.send_json({"error":"bad_localpart"},400)
                ej(["unregister", user, DOMAIN]); _dns_sync_batch("member", [user], delete=True); self.audit("user.delete", user); return self.send_json({"ok": True})
            if len(parts) == 3 and parts[:2] == ["api", "bots"]:
                name = (parts[2] or "").strip().lower()
                if not BOT_NAME_RE.match(name):
                    return self.send_json({"error": "bad_bot_name"}, 400)
                bots = bots_load()
                ej(["unregister", name, DOMAIN])
                bots.pop(name, None)
                bots_save(bots)
                _dns_sync_batch("bot", [name], delete=True)
                self.audit("bot.delete", name)
                return self.send_json({"ok": True})
            if len(parts) == 4 and parts[:3] == ["api", "powerdns", "zones"]:
                try:
                    zid = _pdns_zone_id(urllib.parse.unquote(parts[3]))
                except ValueError as e:
                    return self.send_json({"error": str(e)}, 400)
                try:
                    _actor = (self._auth_session()[1] or {}).get("user") or ""
                except Exception:
                    _actor = ""
                dns_history_snapshot(zid, _actor, "zone_delete")
                st, data = pdns_request("DELETE", "/api/v1/servers/localhost/zones/" + urllib.parse.quote(zid, safe=""))
                if st == 404:
                    return self.send_json({"error": "zone_not_found"}, 404)
                if st not in (200, 204):
                    return self.send_json({"error": "powerdns_zone_delete_failed", "details": str((data or {}).get("error", ""))[:300]}, 502)
                self.audit("powerdns.zone_delete", zid)
                return self.send_json({"ok": True})
            if len(parts) == 4 and parts[:2] == ["api", "bots"] and parts[3] == "webhook":
                name = (parts[2] or "").strip().lower()
                bots = bots_load()
                if name in bots:
                    bots[name]["webhook_url"] = None
                    bots[name]["webhook_secret"] = None
                    bots_save(bots)
                self.audit("bot.webhook_clear", name)
                return self.send_json({"ok": True})
            return self.send_json({"error":"not_found"},404)
        except Exception as e:
            try:
                self.audit(path, "", result="error", details=str(e)[:300])
            except Exception:
                pass
            return self.send_json({"error":str(e)},500)

if __name__ == "__main__":
    _load_admin_password()
    audit_init()
    metrics_init()
    if WARM_ENABLED:
        threading.Thread(target=_warm_loop, name="admin-cache-warmer", daemon=True).start()
    ThreadingHTTPServer((HOST, PORT), Handler).serve_forever()
