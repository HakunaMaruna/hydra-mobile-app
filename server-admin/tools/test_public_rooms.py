"""Tests for the public room catalog: pagination and the version cursor.

Covers remediation 5.1.3 (page the catalog) and keeps the 4.5.1 delta-sync
contract: a paged client must not advance its cursor past rooms it never got.
"""

import unittest
from unittest.mock import patch

from hg_panel import public_api


ROWS = [
    {"jid": "a@conference.localhost", "name": "a", "public": True,
     "description": "", "moderated": False, "membersOnly": False},
    {"jid": "b@conference.localhost", "name": "b", "public": True,
     "description": "", "moderated": False, "membersOnly": False},
    {"jid": "c@conference.localhost", "name": "c", "public": True,
     "description": "", "moderated": False, "membersOnly": False},
    {"jid": "hidden@conference.localhost", "name": "hidden", "public": False,
     "description": "", "moderated": False, "membersOnly": False},
]


class PublicRoomsTest(unittest.TestCase):
    def setUp(self):
        self.versions = {}
        self.saved = 0
        self.clock = [1000.0]

        def _now():
            self.clock[0] += 0.5  # every call gets a later millisecond stamp
            return self.clock[0]

        patches = [
            patch.object(public_api.time, "time", side_effect=_now),
            # Bypass the shared TTL cache: every call reads the stub rows.
            patch.object(public_api, "cached", side_effect=lambda _k, _t, fn: fn()),
            patch.object(public_api, "rooms_cached", return_value=ROWS),
            patch.object(public_api, "_room_tags_load", return_value={}),
            patch.object(public_api, "_room_versions_load",
                         side_effect=lambda: dict(self.versions)),
            patch.object(public_api, "_room_versions_save",
                         side_effect=self._save),
        ]
        for p in patches:
            p.start()
            self.addCleanup(p.stop)

    def _save(self, data):
        self.saved += 1
        self.versions = dict(data)

    def test_full_list_contains_only_public_rooms(self):
        res = public_api.public_rooms()
        self.assertEqual(["a@conference.localhost", "b@conference.localhost",
                          "c@conference.localhost"],
                         [r["jid"] for r in res["rooms"]])
        self.assertEqual(3, res["total"])
        self.assertFalse(res["hasMore"])

    def test_limit_and_offset_page_the_list(self):
        first = public_api.public_rooms(limit=2)
        self.assertEqual(2, len(first["rooms"]))
        self.assertEqual(3, first["total"])
        self.assertTrue(first["hasMore"])

        second = public_api.public_rooms(limit=2, offset=2)
        self.assertEqual(["c@conference.localhost"],
                         [r["jid"] for r in second["rooms"]])
        self.assertEqual(3, second["total"])
        self.assertFalse(second["hasMore"])

    def test_limit_is_capped_and_bad_values_are_ignored(self):
        res = public_api.public_rooms(limit="oops", offset="-5")
        self.assertEqual(3, len(res["rooms"]))
        res = public_api.public_rooms(limit=10000)
        self.assertEqual(3, len(res["rooms"]))
        self.assertLessEqual(len(res["rooms"]), public_api.MAX_ROOMS_PAGE)

    def test_page_does_not_advance_cursor_past_unseen_rooms(self):
        first = public_api.public_rooms(limit=1)
        self.assertEqual(1, len(first["rooms"]))
        # Only the returned room may be written to the version store.
        self.assertEqual(["a@conference.localhost"], list(self.versions.keys()))

        # A client asking with the timestamp of page one still gets page two.
        second = public_api.public_rooms(since=first["serverTime"])
        self.assertEqual(["b@conference.localhost", "c@conference.localhost"],
                         [r["jid"] for r in second["rooms"]])

    def test_since_returns_no_change_after_a_full_sync(self):
        first = public_api.public_rooms()
        again = public_api.public_rooms(since=first["serverTime"])
        self.assertEqual([], again["rooms"])
        self.assertEqual(0, again["total"])

    def test_changed_room_comes_back_after_since(self):
        first = public_api.public_rooms()
        with patch.object(public_api, "rooms_cached", return_value=[
                dict(ROWS[0], description="new text")] + ROWS[1:]):
            changed = public_api.public_rooms(since=first["serverTime"])
        self.assertEqual(["a@conference.localhost"],
                         [r["jid"] for r in changed["rooms"]])

    def test_comment_threads_are_not_public_rooms(self):
        comment_room = {"jid": "news_comments@conference.localhost", "name": "news_comments",
                        "public": True, "description": "", "moderated": False, "membersOnly": False}
        not_comment = {"jid": "notcomments@conference.localhost", "name": "notcomments",
                       "public": True, "description": "", "moderated": False, "membersOnly": False}
        with patch.object(public_api, "rooms_cached", return_value=ROWS + [comment_room, not_comment]):
            res = public_api.public_rooms()
        self.assertEqual(["a@conference.localhost", "b@conference.localhost",
                          "c@conference.localhost", "notcomments@conference.localhost"],
                         [r["jid"] for r in res["rooms"]])
        self.assertEqual(4, res["total"])


if __name__ == "__main__":
    unittest.main()
