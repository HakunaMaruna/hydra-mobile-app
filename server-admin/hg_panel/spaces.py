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
from contextlib import contextmanager

from hg_panel.core import DOMAIN, MUC_SERVICE, rooms

SPACES_FILE = os.environ.get("SPACES_FILE", "/var/lib/hg-server-admin/spaces.json")
SPACES_DB = os.environ.get("SPACES_DB", "/var/lib/hg-server-admin/spaces.db")
SPACE_SLUG_RE = re.compile(r"^[a-z][a-z0-9_]{1,21}_space$")
PEER_RE = re.compile(r"^[a-z0-9._-]{1,64}@[a-z0-9.-]{1,128}$")
MAX_DESCRIPTION = 500
MAX_PHOTO_BYTES = 256 * 1024
_SPACE_LOCK = threading.RLock()


def _db_connect():
    parent = os.path.dirname(SPACES_DB) or "."
    os.makedirs(parent, mode=0o700, exist_ok=True)
    conn = sqlite3.connect(SPACES_DB, timeout=10)
    conn.row_factory = sqlite3.Row
    try:
        conn.execute("PRAGMA journal_mode=WAL")
    except Exception:
        pass
    return conn


def _db_init(conn):
    conn.execute("""
        CREATE TABLE IF NOT EXISTS spaces (
            slug TEXT PRIMARY KEY,
            name TEXT NOT NULL DEFAULT '',
            visibility TEXT NOT NULL DEFAULT 'private',
            listed INTEGER NOT NULL DEFAULT 0,
            owner TEXT NOT NULL DEFAULT '',
            updated_at INTEGER NOT NULL DEFAULT 0,
            photo_updated_at INTEGER NOT NULL DEFAULT 0,
            data TEXT NOT NULL
        )
    """)
    conn.execute("CREATE INDEX IF NOT EXISTS idx_spaces_visibility_listed ON spaces(visibility, listed)")
    conn.execute("CREATE INDEX IF NOT EXISTS idx_spaces_owner ON spaces(owner)")
    conn.execute("CREATE INDEX IF NOT EXISTS idx_spaces_updated ON spaces(updated_at)")


def _db_migrate_from_json(conn):
    count = conn.execute("SELECT COUNT(*) FROM spaces").fetchone()[0]
    if count:
        return
    try:
        with open(SPACES_FILE, "r", encoding="utf-8") as f:
            raw = json.load(f)
    except Exception:
        return
    if not isinstance(raw, dict):
        return
    for slug, space in raw.items():
        if not isinstance(space, dict):
            continue
        _db_persist(conn, space)


def _db_persist(conn, space):
    if not isinstance(space, dict):
        return
    space = _ensure_space(space)
    slug = str(space.get("slug") or "").strip()
    if not slug:
        return
    try:
        listed = 1 if space.get("listed") else 0
        updated_at = int(space.get("updatedAt") or 0)
        photo_updated_at = int(space.get("photoUpdatedAt") or 0)
    except (TypeError, ValueError):
        listed = 0
        updated_at = 0
        photo_updated_at = 0
    blob = json.dumps(space, ensure_ascii=False, sort_keys=True)
    conn.execute(
        "INSERT OR REPLACE INTO spaces (slug, name, visibility, listed, owner, updated_at, photo_updated_at, data) "
        "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
        (slug, str(space.get("name") or "")[:80], str(space.get("visibility") or "private"),
         listed, str(space.get("owner") or ""), updated_at, photo_updated_at, blob),
    )


