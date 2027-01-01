"""Account security for Hydra app accounts: password change/reset, recovery
email verification and TOTP 2FA with backup codes.

Storage is a dedicated SQLite database (never ejabberd's tables): passwords
remain owned by ejabberd and are only checked/changed via ejabberdctl helpers
with the secret passed over stdin. TOTP secrets are encrypted at rest with a
root-only Fernet key; one-time codes and backup codes are stored as salted
PBKDF2 hashes. No passwords, codes or TOTP secrets are written to logs.
"""
import base64
import hashlib
import hmac
import json
import os
import re
import secrets
import smtplib
import sqlite3
import ssl
import struct
import subprocess
import threading
import time
from email.message import EmailMessage
from email.utils import formatdate, make_msgid

DB_PATH = os.environ.get("ACCOUNT_SECURITY_DB", "/var/lib/hg-server-admin/account-security/account_security.db")
KEY_FILE = os.environ.get("HG_SECURITY_KEY_FILE", "/etc/hg-server-admin/security.key")
# Mail domain (hydrachat.online) is separate from the XMPP domain (localhost).
MAIL_DOMAIN = (os.environ.get("MAIL_DOMAIN") or "hydrachat.online").strip().lower()
# Postfix recipient-access map: accounts that opted out of external mail get
# rejected at RCPT time, before any mailbox copy or gateway delivery happens.
RECEIVE_BLOCKED_MAP = os.environ.get(
    "MAIL_RECEIVE_BLOCKED_MAP", "/etc/postfix/email_receive_blocked")

TOTP_PERIOD = 30
TOTP_DIGITS = 6
TOTP_WINDOW = 1
EMAIL_CODE_TTL = 15 * 60
EMAIL_CODE_MAX_ATTEMPTS = 5
BACKUP_CODE_COUNT = 10
PASSWORD_MIN_LEN = 8
PASSWORD_MAX_LEN = 256
PBKDF2_ITERATIONS = 120000
BACKUP_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"

# Retention/cleanup bounds for append-only tables (pruned opportunistically).
RATE_LIMIT_MAX_AGE = 86400
AUDIT_RETENTION_DAYS = 180
_CLEANUP_INTERVAL = 200
_rate_writes = 0
_audit_writes = 0


class TotpUnavailable(Exception):
    """Raised when TOTP crypto is unavailable (e.g. cryptography not installed)."""

_EMAIL_RE = re.compile(
    r"^[a-z0-9.!#$%&'*+/=?^_`{|}~-]+@[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?"
    r"(?:\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)+$"
)
_LOCALPART_RE = re.compile(r"^[a-z0-9._-]{1,64}$")

_LOCK = threading.RLock()
_READY_DB = set()
_FERNET = {}
_FERNET_LOCK = threading.Lock()


# ---------------------------------------------------------------------------
# Storage / crypto helpers
# ---------------------------------------------------------------------------

def _db_path():
    return DB_PATH


def _connect():
    path = _db_path()
    parent = os.path.dirname(path)
    if parent and not os.path.isdir(parent):
        os.makedirs(parent, mode=0o700, exist_ok=True)
    conn = sqlite3.connect(path, timeout=15)
    conn.row_factory = sqlite3.Row
    conn.execute("PRAGMA foreign_keys=ON")
    conn.execute("PRAGMA busy_timeout=15000")
    return conn


def _ensure_db():
    path = _db_path()
    with _LOCK:
        if path in _READY_DB:
            return
        conn = _connect()
        try:
            conn.execute("PRAGMA journal_mode=WAL")
            conn.executescript(
                """
                CREATE TABLE IF NOT EXISTS users (
                    username TEXT PRIMARY KEY,
                    email TEXT,
                    email_verified INTEGER NOT NULL DEFAULT 0,
                    totp_enabled INTEGER NOT NULL DEFAULT 0,
                    totp_secret TEXT,
                    totp_pending_secret TEXT,
                    totp_last_counter INTEGER NOT NULL DEFAULT -1,
                    totp_enabled_at INTEGER NOT NULL DEFAULT 0,
                    receive_external_email INTEGER NOT NULL DEFAULT 1,
                    updated_at INTEGER NOT NULL DEFAULT 0
                );
                CREATE TABLE IF NOT EXISTS email_codes (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    username TEXT NOT NULL,
                    email TEXT NOT NULL,
                    purpose TEXT NOT NULL,
                    code_hash TEXT NOT NULL,
                    salt TEXT NOT NULL,
                    expires_at INTEGER NOT NULL,
                    attempts INTEGER NOT NULL DEFAULT 0,
                    used INTEGER NOT NULL DEFAULT 0,
                    created_at INTEGER NOT NULL
                );
                CREATE INDEX IF NOT EXISTS idx_email_codes_lookup
                    ON email_codes(username, purpose, used);
                CREATE TABLE IF NOT EXISTS backup_codes (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    username TEXT NOT NULL,
                    code_hash TEXT NOT NULL,
                    salt TEXT NOT NULL,
                    used_at INTEGER NOT NULL DEFAULT 0,
                    created_at INTEGER NOT NULL
                );
                CREATE INDEX IF NOT EXISTS idx_backup_codes_user
                    ON backup_codes(username, used_at);
                -- One active email app password per account. Only a salted
                -- SHA512-CRYPT hash (Dovecot format) is stored, never plaintext.
                CREATE TABLE IF NOT EXISTS app_passwords (
                    username TEXT PRIMARY KEY,
                    label TEXT NOT NULL DEFAULT '',
                    pw_hash TEXT NOT NULL,
                    created_at INTEGER NOT NULL,
                    last_used_at INTEGER NOT NULL DEFAULT 0
                );
                CREATE TABLE IF NOT EXISTS rate_limits (
                    bucket TEXT NOT NULL,
                    key TEXT NOT NULL,
                    ts REAL NOT NULL
                );
                CREATE INDEX IF NOT EXISTS idx_rate_limits_lookup
                    ON rate_limits(bucket, key, ts);
                CREATE TABLE IF NOT EXISTS audit_log (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    ts INTEGER NOT NULL,
                    username TEXT,
                    event TEXT NOT NULL,
                    ip TEXT,
                    detail TEXT
                );
                """
            )
            # Existing databases predate the external-mail privacy flag.
            cols = {row[1] for row in conn.execute("PRAGMA table_info(users)").fetchall()}
            if "receive_external_email" not in cols:
                conn.execute(
                    "ALTER TABLE users ADD COLUMN receive_external_email"
                    " INTEGER NOT NULL DEFAULT 1")
            conn.commit()
        finally:
            conn.close()
        _READY_DB.add(path)
    try:
        os.chmod(path, 0o600)
    except Exception:
        pass
    # Keep the Postfix edge map in sync after migrations/restarts.
    try:
        sync_receive_blocked_map()
    except Exception:
        pass


