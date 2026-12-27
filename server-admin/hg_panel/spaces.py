"""Shareable spaces: public aliases, members/roles and invitation links."""
import base64
import binascii
import hashlib
import json
import os
import re
import secrets
import sqlite3
import threading
import time

from hg_panel.core import DOMAIN, MUC_SERVICE, ROOMS_CACHE_TTL, cached, rooms

SPACES_FILE = os.environ.get("SPACES_FILE", "/var/lib/hg-server-admin/spaces.json")
SPACES_DB = os.environ.get("SPACES_DB", "/var/lib/hg-server-admin/spaces.db")
SPACE_SLUG_RE = re.compile(r"^[a-z][a-z0-9_]{1,21}_space$")
PEER_RE = re.compile(r"^[a-z0-9._-]{1,64}@[a-z0-9.-]{1,128}$")
MAX_DESCRIPTION = 500
MAX_PHOTO_BYTES = 256 * 1024
_SPACE_LOCK = threading.RLock()


def _normalize_user(user):
    return str(user or "").strip().lower().split("/")[0]


def _normalize_slug(raw):
    slug = str(raw or "").strip().lower().lstrip("@")
    if slug and not slug.endswith("_space"):
        slug += "_space"
    return slug


def _clean_description(raw):
    return str(raw or "").strip()[:MAX_DESCRIPTION]


def _ensure_space(space):
    """Fill defaults for records (in-memory normalization)."""
    if not isinstance(space, dict):
        return space
    owner = _normalize_user(space.get("owner"))
    space["owner"] = owner
    members = []
    for raw in [owner] + list(space.get("members") or []):
        member = _normalize_user(raw)
        if member and member not in members:
            members.append(member)
    space["members"] = sorted(members)
    admins = []
    for raw in space.get("admins") or []:
        admin = _normalize_user(raw)
        if admin and admin in space["members"] and admin != owner and admin not in admins:
            admins.append(admin)
    space["admins"] = sorted(admins)
    space["moderators"] = sorted({
        _normalize_user(raw) for raw in space.get("moderators") or []
        if _normalize_user(raw) in members and _normalize_user(raw) != owner
        and _normalize_user(raw) not in admins
    })
    if not isinstance(space.get("description"), str):
        space["description"] = ""
    if space.get("joinMode") not in ("open", "approval"):
        space["joinMode"] = "open"
    try:
        space["photoUpdatedAt"] = int(space.get("photoUpdatedAt") or 0)
    except (TypeError, ValueError):
        space["photoUpdatedAt"] = 0
    if not isinstance(space.get("photoMime"), str):
        space["photoMime"] = ""
    space["listed"] = bool(space.get("listed")) and space.get("visibility") == "public"
    banned = []
    for raw in space.get("banned") or []:
        target = _normalize_user(raw)
        if target and target != owner and target not in banned:
            banned.append(target)
    space["banned"] = sorted(banned)
    events = []
    for raw in space.get("events") or []:
        if not isinstance(raw, dict):
            continue
        kind = str(raw.get("type") or "").strip()
        if not kind:
            continue
        try:
            at = int(raw.get("at") or 0)
        except (TypeError, ValueError):
            at = 0
        events.append({
            "id": str(raw.get("id") or secrets.token_hex(4)),
            "at": at,
            "actor": _normalize_user(raw.get("actor")),
            "type": kind,
            "target": str(raw.get("target") or "")[:160],
            "detail": str(raw.get("detail") or "")[:160],
        })
    space["events"] = events[-200:]
    invites = []
    for raw in space.get("invites") or []:
        if not isinstance(raw, dict):
            continue
        invite_id = str(raw.get("id") or "").strip()
        invite_hash = str(raw.get("hash") or "").strip()
        if not invite_id or not invite_hash:
            continue
        try:
            expires_at = int(raw.get("expiresAt") or 0)
            max_uses = max(0, int(raw.get("maxUses") or 0))
            uses = max(0, int(raw.get("uses") or 0))
            created_at = int(raw.get("createdAt") or 0)
        except (TypeError, ValueError):
            continue
        invites.append({"id": invite_id, "hash": invite_hash,
                        "expiresAt": expires_at, "maxUses": max_uses,
                        "uses": uses, "createdAt": created_at})
    space["invites"] = invites
    requests = []
    members_set = set(space["members"])
    for raw in space.get("joinRequests") or []:
        user = _normalize_user(raw)
        if user and user not in members_set and user not in requests:
            requests.append(user)
    space["joinRequests"] = sorted(requests)
    if not isinstance(space.get("inviteHash"), str):
        space["inviteHash"] = space.get("inviteHash") or ""
    # peers cleanup happens in _clean_peers at write time; keep list here
    if not isinstance(space.get("peers"), list):
        space["peers"] = []
    if not isinstance(space.get("name"), str):
        space["name"] = ""
    if space.get("visibility") not in ("public", "private"):
        space["visibility"] = "private"
    if space.get("joinMode") not in ("open", "approval"):
        space["joinMode"] = "open"
    try:
        space["updatedAt"] = int(space.get("updatedAt") or 0)
    except (TypeError, ValueError):
        space["updatedAt"] = 0
    return space


def _clean_peer(raw):
    peer = str(raw or "").strip().lower().split("/")[0]
    if len(peer) > 160 or not PEER_RE.fullmatch(peer):
        return ""
    _local, _sep, domain = peer.partition("@")
    if not _sep or domain not in (DOMAIN.lower(), MUC_SERVICE.lower()):
        return ""
    return peer


def _clean_peers(raw, visibility):
    if not isinstance(raw, list):
        return None
    known_rooms = set()
    known_public = set()
    try:
        for row in (cached("rooms", ROOMS_CACHE_TTL, rooms) or []):
            name = str(row.get("name") or "").strip().lower()
            jid = str(row.get("jid") or "").strip().lower()
            if not jid and name:
                jid = name + "@" + MUC_SERVICE
            if jid:
                room_jid = jid.split("/")[0]
                known_rooms.add(room_jid)
                if row.get("public") and not row.get("membersOnly"):
                    known_public.add(room_jid)
    except Exception:
        known_rooms = set()
        known_public = set()
    out = []
    for item in raw[:500]:
        raw_peer = item.get("jid") if isinstance(item, dict) else item
        peer = _clean_peer(raw_peer)
        if not peer or peer in out:
            continue
        # Confirm MUC room peers exist on the server; user JIDs (DOMAIN) are
        # kept as plain links without any automatic membership grant.
        _local, _sep, domain = peer.partition("@")
        if _sep and domain == MUC_SERVICE.lower() and peer not in known_rooms:
            continue
        if visibility == "public" and peer not in known_public:
            continue
        out.append(peer)
    return out


