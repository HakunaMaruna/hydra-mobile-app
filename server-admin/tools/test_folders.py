import email.message
import io
import json
import os
import tempfile
import unittest
from unittest.mock import patch

from hg_panel import folders


class FoldersStoreTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.patch = patch.object(folders, "FOLDERS_FILE", os.path.join(self.temp.name, "folders.json"))
        self.patch.start()

    def tearDown(self):
        self.patch.stop()
        self.temp.cleanup()

    def _folder(self, fid="work", name="Работа", **extra):
        f = {"id": fid, "name": name, "icon": "💼", "color": "#3b82f6",
             "includeTypes": ["direct", "group"], "unreadOnly": False,
             "includeArchived": False, "includeChats": [], "excludeChats": []}
        f.update(extra)
        return f

    def test_empty_account_snapshot(self):
        self.assertEqual({"folders": [], "rev": 0}, folders.get_folders("alice@localhost"))

    def test_save_get_roundtrip_preserves_order_and_normalizes(self):
        snap, err = folders.save_folders("alice@localhost", [
            self._folder("work", "Работа", color="#3b82f6"),
            self._folder("friends", "Друзья", includeChats=["Bob@Localhost"], icon=""),
        ], 0)
        self.assertIsNone(err)
        self.assertEqual(1, snap["rev"])
        got = folders.get_folders("alice@localhost")
        self.assertEqual(1, got["rev"])
        self.assertEqual(["work", "friends"], [f["id"] for f in got["folders"]])
        self.assertEqual("#3B82F6", got["folders"][0]["color"])
        self.assertEqual(["bob@localhost"], got["folders"][1]["includeChats"])

    def test_rev_conflict_returns_server_snapshot(self):
        folders.save_folders("alice@localhost", [self._folder()], 0)
        snap, err = folders.save_folders("alice@localhost", [self._folder("other", "Другое")], 0)
        self.assertEqual("conflict", err)
        self.assertEqual(1, snap["rev"])
        self.assertEqual(["work"], [f["id"] for f in snap["folders"]])

    def test_delete_all_keeps_rev_monotonic(self):
        folders.save_folders("alice@localhost", [self._folder()], 0)
        snap, err = folders.save_folders("alice@localhost", [], 1)
        self.assertIsNone(err)
        self.assertEqual([], snap["folders"])
        self.assertEqual(2, snap["rev"])
        # The revision must survive an empty list so a following push is not stale.
        self.assertEqual({"folders": [], "rev": 2}, folders.get_folders("alice@localhost"))
        again, err = folders.save_folders("alice@localhost", [self._folder("new", "Новая")], 2)
        self.assertIsNone(err)
        self.assertEqual(3, again["rev"])
        self.assertEqual(["new"], [f["id"] for f in folders.get_folders("alice@localhost")["folders"]])

    def test_missing_rev_and_bad_flags_rejected(self):
        self.assertEqual("bad_rev", folders.save_folders("alice@localhost", [self._folder()], None)[1])
        self.assertEqual("bad_flag", folders.save_folders(
            "alice@localhost", [self._folder(unreadOnly="false")], 0)[1])
        self.assertEqual("bad_flag", folders.save_folders(
            "alice@localhost", [self._folder(includeArchived=1)], 0)[1])

    def test_chat_list_limits_and_dedupe(self):
        many = ["u%d@localhost" % i for i in range(folders.MAX_CHATS_PER_LIST + 1)]
        self.assertEqual("too_many_chats", folders.save_folders(
            "alice@localhost", [self._folder(includeChats=many)], 0)[1])
        huge = ["u%d@localhost" % i for i in range(folders.MAX_CHATS_PER_LIST * 4 + 1)]
        self.assertEqual("too_many_chats", folders.save_folders(
            "alice@localhost", [self._folder(includeChats=huge)], 0)[1])
        ok = ["u1@localhost"] * 50
        snap, err = folders.save_folders("alice@localhost", [self._folder(includeChats=ok)], 0)
        self.assertIsNone(err)
        self.assertEqual(["u1@localhost"], snap["folders"][0]["includeChats"])

    def test_validation(self):
        bad_cases = [
            ([self._folder(id="bad id")], "bad_id"),
            ([self._folder(name="")], "bad_name"),
            ([self._folder(icon="x" * 40)], "bad_icon"),
            ([self._folder(color="red")], "bad_color"),
            ([self._folder(includeTypes=["channels"])], "bad_types"),
            ([self._folder(includeChats="bob@localhost")], "bad_chats"),
            ([self._folder(includeChats=["no-at"])], "bad_chat"),
            ([self._folder(), self._folder("work2", "работа")], "duplicate_name"),
            ([self._folder(), self._folder("work", "Другое")], "duplicate_id"),
            ("nope", "bad_folders"),
        ]
        for raw, expected in bad_cases:
            with self.subTest(expected=expected):
                snap, err = folders.save_folders("alice@localhost", raw, 0)
                self.assertEqual(expected, err)
                self.assertIsNone(snap)
        too_many = [self._folder("f%d" % i, "F%d" % i) for i in range(folders.MAX_FOLDERS + 1)]
        self.assertEqual("too_many_folders", folders.save_folders("alice@localhost", too_many, 0)[1])
        self.assertEqual("bad_owner", folders.save_folders("", [self._folder()], 0)[1])

    def test_accounts_are_isolated_and_file_is_private(self):
        folders.save_folders("alice@localhost", [self._folder()], 0)
        folders.save_folders("bob@localhost", [self._folder("b", "Боб")], 0)
        self.assertEqual(["work"], [f["id"] for f in folders.get_folders("alice@localhost")["folders"]])
        self.assertEqual(["b"], [f["id"] for f in folders.get_folders("bob@localhost")["folders"]])
        self.assertEqual(0o600, os.stat(folders.FOLDERS_FILE).st_mode & 0o777)

    def test_corrupt_file_recovers(self):
        with open(folders.FOLDERS_FILE, "w", encoding="utf-8") as f:
            f.write("{broken")
        self.assertEqual({"folders": [], "rev": 0}, folders.get_folders("alice@localhost"))
        snap, err = folders.save_folders("alice@localhost", [self._folder()], 0)
        self.assertIsNone(err)
        self.assertEqual(1, len(snap["folders"]))


class FoldersRouteTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        os.environ.setdefault("TICKETS_DB", os.path.join(self.temp.name, "tickets.db"))
        import api
        self.api = api
        self.patch = patch.object(folders, "FOLDERS_FILE", os.path.join(self.temp.name, "folders.json"))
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
            self.assertTrue(self.api.Handler._check_auth(h, "GET", "/api/me/folders"))
            self.assertTrue(self.api.Handler._check_auth(h, "POST", "/api/me/folders"))
            self.assertFalse(self.api.Handler._check_auth(h, "DELETE", "/api/me/folders"))

    def test_post_get_and_conflict(self):
        folder = {"id": "work", "name": "Работа", "icon": "💼", "color": "#3B82F6"}
        h = self._handler("/api/me/folders", {"folders": [folder], "rev": 0})
        self.api.Handler.do_POST(h)
        self.assertEqual(200, h._responses[-1][1])
        self.assertEqual(1, h._responses[-1][0]["rev"])
        h = self._handler("/api/me/folders")
        self.api.Handler.do_GET(h)
        self.assertEqual(1, h._responses[-1][0]["rev"])
        self.assertEqual("Работа", h._responses[-1][0]["folders"][0]["name"])
        h = self._handler("/api/me/folders", {"folders": [], "rev": 0})
        self.api.Handler.do_POST(h)
        self.assertEqual(409, h._responses[-1][1])
        self.assertEqual("conflict", h._responses[-1][0]["error"])
        h = self._handler("/api/me/folders", {"folders": "bad", "rev": 1})
        self.api.Handler.do_POST(h)
        self.assertEqual(400, h._responses[-1][1])


if __name__ == "__main__":
    unittest.main()
