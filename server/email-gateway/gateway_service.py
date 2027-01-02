#!/usr/bin/env python3
"""Hydra email gateway service (XEP-0114 component).

Bridges email <-> Hydra XMPP:
  - Inbound email -> encrypted media uploads + XMPP message to the user
    (HTTP /inbound receives raw mail from the postfix pipe).
  - Outbound XMPP message to a virtual peer JID -> email via SMTP, with
    In-Reply-To/References/Subject restored from the persistent thread store
    and HGMEDIA1 attachments decrypted into normal email attachments.

Run as a long-lived service. Environment variables in gateway.env.example.
"""

import base64
import email as _email_mod
import email.policy
import hashlib
import http.server
import json
import os
import re
import smtplib
import sqlite3
import ssl
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from email.message import EmailMessage
from email.utils import formatdate, make_msgid, parseaddr

import slixmpp
from slixmpp import JID  # noqa: F401  (kept for compatibility with slixmpp imports)

import store
from escape import email_to_jid, jid_to_email

HOST = os.environ.get("HG_XMPP_HOST", "127.0.0.1")
PORT = int(os.environ.get("HG_EMAIL_COMPONENT_PORT", "5347"))
DOMAIN = os.environ.get("HG_XMPP_DOMAIN", "localhost")
COMPONENT_DOMAIN = os.environ.get("HG_EMAIL_COMPONENT_DOMAIN", "email." + DOMAIN)
COMPONENT_SECRET = os.environ.get("HG_EMAIL_COMPONENT_SECRET", "changeme")
HTTP_BIND = os.environ.get("HG_EMAIL_HTTP_BIND", "127.0.0.1")
HTTP_PORT = int(os.environ.get("HG_EMAIL_HTTP_PORT", "8795"))
MEDIA_UPLOAD_URL = os.environ.get("HG_MEDIA_UPLOAD_URL", "https://hydra.h2onetwork.pro/upload")
MEDIA_PUBLIC = os.environ.get("HG_MEDIA_PUBLIC", "https://hydra.h2onetwork.pro").rstrip("/")
SMTP_HOST = os.environ.get("SMTP_HOST", "127.0.0.1")
SMTP_PORT = int(os.environ.get("SMTP_PORT", "25"))
SMTP_USER = os.environ.get("SMTP_USER", "")
SMTP_PASSWORD = os.environ.get("SMTP_PASSWORD", "")
SMTP_FROM = os.environ.get("SMTP_FROM", "no-reply@hydrachat.online")
MAIL_DOMAIN = os.environ.get("MAIL_DOMAIN", "hydrachat.online").strip().lower()
MAX_ATTACHMENT = int(os.environ.get("HG_EMAIL_MAX_ATTACHMENT", str(10 * 1024 * 1024)))
MAX_INBOUND_BYTES = int(os.environ.get("HG_EMAIL_MAX_INBOUND", str(50 * 1024 * 1024)))
SPOOL_DIR = os.environ.get("HG_EMAIL_SPOOL", "/var/spool/hydra-email")
ACCOUNT_SECURITY_DB = os.environ.get(
    "HG_ACCOUNT_SECURITY_DB",
    "/var/lib/hg-server-admin/account-security/account_security.db")

_LOCALPART_RE = re.compile(r"^[a-z0-9][a-z0-9._-]{0,63}$")
_EMAIL_RE = re.compile(r"^[^@\s<>]+@[^@\s<>]+\.[^@\s<>]+$")
_MIME_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9!#$&^_.+-]*/[A-Za-z0-9][A-Za-z0-9!#$&^_.+-]*$")
_MEDIA_ITEM_RE = re.compile(r"[\x00-\x1f\x7f]")


def log(*a):
    print("[email-gw]", *a, flush=True)


def _safe_single_line(value, limit=500):
    s = " ".join(str(value or "").split())
    return s[:limit]


def _safe_filename(name):
    raw = str(name or "attachment").replace("\\", "/")
    base = os.path.basename(raw)
    base = _MEDIA_ITEM_RE.sub("_", base).strip(" .")
    return (base[:180] or "attachment")


