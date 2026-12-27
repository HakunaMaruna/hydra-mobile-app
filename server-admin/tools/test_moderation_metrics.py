"""Тесты P4: метрики модерации + best-effort уведомления.

Прогон: cd server-admin && PYTHONDONTWRITEBYTECODE=1 PYTHONPATH=. python3 tools/test_moderation_metrics.py
"""
import json
import os
import tempfile
import unittest
from unittest.mock import patch

# Импортируем локальный пакет первым (api.py может добавить /opt/... в sys.path).
import hg_panel  # noqa: F401


class ModerationMetricsTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        os.environ["CATALOG_DATA_DIR"] = self.tmp.name
        # Чистый импорт модулей каталога на изолированном сторадже.
        import importlib
        import hg_panel.catalog as cat
        import hg_panel.submissions as sub
        importlib.reload(cat)
        importlib.reload(sub)
        self.cat = cat
        self.sub = sub

    def _seed_item(self, owner="alice@localhost", item_id="app1", status="draft"):
        now = self.cat._now()
        item = {
            "id": item_id, "type": "miniapp", "title": "Test App", "owner": owner,
            "status": status, "url": "https://example.com", "short_name": item_id[:32],
            "created_at": now, "updated_at": now,
        }
        items = self.cat._load_items_locked() or {}
        items[item_id] = item
        self.cat._save_json(self.cat.CATALOG_ITEMS_FILE, items)
        return item

    def _seed_submission(self, item_id, owner="alice@localhost", status="pending",
                         submitted_at="2026-12-20T10:00:00Z", decided_at=None, note=""):
        subs = self.sub._load_map(self.sub.SUBMISSIONS_FILE)
        sid = "sub-" + str(len(subs) + 1)
        subs[sid] = {
            "id": sid, "item_id": item_id, "owner": owner, "status": status,
            "submitted_at": submitted_at, "decided_at": decided_at,
            "reviewer": "admin" if decided_at else "", "review_note": note,
            "revision": 1, "created_at": submitted_at,
        }
        self.cat._save_json(self.sub.SUBMISSIONS_FILE, subs)
        return sid

    def test_metrics_empty(self):
        m = self.sub.moderation_metrics()
        self.assertEqual(m["submissions"]["total"], 0)
        self.assertEqual(m["queue_pending"], 0)
        self.assertIsNone(m["submissions"]["avg_review_sec"])
        self.assertIsNone(m["submissions"]["reject_rate_pct"])

    def test_metrics_counts_and_avg_review(self):
        self._seed_item("alice@localhost", "app1", "published")
        self._seed_item("bob@localhost", "app2", "rejected")
        self._seed_submission("app1", "alice@localhost", "approved",
                              "2026-12-20T10:00:00Z", "2026-12-20T11:00:00Z")
        self._seed_submission("app2", "bob@localhost", "rejected",
                              "2026-12-20T10:00:00Z", "2026-12-20T10:30:00Z", note="bad")
        self._seed_submission("app3", "c@localhost", "pending",
                              "2026-12-20T12:00:00Z", None)
        m = self.sub.moderation_metrics()
        s = m["submissions"]
        self.assertEqual(s["total"], 3)
        self.assertEqual(s["by_status"]["approved"], 1)
        self.assertEqual(s["by_status"]["rejected"], 1)
        self.assertEqual(s["by_status"]["pending"], 1)
        self.assertEqual(s["decided"], 2)
        self.assertEqual(s["reject_rate_pct"], 50.0)
        # avg of 3600 and 1800 = 2700
        self.assertEqual(s["avg_review_sec"], 2700)
        self.assertEqual(s["median_review_sec"], 2700)
        self.assertGreaterEqual(m["queue_pending"], 1)

    def test_metrics_includes_appeals_and_comments(self):
        # appeal
        appeals = {
            "ap-1": {"id": "ap-1", "item_id": "app1", "owner": "a@localhost", "status": "open",
                     "created_at": "2026-12-20T10:00:00Z"}
        }
        self.cat._save_json(self.sub.APPEALS_FILE, appeals)
        # comment pending
        comments = {"app1": [{"id": "c1", "status": "pending", "text": "hi", "ts": "2026-12-20T10:00:00Z"}]}
        self.cat._save_json(self.cat.CATALOG_COMMENTS_FILE, comments)
        m = self.sub.moderation_metrics()
        self.assertEqual(m["appeals"]["by_status"]["open"], 1)
        self.assertEqual(m["comments"]["by_status"]["pending"], 1)
        self.assertEqual(m["queue_pending"], 2)


class ModerationNotifyTest(unittest.TestCase):
    def test_notify_disabled_by_env(self):
        import importlib, api as api_mod
        importlib.reload(api_mod)
        with patch.dict(os.environ, {"CATALOG_MOD_NOTIFY": "0"}):
            ok = api_mod._catalog_mod_notify("alice@localhost", "approved", "app1", "App", "")
        self.assertFalse(ok)

    def test_notify_no_token(self):
        import importlib, api as api_mod
        import hg_panel.alerts as alerts
        importlib.reload(api_mod)
        with patch.dict(os.environ, {"CATALOG_MOD_NOTIFY": "1"}):
            with patch.object(alerts, "_alert_bot_token", return_value=""):
                ok = api_mod._catalog_mod_notify("alice@localhost", "approved", "app1", "App", "")
        self.assertFalse(ok)

    def test_notify_sends_payload(self):
        import importlib, api as api_mod
        import hg_panel.alerts as alerts
        importlib.reload(api_mod)
        captured = {}

        class FakeResp:
            def read(self, n=-1):
                return b'{"ok":true}'
            def __enter__(self):
                return self
            def __exit__(self, *a):
                return False

        def fake_urlopen(req, timeout=0):
            captured["url"] = req.full_url
            captured["body"] = json.loads(req.data.decode("utf-8"))
            captured["auth"] = req.get_header("Authorization")
            captured["timeout"] = timeout
            return FakeResp()

        with patch.dict(os.environ, {"CATALOG_MOD_NOTIFY": "1"}):
            with patch.object(alerts, "_alert_bot_token", return_value="TOKEN123"):
                with patch.object(alerts, "ALERT_BOT_API", "http://127.0.0.1:8789"):
                    with patch("urllib.request.urlopen", side_effect=fake_urlopen):
                        ok = api_mod._catalog_mod_notify("alice@localhost", "rejected", "app1", "My App", "bad desc")
        self.assertTrue(ok)
        self.assertIn("/v1/bot/sendMessage", captured["url"])
        self.assertEqual(captured["body"]["chat_id"], "alice@localhost")
        self.assertEqual(captured["auth"], "Bearer TOKEN123")
        self.assertIn("My App", captured["body"]["text"])
        self.assertIn("bad desc", captured["body"]["text"])

    def test_notify_never_raises(self):
        import importlib, api as api_mod
        import hg_panel.alerts as alerts
        importlib.reload(api_mod)
        with patch.dict(os.environ, {"CATALOG_MOD_NOTIFY": "1"}):
            with patch.object(alerts, "_alert_bot_token", return_value="TOKEN123"):
                with patch.object(alerts, "ALERT_BOT_API", "http://127.0.0.1:8789"):
                    with patch("urllib.request.urlopen", side_effect=RuntimeError("boom")):
                        ok = api_mod._catalog_mod_notify("alice@localhost", "approved", "app1", "App", "")
        self.assertFalse(ok)


if __name__ == "__main__":
    unittest.main()
