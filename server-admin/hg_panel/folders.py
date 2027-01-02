"""Per-account chat folder configuration synced across devices.

Each account owns an ordered list of folders (Telegram-style tabs above the
chat list). Folders contain presentation fields (name/icon/color) and rules:
chat types to include, unread-only filter, archived chats, plus explicit
include/exclude peer lists. Stored in a small JSON file next to the other
panel stores, with an atomic write + flock so concurrent requests are safe.

Sync model: optimistic concurrency via a per-account ``rev`` counter.
POST must send ``rev`` (the revision the edit was based on); the server
accepts when it matches the stored revision and increments it, otherwise
returns ``conflict`` together with the current server snapshot. The client
rebases its pending local edit on the fresh snapshot and retries.

The same snapshot also carries account-level "archive" (peer list), "favorites"
(chat bookmarks) and folder "deleted" tombstones (so another device removes a
folder that was deleted while it was offline). All three are optional on POST:
omitting a field keeps whatever the server already stores, an empty array
clears it.
"""
import json
import os
import re
import threading

FOLDERS_FILE = os.environ.get("FOLDERS_FILE", "/var/lib/hg-server-admin/folders.json")

MAX_FOLDERS = 20
MAX_NAME_LEN = 32
MAX_ICON_LEN = 16
MAX_CHATS_PER_LIST = 100
MAX_PEER_LEN = 200
MAX_ID_LEN = 32
MAX_DELETED_IDS = 100
TOMBSTONE_TTL_REVS = 200
MAX_ARCHIVE = 1000
MAX_FAVORITES = 1000
MAX_FAVORITE_ID_LEN = 128
MAX_FAVORITE_TITLE_LEN = 200
MAX_FAVORITE_PREVIEW_LEN = 300

ALLOWED_TYPES = ("direct", "group", "channel", "bot")
DEFAULT_COLOR = "#20A56A"

_ID_RE = re.compile(r"^[a-z0-9_-]{1,%d}$" % MAX_ID_LEN)
_COLOR_RE = re.compile(r"^#[0-9A-Fa-f]{6}$")
_PEER_RE = re.compile(r"^[^\s/<>\"'&]+@[^\s/<>\"'&]+$")
_LOCK = threading.RLock()


def _valid_owner(owner):
    v = (owner or "").strip().lower()
    if not v or len(v) > MAX_PEER_LEN or not _PEER_RE.match(v):
        return ""
    return v


def _valid_peer(peer):
    if not isinstance(peer, str):
        return ""
    v = peer.strip().lower()
    if "/" in v:
        v = v.split("/", 1)[0]
    if not v or len(v) > MAX_PEER_LEN or not _PEER_RE.match(v):
        return ""
    return v


def _clean_text(value, max_len):
    """Single-line printable text, trimmed. Returns '' when invalid."""
    if not isinstance(value, str):
        return ""
    v = value.strip()
    if not v or len(v) > max_len:
        return ""
    if any(ord(ch) < 32 or ord(ch) == 127 for ch in v):
        return ""
    return v


def _clean_peers(raw, max_items=MAX_CHATS_PER_LIST,
                 errs=("bad_chats", "bad_chat", "too_many_chats")):
    """Validate a peer list. ``raw is None`` yields an empty list.

    ``errs`` is ``(not_a_list, bad_item, too_many)`` so the same logic can
    back both folder chat rules and the account archive list.
    """
    if raw is None:
        return [], None
    if not isinstance(raw, list):
        return None, errs[0]
    if len(raw) > max_items * 4:
        # Reject oversized payloads before any per-item work (cheap DoS guard).
        return None, errs[2]
    seen = set()
    out = []
    for item in raw:
        p = _valid_peer(item)
        if not p:
            return None, errs[1]
        if p not in seen:
            seen.add(p)
            out.append(p)
            if len(out) > max_items:
                return None, errs[2]
    return out, None


ARCHIVE_ERRORS = ("bad_archive", "bad_archive_peer", "too_many_archive")


def _clean_flag(raw):
    """Strict boolean parsing: missing -> False, non-bool -> error."""
    if raw is None:
        return False, None
    if not isinstance(raw, bool):
        return None, "bad_flag"
    return raw, None