def _member_role(space, user):
    user = _normalize_user(user)
    if not user or not isinstance(space, dict):
        return ""
    if space.get("owner") == user:
        return "owner"
    if user in (space.get("admins") or []):
        return "admin"
    if user in (space.get("moderators") or []):
        return "moderator"
    if user in (space.get("members") or []):
        return "member"
    return ""


def _can_moderate(space, actor, target):
    ranks = {"owner": 4, "admin": 3, "moderator": 2, "member": 1, "": 0}
    return ranks[_member_role(space, actor)] > ranks[_member_role(space, target)]


def _log_event(space, actor, kind, target="", detail=""):
    events = list(space.get("events") or [])
    events.append({
        "id": secrets.token_hex(4),
        "at": int(time.time() * 1000),
        "actor": _normalize_user(actor),
        "type": str(kind or "")[:40],
        "target": str(target or "")[:160],
        "detail": str(detail or "")[:160],
    })
    space["events"] = events[-200:]


def _match_invite(space, token):
    token = str(token or "")
    if not token:
        return None
    digest = hashlib.sha256(token.encode("utf-8")).hexdigest()
    now_ms = int(time.time() * 1000)
    for invite in space.get("invites") or []:
        if invite.get("expiresAt") and now_ms > int(invite.get("expiresAt")):
            continue
        if invite.get("maxUses") and int(invite.get("uses") or 0) >= int(invite.get("maxUses")):
            continue
        if secrets.compare_digest(digest, str(invite.get("hash") or "")):
            return invite
    expected = str(space.get("inviteHash") or "")
    if expected and secrets.compare_digest(digest, expected):
        return "legacy"
    return None


def _token_matches(space, token):
    return _match_invite(space, token) is not None


def _consume_token(space, token):
    matched = _match_invite(space, token)
    if isinstance(matched, dict):
        matched["uses"] = int(matched.get("uses") or 0) + 1
        # update invites list entry
        for inv in space.get("invites") or []:
            if inv.get("id") == matched.get("id"):
                inv["uses"] = matched["uses"]
    return matched is not None


def _public_record(space):
    _ensure_space(space)
    return {
        "slug": space["slug"],
        "name": space["name"],
        "description": space.get("description", ""),
        "visibility": space["visibility"],
        "joinMode": space.get("joinMode", "open"),
        "listed": bool(space.get("listed")),
        "photoUpdatedAt": int(space.get("photoUpdatedAt") or 0),
        "peers": list(space.get("peers") or []),
        "updatedAt": int(space.get("updatedAt") or 0),
    }


def _public_invites(space):
    now_ms = int(time.time() * 1000)
    out = []
    for invite in space.get("invites") or []:
        active = True
        if invite.get("expiresAt") and now_ms > int(invite.get("expiresAt")):
            active = False
        if invite.get("maxUses") and int(invite.get("uses") or 0) >= int(invite.get("maxUses")):
            active = False
        out.append({
            "id": invite.get("id", ""),
            "createdAt": int(invite.get("createdAt") or 0),
            "expiresAt": int(invite.get("expiresAt") or 0),
            "maxUses": int(invite.get("maxUses") or 0),
            "uses": int(invite.get("uses") or 0),
            "active": active,
        })
    return sorted(out, key=lambda x: (-x["createdAt"], x["id"]))


def _member_record(space, viewer=None):
    _ensure_space(space)
    out = _public_record(space)
    out["owner"] = space.get("owner", "")
    out["admins"] = list(space.get("admins") or [])
    out["moderators"] = list(space.get("moderators") or [])
    out["members"] = sorted(space.get("members") or [])
    privileged = viewer is not None and _member_role(space, viewer) in ("owner", "admin", "moderator")
    out["invites"] = _public_invites(space) if privileged else []
    out["joinRequests"] = list(space.get("joinRequests") or []) if privileged else []
    out["banned"] = list(space.get("banned") or []) if privileged else []
    out["events"] = list(space.get("events") or []) if privileged else []
    return out


def _sniff_image(data):
    if not isinstance(data, (bytes, bytearray)) or not data:
        return ""
    if data[:3] == b"\xff\xd8\xff":
        return "image/jpeg"
    if data[:8] == b"\x89PNG\r\n\x1a\n":
        return "image/png"
    if len(data) >= 12 and data[:4] == b"RIFF" and data[8:12] == b"WEBP":
        return "image/webp"
    return ""


def _photo_dir():
    return os.path.join(os.path.dirname(SPACES_FILE), "space-photos")


def _photo_path(slug):
    slug = _normalize_slug(slug)
    if not SPACE_SLUG_RE.fullmatch(slug):
        return ""
    return os.path.join(_photo_dir(), slug + ".img")


# ---------- DB layer ----------

def _connect():
    parent = os.path.dirname(SPACES_DB) or "."
    os.makedirs(parent, mode=0o700, exist_ok=True)
    conn = sqlite3.connect(SPACES_DB, timeout=10)
    conn.row_factory = sqlite3.Row
    conn.execute("PRAGMA foreign_keys=ON")
    try:
        conn.execute("PRAGMA journal_mode=WAL")
    except Exception:
        pass
    _init_db(conn)
    return conn


