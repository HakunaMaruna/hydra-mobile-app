"""Тесты модерации ботов BotFather (hg_panel.bot_moderation).

Прогон: cd server-admin && PYTHONDONTWRITEBYTECODE=1 PYTHONPATH=. \
        python3 tools/test_bot_moderation.py
"""
import json
import os
import tempfile
import unittest
from unittest import mock

import hg_panel  # noqa: F401

from hg_panel import bot_moderation, botfather_api, catalog, core, public_api, submissions


class BotModerationTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        d = self.tmp.name
        self._saved = []

        def patch(module, name, value):
            self._saved.append((module, name, getattr(module, name)))
            setattr(module, name, value)

        bots_file = os.path.join(d, "bots.json")
        patch(botfather_api, "BOTS_FILE", bots_file)
        patch(botfather_api, "BOTS_LOCK", bots_file + ".lock")
        patch(core, "BOTS_FILE", bots_file)
        _bs = getattr(botfather_api, "botsecrets", None)
        if _bs is not None:
            patch(_bs, "SECRETS_FILE", os.path.join(d, "secrets.json"))
            patch(_bs, "MASTER_KEY_FILE", os.path.join(d, "master.key"))
            patch(_bs, "LOCK_FILE", os.path.join(d, "secrets.json.lock"))
        patch(botfather_api, "_sync_dns", lambda name, delete=False: None)
        patch(botfather_api, "registered_users", lambda: [])
        patch(submissions, "MODERATION_LOG_FILE", os.path.join(d, "moderation_log.json"))
        patch(catalog, "CATALOG_ITEMS_FILE", os.path.join(d, "items.json"))
        with open(bots_file, "w", encoding="utf-8") as f:
            json.dump({}, f)

    def tearDown(self):
        for module, name, value in reversed(self._saved):
            setattr(module, name, value)

    def _create(self, owner="a@localhost", name="tester_bot"):
        with mock.patch.object(botfather_api, "ej_secret_result",
                               side_effect=lambda args, secret, timeout=8: ("", "", 0)):
            res, err = botfather_api.create_bot(owner, name, "desc")
        self.assertIsNone(err)
        return res

    def test_new_bot_is_pending_and_hidden(self):
        self._create()
        view = botfather_api.list_bots("a@localhost")["bots"][0]
        self.assertEqual("pending", view["moderation_status"])
        self.assertFalse(view["public"])
        # Владелец не может включить публичность до одобрения.
        self.assertEqual((None, "moderation_pending"),
                         botfather_api.update_bot("a@localhost", "tester_bot", {"public": True}))
        self.assertEqual([], [b["name"] for b in public_api.public_bots()["bots"] if b["name"] != "botfather_bot"])
        self.assertEqual(1, bot_moderation.metrics()["pending"])

    def test_approve_allows_publication(self):
        self._create()
        entry, err = bot_moderation.approve("root", "tester_bot", "ok")
        self.assertIsNone(err)
        self.assertEqual("approved", entry["moderation_status"])
        view, err = botfather_api.update_bot("a@localhost", "tester_bot", {"public": True})
        self.assertIsNone(err)
        self.assertTrue(view["public"])
        names = [b["name"] for b in public_api.public_bots()["bots"]]
        self.assertIn("tester_bot", names)
        self.assertEqual(0, bot_moderation.metrics()["pending"])

    def test_reject_requires_note_and_hides(self):
        self._create()
        self.assertEqual((None, "note_required"), bot_moderation.reject("root", "tester_bot", "  "))
        entry, err = bot_moderation.reject("root", "tester_bot", "spam")
        self.assertIsNone(err)
        self.assertEqual("rejected", entry["moderation_status"])
        self.assertFalse(entry["public"])
        self.assertEqual((None, "moderation_rejected"),
                         botfather_api.update_bot("a@localhost", "tester_bot", {"public": True}))
        # Повторное решение по уже рассмотренному боту запрещено.
        self.assertEqual((None, "bad_status"), bot_moderation.approve("root", "tester_bot", ""))

    def test_approved_bot_can_be_revoked(self):
        self._create(name="revoke_bot")
        bot_moderation.approve("root", "revoke_bot", "")
        v, err = botfather_api.update_bot("a@localhost", "revoke_bot", {"public": True})
        self.assertIsNone(err)
        self.assertTrue(v["public"])
        entry, err = bot_moderation.reject("root", "revoke_bot", "нарушение")
        self.assertIsNone(err)
        self.assertEqual("rejected", entry["moderation_status"])
        self.assertFalse(entry["public"])
        self.assertNotIn("revoke_bot", [b["name"] for b in public_api.public_bots()["bots"]])

    def test_legacy_bot_without_status_is_approved(self):
        with open(botfather_api.BOTS_FILE, "w", encoding="utf-8") as f:
            json.dump({"old_bot": {"owner": "a@localhost", "public": True,
                                   "created": "2026-01-01T00:00:00Z"}}, f)
        names = [b["name"] for b in public_api.public_bots()["bots"]]
        self.assertIn("old_bot", names)
        self.assertEqual("approved", bot_moderation.get_bot("old_bot")[0]["moderation_status"])

    def test_list_filters_and_metrics(self):
        self._create(name="one_bot")
        self._create(name="two_bot")
        bot_moderation.approve("root", "one_bot", "")
        data = bot_moderation.list_bots(status="pending")
        self.assertEqual(["two_bot"], [e["name"] for e in data["entries"]])
        self.assertEqual({"pending": 1, "approved": 1, "rejected": 0}, data["counts"])
        q = bot_moderation.list_bots(status="all", q="two")
        self.assertEqual(1, q["total"])


if __name__ == "__main__":
    unittest.main()
