"""Tests for media_server.py upload abuse controls (audit #10).

Run: python3 -m unittest server/test_media_server.py  (from repo root)
  or: python3 -m unittest test_media_server           (from server/)
"""
import http.client
import os
import sys
import tempfile
import threading
import time
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import media_server  # noqa: E402


class RateLimitUnitTest(unittest.TestCase):
    def setUp(self):
        media_server._rate_hits.clear()
        self._old_rate = media_server.RATE_PER_MIN
        media_server.RATE_PER_MIN = 2

    def tearDown(self):
        media_server.RATE_PER_MIN = self._old_rate
        media_server._rate_hits.clear()

    def test_window_allows_then_denies_then_recovers(self):
        ip = "203.0.113.7"
        self.assertTrue(media_server._rate_allowed(ip, now=1000.0))
        self.assertTrue(media_server._rate_allowed(ip, now=1001.0))
        self.assertFalse(media_server._rate_allowed(ip, now=1002.0))
        # Other IPs have their own window.
        self.assertTrue(media_server._rate_allowed("203.0.113.8", now=1002.0))
        # After the window slides past, the first IP may upload again.
        self.assertTrue(media_server._rate_allowed(ip, now=1061.0))


class CleanupUnitTest(unittest.TestCase):
    def test_ttl_zero_never_deletes(self):
        with tempfile.TemporaryDirectory() as d:
            old = os.path.join(d, "ancient")
            open(old, "wb").close()
            os.utime(old, (0, 0))
            self.assertEqual(media_server._cleanup_once(0, now=2_000_000_000), 0)
            self.assertTrue(os.path.exists(old))

    def test_ttl_deletes_only_stale_files(self):
        with tempfile.TemporaryDirectory() as d:
            now = 2_000_000_000
            old = os.path.join(d, "old")
            new = os.path.join(d, "new")
            open(old, "wb").close()
            open(new, "wb").close()
            os.utime(old, (now - 40 * 86400, now - 40 * 86400))
            os.utime(new, (now, now))
            saved = media_server.DATA
            media_server.DATA = d
            try:
                removed = media_server._cleanup_once(30, now=now)
            finally:
                media_server.DATA = saved
            self.assertEqual(removed, 1)
            self.assertFalse(os.path.exists(old))
            self.assertTrue(os.path.exists(new))


class UploadHttpTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls._saved = (media_server.DATA, media_server.RATE_PER_MIN,
                      media_server.MIN_FREE_BYTES)
        cls._tmp = tempfile.TemporaryDirectory()
        media_server.DATA = cls._tmp.name
        media_server.MIN_FREE_BYTES = 0
        cls._server = media_server.Server(("127.0.0.1", 0), media_server.Handler)
        cls.port = cls._server.server_address[1]
        cls._thread = threading.Thread(target=cls._server.serve_forever, daemon=True)
        cls._thread.start()

    @classmethod
    def tearDownClass(cls):
        cls._server.shutdown()
        cls._server.server_close()
        media_server.DATA, media_server.RATE_PER_MIN, media_server.MIN_FREE_BYTES = cls._saved
        cls._tmp.cleanup()

    def setUp(self):
        media_server._rate_hits.clear()
        media_server.RATE_PER_MIN = 2
        media_server.MIN_FREE_BYTES = 0
        for name in os.listdir(media_server.DATA):
            os.unlink(os.path.join(media_server.DATA, name))

    def _conn(self):
        return http.client.HTTPConnection("127.0.0.1", self.port, timeout=10)

    def _post(self, body):
        conn = self._conn()
        try:
            conn.request("POST", "/upload", body=body)
            resp = conn.getresponse()
            return resp.status, resp.read().decode("utf-8", "replace")
        finally:
            conn.close()

    def test_upload_ok(self):
        status, body = self._post(b"hello-media")
        self.assertEqual(status, 200)
        self.assertIn("/files/", body)
        name = body.rsplit("/", 1)[-1].strip()
        path = os.path.join(media_server.DATA, name)
        self.assertTrue(os.path.isfile(path))
        with open(path, "rb") as f:
            self.assertEqual(f.read(), b"hello-media")

    def test_file_download_has_nosniff(self):
        status, body = self._post(b"<html>not-a-page")
        self.assertEqual(status, 200)
        name = body.rsplit("/", 1)[-1].strip()
        conn = self._conn()
        try:
            conn.request("GET", "/files/" + name)
            resp = conn.getresponse()
            self.assertEqual(resp.status, 200)
            self.assertEqual(resp.getheader("X-Content-Type-Options"), "nosniff")
            self.assertEqual(resp.getheader("Content-Type"), "application/octet-stream")
            self.assertEqual(resp.read(), b"<html>not-a-page")
        finally:
            conn.close()

    def test_oversize_rejected_without_file(self):
        conn = self._conn()
        try:
            conn.putrequest("POST", "/upload")
            conn.putheader("Content-Length", str(media_server.MAX_SIZE + 1))
            conn.endheaders()
            resp = conn.getresponse()
            self.assertEqual(resp.status, 413)
            resp.read()
        finally:
            conn.close()
        self.assertEqual(os.listdir(media_server.DATA), [])

    def test_rate_limited(self):
        self.assertEqual(self._post(b"one")[0], 200)
        self.assertEqual(self._post(b"two")[0], 200)
        status, _ = self._post(b"three")
        self.assertEqual(status, 429)
        # Only the two admitted uploads were written.
        self.assertEqual(len(os.listdir(media_server.DATA)), 2)

    def test_quota_full_returns_507_and_writes_nothing(self):
        free = media_server._free_bytes(media_server.DATA)
        media_server.MIN_FREE_BYTES = free + 1  # no room for even 1 byte
        status, _ = self._post(b"x")
        self.assertEqual(status, 507)
        self.assertEqual(os.listdir(media_server.DATA), [])


if __name__ == "__main__":
    unittest.main()
