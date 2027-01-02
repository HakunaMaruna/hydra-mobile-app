"""Public API (unauthenticated, rate-limited, safe fields only):
roles/bots/users/rooms/stickers directory, image captcha,
registration, sticker publish/install.
Вынесено из api.py дословно (P2)."""
import base64
import hashlib
import io
import ipaddress
import json
import os
import re
import secrets
import socket
import threading
import time
import urllib.parse
from hg_panel.core import rooms_cached, BOT_NAME_RE, DOMAIN, MUC_SERVICE, bots_load, cached, ej, ej_secret, invalidate_caches, lines, registered_users, room_detail, rooms  # noqa: F401
try:
    from hg_panel import mail_admin as _mail_admin  # noqa: F401
except Exception:  # pragma: no cover
    _mail_admin = None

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
    "admin", "administrator", "botfather", "botfather_bot", "support", "system", "root", "owner",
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

_TAG_TOKEN_RE = re.compile(r"^[\w-]{1,24}$")

def normalize_tags(raw):
    """Canonical discovery tags from a list or a comma/space string.

    One normalization contract shared by bots and rooms: lowercase, leading
    '#' stripped, trailing punctuation stripped, unicode word chars only
    (Cyrillic included), deduped, at most 8 tags of at most 24 chars.
    """
    if isinstance(raw, str):
        parts = re.split(r"[,\s]+", raw)
    elif isinstance(raw, (list, tuple)):
        parts = []
        for item in raw:
            parts.extend(re.split(r"[,\s]+", str(item)))
    else:
        return []
    out = []
    for p in parts:
        t = p.strip().lower().lstrip("#").rstrip(".,!?;:")
        if t and _TAG_TOKEN_RE.match(t) and t not in out:
            out.append(t)
            if len(out) >= 8:
                break
    return out

def _is_system_bot(name, r):
    # True system bots only: BotFather/Support (owner="system"). A bot run
    # under a user account (e.g. hydra_updates_bot owned by alice) is NOT
    # system even if its record carries a stale system flag.
    return name in ("botfather", "botfather_bot", "support") or (((r or {}).get("owner") or "") == "system")

def _public_bot_entry(name, r):
    r = r or {}
    is_system = _is_system_bot(name, r)
    return {
        "name": name,
        "jid": name + "@" + DOMAIN,
        "username": name,
        "displayName": r.get("displayName") or r.get("display_name") or name,
        "owner": r.get("owner") or "",
        "system": is_system,
        "featured": bool(r.get("featured")),
        "description": r.get("description") or "",
        "about": r.get("about_text") or r.get("about") or "",
        "commands": r.get("commands") or [],
        "created": r.get("created") or "",
        # Fail-closed: a bot is public only after an explicit publish
        # (/public on). A missing key means private — legacy records and
        # panel-created bots without the key must not leak into the catalog.
        # True system bots are always public.
        "public": r.get("public") is True or is_system,
        "moderation_status": str(r.get("moderation_status") or "approved"),
        "tags": normalize_tags(r.get("tags")),
    }

def _bot_moderation_approved(rec):
    """Статус модерации бота: отсутствие поля = одобрен (legacy-записи)."""
    st = str((rec or {}).get("moderation_status") or "approved").strip().lower()
    return st in ("approved", "")


def public_bots():
    bots = bots_load()
    entries = [_public_bot_entry(name, bots[name]) for name in bots
               if ((bots[name] or {}).get("public") is True
                   and _bot_moderation_approved(bots[name]))
               or _is_system_bot(name, bots[name])]
    if "botfather_bot" not in bots:
        # System BotFather lives outside bots.json but is part of the catalog.
        entries.append(_public_bot_entry("botfather_bot", {
            "owner": "system", "featured": True, "public": True, "tags": [],
            "description": "Создаёт ботов Hydra, выдаёт токены и помогает управлять ими.",
        }))
    entries.sort(key=lambda e: (e["name"] != "botfather_bot", e["name"]))
    return {"bots": entries}