def _fernet():
    """Load (or create, 0600) the Fernet key used for TOTP secret encryption."""
    path = KEY_FILE
    with _FERNET_LOCK:
        hit = _FERNET.get(path)
        if hit is not None:
            return hit
        try:
            with open(path, "rb") as f:
                key = f.read().strip()
        except FileNotFoundError:
            key = base64.urlsafe_b64encode(secrets.token_bytes(32))
            parent = os.path.dirname(path)
            if parent and not os.path.isdir(parent):
                os.makedirs(parent, mode=0o700, exist_ok=True)
            try:
                fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
                with os.fdopen(fd, "wb") as f:
                    f.write(key)
            except FileExistsError:
                # Another worker created the key concurrently; use its key.
                with open(path, "rb") as f:
                    key = f.read().strip()
        try:
            from cryptography.fernet import Fernet
        except ImportError as error:
            raise TotpUnavailable("totp_unavailable") from error
        f = Fernet(key)
        _FERNET[path] = f
        return f


def _encrypt_secret(secret_b32):
    return _fernet().encrypt(secret_b32.encode("ascii")).decode("ascii")


def _decrypt_secret(token):
    if not token:
        return ""
    return _fernet().decrypt(token.encode("ascii")).decode("ascii")


def _hash_code(code, salt_b64=None):
    salt = base64.b64decode(salt_b64) if salt_b64 else secrets.token_bytes(16)
    dk = hashlib.pbkdf2_hmac("sha256", str(code).encode("utf-8"), salt, PBKDF2_ITERATIONS)
    return base64.b64encode(dk).decode("ascii"), base64.b64encode(salt).decode("ascii")


def _verify_code_hash(code, hash_b64, salt_b64):
    try:
        candidate, _ = _hash_code(code, salt_b64)
        return hmac.compare_digest(candidate, hash_b64)
    except Exception:
        return False


def _normalize_user(raw):
    """Accept 'alice', 'alice@domain' or a full address; return bare localpart."""
    s = str(raw or "").strip().lower()
    if not s:
        return ""
    s = s.split("/")[0].split("@")[0]
    if not _LOCALPART_RE.fullmatch(s) or s.startswith("-"):
        return ""
    return s


def _full_user(username):
    return username + "@" + MAIL_DOMAIN


def _valid_email(raw):
    email = str(raw or "").strip().lower()
    if not email or len(email) > 254 or " " in email:
        return ""
    if not _EMAIL_RE.fullmatch(email):
        return ""
    return email


def validate_new_password(password):
    """Return None if the password meets the policy, else an error key."""
    if not isinstance(password, str) or len(password) < PASSWORD_MIN_LEN or len(password) > PASSWORD_MAX_LEN:
        return "weak_password"
    # Control characters would be truncated/interpreted by ejabberdctl stdin.
    if any(ord(c) < 0x20 or ord(c) == 0x7F for c in password):
        return "weak_password"
    if not any(c.isalpha() for c in password):
        return "weak_password"
    if not any(c.isdigit() for c in password):
        return "weak_password"
    return None


# ---------------------------------------------------------------------------
# ejabberd and SMTP boundaries (patched in unit tests)
# ---------------------------------------------------------------------------

def verify_password(username, password):
    """Check an account password against ejabberd without leaking it in argv."""
    user = _normalize_user(username)
    if not user or not isinstance(password, str) or not password:
        return False
    try:
        from hg_panel.core import DOMAIN, ej_secret_result
        _out, _err, code = ej_secret_result(["check_password", user, DOMAIN], password, timeout=10)
        return code == 0
    except Exception:
        return False


def set_password(username, new_password):
    """Set the account password via ejabberdctl (secret passed over stdin)."""
    user = _normalize_user(username)
    if not user or not isinstance(new_password, str) or not new_password:
        return False
    try:
        from hg_panel.core import DOMAIN, ej_secret_result, invalidate_caches
        _out, _err, code = ej_secret_result(["change_password", user, DOMAIN], new_password, timeout=10)
        if code == 0:
            try:
                invalidate_caches()
            except Exception:
                pass
            # Sync mailbox password (best-effort).
            try:
                from hg_panel import mail_admin as _ma
                _ma.set_password(user + "@" + MAIL_DOMAIN, new_password)
            except Exception:
                pass
            return True
        return False
    except Exception:
        return False


