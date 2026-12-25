import hashlib
import json
import os
import sys
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
BOTAPI = os.path.dirname(HERE)
REPO = os.path.abspath(os.path.join(BOTAPI, "..", ".."))
for p in (BOTAPI, os.path.join(REPO, "server-admin")):
    if p not in sys.path:
        sys.path.insert(0, p)

os.environ.setdefault("MINIAPP_SECRET", "test-shared-secret")
import botsecrets
from hg_panel import miniapps


class BotSecretsTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self._old = (botsecrets.SECRETS_FILE, botsecrets.MASTER_KEY_FILE,
                     botsecrets.LOCK_FILE)
        botsecrets.SECRETS_FILE = os.path.join(self.tmp.name, "secrets.json")
        botsecrets.MASTER_KEY_FILE = os.path.join(self.tmp.name, "master.key")
        botsecrets.LOCK_FILE = botsecrets.SECRETS_FILE + ".lock"

    def tearDown(self):
        botsecrets.SECRETS_FILE, botsecrets.MASTER_KEY_FILE, botsecrets.LOCK_FILE = self._old

    def test_encrypted_roundtrip(self):
        botsecrets.set_bot_secret("demo_bot", xmpp_password="xpw", api_token="hbot_demo_x")
        self.assertEqual(botsecrets.get_xmpp_password("demo_bot"), "xpw")
        self.assertEqual(botsecrets.get_api_token("demo_bot"), "hbot_demo_x")
        raw = open(botsecrets.SECRETS_FILE).read()
        self.assertNotIn("xpw", raw)
        self.assertNotIn("hbot_demo_x", raw)

    def test_migrate_legacy(self):
        bots_file = os.path.join(self.tmp.name, "bots.json")
        legacy = "legacy-token-123"
        with open(bots_file, "w") as f:
            json.dump({"old_bot": {"owner": "a@localhost", "token": legacy,
                                   "token_sha256": hashlib.sha256(legacy.encode()).hexdigest()}}, f)
        self.assertEqual(botsecrets.migrate_legacy_bots(bots_file), 1)
        rec = json.load(open(bots_file))["old_bot"]
        self.assertNotIn("token", rec)
        self.assertEqual(rec["api_token_sha256"], hashlib.sha256(legacy.encode()).hexdigest())
        self.assertEqual(botsecrets.get_api_token("old_bot"), legacy)
        self.assertEqual(botsecrets.migrate_legacy_bots(bots_file), 0)


class InitDataTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self._old = (botsecrets.SECRETS_FILE, botsecrets.MASTER_KEY_FILE,
                     botsecrets.LOCK_FILE)
        botsecrets.SECRETS_FILE = os.path.join(self.tmp.name, "secrets.json")
        botsecrets.MASTER_KEY_FILE = os.path.join(self.tmp.name, "master.key")
        botsecrets.LOCK_FILE = botsecrets.SECRETS_FILE + ".lock"
        botsecrets.set_bot_secret("demo_bot", api_token="hbot_demo_secret")

    def tearDown(self):
        botsecrets.SECRETS_FILE, botsecrets.MASTER_KEY_FILE, botsecrets.LOCK_FILE = self._old

    def test_v2_sign_verify_and_audience(self):
        init_data, _ = miniapps.sign_init_data_v2(
            "hbot_demo_secret", "alice@localhost", "demo_bot", app_id="weather_app")
        ok, data = miniapps.verify_init_data(init_data, expected_bot="demo_bot",
                                             expected_app_id="weather_app")
        self.assertTrue(ok, data)
        self.assertEqual(data["user"], "alice@localhost")
        ok2, _ = miniapps.verify_init_data(init_data, expected_app_id="other_app")
        self.assertFalse(ok2)
        # Чужой токен не подходит.
        bad, _ = miniapps.sign_init_data_v2("other_token", "alice@localhost", "demo_bot")
        self.assertFalse(miniapps.verify_init_data(bad)[0])

    def test_legacy_sign_verify(self):
        dcs = "\n".join("%s=%s" % (k, v) for k, v in sorted(
            {"user": "alice@localhost", "auth_date": "1790000000", "query_id": "q"}.items()))
        h = __import__("hmac").new(b"test-shared-secret", dcs.encode(), hashlib.sha256).hexdigest()
        import urllib.parse
        init_data = urllib.parse.urlencode({
            "user": "alice@localhost", "auth_date": "1790000000", "query_id": "q", "hash": h})
        # auth_date старый — проверка свежести отклонит; проверяем подпись с max_age=0-сценарием
        ok, _ = miniapps.verify_init_data(init_data, max_age=10**12)
        self.assertTrue(ok)


if __name__ == "__main__":
    unittest.main()