# ---------------- Per-account bots + favorites (mobile app) ----------------
BOT_FAVORITES_FILE = os.environ.get("BOT_FAVORITES_FILE", "/var/lib/hg-server-admin/bot_favorites.json")
_FAV_RE = re.compile(r"^[a-z][a-z0-9_]{1,25}_bot$")
_FAV_SYSTEM = {"botfather", "botfather_bot", "tokenbot", "support"}

def my_bots(owner_bare):
    """All bots owned by the caller, including ones hidden from the catalog."""
    bots = bots_load()
    out = [_public_bot_entry(name, rec) for name, rec in sorted(bots.items())
           if (rec or {}).get("owner") == owner_bare]
    return {"bots": out}

def _fav_validate(name):
    name = (name or "").strip().lower()
    return name if (name in _FAV_SYSTEM or _FAV_RE.match(name)) else ""

def _fav_load():
    try:
        with open(BOT_FAVORITES_FILE, "r", encoding="utf-8") as f:
            data = json.load(f)
        return data if isinstance(data, dict) else {}
    except Exception:
        return {}

def _fav_save_unlocked(data):
    tmp = BOT_FAVORITES_FILE + ".tmp-%d" % os.getpid()
    fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as f:
            json.dump(data, f, ensure_ascii=False, sort_keys=True)
            f.flush()
            os.fsync(f.fileno())
    except Exception:
        try:
            os.unlink(tmp)
        except Exception:
            pass
        raise
    os.replace(tmp, BOT_FAVORITES_FILE)

def bot_favorites(owner_bare):
    raw = _fav_load().get(owner_bare) or []
    return sorted({n for n in (_fav_validate(str(x)) for x in raw) if n})

def bot_favorite_set(owner_bare, name, fav):
    name = _fav_validate(name)
    if not name:
        return bot_favorites(owner_bare)
    import fcntl
    os.makedirs(os.path.dirname(BOT_FAVORITES_FILE), exist_ok=True)
    with open(BOT_FAVORITES_FILE + ".lock", "a+") as lock_f:
        fcntl.flock(lock_f, fcntl.LOCK_EX)
        data = _fav_load()
        cur = set(bot_favorites(owner_bare))
        if fav:
            cur.add(name)
        else:
            cur.discard(name)
        if len(cur) > 200:
            cur = set(sorted(cur)[:200])
        data[owner_bare] = sorted(cur)
        _fav_save_unlocked(data)
        return sorted(cur)

# Avatar files live on disk under a predictable name, so serving one is the
# only thing that turns a guessed bot name into a picture. Kept in a module
# constant so tests can point it at a temporary directory.
BOT_AVATARS_DIR = os.environ.get("BOT_AVATARS_DIR", "/opt/botfather/avatars")


def _bot_is_public(name):
    """Fail-closed: a bot is public only with an explicit ``public: true``.

    System bots (BotFather and friends) are always public. Anything else —
    a missing key, ``false``, or an unknown name — must look like it does not
    exist, otherwise a private bot leaks through a predictable URL.
    """
    record = bots_load().get(name)
    if record is None:
        return False
    return _is_system_bot(name, record) or (
        (record or {}).get("public") is True and _bot_moderation_approved(record))


def public_bot_avatar(name):
    if not BOT_NAME_RE.match(name or "") and name not in ("botfather", "botfather_bot"):
        return None
    # Check visibility before touching the filesystem: a private bot must not
    # even reveal that an avatar file exists.
    if not _bot_is_public(name):
        return None
    for ext, ctype in ((".png", "image/png"), (".jpg", "image/jpeg"),
                       (".jpeg", "image/jpeg"), (".webp", "image/webp")):
        path = os.path.join(BOT_AVATARS_DIR, "%s%s" % (name, ext))
        try:
            with open(path, "rb") as f:
                return f.read(), ctype
        except Exception:
            continue
    return None

