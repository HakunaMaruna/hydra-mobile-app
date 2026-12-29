"""Per-account pinned message IDs synced across devices.

Personal pins only: each account owns its own map ``{peer: [message_id, ...]}``
(oldest pinned first, newest last) stored in a small JSON file next to the
other panel stores. Writes are atomic and serialised with a file lock so the
API service can run multiple requests concurrently without losing pins.
"""
import json
import os
import re
import threading

PINS_FILE = os.environ.get("PINS_FILE", "/var/lib/hg-server-admin/pinned_msgs.json")

MAX_PEERS_PER_ACCOUNT = 500
MAX_PINS_PER_PEER = 100
MAX_PEER_LEN = 200
MAX_ID_LEN = 128

_PEER_RE = re.compile(r"^[^\s@/<>\"'&]+@[^\s@/<>\"'&]+$")
_LOCK = threading.RLock()


def _valid_owner(owner):
    v = (owner or "").strip().lower()
    if not v or len(v) > MAX_PEER_LEN or not _PEER_RE.match(v):
        return ""
    return v


def _valid_peer(peer):
    v = (peer or "").strip().lower()
    if "/" in v:
        v = v.split("/", 1)[0]
    if not v or len(v) > MAX_PEER_LEN or not _PEER_RE.match(v):
        return ""
    return v


def _valid_id(msg_id):
    if not isinstance(msg_id, str):
        return ""
    if any(ord(ch) < 32 or ord(ch) == 127 for ch in msg_id):
        return ""
    v = msg_id.strip()
    if not v or len(v) > MAX_ID_LEN:
        return ""
    return v


def _normalize_ids(raw_ids):
    """Return (ids, error). Order is preserved, duplicates are dropped."""
    if not isinstance(raw_ids, list):
        return None, "bad_ids"
    out = []
    for raw in raw_ids:
        msg_id = _valid_id(raw)
        if not msg_id:
            return None, "bad_id"
        if msg_id not in out:
            out.append(msg_id)
    if len(out) > MAX_PINS_PER_PEER:
        return None, "too_many_pins"
    return out, None


def _load():
    try:
        with open(PINS_FILE, "r", encoding="utf-8") as f:
            data = json.load(f)
        return data if isinstance(data, dict) else {}
    except Exception:
        return {}


def _save_unlocked(data):
    os.makedirs(os.path.dirname(PINS_FILE) or ".", exist_ok=True)
    tmp = PINS_FILE + ".tmp-%d" % os.getpid()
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
    os.replace(tmp, PINS_FILE)


def _account_map(data, owner):
    raw = data.get(owner)
    if not isinstance(raw, dict):
        return {}
    out = {}
    for peer, ids in raw.items():
        p = _valid_peer(str(peer))
        if not p:
            continue
        clean, err = _normalize_ids(ids if isinstance(ids, list) else [])
        if err or not clean:
            continue
        out[p] = clean
    return out


def get_pins(owner_bare):
    """All pins for one account as ``{peer: [ids...]}``."""
    owner = _valid_owner(owner_bare)
    if not owner:
        return {}
    with _LOCK:
        return _account_map(_load(), owner)


def _mutate(owner_bare, peer, fn):
    """Apply ``fn(ids) -> (new_ids, error)`` for one peer, atomically."""
    owner = _valid_owner(owner_bare)
    if not owner:
        return None, "bad_owner"
    p = _valid_peer(peer)
    if not p:
        return None, "bad_peer"
    import fcntl
    os.makedirs(os.path.dirname(PINS_FILE) or ".", exist_ok=True)
    with _LOCK:
        with open(PINS_FILE + ".lock", "a+") as lock_f:
            fcntl.flock(lock_f, fcntl.LOCK_EX)
            data = _load()
            account = _account_map(data, owner)
            cur = list(account.get(p) or [])
            new_ids, err = fn(cur)
            if err:
                return None, err
            if new_ids:
                if p not in account and len(account) >= MAX_PEERS_PER_ACCOUNT:
                    return None, "too_many_peers"
                account[p] = new_ids
            else:
                account.pop(p, None)
            if account:
                data[owner] = account
            else:
                data.pop(owner, None)
            _save_unlocked(data)
            return list(new_ids), None


def set_pins(owner_bare, peer, raw_ids):
    """Replace the pin list for one chat. Empty list removes the chat entry."""
    clean, err = _normalize_ids(raw_ids)
    if err:
        return None, err
    return _mutate(owner_bare, peer, lambda _cur: (clean, None))


def apply_pin_op(owner_bare, peer, action, msg_id=None):
    """Apply a single pin/unpin/clear operation and return ``(ids, error)``."""
    act = (action or "").strip().lower()
    if act == "clear":
        return _mutate(owner_bare, peer, lambda _cur: ([], None))
    if act not in ("pin", "unpin"):
        return None, "bad_action"
    mid = _valid_id(msg_id)
    if not mid:
        return None, "bad_id"

    def op(cur):
        if act == "pin":
            if mid in cur:
                cur.remove(mid)
            cur.append(mid)
            if len(cur) > MAX_PINS_PER_PEER:
                cur = cur[-MAX_PINS_PER_PEER:]
            return cur, None
        return [x for x in cur if x != mid], None

    return _mutate(owner_bare, peer, op)
