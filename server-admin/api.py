#!/usr/bin/env python3
"""HaliGali ejabberd admin dashboard API. Run on server; admin-only."""

from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import html as _html
import math
import json
import os
import shutil
import sqlite3
import ssl
import subprocess
import threading
import time
import urllib.parse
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
    "connected_users": 5,
    "connected_users_info": 5,
    "connected_users_number": 5,
    "connected_users_vhost": 5,
    "user_sessions_info": 5,
    "registered_users": 30,
    "registered_vhosts": 60,
    "list_banned": 15,
    "get_mam_count": 30,
    "get_offline_count": 30,
    "muc_online_rooms": 10,
    "get_room_occupants_number": 10,
    "get_room_options": 60,
    "get_loglevel": 60,
    "modules_installed": 300,
    "modules_available": 300,
    "status": 10,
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
ROLES_FILE = "/opt/botfather/roles.json"
REPORTS_FILE = "/opt/botfather/reports.json"
STICKER_PACKS_FILE = "/opt/botfather/sticker_packs.json"
BOT_NAME_RE = re.compile(r"^[a-z][a-z0-9_]{2,29}$")
STICKER_ID_RE = re.compile(r"^[a-z0-9]{6,32}$")
STICKER_LOCK = threading.RLock()
_sticker_rate = {}
_sticker_rate_lock = threading.Lock()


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


def _load_json_file(path, default):
    try:
        with open(path) as f:
            d = json.load(f)
        return d if isinstance(d, type(default)) else default
    except Exception:
        return default


def _save_json_file(path, data):
    tmp = path + ".tmp-%d" % os.getpid()
    with open(tmp, "w") as f:
        json.dump(data, f, ensure_ascii=False, indent=1)
        f.flush()
        os.fsync(f.fileno())
    os.chmod(tmp, 0o600)
    os.replace(tmp, path)


def roles_load():
    d = _load_json_file(ROLES_FILE, {})
    return d if isinstance(d, dict) else {}


def roles_save(roles):
    _save_json_file(ROLES_FILE, roles)


def is_moderator(roles, bare):
    entry = roles.get((bare or "").lower()) if isinstance(roles, dict) else None
    return bool(entry and entry.get("role") == "moderator")


def public_roles_snapshot():
    roles = roles_load()
    out = []
    for jid in sorted(roles):
        entry = roles.get(jid) or {}
        if entry.get("role") == "moderator":
            out.append({"jid": jid, "role": "moderator"})
    return {"generatedAt": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()), "roles": out}


def reports_load():
    d = _load_json_file(REPORTS_FILE, [])
    return d if isinstance(d, list) else []


def reports_save(reports):
    _save_json_file(REPORTS_FILE, reports)


# --- Sticker pack registry -------------------------------------------------
# Packs published from the app live here. The app keeps the full manifest in
# the link (`?d=`) for offline installs too; the registry adds a stable id,
# description and the install counter used by the preview card.

def sticker_packs_load():
    d = _load_json_file(STICKER_PACKS_FILE, {})
    return d if isinstance(d, dict) else {}


def sticker_packs_save(packs):
    with STICKER_LOCK:
        _save_json_file(STICKER_PACKS_FILE, packs)


def _sticker_item_clean(raw):
    if not isinstance(raw, dict):
        return None
    kind = str(raw.get("type") or "").strip().lower()
    if kind not in ("emoji", "image", "video"):
        return None
    out = {"type": kind}
    for key, limit in (("value", 300), ("url", 900), ("key", 300),
                       ("mime", 80), ("name", 200)):
        v = raw.get(key)
        if isinstance(v, str):
            v = v.strip()
            if v:
                out[key] = v[:limit]
    if kind == "emoji":
        if not out.get("value"):
            return None
        out.pop("url", None)
        out.pop("key", None)
        out.pop("mime", None)
    else:
        url = out.get("url") or ""
        if not (url.startswith("http://") or url.startswith("https://")):
            return None
    return out


def sticker_pack_public(pack_id):
    pack_id = (pack_id or "").strip()
    if not STICKER_ID_RE.fullmatch(pack_id):
        return None
    pack = sticker_packs_load().get(pack_id)
    if not isinstance(pack, dict):
        return None
    return {
        "id": pack_id,
        "name": pack.get("name") or "Набор",
        "description": pack.get("description") or "",
        "items": pack.get("items") or [],
        "installs": int(pack.get("installs") or 0),
        "created": int(pack.get("created") or 0),
        "link": "hydra://stickerpack?id=" + pack_id,
        "url": "https://xmpp.h2onetwork.pro/s/" + pack_id,
    }


def sticker_rate_ok(kind, ip, limit, window):
    now = time.time()
    key = (kind, ip or "")
    with _sticker_rate_lock:
        q = _sticker_rate.get(key)
        if q is None:
            q = deque()
            _sticker_rate[key] = q
        while q and q[0] < now - window:
            q.popleft()
        if len(q) >= limit:
            return False
        q.append(now)
        return True