def _safe_mime(mime):
    value = str(mime or "").strip()
    return value if _MIME_RE.fullmatch(value) else "application/octet-stream"


def _email_receive_allowed(localpart):
    """Check the account privacy flag (default allow when unknown/missing)."""
    path = ACCOUNT_SECURITY_DB
    if not path or not os.path.isfile(path):
        return True
    conn = None
    try:
        conn = sqlite3.connect("file:%s?mode=ro" % path, uri=True, timeout=5)
        conn.execute("PRAGMA busy_timeout=5000")
        row = conn.execute(
            "SELECT receive_external_email FROM users WHERE username=?",
            ((localpart or "").strip().lower(),),
        ).fetchone()
        if row is None:
            return True
        return bool(row[0])
    except Exception:
        # Missing table/column on a fresh install means default allow; Postfix
        # edge map and account_security migration handle enforcement.
        return True
    finally:
        if conn is not None:
            conn.close()


class EmailComponent(slixmpp.componentxmpp.ComponentXMPP):
    def __init__(self):
        super().__init__(COMPONENT_DOMAIN, COMPONENT_SECRET, HOST, PORT)
        self.add_event_handler("message", self._on_message)
        self.add_event_handler("session_start", self._on_start)

    def _on_start(self, event):
        log("component session started", COMPONENT_DOMAIN)

    def _on_message(self, msg):
        try:
            if msg.get("type") not in ("chat", "normal", None):
                return
            to_jid = str(msg.get("to") or "")
            from_jid = str(msg.get("from") or "")
            body = str(msg.get("body") or "")
            # Handle SMTP/media work off the XMPP event loop so the component
            # stays responsive while a remote SMTP server is slow.
            threading.Thread(
                target=_process_outbound,
                args=(to_jid, from_jid, body),
                daemon=True,
            ).start()
        except Exception as e:
            log("outbound dispatch error", repr(e))


# XMPP protocol/control stanzas that must never be converted into outbound
# emails (read receipts, chat states, key/control messages, etc.). Real user
# messages are plain text or HGMEDIA1 media descriptors.
_INTERNAL_CONTROL_PREFIXES = (
    "HGCLEAR1:", "HGDEL1:", "HGREACT1:", "HGREPOST1:", "HGVOTE1:",
    "HGVIEW1:", "HGEDIT1:", "HGCALL1", "HGCHANCFG1:", "HGOMEMOCFG1:",
    "HGREAD1:", "HGBERR1:", "HGKEY1:",
)


def _is_non_email_control_body(body):
    """True for stanzas that carry no user-authored email content."""
    if body is None:
        return True
    text = str(body)
    if text.startswith("HGMEDIA1:"):
        return False
    if not text.strip():
        return True
    return text.startswith(_INTERNAL_CONTROL_PREFIXES)


def _process_outbound(to_jid, from_jid, body):
    try:
        # Only handle messages addressed to our virtual peers.
        if "@" not in to_jid:
            return
        domain = to_jid.split("@", 1)[1]
        if domain != COMPONENT_DOMAIN:
            return
        # Only messages from local Hydra users may send external email.
        sender_bare = from_jid.split("/")[0].lower()
        sender_domain = sender_bare.rsplit("@", 1)[-1] if "@" in sender_bare else ""
        if sender_domain != DOMAIN:
            log("ignore outbound from foreign sender", sender_bare)
            return
        external_email = jid_to_email(to_jid).strip().lower()
        if not _EMAIL_RE.fullmatch(external_email):
            log("ignore invalid external peer", external_email)
            return
        if external_email.rsplit("@", 1)[1] in (MAIL_DOMAIN, DOMAIN.lower(), COMPONENT_DOMAIN.lower()):
            log("ignore internal recipient", external_email)
            return
        hydra_user = sender_bare.split("@", 1)[0]
        if not _LOCALPART_RE.fullmatch(hydra_user):
            return
        # Never turn XMPP service/control stanzas (displayed markers, chat states,
        # read receipts, key/control messages) into outbound SMTP mail. Opening a
        # chat must be read-only; only explicit user messages may send email.
        if _is_non_email_control_body(body):
            log("ignore non-email stanza to", external_email, "from", sender_bare)
            return
        attachments = []
        if body.startswith("HGMEDIA1:"):
            parsed = _parse_outbound_media(body)
            if parsed is None:
                return
            body, attachments = parsed
        hydra_email = hydra_user + "@" + MAIL_DOMAIN
        thread = store.prepare_outbound(hydra_user, external_email, "Hydra message")
        if not thread.get("thread_exists"):
            # Outbound email is reply-only: the external address must have
            # written first, so there is an existing inbound thread.
            log("drop outbound without inbound thread", hydra_email, "->", external_email)
            return
        message_id = make_msgid(domain=MAIL_DOMAIN)
        sent = _send_email(
            from_addr=hydra_email,
            to_addr=external_email,
            subject=thread["subject"],
            body=body,
            attachments=attachments,
            message_id=message_id,
            in_reply_to=thread.get("in_reply_to"),
            references=thread.get("references"),
        )
        if sent:
            store.record_outbound(hydra_user, external_email, thread, message_id)
    except Exception as e:
        log("outbound error", repr(e))


