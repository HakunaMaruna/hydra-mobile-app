import io
import os
import tempfile
import unittest
from unittest.mock import patch

from hg_panel import public_api


class _FakeFile(io.BytesIO):
    """Minimal stand-in for the file object public_bot_avatar opens."""

    def __enter__(self):
        return self

    def __exit__(self, *exc):
        self.close()
        return False


class PublicBotPrivacyTest(unittest.TestCase):
    """A private bot must not be reachable by guessing its name."""

    def setUp(self):
        self.bots = {
            "echo_bot": {"owner": "alice@localhost", "public": True},
            "secret_bot": {"owner": "alice@localhost", "public": False},
            "legacy_bot": {"owner": "alice@localhost"},  # no "public" key
            "support": {"owner": "system"},
            "botfather": {"owner": "system", "public": True},
            "botfather_bot": {"owner": "system", "public": True},
        }
        self.opened = []

    def _avatar(self, name):
        """Run public_bot_avatar against an in-memory avatar directory."""
        self.opened = []

        def opener(path, mode="rb"):
            self.opened.append(path)
            if path.startswith(public_api.BOT_AVATARS_DIR + os.sep):
                return _FakeFile(b"PNG:" + os.path.basename(path).encode())
            raise FileNotFoundError(path)

        with patch.object(public_api, "bots_load", return_value=self.bots):
            with patch("builtins.open", opener):
                return public_api.public_bot_avatar(name)

    def test_public_bot_avatar_is_served(self):
        got = self._avatar("echo_bot")
        self.assertIsNotNone(got)
        data, ctype = got
        self.assertTrue(data.startswith(b"PNG:"))
        self.assertEqual("image/png", ctype)

    def test_private_bot_avatar_is_hidden(self):
        got = self._avatar("secret_bot")
        self.assertIsNone(got, "an unpublished bot must look like it does not exist")
        self.assertEqual([], self.opened, "no file may be opened for a private bot")

    def test_legacy_record_without_public_key_is_hidden(self):
        # Fail-closed: a record without an explicit publish is private.
        self.assertIsNone(self._avatar("legacy_bot"))

    def test_system_bots_are_always_served(self):
        for name in ("support", "botfather", "botfather_bot"):
            self.assertIsNotNone(self._avatar(name), name + " is a system bot and stays public")

    def test_unknown_bot_avatar_is_hidden(self):
        self.assertIsNone(self._avatar("nobody_bot"))

    def test_invalid_name_is_rejected_before_any_lookup(self):
        for name in ("../etc/passwd", "a b", "", None, "x" * 40):
            with patch.object(public_api, "bots_load",
                              side_effect=AssertionError("must not load bots for " + repr(name))):
                self.assertIsNone(public_api.public_bot_avatar(name),
                                  "invalid name reached the catalog: " + repr(name))


class PublicBotRateLimitTest(unittest.TestCase):
    """The single-bot endpoints get their own bucket, not the 300/min one."""

    def setUp(self):
        public_api._pub_rate.clear()

    def tearDown(self):
        public_api._pub_rate.clear()

    def test_entry_endpoint_allows_a_screen_then_limits(self):
        ip = "203.0.113.7"
        allowed = sum(1 for _ in range(200)
                      if public_api._rate_hit("public_bot_entry", ip, 120, 60))
        self.assertEqual(120, allowed, "metadata requests must be capped at 120/min")

    def test_avatar_endpoint_is_stricter_than_the_catalog(self):
        ip = "203.0.113.8"
        avatar = sum(1 for _ in range(100)
                     if public_api._rate_hit("public_bot_avatar", ip, 60, 60))
        self.assertEqual(60, avatar, "avatar enumeration must be capped at 60/min")

    def test_buckets_are_per_ip_and_independent(self):
        self.assertTrue(public_api._rate_hit("public_bot_avatar", "198.51.100.1", 1, 60))
        self.assertFalse(public_api._rate_hit("public_bot_avatar", "198.51.100.1", 1, 60))
        # Another client is unaffected by the first one's burst.
        self.assertTrue(public_api._rate_hit("public_bot_avatar", "198.51.100.2", 1, 60))
        # A different bucket for the same client is also unaffected.
        self.assertTrue(public_api._rate_hit("public_bot_entry", "198.51.100.1", 1, 60))


if __name__ == "__main__":
    unittest.main()