_CREATE_TABLES_SQL = """
CREATE TABLE IF NOT EXISTS spaces (
    slug TEXT PRIMARY KEY,
    name TEXT NOT NULL DEFAULT '',
    description TEXT NOT NULL DEFAULT '',
    visibility TEXT NOT NULL DEFAULT 'private',
    join_mode TEXT NOT NULL DEFAULT 'open',
    listed INTEGER NOT NULL DEFAULT 0,
    owner TEXT NOT NULL DEFAULT '',
    invite_hash TEXT NOT NULL DEFAULT '',
    photo_mime TEXT NOT NULL DEFAULT '',
    photo_updated_at INTEGER NOT NULL DEFAULT 0,
    updated_at INTEGER NOT NULL DEFAULT 0,
    search_text TEXT NOT NULL DEFAULT ''
);
CREATE TABLE IF NOT EXISTS space_members (
    space_slug TEXT NOT NULL,
    user TEXT NOT NULL,
    role TEXT NOT NULL DEFAULT 'member',
    joined_at INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (space_slug, user),
    FOREIGN KEY (space_slug) REFERENCES spaces(slug) ON DELETE CASCADE
);
CREATE TABLE IF NOT EXISTS space_bans (
    space_slug TEXT NOT NULL,
    user TEXT NOT NULL,
    banned_at INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (space_slug, user),
    FOREIGN KEY (space_slug) REFERENCES spaces(slug) ON DELETE CASCADE
);
CREATE TABLE IF NOT EXISTS space_peers (
    space_slug TEXT NOT NULL,
    peer_jid TEXT NOT NULL,
    position INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (space_slug, peer_jid),
    FOREIGN KEY (space_slug) REFERENCES spaces(slug) ON DELETE CASCADE
);
CREATE TABLE IF NOT EXISTS space_invites (
    space_slug TEXT NOT NULL,
    id TEXT NOT NULL,
    hash TEXT NOT NULL,
    created_at INTEGER NOT NULL DEFAULT 0,
    expires_at INTEGER NOT NULL DEFAULT 0,
    max_uses INTEGER NOT NULL DEFAULT 0,
    uses INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (space_slug, id),
    FOREIGN KEY (space_slug) REFERENCES spaces(slug) ON DELETE CASCADE
);
CREATE TABLE IF NOT EXISTS space_join_requests (
    space_slug TEXT NOT NULL,
    user TEXT NOT NULL,
    requested_at INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (space_slug, user),
    FOREIGN KEY (space_slug) REFERENCES spaces(slug) ON DELETE CASCADE
);
CREATE TABLE IF NOT EXISTS space_events (
    space_slug TEXT NOT NULL,
    id TEXT NOT NULL,
    at INTEGER NOT NULL DEFAULT 0,
    actor TEXT NOT NULL DEFAULT '',
    type TEXT NOT NULL DEFAULT '',
    target TEXT NOT NULL DEFAULT '',
    detail TEXT NOT NULL DEFAULT '',
    PRIMARY KEY (space_slug, id),
    FOREIGN KEY (space_slug) REFERENCES spaces(slug) ON DELETE CASCADE
);
"""


def _create_tables(conn):
    conn.executescript(_CREATE_TABLES_SQL)
    conn.execute("CREATE INDEX IF NOT EXISTS idx_spaces_visibility_listed ON spaces(visibility, listed)")
    conn.execute("CREATE INDEX IF NOT EXISTS idx_spaces_owner ON spaces(owner)")
    conn.execute("CREATE INDEX IF NOT EXISTS idx_spaces_updated ON spaces(updated_at)")
    conn.execute("CREATE INDEX IF NOT EXISTS idx_spaces_search ON spaces(search_text)")
    conn.execute("CREATE INDEX IF NOT EXISTS idx_space_members_user ON space_members(user)")
    conn.execute("CREATE INDEX IF NOT EXISTS idx_space_peers_peer ON space_peers(peer_jid)")
    conn.execute("CREATE INDEX IF NOT EXISTS idx_space_events_space_at ON space_events(space_slug, at)")


def _insert_space(conn, space):
    space = _ensure_space(space)
    slug = str(space.get("slug") or "").strip()
    if not slug or not SPACE_SLUG_RE.fullmatch(slug):
        return
    search_text = " ".join([space.get("name", ""), slug, space.get("description", "")]).casefold()
    conn.execute(
        "INSERT OR REPLACE INTO spaces (slug, name, description, visibility, join_mode, listed, owner, "
        "invite_hash, photo_mime, photo_updated_at, updated_at, search_text) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
        (slug, str(space.get("name") or "")[:80], str(space.get("description") or ""),
         str(space.get("visibility") or "private"), str(space.get("joinMode") or "open"),
         1 if space.get("listed") else 0, str(space.get("owner") or ""),
         str(space.get("inviteHash") or ""), str(space.get("photoMime") or ""),
         int(space.get("photoUpdatedAt") or 0), int(space.get("updatedAt") or 0), search_text),
    )
    # reset children
    for tbl in ("space_members", "space_bans", "space_peers", "space_invites",
                "space_join_requests", "space_events"):
        conn.execute(f"DELETE FROM {tbl} WHERE space_slug = ?", (slug,))
    owner = space.get("owner")
    members = set(space.get("members") or [])
    if owner:
        members.add(owner)
    admins = set(space.get("admins") or [])
    moderators = set(space.get("moderators") or [])
    for m in members:
        if not m:
            continue
        role = "owner" if m == owner else ("admin" if m in admins else
                                           "moderator" if m in moderators else "member")
        conn.execute(
            "INSERT OR REPLACE INTO space_members (space_slug, user, role, joined_at) VALUES (?,?,?,?)",
            (slug, m, role, int(time.time() * 1000)),
        )
    for b in space.get("banned") or []:
        b = _normalize_user(b)
        if b:
            conn.execute("INSERT OR IGNORE INTO space_bans (space_slug, user, banned_at) VALUES (?,?,?)",
                         (slug, b, 0))
    for idx, p in enumerate(space.get("peers") or []):
        conn.execute("INSERT OR IGNORE INTO space_peers (space_slug, peer_jid, position) VALUES (?,?,?)",
                     (slug, p, idx))
    for inv in space.get("invites") or []:
        conn.execute(
            "INSERT OR REPLACE INTO space_invites (space_slug, id, hash, created_at, expires_at, max_uses, uses) "
            "VALUES (?,?,?,?,?,?,?)",
            (slug, str(inv.get("id")), str(inv.get("hash")), int(inv.get("createdAt") or 0),
             int(inv.get("expiresAt") or 0), int(inv.get("maxUses") or 0), int(inv.get("uses") or 0)),
        )
    for r in space.get("joinRequests") or []:
        r = _normalize_user(r)
        if r:
            conn.execute("INSERT OR IGNORE INTO space_join_requests (space_slug, user, requested_at) VALUES (?,?,?)",
                         (slug, r, 0))
    for ev in space.get("events") or []:
        conn.execute(
            "INSERT OR REPLACE INTO space_events (space_slug, id, at, actor, type, target, detail) "
            "VALUES (?,?,?,?,?,?,?)",
            (slug, str(ev.get("id")), int(ev.get("at") or 0), _normalize_user(ev.get("actor")),
             str(ev.get("type") or ""), str(ev.get("target") or "")[:160], str(ev.get("detail") or "")[:160]),
        )