def public_users(q):
    q = str(q or "").strip().lower().lstrip("@")
    # Defensive bound: keep min length 2 (anti-enumeration) and cap query size.
    q = q[:64]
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

# Per-room version and change time (remediation 4.5.1). The mobile client
# keeps the last version it saw and asks for ?since=<ms> deltas, so an
# unchanged room is not re-applied on every catalog open.
ROOM_VERSIONS_FILE = os.environ.get("ROOM_VERSIONS_FILE",
                                    "/var/lib/hg-server-admin/room_versions.json")

def _room_versions_load():
    try:
        with open(ROOM_VERSIONS_FILE, "r", encoding="utf-8") as f:
            data = json.load(f)
        return data if isinstance(data, dict) else {}
    except Exception:
        return {}

def _room_versions_save(data):
    try:
        folder = os.path.dirname(ROOM_VERSIONS_FILE)
        if folder:
            os.makedirs(folder, exist_ok=True)
        tmp = ROOM_VERSIONS_FILE + ".tmp-%d" % os.getpid()
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump(data, f, ensure_ascii=False, sort_keys=True)
        os.replace(tmp, ROOM_VERSIONS_FILE)
    except Exception:
        pass

def _room_version(entry):
    """Short stable hash of the fields a client caches. Live counters such as
    occupants/subscribers change every minute and must not bump the version."""
    stable = {k: entry.get(k) for k in
              ("name", "title", "description", "moderated", "membersOnly", "tags")}
    raw = json.dumps(stable, ensure_ascii=False, sort_keys=True).encode("utf-8")
    return hashlib.sha1(raw).hexdigest()[:12]

MAX_ROOMS_PAGE = 200

def _int_or_zero(value):
    try:
        return int(float(value or 0))
    except Exception:
        return 0


def _is_comment_thread(jid):
    """Comment threads live in <channel>_comments@conference.<service>: they are
    storage for a channel's posts, not public rooms in their own right. The
    mobile catalog and the public room directory must not expose them as
    separate channels/groups (their comments would look like posts of a room)."""
    local = (jid or "").split("@", 1)[0].strip().lower()
    return local.endswith("_comments")


def public_rooms(since=None, limit=None, offset=None):
    """Public room list with optional delta sync and pagination.

    ``since`` returns only rooms changed after that millisecond stamp.
    ``limit``/``offset`` page the result (5.1.3); ``total`` and ``hasMore``
    describe the whole filtered list.

    A room's version timestamp is written only when the room is actually
    returned. Otherwise a paged client could advance its ``since`` cursor and
    never see the rooms of the later pages.
    """
    since_ms = _int_or_zero(since)
    raw_limit = _int_or_zero(limit)
    # Backward compat: existing Android clients request /api/public/rooms without
    # limit and do not paginate. Keep uncapped default for no-limit requests, but
    # apply a hard safety ceiling; explicit limit is capped to MAX_ROOMS_PAGE.
    hard_max = 2000
    if raw_limit > 0:
        limit = min(MAX_ROOMS_PAGE, raw_limit)
    else:
        limit = hard_max
    # Bound offset to avoid pathological deep scans from untrusted input.
    offset = max(0, min(100000, _int_or_zero(offset)))
    rows = rooms_cached()
    store = _room_tags_load()
    versions = _room_versions_load()
    now = int(time.time() * 1000)
    pending = []
    for r in rows or []:
        if not r.get("public"):
            continue
        jid = r.get("jid") or ((r.get("name") or "") + "@" + MUC_SERVICE)
        if _is_comment_thread(jid):
            continue
        entry = {
            "name": r.get("name"), "title": r.get("title") or r.get("name"),
            "jid": jid,
            "description": r.get("description") or "",
            "moderated": bool(r.get("moderated")),
            "occupants": r.get("occupants"),
            "subscribers": r.get("subscribers"),
            "membersOnly": bool(r.get("membersOnly")),
            # Private/unlisted rooms never reach this list, so their tags
            # cannot leak through tag search either.
            "tags": normalize_tags(store.get(jid) or []),
        }
        version = _room_version(entry)
        seen = versions.get(jid)
        if not isinstance(seen, dict) or seen.get("version") != version:
            seen = {"version": version, "updatedAt": now}
        updated_at = int(seen.get("updatedAt") or now)
        if since_ms and updated_at <= since_ms:
            continue
        entry["version"] = version
        entry["updatedAt"] = updated_at
        pending.append((jid, entry, seen))
    total = len(pending)
    page = pending[offset:]
    if limit:
        page = page[:limit]
    last = offset + len(page)
    dirty = False
    for jid, _entry, seen in page:
        if versions.get(jid) != seen:
            versions[jid] = seen
            dirty = True
    if dirty:
        _room_versions_save(versions)
    out = [entry for _jid, entry, _seen in page]
    return {"rooms": out, "serverTime": now, "total": total,
            "hasMore": last < total}

