import html
import os
import threading
import time
import uuid
import http.server
import socketserver
from collections import deque

DATA = "/data"
APK_DIR = "/apks"
PUBLIC = os.environ.get("MEDIA_PUBLIC", "https://hydra.h2onetwork.pro")
MAX_SIZE = 100 * 1024 * 1024  # unauthenticated upload endpoint: cap abuse (matches Bot API limit)


def _env_int(name, default):
    try:
        return int(os.environ.get(name, "") or default)
    except (TypeError, ValueError):
        return default


# Abuse controls for the unauthenticated upload endpoint (audit #10): a
# per-IP sliding-window rate limit, a free-space reserve that turns into
# 507 before the disk actually fills, and an opt-in TTL sweep. Defaults are
# deliberately permissive for honest clients (30 uploads/min/IP is far
# above normal chat behaviour) but stop a script from filling the disk.
RATE_PER_MIN = max(1, _env_int("MEDIA_RATE_PER_MIN", 30))
MIN_FREE_BYTES = max(0, _env_int("MEDIA_MIN_FREE_BYTES", 2 * 1024 * 1024 * 1024))
TTL_DAYS = max(0, _env_int("MEDIA_TTL_DAYS", 0))  # 0 = never delete (chat media must outlive guesses)

_rate_lock = threading.Lock()
_rate_hits = {}  # ip -> deque[monotonic timestamps]


def _rate_allowed(ip, now=None):
    """Sliding 60s window: at most RATE_PER_MIN uploads per IP per minute."""
    if now is None:
        now = time.monotonic()
    cutoff = now - 60.0
    with _rate_lock:
        hits = _rate_hits.setdefault(ip, deque())
        while hits and hits[0] <= cutoff:
            hits.popleft()
        if len(hits) >= RATE_PER_MIN:
            return False
        hits.append(now)
        if len(_rate_hits) > 10000:  # bound memory under IP churn
            for stale in [k for k, v in _rate_hits.items() if not v or v[-1] <= cutoff]:
                del _rate_hits[stale]
        return True


def _free_bytes(path):
    try:
        st = os.statvfs(path)
        return st.f_bavail * st.f_frsize
    except OSError:
        return 0


def _has_room_for(length):
    return _free_bytes(DATA) >= MIN_FREE_BYTES + length


def _cleanup_once(ttl_days, now=None):
    """Delete uploaded files older than ttl_days. Returns the count removed."""
    if ttl_days <= 0:
        return 0
    if now is None:
        now = time.time()
    cutoff = now - ttl_days * 86400
    removed = 0
    try:
        names = os.listdir(DATA)
    except OSError:
        return 0
    for name in names:
        full = os.path.join(DATA, name)
        try:
            if os.path.isfile(full) and os.path.getmtime(full) < cutoff:
                os.unlink(full)
                removed += 1
        except OSError:
            pass
    return removed


def _cleanup_loop():
    while True:
        time.sleep(6 * 3600)
        try:
            _cleanup_once(TTL_DAYS)
        except Exception:
            pass


try:
    os.makedirs(DATA, exist_ok=True)
except OSError:
    pass  # tests/importers may point DATA elsewhere before serving


def apk_files():
    try:
        names = sorted(n for n in os.listdir(APK_DIR) if n.endswith(".apk"))
    except OSError:
        names = []
    return names