def _get_space(conn, slug):
    slug = _normalize_slug(slug)
    if not SPACE_SLUG_RE.fullmatch(slug):
        return None
    row = conn.execute("SELECT * FROM spaces WHERE slug = ?", (slug,)).fetchone()
    if row is None:
        return None
    space = {
        "slug": row["slug"],
        "name": row["name"],
        "description": row["description"],
        "visibility": row["visibility"],
        "joinMode": row["join_mode"],
        "listed": bool(row["listed"]),
        "owner": row["owner"],
        "inviteHash": row["invite_hash"],
        "photoMime": row["photo_mime"],
        "photoUpdatedAt": row["photo_updated_at"],
        "updatedAt": row["updated_at"],
    }
    mrows = conn.execute("SELECT user, role FROM space_members WHERE space_slug = ?", (slug,)).fetchall()
    space["members"] = sorted(r["user"] for r in mrows)
    space["admins"] = sorted(r["user"] for r in mrows if r["role"] == "admin")
    space["moderators"] = sorted(r["user"] for r in mrows if r["role"] == "moderator")
    brows = conn.execute("SELECT user FROM space_bans WHERE space_slug = ?", (slug,)).fetchall()
    space["banned"] = sorted(r["user"] for r in brows)
    prows = conn.execute("SELECT peer_jid FROM space_peers WHERE space_slug = ? ORDER BY position", (slug,)).fetchall()
    space["peers"] = [r["peer_jid"] for r in prows]
    irows = conn.execute(
        "SELECT id, hash, created_at, expires_at, max_uses, uses FROM space_invites WHERE space_slug = ?", (slug,)
    ).fetchall()
    space["invites"] = [
        {"id": r["id"], "hash": r["hash"], "createdAt": r["created_at"], "expiresAt": r["expires_at"],
         "maxUses": r["max_uses"], "uses": r["uses"]} for r in irows
    ]
    jrows = conn.execute("SELECT user FROM space_join_requests WHERE space_slug = ?", (slug,)).fetchall()
    space["joinRequests"] = sorted(r["user"] for r in jrows)
    erows = conn.execute(
        "SELECT id, at, actor, type, target, detail FROM space_events WHERE space_slug = ? ORDER BY rowid", (slug,)
    ).fetchall()
    space["events"] = [
        {"id": r["id"], "at": r["at"], "actor": r["actor"], "type": r["type"],
         "target": r["target"], "detail": r["detail"]} for r in erows
    ]
    space = _ensure_space(space)
    return space


def _init_db(conn):
    # Detect legacy schema (spaces with data column)
    tables = {r[0] for r in conn.execute(
        "SELECT name FROM sqlite_master WHERE type='table'").fetchall()}
    legacy_rows = []
    had_spaces_table = "spaces" in tables
    if "spaces" in tables:
        cols = [r[1] for r in conn.execute("PRAGMA table_info(spaces)").fetchall()]
        if "data" in cols:
            try:
                legacy_rows = [json.loads(r[0]) for r in
                               conn.execute("SELECT data FROM spaces").fetchall()
                               if r[0]]
            except Exception:
                legacy_rows = []
            conn.execute("DROP TABLE spaces")
    # Create fresh tables
    conn.executescript(_CREATE_TABLES_SQL)
    _create_tables(conn)
    # Migrate legacy data
    for sp in legacy_rows:
        if isinstance(sp, dict):
            try:
                _insert_space(conn, sp)
            except Exception:
                pass
    # Migrate from JSON file if empty
    count = conn.execute("SELECT COUNT(*) FROM spaces").fetchone()[0]
    # Import the legacy JSON only on a brand-new DB. Otherwise deleting the
    # last space would make the next connection resurrect old deleted rows.
    if count == 0 and not had_spaces_table and not legacy_rows:
        try:
            with open(SPACES_FILE, "r", encoding="utf-8") as f:
                raw = json.load(f)
            if isinstance(raw, dict):
                for sp in raw.values():
                    if isinstance(sp, dict):
                        _insert_space(conn, sp)
        except Exception:
            pass
    conn.commit()


# ---------- Public functions ----------

def upsert_space(owner, body):
    owner = _normalize_user(owner)
    body = body or {}
    slug = _normalize_slug(body.get("slug"))
    name = str(body.get("name") or "").strip()
    visibility = str(body.get("visibility") or "private").strip().lower()
    join_mode = str(body.get("joinMode") or "").strip().lower()
    listed_input = body.get("listed")
    if listed_input is not None and not isinstance(listed_input, bool):
        return None, "bad_listed", None
    if not owner or not SPACE_SLUG_RE.fullmatch(slug):
        return None, "bad_slug", None
    if not name or len(name) > 80:
        return None, "bad_name", None
    if visibility not in ("public", "private"):
        return None, "bad_visibility", None
    if join_mode and join_mode not in ("open", "approval"):
        return None, "bad_join_mode", None
    peers = _clean_peers(body.get("peers", []), visibility)
    if peers is None:
        return None, "bad_peers", None

    invite_token = None
    with _SPACE_LOCK:
        conn = _connect()
        try:
            conn.execute("BEGIN IMMEDIATE")
            existing = _get_space(conn, slug)
            was_existing = existing is not None
            if existing:
                role = _member_role(existing, owner)
                if not role:
                    conn.rollback()
                    conn.close()
                    return None, "slug_taken", None
                if role != "owner":
                    conn.rollback()
                    conn.close()
                    return None, "forbidden", None
                space = existing
            else:
                space = {"slug": slug, "owner": owner, "members": [owner],
                         "admins": [], "description": "", "joinMode": "open",
                         "listed": False, "banned": [], "events": [],
                         "invites": [], "joinRequests": [], "inviteHash": "",
                         "peers": []}
            before = {
                "name": space.get("name", ""),
                "description": space.get("description", ""),
                "visibility": space.get("visibility", ""),
                "joinMode": space.get("joinMode", "open"),
                "listed": bool(space.get("listed")),
                "peers": list(space.get("peers") or []),
            }
            if "description" in body:
                space["description"] = _clean_description(body.get("description"))
            if join_mode:
                space["joinMode"] = join_mode
            if visibility == "public":
                if listed_input is not None:
                    space["listed"] = bool(listed_input)
            else:
                space["listed"] = False
            space.update({"name": name, "visibility": visibility,
                          "peers": peers, "updatedAt": int(time.time() * 1000)})
            if visibility == "public":
                space["inviteHash"] = ""
                space["invites"] = []
            elif not space.get("inviteHash") and not space.get("invites"):
                invite_token = secrets.token_urlsafe(24)
                space["inviteHash"] = hashlib.sha256(invite_token.encode("utf-8")).hexdigest()
            after = {
                "name": space.get("name", ""),
                "description": space.get("description", ""),
                "visibility": space.get("visibility", ""),
                "joinMode": space.get("joinMode", "open"),
                "listed": bool(space.get("listed")),
                "peers": list(space.get("peers") or []),
            }
            if not was_existing:
                _log_event(space, owner, "created")
            else:
                changed = [key for key in before if before.get(key) != after.get(key)]
                if changed:
                    _log_event(space, owner, "settings", detail=",".join(changed))
            _insert_space(conn, space)
            conn.commit()
            result = _member_record(space, owner)
            conn.close()
            return result, None, invite_token
        except Exception:
            try:
                conn.rollback()
            except Exception:
                pass
            conn.close()
            raise


