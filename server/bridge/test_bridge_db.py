import os
import tempfile
import unittest


class BridgeDbTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        os.environ["BRIDGE_DB"] = os.path.join(self.tmp.name, "bridge.db")
        # reload module state
        import bridge_db as db
        db._READY = False
        db.BRIDGE_DB = os.environ["BRIDGE_DB"]
        self.db = db
        self.db.init_db()

    def tearDown(self):
        self.tmp.cleanup()

    def test_login_state_ttl(self):
        self.db.upsert_login_state("alice@localhost", "telegram", "awaiting_phone", ttl_sec=600)
        st = self.db.get_login_state("alice@localhost", "telegram")
        self.assertIsNotNone(st)
        self.assertEqual(st["step"], "awaiting_phone")
        self.db.clear_login_state("alice@localhost", "telegram")
        self.assertIsNone(self.db.get_login_state("alice@localhost", "telegram"))

    def test_account_lifecycle(self):
        aid = self.db.create_account("alice@localhost", "telegram", status="pending")
        self.assertTrue(aid > 0)
        accs = self.db.list_accounts("alice@localhost")
        self.assertEqual(len(accs), 1)
        self.assertEqual(accs[0]["status"], "pending")
        self.db.set_account_status(aid, "disabled")
        self.assertEqual(self.db.get_account(aid)["status"], "disabled")

    def test_deterministic_room_jid_mapping(self):
        self.assertEqual(
            self.db.deterministic_room_jid("telegram", "user", "12345"),
            "hydra-tg-u12345@conference.localhost",
        )
        self.assertEqual(
            self.db.deterministic_room_jid("telegram", "channel", "777"),
            "hydra-tg-ch777@conference.localhost",
        )
        self.assertEqual(
            self.db.deterministic_room_jid("telegram", "supergroup", "9000"),
            "hydra-tg-s9000@conference.localhost",
        )

    def test_account_scoped_room_jid_and_cross_account_collision(self):
        jid1 = self.db.deterministic_room_jid(
            "matrix", "group", "!Room:localhost", account_id=2)
        jid2 = self.db.deterministic_room_jid(
            "matrix", "group", "!Room:localhost", account_id=3)
        self.assertTrue(jid1.startswith("hydra-mx-a2-"))
        self.assertTrue(jid2.startswith("hydra-mx-a3-"))
        self.assertNotEqual(jid1, jid2)
        aid1 = self.db.create_account("alice@localhost", "matrix", "u1", status="active")
        aid2 = self.db.create_account("prada@localhost", "matrix", "u2", status="active")
        self.db.upsert_room_mapping(aid1, "!Room:localhost", jid1, external_chat_type="group", title="A")
        # Another account must never overwrite this mapping/JID.
        with self.assertRaises(ValueError):
            self.db.upsert_room_mapping(aid2, "!Room:localhost", jid1, external_chat_type="group", title="B")
        self.assertEqual(self.db.get_room_mapping(aid1, "!Room:localhost")["title"], "A")
        self.assertIsNone(self.db.get_room_mapping(aid2, "!Room:localhost"))
        # Its own scoped JID is stored separately and existing JID stays stable.
        rid2 = self.db.upsert_room_mapping(aid2, "!Room:localhost", jid2, external_chat_type="group", title="B")
        self.assertTrue(rid2 > 0)
        self.db.upsert_room_mapping(aid2, "!Room:localhost", jid1, external_chat_type="group", title="B2")
        self.assertEqual(self.db.get_room_mapping(aid2, "!Room:localhost")["room_jid"], jid2)
        self.assertEqual(self.db.get_room_mapping(aid2, "!Room:localhost")["title"], "B2")

    def test_room_mapping_and_dedup(self):
        aid = self.db.create_account("alice@localhost", "telegram", status="active")
        rid = self.db.upsert_room_mapping(aid, "123", "hydra-tg-u123@conference.localhost",
                                          external_chat_type="user", title="Alice TG", import_enabled=1)
        self.assertTrue(rid > 0)
        room = self.db.get_room_mapping(aid, "123")
        self.assertEqual(room["room_jid"], "hydra-tg-u123@conference.localhost")
        # dedup
        self.assertTrue(self.db.record_message(aid, "123", "m1", "in", xmpp_id="x1"))
        self.assertFalse(self.db.record_message(aid, "123", "m1", "in", xmpp_id="x1-dup"))
        self.assertTrue(self.db.record_message(aid, "123", "m1", "out", xmpp_id="x2"))
        self.assertTrue(self.db.has_message(aid, "123", "m1", "in"))
        self.assertFalse(self.db.has_message(aid, "123", "m2", "in"))
        self.assertEqual(self.db.get_external_msg_id_by_xmpp(aid, "123", "x1"), "m1")
        self.assertEqual(self.db.get_latest_outgoing_xmpp_id_up_to(aid, "123", 2), "x2")
        self.assertEqual(self.db.get_latest_outgoing_xmpp_id_up_to(aid, "123", 0), "")

    def test_push_endpoints(self):
        self.assertTrue(self.db.register_push_endpoint(
            "alice@localhost", "https://hydra.h2onetwork.pro/ntfy/topic1", "app.alice"))
        self.assertTrue(self.db.register_push_endpoint(
            "alice@localhost", "https://hydra.h2onetwork.pro/ntfy/topic2", "app.alice"))
        eps = self.db.list_push_endpoints("alice@localhost")
        self.assertEqual(len(eps), 2)
        self.assertEqual(eps[0]["endpoint"], "https://hydra.h2onetwork.pro/ntfy/topic1")
        # Upsert same endpoint does not duplicate.
        self.assertTrue(self.db.register_push_endpoint(
            "alice@localhost", "https://hydra.h2onetwork.pro/ntfy/topic1", "app2"))
        self.assertEqual(len(self.db.list_push_endpoints("alice@localhost")), 2)
        self.assertEqual(self.db.unregister_push_endpoint(
            "alice@localhost", "https://hydra.h2onetwork.pro/ntfy/topic1"), 1)
        self.assertEqual(len(self.db.list_push_endpoints("alice@localhost")), 1)
        self.assertEqual(self.db.unregister_push_endpoint("alice@localhost"), 1)
        self.assertEqual(self.db.list_push_endpoints("alice@localhost"), [])

    def test_dialog_cache(self):
        aid = self.db.create_account("alice@localhost", "telegram", status="active")
        n = self.db.upsert_dialog_cache(aid, [
            {"id": "u1", "type": "user", "title": "A", "last_msg_ts": 10},
            {"id": "c2", "type": "chat", "title": "B", "last_msg_ts": 20},
        ])
        self.assertEqual(n, 2)
        dialogs = self.db.list_dialog_cache(aid)
        self.assertEqual(len(dialogs), 2)
        self.assertEqual(dialogs[0]["external_chat_id"], "c2")
        self.assertTrue(self.db.set_dialog_import_enabled(aid, "u1", False))


class BridgeCryptoTests(unittest.TestCase):
    def test_encrypt_decrypt_roundtrip(self):
        os.environ["HG_BRIDGE_KEY"] = "test-secret-key"
        from bridge_crypto import encrypt_text, decrypt_text
        ct, nonce = encrypt_text('{"session":"abc"}')
        self.assertNotIn("abc", ct)
        pt = decrypt_text(ct, nonce)
        self.assertEqual(pt, '{"session":"abc"}')


if __name__ == "__main__":
    unittest.main()