def sticker_register(payload, ip):
    """Validate and store a pack; identical manifests reuse the same id."""
    if not isinstance(payload, dict):
        return None, "bad_body"
    name = str(payload.get("name") or "").strip()[:80]
    description = str(payload.get("description") or "").strip()[:400]
    raw_items = payload.get("items")
    if not name:
        return None, "name_required"
    if not isinstance(raw_items, list) or not raw_items:
        return None, "items_required"
    items = []
    for raw in raw_items[:120]:
        item = _sticker_item_clean(raw)
        if item:
            items.append(item)
    if not items:
        return None, "items_empty"
    if len(json.dumps(items, ensure_ascii=False)) > 512 * 1024:
        return None, "too_large"
    fingerprint = hashlib.sha256(json.dumps(
        [name, description, items], ensure_ascii=False,
        sort_keys=True, separators=(",", ":")).encode()).hexdigest()
    with STICKER_LOCK:
        packs = sticker_packs_load()
        for pid, existing in packs.items():
            if isinstance(existing, dict) and existing.get("fingerprint") == fingerprint:
                return sticker_pack_public(pid), None
        pid = secrets.token_hex(6)
        while pid in packs:
            pid = secrets.token_hex(6)
        packs[pid] = {
            "name": name,
            "description": description,
            "items": items,
            "created": int(time.time()),
            "installs": 0,
            "installers": [],
            "fingerprint": fingerprint,
            "author_ip_hash": hashlib.sha256((ip or "").encode()).hexdigest()[:16],
        }
        sticker_packs_save(packs)
    return sticker_pack_public(pid), None


def sticker_install(pack_id, ip):
    pack_id = (pack_id or "").strip()
    if not STICKER_ID_RE.fullmatch(pack_id):
        return None, "not_found"
    ip_hash = hashlib.sha256((ip or "").encode()).hexdigest()[:16]
    with STICKER_LOCK:
        packs = sticker_packs_load()
        pack = packs.get(pack_id)
        if not isinstance(pack, dict):
            return None, "not_found"
        installers = pack.get("installers")
        if not isinstance(installers, list):
            installers = []
        already = ip_hash in installers
        if not already:
            installers.append(ip_hash)
            pack["installers"] = installers[-5000:]
            pack["installs"] = int(pack.get("installs") or 0) + 1
            sticker_packs_save(packs)
    return {"ok": True, "installs": int(pack.get("installs") or 0),
            "already": already}, None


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


BOTAPI_DB_FILE = "/opt/botapi/updates.db"
RATINGS_FILE = "/opt/botfather/ratings.json"


def _ratings_load():
    try:
        with open(RATINGS_FILE) as f:
            d = json.load(f)
        return d if isinstance(d, dict) else {}
    except Exception:
        return {}


def _bot_stats():
    """Per-bot counters from the BotAPI sqlite DB (read-only; {} on any failure)."""
    out = {}
    try:
        conn = sqlite3.connect("file:%s?mode=ro" % BOTAPI_DB_FILE, uri=True, timeout=3)
        try:
            queries = {
                "users": ("SELECT bot, COUNT(DISTINCT chat) FROM "
                          "(SELECT bot, chat FROM updates UNION ALL SELECT bot, chat FROM sent "
                          "UNION ALL SELECT bot, chat FROM callbacks) GROUP BY bot"),
                "messagesSent": "SELECT bot, COUNT(*) FROM sent GROUP BY bot",
                "updates": "SELECT bot, COUNT(*) FROM updates GROUP BY bot",
                "lastTs": ("SELECT bot, MAX(ts) FROM "
                           "(SELECT bot, ts FROM updates UNION ALL SELECT bot, ts FROM sent "
                           "UNION ALL SELECT bot, ts FROM callbacks) GROUP BY bot"),
            }
            for field, sql in queries.items():
                try:
                    for bot, value in conn.execute(sql).fetchall():
                        if not bot:
                            continue
                        key = str(bot).split("@")[0].lower()
                        entry = out.setdefault(key, {"users": 0, "messagesSent": 0, "updates": 0, "lastActiveAt": None})
                        if field == "lastTs":
                            try:
                                entry["lastActiveAt"] = time.strftime(
                                    "%Y-%m-%dT%H:%M:%SZ", time.gmtime(float(value)))
                            except Exception:
                                pass
                        else:
                            entry[field] = int(value or 0)
                except Exception:
                    continue
        finally:
            conn.close()
    except Exception:
        return {}
    return out


def _bot_score(users, messages, rating_avg, rating_count, completeness):
    reach = min(1.0, math.log1p(max(0, users)) / math.log1p(1000.0)) if users else 0.0
    activity = min(1.0, math.log1p(max(0, messages)) / math.log1p(10000.0)) if messages else 0.0
    rating_part = (float(rating_avg) / 5.0) if rating_count else 0.5
    return int(round(100 * (0.35 * reach + 0.25 * activity + 0.25 * rating_part + 0.15 * completeness)))


def public_users_snapshot(q=""):
    """Substring search over registered (non-bot) accounts for the app directory.
    ejabberd runs without mod_search, so the app uses this public endpoint
    instead of jabber:iq:search."""
    needle = (q or "").strip().lower().lstrip("@")
    out = []
    for user in lines(ej(["registered_users", DOMAIN], timeout=15)):
        if user.lower().endswith("_bot"):
            continue
        if needle and needle not in user.lower():
            continue
        out.append({"jid": user + "@" + DOMAIN, "name": user})
        if len(out) >= 50:
            break
    return {"users": out}

