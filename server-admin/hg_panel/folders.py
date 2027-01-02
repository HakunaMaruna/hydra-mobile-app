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


def _clean_peers(raw):
    if raw is None:
        return [], None
    if not isinstance(raw, list):
        return None, "bad_chats"
    if len(raw) > MAX_CHATS_PER_LIST * 4:
        # Reject oversized payloads before any per-item work (cheap DoS guard).
        return None, "too_many_chats"
    seen = set()
    out = []
    for item in raw:
        p = _valid_peer(item)
        if not p:
            return None, "bad_chat"
        if p not in seen:
            seen.add(p)
            out.append(p)
            if len(out) > MAX_CHATS_PER_LIST:
                return None, "too_many_chats"
    return out, None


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


def _account_snapshot(data, owner):
    raw = data.get(owner)
    if not isinstance(raw, dict):
        return {"folders": [], "rev": 0}
    folders, err = normalize_folders(raw.get("folders") if isinstance(raw.get("folders"), list) else [])
    if err:
        folders = []
    try:
        rev = int(raw.get("rev") or 0)
    except Exception:
        rev = 0
    return {"folders": folders, "rev": max(0, rev)}


def get_folders(owner_bare):
    """Return ``{"folders": [...], "rev": N}`` for one account."""
    owner = _valid_owner(owner_bare)
    if not owner:
        return {"folders": [], "rev": 0}
    with _LOCK:
        return _account_snapshot(_load(), owner)


def save_folders(owner_bare, raw_folders, base_rev=None):
    """Replace the account's ordered folder list.

    Returns ``(snapshot, error)``. ``error == "conflict"`` means the stored
    revision is newer than ``base_rev``; snapshot then holds server state.
    """
    owner = _valid_owner(owner_bare)
    if not owner:
        return None, "bad_owner"
    folders, err = normalize_folders(raw_folders)
    if err:
        return None, err
    import fcntl
    os.makedirs(os.path.dirname(FOLDERS_FILE) or ".", exist_ok=True)
    with _LOCK:
        with open(FOLDERS_FILE + ".lock", "a+") as lock_f:
            fcntl.flock(lock_f, fcntl.LOCK_EX)
            data = _load()
            current = _account_snapshot(data, owner)
            if base_rev is None:
                return None, "bad_rev"
            try:
                base = int(base_rev)
            except Exception:
                return None, "bad_rev"
            if base != current["rev"]:
                return current, "conflict"
            new_rev = current["rev"] + 1
            # Keep the account entry even with an empty folder list so the
            # revision counter never resets (otherwise the next push would be
            # rejected as stale and the client would drop its new folder).
            data[owner] = {"rev": new_rev, "folders": folders}
            _save_unlocked(data)
            return {"folders": folders, "rev": new_rev}, None