def _normalize_folder(raw, seen_ids, seen_names):
    """Return (folder_dict, error)."""
    if not isinstance(raw, dict):
        return None, "bad_folder"
    fid = str(raw.get("id") or "").strip().lower()
    if not _ID_RE.match(fid):
        return None, "bad_id"
    if fid in seen_ids:
        return None, "duplicate_id"
    name = _clean_text(raw.get("name"), MAX_NAME_LEN)
    if not name:
        return None, "bad_name"
    if name.casefold() in seen_names:
        return None, "duplicate_name"
    icon = raw.get("icon")
    if icon is None:
        icon = ""
    if not isinstance(icon, str):
        return None, "bad_icon"
    icon = icon.strip()
    if len(icon) > MAX_ICON_LEN or any(ord(ch) < 32 or ord(ch) == 127 for ch in icon):
        return None, "bad_icon"
    color = str(raw.get("color") or DEFAULT_COLOR).strip()
    if not _COLOR_RE.match(color):
        return None, "bad_color"
    types = raw.get("includeTypes")
    if types is None:
        types = []
    if not isinstance(types, list):
        return None, "bad_types"
    clean_types = []
    for t in types:
        if not isinstance(t, str) or t.strip().lower() not in ALLOWED_TYPES:
            return None, "bad_types"
        t = t.strip().lower()
        if t not in clean_types:
            clean_types.append(t)
    inc, err = _clean_peers(raw.get("includeChats"))
    if err:
        return None, err
    exc, err = _clean_peers(raw.get("excludeChats"))
    if err:
        return None, err
    unread_only, err = _clean_flag(raw.get("unreadOnly"))
    if err:
        return None, err
    include_archived, err = _clean_flag(raw.get("includeArchived"))
    if err:
        return None, err
    seen_ids.add(fid)
    seen_names.add(name.casefold())
    return {
        "id": fid,
        "name": name,
        "icon": icon,
        "color": color.upper(),
        "includeTypes": clean_types,
        "unreadOnly": unread_only,
        "includeArchived": include_archived,
        "includeChats": inc,
        "excludeChats": exc,
    }, None


def normalize_folders(raw_folders):
    """Validate an ordered folder list. Returns (folders, error)."""
    if not isinstance(raw_folders, list):
        return None, "bad_folders"
    if len(raw_folders) > MAX_FOLDERS:
        return None, "too_many_folders"
    seen_ids, seen_names = set(), set()
    out = []
    for raw in raw_folders:
        folder, err = _normalize_folder(raw, seen_ids, seen_names)
        if err:
            return None, err
        out.append(folder)
    return out, None


def _clean_deleted(raw):
    """Validate an explicit tombstone list. Returns (ids, error)."""
    if raw is None:
        return [], None
    if not isinstance(raw, list):
        return None, "bad_deleted"
    if len(raw) > MAX_DELETED_IDS * 4:
        return None, "too_many_deleted"
    seen = set()
    out = []
    for item in raw:
        fid = item.strip().lower() if isinstance(item, str) else ""
        if not _ID_RE.match(fid):
            return None, "bad_deleted_id"
        if fid not in seen:
            seen.add(fid)
            out.append(fid)
            if len(out) > MAX_DELETED_IDS:
                return None, "too_many_deleted"
    return out, None


def _clean_optional_text(value, max_len):
    """Printable single-line text that may be empty. Returns (text, ok)."""
    if value is None:
        return "", True
    if not isinstance(value, str):
        return "", False
    v = value.strip()
    if len(v) > max_len or any(ord(ch) < 32 or ord(ch) == 127 for ch in v):
        return "", False
    return v, True


def _clean_favorite(raw):
    """Return (favorite_dict, error)."""
    if not isinstance(raw, dict):
        return None, "bad_favorite"
    fid = _clean_text(raw.get("id"), MAX_FAVORITE_ID_LEN)
    if not fid:
        return None, "bad_favorite"
    peer = _valid_peer(raw.get("peer"))
    if not peer:
        return None, "bad_favorite"
    title, ok = _clean_optional_text(raw.get("title"), MAX_FAVORITE_TITLE_LEN)
    if not ok:
        return None, "bad_favorite"
    preview, ok = _clean_optional_text(raw.get("preview"), MAX_FAVORITE_PREVIEW_LEN)
    if not ok:
        return None, "bad_favorite"
    ts_raw = raw.get("ts")
    if ts_raw is None:
        ts = 0
    elif isinstance(ts_raw, bool) or not isinstance(ts_raw, int) or ts_raw < 0:
        return None, "bad_favorite"
    else:
        ts = ts_raw
    return {"id": fid, "peer": peer, "title": title, "preview": preview, "ts": ts}, None


def _clean_favorites(raw):
    """Validate favorites. ``raw is None`` returns (None, None) = keep stored."""
    if raw is None:
        return None, None
    if not isinstance(raw, list):
        return None, "bad_favorites"
    if len(raw) > MAX_FAVORITES * 4:
        return None, "too_many_favorites"
    seen = set()
    out = []
    for item in raw:
        fav, err = _clean_favorite(item)
        if err:
            return None, err
        if fav["id"] in seen:
            continue
        seen.add(fav["id"])
        out.append(fav)
        if len(out) > MAX_FAVORITES:
            return None, "too_many_favorites"
    return out, None


def _stored_tombstones(raw):
    """Read the stored {folderId: revDeleted} map, dropping garbage entries."""
    if not isinstance(raw, dict):
        return {}
    out = {}
    for key, value in raw.items():
        fid = key.strip().lower() if isinstance(key, str) else ""
        if not _ID_RE.match(fid):
            continue
        if isinstance(value, bool) or not isinstance(value, int) or value < 0:
            continue
        out[fid] = value
    return out


