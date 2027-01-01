"""Administration of the Hydra mail server (Postfix + Dovecot virtual mailboxes).

Mailboxes are stored in Dovecot's passwd-file and Postfix's virtual mailbox
map; there is no separate database to drift out of sync. Every mutation is
serialized with a lock and written atomically so Postfix/Dovecot never read
a half-written file. Passwords are hashed with SHA512-CRYPT via `doveadm pw`
and passed over stdin (never as a command-line argument). No password or
hash is ever logged.
"""

import grp
import os
import re
import shutil
import subprocess
import tempfile
import threading
import time

from hg_panel import account_security

DOMAIN = (os.environ.get("MAIL_DOMAIN") or "hydrachat.online").strip().lower()
VMAIL_BASE = os.environ.get("MAIL_VMAIL_BASE") or "/var/vmail"
POSTFIX_MAP = os.environ.get("MAIL_POSTFIX_MAP") or "/etc/postfix/vmailbox"
DOVECOT_USERS = os.environ.get("MAIL_DOVECOT_USERS") or "/etc/dovecot/users"
DOVECOT_APP_USERS = os.environ.get("MAIL_DOVECOT_APP_USERS") or "/etc/dovecot/app-users"
USERS_GROUP = os.environ.get("MAIL_USERS_GROUP") or "dovecot"
VMAIL_UID = int(os.environ.get("MAIL_VMAIL_UID") or "5000")
VMAIL_GID = int(os.environ.get("MAIL_VMAIL_GID") or "5000")
WEBMAIL_URL = os.environ.get("MAIL_WEBMAIL_URL") or "https://panel.hydrachat.online/webmail/"

_LOCALPART_RE = re.compile(r"^[a-z0-9][a-z0-9._-]{0,63}$")
_RESERVED = {"no-reply", "noreply", "mailer-daemon"}
_LOCK = threading.Lock()


def _norm_localpart(raw):
    s = str(raw or "").strip().lower()
    if "@" in s:
        s = s.split("@", 1)[0]
    if not _LOCALPART_RE.fullmatch(s) or s.startswith(".") or ".." in s:
        return ""
    if s in _RESERVED:
        return ""
    return s


def _address(localpart):
    return localpart + "@" + DOMAIN


def _read_users():
    """Return ordered dict localpart -> full passwd-file line."""
    out = {}
    try:
        with open(DOVECOT_USERS, "r", encoding="utf-8") as fh:
            for line in fh:
                line = line.rstrip("\n")
                if not line or line.startswith("#") or ":" not in line:
                    continue
                user = line.split(":", 1)[0].strip().lower()
                if not user.endswith("@" + DOMAIN):
                    continue
                lp = user.split("@", 1)[0]
                if lp:
                    out[lp] = line
    except FileNotFoundError:
        pass
    return out


def _write_atomic(path, content, mode):
    directory = os.path.dirname(path) or "."
    os.makedirs(directory, exist_ok=True)
    fd, tmp = tempfile.mkstemp(prefix=".tmp-", dir=directory)
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as fh:
            fh.write(content)
            fh.flush()
            os.fsync(fh.fileno())
        os.chmod(tmp, mode)
        if USERS_GROUP:
            try:
                gid = grp.getgrnam(USERS_GROUP).gr_gid
                os.chown(tmp, 0, gid)
            except (KeyError, PermissionError, OSError):
                pass
        os.replace(tmp, path)
    except Exception:
        try:
            os.unlink(tmp)
        except OSError:
            pass
        raise


def _format_user_line(localpart, pw_hash):
    home = os.path.join(VMAIL_BASE, DOMAIN, localpart)
    # passwd-file: user:password:uid:gid:gecos:home:shell
    return "%s:%s:%d:%d::%s::" % (_address(localpart), pw_hash, VMAIL_UID, VMAIL_GID, home)


def _password_hash(password):
    """Hash via doveadm (stdin prompt) so the password never appears in argv."""
    proc = subprocess.run(
        ["doveadm", "pw", "-s", "SHA512-CRYPT"],
        input=(password + "\n" + password + "\n").encode("utf-8"),
        stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=10,
    )
    lines = [ln.strip() for ln in proc.stdout.decode("utf-8", "replace").splitlines() if ln.strip()]
    hashes = [ln for ln in lines if ln.startswith("{SHA512-CRYPT}$6$")]
    if proc.returncode != 0 or not hashes:
        raise RuntimeError("doveadm_pw_failed")
    return hashes[-1]


def _postmap():
    proc = subprocess.run(
        ["postmap", POSTFIX_MAP],
        stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=15,
    )
    if proc.returncode != 0:
        raise RuntimeError("postmap_failed")


def _sync_vmailbox(users):
    lines = []
    for lp in sorted(users):
        # Relative to virtual_mailbox_base; existence here authorizes delivery.
        lines.append("%s %s/%s/Maildir/" % (_address(lp), DOMAIN, lp))
    _write_atomic(POSTFIX_MAP, "\n".join(lines) + ("\n" if lines else ""), 0o644)
    _postmap()


def _write_users(users):
    ordered = sorted(users.items())
    content = "# Managed by Hydra panel (hg_panel.mail_admin). Do not edit while panel runs.\n"
    content += "\n".join(line for _, line in ordered) + ("\n" if ordered else "")
    _write_atomic(DOVECOT_USERS, content, 0o640)