def _component_ready():
    comp = _COMPONENT
    if comp is None:
        return False
    try:
        checker = getattr(comp, "is_connected", None)
        if callable(checker):
            return bool(checker())
    except Exception:
        pass
    return True


_MEDIA_HOSTS = set()
for _h in [urllib.parse.urlparse(MEDIA_PUBLIC).netloc, MAIL_DOMAIN] + os.environ.get(
        "HG_MEDIA_ALLOWED_HOSTS", "").split(","):
    _h = _h.strip().lower()
    if _h:
        _MEDIA_HOSTS.add(_h)


def _media_url_allowed(url):
    """Allow media only from Hydra media hosts and only /files/ paths.

    Upload responses may use either the public domain or the configured
    MEDIA_PUBLIC host, depending on which reverse proxy handled the request.
    """
    raw = str(url or "").strip()
    if not raw:
        return False
    try:
        parsed = urllib.parse.urlparse(raw)
    except ValueError:
        return False
    if parsed.scheme not in ("http", "https"):
        return False
    if parsed.netloc.lower() not in _MEDIA_HOSTS:
        return False
    return parsed.path.startswith("/files/")


def _download_media(url):
    try:
        with urllib.request.urlopen(url, timeout=60) as r:
            # Hydra media adds IV(12)+GCM tag(16) bytes around the payload.
            return r.read(MAX_ATTACHMENT + 4096)
    except Exception as e:
        log("download media failed", url, e)
        return None


def _decrypt_media(blob, key_b64):
    """Decrypt Hydra media blob: IV(12) + AES-256-GCM. Returns None on failure."""
    try:
        from cryptography.hazmat.primitives.ciphers.aead import AESGCM
        key = base64.b64decode(str(key_b64), validate=True)
        if len(key) != 32 or len(blob) <= 12:
            raise ValueError("bad key or blob")
        return AESGCM(key).decrypt(blob[:12], blob[12:], None)
    except Exception as e:
        log("decrypt failed", e)
        return None


def _encrypt_media(data):
    """Encrypt like the Android client (AES-256-GCM, IV(12) prefix).

    Returns (blob, key_b64). If crypto is unavailable, falls back to plaintext
    with an empty key so email delivery still works.
    """
    try:
        from cryptography.hazmat.primitives.ciphers.aead import AESGCM
        key = os.urandom(32)
        iv = os.urandom(12)
        blob = iv + AESGCM(key).encrypt(iv, data, None)
        return blob, base64.b64encode(key).decode("ascii")
    except Exception as e:
        log("encrypt unavailable, uploading plaintext", repr(e))
        return data, ""


