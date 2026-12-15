"""Tests for SupportBot first-start behaviour (no XMPP connection needed).

Run:  python3 -m unittest server/supportbot/test_supportbot_start.py
"""
import importlib.util
import os
import sys
import tempfile
import unittest
from datetime import datetime, timedelta, timezone

HERE = os.path.dirname(os.path.abspath(__file__))
spec = importlib.util.spec_from_file_location(
    "supportbot_mod", os.path.join(HERE, "supportbot.py"))
sb = importlib.util.module_from_spec(spec)
sys.modules["supportbot_mod"] = sb
spec.loader.exec_module(sb)

USER = "alice@localhost"


class SupportStartTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.bot = object.__new__(sb.SupportBot)
        self.bot.store = sb.TicketStore(os.path.join(self.tmp.name, "state.json"))
        self.sent = []
        self.notified = []
        self.bot.send_text = lambda bare, text: self.sent.append((bare, text))
        self.bot.notify_admins = lambda text, exclude=None: self.notified.append(text)

    def tearDown(self):
        self.tmp.cleanup()

    def _tickets(self):
        return self.bot.store.state["tickets"]

    def test_start_shows_welcome_without_creating_ticket(self):
        self.bot.handle_user(USER, "/start", False)
        self.assertEqual(self._tickets(), {})
        self.assertEqual(self.notified, [])
        text = "\n".join(t for _bare, t in self.sent)
        self.assertIn("Здравствуйте! Это поддержка Hydra.", text)
        self.assertIn("прикрепите фото либо документ", text)
        self.assertIn("/close", text)
        self.assertNotIn("Тикет #", text)

    def test_help_and_unknown_command_do_not_create_ticket(self):
        self.bot.handle_user(USER, "/help", False)
        self.bot.handle_user(USER, "/ping", False)
        self.assertEqual(self._tickets(), {})
        self.assertEqual(self.notified, [])
        text = "\n".join(t for _bare, t in self.sent)
        self.assertIn("Здравствуйте! Это поддержка Hydra.", text)
        self.assertIn("Неизвестная команда.", text)

    def test_first_real_message_creates_ticket(self):
        self.bot.handle_user(USER, "Не работает вход", False)
        self.assertEqual(len(self._tickets()), 1)
        self.assertEqual(len(self.notified), 1)
        self.assertIn("Тикет #1000 от @alice", self.notified[0])
        text = "\n".join(t for _bare, t in self.sent)
        self.assertIn("Тикет #1000 принят.", text)

    def test_attachment_message_creates_ticket(self):
        self.bot.handle_user(USER, "", True)
        self.assertEqual(len(self._tickets()), 1)
        self.assertIn("[вложение]", self.notified[0])


    def test_admin_start_shows_welcome_not_bare_usage(self):
        # Regression: an admin account (alice is in SUPPORT_ADMINS) pressing
        # /start used to get only the operator usage dump.
        self.bot.handle_admin(USER, "/start", False)
        self.assertEqual(self._tickets(), {})
        text = "\n".join(t for _bare, t in self.sent)
        self.assertIn("Здравствуйте! Это поддержка Hydra.", text)
        self.assertIn("прикрепите фото либо документ", text)
        self.assertIn("номер_тикета close", text)
        self.assertNotIn("<id", text)

    def test_admin_plain_text_still_shows_usage(self):
        self.bot.handle_admin(USER, "привет", False)
        text = "\n".join(t for _bare, t in self.sent)
        self.assertIn("Чтобы ответить пользователю", text)
        self.assertNotIn("Здравствуйте!", text)

    def test_closed_ticket_pruned_after_retention_open_kept(self):
        # Audit #17: closed tickets hold plaintext history; after the
        # retention window they must be dropped, open/fresh ones kept.
        old = (datetime.now(timezone.utc) - timedelta(days=100)).isoformat()
        now = datetime.now(timezone.utc).isoformat()

        def ticket(tid, status, upd):
            return {"id": tid, "owner": USER, "status": status,
                    "created": upd, "updated": upd,
                    "messages": [{"from": USER, "text": "x", "ts": upd,
                                  "attachment": False}]}

        self.bot.store.state["tickets"] = {
            "900001": ticket(900001, "closed", old),
            "900002": ticket(900002, "open", old),
            "900003": ticket(900003, "closed", now),
        }
        self.bot.store.save_locked()
        remaining = self.bot.store.state["tickets"]
        self.assertNotIn("900001", remaining)
        self.assertIn("900002", remaining)
        self.assertIn("900003", remaining)


if __name__ == "__main__":
    unittest.main()
