import base64
import os
import sqlite3
import tempfile
import unittest
from unittest.mock import patch

from hg_panel import spaces


class SpacesTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.path_patch = patch.object(spaces, "SPACES_FILE", self.temp.name + "/spaces.json")
        self.path_patch.start()
        self.db_patch = patch.object(spaces, "SPACES_DB", self.temp.name + "/spaces.db")
        self.db_patch.start()
        self.rooms_patch = patch.object(spaces, "rooms", return_value=[
            {"jid": "cars@conference.localhost", "name": "cars", "public": True},
            {"jid": "private@conference.localhost", "name": "private", "public": False},
            {"jid": "members@conference.localhost", "name": "members", "public": True, "membersOnly": True},
        ])
        self.rooms_patch.start()

    def tearDown(self):
        self.rooms_patch.stop()
        self.db_patch.stop()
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
        conn = sqlite3.connect(spaces.SPACES_DB)
        try:
            rows = conn.execute("SELECT * FROM spaces").fetchall()
            self.assertNotIn(token, str(rows))
        finally:
            conn.close()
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

    def test_description_is_stored_and_visible_in_public_preview(self):
        space, error, _ = spaces.upsert_space("alice@localhost", {
            "slug": "auto_space", "name": "Автомобили", "visibility": "public",
            "description": "  Всё про машины  ", "peers": [],
        })
        self.assertIsNone(error)
        self.assertEqual("Всё про машины", space["description"])
        preview, error = spaces.get_space_for_link("auto_space")
        self.assertIsNone(error)
        self.assertEqual("Всё про машины", preview["description"])

    def test_roles_admin_permissions_and_remove_member(self):
        spaces.upsert_space("alice@localhost", {
            "slug": "auto_space", "name": "Автомобили", "visibility": "private", "peers": [],
        })
        joined, error = spaces.join_space("bob@localhost", "auto_space", "")
        self.assertEqual("not_found", error)
        _, token = spaces.rotate_invite("alice@localhost", "auto_space")
        joined, error = spaces.join_space("bob@localhost", "auto_space", token)
        self.assertIsNone(error)
        spaces.join_space("charlie@localhost", "auto_space", token)
        updated, error = spaces.update_member_role("alice@localhost", "auto_space",
                                                   "bob@localhost", "admin")
        self.assertIsNone(error)
        self.assertIn("bob@localhost", updated["admins"])
        _, error, _ = spaces.upsert_space("bob@localhost", {
            "slug": "auto_space", "name": "Авто", "visibility": "private",
            "description": "Новое описание", "peers": [],
        })
        self.assertEqual("forbidden", error)
        # Only the owner may change settings.
        updated, error, _ = spaces.upsert_space("alice@localhost", {
            "slug": "auto_space", "name": "Авто", "visibility": "private",
            "description": "Новое описание", "peers": [],
        })
        self.assertIsNone(error)
        self.assertEqual("Новое описание", updated["description"])
        _, rotated = spaces.rotate_invite("bob@localhost", "auto_space")
        self.assertTrue(rotated)
        removed, error = spaces.remove_member("bob@localhost", "auto_space", "charlie@localhost")
        self.assertIsNone(error)
        self.assertNotIn("charlie@localhost", removed["members"])
        _, error = spaces.update_member_role("bob@localhost", "auto_space",
                                            "charlie@localhost", "admin")
        self.assertEqual("forbidden", error)
        _, error = spaces.remove_member("bob@localhost", "auto_space", "alice@localhost")
        self.assertEqual("cannot_remove_owner", error)

    def test_transfer_ownership_demotes_old_owner_to_admin(self):
        spaces.upsert_space("alice@localhost", {
            "slug": "auto_space", "name": "Автомобили", "visibility": "public", "peers": [],
        })
        spaces.join_space("bob@localhost", "auto_space", "")
        updated, error = spaces.transfer_ownership("alice@localhost", "auto_space", "bob@localhost")
        self.assertIsNone(error)
        self.assertEqual("bob@localhost", updated["owner"])
        self.assertIn("alice@localhost", updated["admins"])
        _, error = spaces.remove_space("alice@localhost", "auto_space")
        self.assertEqual("forbidden", error)
        _, error = spaces.transfer_ownership("alice@localhost", "auto_space", "bob@localhost")
        self.assertEqual("forbidden", error)

    def test_join_by_request_and_admin_approval(self):
        space, error, token = spaces.upsert_space("alice@localhost", {
            "slug": "auto_space", "name": "Автомобили", "visibility": "private",
            "joinMode": "approval", "peers": [],
        })
        self.assertIsNone(error)
        self.assertEqual("approval", space["joinMode"])
        preview, error = spaces.get_space_for_link("auto_space", token)
        self.assertIsNone(error)
        self.assertEqual("approval", preview["joinMode"])
        pending, error = spaces.join_space("bob@localhost", "auto_space", token)
        self.assertIsNone(error)
        self.assertTrue(pending.get("pending"))
        self.assertNotIn("bob@localhost", spaces.list_spaces_for("bob@localhost") and
                         [r["slug"] for r in spaces.list_spaces_for("bob@localhost")])
        owner_view = spaces.list_spaces_for("alice@localhost")[0]
        self.assertEqual(["bob@localhost"], owner_view["joinRequests"])
        updated, error = spaces.approve_join_request("alice@localhost", "auto_space", "bob@localhost")
        self.assertIsNone(error)
        self.assertIn("bob@localhost", updated["members"])
        self.assertEqual([], updated["joinRequests"])
        self.assertTrue(any(r["slug"] == "auto_space" for r in spaces.list_spaces_for("bob@localhost")))
        member_view = spaces.list_spaces_for("bob@localhost")[0]
        self.assertEqual([], member_view["joinRequests"])
        self.assertFalse(member_view["invites"])
        pending, error = spaces.join_space("charlie@localhost", "auto_space", token)
        self.assertTrue(pending.get("pending"))
        _, error = spaces.reject_join_request("bob@localhost", "auto_space", "charlie@localhost")
        self.assertEqual("forbidden", error)
        updated, error = spaces.reject_join_request("alice@localhost", "auto_space", "charlie@localhost")
        self.assertIsNone(error)
        self.assertNotIn("charlie@localhost", updated["members"])
        self.assertEqual([], updated["joinRequests"])
        _, error = spaces.approve_join_request("bob@localhost", "auto_space", "charlie@localhost")
        self.assertEqual("forbidden", error)

    def test_multiple_invites_with_limits_and_revocation(self):
        spaces.upsert_space("alice@localhost", {
            "slug": "auto_space", "name": "Автомобили", "visibility": "private", "peers": [],
        })
        record, one_token, error = spaces.create_invite("alice@localhost", "auto_space",
                                                        expires_in_hours=24, max_uses=1)
        self.assertIsNone(error)
        self.assertTrue(one_token)
        self.assertEqual(1, len(record["invites"]))
        self.assertEqual(1, [i for i in record["invites"] if i["active"]][0]["maxUses"])
        self.assertNotIn("hash", record["invites"][0])
        _, two_token, error = spaces.create_invite("alice@localhost", "auto_space", 0, 0)
        self.assertIsNone(error)
        self.assertNotEqual(one_token, two_token)
        joined, error = spaces.join_space("bob@localhost", "auto_space", one_token)
        self.assertIsNone(error)
        self.assertEqual("not_found", spaces.join_space("charlie@localhost", "auto_space", one_token)[1])
        joined, error = spaces.join_space("charlie@localhost", "auto_space", two_token)
        self.assertIsNone(error)
        self.assertIn("charlie@localhost", joined["members"])
        owner_view = spaces.list_spaces_for("alice@localhost")[0]
        invite_id = owner_view["invites"][0]["id"]
        revoked, error = spaces.revoke_invite("alice@localhost", "auto_space", invite_id)
        self.assertIsNone(error)
        self.assertEqual("not_found", spaces.join_space("dave@localhost", "auto_space", two_token)[1])
        _, _, error = spaces.create_invite("bob@localhost", "auto_space", 0, 0)
        self.assertEqual("forbidden", error)
        _, _, error = spaces.create_invite("alice@localhost", "auto_space", 99999, 0)
        self.assertEqual("bad_request", error)

    def test_photo_upload_member_access_and_limits(self):
        raw = b"\xff\xd8\xff\xe0" + b"0" * 32
        encoded = base64.b64encode(raw).decode("ascii")
        spaces.upsert_space("alice@localhost", {
            "slug": "auto_space", "name": "Автомобили", "visibility": "private", "peers": [],
        })
        _, token, error = spaces.create_invite("alice@localhost", "auto_space", 0, 0)
        self.assertIsNone(error)
        joined, error = spaces.join_space("bob@localhost", "auto_space", token)
        self.assertIsNone(error)
        updated, error = spaces.set_space_photo("alice@localhost", "auto_space", encoded, "image/png")
        self.assertIsNone(error)
        self.assertGreater(updated["photoUpdatedAt"], 0)
        photo, mime, error = spaces.get_space_photo("auto_space", token)
        self.assertIsNone(error)
        self.assertEqual(raw, photo)
        self.assertEqual("image/jpeg", mime)
        self.assertEqual((None, "", "not_found"), spaces.get_space_photo("auto_space", ""))
        member_photo, mime, error = spaces.get_space_photo_for_member("bob@localhost", "auto_space")
        self.assertIsNone(error)
        self.assertEqual(raw, member_photo)
        self.assertEqual((None, "", "not_found"),
                         spaces.get_space_photo_for_member("charlie@localhost", "auto_space"))
        _, error = spaces.set_space_photo("bob@localhost", "auto_space", encoded, "image/jpeg")
        self.assertEqual("forbidden", error)
        _, error = spaces.set_space_photo("alice@localhost", "auto_space",
                                          base64.b64encode(b"not an image").decode("ascii"), "image/jpeg")
        self.assertEqual("bad_photo", error)
        big = base64.b64encode(b"\xff\xd8\xff" + b"0" * (spaces.MAX_PHOTO_BYTES + 1)).decode("ascii")
        _, error = spaces.set_space_photo("alice@localhost", "auto_space", big, "image/jpeg")
        self.assertEqual("photo_too_large", error)
        path = spaces._photo_path("auto_space")
        self.assertTrue(os.path.isfile(path))
        spaces.remove_space("alice@localhost", "auto_space")
        self.assertFalse(os.path.exists(path))

    def test_public_catalog_requires_listed_public_space(self):
        spaces.upsert_space("alice@localhost", {
            "slug": "auto_space", "name": "Автомобили", "description": "Машины",
            "visibility": "public", "listed": True, "peers": [],
        })
        spaces.upsert_space("alice@localhost", {
            "slug": "hidden_space", "name": "Скрытое", "visibility": "public",
            "listed": False, "peers": [],
        })
        spaces.upsert_space("alice@localhost", {
            "slug": "secret_space", "name": "Секретное", "visibility": "private",
            "listed": True, "peers": [],
        })
        catalog = spaces.list_public_catalog("")
        self.assertEqual(["auto_space"], [item["slug"] for item in catalog])
        self.assertTrue(catalog[0]["listed"])
        self.assertNotIn("members", catalog[0])
        self.assertNotIn("banned", catalog[0])
        self.assertEqual([], spaces.list_public_catalog("секрет"))
        self.assertEqual([], spaces.list_public_catalog("скрыт"))

    def test_ban_unban_and_moderation_events(self):
        spaces.upsert_space("alice@localhost", {
            "slug": "auto_space", "name": "Автомобили", "visibility": "public",
            "peers": [],
        })
        _, error = spaces.join_space("bob@localhost", "auto_space", "")
        self.assertIsNone(error)
        _, error = spaces.update_member_role("alice@localhost", "auto_space", "bob@localhost", "admin")
        self.assertIsNone(error)
        _, error = spaces.join_space("charlie@localhost", "auto_space", "")
        self.assertIsNone(error)
        _, error = spaces.update_member_role("charlie@localhost", "auto_space", "bob@localhost", "admin")
        self.assertEqual("forbidden", error)
        _, error = spaces.ban_member("bob@localhost", "auto_space", "alice@localhost")
        self.assertEqual("cannot_ban_owner", error)
        view, error = spaces.ban_member("alice@localhost", "auto_space", "bob@localhost")
        self.assertIsNone(error)
        self.assertIn("bob@localhost", view["banned"])
        self.assertNotIn("bob@localhost", view["members"])
        self.assertEqual("banned", spaces.join_space("bob@localhost", "auto_space", "")[1])
        _, error = spaces.ban_member("charlie@localhost", "auto_space", "alice@localhost")
        self.assertEqual("forbidden", error)
        member_view = spaces.list_spaces_for("charlie@localhost")[0]
        self.assertEqual([], member_view["banned"])
        self.assertEqual([], member_view["events"])
        view, error = spaces.unban_member("alice@localhost", "auto_space", "bob@localhost")
        self.assertIsNone(error)
        self.assertNotIn("bob@localhost", view["banned"])
        joined, error = spaces.join_space("bob@localhost", "auto_space", "")
        self.assertIsNone(error)
        types = [event["type"] for event in view["events"]]
        self.assertIn("created", types)
        self.assertIn("role", types)
        self.assertIn("banned", types)
        self.assertIn("unbanned", types)
        self.assertIn("joined", types)
        self.assertTrue(all(event.get("at", 0) > 0 for event in view["events"]))

    def test_moderator_invite_requests_not_settings(self):
        spaces.upsert_space("alice@localhost", {
            "slug": "mod_space", "name": "Модератор", "visibility": "private",
            "joinMode": "open", "peers": [],
        })
        _, token = spaces.rotate_invite("alice@localhost", "mod_space")
        spaces.join_space("bob@localhost", "mod_space", token)
        spaces.update_member_role("alice@localhost", "mod_space", "bob@localhost", "moderator")
        # moderator may create and revoke invites
        record, tok, error = spaces.create_invite("bob@localhost", "mod_space", 0, 0)
        self.assertIsNone(error)
        _, error = spaces.revoke_invite("bob@localhost", "mod_space", record["invites"][0]["id"])
        self.assertIsNone(error)
        # moderator may NOT change settings
        _, error, _ = spaces.upsert_space("bob@localhost", {
            "slug": "mod_space", "name": "Другое", "visibility": "private", "peers": [],
        })
        self.assertEqual("forbidden", error)
        # moderator may NOT ban
        _, error = spaces.ban_member("bob@localhost", "mod_space", "carol@localhost")
        self.assertEqual("forbidden", error)

    def test_hierarchy_admin_cannot_touch_equal_or_higher(self):
        spaces.upsert_space("alice@localhost", {
            "slug": "hier_space", "name": "Иерархия", "visibility": "private", "peers": [],
        })
        _, token = spaces.rotate_invite("alice@localhost", "hier_space")
        spaces.join_space("bob@localhost", "hier_space", token)
        spaces.join_space("dave@localhost", "hier_space", token)
        spaces.update_member_role("alice@localhost", "hier_space", "bob@localhost", "admin")
        spaces.update_member_role("alice@localhost", "hier_space", "dave@localhost", "admin")
        # admin cannot remove another admin (equal)
        _, error = spaces.remove_member("bob@localhost", "hier_space", "dave@localhost")
        self.assertEqual("forbidden", error)
        # admin cannot remove owner
        _, error = spaces.remove_member("bob@localhost", "hier_space", "alice@localhost")
        self.assertEqual("cannot_remove_owner", error)
        # owner can remove admin
        removed, error = spaces.remove_member("alice@localhost", "hier_space", "bob@localhost")
        self.assertIsNone(error)
        self.assertNotIn("bob@localhost", removed["admins"])
        # admin cannot ban owner
        _, error = spaces.ban_member("dave@localhost", "hier_space", "alice@localhost")
        self.assertEqual("cannot_ban_owner", error)
        # admin may ban a member below
        spaces.join_space("erin@localhost", "hier_space", token)
        view, error = spaces.ban_member("dave@localhost", "hier_space", "erin@localhost")
        self.assertIsNone(error)
        self.assertIn("erin@localhost", view["banned"])

    def test_role_changes_only_owner_and_cleanup_on_kick_ban(self):
        spaces.upsert_space("alice@localhost", {
            "slug": "role_space", "name": "Роли", "visibility": "private", "peers": [],
        })
        _, token = spaces.rotate_invite("alice@localhost", "role_space")
        spaces.join_space("bob@localhost", "role_space", token)
        spaces.join_space("carol@localhost", "role_space", token)
        spaces.update_member_role("alice@localhost", "role_space", "bob@localhost", "admin")
        spaces.update_member_role("alice@localhost", "role_space", "carol@localhost", "moderator")
        # non-owner cannot change roles
        _, error = spaces.update_member_role("bob@localhost", "role_space", "carol@localhost", "admin")
        self.assertEqual("forbidden", error)
        # owner changes bob admin -> moderator
        updated, error = spaces.update_member_role("alice@localhost", "role_space", "bob@localhost", "moderator")
        self.assertIsNone(error)
        self.assertIn("bob@localhost", updated["moderators"])
        self.assertNotIn("bob@localhost", updated["admins"])
        # kick removes from role lists
        removed, error = spaces.remove_member("alice@localhost", "role_space", "carol@localhost")
        self.assertIsNone(error)
        self.assertNotIn("carol@localhost", removed["moderators"])
        self.assertNotIn("carol@localhost", removed["members"])
        # ban removes from members/admins and adds to banned
        view, error = spaces.ban_member("alice@localhost", "role_space", "bob@localhost")
        self.assertIsNone(error)
        self.assertNotIn("bob@localhost", view["members"])
        self.assertNotIn("bob@localhost", view["moderators"])
        self.assertIn("bob@localhost", view["banned"])

    def test_transfer_ownership_only_owner(self):
        spaces.upsert_space("alice@localhost", {
            "slug": "xfer_space", "name": "Передача", "visibility": "private", "peers": [],
        })
        _, token = spaces.rotate_invite("alice@localhost", "xfer_space")
        spaces.join_space("bob@localhost", "xfer_space", token)
        spaces.update_member_role("alice@localhost", "xfer_space", "bob@localhost", "moderator")
        # moderator cannot transfer ownership
        _, error = spaces.transfer_ownership("bob@localhost", "xfer_space", "alice@localhost")
        self.assertEqual("forbidden", error)
        # owner transfers to moderator
        updated, error = spaces.transfer_ownership("alice@localhost", "xfer_space", "bob@localhost")
        self.assertIsNone(error)
        self.assertEqual("bob@localhost", updated["owner"])
        self.assertIn("alice@localhost", updated["admins"])
        self.assertNotIn("bob@localhost", updated["moderators"])

    def test_revoked_invite_and_kick_block_rejoin(self):
        spaces.upsert_space("alice@localhost", {
            "slug": "revoke_space", "name": "Отзыв", "visibility": "private", "peers": [],
        })
        _, token = spaces.rotate_invite("alice@localhost", "revoke_space")
        spaces.join_space("bob@localhost", "revoke_space", token)
        # rotate revokes previous token
        _, new_token = spaces.rotate_invite("alice@localhost", "revoke_space")
        self.assertEqual((None, "not_found"), spaces.get_space_for_link("revoke_space", token))
        # kicked member cannot rejoin with old token
        spaces.remove_member("alice@localhost", "revoke_space", "bob@localhost")
        self.assertEqual((None, "not_found"), spaces.join_space("bob@localhost", "revoke_space", token))
        # but may rejoin with a fresh token
        joined, error = spaces.join_space("bob@localhost", "revoke_space", new_token)
        self.assertIsNone(error)
        self.assertIn("bob@localhost", joined["members"])

    def test_unknown_target_kick_ban_rejected(self):
        spaces.upsert_space("alice@localhost", {
            "slug": "unk_space", "name": "Неизвестная цель", "visibility": "private", "peers": [],
        })
        _, error = spaces.remove_member("alice@localhost", "unk_space", "nobody@localhost")
        self.assertEqual("not_member", error)
        _, error = spaces.ban_member("alice@localhost", "unk_space", "nobody@localhost")
        self.assertEqual("not_member", error)


if __name__ == "__main__":
    unittest.main()