def send_mail(to_email, subject, text):
    """Send a plain-text email via env-configured SMTP. Raises on failure."""
    host = (os.environ.get("SMTP_HOST") or "").strip()
    if not host:
        raise RuntimeError("smtp_not_configured")
    port = int((os.environ.get("SMTP_PORT") or "587").strip())
    user = os.environ.get("SMTP_USER") or ""
    password = os.environ.get("SMTP_PASSWORD") or ""
    sender = (os.environ.get("SMTP_FROM") or user or "no-reply@hydrachat.online").strip()
    timeout = int((os.environ.get("SMTP_TIMEOUT") or "10").strip())
    use_ssl = (os.environ.get("SMTP_SSL") or "0").strip() == "1"
    starttls = (os.environ.get("SMTP_STARTTLS") or "1").strip() != "0"

    msg = EmailMessage()
    msg["From"] = sender
    msg["To"] = to_email
    msg["Subject"] = subject
    # RFC 5322 headers improve deliverability and prevent smtp servers from
    # rejecting/stamping malformed messages.
    msg["Date"] = formatdate(localtime=True)
    msg["Message-ID"] = make_msgid(domain="hydrachat.online")
    msg.set_content(text)

    ctx = ssl.create_default_context()
    if use_ssl:
        with smtplib.SMTP_SSL(host, port, timeout=timeout, context=ctx) as smtp:
            if user:
                smtp.login(user, password)
            smtp.send_message(msg)
    else:
        with smtplib.SMTP(host, port, timeout=timeout) as smtp:
            smtp.ehlo()
            if starttls:
                smtp.starttls(context=ctx)
                smtp.ehlo()
            if user:
                smtp.login(user, password)
            smtp.send_message(msg)


# ---------------------------------------------------------------------------
# Rate limiting / audit
# ---------------------------------------------------------------------------

def _rate_hit(bucket, key, limit, window):
    """Consume one slot; return False when the limit for the window is reached."""
    global _rate_writes
    _ensure_db()
    now = time.time()
    key = str(key or "unknown")
    with _LOCK:
        conn = _connect()
        try:
            conn.execute("DELETE FROM rate_limits WHERE bucket=? AND key=? AND ts < ?",
                         (bucket, key, now - window))
            if _rate_writes % _CLEANUP_INTERVAL == 0:
                conn.execute("DELETE FROM rate_limits WHERE ts < ?", (now - RATE_LIMIT_MAX_AGE,))
            _rate_writes += 1
            n = conn.execute("SELECT COUNT(*) FROM rate_limits WHERE bucket=? AND key=?",
                             (bucket, key)).fetchone()[0]
            if n >= limit:
                conn.commit()
                return False
            conn.execute("INSERT INTO rate_limits(bucket, key, ts) VALUES (?,?,?)",
                         (bucket, key, now))
            conn.commit()
            return True
        finally:
            conn.close()


def _audit(username, event, ip="", detail=""):
    global _audit_writes
    _ensure_db()
    now = int(time.time())
    with _LOCK:
        conn = _connect()
        try:
            conn.execute(
                "INSERT INTO audit_log(ts, username, event, ip, detail) VALUES (?,?,?,?,?)",
                (now, username or "", event, str(ip or "")[:64], str(detail or "")[:200]),
            )
            if _audit_writes % _CLEANUP_INTERVAL == 0:
                conn.execute("DELETE FROM audit_log WHERE ts < ?",
                             (now - AUDIT_RETENTION_DAYS * 86400,))
            _audit_writes += 1
            conn.commit()
        finally:
            conn.close()
    # Structured log line without any secret/code/password material.
    try:
        print(json.dumps({"time": int(time.time() * 1000), "security_event": event,
                          "user": username or "", "ip": str(ip or ""),
                          "detail": str(detail or "")[:120]}, ensure_ascii=False), flush=True)
    except Exception:
        pass


def _get_user(conn, username):
    row = conn.execute("SELECT * FROM users WHERE username=?", (username,)).fetchone()
    return dict(row) if row else None


def _upsert_user_field(username, **fields):
    _ensure_db()
    with _LOCK:
        conn = _connect()
        try:
            if not _get_user(conn, username):
                conn.execute("INSERT INTO users(username, updated_at) VALUES (?,?)",
                             (username, int(time.time())))
            fields["updated_at"] = int(time.time())
            cols = ", ".join(k + "=?" for k in fields)
            conn.execute("UPDATE users SET " + cols + " WHERE username=?",
                         list(fields.values()) + [username])
            conn.commit()
        finally:
            conn.close()


# ---------------------------------------------------------------------------
# TOTP (RFC 6238, SHA1, 30s, 6 digits)
# ---------------------------------------------------------------------------

def _b32decode(secret_b32):
    s = str(secret_b32 or "").replace(" ", "").upper()
    s += "=" * (-len(s) % 8)
    return base64.b32decode(s)


def totp_code(secret_b32, counter=None):
    if counter is None:
        counter = int(time.time()) // TOTP_PERIOD
    key = _b32decode(secret_b32)
    digest = hmac.new(key, struct.pack(">Q", int(counter)), hashlib.sha1).digest()
    offset = digest[-1] & 0x0F
    value = struct.unpack(">I", digest[offset:offset + 4])[0] & 0x7FFFFFFF
    return "%0*d" % (TOTP_DIGITS, value % (10 ** TOTP_DIGITS))


def verify_totp(secret_b32, code, last_counter=-1, now=None):
    """Return the matched counter (> last_counter) or -1. The counter check
    prevents replay of a code that was already used for login/enabling."""
    code = str(code or "").replace(" ", "").strip()
    if len(code) != TOTP_DIGITS or not code.isdigit():
        return -1
    now_counter = int((time.time() if now is None else now)) // TOTP_PERIOD
    for counter in range(now_counter - TOTP_WINDOW, now_counter + TOTP_WINDOW + 1):
        if counter <= int(last_counter):
            continue
        try:
            if hmac.compare_digest(totp_code(secret_b32, counter), code):
                return counter
        except Exception:
            return -1
    return -1


