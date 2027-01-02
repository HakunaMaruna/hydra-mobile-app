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

    def _fav(self, fid="f1", peer="bob@localhost", title="Боб", preview="привет", ts=1700000000):
        return {"id": fid, "peer": peer, "title": title, "preview": preview, "ts": ts}

    def test_empty_account_snapshot(self):
        self.assertEqual({"folders": [], "rev": 0, "deleted": [], "archive": [], "favorites": []},
                         folders.get_folders("alice@localhost"))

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
        self.assertEqual({"folders": [], "rev": 2, "deleted": [], "archive": [], "favorites": []},
                         folders.get_folders("alice@localhost"))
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
        self.assertEqual({"folders": [], "rev": 0, "deleted": [], "archive": [], "favorites": []},
                         folders.get_folders("alice@localhost"))
        snap, err = folders.save_folders("alice@localhost", [self._folder()], 0)
        self.assertIsNone(err)
        self.assertEqual(1, len(snap["folders"]))

    def test_legacy_entry_without_extras_reads_empty(self):
        with open(folders.FOLDERS_FILE, "w", encoding="utf-8") as f:
            json.dump({"alice@localhost": {"rev": 3, "folders": [self._folder()]}}, f)
        self.assertEqual({"folders": ["work"], "rev": 3, "deleted": [], "archive": [], "favorites": []},
                         {k: ([x["id"] for x in v] if k == "folders" else v)
                          for k, v in folders.get_folders("alice@localhost").items()})

    def test_tombstone_removes_folder_and_blocks_resurrection_in_same_push(self):
        folders.save_folders("alice@localhost", [
            self._folder("work", "Работа"), self._folder("friends", "Друзья")], 0)
        # A stale client still sends "work" while also reporting it as deleted.
        snap, err = folders.save_folders(
            "alice@localhost", [self._folder("work", "Работа"), self._folder("new", "Новое")], 1,
            deleted=["work"])
        self.assertIsNone(err)
        self.assertEqual(2, snap["rev"])
        self.assertEqual(["new"], [f["id"] for f in snap["folders"]])
        self.assertEqual(["work"], snap["deleted"])
        got = folders.get_folders("alice@localhost")
        self.assertEqual(["new"], [f["id"] for f in got["folders"]])
        self.assertEqual(["work"], got["deleted"])
        with open(folders.FOLDERS_FILE, encoding="utf-8") as f:
            stored = json.load(f)["alice@localhost"]
        self.assertEqual({"work": 2}, stored["deleted"])

    def test_tombstone_cleared_when_folder_present_and_refreshed_on_repeat(self):
        folders.save_folders("alice@localhost", [self._folder("work", "Работа")], 0)
        snap, _ = folders.save_folders("alice@localhost", [], 1, deleted=["work"])
        self.assertEqual(["work"], snap["deleted"])
        # A repeated delete refreshes the tombstone revision.
        snap, _ = folders.save_folders("alice@localhost", [], 2, deleted=["work"])
        self.assertEqual(3, snap["rev"])
        self.assertEqual(["work"], snap["deleted"])
        with open(folders.FOLDERS_FILE, encoding="utf-8") as f:
            self.assertEqual({"work": 3}, json.load(f)["alice@localhost"]["deleted"])
        # An explicit folder push re-creates it and drops the tombstone.
        snap, err = folders.save_folders("alice@localhost", [self._folder("work", "Работа")], 3)
        self.assertIsNone(err)
        self.assertEqual(["work"], [f["id"] for f in snap["folders"]])
        self.assertEqual([], snap["deleted"])

    def test_tombstones_pruned_after_ttl(self):
        folders.save_folders("alice@localhost", [self._folder("work", "Работа")], 0)
        snap, _ = folders.save_folders("alice@localhost", [], 1, deleted=["work"])
        self.assertEqual(["work"], snap["deleted"])
        rev = snap["rev"]
        for i in range(folders.TOMBSTONE_TTL_REVS):
            snap, err = folders.save_folders("alice@localhost", [], rev)
            self.assertIsNone(err)
            rev = snap["rev"]
            self.assertEqual(["work"], snap["deleted"])
        # One more revision puts the tombstone beyond the TTL window.
        snap, err = folders.save_folders("alice@localhost", [], rev)
        self.assertIsNone(err)
        self.assertEqual([], snap["deleted"])
        self.assertEqual([], folders.get_folders("alice@localhost")["deleted"])

    def test_deleted_validation(self):
        self.assertEqual("bad_deleted", folders.save_folders(
            "alice@localhost", [], 0, deleted="work")[1])
        self.assertEqual("bad_deleted_id", folders.save_folders(
            "alice@localhost", [], 0, deleted=["bad id"])[1])
        self.assertEqual("bad_deleted_id", folders.save_folders(
            "alice@localhost", [], 0, deleted=[123])[1])
        too_many = ["f%d" % i for i in range(folders.MAX_DELETED_IDS + 1)]
        self.assertEqual("too_many_deleted", folders.save_folders(
            "alice@localhost", [], 0, deleted=too_many)[1])

    def test_archive_roundtrip_and_keep_clear(self):
        snap, err = folders.save_folders(
            "alice@localhost", [], 0, archive=["Bob@Localhost", "bob@localhost", "carol@localhost"])
        self.assertIsNone(err)
        self.assertEqual(["bob@localhost", "carol@localhost"], snap["archive"])
        self.assertEqual(["bob@localhost", "carol@localhost"],
                         folders.get_folders("alice@localhost")["archive"])
        # Omitting the field keeps the stored archive.
        snap, err = folders.save_folders("alice@localhost", [self._folder()], 1)
        self.assertIsNone(err)
        self.assertEqual(["bob@localhost", "carol@localhost"], snap["archive"])
        # An empty array clears it.
        snap, err = folders.save_folders("alice@localhost", [self._folder()], 2, archive=[])
        self.assertIsNone(err)
        self.assertEqual([], snap["archive"])
        self.assertEqual([], folders.get_folders("alice@localhost")["archive"])

    def test_archive_validation_and_limit(self):
        self.assertEqual("bad_archive", folders.save_folders(
            "alice@localhost", [], 0, archive="bob@localhost")[1])
        self.assertEqual("bad_archive_peer", folders.save_folders(
            "alice@localhost", [], 0, archive=["no-at"])[1])
        many = ["u%d@localhost" % i for i in range(folders.MAX_ARCHIVE + 1)]
        self.assertEqual("too_many_archive", folders.save_folders(
            "alice@localhost", [], 0, archive=many)[1])
        huge = ["u%d@localhost" % i for i in range(folders.MAX_ARCHIVE * 4 + 1)]
        self.assertEqual("too_many_archive", folders.save_folders(
            "alice@localhost", [], 0, archive=huge)[1])
        deduped = ["u1@localhost"] * 20
        snap, err = folders.save_folders("alice@localhost", [], 0, archive=deduped)
        self.assertIsNone(err)
        self.assertEqual(["u1@localhost"], snap["archive"])

    def test_favorites_roundtrip_and_keep_clear(self):
        favs = [self._fav(), self._fav("f2", peer="Carol@Localhost", title="", preview="")]
        snap, err = folders.save_folders("alice@localhost", [], 0, favorites=favs)
        self.assertIsNone(err)
        self.assertEqual(2, len(snap["favorites"]))
        self.assertEqual("carol@localhost", snap["favorites"][1]["peer"])
        self.assertEqual({"id": "f1", "peer": "bob@localhost", "title": "Боб",
                          "preview": "привет", "ts": 1700000000}, snap["favorites"][0])
        # Omitting the field keeps the stored favorites.
        snap, err = folders.save_folders("alice@localhost", [self._folder()], 1)
        self.assertIsNone(err)
        self.assertEqual(2, len(snap["favorites"]))
        # An empty array clears them.
        snap, err = folders.save_folders("alice@localhost", [self._folder()], 2, favorites=[])
        self.assertIsNone(err)
        self.assertEqual([], snap["favorites"])
        self.assertEqual([], folders.get_folders("alice@localhost")["favorites"])

    def test_favorites_validation_and_limit(self):
        bad_cases = [
            ([self._fav(fid="")], "bad_favorite"),
            ([self._fav(fid="x" * (folders.MAX_FAVORITE_ID_LEN + 1))], "bad_favorite"),
            ([self._fav(fid="a\nb")], "bad_favorite"),
            ([self._fav(peer="no-at")], "bad_favorite"),
            ([self._fav(title="t" * (folders.MAX_FAVORITE_TITLE_LEN + 1))], "bad_favorite"),
            ([self._fav(preview="p" * (folders.MAX_FAVORITE_PREVIEW_LEN + 1))], "bad_favorite"),
            ([self._fav(preview="line1\nline2")], "bad_favorite"),
            ([self._fav(ts=-1)], "bad_favorite"),
            ([self._fav(ts="1700")], "bad_favorite"),
            ([self._fav(ts=True)], "bad_favorite"),
            (["nope"], "bad_favorite"),
            ("nope", "bad_favorites"),
        ]
        for raw, expected in bad_cases:
            with self.subTest(expected=expected, raw=raw):
                snap, err = folders.save_folders("alice@localhost", [], 0, favorites=raw)
                self.assertEqual(expected, err)
                self.assertIsNone(snap)
        too_many = [self._fav("f%d" % i) for i in range(folders.MAX_FAVORITES + 1)]
        self.assertEqual("too_many_favorites", folders.save_folders(
            "alice@localhost", [], 0, favorites=too_many)[1])
        snapshot_ok, err = folders.save_folders(
            "alice@localhost", [], 0, favorites=[self._fav(), self._fav()])
        self.assertIsNone(err)
        self.assertEqual(1, len(snapshot_ok["favorites"]))

    def test_conflict_snapshot_carries_extras(self):
        folders.save_folders("alice@localhost", [self._folder()], 0,
                             archive=["bob@localhost"], favorites=[self._fav()])
        snap, err = folders.save_folders(
            "alice@localhost", [self._folder("other", "Другое")], 0, deleted=["work"])
        self.assertEqual("conflict", err)
        self.assertEqual(1, snap["rev"])
        self.assertEqual(["work"], [f["id"] for f in snap["folders"]])
        self.assertEqual([], snap["deleted"])
        self.assertEqual(["bob@localhost"], snap["archive"])
        self.assertEqual(["f1"], [f["id"] for f in snap["favorites"]])

    def test_post_with_extras_roundtrip(self):
        snap, err = folders.save_folders(
            "alice@localhost", [], 0, deleted=["ghost"], archive=["bob@localhost"],
            favorites=[self._fav()])
        self.assertIsNone(err)
        self.assertEqual(["ghost"], snap["deleted"])
        self.assertEqual(["bob@localhost"], snap["archive"])
        self.assertEqual(["f1"], [f["id"] for f in snap["favorites"]])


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

    def test_post_extras_roundtrip_via_route(self):
        fav = {"id": "f1", "peer": "bob@localhost", "title": "Боб", "preview": "p", "ts": 5}
        h = self._handler("/api/me/folders", {"folders": [], "rev": 0, "deleted": ["gone"],
                                              "archive": ["bob@localhost"], "favorites": [fav]})
        self.api.Handler.do_POST(h)
        body, code = h._responses[-1]
        self.assertEqual(200, code)
        self.assertEqual(["gone"], body["deleted"])
        self.assertEqual(["bob@localhost"], body["archive"])
        self.assertEqual(["f1"], [f["id"] for f in body["favorites"]])
        h = self._handler("/api/me/folders")
        self.api.Handler.do_GET(h)
        got = h._responses[-1][0]
        self.assertEqual(["gone"], got["deleted"])
        self.assertEqual(["bob@localhost"], got["archive"])
        self.assertEqual(1, len(got["favorites"]))
        h = self._handler("/api/me/folders", {"folders": [], "rev": 0, "deleted": ["other"]})
        self.api.Handler.do_POST(h)
        body, code = h._responses[-1]
        self.assertEqual(409, code)
        self.assertEqual("conflict", body["error"])
        self.assertEqual(["gone"], body["deleted"])
        self.assertEqual(["bob@localhost"], body["archive"])
        self.assertEqual(["f1"], [f["id"] for f in body["favorites"]])
        h = self._handler("/api/me/folders", {"folders": [], "rev": 1, "archive": ["no-at"]})
        self.api.Handler.do_POST(h)
        self.assertEqual(400, h._responses[-1][1])


if __name__ == "__main__":
    unittest.main()
