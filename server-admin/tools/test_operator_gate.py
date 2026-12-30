"""Role gate tests for operator POST restrictions in api.Handler._check_auth."""
import email.message
import unittest
from unittest.mock import patch

import hg_panel  # noqa: F401
import api


class OperatorGateTest(unittest.TestCase):
    def setUp(self):
        self.h = api.Handler.__new__(api.Handler)
        self.h.path = "/api/users/bulk"
        self.h.headers = email.message.Message()
        self.h.headers["Host"] = "panel.example"
        self.h.headers["Origin"] = "https://panel.example"
        self.h.headers["X-CSRF-Token"] = "csrf"
        self.h.client_address = ("127.0.0.1", 5555)
        self.h._responses = []
        self.h.send_json = lambda obj, code=200: self.h._responses.append((obj, code))
        self.h.audit = lambda *a, **k: None
        self.sess = {"user": "op", "role": "operator", "csrf": "csrf"}
        self.p = patch.object(api.Handler, "_auth_session",
                              side_effect=lambda: ("tok", self.sess))
        self.p.start()

    def tearDown(self):
        self.p.stop()

    def test_operator_cannot_bulk_delete(self):
        self.assertFalse(api.Handler._check_auth(
            self.h, "POST", "/api/users/bulk", {"action": "delete", "users": ["a"]}))
        self.assertEqual(({"error": "forbidden_role"}, 403), self.h._responses[-1])

    def test_operator_can_bulk_other_action(self):
        self.assertTrue(api.Handler._check_auth(
            self.h, "POST", "/api/users/bulk", {"action": "ban", "users": ["a"]}))

    def test_operator_cannot_real_maintenance_purge(self):
        for path in ("/api/maintenance/mam/purge", "/api/maintenance/offline/purge"):
            self.assertFalse(api.Handler._check_auth(
                self.h, "POST", path, {"dryRun": False}))
            self.assertEqual(({"error": "forbidden_role"}, 403), self.h._responses[-1])
            self.assertTrue(api.Handler._check_auth(
                self.h, "POST", path, {"dryRun": True}))


if __name__ == "__main__":
    unittest.main()