def public_bots_snapshot():
    """Sanitized bot catalog for the mobile app (no tokens or webhook URLs)."""
    bots = bots_load()
    ratings = _ratings_load()
    stats = _bot_stats()
    out = []

    def entry(name, rec, system=False, featured=False):
        rec = rec or {}
        bare = name + "@" + DOMAIN
        per_user = ratings.get(name) or {}
        scores = []
        if isinstance(per_user, dict):
            for v in per_user.values():
                try:
                    s = int(v)
                except Exception:
                    continue
                if 1 <= s <= 5:
                    scores.append(s)
        rating_count = len(scores)
        rating_avg = round(sum(scores) / float(rating_count), 2) if rating_count else None
        st = stats.get(name) or {"users": 0, "messagesSent": 0, "updates": 0, "lastActiveAt": None}
        commands = rec.get("commands") or []
        completeness = sum(1 for v in (rec.get("description"), rec.get("about_text"),
                                       rec.get("display_name"), commands if commands else None) if v) / 4.0
        return {
            "name": name,
            "jid": bare,
            "username": name,
            "displayName": rec.get("display_name") or name,
            "owner": rec.get("owner") or ("system" if system else None),
            "system": bool(system or rec.get("system")),
            "featured": bool(featured or rec.get("system")),
            "description": rec.get("description") or "",
            "about": rec.get("about_text") or "",
            "commands": commands if isinstance(commands, list) else [],
            "created": rec.get("created"),
            "stats": {
                "users": int(st.get("users") or 0),
                "messagesSent": int(st.get("messagesSent") or 0),
                "updates": int(st.get("updates") or 0),
                "lastActiveAt": st.get("lastActiveAt"),
            },
            "rating": {
                "avg": rating_avg,
                "count": rating_count,
                "score": _bot_score(int(st.get("users") or 0), int(st.get("messagesSent") or 0),
                                    rating_avg or 0, rating_count, completeness),
            },
        }

    out.append(entry("botfather", {
        "display_name": "BotFather",
        "description": "Создаёт ботов Hydra, выдаёт токены и помогает управлять ими.",
        "about_text": "Официальный BotFather мессенджера Hydra.",
        "commands": [
            {"command": "newbot", "description": "Создать бота"},
            {"command": "mybots", "description": "Мои боты"},
            {"command": "token", "description": "Перевыпустить токен бота"},
            {"command": "help", "description": "Справка"},
        ],
        "system": True,
    }, system=True, featured=True))

    for name in sorted(bots):
        if name == "botfather":
            continue
        r = bots.get(name) or {}
        out.append(entry(name, r, system=bool(r.get("system")), featured=bool(r.get("system"))))

    return {"generatedAt": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()), "bots": out}


def public_rooms_snapshot():
    """Sanitized public rooms for landing pages (private rooms are never listed)."""
    def load():
        out = []
        for r in rooms():
            if not r.get("public"):
                continue
            out.append({
                "jid": r.get("jid"), "name": r.get("name"), "title": r.get("title"),
                "description": r.get("description") or "", "occupants": r.get("occupants"),
                "membersOnly": bool(r.get("membersOnly")), "moderated": bool(r.get("moderated")),
            })
        return out
    return {"generatedAt": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
            "rooms": cached("public-rooms", 30, load)}


def _landing_meta(kind, name):
    """(title, description, image_url) for a public landing/OpenGraph preview."""
    lname = (name or "").strip().lower()
    if kind in ("b", "u", "chat"):
        for bot in public_bots_snapshot().get("bots", []):
            if bot.get("name") == lname:
                image = "https://xmpp.h2onetwork.pro/api/public/bots/%s/avatar" % lname
                return (bot.get("displayName") or lname,
                        bot.get("description") or bot.get("about") or "Бот Hydra.", image)
    if kind in ("c", "join"):
        for room in public_rooms_snapshot().get("rooms", []):
            if room.get("name") == lname:
                return (room.get("title") or lname,
                        room.get("description") or "Канал Hydra.", "")
        return ("@" + lname, "Откройте канал в приложении Hydra.", "")
    if kind == "s":
        pack = sticker_pack_public(lname)
        if pack:
            desc = pack.get("description") or "Набор стикеров Hydra."
            return (pack.get("name") or "Набор стикеров",
                    "%s · %d установок" % (desc, pack.get("installs") or 0), "")
        return ("Набор стикеров", "Откройте набор стикеров в приложении Hydra.", "")
    if kind in ("u", "chat"):
        return ("@" + lname, "Пользователь Hydra.", "")
    return ("Hydra", "Откройте ссылку в приложении Hydra.", "")


def bot_avatar_bytes(name):
    """(mime, bytes) for a bot vCard PHOTO, or None. Used by public landing pages."""
    import base64 as _b64
    try:
        mime = (lines(ej(["get_vcard2", name, DOMAIN, "PHOTO", "TYPE"])) or [""])[-1].strip()
        b64 = "".join((lines(ej(["get_vcard2", name, DOMAIN, "PHOTO", "BINVAL"])) or [""])).strip()
        if mime not in ("image/png", "image/jpeg") or not b64:
            return None
        return mime, _b64.b64decode(b64)
    except Exception:
        return None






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