def _read_app_users():
    """Read the app-password passwd-file as ordered dict localpart -> pw_hash."""
    out = {}
    try:
        with open(DOVECOT_APP_USERS, "r", encoding="utf-8") as fh:
            for line in fh:
                line = line.rstrip("\n")
                if not line or line.startswith("#") or ":" not in line:
                    continue
                parts = line.split(":", 2)
                if len(parts) < 2:
                    continue
                user = parts[0].strip().lower()
                if not user.endswith("@" + DOMAIN):
                    continue
                lp = user.split("@", 1)[0]
                if lp:
                    out[lp] = parts[1]
    except FileNotFoundError:
        pass
    return out


def _write_app_users(users):
    ordered = sorted(users.items())
    content = "# Managed by Hydra panel (app passwords). Hashes only.\n"
    content += "\n".join(_format_user_line(lp, pw_hash) for lp, pw_hash in ordered)
    content += "\n" if ordered else ""
    _write_atomic(DOVECOT_APP_USERS, content, 0o640)


def set_app_password(localpart, pw_hash):
    """Install/replace a Dovecot app-password hash for a localpart."""
    lp = _norm_localpart(localpart)
    if not lp:
        return False, "bad_localpart"
    if not isinstance(pw_hash, str) or not pw_hash.startswith("{SHA512-CRYPT}"):
        return False, "bad_hash"
    with _LOCK:
        users = _read_app_users()
        users[lp] = pw_hash
        _write_app_users(users)
    return True, None


def delete_app_password(email):
    """Remove any app password for a mailbox (idempotent)."""
    lp = _norm_localpart(email)
    if not lp:
        return False
    with _LOCK:
        users = _read_app_users()
        if lp in users:
            users.pop(lp, None)
            _write_app_users(users)
            return True
    return False


def _ensure_maildir(localpart):
    maildir = os.path.join(VMAIL_BASE, DOMAIN, localpart, "Maildir")
    for sub in ("", "cur", "new", "tmp"):
        path = os.path.join(maildir, sub)
        os.makedirs(path, exist_ok=True)
        try:
            os.chown(path, VMAIL_UID, VMAIL_GID)
            os.chmod(path, 0o700)
        except (PermissionError, OSError):
            pass
    home = os.path.join(VMAIL_BASE, DOMAIN)
    os.makedirs(home, exist_ok=True)
    try:
        os.chown(home, VMAIL_UID, VMAIL_GID)
        os.chmod(home, 0o700)
    except (PermissionError, OSError):
        pass


def _service_active(name):
    try:
        proc = subprocess.run(["systemctl", "is-active", name],
                              stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, timeout=5)
        return proc.returncode == 0 and proc.stdout.decode("utf-8", "replace").strip() == "active"
    except Exception:
        return False


def status():
    users = _read_users()
    return {
        "ok": True,
        "domain": DOMAIN,
        "mailboxCount": len(users),
        "postfix": _service_active("postfix"),
        "dovecot": _service_active("dovecot"),
        "webmailUrl": WEBMAIL_URL,
    }


def list_mailboxes():
    users = _read_users()
    return {
        "ok": True,
        "domain": DOMAIN,
        "mailboxes": [
            {"email": _address(lp), "localpart": lp}
            for lp in sorted(users)
        ],
    }


def create_mailbox(localpart, password):
    lp = _norm_localpart(localpart)
    if not lp:
        return {}, "bad_localpart"
    if not isinstance(password, str) or not password or len(password) > 256:
        return {}, "weak_password"
    with _LOCK:
        users = _read_users()
        if lp in users:
            return {}, "exists"
        pw_hash = _password_hash(password)
        users[lp] = _format_user_line(lp, pw_hash)
        _ensure_maildir(lp)
        _write_users(users)
        _sync_vmailbox(users)
    return {"ok": True, "email": _address(lp)}, None


def set_password(email, password):
    lp = _norm_localpart(email)
    if not lp:
        return {}, "bad_email"
    if not isinstance(password, str) or not password or len(password) > 256:
        return {}, "weak_password"
    with _LOCK:
        users = _read_users()
        if lp not in users:
            return {}, "not_found"
        users[lp] = _format_user_line(lp, _password_hash(password))
        _write_users(users)
    return {"ok": True, "email": _address(lp)}, None


def delete_mailbox(email):
    lp = _norm_localpart(email)
    if not lp:
        return {}, "bad_email"
    with _LOCK:
        users = _read_users()
        if lp not in users:
            return {}, "not_found"
        users.pop(lp, None)
        _write_users(users)
        _sync_vmailbox(users)
        # Remove app-password Dovecot entry and its stored hash row too.
        app_users = _read_app_users()
        if lp in app_users:
            app_users.pop(lp, None)
            _write_app_users(app_users)
        try:
            account_security.delete_app_password_record(lp)
        except Exception:
            pass
        target = os.path.join(VMAIL_BASE, DOMAIN, lp)
        try:
            if target.startswith(os.path.abspath(VMAIL_BASE).rstrip("/") + "/"):
                shutil.rmtree(target, ignore_errors=True)
        except Exception:
            pass
    return {"ok": True, "email": _address(lp)}, None