# ---------------- Room tags (channel/group discovery) ----------------
# ejabberd MUC has no tags room option, so tags live in a panel-side JSON
# store keyed by room bare JID, mirroring the bot_favorites.json pattern.
# Only the room owner/admin may set them (affiliation-checked below); the
# mobile app keeps a local mirror in ChannelSettings for offline search.
ROOM_TAGS_FILE = os.environ.get("ROOM_TAGS_FILE", "/var/lib/hg-server-admin/room_tags.json")

def _room_tags_load():
    try:
        with open(ROOM_TAGS_FILE, "r", encoding="utf-8") as f:
            data = json.load(f)
        return data if isinstance(data, dict) else {}
    except Exception:
        return {}

def _room_tags_save_unlocked(data):
    tmp = ROOM_TAGS_FILE + ".tmp-%d" % os.getpid()
    fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as f:
            json.dump(data, f, ensure_ascii=False, sort_keys=True)
            f.flush()
            os.fsync(f.fileno())
    except Exception:
        try:
            os.unlink(tmp)
        except Exception:
            pass
        raise
    os.replace(tmp, ROOM_TAGS_FILE)

def room_tags_set(caller_bare, room_name, raw_tags):
    """Set discovery tags for a room; caller must be its owner/admin.

    Returns (jid, tags, error_key) — error_key is None on success.
    """
    name = (room_name or "").strip().lower()
    if "@" in name:
        name = name.split("@", 1)[0]
    if not re.fullmatch(r"[a-z0-9_.\-]{1,64}", name):
        return None, None, "bad_room"
    jid = name + "@" + MUC_SERVICE
    rows = rooms_cached() or []
    if not any((r.get("name") or "") == name for r in rows):
        return None, None, "room_not_found"
    caller = (caller_bare or "").strip().lower()
    allowed = False
    try:
        detail = room_detail(name)
    except Exception:
        detail = {}
    for a in detail.get("affiliations") or []:
        if (a.get("jid") or "").strip().lower() == caller \
                and (a.get("affiliation") or "").strip().lower() in ("owner", "admin"):
            allowed = True
            break
    if not allowed:
        for line in lines(ej(["get_room_owners", name, MUC_SERVICE])):
            tok = line.split()
            if tok and tok[0].strip().lower() == caller:
                allowed = True
                break
    if not allowed:
        return None, None, "forbidden"
    tags = normalize_tags(raw_tags)
    import fcntl
    os.makedirs(os.path.dirname(ROOM_TAGS_FILE), exist_ok=True)
    with open(ROOM_TAGS_FILE + ".lock", "a+") as lock_f:
        fcntl.flock(lock_f, fcntl.LOCK_EX)
        data = _room_tags_load()
        if tags:
            data[jid] = tags
        else:
            data.pop(jid, None)
        _room_tags_save_unlocked(data)
    return jid, tags, None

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

