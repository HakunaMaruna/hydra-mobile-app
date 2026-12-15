"""Wire-format checks for TokenBot messages (no XMPP, no ejabberd needed).

Run:  python3 -m unittest server/tokenbot/test_tokenbot_format.py
"""
import base64
import importlib.util
import os
import sys
import tempfile
import unittest

from cryptography.hazmat.primitives.ciphers.aead import AESGCM

HERE = os.path.dirname(os.path.abspath(__file__))
spec = importlib.util.spec_from_file_location("tokenbot_mod", os.path.join(HERE, "tokenbot.py"))
tb = importlib.util.module_from_spec(spec)
sys.modules["tokenbot_mod"] = tb
spec.loader.exec_module(tb)

USER = "alice@localhost"
KEY = b"k" * 32


class FakeTokenBot(tb.TokenBot):
    def __init__(self):
        self.wire = []
        self._current_bare = None
        self._current_plain = False

    def __del__(self):  # slixmpp's __del__ expects a real connection object
        pass

    def send_plain(self, bare, text):
        self.wire.append(text)

    def shared_key(self, bare):
        return KEY

    def last_clear(self):
        wire = self.wire[-1]
        raw = base64.b64decode(wire[len("HGENC1:"):])
        return AESGCM(KEY).decrypt(raw[:12], raw[12:], None).decode("utf-8")


class TokenBotFormatTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        tb.BOTS_FILE = os.path.join(self.tmp.name, "bots.json")
        tb.BOTS_LOCK = tb.BOTS_FILE + ".lock"
        self.token = "TokEn-" + "z" * 37
        tb.save_json_atomic(tb.BOTS_FILE, {"echo_bot": {
            "owner": USER, "created": "2026-12-15T00:00:00+00:00",
            "token": self.token, "token_sha256": "h"}})
        self.bot = FakeTokenBot()

    def tearDown(self):
        self.tmp.cleanup()

    def test_show_token_is_a_copyable_code_span(self):
        self.bot.cmd_show(USER, ["/show", "echo_bot"])
        msg = self.bot.last_clear()
        self.assertIn("<code>%s</code>" % self.token, msg)
        self.assertNotIn("\n", msg)
        self.assertIn("<b>", msg)

    def test_plain_text_is_escaped(self):
        self.bot.send_text(USER, "Используйте /show <имя>\nготово")
        msg = self.bot.last_clear()
        self.assertIn("&lt;имя&gt;", msg)
        self.assertIn("<br>", msg)

    def test_bot_name_is_escaped_in_markup(self):
        self.assertEqual(tb.code("a<b"), "<code>a&lt;b</code>")


if __name__ == "__main__":
    unittest.main()