@contextmanager
def _locked(write=False):
    with _SPACE_LOCK:
        conn = _db_connect()
        try:
            conn.execute("BEGIN IMMEDIATE" if write else "BEGIN")
            _db_init(conn)
            _db_migrate_from_json(conn)
            rows = conn.execute("SELECT data FROM spaces").fetchall()
            data = {}
            for row in rows:
                try:
                    space = json.loads(row["data"])
                except Exception:
                    continue
                space = _ensure_space(space)
                slug = str(space.get("slug") or "").strip()
                if slug:
                    data[slug] = space
            yield data
            if write:
                existing = {r[0] for r in conn.execute("SELECT slug FROM spaces").fetchall()}
                for slug, space in data.items():
                    _db_persist(conn, space)
                for slug in existing - set(data.keys()):
                    conn.execute("DELETE FROM spaces WHERE slug = ?", (slug,))
            conn.commit()
        except Exception:
            try:
                conn.rollback()
            except Exception:
                pass
            raise
        finally:
            try:
                conn.close()
            except Exception:
                pass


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
    """Fill defaults for records written by older versions of the API."""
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
    return space


def _member_role(space, user):
    user = _normalize_user(user)
    if not user or not isinstance(space, dict):
        return ""
    if space.get("owner") == user:
        return "owner"
    if user in (space.get("admins") or []):
        return "admin"
    if user in (space.get("members") or []):
        return "member"
    return ""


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
    known_public = set()
    if visibility == "public":
        try:
            for row in rooms() or []:
                if row.get("public") and not row.get("membersOnly"):
                    name = str(row.get("name") or "").strip().lower()
                    jid = str(row.get("jid") or "").strip().lower()
                    if not jid and name:
                        jid = name + "@" + MUC_SERVICE
                    if jid:
                        known_public.add(jid.split("/")[0])
        except Exception:
            known_public = set()
    out = []
    for item in raw[:500]:
        raw_peer = item.get("jid") if isinstance(item, dict) else item
        peer = _clean_peer(raw_peer)
        if not peer or peer in out:
            continue
        # Open spaces must not publish personal chats or unlisted/private rooms.
        if visibility == "public" and peer not in known_public:
            continue
        out.append(peer)
    return out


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


def _invite_active(invite, now_ms=None):
    now_ms = int(time.time() * 1000) if now_ms is None else now_ms
    if invite.get("expiresAt") and now_ms > int(invite.get("expiresAt")):
        return False
    if invite.get("maxUses") and int(invite.get("uses") or 0) >= int(invite.get("maxUses")):
        return False
    return True


def _public_invites(space):
    now_ms = int(time.time() * 1000)
    out = []
    for invite in space.get("invites") or []:
        out.append({
            "id": invite.get("id", ""),
            "createdAt": int(invite.get("createdAt") or 0),
            "expiresAt": int(invite.get("expiresAt") or 0),
            "maxUses": int(invite.get("maxUses") or 0),
            "uses": int(invite.get("uses") or 0),
            "active": _invite_active(invite, now_ms),
        })
    return sorted(out, key=lambda x: (-x["createdAt"], x["id"]))


def _member_record(space, viewer=None):
    _ensure_space(space)
    out = _public_record(space)
    out["owner"] = space.get("owner", "")
    out["admins"] = list(space.get("admins") or [])
    out["members"] = sorted(space.get("members") or [])
    privileged = viewer is None or _member_role(space, viewer) in ("owner", "admin")
    out["invites"] = _public_invites(space) if privileged else []
    out["joinRequests"] = list(space.get("joinRequests") or []) if privileged else []
    out["banned"] = list(space.get("banned") or []) if privileged else []
    out["events"] = list(space.get("events") or []) if privileged else []
    return out


def _log_event(space, actor, kind, target="", detail=""):
    """Append a moderation event to the space log (bounded to 200 entries)."""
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
    """Return the invite record matched by token, or 'legacy'/'hash' marker."""
    token = str(token or "")
    if not token:
        return None
    digest = hashlib.sha256(token.encode("utf-8")).hexdigest()
    now_ms = int(time.time() * 1000)
    for invite in space.get("invites") or []:
        if not _invite_active(invite, now_ms):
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
    return matched is not None


def _photo_dir():
    return os.path.join(os.path.dirname(SPACES_FILE), "space-photos")


