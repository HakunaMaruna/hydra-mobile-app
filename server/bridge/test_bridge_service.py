import json
import os
import tempfile
import threading
import unittest
from http.client import HTTPConnection
from http.server import ThreadingHTTPServer


def _reset_modules(tmp_db: str):
    os.environ["BRIDGE_DB"] = tmp_db
    os.environ["HG_BRIDGE_DB"] = tmp_db
    os.environ["HG_BRIDGE_KEY"] = "test-secret-key"
    os.environ["BRIDGE_TG_MOCK"] = "1"
    os.environ["BRIDGE_MX_MOCK"] = "1"
    # reload db
    import bridge_db as db
    db._READY = False
    db.BRIDGE_DB = tmp_db
    db.init_db()
    # reload service module globals that cache env
    import bridge_service as svc
    svc.DOMAIN_MUC = "conference.localhost"
    return db, svc


class BridgeServiceMockFlowTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.db_path = os.path.join(self.tmp.name, "bridge.db")
        self.db, self.svc = _reset_modules(self.db_path)
        self.server = ThreadingHTTPServer(("127.0.0.1", 0), self.svc.Handler)
        self.port = self.server.server_address[1]
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()

    def test_matrix_mock_flow(self):
        # start
        status, data = self._request("POST", "/link/start", {
            "owner_jid": "alice@localhost",
            "provider": "matrix",
            "homeserver": "https://matrix.org",
            "username": "alice",
            "password": "secret",
        })
        self.assertEqual(status, 200)
        self.assertTrue(data["ok"])
        self.assertEqual(data["provider"], "matrix")
        # status must be scoped to the requested provider
        status, data = self._request("GET", "/status?owner_jid=alice@localhost&provider=telegram")
        self.assertEqual(status, 200)
        self.assertIsNone(data["active_account"])
        self.assertEqual(data["accounts"], [])
        # dialogs
        status, data = self._request("GET", "/dialogs?owner_jid=alice@localhost&provider=matrix&refresh=1")
        self.assertEqual(status, 200)
        dialogs = data["dialogs"]
        self.assertTrue(any(d["external_chat_type"] != "space" for d in dialogs))
        self.assertFalse(any(d["external_chat_type"] == "space" for d in dialogs))
        ids = [d["external_chat_id"] for d in dialogs if d["external_chat_type"] != "space"][:2]
        # sync
        status, data = self._request("POST", "/sync", {
            "owner_jid": "alice@localhost",
            "provider": "matrix",
            "chat_ids": ids,
        })
        self.assertEqual(status, 200)
        self.assertTrue(data["ok"])
        self.assertEqual(data["mappings_count"], len(ids))
        # space may be None in local test env (no hg_panel); ensure no crash
        self.assertTrue(data.get("space") is None or isinstance(data.get("space"), dict))

    def tearDown(self):
        self.server.shutdown()
        self.server.server_close()
        self.thread.join(timeout=2)
        self.tmp.cleanup()

    def _request(self, method: str, path: str, body=None):
        conn = HTTPConnection("127.0.0.1", self.port, timeout=5)
        payload = None
        headers = {}
        if body is not None:
            payload = json.dumps(body)
            headers["Content-Type"] = "application/json"
        conn.request(method, path, body=payload, headers=headers)
        resp = conn.getresponse()
        raw = resp.read().decode("utf-8")
        conn.close()
        return resp.status, json.loads(raw)

    def test_resolve_space_slug_adopts_bridge_space_and_removes_empty_duplicate(self):
        import sys
        import types
        removed = []
        spaces = [
            {"slug": "mx_1_space", "name": "Matrix", "description": "test",
             "owner": "alice@localhost", "peers": []},
            {"slug": "mx_2_space", "name": "Matrix",
             "description": "Импортированные чаты Matrix (мост). Комнаты без E2EE.",
             "owner": "alice@localhost", "peers": ["hydra-mx-a2-x@conference.localhost"]},
            {"slug": "designlab_space", "name": "Design Lab", "description": "",
             "owner": "alice@localhost", "peers": []},
        ]
        fake = types.ModuleType("hg_panel.spaces")
        fake.list_spaces_for = lambda owner: list(spaces)
        fake.remove_space = lambda owner, slug: (removed.append(slug) or {"slug": slug}, None)
        fake.upsert_space = lambda owner, body: (body, None, None)
        fake.set_space_photo = lambda *a, **k: (None, None)
        pkg = sys.modules.get("hg_panel")
        saved = sys.modules.get("hg_panel.spaces")
        if pkg is None:
            pkg = types.ModuleType("hg_panel")
            sys.modules["hg_panel"] = pkg
        sys.modules["hg_panel.spaces"] = fake
        try:
            slug = self.svc._resolve_space_slug(
                "alice@localhost", {"id": 99, "provider": "matrix", "space_slug": "mx_1_space"})
        finally:
            if saved is None:
                sys.modules.pop("hg_panel.spaces", None)
            else:
                sys.modules["hg_panel.spaces"] = saved
        self.assertEqual(slug, "mx_2_space")
        self.assertEqual(removed, ["mx_1_space"])

    def test_two_matrix_accounts_get_distinct_room_jids(self):
        aid1 = self.db.create_account("alice@localhost", "matrix", "u1", status="active")
        aid2 = self.db.create_account("prada@localhost", "matrix", "u2", status="active")
        key = "!SameRoom:localhost"
        m1 = self.svc._map_dialogs_to_rooms(
            {"id": aid1, "provider": "matrix", "space_slug": "mx_1_space"},
            [{"id": key, "type": "group", "title": "R", "import_enabled": 1}],
            "mx_1_space", provider="matrix")
        m2 = self.svc._map_dialogs_to_rooms(
            {"id": aid2, "provider": "matrix", "space_slug": "mx_2_space"},
            [{"id": key, "type": "group", "title": "R", "import_enabled": 1}],
            "mx_2_space", provider="matrix")
        self.assertNotEqual(m1[0]["room_jid"], m2[0]["room_jid"])
        self.assertIsNotNone(self.db.get_room_mapping(aid1, key))
        self.assertIsNotNone(self.db.get_room_mapping(aid2, key))

    def test_health_and_status(self):
        status, data = self._request("GET", "/health")
        self.assertEqual(status, 200)
        self.assertTrue(data["ok"])
        self.assertEqual(data["mode"], "mock")

        status, data = self._request("GET", "/status?owner_jid=alice@localhost&provider=telegram")
        self.assertEqual(status, 200)
        self.assertTrue(data["ok"])
        self.assertEqual(data["status"]["total_accounts"], 0)

    def test_mock_login_dialogs_sync_disconnect_flow(self):
        owner = "alice@localhost"
        # start
        status, data = self._request("POST", "/link/start", {
            "owner_jid": owner, "provider": "telegram", "phone": "+79990001122",
        })
        self.assertEqual(status, 200)
        self.assertTrue(data["ok"])
        self.assertEqual(data["step"], "awaiting_code")
        code_hash = data["code_hash"]
        self.assertTrue(code_hash)

        # confirm code
        status, data = self._request("POST", "/link/code", {
            "owner_jid": owner, "provider": "telegram", "code": "12345",
        })
        self.assertEqual(status, 200)
        self.assertTrue(data["ok"])
        self.assertEqual(data["step"], "authorized")
        acc = data["account"]
        self.assertEqual(acc["status"], "active")
        self.assertEqual(acc["provider"], "telegram")

        # dialogs refresh
        status, data = self._request("GET", f"/dialogs?owner_jid={owner}&provider=telegram&refresh=1")
        self.assertEqual(status, 200)
        self.assertTrue(data["ok"])
        self.assertGreaterEqual(len(data["dialogs"]), 2)
        chat_ids = [d["external_chat_id"] for d in data["dialogs"]]

        # select subset
        status, data = self._request("POST", "/dialogs/select", {
            "owner_jid": owner, "provider": "telegram", "chat_ids": [chat_ids[0]], "enabled": True,
        })
        self.assertEqual(status, 200)
        self.assertTrue(data["ok"])

        # sync creates mappings
        status, data = self._request("POST", "/sync", {
            "owner_jid": owner, "provider": "telegram", "limit": 50,
        })
        self.assertEqual(status, 200)
        self.assertTrue(data["ok"])
        self.assertEqual(data["mappings_count"], 1)
        self.assertEqual(data["synced_chat_ids"], [chat_ids[0]])
        # deterministic room jid
        kinds = {m["external_chat_id"]: m["room_jid"] for m in data["mappings"]}
        self.assertTrue(any(v.startswith("hydra-tg-") and v.endswith("@conference.localhost") for v in kinds.values()))

        # explicit chat_ids selection overrides previous checkboxes
        status, data = self._request("POST", "/sync", {
            "owner_jid": owner, "provider": "telegram", "chat_ids": chat_ids[:2],
        })
        self.assertEqual(status, 200)
        self.assertEqual(set(data["synced_chat_ids"]), set(chat_ids[:2]))

        # disconnect
        status, data = self._request("POST", "/disconnect", {
            "owner_jid": owner, "provider": "telegram",
        })
        self.assertEqual(status, 200)
        self.assertTrue(data["ok"])
        self.assertEqual(data["disabled_accounts"], 1)

        status, data = self._request("GET", f"/status?owner_jid={owner}&provider=telegram")
        self.assertEqual(status, 200)
        self.assertEqual(data["active_account"]["status"], "disabled")

    def test_password_step_mock(self):
        owner = "bob@localhost"
        status, data = self._request("POST", "/link/start", {
            "owner_jid": owner, "provider": "telegram", "phone": "+79990002233",
        })
        self.assertEqual(status, 200)
        code_hash = data["code_hash"]

        # special mock code triggers 2FA
        status, data = self._request("POST", "/link/code", {
            "owner_jid": owner, "provider": "telegram", "code": "000000",
        })
        self.assertEqual(status, 200)
        self.assertEqual(data["step"], "awaiting_password")

        status, data = self._request("POST", "/link/password", {
            "owner_jid": owner, "provider": "telegram", "password": "hunter2",
        })
        self.assertEqual(status, 200)
        self.assertEqual(data["step"], "authorized")
        self.assertEqual(data["account"]["status"], "active")


if __name__ == "__main__":
    unittest.main()
