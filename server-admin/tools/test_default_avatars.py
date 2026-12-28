"""Tests for default avatar assignment on registration and admin user create."""

import unittest
from unittest.mock import Mock, patch

from hg_panel import public_api
from hg_panel import default_avatars


class RegisterDefaultAvatarTest(unittest.TestCase):
    def _register(self, user="newuser"):
        with patch.object(public_api, "verify_captcha", return_value=True), \
             patch.object(public_api, "_invite_ok", return_value=True), \
             patch.object(public_api, "ej_secret"), \
             patch.object(public_api, "invalidate_caches"), \
             patch.object(public_api, "registered_users", side_effect=[[], [user]]):
            return public_api.register_public({"username": user, "password": "secret123"}), self.assign

    def test_registration_assigns_default_avatar(self):
        self.assign = Mock(return_value="avatar1.jpg")
        with patch.object(public_api, "_assign_default_avatar", self.assign):
            (err, user), _ = self._register("fresh_user")
        self.assertIsNone(err)
        self.assertEqual("fresh_user", user)
        self.assign.assert_called_once_with("fresh_user")

    def test_failed_registration_does_not_assign_avatar(self):
        self.assign = Mock()
        with patch.object(public_api, "_assign_default_avatar", self.assign), \
             patch.object(public_api, "verify_captcha", return_value=True), \
             patch.object(public_api, "_invite_ok", return_value=True), \
             patch.object(public_api, "ej_secret"), \
             patch.object(public_api, "invalidate_caches"), \
             patch.object(public_api, "registered_users", return_value=[]):
            err, _ = public_api.register_public({"username": "fresh_user", "password": "secret123"})
        self.assertEqual("register_failed", err)
        self.assign.assert_not_called()


class AssignDefaultAvatarHelperTest(unittest.TestCase):
    def test_skips_bots(self):
        with patch.object(public_api, "bots_load", return_value={"somebot": {}}):
            with patch("hg_panel.default_avatars.assign_default_avatar") as assign:
                self.assertIsNone(public_api._assign_default_avatar("somebot"))
                self.assertIsNone(public_api._assign_default_avatar("otherbot"))
                assign.assert_not_called()

    def test_swallows_errors(self):
        with patch.object(public_api, "bots_load", return_value={}), \
             patch("hg_panel.default_avatars.assign_default_avatar", side_effect=RuntimeError("boom")):
            self.assertIsNone(public_api._assign_default_avatar("fresh_user"))

    def test_assigns_human(self):
        with patch.object(public_api, "bots_load", return_value={}), \
             patch("hg_panel.default_avatars.assign_default_avatar", return_value="avatar2.jpg") as assign:
            self.assertEqual("avatar2.jpg", public_api._assign_default_avatar("Fresh_User"))
        assign.assert_called_once_with("fresh_user", public_api.DOMAIN)


class DefaultAvatarModuleTest(unittest.TestCase):
    def test_has_photo_checks_existing_vcard(self):
        with patch.object(default_avatars, "ej_result", return_value=("base64", "", 0)):
            self.assertTrue(default_avatars.has_avatar_photo("u"))
        with patch.object(default_avatars, "ej_result", return_value=("", "no_vcard", 1)):
            self.assertFalse(default_avatars.has_avatar_photo("u"))

    def test_assign_skips_when_photo_exists(self):
        with patch.object(default_avatars, "_avatar_files", return_value=["avatar1.jpg"]), \
             patch.object(default_avatars, "has_avatar_photo", return_value=True), \
             patch.object(default_avatars, "ej_result") as ej:
            self.assertIsNone(default_avatars.assign_default_avatar("u"))
        ej.assert_not_called()


if __name__ == "__main__":
    unittest.main()
