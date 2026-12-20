"""Admin auth: single-admin password, sessions, multi-admin accounts,
roles, TOTP, login rate limit.
Вынесено из api.py дословно (P2), включая импорты внутри секции."""
import json
import os
import re
import urllib.parse
import threading
import time

# ---------------- Admin auth (single admin, no registration) ----------------
import secrets
import hashlib

ADMIN_USERNAME = os.environ.get("ADMIN_USERNAME", "admin").strip() or "admin"
ADMIN_ACCOUNTS_FILE = os.environ.get("ADMIN_ACCOUNTS_FILE", "/etc/hg-server-admin/admin-accounts.json").strip()
ADMIN_PASSWORD_FILE = os.environ.get("ADMIN_PASSWORD_FILE", "").strip()
ADMIN_PASSWORD = os.environ.get("ADMIN_PASSWORD", "")
SESSION_TTL = int(os.environ.get("ADMIN_SESSION_TTL", str(60 * 60 * 12)))
COOKIE_NAME = "hg_admin_session"
# Secure by default; opt out explicitly only for local debugging (ADMIN_COOKIE_SECURE=0).
_require_secure = os.environ.get("ADMIN_COOKIE_SECURE", "1").strip()
REQUIRE_SECURE_COOKIE = _require_secure != "0"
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