def _parse_outbound_media(body):
    """Parse HGMEDIA1 (single or album) into (caption, [(name,mime,bytes)])."""
    try:
        obj = json.loads(body[len("HGMEDIA1:"):])
        if not isinstance(obj, dict):
            raise ValueError("descriptor is not an object")
    except Exception as e:
        log("media parse error", repr(e))
        return None
    entries = []
    items = obj.get("items")
    if isinstance(items, list) and items:
        entries = [it for it in items if isinstance(it, dict)]
    else:
        entries = [obj]
    attachments = []
    for entry in entries:
        url = str(entry.get("url") or "").strip()
        if not _media_url_allowed(url):
            log("skip media with disallowed url")
            continue
        blob = _download_media(url)
        if blob is None:
            continue
        key = str(entry.get("key") or "").strip()
        if key:
            plain = _decrypt_media(blob, key)
            if plain is None:
                continue
            blob = plain
        if len(blob) > MAX_ATTACHMENT:
            log("outbound attachment too large", len(blob))
            continue
        attachments.append((
            _safe_filename(entry.get("name") or "attachment"),
            _safe_mime(entry.get("mime")),
            blob,
        ))
    caption = str(obj.get("caption") or "")
    if not attachments and not caption.strip():
        log("no downloadable media in descriptor")
        return None
    return caption, attachments


def _send_email(from_addr, to_addr, subject, body, attachments, message_id=None,
                in_reply_to=None, references=None):
    msg = EmailMessage()
    msg["From"] = from_addr
    msg["To"] = to_addr
    msg["Subject"] = _safe_single_line(subject, 500) or "Hydra message"
    msg["Date"] = formatdate(localtime=True)
    mid = message_id or make_msgid(domain=MAIL_DOMAIN)
    msg["Message-ID"] = mid
    if in_reply_to:
        msg["In-Reply-To"] = _safe_single_line(in_reply_to, 1000)
    if references:
        msg["References"] = _safe_single_line(references, 2000)
    msg.set_content(body or "")
    for name, mime, data in (attachments or []):
        maintype, subtype = _safe_mime(mime).split("/", 1)
        msg.add_attachment(data, maintype=maintype, subtype=subtype,
                           filename=_safe_filename(name))
    ctx = ssl.create_default_context()
    try:
        if SMTP_PORT == 465:
            with smtplib.SMTP_SSL(SMTP_HOST, SMTP_PORT, timeout=30, context=ctx) as smtp:
                if SMTP_USER:
                    smtp.login(SMTP_USER, SMTP_PASSWORD)
                smtp.send_message(msg)
        else:
            with smtplib.SMTP(SMTP_HOST, SMTP_PORT, timeout=30) as smtp:
                smtp.ehlo()
                if SMTP_PORT != 25:
                    smtp.starttls(context=ctx)
                    smtp.ehlo()
                if SMTP_USER:
                    smtp.login(SMTP_USER, SMTP_PASSWORD)
                smtp.send_message(msg)
        log("email sent to", to_addr, "subject", msg["Subject"],
            "attachments", len(attachments or []))
        return True
    except Exception as e:
        log("smtp send failed", repr(e))
        return False


# ---------------------------------------------------------------------------
# Inbound handling
# ---------------------------------------------------------------------------

def _header_addresses(msg, header):
    for raw in msg.get_all(header, []) or []:
        _, addr = parseaddr(str(raw))
        if addr:
            yield addr.strip().lower()


def _pick_recipient(msg):
    for header in ("To", "Cc", "X-Original-To", "Delivered-To"):
        for addr in _header_addresses(msg, header):
            if addr.endswith("@" + MAIL_DOMAIN):
                lp = addr.split("@", 1)[0]
                if _LOCALPART_RE.fullmatch(lp):
                    return lp
    return ""


