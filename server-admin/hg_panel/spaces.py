"""Shareable spaces: public aliases and private invitation links."""
import fcntl
import hashlib
import json
import os
import re
import secrets
import threading
import time
from contextlib import contextmanager

from hg_panel.core import DOMAIN, MUC_SERVICE, rooms

SPACES_FILE = os.environ.get("SPACES_FILE", "/var/lib/hg-server-admin/spaces.json")
SPACE_SLUG_RE = re.compile(r"^[a-z][a-z0-9_]{1,21}_space$")
PEER_RE = re.compile(r"^[a-z0-9._-]{1,64}@[a-z0-9.-]{1,128}$")
_SPACE_LOCK = threading.RLock()


def _load_unlocked():
    try:
        with open(SPACES_FILE, "r", encoding="utf-8") as f:
            data = json.load(f)
        return data if isinstance(data, dict) else {}
    except Exception:
        return {}


def _save_unlocked(data):
    os.makedirs(os.path.dirname(SPACES_FILE), exist_ok=True)
    tmp = SPACES_FILE + ".tmp-%d" % os.getpid()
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
    os.replace(tmp, SPACES_FILE)


@contextmanager
def _locked(write=False):
    with _SPACE_LOCK:
        os.makedirs(os.path.dirname(SPACES_FILE), exist_ok=True)
        with open(SPACES_FILE + ".lock", "a+") as lock_f:
            fcntl.flock(lock_f, fcntl.LOCK_EX if write else fcntl.LOCK_SH)
            data = _load_unlocked()
            yield data
            if write:
                _save_unlocked(data)


def _normalize_user(user):
    return str(user or "").strip().lower().split("/")[0]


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


def _normalize_slug(raw):
    slug = str(raw or "").strip().lower().lstrip("@")
    if slug and not slug.endswith("_space"):
        slug += "_space"
    return slug


def _public_record(space):
    return {
        "slug": space["slug"],
        "name": space["name"],
        "visibility": space["visibility"],
        "peers": list(space.get("peers") or []),
        "updatedAt": int(space.get("updatedAt") or 0),
    }


def _member_record(space):
    out = _public_record(space)
    out["owner"] = space.get("owner", "")
    out["members"] = sorted(space.get("members") or [])
    return out


def _token_matches(space, token):
    token = str(token or "")
    expected = str(space.get("inviteHash") or "")
    if not token or not expected:
        return False
    return secrets.compare_digest(hashlib.sha256(token.encode("utf-8")).hexdigest(), expected)


def upsert_space(owner, body):
    owner = _normalize_user(owner)
    slug = _normalize_slug((body or {}).get("slug"))
    name = str((body or {}).get("name") or "").strip()
    visibility = str((body or {}).get("visibility") or "private").strip().lower()
    if not owner or not SPACE_SLUG_RE.fullmatch(slug):
        return None, "bad_slug", None
    if not name or len(name) > 80:
        return None, "bad_name", None
    if visibility not in ("public", "private"):
        return None, "bad_visibility", None
    peers = _clean_peers((body or {}).get("peers", []), visibility)
    if peers is None:
        return None, "bad_peers", None

    invite_token = None
    with _locked(write=True) as data:
        space = data.get(slug)
        if space and space.get("owner") != owner:
            return None, "slug_taken", None
        if not space:
            space = {"slug": slug, "owner": owner, "members": [owner]}
        space.update({"name": name, "visibility": visibility,
                      "peers": peers, "updatedAt": int(time.time() * 1000)})
        if visibility == "public":
            space.pop("inviteHash", None)
        elif not space.get("inviteHash"):
            invite_token = secrets.token_urlsafe(24)
            space["inviteHash"] = hashlib.sha256(invite_token.encode("utf-8")).hexdigest()
        data[slug] = space
        result = _member_record(space)
    return result, None, invite_token


def list_spaces_for(user):
    user = _normalize_user(user)
    if not user:
        return []
    with _locked() as data:
        out = [_member_record(space) for space in data.values()
               if user == space.get("owner") or user in (space.get("members") or [])]
    return sorted(out, key=lambda x: (x.get("name", "").casefold(), x.get("slug", "")))


def get_space_for_link(slug, token=""):
    slug = _normalize_slug(slug)
    if not SPACE_SLUG_RE.fullmatch(slug):
        return None, "bad_slug"
    with _locked() as data:
        space = data.get(slug)
        if not space:
            return None, "not_found"
        if space.get("visibility") == "public":
            return _public_record(space), None
        if not _token_matches(space, token):
            return None, "not_found"
        return _public_record(space), None


def join_space(user, slug, token=""):
    user = _normalize_user(user)
    slug = _normalize_slug(slug)
    if not user or not SPACE_SLUG_RE.fullmatch(slug):
        return None, "bad_request"
    with _locked(write=True) as data:
        space = data.get(slug)
        if not space:
            return None, "not_found"
        if space.get("visibility") != "public" and not _token_matches(space, token):
            return None, "not_found"
        members = set(space.get("members") or [])
        members.add(space.get("owner", ""))
        members.add(user)
        space["members"] = sorted(m for m in members if m)
        space["updatedAt"] = int(time.time() * 1000)
        data[slug] = space
        return _member_record(space), None


def rotate_invite(owner, slug):
    owner = _normalize_user(owner)
    slug = _normalize_slug(slug)
    if not owner or not SPACE_SLUG_RE.fullmatch(slug):
        return None, "bad_request"
    token = secrets.token_urlsafe(24)
    with _locked(write=True) as data:
        space = data.get(slug)
        if not space:
            return None, "not_found"
        if space.get("owner") != owner:
            return None, "forbidden"
        if space.get("visibility") != "private":
            return None, "not_private"
        space["inviteHash"] = hashlib.sha256(token.encode("utf-8")).hexdigest()
        space["updatedAt"] = int(time.time() * 1000)
        data[slug] = space
        return _member_record(space), token


def remove_space(owner, slug):
    owner = _normalize_user(owner)
    slug = _normalize_slug(slug)
    with _locked(write=True) as data:
        space = data.get(slug)
        if not space:
            return None, "not_found"
        if space.get("owner") != owner:
            return None, "forbidden"
        del data[slug]
        return {"slug": slug}, None


def leave_space(user, slug):
    user = _normalize_user(user)
    slug = _normalize_slug(slug)
    with _locked(write=True) as data:
        space = data.get(slug)
        if not space:
            return None, "not_found"
        if space.get("owner") == user:
            return None, "owner_cannot_leave"
        space["members"] = [m for m in space.get("members", []) if m != user]
        data[slug] = space
        return {"slug": slug}, None