def _otpauth_url(username, secret_b32):
    from urllib.parse import quote
    label = quote("Hydra:" + username, safe=":")
    return ("otpauth://totp/%s?secret=%s&issuer=Hydra&algorithm=SHA1&digits=%d&period=%d"
            % (label, secret_b32, TOTP_DIGITS, TOTP_PERIOD))


# ---------------------------------------------------------------------------
# Status / email verification / password change / reset
# ---------------------------------------------------------------------------

def get_status(username):
    user = _normalize_user(username)
    if not user:
        return None
    _ensure_db()
    with _LOCK:
        conn = _connect()
        try:
            row = _get_user(conn, user) or {}
            left = conn.execute(
                "SELECT COUNT(*) FROM backup_codes WHERE username=? AND used_at=0", (user,)
            ).fetchone()[0]
            app_row = conn.execute(
                "SELECT label, created_at, last_used_at FROM app_passwords WHERE username=?",
                (user,),
            ).fetchone()
            return {
                "username": user,
                "email": row.get("email") or "",
                "emailVerified": bool(row.get("email_verified")),
                "totpEnabled": bool(row.get("totp_enabled")),
                "emailReceiveEnabled": bool(row.get("receive_external_email", 1)),
                "backupCodesLeft": int(left),
                "appPasswordEnabled": bool(app_row),
                "appPassword": {
                    "label": app_row["label"] if app_row else "",
                    "createdAt": int(app_row["created_at"]) if app_row else 0,
                    "lastUsedAt": int(app_row["last_used_at"]) if app_row else 0,
                },
            }
        finally:
            conn.close()


# ---------------------------------------------------------------------------
# External email privacy (receive or reject at SMTP edge)
# ---------------------------------------------------------------------------

def email_receive_enabled(username):
    """True when external mail may reach the user's HyID chat (default allow)."""
    user = _normalize_user(username)
    if not user:
        return True
    _ensure_db()
    with _LOCK:
        conn = _connect()
        try:
            row = _get_user(conn, user)
            if not row:
                return True
            return bool(row.get("receive_external_email", 1))
        finally:
            conn.close()


def get_email_receive(username):
    user = _normalize_user(username)
    if not user:
        return None
    return {"enabled": email_receive_enabled(user)}


def sync_receive_blocked_map():
    """Regenerate Postfix recipient access map from disabled accounts.

    Returns True when the map is current (or Postfix is absent in tests).
    Any failure leaves the previous map in place and reports False so callers
    can roll back the setting instead of silently accepting mail.
    """
    map_path = RECEIVE_BLOCKED_MAP
    parent = os.path.dirname(map_path) or "."
    if not os.path.isdir(parent):
        return True
    _ensure_db()
    with _LOCK:
        conn = _connect()
        try:
            rows = conn.execute(
                "SELECT username FROM users WHERE receive_external_email=0"
            ).fetchall()
        finally:
            conn.close()
    lines = []
    for row in rows:
        user = _normalize_user(row["username"])
        if user:
            lines.append(
                "%s@%s REJECT External email is disabled for this Hydra account"
                % (user, MAIL_DOMAIN))
    tmp = map_path + ".tmp"
    try:
        with open(tmp, "w", encoding="utf-8") as f:
            if lines:
                f.write("\n".join(lines) + "\n")
        os.chmod(tmp, 0o644)
        os.replace(tmp, map_path)
        res = subprocess.run(
            ["postmap", map_path], stdout=subprocess.PIPE, stderr=subprocess.PIPE,
            timeout=15)
        if res.returncode != 0:
            print("receive-blocked postmap failed:", res.stderr.decode("utf-8", "replace")[:200],
                  flush=True)
            return False
        return True
    except Exception as e:
        print("receive-blocked map sync failed:", repr(e), flush=True)
        try:
            os.unlink(tmp)
        except OSError:
            pass
        return False


def set_email_receive(username, enabled, ip=""):
    user = _normalize_user(username)
    if not user:
        return None, "unauthorized"
    value = 1 if enabled else 0
    prev = 1 if email_receive_enabled(user) else 0
    _upsert_user_field(user, receive_external_email=value)
    if not sync_receive_blocked_map():
        # Keep DB and Postfix map consistent: revert if the edge rejects fail.
        _upsert_user_field(user, receive_external_email=prev)
        sync_receive_blocked_map()
        return None, "server_error"
    _audit(user, "user.email_receive_changed", ip,
           "enabled" if value else "disabled")
    return {"enabled": bool(value)}, None


# ---------------------------------------------------------------------------
# Email app passwords (for mail clients / future OAuth-only accounts)
# ---------------------------------------------------------------------------

APP_PASSWORD_LABEL_MAX = 64


def create_app_password(username, label="", ip=""):
    """Generate a one-time-shown email app password and store only its hash.

    Dovecot reads the hash from a dedicated passwd-file; the account_security
    DB keeps the same salted hash + metadata. Plaintext is returned once and
    never persisted or logged.
    """
    user = _normalize_user(username)
    if not user:
        return None, "unauthorized"
    if not _rate_hit("app_pw_user", user, 10, 3600):
        return None, "rate_limited"
    ip = str(ip or "")
    clean_label = " ".join(str(label or "").split())[:APP_PASSWORD_LABEL_MAX] or "Email client"
    from hg_panel import mail_admin as _ma
    if user not in _ma._read_users():
        return None, "mailbox_not_found"
    password = secrets.token_urlsafe(24)
    try:
        pw_hash = _ma._password_hash(password)
        ok, err = _ma.set_app_password(user, pw_hash)
        if not ok:
            return None, err or "server_error"
    except Exception:
        return None, "server_error"
    now = int(time.time())
    try:
        _ensure_db()
        with _LOCK:
            conn = _connect()
            try:
                conn.execute(
                    "INSERT INTO app_passwords(username, label, pw_hash, created_at, last_used_at)"
                    " VALUES (?,?,?,?,0) ON CONFLICT(username) DO UPDATE SET"
                    " label=excluded.label, pw_hash=excluded.pw_hash,"
                    " created_at=excluded.created_at, last_used_at=0",
                    (user, clean_label, pw_hash, now),
                )
                conn.commit()
            finally:
                conn.close()
    except Exception:
        try:
            _ma.delete_app_password(user)
        except Exception:
            pass
        return None, "server_error"
    _audit(user, "email_app_password_created", ip, clean_label)
    return {
        "ok": True,
        "email": _full_user(user),
        "appPassword": password,
        "label": clean_label,
        "createdAt": now,
        "warning": "Сохраните пароль сейчас: он показывается только один раз.",
    }, None