MAX_STICKERS_PAGE = 500

def public_sticker_list(limit=None):
    # Bound catalog size to avoid returning an unbounded sticker list.
    try:
        limit_n = int(limit) if limit is not None and str(limit) != "" else MAX_STICKERS_PAGE
    except Exception:
        limit_n = MAX_STICKERS_PAGE
    limit_n = max(1, min(MAX_STICKERS_PAGE, limit_n))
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
                        "type": pack.get("type") or "regular",
                        "author": pack.get("author") or "",
                        "installs": int(pack.get("installs") or 0)})
            if len(out) >= limit_n:
                break
    return {"stickers": out}

def _is_public_http_url(url, cache=None):
    """SSRF guard for user-supplied sticker URLs (audit #19), mirroring
    Bot API _assert_public_url: http(s) only, host must resolve
    exclusively to globally-routable addresses. Verdicts are cached per
    hostname for the duration of one publish call."""
    u = urllib.parse.urlparse(str(url))
    if u.scheme not in ("http", "https") or not u.hostname:
        return False
    host = u.hostname.lower()
    if cache is not None and host in cache:
        return cache[host]
    ok = False
    try:
        infos = socket.getaddrinfo(host, None)
        ok = bool(infos) and all(
            ipaddress.ip_address(info[4][0]).is_global for info in infos)
    except Exception:
        ok = False
    if cache is not None:
        cache[host] = ok
    return ok