def cpu_percent():
    global _prev_cpu
    total, idle = read_cpu()
    if total <= 0: return 0.0
    if _prev_cpu is None:
        _prev_cpu = (total, idle); return 0.0
    pt, pi = _prev_cpu; _prev_cpu = (total, idle)
    dt = total - pt; di = idle - pi
    if dt <= 0: return 0.0
    return round(max(0.0, min(100.0, (1.0 - di / dt) * 100.0)), 1)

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
    roles = roles_load()
    rows=[]
    for u in registered_users():
        bare = u.split("/")[0].lower(); user = bare.split("@")[0]; host = u.split("@",1)[1] if "@" in u else DOMAIN
        n_sessions = sessions_by_bare.get(bare, 0)
        rows.append({
            "jid": u.split("/")[0], "localpart": user, "host": host,
            "online": bare in onlineBare, "sessions": n_sessions,
            "resources": n_sessions, "banned": user.lower() in banned or u.lower() in banned,
            "moderator": is_moderator(roles, bare), "registered": True, "role": "admin" if u.split("@")[0].lower()=="admin" else ("moderator" if is_moderator(roles, bare) else "user"),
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
    return {
        "user": {**base, "jid": bare},
        "sessions": sessions,
        "mamCount": mam,
        "offlineCount": offline,
        "lastActivity": last,
        "rooms": rooms_in,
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
    return name, None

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

def _per_user_int(command):
    def one(u):
        user, host = u.split("@",1) if "@" in u else (u, DOMAIN)
        try: return int(lines(ej([command, user, host]))[-1])
        except Exception: return 0
    return sum(parallel_map(one, registered_users()))

def mam_count():
    return _per_user_int("get_mam_count")

def offline_count():
    return _per_user_int("get_offline_count")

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

def acl_snapshot():
    import os
    import tempfile
    tmp_host_fd, tmp_host = tempfile.mkstemp(prefix="hg-admin-acl-", suffix=".yml"); os.close(tmp_host_fd)
    try: os.unlink(tmp_host)
    except FileNotFoundError: pass
    tmp_container = "/tmp/hg-admin-acl-" + os.urandom(8).hex() + ".yml"
    try:
        out, err, code = ej_result(["dump_config", tmp_container])
        if code != 0: raise RuntimeError("ejabberdctl_dump_config_failed")
        out, err, code = run(["docker","cp",CONTAINER + ":" + tmp_container, tmp_host], timeout=8)
        if code != 0: raise RuntimeError("docker_cp_dump_config_failed")
        try:
            import yaml
            with open(tmp_host, encoding="utf-8") as f: config = yaml.safe_load(f.read()) or {}
        except ImportError:
            raise RuntimeError("yaml_not_available")
        return {
            "acl": sanitize_config(config.get("acl", []), "acl"),
            "access_rules": sanitize_config(config.get("access_rules", {}), "access_rules"),
            "api_permissions": sanitize_config(config.get("api_permissions", []), "api_permissions"),
            "contentsExposed": False, "editable": False,
        }
    finally:
        run(["docker","exec",CONTAINER,"rm","-f",tmp_container], timeout=5)
        try: os.unlink(tmp_host)
        except FileNotFoundError: pass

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
PUBLIC_DOMAIN = os.environ.get("ADMIN_PUBLIC_DOMAIN", "xmpp.h2onetwork.pro")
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
        problems.append({"code": "ejabberd", "title": "ejabberd недоступен", "severity": "critical"})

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

# ---------------- Alerts (HaliGali bot / webhook / Telegram) ----------------
ALERT_WEBHOOK_URL = os.environ.get("ADMIN_ALERT_WEBHOOK_URL", "").strip()
ALERT_TELEGRAM_TOKEN = os.environ.get("ADMIN_ALERT_TELEGRAM_TOKEN", "").strip()
ALERT_TELEGRAM_CHAT_ID = os.environ.get("ADMIN_ALERT_TELEGRAM_CHAT_ID", "").strip()
ALERT_BOT_TOKEN = os.environ.get("ADMIN_ALERT_BOT_TOKEN", "").strip()
ALERT_BOT_NAME = os.environ.get("ADMIN_ALERT_BOT_NAME", "").strip()  # read token from /opt/botfather/bots.json
ALERT_CHAT_ID = os.environ.get("ADMIN_ALERT_CHAT_ID", "admin@localhost").strip()  # recipient JID in our messenger
ALERT_BOT_API = os.environ.get("ADMIN_ALERT_BOT_API", "http://172.17.0.1:8789").strip().rstrip("/")
ALERT_COOLDOWN = max(30, int(os.environ.get("ADMIN_ALERT_COOLDOWN", "300")))
_alert_lock = threading.Lock()
_alert_state = {"problems": {}, "last_sent": {}, "last_fail_login": 0}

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

def alerts_enabled():
    return bool(ALERT_WEBHOOK_URL or (ALERT_TELEGRAM_TOKEN and ALERT_TELEGRAM_CHAT_ID) or (_alert_bot_token() and ALERT_CHAT_ID))

def _format_alert(status, title, details=None, ok=False):
    # Uptime-Kuma-inspired structure, plain text for HaliGali messenger.
    icon = "✅" if ok else "🔴"
    state = "UP" if ok else "DOWN"
    ts = time.strftime("%Y-%m-%d %H:%M:%S %Z", time.localtime())
    lines = [
        f"{icon} {status} | ejabberd admin",
        "━━━━━━━━━━━━━━━━━━",
        f"Сервис: {title}",
        f"Статус: {state}",
    ]
    if details:
        for k, v in details.items():
            if v is None or v == "":
                continue
            lines.append(f"{k}: {v}")
    lines.append(f"Хост: {PUBLIC_DOMAIN}")
    lines.append(f"Время: {ts}")
    return "\n".join(lines)

def _alert_send(text):
    # best-effort; never raise
    import urllib.request
    payloads = []
    if ALERT_WEBHOOK_URL:
        payloads.append((ALERT_WEBHOOK_URL, {"text": text}, {}))
    if ALERT_TELEGRAM_TOKEN and ALERT_TELEGRAM_CHAT_ID:
        payloads.append((
            "https://api.telegram.org/bot%s/sendMessage" % ALERT_TELEGRAM_TOKEN,
            {"chat_id": ALERT_TELEGRAM_CHAT_ID, "text": text},
            {}
        ))
    bot_token = _alert_bot_token()
    if bot_token and ALERT_CHAT_ID and ALERT_BOT_API:
        payloads.append((
            "%s/bot%s/sendMessage" % (ALERT_BOT_API, bot_token),
            {"chat_id": ALERT_CHAT_ID, "text": text},
            {}
        ))
    for url, payload, headers in payloads:
        try:
            req = urllib.request.Request(url, data=json.dumps(payload).encode("utf-8"),
                                         headers={"Content-Type": "application/json", **headers}, method="POST")
            urllib.request.urlopen(req, timeout=10).read()
        except Exception as e:
            print(json.dumps({"time": int(time.time()*1000), "alert_error": str(e)[:200], "target": url.split("/")[2] if "://" in url else "local"}, ensure_ascii=False), flush=True)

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
                last = _alert_state["last_sent"].get("problem:" + code, 0)
                if now - last >= ALERT_COOLDOWN:
                    to_send.append(_format_alert("Проблема", p.get("title") or code,
                                                 {"Код": code, "Severity": p.get("severity", "critical")}, ok=False))
                    _alert_state["last_sent"]["problem:" + code] = now
        # recovered
        for code in list(prev.keys()):
            if code not in problems:
                last = _alert_state["last_sent"].get("recovery:" + code, 0)
                if now - last >= ALERT_COOLDOWN:
                    to_send.append(_format_alert("Восстановлено", code,
                                                 {"Код": code}, ok=True))
                    _alert_state["last_sent"]["recovery:" + code] = now
        _alert_state["problems"] = problems
    for msg in to_send:
        threading.Thread(target=_alert_send, args=(msg,), daemon=True).start()

def alert_failed_login_burst(ip, username):
    if not alerts_enabled():
        return
    now = time.time()
    with _alert_lock:
        # simple cooldown to avoid spam
        if now - _alert_state.get("last_fail_login", 0) < ALERT_COOLDOWN:
            return
        _alert_state["last_fail_login"] = now
    msg = _format_alert("Безопасность", "Всплеск неудачных логинов",
                        {"IP": ip, "Пользователь": username, "Действие": "проверьте журнал"}, ok=False)
    threading.Thread(target=_alert_send, args=(msg,), daemon=True).start()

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
    ("status", 10, status_snapshot, False),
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

# ---------------- Admin auth (single admin, no registration) ----------------
import secrets
import hashlib

ADMIN_USERNAME = os.environ.get("ADMIN_USERNAME", "admin").strip() or "admin"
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
_login_attempts = {}
_auth_lock = threading.Lock()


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


def _new_session(user, ip="", ua=""):
    token = secrets.token_urlsafe(32)
    csrf = secrets.token_urlsafe(32)
    sid = secrets.token_hex(8)
    with _auth_lock:
        _sessions[token] = {
            "user": user,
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



# --- public registration: image captcha + rate limits -----------------------
_captcha_lock = threading.Lock()
_captchas = {}  # id -> (code_lower, expiry_ts, ip)
_reg_lock = threading.Lock()
_reg_buckets = {}  # (bucket, ip) -> [timestamps]
_reg_success = deque()
_RESERVED_LOCALPARTS = {
    "admin", "root", "support", "botfather", "hydra", "localhost", "system",
    "moderator", "help", "abuse", "postmaster", "webmaster", "ejabberd",
    "conference", "pubsub",
}

def _auth_rate_limited(bucket, ip, limit, window):
    now = time.time()
    key = (bucket, ip or "unknown")
    with _reg_lock:
        lst = [t for t in _reg_buckets.get(key, []) if now - t < window]
        _reg_buckets[key] = lst
        return len(lst) >= limit

def _auth_record(bucket, ip):
    with _reg_lock:
        _reg_buckets.setdefault((bucket, ip or "unknown"), []).append(time.time())

def _valid_reg_username(user):
    if not user or len(user) < 3 or len(user) > 30:
        return False
    if user.endswith("_bot") or user in _RESERVED_LOCALPARTS:
        return False
    return bool(re.fullmatch(r"[a-z][a-z0-9_]*", user))

def _make_captcha_png(code):
    import io, random
    from PIL import Image, ImageDraw, ImageFont
    rnd = random.Random(secrets.randbits(64))
    W, H = 220, 64
    img = Image.new("RGB", (W, H), (23, 31, 45))
    d = ImageDraw.Draw(img)
    for _ in range(320):
        x = rnd.randrange(W); y = rnd.randrange(H); c = rnd.randrange(50, 110)
        d.point((x, y), fill=(c, c + 10, c + 30))
    for li in range(2):
        y0 = rnd.randrange(8, H - 8)
        col = (rnd.randrange(70, 130), rnd.randrange(90, 150), rnd.randrange(120, 180))
        pts = [(x, y0 + int(6 * math.sin(x / 18.0 + li))) for x in range(0, W, 6)]
        d.line(pts, fill=col, width=2)
    font_path = "/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf"
    x = 18
    for ch in code:
        size = rnd.randint(30, 38)
        try:
            f = ImageFont.truetype(font_path, size)
        except Exception:
            f = ImageFont.load_default()
        tile = Image.new("RGBA", (46, 54), (0, 0, 0, 0))
        td = ImageDraw.Draw(tile)
        col = (230, 240, 255) if rnd.random() < 0.7 else (140, 220, 255)
        td.text((4, 6), ch, font=f, fill=col + (255,))
        try:
            tile = tile.rotate(rnd.uniform(-12, 12), expand=True, resample=Image.BICUBIC)
        except Exception:
            tile = tile.rotate(rnd.uniform(-12, 12), expand=True)
        img.paste(tile, (x, rnd.randint(2, 10)), tile)
        x += 38
    buf = io.BytesIO()
    img.save(buf, "PNG")
    return buf.getvalue()

class Handler(BaseHTTPRequestHandler):
    timeout = 60  # drop connections that stall (slowloris)
    def log_message(self, fmt, *args): pass
    def send_json(self, obj, status=200):
        body = json.dumps(obj, ensure_ascii=False).encode()
        self.send_response(status); self.send_header("Content-Type","application/json; charset=utf-8")
        self.send_header("Cache-Control","no-store"); self.send_header("Content-Length",str(len(body)))
        if getattr(self, "path", "").startswith("/api/public/"):
            self.send_header("Access-Control-Allow-Origin", "*")
        self.end_headers(); self.wfile.write(body)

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
        st = cached("status", 10, status_snapshot, allow_stale=False)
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
        public = {"/api/health", "/api/login", "/api/session", "/api/public/bots"}
        if path in public and method == "GET":
            return True
        if method == "GET" and path.startswith("/api/public/"):
            return True
        if path == "/api/login" and method == "POST":
            return True
        if path == "/api/auth/captcha" and method == "GET":
            return True
        if path == "/api/auth/register" and method == "POST":
            return True
        # Public sticker packs: publishing from the app and counting installs
        # are anonymous, protected by per-IP rate limits inside the handler.
        if method == "POST" and path == "/api/public/stickers":
            return True
        if method == "POST" and re.fullmatch(r"/api/public/stickers/[a-z0-9]{6,32}/install", path):
            return True
        _token, sess = self._auth_session()
        if not sess:
            self._reject_unauthorized()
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

    def serve_landing(self, path):
        """Landing page with per-entity OpenGraph tags (link previews unfurl
        channel/group/bot name, description and bot photo like website links)."""
        m = re.fullmatch(r"/(c|join|chat|u|b|s)/([a-z0-9._-]+)", path or "")
        kind = m.group(1) if m else ""
        name = m.group(2) if m else ""
        title, desc, image = _landing_meta(kind, name)
        template = None
        for cand in (os.path.join(STATIC_ROOT, "landing", "link.html"),
                     os.path.join(STATIC_ROOT, "link.html"),
                     "/opt/haligali-server-admin/landing/link.html"):
            try:
                with open(cand, encoding="utf-8") as f:
                    template = f.read()
                break
            except OSError:
                continue
        if template is None:
            template = ("<!doctype html><html lang=\"ru\"><head><meta charset=\"utf-8\">"
                        "<title>Hydra</title></head><body><h1>Hydra</h1>"
                        "<p>Откройте ссылку в приложении Hydra.</p></body></html>")
        metas = [
            '<meta property="og:type" content="website">',
            '<meta property="og:site_name" content="Hydra">',
            '<meta property="og:title" content="%s">' % _html.escape(title, quote=True),
            '<meta property="og:description" content="%s">' % _html.escape(desc, quote=True),
            '<meta name="description" content="%s">' % _html.escape(desc, quote=True),
            '<meta name="twitter:card" content="summary">',
            '<meta name="twitter:title" content="%s">' % _html.escape(title, quote=True),
            '<meta name="twitter:description" content="%s">' % _html.escape(desc, quote=True),
        ]
        if image:
            metas.append('<meta property="og:image" content="%s">' % _html.escape(image, quote=True))
            metas.append('<meta name="twitter:image" content="%s">' % _html.escape(image, quote=True))
        head = "<title>%s — Hydra</title>\n%s" % (_html.escape(title), "\n".join(metas))
        if "<title>Hydra — открыть ссылку</title>" in template:
            out = template.replace("<title>Hydra — открыть ссылку</title>", head, 1)
        elif "</head>" in template:
            out = template.replace("</head>", head + "\n</head>", 1)
        else:
            out = head + template
        body = out.encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "text/html; charset=utf-8")
        self.send_header("Cache-Control", "public, max-age=60")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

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

    def _auth_captcha(self):
        import base64 as _b64
        ip = self.client_ip()
        if _auth_rate_limited("captcha", ip, 30, 3600):
            return self.send_json({"error": "rate_limited"}, 429)
        _auth_record("captcha", ip)
        alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        code = "".join(secrets.choice(alphabet) for _ in range(5))
        cid = secrets.token_urlsafe(18)
        try:
            png = _make_captcha_png(code)
        except Exception:
            return self.send_json({"error": "captcha_unavailable"}, 503)
        now = time.time()
        with _captcha_lock:
            for k in [k for k, v in _captchas.items() if v[1] < now]:
                del _captchas[k]
            _captchas[cid] = (code.lower(), now + 300, ip)
        return self.send_json({"id": cid, "image": _b64.b64encode(png).decode(), "expires_in": 300})

    def _auth_register(self, body):
        ip = self.client_ip()
        if _auth_rate_limited("register", ip, 8, 3600):
            return self.send_json({"error": "rate_limited"}, 429)
        _auth_record("register", ip)
        user = (body.get("username") or "").strip().lower()
        password = body.get("password") or ""
        cid = (body.get("captcha_id") or "").strip()
        answer = (body.get("captcha") or "").strip().lower()
        if not _valid_reg_username(user):
            return self.send_json({"error": "bad_username"}, 400)
        if not password or len(password) < 6 or len(password) > 256:
            return self.send_json({"error": "bad_password"}, 400)
        with _captcha_lock:
            entry = _captchas.pop(cid, None)
        if not entry or entry[1] < time.time() or entry[2] != ip or entry[0] != answer:
            return self.send_json({"error": "bad_captcha"}, 400)
        now = time.time()
        with _reg_lock:
            while _reg_success and now - _reg_success[0] >= 86400:
                _reg_success.popleft()
            if len(_reg_success) >= 60:
                return self.send_json({"error": "rate_limited"}, 429)
        if user in lines(_ej_run(["registered_users", DOMAIN], timeout=15)[0]):
            return self.send_json({"error": "login_taken"}, 409)
        ej(["register", user, DOMAIN, password], timeout=15)
        if user not in lines(_ej_run(["registered_users", DOMAIN], timeout=15)[0]):
            return self.send_json({"error": "register_failed"}, 502)
        with _reg_lock:
            _reg_success.append(now)
        try:
            self.audit("user.register_public", user, "ok", "", user)
        except Exception:
            pass
        return self.send_json({"ok": True, "user": user})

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
                return self.send_json({"authenticated": True, "user": sess.get("user"), "csrfToken": sess.get("csrf")})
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
            elif path.startswith("/api/rooms/") and len(path.split("/")) == 4:
                room = urllib.parse.unquote(path.split("/")[3]).strip().lower()
                if not safe_name(room):
                    return self.send_json({"error":"bad_room_name"},400)
                self.send_json(room_detail(room))
            elif path == "/api/bans": self.send_json(cached("bans", 10, bans_snapshot))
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
            elif path == "/api/roles": self.send_json({"roles": roles_load()})
            elif path == "/api/reports":
                reps = list(reversed(reports_load()))
                self.send_json({"reports": reps, "counts": {"new": sum(1 for r in reps if r.get("status") == "new")}})
            elif path == "/api/public/bots": self.send_json(public_bots_snapshot())
            elif path == "/api/public/roles": self.send_json(public_roles_snapshot())
            elif path == "/api/public/users":
                qs = urllib.parse.parse_qs(parsed.query)
                self.send_json(public_users_snapshot((qs.get("q") or [""])[0]))
            elif path == "/api/public/rooms": self.send_json(public_rooms_snapshot())
            elif path.startswith("/api/public/stickers/"):
                pid = path.rsplit("/", 1)[-1]
                pack = sticker_pack_public(pid)
                if pack is None:
                    self.send_json({"error": "not_found"}, 404)
                else:
                    self.send_json(pack)
            elif path.startswith("/api/public/bots/") and path.endswith("/avatar"):
                self.send_bot_avatar(path)
            elif path == "/api/warm": self.send_json(warm_status())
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
                            "ip": s.get("ip") or "",
                            "ua": s.get("ua") or "",
                            "created": int((s.get("created") or 0) * 1000),
                            "expires": int((s.get("expires") or 0) * 1000),
                            "current": t == token,
                        })
                items.sort(key=lambda x: x.get("created") or 0, reverse=True)
                self.send_json({"items": items, "total": len(items)})
            elif path == "/api/metrics":
                return self.send_prometheus()
            elif path == "/api/status": self.send_json(cached("status", 10, status_snapshot, allow_stale=False))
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
                st = cached("status", 10, status_snapshot, allow_stale=False)
                self.send_json({"ok": bool(st.get("ok")), "checkedAt": st.get("checkedAt"), "problems": len(st.get("problems") or [])})
            elif path == "/api/auth/captcha":
                self._auth_captcha()
            elif path.startswith("/api/"): self.send_json({"error":"not_found","path":path},404)
            elif re.fullmatch(r"/(c|join|chat|u|b|s)/[a-z0-9._-]+", path) or path == "/share":
                self.serve_landing(path)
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
                if not ADMIN_PASSWORD:
                    self.audit("admin.login_failed", username[:32], result="failed", details="admin_password_not_set", user=username[:120])
                    return self.send_json({"error": "admin_password_not_set"}, 503)
                if _user_match(username) and _pw_match(password, ADMIN_PASSWORD):
                    token, csrf = _new_session(username, ip=ip, ua=self.headers.get("User-Agent", ""))
                    body = json.dumps({"ok": True, "user": username, "csrfToken": csrf}, ensure_ascii=False).encode()
                    self.send_response(200); self.send_header("Content-Type","application/json; charset=utf-8")
                    self.send_header("Cache-Control","no-store"); self.send_header("Content-Length",str(len(body)))
                    self.send_header("Set-Cookie", self._set_session_cookie(token, SESSION_TTL)); self.end_headers(); self.wfile.write(body)
                    self.audit("admin.login", username, user=username); return
                self.audit("admin.login_failed", username[:32], result="failed", details="invalid_credentials", user=username[:120])
                return self.send_json({"error": "invalid_credentials"}, 401)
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
            if path == "/api/public/stickers":
                ip = self.client_ip()
                if not sticker_rate_ok("publish", ip, 20, 3600):
                    return self.send_json({"error": "rate_limited"}, 429)
                pack, err = sticker_register(body, ip)
                if err:
                    return self.send_json({"error": err}, 400)
                print(json.dumps({"time": int(time.time() * 1000),
                                  "action": "stickers.publish",
                                  "target": pack.get("id"), "ip": ip},
                                 ensure_ascii=False), flush=True)
                return self.send_json({"ok": True, **pack}, 201)
            if re.fullmatch(r"/api/public/stickers/[a-z0-9]{6,32}/install", path):
                ip = self.client_ip()
                if not sticker_rate_ok("install", ip, 120, 3600):
                    return self.send_json({"error": "rate_limited"}, 429)
                pid = path.split("/")[-2]
                result, err = sticker_install(pid, ip)
                if err:
                    return self.send_json({"error": err}, 404)
                print(json.dumps({"time": int(time.time() * 1000),
                                  "action": "stickers.install",
                                  "target": pid, "ip": ip}, ensure_ascii=False), flush=True)
                return self.send_json(result)
            if path == "/api/auth/register":
                return self._auth_register(body)
            invalidate_caches()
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
            if path == "/api/backup":
                name, err = create_ejabberd_backup()
                if err:
                    return self.send_json({"error":"backup_failed","details":str(err)[:300]},502)
                self.audit("backup.create", name)
                return self.send_json({"ok":True,"name":name})
            if path == "/api/admin/sessions/revoke":
                token, _sess = self._auth_session()
                sid = str(body.get("sid") or "").strip()
                all_except_current = bool(body.get("all_except_current"))
                revoked = 0
                with _auth_lock:
                    for t,s in list(_sessions.items()):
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
                preview = {"mamCount": mam_count(), "type": typ, "days": days}
                if dry:
                    return self.send_json({"ok":True,"dryRun":True,"preview":preview, "warning":"Удаление необратимо. Отправьте dryRun:false для выполнения."})
                out, err, code = ej_result(["delete_old_mam_messages", typ, str(days)], timeout=120)
                if code != 0:
                    return self.send_json({"error":"mam_purge_failed","details":(err or out or "")[:300]},502)
                self.audit("maintenance.mam_purge", "%s:%sd" % (typ, days), details=(out or "")[:200])
                return self.send_json({"ok":True,"dryRun":False,"result":(out or "").strip(),"preview":preview})
            if path == "/api/maintenance/offline/purge":
                dry = bool(body.get("dryRun", True))
                preview = {"offline": offline_count()}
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
                            self.audit("user." + action, localpart, details="bulk")
                            results.append({"user": localpart, "ok": True})
                        else:
                            results.append({"user": localpart, "ok": False, "error": (err or "failed")[:120]})
                    except Exception as e:
                        results.append({"user": localpart, "ok": False, "error": str(e)[:120]})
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
            if len(parts)==4 and parts[:2]==["api","users"] and parts[3]=="moderator":
                user=(parts[2] or "").strip().lower()
                if not valid_localpart(user): return self.send_json({"error":"bad_localpart"},400)
                bare = user + "@" + DOMAIN
                roles = roles_load()
                if body.get("on"):
                    roles[bare] = {"role": "moderator", "grantedBy": "admin-panel",
                                   "ts": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())}
                else:
                    roles.pop(bare, None)
                roles_save(roles)
                self.audit("user.moderator", bare + ":" + ("on" if body.get("on") else "off"))
                return self.send_json({"ok": True, "moderator": bool(body.get("on"))})
            if len(parts)==4 and parts[:2]==["api","reports"] and parts[3]=="action":
                rid = (parts[2] or "").strip()
                action = str(body.get("action") or "").strip()
                reports = reports_load()
                report = next((r for r in reports if str(r.get("id")) == rid), None)
                if not report: return self.send_json({"error":"report_not_found"},404)
                target = str(report.get("targetJid") or "")
                user, host = (target.split("@",1)+[DOMAIN])[:2] if "@" in target else (target, DOMAIN)
                room_jid = str(report.get("roomJid") or "")
                room = room_jid.split("@")[0] if "@" in room_jid else ""
                if action in ("ban_room", "unban_room") and not valid_localpart(room):
                    return self.send_json({"error":"bad_room"},400)
                if action in ("ban_room", "ban_global", "unban_room", "unban_global") and not valid_localpart(user):
                    return self.send_json({"error":"bad_user"},400)
                if action == "ban_room":
                    ej(["set_room_affiliation", room, MUC_SERVICE, user, host, "outcast"])
                elif action == "unban_room":
                    ej(["set_room_affiliation", room, MUC_SERVICE, user, host, "none"])
                elif action == "ban_global":
                    ej(["ban_account", user, DOMAIN, "report " + rid])
                elif action == "unban_global":
                    ej(["unban_account", user, DOMAIN])
                elif action not in ("dismiss", "resolve"):
                    return self.send_json({"error":"bad_action"},400)
                report["action"] = action
                report["status"] = "dismissed" if action == "dismiss" else ("resolved" if action == "resolve" else "actioned")
                reports_save(reports)
                self.audit("report.action", rid + ":" + action)
                return self.send_json({"ok": True, "report": report})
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
            if len(parts)==3 and parts[:2]==["api","rooms"]:
                room=(parts[2] or "").strip().lower(); 
                if not safe_name(room): return self.send_json({"error":"bad_room_name"},400)
                try:
                    detail = room_detail(room)
                    write_json_backup("room-" + room, {"room": detail, "deletedAt": int(time.time()*1000)})
                except Exception:
                    pass
                ej(["destroy_room",room,MUC_SERVICE]); self.audit("room.destroy",room); return self.send_json({"ok":True})
            if len(parts)==3 and parts[:2]==["api","users"]:
                user=(parts[2] or "").strip().lower(); 
                if not valid_localpart(user): return self.send_json({"error":"bad_localpart"},400)
                ej(["unregister", user, DOMAIN]); self.audit("user.delete", user); return self.send_json({"ok": True})
            if len(parts) == 3 and parts[:2] == ["api", "bots"]:
                name = (parts[2] or "").strip().lower()
                if not BOT_NAME_RE.match(name):
                    return self.send_json({"error": "bad_bot_name"}, 400)
                bots = bots_load()
                ej(["unregister", name, DOMAIN])
                bots.pop(name, None)
                bots_save(bots)
                self.audit("bot.delete", name)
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