def list_spaces_for(user):
    user = _normalize_user(user)
    if not user:
        return []
    conn = _connect()
    try:
        rows = conn.execute("SELECT space_slug FROM space_members WHERE user = ?", (user,)).fetchall()
        out = []
        for r in rows:
            space = _get_space(conn, r["space_slug"])
            if space:
                out.append(_member_record(space, user))
        out.sort(key=lambda x: (x.get("name", "").casefold(), x.get("slug", "")))
        return out
    finally:
        conn.close()


def get_space_for_link(slug, token=""):
    slug = _normalize_slug(slug)
    if not SPACE_SLUG_RE.fullmatch(slug):
        return None, "bad_slug"
    conn = _connect()
    try:
        space = _get_space(conn, slug)
        if not space:
            return None, "not_found"
        if space.get("visibility") == "public":
            return _public_record(space), None
        if not _token_matches(space, token):
            return None, "not_found"
        return _public_record(space), None
    finally:
        conn.close()


def join_space(user, slug, token=""):
    user = _normalize_user(user)
    slug = _normalize_slug(slug)
    if not user or not SPACE_SLUG_RE.fullmatch(slug):
        return None, "bad_request"
    with _SPACE_LOCK:
        conn = _connect()
        try:
            conn.execute("BEGIN IMMEDIATE")
            space = _get_space(conn, slug)
            if not space:
                conn.rollback()
                conn.close()
                return None, "not_found"
            if (space.get("visibility") != "public" and not _member_role(space, user)
                    and not _token_matches(space, token)):
                conn.rollback()
                conn.close()
                return None, "not_found"
            if user in (space.get("banned") or []):
                conn.rollback()
                conn.close()
                return None, "banned"
            if user in (space.get("members") or []):
                conn.commit()
                conn.close()
                return _member_record(space, user), None
            if space.get("joinMode") == "approval":
                requests = list(space.get("joinRequests") or [])
                already = user in requests
                if not already:
                    requests.append(user)
                    _log_event(space, user, "requested")
                    _consume_token(space, token)
                space["joinRequests"] = sorted(requests)
                space["updatedAt"] = int(time.time() * 1000)
                _insert_space(conn, space)
                conn.commit()
                pending = _public_record(space)
                pending["pending"] = True
                conn.close()
                return pending, None
            members = set(space.get("members") or [])
            members.add(space.get("owner", ""))
            members.add(user)
            _consume_token(space, token)
            space["members"] = sorted(m for m in members if m)
            space["joinRequests"] = [r for r in (space.get("joinRequests") or []) if r != user]
            _log_event(space, user, "joined")
            space["updatedAt"] = int(time.time() * 1000)
            _insert_space(conn, space)
            conn.commit()
            conn.close()
            return _member_record(space, user), None
        except Exception:
            try:
                conn.rollback()
            except Exception:
                pass
            conn.close()
            raise


def rotate_invite(actor, slug):
    actor = _normalize_user(actor)
    slug = _normalize_slug(slug)
    if not actor or not SPACE_SLUG_RE.fullmatch(slug):
        return None, "bad_request"
    token = secrets.token_urlsafe(24)
    with _SPACE_LOCK:
        conn = _connect()
        try:
            conn.execute("BEGIN IMMEDIATE")
            space = _get_space(conn, slug)
            if not space:
                conn.rollback()
                conn.close()
                return None, "not_found"
            if _member_role(space, actor) not in ("owner", "admin", "moderator"):
                conn.rollback()
                conn.close()
                return None, "forbidden"
            if space.get("visibility") != "private":
                conn.rollback()
                conn.close()
                return None, "not_private"
            space["inviteHash"] = hashlib.sha256(token.encode("utf-8")).hexdigest()
            _log_event(space, actor, "invite_rotated")
            space["updatedAt"] = int(time.time() * 1000)
            _insert_space(conn, space)
            conn.commit()
            conn.close()
            return _member_record(space, actor), token
        except Exception:
            try:
                conn.rollback()
            except Exception:
                pass
            conn.close()
            raise