def app_password_status(username):
    user = _normalize_user(username)
    if not user:
        return None
    _ensure_db()
    with _LOCK:
        conn = _connect()
        try:
            row = conn.execute(
                "SELECT label, created_at, last_used_at FROM app_passwords WHERE username=?",
                (user,),
            ).fetchone()
            if not row:
                return {"enabled": False, "label": "", "createdAt": 0, "lastUsedAt": 0}
            return {
                "enabled": True,
                "label": row["label"] or "",
                "createdAt": int(row["created_at"] or 0),
                "lastUsedAt": int(row["last_used_at"] or 0),
            }
        finally:
            conn.close()


def revoke_app_password(username, ip=""):
    user = _normalize_user(username)
    if not user:
        return None, "unauthorized"
    try:
        from hg_panel import mail_admin as _ma
        _ma.delete_app_password(user)
    except Exception:
        return None, "server_error"
    _ensure_db()
    with _LOCK:
        conn = _connect()
        try:
            conn.execute("DELETE FROM app_passwords WHERE username=?", (user,))
            conn.commit()
        finally:
            conn.close()
    _audit(user, "email_app_password_revoked", ip)
    return {"ok": True}, None


def delete_app_password_record(username):
    """Delete only the stored hash row (called by mail_admin on mailbox delete)."""
    user = _normalize_user(username)
    if not user:
        return
    _ensure_db()
    with _LOCK:
        conn = _connect()
        try:
            conn.execute("DELETE FROM app_passwords WHERE username=?", (user,))
            conn.commit()
        finally:
            conn.close()


def verify_app_password(username, password):
    """Check an email app password against the stored SHA512-CRYPT hash."""
    user = _normalize_user(username)
    if not user or not isinstance(password, str) or not password:
        return False
    _ensure_db()
    with _LOCK:
        conn = _connect()
        try:
            row = conn.execute(
                "SELECT pw_hash FROM app_passwords WHERE username=?", (user,)
            ).fetchone()
            if not row:
                return False
            stored = str(row["pw_hash"] or "")
        finally:
            conn.close()
    if stored.startswith("{SHA512-CRYPT}"):
        stored = stored[len("{SHA512-CRYPT}"):]
    try:
        import crypt
        candidate = crypt.crypt(password, stored)
        ok = bool(candidate) and hmac.compare_digest(candidate, stored)
    except Exception:
        ok = False
    if ok:
        now = int(time.time())
        with _LOCK:
            conn = _connect()
            try:
                conn.execute(
                    "UPDATE app_passwords SET last_used_at=? WHERE username=?", (now, user)
                )
                conn.commit()
            finally:
                conn.close()
    return ok


def request_email_code(username, email, ip=""):
    """Save an unverified recovery email and send a 6-digit code to it."""
    user = _normalize_user(username)
    addr = _valid_email(email)
    if not user:
        return None, "unauthorized"
    if not addr:
        return None, "bad_email"
    # A recovery address on our own mail domain creates a reset loop and lets
    # a compromised mailbox take over the Hydra account; demand an external one.
    if addr.endswith("@" + MAIL_DOMAIN):
        return None, "reserved_email"
    if not _rate_hit("email_send_user", user, 5, 3600):
        return None, "rate_limited"
    if not _rate_hit("email_send_ip", ip, 15, 3600):
        return None, "rate_limited"

    code = "%06d" % secrets.randbelow(1000000)
    code_hash, salt = _hash_code(code)
    now = int(time.time())
    text = ("Здравствуйте!\n\n"
            "Код для подтверждения почты в Hydra: %s\n"
            "Код действует 15 минут. Если вы не запрашивали его, просто проигнорируйте письмо.\n" % code)
    # Do not touch users.email/email_verified here: an already verified address
    # stays active until the new one is confirmed by verify_email_code.
    try:
        send_mail(addr, "Код подтверждения почты Hydra", text)
    except Exception:
        _audit(user, "email_code_send_failed", ip, "smtp_error")
        return None, "email_unavailable"
    with _LOCK:
        conn = _connect()
        try:
            conn.execute("UPDATE email_codes SET used=1 WHERE username=? AND purpose='verify_email' AND used=0",
                         (user,))
            conn.execute(
                "INSERT INTO email_codes(username, email, purpose, code_hash, salt, expires_at, created_at)"
                " VALUES (?,?,?,?,?,?,?)",
                (user, addr, "verify_email", code_hash, salt, now + EMAIL_CODE_TTL, now),
            )
            conn.commit()
        finally:
            conn.close()
    _audit(user, "email_code_sent", ip)
    return {"ok": True, "email": addr}, None


