"""Тесты: viewer каталога определяется только по Basic/подписанному initData.

query user_id больше не принимается за личность (нельзя читать чужие
установки/оценки).
"""
import email.message
import unittest
from unittest.mock import patch

import hg_panel  # noqa: F401

import api  # noqa: E402

USER = "alice@localhost"


def _handler(path="/api/v1/catalog"):
    h = api.Handler.__new__(api.Handler)
    h.path = path
    h.headers = email.message.Message()
    h.client_address = ("127.0.0.1", 5555)
    return h


class CatalogViewerAuthTest(unittest.TestCase):
    def test_query_user_id_is_ignored(self):
        h = _handler()
        with patch.object(api.Handler, "_me_user_bare", return_value=""):
            self.assertEqual("", h._catalog_viewer_uid({"user_id": [USER]}))
            self.assertEqual("", h._catalog_viewer_uid({}))

    def test_basic_auth_wins(self):
        h = _handler()
        with patch.object(api.Handler, "_me_user_bare", return_value=USER):
            self.assertEqual(USER, h._catalog_viewer_uid({"user_id": ["evil@localhost"]}))

    def test_signed_initdata_with_audience_allowed(self):
        h = _handler()
        with patch.object(api.Handler, "_me_user_bare", return_value=""), \
                patch.object(api, "verify_init_data",
                             return_value=(True, {"user": USER, "app_id": "botfather_app"})):
            self.assertEqual(USER, h._catalog_viewer_uid({"initData": ["x"]}))

    def test_unsigned_or_audienceless_initdata_ignored(self):
        h = _handler()
        with patch.object(api.Handler, "_me_user_bare", return_value=""), \
                patch.object(api, "verify_init_data", return_value=(False, {})):
            self.assertEqual("", h._catalog_viewer_uid({"initData": ["x"]}))
        with patch.object(api.Handler, "_me_user_bare", return_value=""), \
                patch.object(api, "verify_init_data",
                             return_value=(True, {"user": USER})):
            self.assertEqual("", h._catalog_viewer_uid({"initData": ["x"]}))

    def test_v2_initdata_allowed(self):
        h = _handler()
        with patch.object(api.Handler, "_me_user_bare", return_value=""), \
                patch.object(api, "verify_init_data",
                             return_value=(True, {"user": USER, "bot": "b_bot",
                                                  "signature_version": "2"})):
            self.assertEqual(USER, h._catalog_viewer_uid({"initData": ["x"]}))


if __name__ == "__main__":
    unittest.main()