class Handler(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def _send_bytes(self, code, body, content_type="text/plain; charset=utf-8", extra=None):
        self.send_response(code)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-Content-Type-Options", "nosniff")
        if extra:
            for k, v in extra.items():
                self.send_header(k, v)
        self.end_headers()
        self.wfile.write(body)

    def _send_text(self, code, text):
        self._send_bytes(code, text.encode("utf-8"))

    def do_POST(self):
        if self.path.split("?")[0] != "/upload":
            self._send_text(404, "not found")
            return
        try:
            length = int(self.headers.get("Content-Length", "0"))
        except ValueError:
            length = 0
        if length <= 0 or length > MAX_SIZE:
            self._send_text(413, "bad size")
            return
        # Behind the Caddy TLS terminator every client arrives from the
        # docker gateway; the real IP is the first X-Forwarded-For hop.
        # Without this the 30/min limit would be one global bucket.
        forwarded = (self.headers.get("X-Forwarded-For") or "").split(",")[0].strip()
        client_ip = forwarded or self.client_address[0]
        if not _rate_allowed(client_ip):
            self._send_text(429, "rate limited")
            return
        if not _has_room_for(length):
            self._send_text(507, "storage full")
            return
        name = uuid.uuid4().hex
        path = os.path.join(DATA, name)
        remaining = length
        try:
            with open(path, "wb") as f:
                while remaining > 0:
                    chunk = self.rfile.read(min(65536, remaining))
                    if not chunk:
                        break
                    f.write(chunk)
                    remaining -= len(chunk)
        except Exception:
            try:
                os.unlink(path)
            except OSError:
                pass
            self._send_text(500, "write failed")
            return
        if remaining != 0:
            try:
                os.unlink(path)
            except OSError:
                pass
            self._send_text(400, "short body")
            return
        self._send_text(200, PUBLIC + "/files/" + name)

    def _serve_apk(self, name, head_only=False):
        if not name or "/" in name or name.startswith("."):
            self._send_text(404, "not found")
            return
        full = os.path.join(APK_DIR, name)
        if not os.path.isfile(full):
            self._send_text(404, "not found")
            return
        size = os.path.getsize(full)
        self.send_response(200)
        self.send_header("Content-Type", "application/vnd.android.package-archive")
        self.send_header("Content-Length", str(size))
        self.send_header("Content-Disposition", 'attachment; filename="%s"' % name)
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-Content-Type-Options", "nosniff")
        self.end_headers()
        if head_only:
            return
        with open(full, "rb") as f:
            while True:
                chunk = f.read(65536)
                if not chunk:
                    break
                self.wfile.write(chunk)

    def do_GET(self):
        path = self.path.split("?")[0]
        if path in ("/", "/apk", "/apk/"):
            names = apk_files()
            if not names:
                self._send_text(404, "no apk")
                return
            lines = ["<!doctype html><html><head><meta charset='utf-8'>",
                     "<meta name='viewport' content='width=device-width,initial-scale=1'>",
                     "<title>Hydra APK</title></head><body>",
                     "<h3>Hydra APK</h3><ul>"]
            for n in names:
                esc = html.escape(n, quote=True)
                lines.append("<li><a href='/apk/%s'>%s</a></li>" % (esc, esc))
            lines.append("</ul></body></html>")
            self._send_bytes(200, "".join(lines).encode("utf-8"), "text/html; charset=utf-8")
            return
        if path.startswith("/apk/"):
            self._serve_apk(path[len("/apk/"):])
            return
        if not path.startswith("/files/"):
            self._send_text(404, "not found")
            return
        name = path[len("/files/"):]
        if not name or "/" in name or name.startswith("."):
            self._send_text(404, "not found")
            return
        full = os.path.join(DATA, name)
        if not os.path.isfile(full):
            self._send_text(404, "not found")
            return
        size = os.path.getsize(full)
        self.send_response(200)
        self.send_header("Content-Type", "application/octet-stream")
        self.send_header("Content-Length", str(size))
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-Content-Type-Options", "nosniff")
        self.end_headers()
        with open(full, "rb") as f:
            while True:
                chunk = f.read(65536)
                if not chunk:
                    break
                self.wfile.write(chunk)

    def do_HEAD(self):
        path = self.path.split("?")[0]
        if path.startswith("/apk/"):
            self._serve_apk(path[len("/apk/"):], head_only=True)
        else:
            self._send_text(404, "not found")

    def log_message(self, fmt, *args):
        print(fmt % args, flush=True)


class Server(socketserver.ThreadingTCPServer):
    allow_reuse_address = True
    daemon_threads = True


if __name__ == "__main__":
    if TTL_DAYS > 0:
        threading.Thread(target=_cleanup_loop, daemon=True, name="media-ttl").start()
    Server(("0.0.0.0", 8081), Handler).serve_forever()