def _consume_email_code(username, purpose, code, ip=""):
    """Validate and consume a one-time email code.

    Returns (email, error_key); on success error_key is None and email is the
    address the code was sent to.
    """
    user = _normalize_user(username)
    code = str(code or "").strip().replace(" ", "")
    if not user or not code:
        return "", "invalid_code"
    if not _rate_hit("code_verify_user", user + ":" + purpose, 10, 900):
        return "", "rate_limited"
    now = int(time.time())
    with _LOCK:
        conn = _connect()
        try:
            row = conn.execute(
                "SELECT * FROM email_codes WHERE username=? AND purpose=? AND used=0"
                " ORDER BY id DESC LIMIT 1", (user, purpose)
            ).fetchone()
            if not row:
                return "", "invalid_code"
            if row["expires_at"] < now or row["attempts"] >= EMAIL_CODE_MAX_ATTEMPTS:
                conn.execute("UPDATE email_codes SET used=1 WHERE id=?", (row["id"],))
                conn.commit()
                return "", "invalid_code"
            if not _verify_code_hash(code, row["code_hash"], row["salt"]):
                attempts = row["attempts"] + 1
                conn.execute("UPDATE email_codes SET attempts=?, used=? WHERE id=?",
                             (attempts, 1 if attempts >= EMAIL_CODE_MAX_ATTEMPTS else 0, row["id"]))
                conn.commit()
                return "", "invalid_code"
            conn.execute("UPDATE email_codes SET used=1 WHERE id=?", (row["id"],))
            conn.commit()
            return row["email"] or "", None
        finally:
            conn.close()


def verify_email_code(username, code, ip=""):
    user = _normalize_user(username)
    if not user:
        return None, "unauthorized"
    if not _rate_hit("email_verify_ip", ip, 30, 3600):
        return None, "rate_limited"
    email, err = _consume_email_code(user, "verify_email", code, ip)
    if err:
        return None, err
    if not email:
        # Defensive invariant: never mark an empty address as verified.
        return None, "invalid_code"
    _upsert_user_field(user, email=email, email_verified=1)
    _audit(user, "email_verified", ip)
    return {"ok": True}, None


def kick_user_sessions(user):
    """Disconnect all XMPP sessions of an account via core.kick_user.

    Kept as a module-level function so tests can patch it.
    """
    try:
        from hg_panel.core import DOMAIN, kick_user
        _kicked, ok = kick_user(user, DOMAIN)
        return bool(ok)
    except Exception:
        return False


def change_password(username, current_password, new_password, ip="", logout_other=False):
    user = _normalize_user(username)
    if not user:
        return None, "unauthorized"
    if not _rate_hit("pw_change_ip", ip, 20, 3600):
        return None, "rate_limited"
    if not _rate_hit("pw_change_user", user, 10, 900):
        return None, "rate_limited"
    if validate_new_password(new_password):
        return None, "weak_password"
    if not isinstance(current_password, str) or not current_password:
        return None, "invalid_current_password"
    if not verify_password(user, current_password):
        _audit(user, "password_change_failed", ip, "invalid_current_password")
        return None, "invalid_current_password"
    if current_password == new_password:
        return None, "same_password"
    if not set_password(user, new_password):
        return None, "server_error"
    _audit(user, "password_changed", ip, "logout_other=1" if logout_other else "logout_other=0")
    if logout_other:
        # Session termination is best-effort: the password is already changed,
        # so a failed kick must not turn the request into an error.
        try:
            kicked = kick_user_sessions(user)
        except Exception:
            kicked = False
        if not kicked:
            _audit(user, "kick_failed", ip)
    return {"ok": True}, None


def _resolve_account_for_recovery(identifier):
    """Resolve a login or recovery email to (username, verified_email) or None.
    Used by forgot/reset; callers must return identical responses for unknown
    accounts and wrong codes so account existence is not disclosed."""
    from hg_panel.core import DOMAIN
    ident = str(identifier or "").strip().lower()
    if not ident or len(ident) > 254:
        return None
    _ensure_db()
    with _LOCK:
        conn = _connect()
        try:
            if "@" in ident and ident.rsplit("@", 1)[1] != MAIL_DOMAIN:
                row = conn.execute(
                    "SELECT username, email FROM users WHERE email=? AND email_verified=1 LIMIT 1",
                    (ident,),
                ).fetchone()
            else:
                # Either a bare localpart or the account's own hydrachat.online
                # address; both resolve to the account's verified recovery email.
                user = _normalize_user(ident)
                if not user:
                    return None
                row = conn.execute(
                    "SELECT username, email FROM users WHERE username=? AND email_verified=1 AND email IS NOT NULL AND email!=''",
                    (user,),
                ).fetchone()
            if not row:
                return None
            email = str(row["email"] or "").strip().lower()
            # Legacy rows may have a hydrachat.online recovery address; refuse
            # it to avoid password-reset mail loops.
            if not email or email.endswith("@" + MAIL_DOMAIN):
                return None
            return row["username"], email
        finally:
            conn.close()


def send_mail_async(to_email, subject, text, username="", ip=""):
    """Send a mail on a daemon thread so HTTP responses are not blocked by SMTP.

    Patchable in tests; success/failure is audited from the worker.
    """
    def _worker():
        try:
            send_mail(to_email, subject, text)
        except Exception:
            _audit(username, "password_reset_mail_failed", ip, "smtp_error")
        else:
            _audit(username, "password_reset_requested", ip)

    thread = threading.Thread(target=_worker, name="account-security-mail", daemon=True)
    thread.start()
    return thread