def _photo_path(slug):
    slug = _normalize_slug(slug)
    if not SPACE_SLUG_RE.fullmatch(slug):
        return ""
    return os.path.join(_photo_dir(), slug + ".img")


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
    with _locked(write=True) as data:
        space = data.get(slug)
        if not space:
            return None, "not_found"
        _ensure_space(space)
        if _member_role(space, actor) not in ("owner", "admin"):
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
        data[slug] = space
        return _member_record(space, actor), None


def get_space_photo(slug, token=""):
    slug = _normalize_slug(slug)
    if not SPACE_SLUG_RE.fullmatch(slug):
        return None, "", "bad_slug"
    with _locked() as data:
        space = data.get(slug)
        if not space:
            return None, "", "not_found"
        _ensure_space(space)
        if space.get("visibility") != "public" and not _token_matches(space, token):
            return None, "", "not_found"
        mime = str(space.get("photoMime") or "")
        updated = int(space.get("photoUpdatedAt") or 0)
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
    with _locked() as data:
        space = data.get(slug)
        if not space:
            return None, "", "not_found"
        _ensure_space(space)
        if _member_role(space, user) not in ("owner", "admin", "member"):
            return None, "", "not_found"
        mime = str(space.get("photoMime") or "")
        updated = int(space.get("photoUpdatedAt") or 0)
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


def upsert_space(owner, body):
    owner = _normalize_user(owner)
    slug = _normalize_slug((body or {}).get("slug"))
    name = str((body or {}).get("name") or "").strip()
    visibility = str((body or {}).get("visibility") or "private").strip().lower()
    join_mode = str((body or {}).get("joinMode") or "").strip().lower()
    listed_input = (body or {}).get("listed")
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

    invite_token = None
    with _locked(write=True) as data:
        space = data.get(slug)
        if space:
            _ensure_space(space)
            role = _member_role(space, owner)
            if not role:
                return None, "slug_taken", None
            if role == "member":
                return None, "forbidden", None
        else:
            space = {"slug": slug, "owner": owner, "members": [owner],
                     "admins": [], "description": "", "joinMode": "open",
                     "listed": False, "banned": [], "events": [],
                     "invites": [], "joinRequests": []}

    peers = _clean_peers((body or {}).get("peers", []), visibility)
    if peers is None:
        return None, "bad_peers", None

    with _locked(write=True) as data:
        existing = data.get(slug)
        was_existing = existing is not None
        if existing:
            _ensure_space(existing)
            role = _member_role(existing, owner)
            if not role:
                return None, "slug_taken", None
            if role == "member":
                return None, "forbidden", None
            space = existing
        before = {
            "name": space.get("name", ""),
            "description": space.get("description", ""),
            "visibility": space.get("visibility", ""),
            "joinMode": space.get("joinMode", "open"),
            "listed": bool(space.get("listed")),
            "peers": list(space.get("peers") or []),
        }
        if "description" in (body or {}):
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
            space.pop("inviteHash", None)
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
        data[slug] = space
        result = _member_record(space, owner)
    return result, None, invite_token


def list_spaces_for(user):
    user = _normalize_user(user)
    if not user:
        return []
    with _locked() as data:
        out = []
        for space in data.values():
            _ensure_space(space)
            if user == space.get("owner") or user in (space.get("members") or []):
                out.append(_member_record(space, user))
    return sorted(out, key=lambda x: (x.get("name", "").casefold(), x.get("slug", "")))


def get_space_for_link(slug, token=""):
    slug = _normalize_slug(slug)
    if not SPACE_SLUG_RE.fullmatch(slug):
        return None, "bad_slug"
    with _locked() as data:
        space = data.get(slug)
        if not space:
            return None, "not_found"
        _ensure_space(space)
        if space.get("visibility") == "public":
            return _public_record(space), None
        if not _token_matches(space, token):
            return None, "not_found"
        return _public_record(space), None