def public_sticker_publish(body):
    name = str(body.get("name") or "").strip()
    desc = str(body.get("description") or "").strip()
    items = body.get("items")
    if not name or len(name) > 120 or len(desc) > 500:
        return None, "bad_pack"
    if not isinstance(items, list) or not items or len(items) > 500:
        return None, "bad_pack"
    pack_type = str(body.get("type") or "regular").strip().lower()
    if pack_type not in ("regular", "emoji"):
        pack_type = "regular"
    author = str(body.get("author") or "").strip()[:64]
    clean = []
    url_cache = {}
    for it in items:
        if not isinstance(it, dict):
            return None, "bad_pack"
        entry = {}
        for k in ("type", "value", "url", "key", "mime", "name", "alt", "keywords"):
            v = it.get(k)
            if v is None:
                continue
            if not isinstance(v, str) or len(v) > 2048:
                return None, "bad_pack"
            entry[k] = v
        if entry.get("type") and entry["type"] not in ("emoji", "image", "video"):
            return None, "bad_pack"
        if entry.get("url") and not _is_public_http_url(entry["url"], url_cache):
            return None, "bad_pack"
        if entry.get("alt") and len(entry["alt"]) > 32:
            entry["alt"] = entry["alt"][:32]
        if entry.get("keywords") and len(entry["keywords"]) > 300:
            entry["keywords"] = entry["keywords"][:300]
        if entry.get("name") and len(entry["name"]) > 200:
            entry["name"] = entry["name"][:200]
        if not entry:
            return None, "bad_pack"
        clean.append(entry)
    alphabet = "abcdefghijklmnopqrstuvwxyz0123456789"
    with _sticker_lock:
        # Catalog cap (audit #19): the per-IP hourly rate alone could grow
        # the public catalog without bound.
        try:
            if len([n for n in os.listdir(STICKERS_DIR) if n.endswith(".json")]) >= 5000:
                return None, "bad_pack"
        except Exception:
            pass
        for _attempt in range(5):
            sid = "".join(secrets.choice(alphabet) for _i in range(12))
            if _sticker_load(sid) is None:
                break
        pack = {"id": sid, "name": name, "description": desc, "type": pack_type,
                "author": author, "items": clean,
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

# --- Per-user installed sticker sets (multi-device sync) ---
USER_STICKERS_DIR = os.environ.get("ADMIN_USER_STICKERS_DIR",
                                   "/var/lib/hg-server-admin/user_stickers")
_USER_ID_RE = re.compile(r"^[a-z0-9@._-]{3,64}$")


def _user_installed_path(user_id):
    if not _USER_ID_RE.match(user_id or ""):
        return None
    safe = (user_id or "").replace("@", "_at_").replace("/", "_")
    return os.path.join(USER_STICKERS_DIR, safe + ".json")


def _valid_sticker_ids(xs, cap=None):
    out = []
    seen = set()
    for x in (xs or []):
        s = str(x)
        if _STICKER_ID_RE.match(s) and s not in seen:
            seen.add(s)
            out.append(s)
            if cap is not None and len(out) >= cap:
                break
    return out


def _user_installed_load(user_id):
    path = _user_installed_path(user_id)
    if not path:
        return {"installed": [], "counted": [], "recent": [], "favorites": [], "order": []}
    try:
        with open(path, "r", encoding="utf-8") as f:
            data = json.load(f)
        if isinstance(data, dict):
            inst = _valid_sticker_ids(data.get("installed"))
            cnt = _valid_sticker_ids(data.get("counted"))
            recent = _valid_sticker_ids(data.get("recent"), 50)
            fav = _valid_sticker_ids(data.get("favorites"), 50)
            order = _valid_sticker_ids(data.get("order"))
            return {"installed": inst, "counted": cnt, "recent": recent,
                    "favorites": fav, "order": order}
    except Exception:
        pass
    return {"installed": [], "counted": [], "recent": [], "favorites": [], "order": []}


def _user_installed_save(user_id, data):
    path = _user_installed_path(user_id)
    if not path:
        return False
    os.makedirs(os.path.dirname(path), exist_ok=True)
    tmp = path + ".tmp"
    payload = {
        "user": user_id,
        "installed": data.get("installed", []),
        "counted": data.get("counted", []),
        "recent": data.get("recent", []),
        "favorites": data.get("favorites", []),
        "order": data.get("order", []),
        "updated": int(time.time()),
    }
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(payload, f, ensure_ascii=False)
    os.replace(tmp, path)
    return True


def _compute_installed_hash(installed_ids):
    h_input = "|".join(sorted(installed_ids))
    for sid in installed_ids:
        pack = _sticker_load(sid)
        if pack:
            h_input += "|" + str(pack.get("id")) + ":" + str(pack.get("installs") or 0)
    return hashlib.sha256(h_input.encode("utf-8")).hexdigest()[:24]


def public_user_stickers_list(user_id, hash_val=None):
    data = _user_installed_load(user_id)
    installed = data.get("installed", [])
    sets = []
    for sid in installed:
        pack = _sticker_load(sid)
        if pack:
            sets.append({
                "id": pack.get("id"),
                "name": pack.get("name"),
                "description": pack.get("description") or "",
                "installs": int(pack.get("installs") or 0),
                "type": pack.get("type") or "regular",
                "author": pack.get("author") or "",
            })
    new_hash = _compute_installed_hash(installed)
    if hash_val and hash_val == new_hash:
        return {"not_modified": True, "hash": new_hash}
    return {"hash": new_hash, "sets": sets}


def public_user_sticker_install(user_id, sid):
    if not _STICKER_ID_RE.match(sid or ""):
        return None
    pack = _sticker_load(sid)
    if not pack:
        return None
    data = _user_installed_load(user_id)
    installed = data.get("installed", [])
    counted = data.get("counted", [])
    newly_added = sid not in installed
    if newly_added:
        installed = installed + [sid]
    # increment global counter only once per user
    increment_global = sid not in counted
    if increment_global:
        with _sticker_lock:
            p = _sticker_load(sid)
            if p:
                p["installs"] = int(p.get("installs") or 0) + 1
                _sticker_save(p)
        counted = counted + [sid]
    _user_installed_save(user_id, {"installed": installed, "counted": counted,
                                 "recent": data.get("recent", []),
                                 "favorites": data.get("favorites", []),
                                 "order": data.get("order", [])})
    return {"installed": True, "count": len(installed), "newly_added": newly_added}


def public_user_sticker_uninstall(user_id, sid):
    data = _user_installed_load(user_id)
    installed = [x for x in data.get("installed", []) if x != sid]
    _user_installed_save(user_id, {"installed": installed, "counted": data.get("counted", []),
                                 "recent": data.get("recent", []),
                                 "favorites": data.get("favorites", []),
                                 "order": data.get("order", [])})
    return {"uninstalled": True, "count": len(installed)}

# --- Per-user recent / favorites / reorder for sticker sets ---
def _resolve_sticker_set(pack):
    return {
        "id": pack.get("id"),
        "name": pack.get("name"),
        "description": pack.get("description") or "",
        "installs": int(pack.get("installs") or 0),
        "type": pack.get("type") or "regular",
        "author": pack.get("author") or "",
    }


def _compute_recent_hash(ids):
    return _compute_installed_hash(ids)


def _compute_favorites_hash(ids):
    return _compute_installed_hash(ids)


def public_user_stickers_recent(user_id, hash_val=None):
    data = _user_installed_load(user_id)
    recent = data.get("recent", [])
    sets = []
    for sid in recent:
        pack = _sticker_load(sid)
        if pack:
            sets.append(_resolve_sticker_set(pack))
    new_hash = _compute_recent_hash(recent)
    if hash_val and hash_val == new_hash:
        return {"not_modified": True, "hash": new_hash}
    return {"hash": new_hash, "sets": sets}


def public_user_stickers_recent_add(user_id, sid):
    if not _STICKER_ID_RE.match(sid or ""):
        return None
    pack = _sticker_load(sid)
    if not pack:
        return None
    if not _user_installed_path(user_id):
        return None
    data = _user_installed_load(user_id)
    recent = [x for x in data.get("recent", []) if x != sid]
    recent = [sid] + recent
    if len(recent) > 50:
        recent = recent[:50]
    _user_installed_save(user_id, {
        "installed": data.get("installed", []),
        "counted": data.get("counted", []),
        "recent": recent,
        "favorites": data.get("favorites", []),
        "order": data.get("order", []),
    })
    return {"ok": True, "count": len(recent)}


def public_user_stickers_favorites(user_id, hash_val=None):
    data = _user_installed_load(user_id)
    favs = data.get("favorites", [])
    sets = []
    for sid in favs:
        pack = _sticker_load(sid)
        if pack:
            sets.append(_resolve_sticker_set(pack))
    new_hash = _compute_favorites_hash(favs)
    if hash_val and hash_val == new_hash:
        return {"not_modified": True, "hash": new_hash}
    return {"hash": new_hash, "sets": sets}


def public_user_stickers_favorite_toggle(user_id, sid):
    if not _STICKER_ID_RE.match(sid or ""):
        return None
    pack = _sticker_load(sid)
    if not pack:
        return None
    if not _user_installed_path(user_id):
        return None
    data = _user_installed_load(user_id)
    favs = list(data.get("favorites", []))
    if sid in favs:
        favs = [x for x in favs if x != sid]
        state = False
    else:
        if sid not in favs:
            favs = [sid] + favs
        if len(favs) > 50:
            favs = favs[:50]
        state = True
    _user_installed_save(user_id, {
        "installed": data.get("installed", []),
        "counted": data.get("counted", []),
        "recent": data.get("recent", []),
        "favorites": favs,
        "order": data.get("order", []),
    })
    return {"favorited": state, "count": len(favs)}


def public_user_stickers_reorder(user_id, order):
    if not _user_installed_path(user_id):
        return None
    if not isinstance(order, list):
        return None
    data = _user_installed_load(user_id)
    installed_set = set(data.get("installed", []))
    new_order = []
    seen = set()
    for x in order:
        s = str(x)
        if not _STICKER_ID_RE.match(s):
            return None
        if s not in installed_set:
            return None
        if s in seen:
            continue
        seen.add(s)
        new_order.append(s)
    _user_installed_save(user_id, {
        "installed": data.get("installed", []),
        "counted": data.get("counted", []),
        "recent": data.get("recent", []),
        "favorites": data.get("favorites", []),
        "order": new_order,
    })
    return {"ok": True, "count": len(new_order)}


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

# Registration invite tokens (P2, optional): when
# ADMIN_REGISTRATION_INVITE_REQUIRED=1, /api/auth/register additionally
# requires a valid invite token in body["invite"]. Tokens come from
# ADMIN_REGISTRATION_INVITE_TOKENS (comma-separated) and/or lines of
# ADMIN_REGISTRATION_INVITE_FILE. Default off: behavior unchanged.
REGISTRATION_INVITE_REQUIRED = os.environ.get("ADMIN_REGISTRATION_INVITE_REQUIRED", "0") == "1"
_REGISTRATION_INVITE_TOKENS_ENV = os.environ.get("ADMIN_REGISTRATION_INVITE_TOKENS", "")
_REGISTRATION_INVITE_FILE = os.environ.get("ADMIN_REGISTRATION_INVITE_FILE", "").strip()

def _registration_invite_tokens():
    tokens = set()
    for t in _REGISTRATION_INVITE_TOKENS_ENV.replace(";", ",").split(","):
        t = t.strip()
        if t:
            tokens.add(t)
    if _REGISTRATION_INVITE_FILE:
        try:
            with open(_REGISTRATION_INVITE_FILE, encoding="utf-8") as f:
                for line in f:
                    line = line.strip()
                    if line and not line.startswith("#"):
                        tokens.add(line.split()[0])
        except Exception:
            pass
    return tokens

def _invite_ok(body):
    if not REGISTRATION_INVITE_REQUIRED:
        return True
    given = str((body or {}).get("invite") or "").strip()
    if not given:
        return False
    import secrets as _secrets
    return any(_secrets.compare_digest(given, t) for t in _registration_invite_tokens())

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
    if not _invite_ok(body):
        return "bad_invite", user
    def _known_locals():
        return [str(u).strip().lower().split("/")[0].split("@")[0] for u in registered_users()]
    if user in _known_locals():
        return "login_taken", user
    # Password is passed via stdin (not host argv). See ej_secret().
    ej_secret(["register", user, DOMAIN], password, timeout=15)
    invalidate_caches()
    if user not in _known_locals():
        return "register_failed", user
    _assign_default_avatar(user)
    # Auto-provision the Hydra mailbox (<user>@hydrachat.online) with the same
    # password as the Hydra account. Best-effort: account is already created.
    if _mail_admin is not None:
        try:
            _mail_admin.create_mailbox(user, password)
        except Exception as _e:
            try:
                print(json.dumps({"time": int(time.time()*1000), "mail_provision_error": str(_e)[:200], "user": user}, ensure_ascii=False), flush=True)
            except Exception:
                pass
    return None, user


def _assign_default_avatar(user):
    """Выдаёт дефолтный аватар новому пользователю (кроме ботов).

    Ошибка подбора/записи vCard не должна ломать регистрацию: аккаунт уже
    создан, поэтому helper глушит исключения и просто возвращает None.
    """
    try:
        name = str(user or "").strip().lower().split("@")[0]
        if not name or name.endswith("bot"):
            return None
        try:
            bots = bots_load() or {}
        except Exception:
            bots = {}
        if any(str(k).strip().lower() == name for k in bots):
            return None
        from hg_panel.default_avatars import assign_default_avatar
        return assign_default_avatar(name, DOMAIN)
    except Exception:
        return None
