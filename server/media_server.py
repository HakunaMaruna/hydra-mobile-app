import os
import uuid
import http.server
import socketserver

DATA = "/data"
APK_DIR = "/apks"
PUBLIC = "http://201.8.90.241:8081"
MAX_SIZE = 100 * 1024 * 1024  # unauthenticated upload endpoint: cap abuse (matches Bot API limit)

os.makedirs(DATA, exist_ok=True)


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
                lines.append("<li><a href='/apk/%s'>%s</a></li>" % (n, n))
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
    Server(("0.0.0.0", 8081), Handler).serve_forever()