def _extract_body_and_attachments(msg):
    text_body = ""
    html_body = ""
    attachments = []
    if msg.is_multipart():
        for part in msg.walk():
            if part.is_multipart():
                continue
            ctype = part.get_content_type()
            disp = str(part.get("Content-Disposition") or "")
            if "attachment" in disp or part.get_filename():
                fname = _safe_filename(part.get_filename() or "attachment")
                payload = part.get_payload(decode=True)
                if payload:
                    attachments.append((fname, _safe_mime(ctype), payload))
            elif ctype == "text/plain" and not text_body:
                payload = part.get_payload(decode=True)
                if payload:
                    text_body = payload.decode(part.get_content_charset() or "utf-8", "replace")
            elif ctype == "text/html" and not html_body:
                payload = part.get_payload(decode=True)
                if payload:
                    html_body = payload.decode(part.get_content_charset() or "utf-8", "replace")
    else:
        ctype = msg.get_content_type()
        payload = msg.get_payload(decode=True) or b""
        if msg.get_filename():
            attachments.append((_safe_filename(msg.get_filename()), _safe_mime(ctype), payload))
        elif ctype == "text/html":
            html_body = payload.decode(msg.get_content_charset() or "utf-8", "replace")
        else:
            text_body = payload.decode(msg.get_content_charset() or "utf-8", "replace")
    if not text_body and html_body:
        # Lightweight HTML fallback (strip tags) for HTML-only mail.
        text_body = re.sub(r"<[^>]+>", "", html_body)
        text_body = (text_body.replace("&nbsp;", " ").replace("&amp;", "&")
                     .replace("&lt;", "<").replace("&gt;", ">"))
        text_body = re.sub(r"\n{3,}", "\n\n", text_body).strip()
    return text_body, attachments


def handle_inbound_raw(raw_bytes):
    """Parse a raw email and deliver it to the Hydra user as XMPP messages.

    Returns True when the message was handled (including intentional skips),
    False when the caller should retry (component temporarily unavailable).
    """
    try:
        msg = _email_mod.message_from_bytes(raw_bytes, policy=email.policy.default)
    except Exception as e:
        log("parse email failed", e)
        return True
    lp = _pick_recipient(msg)
    if not lp:
        log("no recipient")
        return True
    hydra_user_jid = lp + "@" + DOMAIN
    from_addr = ""
    for addr in _header_addresses(msg, "From"):
        if addr:
            from_addr = addr
            break
    if not from_addr or not _EMAIL_RE.fullmatch(from_addr):
        log("no valid sender")
        return True
    from_domain = from_addr.rsplit("@", 1)[1]
    if from_domain in (MAIL_DOMAIN, DOMAIN.lower(), COMPONENT_DOMAIN.lower()):
        log("skip internal sender", from_addr)
        return True
    if not _email_receive_allowed(lp):
        log("receive disabled:", hydra_user_jid, "from", from_addr)
        return True
    if not _component_ready():
        log("component not ready, request retry")
        return False
    mid = _safe_single_line(msg.get("Message-ID"), 500)
    seen_key = mid or ("sha256:" + hashlib.sha256(raw_bytes).hexdigest())
    if not store.mark_seen(seen_key):
        return True
    subject = _safe_single_line(msg.get("Subject"), 500)
    in_reply_to = _safe_single_line(msg.get("In-Reply-To"), 1000)
    references = _safe_single_line(msg.get("References"), 2000)
    text_body, attachments = _extract_body_and_attachments(msg)
    store.record_inbound(lp, from_addr, subject, mid, in_reply_to, references)

    header = "From: %s" % from_addr
    if subject:
        header += "\nSubject: %s" % subject
    full_text = header + "\n\n" + (text_body or "")
    peer_jid = email_to_jid(from_addr, COMPONENT_DOMAIN)
    log("inbound: from", from_addr, "to", hydra_user_jid, "peer", peer_jid)

    ok = _send_xmpp_message(peer_jid, hydra_user_jid, full_text, mid)
    if not ok:
        store.unmark_seen(seen_key)
        return False

    skipped = []
    for idx, (fname, mime, data) in enumerate(attachments):
        if len(data) > MAX_ATTACHMENT:
            log("attachment too large", len(data), fname)
            skipped.append(fname)
            continue
        blob, key_b64 = _encrypt_media(data)
        url = _upload_media(blob)
        if not url:
            skipped.append(fname)
            continue
        body_media = "HGMEDIA1:" + json.dumps({
            "v": 1,
            "kind": _kind_for_mime(mime),
            "url": url,
            "key": key_b64,
            "mime": mime,
            "name": fname,
        }, ensure_ascii=False)
        _send_xmpp_message(peer_jid, hydra_user_jid, body_media,
                           (mid + ":%d" % idx)[:64])
    if skipped:
        log("skipped attachments", ", ".join(skipped))
    return True


