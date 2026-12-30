"""Tests for the virtual bot layer in hg_panel.catalog.

Public bots (/api/public/bots) must appear in /api/v1/catalog next to
mini-apps with type="bot", support detail/rating/comments/favourites, and
never be persisted into catalog_items.json.
"""
import json
import os
import tempfile
import unittest
from unittest.mock import patch

from hg_panel import catalog, public_api


class CatalogBotsTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        d = self.tmp.name
        self._saved = []

        def patch_attr(module, name, value):
            self._saved.append((module, name, getattr(module, name)))
            setattr(module, name, value)

        patch_attr(catalog, "LANDING_CATALOG_JSON", os.path.join(d, "no_landing.json"))
        for name, fname in (("CATALOG_ITEMS_FILE", "items.json"),
                            ("CATALOG_STATS_FILE", "stats.json"),
                            ("CATALOG_RATINGS_FILE", "ratings.json"),
                            ("CATALOG_COMMENTS_FILE", "comments.json"),
                            ("CATALOG_USER_ITEMS_FILE", "user_items.json"),
                            ("CATALOG_REPORTS_FILE", "reports.json"),
                            ("CATALOG_CATEGORIES_FILE", "categories.json")):
            patch_attr(catalog, name, os.path.join(d, fname))
        patch_attr(public_api, "BOT_FAVORITES_FILE", os.path.join(d, "bot_favorites.json"))
        patch_attr(public_api, "BOT_AVATARS_DIR", os.path.join(d, "avatars"))
        self.bots = {
            "echo_bot": {"owner": "alice@localhost", "public": True,
                         "displayName": "Эхо", "description": "Повторяет сообщения"},
            "secret_bot": {"owner": "alice@localhost", "public": False},
            "botfather_bot": {"owner": "system", "public": True, "featured": True},
        }
        self._bots_load_patch = patch.object(public_api, "bots_load",
                                             side_effect=lambda: dict(self.bots))
        self._bots_load_patch.start()
        self.addCleanup(self._bots_load_patch.stop)
        catalog._ITEMS_CACHE = None

    def tearDown(self):
        for module, name, value in reversed(self._saved):
            setattr(module, name, value)
        catalog._ITEMS_CACHE = None

    def test_public_bots_listed_with_type_bot_and_private_hidden(self):
        res = catalog.catalog_list()
        ids = [i["id"] for i in res["items"]]
        self.assertIn("echo_bot", ids)
        # botfather_bot выведен из каталога: его функции выполняет botfather_app.
        self.assertNotIn("botfather_bot", ids)
        self.assertNotIn("secret_bot", ids)
        echo = [i for i in res["items"] if i["id"] == "echo_bot"][0]
        self.assertEqual("bot", echo["type"])
        self.assertEqual("Эхо", echo["title"])
        self.assertEqual("alice@localhost", echo["owner"])

        only_bots = catalog.catalog_list(item_type="bot")
        self.assertEqual(1, only_bots["total"])
        self.assertEqual(0, catalog.catalog_list(item_type="miniapp")["total"])

    def test_bot_detail_rating_and_comment_work(self):
        detail = catalog.catalog_get("echo_bot", "alice@localhost")
        self.assertIsNotNone(detail)
        self.assertEqual("bot", detail["item"]["type"])
        self.assertEqual("Повторяет сообщения", detail["item"]["description"])

        rating, err = catalog.catalog_rating("echo_bot", "alice@localhost", 5)
        self.assertIsNone(err)
        self.assertEqual(5, rating["score"])
        self.assertEqual(1, rating["rating_count"])

        comment, err = catalog.catalog_add_comment(
            "echo_bot", "alice@localhost", "alice", "Отличный бот", 5)
        self.assertIsNone(err)
        self.assertEqual("pending", comment["status"])

        detail = catalog.catalog_get("echo_bot", "alice@localhost")
        self.assertEqual(5, detail["viewer"]["my_rating"])
        self.assertEqual(0, detail["comments_total"], "pending comment is not public")
        self.assertIsNone(catalog.catalog_get("secret_bot"))

    def test_bots_are_not_persisted_into_items_json(self):
        catalog.catalog_list()
        catalog.catalog_get("echo_bot", "alice@localhost")
        catalog.catalog_rating("echo_bot", "alice@localhost", 4)
        catalog.catalog_add_comment("echo_bot", "alice@localhost", "alice", "ok")
        catalog.catalog_report("echo_bot", "alice@localhost", "spam")
        catalog.catalog_install("alice@localhost", "echo_bot")

        stored = catalog._load_json(catalog.CATALOG_ITEMS_FILE)
        self.assertTrue(not stored or "echo_bot" not in stored)
        self.assertTrue(not stored or "botfather_bot" not in stored)

    def test_report_on_bot_is_recorded_without_auto_hide(self):
        catalog.REPORT_HIDE_THRESHOLD = 1
        res, err = catalog.catalog_report("echo_bot", "alice@localhost", "spam")
        self.assertIsNone(err)
        self.assertFalse(res["auto_hidden"])
        self.assertIsNotNone(catalog.catalog_get("echo_bot"))

    def test_favourite_marks_bot_installed_for_viewer(self):
        public_api.bot_favorite_set("alice@localhost", "echo_bot", True)
        detail = catalog.catalog_get("echo_bot", "alice@localhost")
        self.assertTrue(detail["viewer"]["installed"])
        self.assertFalse(detail["viewer"]["can_install"])

        listed = catalog.catalog_list(installed_for="alice@localhost")
        self.assertEqual(["echo_bot"], [i["id"] for i in listed["items"]])
        self.assertTrue(listed["items"][0]["viewer"]["installed"])

    def test_avatar_url_built_when_file_exists(self):
        avatars = os.path.join(self.tmp.name, "avatars")
        os.makedirs(avatars, exist_ok=True)
        with open(os.path.join(avatars, "echo_bot.png"), "wb") as f:
            f.write(b"PNG")
        items = catalog._public_bot_items()
        self.assertEqual("https://hydrachat.online/api/public/bots/echo_bot/avatar",
                         items["echo_bot"]["photo"])


if __name__ == "__main__":
    unittest.main()