def create_invite(actor, slug, expires_in_hours=0, max_uses=0):
    actor = _normalize_user(actor)
    slug = _normalize_slug(slug)
    try:
        hours = int(expires_in_hours or 0)
        uses = int(max_uses or 0)
    except (TypeError, ValueError):
        return None, None, "bad_request"
    if not actor or not SPACE_SLUG_RE.fullmatch(slug):
        return None, None, "bad_request"
    if hours < 0 or hours > 8760 or uses < 0 or uses > 10000:
        return None, None, "bad_request"
    token = secrets.token_urlsafe(24)
    now_ms = int(time.time() * 1000)
    invite = {
        "id": secrets.token_hex(6),
        "hash": hashlib.sha256(token.encode("utf-8")).hexdigest(),
        "createdAt": now_ms,
        "expiresAt": now_ms + hours * 3600 * 1000 if hours else 0,
        "maxUses": uses,
        "uses": 0,
    }
    with _SPACE_LOCK:
        conn = _connect()
        try:
            conn.execute("BEGIN IMMEDIATE")
            space = _get_space(conn, slug)
            if not space:
                conn.rollback()
                conn.close()
                return None, None, "not_found"
            if _member_role(space, actor) not in ("owner", "admin", "moderator"):
                conn.rollback()
                conn.close()
                return None, None, "forbidden"
            if space.get("visibility") != "private":
                conn.rollback()
                conn.close()
                return None, None, "not_private"
            invites = list(space.get("invites") or [])
            if len(invites) >= 50:
                conn.rollback()
                conn.close()
                return None, None, "too_many_invites"
            invites.append(invite)
            space["invites"] = invites
            _log_event(space, actor, "invite_created", target=invite["id"])
            space["updatedAt"] = now_ms
            _insert_space(conn, space)
            conn.commit()
            conn.close()
            return _member_record(space, actor), token, None
        except Exception:
            try:
                conn.rollback()
            except Exception:
                pass
            conn.close()
            raise


def revoke_invite(actor, slug, invite_id):
    actor = _normalize_user(actor)
    slug = _normalize_slug(slug)
    invite_id = str(invite_id or "").strip()
    if not actor or not SPACE_SLUG_RE.fullmatch(slug) or not invite_id:
        return None, "bad_request"
    with _SPACE_LOCK:
        conn = _connect()
        try:
            conn.execute("BEGIN IMMEDIATE")
            space = _get_space(conn, slug)
            if not space:
                conn.rollback()
                conn.close()
                return None, "not_found"
            if _member_role(space, actor) not in ("owner", "admin", "moderator"):
                conn.rollback()
                conn.close()
                return None, "forbidden"
            invites = list(space.get("invites") or [])
            kept = [item for item in invites if item.get("id") != invite_id]
            if len(kept) == len(invites):
                conn.rollback()
                conn.close()
                return None, "not_found"
            space["invites"] = kept
            _log_event(space, actor, "invite_revoked", target=invite_id)
            space["updatedAt"] = int(time.time() * 1000)
            _insert_space(conn, space)
            conn.commit()
            conn.close()
            return _member_record(space, actor), None
        except Exception:
            try:
                conn.rollback()
            except Exception:
                pass
            conn.close()
            raise


def approve_join_request(actor, slug, user):
    actor = _normalize_user(actor)
    slug = _normalize_slug(slug)
    target = _normalize_user(user)
    if not actor or not SPACE_SLUG_RE.fullmatch(slug) or not target:
        return None, "bad_request"
    with _SPACE_LOCK:
        conn = _connect()
        try:
            conn.execute("BEGIN IMMEDIATE")
            space = _get_space(conn, slug)
            if not space:
                conn.rollback()
                conn.close()
                return None, "not_found"
            if _member_role(space, actor) not in ("owner", "admin", "moderator"):
                conn.rollback()
                conn.close()
                return None, "forbidden"
            if target in (space.get("banned") or []):
                conn.rollback()
                conn.close()
                return None, "banned"
            requests = list(space.get("joinRequests") or [])
            if target not in requests:
                conn.rollback()
                conn.close()
                return None, "not_requested"
            members = set(space.get("members") or [])
            members.add(target)
            space["members"] = sorted(m for m in members if m)
            space["joinRequests"] = [r for r in requests if r != target]
            _log_event(space, actor, "request_approved", target=target)
            space["updatedAt"] = int(time.time() * 1000)
            _insert_space(conn, space)
            conn.commit()
            conn.close()
            return _member_record(space, actor), None
        except Exception:
            try:
                conn.rollback()
            except Exception:
                pass
            conn.close()
            raise


def reject_join_request(actor, slug, user):
    actor = _normalize_user(actor)
    slug = _normalize_slug(slug)
    target = _normalize_user(user)
    if not actor or not SPACE_SLUG_RE.fullmatch(slug) or not target:
        return None, "bad_request"
    with _SPACE_LOCK:
        conn = _connect()
        try:
            conn.execute("BEGIN IMMEDIATE")
            space = _get_space(conn, slug)
            if not space:
                conn.rollback()
                conn.close()
                return None, "not_found"
            if _member_role(space, actor) not in ("owner", "admin", "moderator"):
                conn.rollback()
                conn.close()
                return None, "forbidden"
            requests = list(space.get("joinRequests") or [])
            if target not in requests:
                conn.rollback()
                conn.close()
                return None, "not_requested"
            space["joinRequests"] = [r for r in requests if r != target]
            _log_event(space, actor, "request_rejected", target=target)
            space["updatedAt"] = int(time.time() * 1000)
            _insert_space(conn, space)
            conn.commit()
            conn.close()
            return _member_record(space, actor), None
        except Exception:
            try:
                conn.rollback()
            except Exception:
                pass
            conn.close()
            raise


def update_member_role(actor, slug, target, role):
    actor = _normalize_user(actor)
    target = _normalize_user(target)
    slug = _normalize_slug(slug)
    role = str(role or "").strip().lower()
    if role not in ("admin", "moderator", "member") or not target:
        return None, "bad_request"
    with _SPACE_LOCK:
        conn = _connect()
        try:
            conn.execute("BEGIN IMMEDIATE")
            space = _get_space(conn, slug)
            if not space:
                conn.rollback()
                conn.close()
                return None, "not_found"
            if _member_role(space, actor) != "owner":
                conn.rollback()
                conn.close()
                return None, "forbidden"
            if target == space.get("owner"):
                conn.rollback()
                conn.close()
                return None, "cannot_change_owner"
            if target not in (space.get("members") or []):
                conn.rollback()
                conn.close()
                return None, "not_member"
            admins = [a for a in (space.get("admins") or []) if a != target]
            moderators = [m for m in (space.get("moderators") or []) if m != target]
            previous_role = _member_role(space, target)
            if role == "admin":
                admins.append(target)
            if role == "moderator":
                moderators.append(target)
            space["admins"] = sorted(admins)
            space["moderators"] = sorted(moderators)
            if previous_role != role:
                _log_event(space, actor, "role", target=target, detail=role)
            space["updatedAt"] = int(time.time() * 1000)
            _insert_space(conn, space)
            conn.commit()
            conn.close()
            return _member_record(space, actor), None
        except Exception:
            try:
                conn.rollback()
            except Exception:
                pass
            conn.close()
            raise