def join_space(user, slug, token=""):
    """Join directly or record a pending request when joinMode is approval."""
    user = _normalize_user(user)
    slug = _normalize_slug(slug)
    if not user or not SPACE_SLUG_RE.fullmatch(slug):
        return None, "bad_request"
    with _locked(write=True) as data:
        space = data.get(slug)
        if not space:
            return None, "not_found"
        _ensure_space(space)
        if space.get("visibility") != "public" and not _token_matches(space, token):
            return None, "not_found"
        if user in (space.get("banned") or []):
            return None, "banned"
        if user in (space.get("members") or []):
            return _member_record(space, user), None
        if space.get("joinMode") == "approval":
            requests = list(space.get("joinRequests") or [])
            if user not in requests:
                requests.append(user)
                _log_event(space, user, "requested")
            _consume_token(space, token)
            space["joinRequests"] = sorted(requests)
            space["updatedAt"] = int(time.time() * 1000)
            data[slug] = space
            pending = _public_record(space)
            pending["pending"] = True
            return pending, None
        members = set(space.get("members") or [])
        members.add(space.get("owner", ""))
        members.add(user)
        _consume_token(space, token)
        space["members"] = sorted(m for m in members if m)
        space["joinRequests"] = [r for r in (space.get("joinRequests") or []) if r != user]
        _log_event(space, user, "joined")
        space["updatedAt"] = int(time.time() * 1000)
        data[slug] = space
        return _member_record(space, user), None


def rotate_invite(actor, slug):
    actor = _normalize_user(actor)
    slug = _normalize_slug(slug)
    if not actor or not SPACE_SLUG_RE.fullmatch(slug):
        return None, "bad_request"
    token = secrets.token_urlsafe(24)
    with _locked(write=True) as data:
        space = data.get(slug)
        if not space:
            return None, "not_found"
        _ensure_space(space)
        if _member_role(space, actor) not in ("owner", "admin"):
            return None, "forbidden"
        if space.get("visibility") != "private":
            return None, "not_private"
        space["inviteHash"] = hashlib.sha256(token.encode("utf-8")).hexdigest()
        _log_event(space, actor, "invite_rotated")
        space["updatedAt"] = int(time.time() * 1000)
        data[slug] = space
        return _member_record(space, actor), token


def create_invite(actor, slug, expires_in_hours=0, max_uses=0):
    """Create one additional private invite link with optional expiry/limit."""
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
    with _locked(write=True) as data:
        space = data.get(slug)
        if not space:
            return None, None, "not_found"
        _ensure_space(space)
        if _member_role(space, actor) not in ("owner", "admin"):
            return None, None, "forbidden"
        if space.get("visibility") != "private":
            return None, None, "not_private"
        invites = list(space.get("invites") or [])
        if len(invites) >= 50:
            return None, None, "too_many_invites"
        invites.append(invite)
        space["invites"] = invites
        _log_event(space, actor, "invite_created", target=invite["id"])
        space["updatedAt"] = now_ms
        data[slug] = space
        return _member_record(space, actor), token, None


def revoke_invite(actor, slug, invite_id):
    actor = _normalize_user(actor)
    slug = _normalize_slug(slug)
    invite_id = str(invite_id or "").strip()
    if not actor or not SPACE_SLUG_RE.fullmatch(slug) or not invite_id:
        return None, "bad_request"
    with _locked(write=True) as data:
        space = data.get(slug)
        if not space:
            return None, "not_found"
        _ensure_space(space)
        if _member_role(space, actor) not in ("owner", "admin"):
            return None, "forbidden"
        invites = list(space.get("invites") or [])
        kept = [item for item in invites if item.get("id") != invite_id]
        if len(kept) == len(invites):
            return None, "not_found"
        space["invites"] = kept
        _log_event(space, actor, "invite_revoked", target=invite_id)
        space["updatedAt"] = int(time.time() * 1000)
        data[slug] = space
        return _member_record(space, actor), None


