import os
import sys
import tempfile
import unittest
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))
from hg_panel import mail_admin  # noqa: E402


class MailAdminTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.patches = [
            mock.patch.object(mail_admin, "VMAIL_BASE", os.path.join(self.tmp.name, "vmail")),
            mock.patch.object(mail_admin, "POSTFIX_MAP", os.path.join(self.tmp.name, "vmailbox")),
            mock.patch.object(mail_admin, "DOVECOT_USERS", os.path.join(self.tmp.name, "users")),
            mock.patch.object(mail_admin, "USERS_GROUP", ""),
            mock.patch.object(mail_admin, "_password_hash", side_effect=lambda pw: "{SHA512-CRYPT}$6$salt$" + str(len(pw))),
            mock.patch.object(mail_admin, "_postmap", side_effect=lambda: None),
            mock.patch.object(mail_admin, "_service_active", side_effect=lambda name: name in ("postfix", "dovecot")),
        ]
        for p in self.patches:
            p.start()
            self.addCleanup(p.stop)

    def test_create_list_set_password_delete(self):
        res, err = mail_admin.create_mailbox("Alice", "Secret123")
        self.assertIsNone(err)
        self.assertEqual(res["email"], "alice@hydrachat.online")
        self.assertTrue(os.path.isdir(os.path.join(mail_admin.VMAIL_BASE, "hydrachat.online", "alice", "Maildir", "cur")))
        data = mail_admin.list_mailboxes()
        self.assertEqual([m["email"] for m in data["mailboxes"]], ["alice@hydrachat.online"])
        res, err = mail_admin.create_mailbox("alice", "Secret123")
        self.assertEqual(err, "exists")
        res, err = mail_admin.set_password("alice@hydrachat.online", "Other12345")
        self.assertIsNone(err, err)
        self.assertEqual(res["email"], "alice@hydrachat.online")
        users = open(mail_admin.DOVECOT_USERS, encoding="utf-8").read()
        self.assertIn("{SHA512-CRYPT}$6$salt$10", users)
        self.assertIn("alice@hydrachat.online ", open(mail_admin.POSTFIX_MAP, encoding="utf-8").read())
        res, err = mail_admin.delete_mailbox("alice@hydrachat.online")
        self.assertIsNone(err)
        self.assertEqual(mail_admin.list_mailboxes()["mailboxes"], [])
        self.assertFalse(os.path.exists(os.path.join(mail_admin.VMAIL_BASE, "hydrachat.online", "alice")))

    def test_validation(self):
        for bad in ("", "bad space", "..", "no-reply", "a/b"):
            _, err = mail_admin.create_mailbox(bad, "Secret123")
            self.assertEqual(err, "bad_localpart", bad)
        _, err = mail_admin.create_mailbox("bob", "short")
        self.assertEqual(err, "weak_password")
        _, err = mail_admin.create_mailbox("bob", "onlyletters")
        self.assertEqual(err, "weak_password")
        _, err = mail_admin.set_password("missing", "Secret123")
        self.assertEqual(err, "not_found")
        _, err = mail_admin.delete_mailbox("missing")
        self.assertEqual(err, "not_found")
        _, err = mail_admin.set_password("bob", "Secret123")
        self.assertEqual(err, "not_found")

    def test_status(self):
        mail_admin.create_mailbox("bob", "Secret123")
        st = mail_admin.status()
        self.assertTrue(st["postfix"])
        self.assertTrue(st["dovecot"])
        self.assertEqual(st["mailboxCount"], 1)
        self.assertEqual(st["domain"], "hydrachat.online")


if __name__ == "__main__":
    unittest.main()