def remove_member(actor, slug, target):
    actor = _normalize_user(actor)
    target = _normalize_user(target)
    slug = _normalize_slug(slug)
    if not target:
        return None, "bad_request"
    with _SPACE_LOCK:
        conn = _connect()
        try:
            conn.execute("BEGIN IMMEDIATE")
            space = _get_space(conn, slug)
            if not space:
                conn.rollback()
                conn.close()
                return None, "not_found"
            actor_role = _member_role(space, actor)
            if actor_role not in ("owner", "admin", "moderator"):
                conn.rollback()
                conn.close()
                return None, "forbidden"
            if target == space.get("owner"):
                conn.rollback()
                conn.close()
                return None, "cannot_remove_owner"
            if target not in (space.get("members") or []):
                conn.rollback()
                conn.close()
                return None, "not_member"
            if not _can_moderate(space, actor, target):
                conn.rollback()
                conn.close()
                return None, "forbidden"
            space["members"] = [m for m in space.get("members", []) if m != target]
            space["admins"] = [a for a in space.get("admins", []) if a != target]
            space["moderators"] = [m for m in space.get("moderators", []) if m != target]
            space["joinRequests"] = [r for r in (space.get("joinRequests") or []) if r != target]
            _log_event(space, actor, "member_removed", target=target)
            space["updatedAt"] = int(time.time() * 1000)
            _insert_space(conn, space)
            conn.commit()
            conn.close()
            return _member_record(space, actor), None
        except Exception:
            try:
                conn.rollback()
            except Exception:
                pass
            conn.close()
            raise


def transfer_ownership(actor, slug, target):
    actor = _normalize_user(actor)
    target = _normalize_user(target)
    slug = _normalize_slug(slug)
    if not target:
        return None, "bad_request"
    with _SPACE_LOCK:
        conn = _connect()
        try:
            conn.execute("BEGIN IMMEDIATE")
            space = _get_space(conn, slug)
            if not space:
                conn.rollback()
                conn.close()
                return None, "not_found"
            if _member_role(space, actor) != "owner":
                conn.rollback()
                conn.close()
                return None, "forbidden"
            if target == actor:
                conn.rollback()
                conn.close()
                return None, "already_owner"
            if target not in (space.get("members") or []):
                conn.rollback()
                conn.close()
                return None, "not_member"
            admins = [a for a in (space.get("admins") or []) if a not in (target, actor)]
            admins.append(actor)
            space["owner"] = target
            space["admins"] = sorted(a for a in set(admins) if a in space["members"])
            _log_event(space, actor, "transferred", target=target)
            space["updatedAt"] = int(time.time() * 1000)
            _insert_space(conn, space)
            conn.commit()
            conn.close()
            return _member_record(space, actor), None
        except Exception:
            try:
                conn.rollback()
            except Exception:
                pass
            conn.close()
            raise


def ban_member(actor, slug, target):
    actor = _normalize_user(actor)
    target = _normalize_user(target)
    slug = _normalize_slug(slug)
    if not target:
        return None, "bad_request"
    with _SPACE_LOCK:
        conn = _connect()
        try:
            conn.execute("BEGIN IMMEDIATE")
            space = _get_space(conn, slug)
            if not space:
                conn.rollback()
                conn.close()
                return None, "not_found"
            actor_role = _member_role(space, actor)
            if actor_role not in ("owner", "admin"):
                conn.rollback()
                conn.close()
                return None, "forbidden"
            if target == space.get("owner"):
                conn.rollback()
                conn.close()
                return None, "cannot_ban_owner"
            if target == actor:
                conn.rollback()
                conn.close()
                return None, "cannot_ban_self"
            if target not in (space.get("members") or []):
                conn.rollback()
                conn.close()
                return None, "not_member"
            if not _can_moderate(space, actor, target):
                conn.rollback()
                conn.close()
                return None, "forbidden"
            space["members"] = [m for m in (space.get("members") or []) if m != target]
            space["admins"] = [a for a in (space.get("admins") or []) if a != target]
            space["moderators"] = [m for m in (space.get("moderators") or []) if m != target]
            space["joinRequests"] = [r for r in (space.get("joinRequests") or []) if r != target]
            banned = list(space.get("banned") or [])
            if target not in banned:
                banned.append(target)
            space["banned"] = sorted(banned)
            _log_event(space, actor, "banned", target=target)
            space["updatedAt"] = int(time.time() * 1000)
            _insert_space(conn, space)
            conn.commit()
            conn.close()
            return _member_record(space, actor), None
        except Exception:
            try:
                conn.rollback()
            except Exception:
                pass
            conn.close()
            raise


def unban_member(actor, slug, target):
    actor = _normalize_user(actor)
    target = _normalize_user(target)
    slug = _normalize_slug(slug)
    if not target:
        return None, "bad_request"
    with _SPACE_LOCK:
        conn = _connect()
        try:
            conn.execute("BEGIN IMMEDIATE")
            space = _get_space(conn, slug)
            if not space:
                conn.rollback()
                conn.close()
                return None, "not_found"
            if _member_role(space, actor) not in ("owner", "admin"):
                conn.rollback()
                conn.close()
                return None, "forbidden"
            banned = list(space.get("banned") or [])
            if target not in banned:
                conn.rollback()
                conn.close()
                return None, "not_banned"
            space["banned"] = [item for item in banned if item != target]
            _log_event(space, actor, "unbanned", target=target)
            space["updatedAt"] = int(time.time() * 1000)
            _insert_space(conn, space)
            conn.commit()
            conn.close()
            return _member_record(space, actor), None
        except Exception:
            try:
                conn.rollback()
            except Exception:
                pass
            conn.close()
            raise