def _load():
    try:
        with open(FOLDERS_FILE, "r", encoding="utf-8") as f:
            data = json.load(f)
        return data if isinstance(data, dict) else {}
    except Exception:
        return {}


def _save_unlocked(data):
    os.makedirs(os.path.dirname(FOLDERS_FILE) or ".", exist_ok=True)
    tmp = FOLDERS_FILE + ".tmp-%d" % os.getpid()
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
    os.replace(tmp, FOLDERS_FILE)


def _empty_snapshot():
    return {"folders": [], "rev": 0, "deleted": [], "archive": [], "favorites": []}


def _account_state(data, owner):
    """Internal per-account view: folders, rev, tombstones dict, archive, favorites.

    Entries written before deleted/archive/favorites existed simply read as empty.
    """
    raw = data.get(owner)
    if not isinstance(raw, dict):
        return {"folders": [], "rev": 0, "tombstones": {}, "archive": [], "favorites": []}
    folders, err = normalize_folders(raw.get("folders") if isinstance(raw.get("folders"), list) else [])
    if err:
        folders = []
    try:
        rev = int(raw.get("rev") or 0)
    except Exception:
        rev = 0
    raw_archive = raw.get("archive")
    archive, err = _clean_peers(
        raw_archive if isinstance(raw_archive, list) else None, MAX_ARCHIVE, ARCHIVE_ERRORS)
    if err:
        archive = []
    raw_favorites = raw.get("favorites")
    favorites, err = _clean_favorites(raw_favorites if isinstance(raw_favorites, list) else None)
    if err or favorites is None:
        favorites = []
    return {
        "folders": folders,
        "rev": max(0, rev),
        "tombstones": _stored_tombstones(raw.get("deleted")),
        "archive": archive,
        "favorites": favorites,
    }


def _public_snapshot(state):
    tombstones = state["tombstones"]
    return {
        "folders": state["folders"],
        "rev": state["rev"],
        "deleted": sorted(tombstones, key=lambda fid: (tombstones[fid], fid)),
        "archive": state["archive"],
        "favorites": state["favorites"],
    }


def get_folders(owner_bare):
    """Return the account snapshot: folders, rev, deleted, archive, favorites."""
    owner = _valid_owner(owner_bare)
    if not owner:
        return _empty_snapshot()
    with _LOCK:
        return _public_snapshot(_account_state(_load(), owner))


def save_folders(owner_bare, raw_folders, base_rev=None, deleted=None, archive=None, favorites=None):
    """Replace the account's folder list and optionally archive/favorites.

    Returns ``(snapshot, error)``. ``error == "conflict"`` means the stored
    revision is newer than ``base_rev``; snapshot then holds server state.
    ``deleted``/``archive``/``favorites`` left as ``None`` keep the stored value.
    """
    owner = _valid_owner(owner_bare)
    if not owner:
        return None, "bad_owner"
    folders, err = normalize_folders(raw_folders)
    if err:
        return None, err
    deleted_ids, err = _clean_deleted(deleted)
    if err:
        return None, err
    archive_peers, err = (None, None) if archive is None else _clean_peers(
        archive, MAX_ARCHIVE, ARCHIVE_ERRORS)
    if err:
        return None, err
    favorite_items, err = _clean_favorites(favorites)
    if err:
        return None, err
    import fcntl
    os.makedirs(os.path.dirname(FOLDERS_FILE) or ".", exist_ok=True)
    with _LOCK:
        with open(FOLDERS_FILE + ".lock", "a+") as lock_f:
            fcntl.flock(lock_f, fcntl.LOCK_EX)
            data = _load()
            current = _account_state(data, owner)
            if base_rev is None:
                return None, "bad_rev"
            try:
                base = int(base_rev)
            except Exception:
                return None, "bad_rev"
            if base != current["rev"]:
                return _public_snapshot(current), "conflict"
            new_rev = current["rev"] + 1
            removed = set(deleted_ids)
            # A tombstoned id never survives in the same push; a folder the
            # client does send is an explicit re-creation and clears its tombstone.
            kept = [f for f in folders if f["id"] not in removed]
            tombstones = dict(current["tombstones"])
            for fid in deleted_ids:
                tombstones[fid] = new_rev
            for folder in kept:
                tombstones.pop(folder["id"], None)
            cutoff = new_rev - TOMBSTONE_TTL_REVS
            tombstones = {k: v for k, v in tombstones.items() if v >= cutoff}
            # Keep the account entry even with an empty folder list so the
            # revision counter never resets (otherwise the next push would be
            # rejected as stale and the client would drop its new folder).
            data[owner] = {
                "rev": new_rev,
                "folders": kept,
                "deleted": tombstones,
                "archive": current["archive"] if archive_peers is None else archive_peers,
                "favorites": current["favorites"] if favorite_items is None else favorite_items,
            }
            _save_unlocked(data)
            return _public_snapshot(_account_state(data, owner)), None
