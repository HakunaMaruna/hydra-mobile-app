import email.message
import io
import json
import os
import tempfile
import unittest
from unittest.mock import patch

from hg_panel import pins


class PinsTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.patch = patch.object(pins, "PINS_FILE", os.path.join(self.temp.name, "pinned_msgs.json"))
        self.patch.start()

    def tearDown(self):
        self.patch.stop()
        self.temp.cleanup()

    def test_set_get_preserves_order_and_dedupes(self):
        ids, err = pins.set_pins("alice@localhost", "Bob@Localhost", ["m1", "m2", "m1"])
        self.assertIsNone(err)
        self.assertEqual(["m1", "m2"], ids)
        self.assertEqual({"bob@localhost": ["m1", "m2"]}, pins.get_pins("alice@localhost"))

    def test_pin_unpin_clear_and_replace(self):
        self.assertEqual((["a"], None), pins.apply_pin_op("alice@localhost", "bob@localhost", "pin", "a"))
        self.assertEqual((["a", "b"], None), pins.apply_pin_op("alice@localhost", "bob@localhost", "pin", "b"))
        # Pinning an existing id moves it to the newest position.
        self.assertEqual((["b", "a"], None), pins.apply_pin_op("alice@localhost", "bob@localhost", "pin", "a"))
        self.assertEqual((["a"], None), pins.apply_pin_op("alice@localhost", "bob@localhost", "unpin", "b"))
        self.assertEqual((["x"], None), pins.set_pins("alice@localhost", "bob@localhost", ["x"]))
        self.assertEqual(([], None), pins.apply_pin_op("alice@localhost", "bob@localhost", "clear"))
        self.assertEqual({}, pins.get_pins("alice@localhost"))

    def test_accounts_and_peers_are_isolated(self):
        pins.set_pins("alice@localhost", "bob@localhost", ["m1"])
        pins.set_pins("alice@localhost", "carol@localhost", ["m2"])
        pins.set_pins("bob@localhost", "bob@localhost", ["m3"])
        self.assertEqual({"bob@localhost": ["m1"], "carol@localhost": ["m2"]},
                         pins.get_pins("alice@localhost"))
        self.assertEqual({"bob@localhost": ["m3"]}, pins.get_pins("bob@localhost"))

    def test_validation_and_limits(self):
        self.assertEqual((None, "bad_peer"), pins.set_pins("alice@localhost", "no-at", ["m1"]))
        self.assertEqual((None, "bad_id"), pins.set_pins("alice@localhost", "bob@localhost", [""]))
        self.assertEqual((None, "bad_id"), pins.set_pins("alice@localhost", "bob@localhost", ["x\n"]))
        self.assertEqual((None, "bad_ids"), pins.set_pins("alice@localhost", "bob@localhost", "m1"))
        self.assertEqual((None, "bad_owner"), pins.set_pins("", "bob@localhost", ["m1"]))
        too_many = ["m%d" % i for i in range(pins.MAX_PINS_PER_PEER + 1)]
        self.assertEqual((None, "too_many_pins"), pins.set_pins("alice@localhost", "bob@localhost", too_many))
        self.assertEqual((None, "bad_action"), pins.apply_pin_op("alice@localhost", "bob@localhost", "drop", "a"))

    def test_persists_across_instances_and_survives_corrupt_file(self):
        pins.set_pins("alice@localhost", "bob@localhost", ["m1"])
        with open(pins.PINS_FILE, "r", encoding="utf-8") as f:
            self.assertIn("m1", f.read())
        with open(pins.PINS_FILE, "w", encoding="utf-8") as f:
            f.write("{broken")
        self.assertEqual({}, pins.get_pins("alice@localhost"))
        self.assertIsNone(pins.set_pins("alice@localhost", "bob@localhost", ["m2"])[1])
        self.assertEqual({"bob@localhost": ["m2"]}, pins.get_pins("alice@localhost"))


class PinsRouteTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        os.environ.setdefault("TICKETS_DB", os.path.join(self.temp.name, "tickets.db"))
        import api
        self.api = api
        self.patch = patch.object(pins, "PINS_FILE", os.path.join(self.temp.name, "pinned_msgs.json"))
        self.patch.start()

    def tearDown(self):
        self.patch.stop()
        self.temp.cleanup()

    def _handler(self, path, body=None):
        h = self.api.Handler.__new__(self.api.Handler)
        h.path = path
        h.headers = email.message.Message()
        h.client_address = ("127.0.0.1", 5555)
        h._responses = []
        raw = json.dumps(body).encode() if body is not None else b""
        h.rfile = io.BytesIO(raw)
        h.wfile = io.BytesIO()
        if body is not None:
            h.headers["Content-Length"] = str(len(raw))
        h.send_json = lambda obj, code=200: h._responses.append((obj, code))
        h.audit = lambda *a, **k: None
        h._check_auth = lambda method, p, body=None: True
        h._me_user_bare = lambda: "alice@localhost"
        return h

    def test_allowlist_requires_own_credentials(self):
        h = self.api.Handler.__new__(self.api.Handler)
        h.headers = email.message.Message()
        h.client_address = ("127.0.0.1", 5555)
        h.send_json = lambda obj, code=200: None
        with patch.object(self.api.Handler, "_auth_session", return_value=("", None)):
            self.assertTrue(self.api.Handler._check_auth(h, "GET", "/api/me/pins"))
            self.assertTrue(self.api.Handler._check_auth(h, "POST", "/api/me/pins"))
            self.assertFalse(self.api.Handler._check_auth(h, "DELETE", "/api/me/pins"))

    def test_post_and_get_roundtrip(self):
        h = self._handler("/api/me/pins", {"peer": "Bob@Localhost", "ids": ["m1", "m2"]})
        self.api.Handler.do_POST(h)
        self.assertEqual(200, h._responses[-1][1])
        self.assertEqual(["m1", "m2"], h._responses[-1][0]["ids"])
        h = self._handler("/api/me/pins")
        self.api.Handler.do_GET(h)
        self.assertEqual({"bob@localhost": ["m1", "m2"]}, h._responses[-1][0]["pins"])
        h = self._handler("/api/me/pins", {"peer": "bob@localhost", "action": "unpin", "id": "m1"})
        self.api.Handler.do_POST(h)
        self.assertEqual(["m2"], h._responses[-1][0]["ids"])
        h = self._handler("/api/me/pins", {"peer": "bob@localhost", "action": "clear"})
        self.api.Handler.do_POST(h)
        self.assertEqual([], h._responses[-1][0]["ids"])
        h = self._handler("/api/me/pins", {"peer": "bob@localhost", "ids": "nope"})
        self.api.Handler.do_POST(h)
        self.assertEqual(400, h._responses[-1][1])


if __name__ == "__main__":
    unittest.main()
