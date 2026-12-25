#!/usr/bin/env python3
"""Hydra phonebook matching service (privacy-preserving, opt-in).

Stores only cryptographic identifiers (hashes), never raw phone numbers.
A match is returned only when BOTH users opted in and have each other's
phone hash in their synced contacts (mutual discovery).

API:
  POST /phonebook/sync
  {"jid":"user@domain","phone_hash":"<sha256hex>","contacts":["<sha256hex>", ...]}
  -> {"ok":true,"matches":["user2@domain", ...]}

  POST /phonebook/delete
  {"jid":"user@domain","phone_hash":"<sha256hex>"}
  -> {"ok":true}

Security notes:
- No raw numbers/names are accepted or stored.
- HTTPS must terminate in front (Caddy/nginx); this service listens locally.
- This is a minimal reference service; production should add auth/rate limits.
"""
import json
import os
import sqlite3
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

DB_PATH = os.environ.get("PHONEBOOK_DB", "/var/lib/hydra-phonebook/phonebook.db")
HOST = os.environ.get("PHONEBOOK_HOST", "127.0.0.1")
PORT = int(os.environ.get("PHONEBOOK_PORT", "8095"))
MAX_CONTACTS = 5000

_lock = threading.Lock()
_rate_lock = threading.Lock()
_rate_buckets = {}
RATE_LIMIT_WINDOW = 600
RATE_LIMIT_MAX = 120
MAX_BODY_BYTES = 1024 * 1024


def _db():
    os.makedirs(os.path.dirname(DB_PATH), exist_ok=True)
    conn = sqlite3.connect(DB_PATH)
    conn.execute("PRAGMA journal_mode=WAL")
    conn.execute("CREATE TABLE IF NOT EXISTS owners (jid TEXT PRIMARY KEY, phone_hash TEXT NOT NULL, updated_at INTEGER NOT NULL)")
    conn.execute("CREATE TABLE IF NOT EXISTS contacts (owner_jid TEXT NOT NULL, contact_hash TEXT NOT NULL, updated_at INTEGER NOT NULL, PRIMARY KEY(owner_jid, contact_hash))")
    conn.execute("CREATE INDEX IF NOT EXISTS idx_contacts_hash ON contacts(contact_hash)")
    conn.execute("CREATE INDEX IF NOT EXISTS idx_owners_hash ON owners(phone_hash)")
    return conn


def _bare(jid):
    if not jid:
        return ""
    jid = str(jid).strip().lower()
    if "/" in jid:
        jid = jid.split("/", 1)[0]
    if len(jid) > 255 or jid.count("@") != 1:
        return ""
    local, domain = jid.split("@", 1)
    if not local or not domain or " " in jid:
        return ""
    return jid


def _is_hash(v):
    return isinstance(v, str) and len(v) == 64 and all(c in "0123456789abcdef" for c in v.lower())


def sync(jid, phone_hash, contact_hashes):
    jid = _bare(jid)
    phone_hash = (phone_hash or "").lower().strip()
    now = int(time.time())
    clean = []
    seen = set()
    for h in (contact_hashes or [])[:MAX_CONTACTS]:
        if _is_hash(h):
            hl = h.lower()
            if hl not in seen:
                seen.add(hl)
                clean.append(hl)
    with _lock:
        conn = _db()
        try:
            conn.execute("INSERT INTO owners(jid, phone_hash, updated_at) VALUES(?,?,?) "
                         "ON CONFLICT(jid) DO UPDATE SET phone_hash=excluded.phone_hash, updated_at=excluded.updated_at",
                         (jid, phone_hash, now))
            conn.execute("DELETE FROM contacts WHERE owner_jid=?", (jid,))
            conn.executemany("INSERT OR REPLACE INTO contacts(owner_jid, contact_hash, updated_at) VALUES(?,?,?)",
                             [(jid, h, now) for h in clean])
            # Mutual matches: owners whose phone_hash is in my contacts AND who have my phone_hash in their contacts.
            rows = conn.execute(
                """
                SELECT o.jid
                FROM owners o
                JOIN contacts my ON my.owner_jid=? AND my.contact_hash=o.phone_hash
                JOIN contacts their ON their.owner_jid=o.jid AND their.contact_hash=?
                WHERE o.jid <> ?
                """,
                (jid, phone_hash, jid)
            ).fetchall()
            conn.commit()
            return [r[0] for r in rows]
        finally:
            conn.close()


def delete(jid, phone_hash):
    jid = _bare(jid)
    phone_hash = (phone_hash or "").lower().strip()
    with _lock:
        conn = _db()
        try:
            row = conn.execute("SELECT phone_hash FROM owners WHERE jid=?", (jid,)).fetchone()
            if row and row[0] == phone_hash:
                conn.execute("DELETE FROM contacts WHERE owner_jid=?", (jid,))
                conn.execute("DELETE FROM owners WHERE jid=?", (jid,))
                conn.commit()
                return True
            return False
        finally:
            conn.close()


class Handler(BaseHTTPRequestHandler):
    def _rate_ok(self):
        ip = self.client_address[0] if self.client_address else "?"
        now = time.time()
        with _rate_lock:
            bucket = [t for t in _rate_buckets.get(ip, []) if now - t < RATE_LIMIT_WINDOW]
            if len(bucket) >= RATE_LIMIT_MAX:
                _rate_buckets[ip] = bucket
                return False
            bucket.append(now)
            _rate_buckets[ip] = bucket
            if len(_rate_buckets) > 4096:
                for k in list(_rate_buckets.keys())[:2048]:
                    _rate_buckets.pop(k, None)
            return True

    def _send(self, code, obj):
        body = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(body)

    def do_POST(self):
        if not self._rate_ok():
            return self._send(429, {"ok": False, "error": "rate_limited"})
        try:
            n = int(self.headers.get("Content-Length", "0"))
        except Exception:
            n = 0
        if n < 0 or n > MAX_BODY_BYTES:
            return self._send(413, {"ok": False, "error": "too_large"})
        raw = self.rfile.read(n)
        try:
            data = json.loads(raw.decode("utf-8") or "{}")
        except Exception:
            return self._send(400, {"ok": False, "error": "bad_json"})
        if not isinstance(data, dict):
            return self._send(400, {"ok": False, "error": "bad_json"})

        if self.path == "/phonebook/sync":
            jid = _bare(data.get("jid"))
            phone_hash = (data.get("phone_hash") or "").lower().strip()
            contacts = data.get("contacts") or []
            if not jid or "@" not in jid or not _is_hash(phone_hash) or not isinstance(contacts, list):
                return self._send(400, {"ok": False, "error": "bad_request"})
            try:
                matches = sync(jid, phone_hash, contacts)
                return self._send(200, {"ok": True, "matches": matches})
            except Exception:
                return self._send(500, {"ok": False, "error": "internal"})

        if self.path == "/phonebook/delete":
            jid = _bare(data.get("jid"))
            phone_hash = (data.get("phone_hash") or "").lower().strip()
            if not jid or not _is_hash(phone_hash):
                return self._send(400, {"ok": False, "error": "bad_request"})
            ok = delete(jid, phone_hash)
            return self._send(200, {"ok": True, "deleted": ok})

        return self._send(404, {"ok": False, "error": "not_found"})

    def log_message(self, fmt, *args):
        pass


if __name__ == "__main__":
    _db().close()
    srv = ThreadingHTTPServer((HOST, PORT), Handler)
    print(f"phonebook server listening on {HOST}:{PORT}")
    srv.serve_forever()
