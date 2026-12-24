"""Тесты hg_panel.submissions: конвейер пре-модерации каталога (P0).

Пути модулей патчим на tempdir (как в test_catalog.py). Лендинг-каталог указываем
на несуществующий файл, чтобы стартовый seed был пустым и тесты были детерминированы.
"""
import os
import tempfile
import unittest

from hg_panel import catalog, submissions


def payload(**kw):
    """Базовый валидный payload черновика; поля переопределяются kwargs."""
    p = {
        "id": "my_app", "type": "miniapp", "title": "My App", "subtitle": "sub",
        "description": "desc", "url": "https://example.com/app", "icon": "i.png",
        "photo": "p.png", "screenshots": ["https://example.com/1.png"],
        "category": "utilities", "tags": ["news"], "short_name": "my_app",
    }
    p.update(kw)
    return p


class SubmissionsTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        d = self.tmp.name
        self._saved = []

        def patch(module, name, value):
            self._saved.append((module, name, getattr(module, name)))
            setattr(module, name, value)

        patch(catalog, "LANDING_CATALOG_JSON", os.path.join(d, "no_landing.json"))
        for name, fname in (("CATALOG_ITEMS_FILE", "items.json"),
                            ("CATALOG_STATS_FILE", "stats.json"),
                            ("CATALOG_RATINGS_FILE", "ratings.json"),
                            ("CATALOG_COMMENTS_FILE", "comments.json"),
                            ("CATALOG_USER_ITEMS_FILE", "user_items.json"),
                            ("CATALOG_REPORTS_FILE", "reports.json"),
                            ("CATALOG_CATEGORIES_FILE", "categories.json")):
            patch(catalog, name, os.path.join(d, fname))
        patch(submissions, "SUBMISSIONS_FILE", os.path.join(d, "submissions.json"))
        patch(submissions, "MODERATION_LOG_FILE", os.path.join(d, "moderation_log.json"))
        patch(submissions, "APPEALS_FILE", os.path.join(d, "appeals.json"))
        # Боты (виртуальный слой public_api.public_bots) не должны влиять на seed-ожидания.
        patch(catalog, "_public_bot_items", lambda: {})
        catalog._ITEMS_CACHE = None

    def tearDown(self):
        for module, name, value in reversed(self._saved):
            setattr(module, name, value)
        catalog._ITEMS_CACHE = None

    # --- помощники -----------------------------------------------------------
    def _create(self, owner="alice@localhost", **kw):
        item, err = submissions.create_draft(owner, payload(**kw))
        self.assertIsNone(err, "create_draft failed: %r" % (err,))
        return item

    def _submit(self, owner="alice@localhost", item_id="my_app"):
        sub, err = submissions.submit(owner, item_id)
        self.assertIsNone(err, "submit failed: %r" % (err,))
        return sub

    def _publish(self, owner="alice@localhost", item_id="my_app", actor="admin"):
        sub = self._submit(owner, item_id)
        approved, err = submissions.approve(actor, sub["id"])
        self.assertIsNone(err, "approve failed: %r" % (err,))
        return approved

    def _reject_item(self, owner="alice@localhost", item_id="my_app", actor="admin"):
        create = self._create(owner)
        sub = self._submit(owner, item_id)
        rejected, err = submissions.reject(actor, sub["id"], "spam")
        self.assertIsNone(err)
        return create, rejected


    # --- owner flow ----------------------------------------------------------
    def test_draft_submit_approve_flow(self):
        item = self._create()
        self.assertEqual("draft", item["status"])
        self.assertEqual("alice@localhost", item["owner"])
        self.assertFalse(item["is_featured"])
        self.assertEqual(0, catalog.catalog_list()["total"])
        self.assertIsNone(catalog.catalog_get("my_app"))

        sub = self._submit()
        self.assertEqual("pending", sub["status"])
        self.assertEqual(1, sub["revision"])
        self.assertEqual("My App", sub["payload"]["title"])
        # item ушёл в pending и публично не виден
        status, err = submissions.item_status("alice@localhost", "my_app")
        self.assertIsNone(err)
        self.assertEqual("pending", status["status"])
        self.assertEqual("pending", status["submission"]["status"])
        self.assertEqual(0, catalog.catalog_list()["total"])

        approved = submissions.approve("admin", sub["id"])
        self.assertIsNone(approved[1])
        self.assertEqual("approved", approved[0]["status"])
        self.assertEqual("admin", approved[0]["reviewer"])
        self.assertEqual(1, catalog.catalog_list()["total"])
        self.assertIsNotNone(catalog.catalog_get("my_app"))
        # приватные поля ревью не утекают в публичную карточку
        self.assertNotIn("review_note", catalog.catalog_get("my_app")["item"])

    def test_reject_requires_note_then_resubmit_revision(self):
        self._create()
        sub = self._submit()
        self.assertEqual((None, "note_required"), submissions.reject("admin", sub["id"], "   "))
        rejected, err = submissions.reject("admin", sub["id"], "Плохое описание")
        self.assertIsNone(err)
        self.assertEqual("rejected", rejected["status"])
        status, _ = submissions.item_status("alice@localhost", "my_app")
        self.assertEqual("rejected", status["status"])
        self.assertEqual("Плохое описание", status["review_note"])

        # отклонённый черновик можно править и отправить заново: revision +1
        upd, err = submissions.update_draft("alice@localhost", "my_app", {"title": "Fixed"})
        self.assertIsNone(err)
        self.assertEqual("Fixed", upd["title"])
        resub = self._submit()
        self.assertEqual("pending", resub["status"])
        self.assertEqual(2, resub["revision"])
        self.assertEqual(sub["id"], resub["id"])  # переиспользуем запись

    def test_withdraw_returns_item_to_draft(self):
        self._create()
        sub = self._submit()
        wd, err = submissions.withdraw("alice@localhost", "my_app")
        self.assertIsNone(err)
        self.assertEqual("withdrawn", wd["status"])
        self.assertEqual(sub["id"], wd["id"])
        status, _ = submissions.item_status("alice@localhost", "my_app")
        self.assertEqual("draft", status["status"])
        # после отзыва item снова можно править/отправить
        self.assertEqual((None, "bad_status"), submissions.withdraw("alice@localhost", "my_app"))

    def test_ownership_is_enforced(self):
        self._create(owner="alice@localhost")
        self.assertEqual(
            (None, "forbidden"),
            submissions.update_draft("bob@localhost", "my_app", {"title": "x"}))
        self.assertEqual((None, "forbidden"), submissions.delete_item("bob@localhost", "my_app"))
        self.assertEqual((None, "forbidden"), submissions.submit("bob@localhost", "my_app"))
        self.assertEqual((None, "forbidden"), submissions.file_appeal("bob@localhost", "my_app", "help"))
        # чужой не видит статус
        self.assertEqual((None, "not_found"), submissions.item_status("bob@localhost", "my_app"))
        # апелляция доступна только на rejected/hidden/moderation
        self.assertEqual((None, "bad_status"), submissions.file_appeal("alice@localhost", "my_app", "help"))


    # --- moderation ----------------------------------------------------------
    def test_comments_are_pre_moderated(self):
        self._create()
        self._publish()
        comment, err = catalog.catalog_add_comment("my_app", "bob@localhost", "bob", "Отлично", 5)
        self.assertIsNone(err)
        self.assertEqual("pending", comment["status"])
        # публично не виден, но попадает в очередь модерации
        page, total = catalog.catalog_get_comments("my_app")
        self.assertEqual(0, total)
        self.assertEqual([], page)
        pending = submissions.queue_list(kind="comment", status="pending")
        self.assertEqual(1, pending["total"])
        self.assertEqual("comment", pending["entries"][0]["kind"])

        approved, err = submissions.approve_comment("admin", comment["id"], note="ok")
        self.assertIsNone(err)
        self.assertEqual("published", approved["status"])
        page, total = catalog.catalog_get_comments("my_app")
        self.assertEqual(1, total)
        self.assertEqual("Отлично", page[0]["text"])
        # отклонённый комментарий также уходит из очереди
        c2, _ = catalog.catalog_add_comment("my_app", "bob@localhost", "bob", "spam")
        rejected, err = submissions.reject_comment("admin", c2["id"])
        self.assertIsNone(err)
        self.assertEqual("rejected", rejected["status"])
        self.assertEqual(0, submissions.queue_list(kind="comment", status="pending")["total"])

    def test_appeals_flow_and_resolution(self):
        self._reject_item()
        appeal, err = submissions.file_appeal("alice@localhost", "my_app", "please review")
        self.assertIsNone(err)
        self.assertEqual("open", appeal["status"])
        # не более одной открытой апелляции на item
        self.assertEqual((None, "too_many"),
                         submissions.file_appeal("alice@localhost", "my_app", "again"))
        self.assertEqual((None, "empty"),
                         submissions.file_appeal("alice@localhost", "my_app", "  "))
        listed = submissions.list_appeals()
        self.assertEqual(1, listed["total"])
        self.assertEqual(1, listed["counts"]["open"])
        self.assertEqual((None, "bad_status"),
                         submissions.resolve_appeal("admin", appeal["id"], "maybe"))

        resolved, err = submissions.resolve_appeal("admin", appeal["id"], "accepted", note="ok")
        self.assertIsNone(err)
        self.assertEqual("accepted", resolved["status"])
        self.assertEqual("admin", resolved["resolver"])
        status, _ = submissions.item_status("alice@localhost", "my_app")
        self.assertEqual("pending", status["status"])  # отправлено на повторное ревью
        self.assertEqual("appeal accepted", status["review_note"])
        self.assertEqual(0, submissions.list_appeals(status="open")["total"])

    def test_queue_aggregates_and_log_records(self):
        self._create()
        sub = self._submit()
        catalog.catalog_add_comment("my_app", "bob@localhost", "bob", "hi")
        queue = submissions.queue_list()
        self.assertEqual(2, queue["total"])
        self.assertEqual(1, queue["counts"]["submission"])
        self.assertEqual(1, queue["counts"]["comment"])
        # pending-очередь апелляции не включает (апелляций тут и нет)
        self.assertNotIn("appeal", queue["counts"])
        entry, err = submissions.queue_get(sub["id"])
        self.assertIsNone(err)
        self.assertEqual("submission", entry["kind"])
        # Карточка модератора получает полные метаданные заявки.
        self.assertEqual("https://example.com/app", entry["url"])
        self.assertEqual("desc", entry["description"])
        self.assertEqual(["news"], entry["tags"])
        self.assertEqual(["https://example.com/1.png"], entry["screenshots"])
        self.assertEqual(1, entry["revision"])
        # После отклонения причина и ревьюер видны в той же записи.
        submissions.reject("admin", sub["id"], "нужно описание")
        rejected, _ = submissions.queue_get(sub["id"])
        self.assertEqual("rejected", rejected["status"])
        self.assertEqual("нужно описание", rejected["review_note"])
        self.assertEqual("admin", rejected["reviewer"])
        self.assertEqual((None, "not_found"), submissions.queue_get("missing"))
        # журнал непустой после действий
        log = submissions.log_list()
        actions = [e["action"] for e in log["entries"]]
        self.assertIn("draft_create", actions)
        self.assertIn("submit", actions)

    def test_validation_codes(self):
        self.assertEqual((None, "bad_user"), submissions.create_draft("", payload()))
        self.assertEqual((None, "bad_id"),
                         submissions.create_draft("alice@localhost", payload(id="Bad ID!")))
        self.assertEqual((None, "bad_title"),
                         submissions.create_draft("alice@localhost", payload(title="")))
        self.assertEqual((None, "bad_url"),
                         submissions.create_draft("alice@localhost", payload(url="http://x")))
        self.assertEqual((None, "bad_short_name"),
                         submissions.create_draft("alice@localhost", payload(short_name="ab")))
        self.assertEqual((None, "bad_screenshots"),
                         submissions.create_draft("alice@localhost",
                                                  payload(screenshots=["http://x"])))
        self._create()
        self.assertEqual((None, "exists"),
                         submissions.create_draft("alice@localhost", payload()))
        self.assertEqual((None, "bad_short_name"),
                         submissions.create_draft("alice@localhost",
                                                  payload(id="other_app", short_name="my_app")))
        # невалидный item_id в админских операциях
        self.assertEqual((None, "not_found"), submissions.set_item_status("admin", "nope", "hidden"))
        self.assertEqual((None, "bad_status"), submissions.set_item_status("admin", "my_app", "nope"))

    def test_admin_list_items_and_feature(self):
        self._create(id="a_app", short_name="a_app")
        self._create(id="b_app", short_name="b_app")
        listed = submissions.list_items()
        self.assertEqual(2, listed["total"])
        self.assertEqual(2, listed["counts"].get("draft"))
        featured, err = submissions.set_feature("admin", "a_app", featured=True, recommended=True)
        self.assertIsNone(err)
        self.assertTrue(featured["is_featured"])
        self.assertTrue(featured["is_recommended"])
        hidden, err = submissions.set_item_status("admin", "a_app", "hidden", note="rule")
        self.assertIsNone(err)
        self.assertEqual("hidden", hidden["status"])
        self.assertEqual("rule", hidden["review_note"])
        self.assertEqual(1, submissions.list_items(status="hidden")["total"])
        self.assertEqual((None, "not_found"), submissions.set_feature("admin", "nope"))


if __name__ == "__main__":
    unittest.main()