def list_public_catalog(query="", limit=50):
    q = str(query or "").strip().casefold()[:100]
    try:
        limit = max(1, min(int(limit or 50), 100))
    except (TypeError, ValueError):
        limit = 50
    conn = _connect()
    try:
        if q:
            esc = q.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
            rows = conn.execute(
                "SELECT slug FROM spaces WHERE visibility='public' AND listed=1 "
                "AND search_text LIKE ? ESCAPE '\\' ORDER BY name COLLATE NOCASE, slug LIMIT ?",
                ("%" + esc + "%", limit),
            ).fetchall()
        else:
            rows = conn.execute(
                "SELECT slug FROM spaces WHERE visibility='public' AND listed=1 "
                "ORDER BY name COLLATE NOCASE, slug LIMIT ?", (limit,),
            ).fetchall()
        out = []
        for r in rows:
            space = _get_space(conn, r["slug"])
            if space:
                out.append(_public_record(space))
        return out
    finally:
        conn.close()


def remove_space(owner, slug):
    owner = _normalize_user(owner)
    slug = _normalize_slug(slug)
    with _SPACE_LOCK:
        conn = _connect()
        try:
            conn.execute("BEGIN IMMEDIATE")
            space = _get_space(conn, slug)
            if not space:
                conn.rollback()
                conn.close()
                return None, "not_found"
            if space.get("owner") != owner:
                conn.rollback()
                conn.close()
                return None, "forbidden"
            conn.execute("DELETE FROM spaces WHERE slug = ?", (slug,))
            conn.commit()
            conn.close()
            path = _photo_path(slug)
            if path:
                try:
                    os.unlink(path)
                except OSError:
                    pass
            return {"slug": slug}, None
        except Exception:
            try:
                conn.rollback()
            except Exception:
                pass
            conn.close()
            raise


def leave_space(user, slug):
    user = _normalize_user(user)
    slug = _normalize_slug(slug)
    with _SPACE_LOCK:
        conn = _connect()
        try:
            conn.execute("BEGIN IMMEDIATE")
            space = _get_space(conn, slug)
            if not space:
                conn.rollback()
                conn.close()
                return None, "not_found"
            if space.get("owner") == user:
                conn.rollback()
                conn.close()
                return None, "owner_cannot_leave"
            space["members"] = [m for m in space.get("members", []) if m != user]
            space["admins"] = [a for a in space.get("admins", []) if a != user]
            space["moderators"] = [m for m in space.get("moderators", []) if m != user]
            _log_event(space, user, "left", target=user)
            space["updatedAt"] = int(time.time() * 1000)
            _insert_space(conn, space)
            conn.commit()
            conn.close()
            return {"slug": slug}, None
        except Exception:
            try:
                conn.rollback()
            except Exception:
                pass
            conn.close()
            raise


def set_space_photo(actor, slug, data_b64, _mime=""):
    actor = _normalize_user(actor)
    slug = _normalize_slug(slug)
    if not actor or not SPACE_SLUG_RE.fullmatch(slug):
        return None, "bad_request"
    try:
        raw = base64.b64decode(str(data_b64 or ""), validate=True)
    except (binascii.Error, ValueError):
        return None, "bad_photo"
    if not raw or len(raw) > MAX_PHOTO_BYTES:
        return None, "photo_too_large" if raw else "bad_photo"
    mime = _sniff_image(raw)
    if not mime:
        return None, "bad_photo"
    path = _photo_path(slug)
    if not path:
        return None, "bad_slug"
    with _SPACE_LOCK:
        conn = _connect()
        try:
            conn.execute("BEGIN IMMEDIATE")
            space = _get_space(conn, slug)
            if not space:
                conn.rollback()
                conn.close()
                return None, "not_found"
            if _member_role(space, actor) != "owner":
                conn.rollback()
                conn.close()
                return None, "forbidden"
            now_ms = int(time.time() * 1000)
            os.makedirs(_photo_dir(), mode=0o700, exist_ok=True)
            tmp = path + ".tmp-%d" % os.getpid()
            fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
            try:
                with os.fdopen(fd, "wb") as f:
                    f.write(raw)
                    f.flush()
                    os.fsync(f.fileno())
                os.replace(tmp, path)
            except Exception:
                try:
                    os.unlink(tmp)
                except Exception:
                    pass
                raise
            space["photoUpdatedAt"] = now_ms
            space["photoMime"] = mime
            _log_event(space, actor, "photo")
            space["updatedAt"] = now_ms
            _insert_space(conn, space)
            conn.commit()
            conn.close()
            return _member_record(space, actor), None
        except Exception:
            try:
                conn.rollback()
            except Exception:
                pass
            conn.close()
            raise


def get_space_photo(slug, token=""):
    slug = _normalize_slug(slug)
    if not SPACE_SLUG_RE.fullmatch(slug):
        return None, "", "bad_slug"
    conn = _connect()
    try:
        space = _get_space(conn, slug)
        if not space:
            return None, "", "not_found"
        if space.get("visibility") != "public" and not _token_matches(space, token):
            return None, "", "not_found"
        mime = str(space.get("photoMime") or "")
        updated = int(space.get("photoUpdatedAt") or 0)
    finally:
        conn.close()
    path = _photo_path(slug)
    if not updated or not path or not os.path.isfile(path):
        return None, "", "not_found"
    try:
        with open(path, "rb") as f:
            raw = f.read(MAX_PHOTO_BYTES + 1)
    except OSError:
        return None, "", "not_found"
    if not raw or len(raw) > MAX_PHOTO_BYTES:
        return None, "", "not_found"
    return raw, mime or _sniff_image(raw), None


def get_space_photo_for_member(user, slug):
    user = _normalize_user(user)
    slug = _normalize_slug(slug)
    if not user or not SPACE_SLUG_RE.fullmatch(slug):
        return None, "", "bad_request"
    conn = _connect()
    try:
        space = _get_space(conn, slug)
        if not space:
            return None, "", "not_found"
        if _member_role(space, user) not in ("owner", "admin", "moderator", "member"):
            return None, "", "not_found"
        mime = str(space.get("photoMime") or "")
        updated = int(space.get("photoUpdatedAt") or 0)
    finally:
        conn.close()
    path = _photo_path(slug)
    if not updated or not path or not os.path.isfile(path):
        return None, "", "not_found"
    try:
        with open(path, "rb") as f:
            raw = f.read(MAX_PHOTO_BYTES + 1)
    except OSError:
        return None, "", "not_found"
    if not raw or len(raw) > MAX_PHOTO_BYTES:
        return None, "", "not_found"
    return raw, mime or _sniff_image(raw), None
