import tempfile
import unittest
from unittest.mock import patch

from hg_panel import spaces


class SpacesTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.path_patch = patch.object(spaces, "SPACES_FILE", self.temp.name + "/spaces.json")
        self.path_patch.start()
        self.rooms_patch = patch.object(spaces, "rooms", return_value=[
            {"jid": "cars@conference.localhost", "name": "cars", "public": True},
            {"jid": "private@conference.localhost", "name": "private", "public": False},
            {"jid": "members@conference.localhost", "name": "members", "public": True, "membersOnly": True},
        ])
        self.rooms_patch.start()

    def tearDown(self):
        self.rooms_patch.stop()
        self.path_patch.stop()
        self.temp.cleanup()

    def test_public_space_only_exposes_public_rooms(self):
        space, error, token = spaces.upsert_space("alice@localhost", {
            "slug": "auto_space", "name": "Автомобили", "visibility": "public",
            "peers": ["cars@conference.localhost", "private@conference.localhost", "bob@localhost"],
        })
        self.assertIsNone(error)
        self.assertIsNone(token)
        self.assertEqual(["cars@conference.localhost"], space["peers"])
        public, error = spaces.get_space_for_link("auto_space")
        self.assertIsNone(error)
        self.assertEqual(space["name"], public["name"])
        self.assertEqual(space["peers"], public["peers"])
        self.assertNotIn("owner", public)
        self.assertNotIn("members", public)

    def test_space_alias_gets_canonical_suffix(self):
        space, error, _ = spaces.upsert_space("alice@localhost", {
            "slug": "auto", "name": "Автомобили", "visibility": "public", "peers": [],
        })
        self.assertIsNone(error)
        self.assertEqual("auto_space", space["slug"])
        self.assertIsNotNone(spaces.get_space_for_link("auto")[0])

    def test_private_space_requires_invite_token_and_join(self):
        space, error, token = spaces.upsert_space("alice@localhost", {
            "slug": "auto_space", "name": "Автомобили", "visibility": "private",
            "peers": ["cars@conference.localhost", "bob@localhost"],
        })
        self.assertIsNone(error)
        self.assertTrue(token)
        with open(spaces.SPACES_FILE, "r", encoding="utf-8") as f:
            self.assertNotIn(token, f.read())
        self.assertEqual((None, "not_found"), spaces.get_space_for_link("auto_space"))
        preview, error = spaces.get_space_for_link("auto_space", token)
        self.assertIsNone(error)
        self.assertEqual({"cars@conference.localhost", "bob@localhost"}, set(preview["peers"]))
        joined, error = spaces.join_space("charlie@localhost", "auto_space", token)
        self.assertIsNone(error)
        self.assertIn("charlie@localhost", joined["members"])
        self.assertEqual("auto_space", spaces.list_spaces_for("charlie@localhost")[0]["slug"])

    def test_private_invite_rotation_revokes_old_link(self):
        _, error, token = spaces.upsert_space("alice@localhost", {
            "slug": "auto_space", "name": "Автомобили", "visibility": "private", "peers": [],
        })
        self.assertIsNone(error)
        _, new_token = spaces.rotate_invite("alice@localhost", "auto_space")
        self.assertTrue(new_token)
        self.assertNotEqual(token, new_token)
        self.assertEqual((None, "not_found"), spaces.get_space_for_link("auto_space", token))
        self.assertIsNotNone(spaces.get_space_for_link("auto_space", new_token)[0])

    def test_only_owner_can_update_or_delete(self):
        _, error, _ = spaces.upsert_space("alice@localhost", {
            "slug": "auto_space", "name": "Автомобили", "visibility": "private", "peers": [],
        })
        self.assertIsNone(error)
        _, error, _ = spaces.upsert_space("bob@localhost", {
            "slug": "auto_space", "name": "Не моё", "visibility": "public", "peers": [],
        })
        self.assertEqual("slug_taken", error)
        _, error = spaces.remove_space("bob@localhost", "auto_space")
        self.assertEqual("forbidden", error)


if __name__ == "__main__":
    unittest.main()