def forgot_password(identifier, ip=""):
    """Request a reset code. Always reports success to avoid enumeration."""
    if not _rate_hit("pw_forgot_ip", ip, 5, 3600):
        return {"ok": True}, "rate_limited"
    resolved = _resolve_account_for_recovery(identifier)
    # Compute the code hash even for unknown identifiers so response timing
    # does not reveal whether the account exists.
    code = "%06d" % secrets.randbelow(1000000)
    code_hash, salt = _hash_code(code)
    if not resolved:
        return {"ok": True}, None
    user, email = resolved
    if not _rate_hit("pw_forgot_user", user, 3, 3600):
        return {"ok": True}, None
    now = int(time.time())
    with _LOCK:
        conn = _connect()
        try:
            conn.execute("UPDATE email_codes SET used=1 WHERE username=? AND purpose='reset_password' AND used=0",
                         (user,))
            conn.execute(
                "INSERT INTO email_codes(username, email, purpose, code_hash, salt, expires_at, created_at)"
                " VALUES (?,?,?,?,?,?,?)",
                (user, email, "reset_password", code_hash, salt, now + EMAIL_CODE_TTL, now),
            )
            conn.commit()
        finally:
            conn.close()
    text = ("Здравствуйте!\n\n"
            "Код для сброса пароля в Hydra: %s\n"
            "Код действует 15 минут и может быть использован только один раз.\n"
            "Если вы не запрашивали сброс пароля, проигнорируйте письмо — пароль останется прежним.\n" % code)
    send_mail_async(email, "Код сброса пароля Hydra", text, user, ip)
    return {"ok": True}, None


def reset_password(identifier, code, new_password, ip=""):
    if not _rate_hit("pw_reset_ip", ip, 15, 3600):
        return None, "rate_limited"
    if validate_new_password(new_password):
        return None, "weak_password"
    resolved = _resolve_account_for_recovery(identifier)
    if not resolved:
        # Burn one verification slot so timing/rate behavior matches real accounts.
        _rate_hit("code_verify_user", "unknown:reset_password", 10, 900)
        return None, "invalid_code"
    user, _email = resolved
    _email, err = _consume_email_code(user, "reset_password", code, ip)
    if err:
        if err == "rate_limited":
            return None, "rate_limited"
        _audit(user, "password_reset_failed", ip, "invalid_code")
        return None, "invalid_code"
    if not set_password(user, new_password):
        return None, "server_error"
    _audit(user, "password_reset_completed", ip)
    # Best-effort session termination after a password reset.
    try:
        kicked = kick_user_sessions(user)
    except Exception:
        kicked = False
    if not kicked:
        _audit(user, "kick_failed", ip)
    return {"ok": True}, None


# ---------------------------------------------------------------------------
# TOTP setup / enable / disable, backup codes, login verification
# ---------------------------------------------------------------------------

def totp_setup(username, ip=""):
    user = _normalize_user(username)
    if not user:
        return None, "unauthorized"
    if not _rate_hit("totp_setup_user", user, 10, 3600):
        return None, "rate_limited"
    _ensure_db()
    with _LOCK:
        conn = _connect()
        try:
            row = _get_user(conn, user)
            if row and row.get("totp_enabled"):
                return None, "already_enabled"
        finally:
            conn.close()
    secret_b32 = base64.b32encode(secrets.token_bytes(20)).decode("ascii").rstrip("=")
    try:
        pending_encrypted = _encrypt_secret(secret_b32)
    except TotpUnavailable:
        return None, "totp_unavailable"
    _upsert_user_field(user, totp_pending_secret=pending_encrypted)
    _audit(user, "totp_setup_started", ip)
    return {"secret": secret_b32, "otpauthUrl": _otpauth_url(user, secret_b32)}, None


def _generate_backup_codes():
    codes = []
    for _ in range(BACKUP_CODE_COUNT):
        raw = "".join(secrets.choice(BACKUP_ALPHABET) for _ in range(8))
        codes.append(raw[:4] + "-" + raw[4:])
    return codes


def totp_enable(username, code, ip=""):
    user = _normalize_user(username)
    if not user:
        return None, "unauthorized"
    if not _rate_hit("totp_enable_user", user, 15, 900):
        return None, "rate_limited"
    _ensure_db()
    with _LOCK:
        conn = _connect()
        try:
            row = _get_user(conn, user)
            if not row:
                return None, "not_setup"
            if row.get("totp_enabled"):
                return None, "already_enabled"
            pending = row.get("totp_pending_secret") or ""
            if not pending:
                return None, "not_setup"
            try:
                secret_b32 = _decrypt_secret(pending)
            except TotpUnavailable:
                return None, "totp_unavailable"
            except Exception:
                return None, "invalid_code"
        finally:
            conn.close()
    counter = verify_totp(secret_b32, code, last_counter=-1)
    if counter < 0:
        _audit(user, "totp_enable_failed", ip, "invalid_code")
        return None, "invalid_code"
    plain_codes = _generate_backup_codes()
    now = int(time.time())
    try:
        encrypted = _encrypt_secret(secret_b32)
    except TotpUnavailable:
        return None, "totp_unavailable"
    with _LOCK:
        conn = _connect()
        try:
            conn.execute(
                "UPDATE users SET totp_enabled=1, totp_secret=?, totp_pending_secret='',"
                " totp_last_counter=?, totp_enabled_at=?, updated_at=? WHERE username=?",
                (encrypted, counter, now, now, user),
            )
            conn.execute("DELETE FROM backup_codes WHERE username=?", (user,))
            for c in plain_codes:
                h, salt = _hash_code(c.replace("-", ""))
                conn.execute(
                    "INSERT INTO backup_codes(username, code_hash, salt, created_at) VALUES (?,?,?,?)",
                    (user, h, salt, now),
                )
            conn.commit()
        finally:
            conn.close()
    _audit(user, "totp_enabled", ip)
    return {"ok": True, "backupCodes": plain_codes}, None