def _kind_for_mime(mime):
    m = (mime or "").lower()
    if m.startswith("image/"):
        return "image"
    if m.startswith("video/"):
        return "video"
    if m.startswith("audio/"):
        return "audio"
    return "file"


def _upload_media(data):
    try:
        req = urllib.request.Request(MEDIA_UPLOAD_URL, data=data, method="POST")
        req.add_header("Content-Type", "application/octet-stream")
        with urllib.request.urlopen(req, timeout=60) as r:
            return r.read().decode("utf-8").strip()
    except Exception as e:
        log("media upload failed", repr(e))
        return None


def _send_xmpp_message(from_jid, to_jid, body, mid):
    comp = _COMPONENT
    loop = _LOOP
    if comp is None or loop is None:
        log("component not ready")
        return False
    try:
        import asyncio

        m = comp.make_message(mto=to_jid, mfrom=from_jid, mbody=body, mtype="chat")
        if mid:
            m["id"] = str(mid)[:64]

        async def _send_in_loop():
            # Slixmpp's send() touches asyncio queues; it must run in the
            # component's event-loop thread, not in an HTTP worker thread.
            comp.send(m)

        future = asyncio.run_coroutine_threadsafe(_send_in_loop(), loop)
        future.result(timeout=10)
        log("xmpp sent to", to_jid, "from", from_jid)
        return True
    except Exception as e:
        log("send xmpp failed", repr(e))
        return False


_COMPONENT = None
_LOOP = None


def _run_component():
    global _COMPONENT, _LOOP
    try:
        # Slixmpp captures the current event loop while constructing the
        # component, so create/install the loop before EmailComponent().
        import asyncio
        loop = asyncio.new_event_loop()
        asyncio.set_event_loop(loop)
        _LOOP = loop
        comp = EmailComponent()
        _COMPONENT = comp
        log("connecting component to", HOST, PORT)
        comp.connect(host=HOST, port=PORT)
        loop.run_forever()
    except Exception as e:
        log("component error", repr(e))


# ---------------------------------------------------------------------------
# HTTP API for inbound pipe
# ---------------------------------------------------------------------------

class Handler(http.server.BaseHTTPRequestHandler):
    def _respond(self, code):
        self.send_response(code)
        self.send_header("Content-Length", "0")
        self.end_headers()

    def do_POST(self):
        if self.path.split("?")[0] != "/inbound":
            self._respond(404)
            return
        try:
            length = int(self.headers.get("Content-Length", "0"))
        except ValueError:
            length = 0
        if length <= 0 or length > MAX_INBOUND_BYTES:
            self._respond(400)
            return
        data = self.rfile.read(length)
        try:
            ok = handle_inbound_raw(data)
        except Exception as e:
            log("inbound handler error", repr(e))
            ok = False
        self._respond(202 if ok else 503)

    def log_message(self, *a):
        pass


def _drain_spool_once():
    """Retry emails that postfix pipe spooled while the gateway was down."""
    try:
        names = sorted(n for n in os.listdir(SPOOL_DIR) if n.startswith("msg-") and n.endswith(".eml"))
    except FileNotFoundError:
        return
    except Exception as e:
        log("spool list error", repr(e))
        return
    for name in names:
        path = os.path.join(SPOOL_DIR, name)
        try:
            with open(path, "rb") as fh:
                data = fh.read(MAX_INBOUND_BYTES + 1)
            if not data or len(data) > MAX_INBOUND_BYTES:
                os.unlink(path)
                continue
            if handle_inbound_raw(data):
                os.unlink(path)
                log("spool delivered", name)
            else:
                return
        except FileNotFoundError:
            continue
        except Exception as e:
            log("spool retry error", name, repr(e))
            return


def _spool_worker():
    while True:
        time.sleep(30)
        if _component_ready():
            _drain_spool_once()


def main():
    store._ensure()
    t = threading.Thread(target=_run_component, daemon=True)
    t.start()
    time.sleep(2)
    threading.Thread(target=_spool_worker, daemon=True).start()
    httpd = http.server.ThreadingHTTPServer((HTTP_BIND, HTTP_PORT), Handler)
    log("HTTP listening", HTTP_BIND, HTTP_PORT)
    try:
        httpd.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