def approve_join_request(actor, slug, user):
    actor = _normalize_user(actor)
    slug = _normalize_slug(slug)
    target = _normalize_user(user)
    if not actor or not SPACE_SLUG_RE.fullmatch(slug) or not target:
        return None, "bad_request"
    with _locked(write=True) as data:
        space = data.get(slug)
        if not space:
            return None, "not_found"
        _ensure_space(space)
        if _member_role(space, actor) not in ("owner", "admin"):
            return None, "forbidden"
        if target in (space.get("banned") or []):
            return None, "banned"
        requests = list(space.get("joinRequests") or [])
        if target not in requests:
            return None, "not_requested"
        members = set(space.get("members") or [])
        members.add(target)
        space["members"] = sorted(m for m in members if m)
        space["joinRequests"] = [r for r in requests if r != target]
        _log_event(space, actor, "request_approved", target=target)
        space["updatedAt"] = int(time.time() * 1000)
        data[slug] = space
        return _member_record(space, actor), None


def reject_join_request(actor, slug, user):
    actor = _normalize_user(actor)
    slug = _normalize_slug(slug)
    target = _normalize_user(user)
    if not actor or not SPACE_SLUG_RE.fullmatch(slug) or not target:
        return None, "bad_request"
    with _locked(write=True) as data:
        space = data.get(slug)
        if not space:
            return None, "not_found"
        _ensure_space(space)
        if _member_role(space, actor) not in ("owner", "admin"):
            return None, "forbidden"
        requests = list(space.get("joinRequests") or [])
        if target not in requests:
            return None, "not_requested"
        space["joinRequests"] = [r for r in requests if r != target]
        _log_event(space, actor, "request_rejected", target=target)
        space["updatedAt"] = int(time.time() * 1000)
        data[slug] = space
        return _member_record(space, actor), None


def update_member_role(actor, slug, target, role):
    actor = _normalize_user(actor)
    target = _normalize_user(target)
    slug = _normalize_slug(slug)
    role = str(role or "").strip().lower()
    if role not in ("admin", "member") or not target:
        return None, "bad_request"
    with _locked(write=True) as data:
        space = data.get(slug)
        if not space:
            return None, "not_found"
        _ensure_space(space)
        if _member_role(space, actor) != "owner":
            return None, "forbidden"
        if target == space.get("owner"):
            return None, "cannot_change_owner"
        if target not in (space.get("members") or []):
            return None, "not_member"
        admins = [a for a in (space.get("admins") or []) if a != target]
        was_admin = target in (space.get("admins") or [])
        if role == "admin":
            admins.append(target)
        space["admins"] = sorted(admins)
        if was_admin != (role == "admin"):
            _log_event(space, actor, "role", target=target, detail=role)
        space["updatedAt"] = int(time.time() * 1000)
        data[slug] = space
        return _member_record(space, actor), None


def remove_member(actor, slug, target):
    actor = _normalize_user(actor)
    target = _normalize_user(target)
    slug = _normalize_slug(slug)
    if not target:
        return None, "bad_request"
    with _locked(write=True) as data:
        space = data.get(slug)
        if not space:
            return None, "not_found"
        _ensure_space(space)
        actor_role = _member_role(space, actor)
        if actor_role not in ("owner", "admin"):
            return None, "forbidden"
        if target == space.get("owner"):
            return None, "cannot_remove_owner"
        if target not in (space.get("members") or []):
            return None, "not_member"
        if target in (space.get("admins") or []) and actor_role != "owner":
            return None, "forbidden"
        space["members"] = [m for m in space.get("members", []) if m != target]
        space["admins"] = [a for a in space.get("admins", []) if a != target]
        space["joinRequests"] = [r for r in (space.get("joinRequests") or []) if r != target]
        _log_event(space, actor, "member_removed", target=target)
        space["updatedAt"] = int(time.time() * 1000)
        data[slug] = space
        return _member_record(space, actor), None


def transfer_ownership(actor, slug, target):
    actor = _normalize_user(actor)
    target = _normalize_user(target)
    slug = _normalize_slug(slug)
    if not target:
        return None, "bad_request"
    with _locked(write=True) as data:
        space = data.get(slug)
        if not space:
            return None, "not_found"
        _ensure_space(space)
        if _member_role(space, actor) != "owner":
            return None, "forbidden"
        if target == actor:
            return None, "already_owner"
        if target not in (space.get("members") or []):
            return None, "not_member"
        admins = [a for a in (space.get("admins") or []) if a not in (target, actor)]
        admins.append(actor)
        space["owner"] = target
        space["admins"] = sorted(a for a in set(admins) if a in space["members"])
        _log_event(space, actor, "transferred", target=target)
        space["updatedAt"] = int(time.time() * 1000)
        data[slug] = space
        return _member_record(space, actor), None