def regenerate_backup_codes(username, password, ip=""):
    """Replace all backup codes with a fresh set; requires password + 2FA on."""
    user = _normalize_user(username)
    if not user:
        return None, "unauthorized"
    if not _rate_hit("backup_regen_user", user, 10, 900):
        return None, "rate_limited"
    if ip and not _rate_hit("backup_regen_ip", ip, 20, 3600):
        return None, "rate_limited"
    _ensure_db()
    with _LOCK:
        conn = _connect()
        try:
            row = _get_user(conn, user)
            if not row or not row.get("totp_enabled"):
                return None, "not_enabled"
        finally:
            conn.close()
    if not isinstance(password, str) or not password or not verify_password(user, password):
        _audit(user, "backup_codes_regenerate_failed", ip, "bad_confirmation")
        return None, "invalid_confirmation"
    plain_codes = _generate_backup_codes()
    now = int(time.time())
    with _LOCK:
        conn = _connect()
        try:
            conn.execute("DELETE FROM backup_codes WHERE username=?", (user,))
            for c in plain_codes:
                h, salt = _hash_code(c.replace("-", ""))
                conn.execute(
                    "INSERT INTO backup_codes(username, code_hash, salt, created_at) VALUES (?,?,?,?)",
                    (user, h, salt, now),
                )
            conn.commit()
        finally:
            conn.close()
    _audit(user, "backup_codes_regenerated", ip)
    return {"ok": True, "backupCodes": plain_codes}, None


def _use_backup_code(conn, user, code):
    normalized = str(code or "").strip().upper().replace("-", "").replace(" ", "")
    if len(normalized) != 8:
        return False
    rows = conn.execute(
        "SELECT id, code_hash, salt FROM backup_codes WHERE username=? AND used_at=0", (user,)
    ).fetchall()
    for row in rows:
        if _verify_code_hash(normalized, row["code_hash"], row["salt"]):
            conn.execute("UPDATE backup_codes SET used_at=? WHERE id=?",
                         (int(time.time()), row["id"]))
            conn.commit()
            return True
    return False


def _check_second_factor(conn, user, row, code, ip):
    """Verify TOTP (with replay protection) or a single-use backup code."""
    code = re.sub(r"[\s-]", "", str(code or "").strip())
    if not code:
        return False
    if len(code) == 6 and code.isdigit():
        try:
            secret_b32 = _decrypt_secret(row.get("totp_secret"))
        except TotpUnavailable:
            raise
        except Exception:
            return False
        counter = verify_totp(secret_b32, code, last_counter=row.get("totp_last_counter", -1))
        if counter >= 0:
            conn.execute("UPDATE users SET totp_last_counter=?, updated_at=? WHERE username=?",
                         (counter, int(time.time()), user))
            conn.commit()
            return True
        return False
    if _use_backup_code(conn, user, code):
        _audit(user, "backup_code_used", ip)
        return True
    return False


def totp_disable(username, password, code, ip=""):
    user = _normalize_user(username)
    if not user:
        return None, "unauthorized"
    if not _rate_hit("totp_disable_user", user, 10, 900):
        return None, "rate_limited"
    _ensure_db()
    with _LOCK:
        conn = _connect()
        try:
            row = _get_user(conn, user)
            if not row or not row.get("totp_enabled"):
                return None, "not_enabled"
        finally:
            conn.close()
    ok = False
    if isinstance(password, str) and password and verify_password(user, password):
        ok = True
    elif code:
        with _LOCK:
            conn = _connect()
            try:
                row = _get_user(conn, user)
                try:
                    ok = _check_second_factor(conn, user, row, code, ip)
                except TotpUnavailable:
                    return None, "totp_unavailable"
            finally:
                conn.close()
    if not ok:
        _audit(user, "totp_disable_failed", ip, "bad_confirmation")
        return None, "invalid_confirmation"
    with _LOCK:
        conn = _connect()
        try:
            conn.execute(
                "UPDATE users SET totp_enabled=0, totp_secret='', totp_pending_secret='',"
                " totp_last_counter=-1, updated_at=? WHERE username=?",
                (int(time.time()), user),
            )
            conn.execute("DELETE FROM backup_codes WHERE username=?", (user,))
            conn.commit()
        finally:
            conn.close()
    _audit(user, "totp_disabled", ip)
    return {"ok": True}, None


def check_login_password(username, password, ip=""):
    """Step 1 of app login: verify the password and tell the client whether a
    second factor is required. Generic errors prevent account enumeration."""
    user = _normalize_user(username)
    if not user or not isinstance(password, str) or not password:
        return None, "invalid_credentials"
    if not _rate_hit("login_check_ip", ip, 60, 300):
        return None, "rate_limited"
    if not _rate_hit("login_check_user", user, 20, 300):
        return None, "rate_limited"
    if not verify_password(user, password):
        _audit(user, "login_check_failed", ip, "invalid_credentials")
        return None, "invalid_credentials"
    _ensure_db()
    with _LOCK:
        conn = _connect()
        try:
            row = _get_user(conn, user) or {}
            return {"ok": True, "totpRequired": bool(row.get("totp_enabled"))}, None
        finally:
            conn.close()


def verify_login_totp(username, password, code, ip=""):
    """Step 2 of app login: password + TOTP or backup code."""
    user = _normalize_user(username)
    if not user or not isinstance(password, str) or not password:
        return None, "invalid_credentials"
    if not _rate_hit("login_verify_ip", ip, 60, 300):
        return None, "rate_limited"
    # Tighter per-user cap: slows TOTP/backup-code guessing (8 per 15 min).
    if not _rate_hit("login_verify_user", user, 8, 900):
        return None, "rate_limited"
    if not verify_password(user, password):
        _audit(user, "login_verify_failed", ip, "invalid_credentials")
        return None, "invalid_credentials"
    _ensure_db()
    with _LOCK:
        conn = _connect()
        try:
            row = _get_user(conn, user)
            if not row or not row.get("totp_enabled"):
                # No 2FA configured: password check alone is enough.
                return {"ok": True}, None
            try:
                ok = _check_second_factor(conn, user, row, code, ip)
            except TotpUnavailable:
                return None, "totp_unavailable"
            if not ok:
                _audit(user, "login_2fa_failed", ip, "invalid_code")
                return None, "invalid_code"
        finally:
            conn.close()
    _audit(user, "login_2fa_ok", ip)
    return {"ok": True}, None
