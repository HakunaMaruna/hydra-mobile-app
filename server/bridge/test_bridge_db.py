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