def ban_member(actor, slug, target):
    actor = _normalize_user(actor)
    target = _normalize_user(target)
    slug = _normalize_slug(slug)
    if not target:
        return None, "bad_request"
    with _locked(write=True) as data:
        space = data.get(slug)
        if not space:
            return None, "not_found"
        _ensure_space(space)
        actor_role = _member_role(space, actor)
        if actor_role not in ("owner", "admin"):
            return None, "forbidden"
        if target == space.get("owner"):
            return None, "cannot_ban_owner"
        if target == actor:
            return None, "cannot_ban_self"
        if target in (space.get("admins") or []) and actor_role != "owner":
            return None, "forbidden"
        space["members"] = [m for m in (space.get("members") or []) if m != target]
        space["admins"] = [a for a in (space.get("admins") or []) if a != target]
        space["joinRequests"] = [r for r in (space.get("joinRequests") or []) if r != target]
        banned = list(space.get("banned") or [])
        if target not in banned:
            banned.append(target)
        space["banned"] = sorted(banned)
        _log_event(space, actor, "banned", target=target)
        space["updatedAt"] = int(time.time() * 1000)
        data[slug] = space
        return _member_record(space, actor), None


def unban_member(actor, slug, target):
    actor = _normalize_user(actor)
    target = _normalize_user(target)
    slug = _normalize_slug(slug)
    if not target:
        return None, "bad_request"
    with _locked(write=True) as data:
        space = data.get(slug)
        if not space:
            return None, "not_found"
        _ensure_space(space)
        if _member_role(space, actor) not in ("owner", "admin"):
            return None, "forbidden"
        banned = list(space.get("banned") or [])
        if target not in banned:
            return None, "not_banned"
        space["banned"] = [item for item in banned if item != target]
        _log_event(space, actor, "unbanned", target=target)
        space["updatedAt"] = int(time.time() * 1000)
        data[slug] = space
        return _member_record(space, actor), None


def list_public_catalog(query="", limit=50):
    q = str(query or "").strip().casefold()[:100]
    try:
        limit = max(1, min(int(limit or 50), 100))
    except (TypeError, ValueError):
        limit = 50
    with _locked() as data:
        out = []
        for space in data.values():
            _ensure_space(space)
            if space.get("visibility") != "public" or not space.get("listed"):
                continue
            if q:
                hay = " ".join([space.get("name", ""), space.get("slug", ""),
                                space.get("description", "")]).casefold()
                if q not in hay:
                    continue
            out.append(_public_record(space))
    out.sort(key=lambda item: (item.get("name", "").casefold(), item.get("slug", "")))
    return out[:limit]


def remove_space(owner, slug):
    owner = _normalize_user(owner)
    slug = _normalize_slug(slug)
    with _locked(write=True) as data:
        space = data.get(slug)
        if not space:
            return None, "not_found"
        _ensure_space(space)
        if space.get("owner") != owner:
            return None, "forbidden"
        del data[slug]
        path = _photo_path(slug)
        if path:
            try:
                os.unlink(path)
            except OSError:
                pass
        return {"slug": slug}, None


def leave_space(user, slug):
    user = _normalize_user(user)
    slug = _normalize_slug(slug)
    with _locked(write=True) as data:
        space = data.get(slug)
        if not space:
            return None, "not_found"
        _ensure_space(space)
        if space.get("owner") == user:
            return None, "owner_cannot_leave"
        space["members"] = [m for m in space.get("members", []) if m != user]
        space["admins"] = [a for a in space.get("admins", []) if a != user]
        _log_event(space, user, "left", target=user)
        space["updatedAt"] = int(time.time() * 1000)
        data[slug] = space
        return {"slug": slug}, None
