"""Тесты hg_panel.botfather_api — серверный слой BotFather mini app (P3).

Проверяем без сети: ejabberdctl (register/change_password/check_password),
список зарегистрированных пользователей и DNS-синк замоканы; хранилище ботов
указано на tempdir. Конвейер публикации (submissions/catalog) прогоняется
по-настоящему на временных путях, чтобы проверить сквозной путь «черновик →
на модерации».

Прогон: cd server-admin && PYTHONDONTWRITEBYTECODE=1 PYTHONPATH=. \
        python3 tools/test_botfather_api.py
"""
import hashlib
import os
import socket
import tempfile
import time
import unittest
from unittest import mock

import hg_panel  # noqa: F401  (сначала локальный пакет, как в test_moderation_api)

from hg_panel import botfather_api, bot_moderation, catalog, public_api, submissions


class BaseCase(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        d = self.tmp.name
        self._saved = []

        def patch(module, name, value):
            self._saved.append((module, name, getattr(module, name)))
            setattr(module, name, value)

        patch(botfather_api, "BOTS_FILE", os.path.join(d, "bots.json"))
        patch(botfather_api, "BOTS_LOCK", os.path.join(d, "bots.json.lock"))
        # Секреты ботов — тоже во временный каталог, не в /opt/botapi.
        _bs = getattr(botfather_api, "botsecrets", None)
        if _bs is not None:
            patch(_bs, "SECRETS_FILE", os.path.join(d, "secrets.json"))
            patch(_bs, "MASTER_KEY_FILE", os.path.join(d, "master.key"))
            patch(_bs, "LOCK_FILE", os.path.join(d, "secrets.json.lock"))
        self.dns_calls = []
        patch(botfather_api, "_sync_dns", lambda name, delete=False: self.dns_calls.append((name, delete)))
        patch(botfather_api, "registered_users", lambda: [])
        # Каталог/заявки — на временные файлы (см. test_submissions.setUp).
        patch(catalog, "LANDING_CATALOG_JSON", os.path.join(d, "no_landing.json"))
        patch(catalog, "LANDING_WIDGETS_JSON", os.path.join(d, "no_widgets.json"))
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
        catalog._ITEMS_CACHE = None

    def tearDown(self):
        for module, name, value in reversed(self._saved):
            setattr(module, name, value)
        catalog._ITEMS_CACHE = None

    def _ej_ok(self, rc=0):
        """Мок ej_secret_result: успех по умолчанию, rc переопределяется."""
        return mock.patch.object(botfather_api, "ej_secret_result",
                                 side_effect=lambda args, secret, timeout=8: ("", "", rc))

    def _bots_file(self):
        with open(botfather_api.BOTS_FILE, "r", encoding="utf-8") as f:
            return f.read()


class NameRulesTest(BaseCase):
    def test_valid_names(self):
        for name in ("echo_bot", "my_cool_bot", "a1_bot"):
            self.assertEqual("", botfather_api.name_problem(name), name)

    def test_invalid_names(self):
        # Кривые имена — один код (текст покажет mini app).
        for name in ("", "bot", "no_suffix", "a_bot", "1abc_bot", "ab bot",
                     "x" * 40 + "_bot", "@"):
            self.assertEqual("bad_bot_name", botfather_api.name_problem(name), name)

    def test_reserved_bot_names(self):
        self.assertEqual("reserved", botfather_api.name_problem("botfather_bot"))
        self.assertEqual("reserved", botfather_api.name_problem("support_bot"))
        # Проверка нечувствительна к регистру и @.
        self.assertEqual("reserved", botfather_api.name_problem("@BotFather_Bot"))

    def test_name_problem_is_length_and_suffix_aware(self):
        # Ровно 6 символов с _bot — минимум, допустимо.
        self.assertEqual("", botfather_api.name_problem("aa_bot"))
        # Пять символов — мало.
        self.assertEqual("bad_bot_name", botfather_api.name_problem("a_bot"))


class QuotaTest(BaseCase):
    def _rec(self, owner, created=None):
        return {"owner": owner,
                "created": created or time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())}

    def test_owner_limit(self):
        bots = {"b%d_bot" % i: self._rec("a@localhost") for i in range(botfather_api.BOT_QUOTA_PER_OWNER)}
        self.assertEqual("quota_exceeded", botfather_api.creation_denied(bots, "a@localhost"))
        # Чужие боты лимит не занимают.
        self.assertEqual("", botfather_api.creation_denied(bots, "other@localhost"))

    def test_window_limit_ignores_old_records(self):
        old = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(time.time() - 10 * 86400))
        bots = {"b%d_bot" % i: self._rec("a@localhost", old) for i in range(botfather_api.BOT_QUOTA_PER_OWNER - 1)}
        self.assertEqual("", botfather_api.creation_denied(bots, "a@localhost"))
        # Свежих записей больше суточного окна — отказ даже при неполной квоте.
        fresh = {"f%d_bot" % i: self._rec("a@localhost") for i in range(botfather_api.BOT_CREATE_MAX_PER_WINDOW)}
        self.assertEqual("quota_exceeded", botfather_api.creation_denied(fresh, "a@localhost"))


class BotViewTest(BaseCase):
    def test_token_never_returned_only_masked(self):
        view = botfather_api.bot_view("echo_bot", {
            "owner": "a@localhost", "token": "supersecrettoken1234",
            "token_sha256": "x", "public": True, "tags": "news, weather",
        })
        self.assertNotIn("token", view)
        self.assertEqual("•••1234", view["token_masked"])
        self.assertTrue(view["has_token"])
        self.assertTrue(view["public"])
        self.assertEqual("echo_bot", view["display_name"])
        self.assertEqual(["news", "weather"], view["tags"])
        self.assertEqual("https://hydrachat.online/echo_bot", view["profile_url"])

    def test_private_by_default(self):
        view = botfather_api.bot_view("echo_bot", {"owner": "a@localhost"})
        self.assertFalse(view["public"])
        self.assertFalse(view["has_token"])


class CreateBotTest(BaseCase):
    def test_create_returns_token_once_and_persists(self):
        with self._ej_ok():
            res, err = botfather_api.create_bot("a@localhost", "Echo_Bot", "эхо-бот")
        self.assertIsNone(err)
        self.assertEqual("echo_bot", res["name"])
        self.assertTrue(res["token"])
        self.assertTrue(res["bot"]["token_masked"].endswith(res["token"][-4:]))
        self.assertNotIn("token", res["bot"])
        self.assertFalse(res["bot"]["public"])
        self.assertEqual("эхо-бот", res["bot"]["description"])
        self.assertEqual([("echo_bot", False)], self.dns_calls)
        # Запись в общем формате bots.json.
        import json
        saved = json.loads(self._bots_file())
        self.assertEqual("a@localhost", saved["echo_bot"]["owner"])
        self.assertEqual(hashlib.sha256(res["token"].encode()).hexdigest(),
                         saved["echo_bot"]["token_sha256"])

    def test_rejects_invalid_and_reserved_without_touching_ejabberd(self):
        with mock.patch.object(botfather_api, "ej_secret_result") as ej:
            self.assertEqual((None, "bad_bot_name"), botfather_api.create_bot("a@localhost", "nope"))
            self.assertEqual((None, "reserved"), botfather_api.create_bot("a@localhost", "botfather_bot"))
            ej.assert_not_called()

    def test_duplicate_name_conflicts(self):
        with self._ej_ok():
            self.assertIsNone(botfather_api.create_bot("a@localhost", "echo_bot")[1])
            self.assertEqual((None, "bot_exists"), botfather_api.create_bot("b@localhost", "echo_bot"))

    def test_name_taken_by_plain_user(self):
        with mock.patch.object(botfather_api, "registered_users", lambda: ["echo_bot@localhost"]), self._ej_ok():
            self.assertEqual((None, "bot_exists"), botfather_api.create_bot("a@localhost", "echo_bot"))

    def test_register_failure_maps_to_register_failed(self):
        with mock.patch.object(botfather_api, "ej_secret_result",
                               return_value=("", "boom", 1)):
            self.assertEqual((None, "register_failed"), botfather_api.create_bot("a@localhost", "echo_bot"))
        # Неудача не должна оставить запись в файле.
        self.assertFalse(os.path.exists(botfather_api.BOTS_FILE))

    def test_quota_blocks_creation(self):
        # Суточное окно (3/сутки) ниже лимита владельца — отключаем его, чтобы
        # проверить именно лимит «не более N ботов на владельца».
        with mock.patch.object(botfather_api, "BOT_CREATE_MAX_PER_WINDOW", 0):
            for i in range(botfather_api.BOT_QUOTA_PER_OWNER):
                with self._ej_ok():
                    self.assertIsNone(botfather_api.create_bot("a@localhost", "q%d_bot" % i)[1])
            with mock.patch.object(botfather_api, "ej_secret_result") as ej:
                self.assertEqual((None, "quota_exceeded"), botfather_api.create_bot("a@localhost", "q9_bot"))
                ej.assert_not_called()


class ListAndGetTest(BaseCase):
    def setUp(self):
        super().setUp()
        with self._ej_ok():
            self.assertIsNone(botfather_api.create_bot("a@localhost", "mine_bot")[1])
            self.assertIsNone(botfather_api.create_bot("b@localhost", "theirs_bot")[1])

    def test_list_is_owner_scoped(self):
        names = [b["name"] for b in botfather_api.list_bots("a@localhost")["bots"]]
        self.assertEqual(["mine_bot"], names)
        self.assertEqual([], botfather_api.list_bots("nobody@localhost")["bots"])

    def test_get_respects_ownership(self):
        view, err = botfather_api.get_bot("a@localhost", "mine_bot")
        self.assertIsNone(err)
        self.assertEqual("mine_bot", view["name"])
        self.assertEqual((None, "forbidden"), botfather_api.get_bot("a@localhost", "theirs_bot"))
        self.assertEqual((None, "not_found"), botfather_api.get_bot("a@localhost", "ghost_bot"))


class TokenTest(BaseCase):
    def setUp(self):
        super().setUp()
        with self._ej_ok():
            self.assertIsNone(botfather_api.create_bot("a@localhost", "tst_bot")[1])

    def test_show_existing_token(self):
        res, err = botfather_api.bot_token("a@localhost", "tst_bot")
        self.assertIsNone(err)
        self.assertTrue(res["token"])

    def test_reissue_rotates_token(self):
        old, _ = botfather_api.bot_token("a@localhost", "tst_bot")
        with self._ej_ok():
            new, err = botfather_api.bot_token("a@localhost", "tst_bot", reissue=True)
        self.assertIsNone(err)
        self.assertNotEqual(old["token"], new["token"])
        again, _ = botfather_api.bot_token("a@localhost", "tst_bot")
        self.assertEqual(new["token"], again["token"])

    def test_no_token_when_only_hash_stored(self):
        import json
        with open(botfather_api.BOTS_FILE, encoding="utf-8") as f:
            bots = json.load(f)
        bots["tst_bot"].pop("token", None)
        bots["tst_bot"].pop("api_token_sha256", None)
        with open(botfather_api.BOTS_FILE, "w", encoding="utf-8") as f:
            json.dump(bots, f)
        _bs = getattr(botfather_api, "botsecrets", None)
        if _bs is not None:
            _bs.delete_bot_secret("tst_bot")
        self.assertEqual((None, "no_token"), botfather_api.bot_token("a@localhost", "tst_bot"))

    def test_reissue_requires_ownership(self):
        self.assertEqual((None, "forbidden"),
                         botfather_api.bot_token("b@localhost", "tst_bot", reissue=True))


class UpdateBotTest(BaseCase):
    def setUp(self):
        super().setUp()
        with self._ej_ok():
            self.assertIsNone(botfather_api.create_bot("a@localhost", "upd_bot")[1])

    def test_new_bot_is_approved_and_can_publish(self):
        # Модерация оставлена только для мини-приложений: бот создаётся
        # одобренным и владелец сам включает публикацию.
        self.assertEqual("approved",
                         botfather_api.list_bots("a@localhost")["bots"][0]["moderation_status"])
        self.assertEqual([], bot_moderation.list_bots("pending")["entries"])
        view, err = botfather_api.update_bot("a@localhost", "upd_bot", {"public": True})
        self.assertIsNone(err)
        self.assertTrue(view["public"])

    def test_rejected_bot_hidden_from_public_catalog(self):
        res, err = bot_moderation.reject("root", "upd_bot", "spam")
        self.assertIsNone(err)
        self.assertEqual("rejected", res["moderation_status"])
        view, err = botfather_api.update_bot("a@localhost", "upd_bot", {"public": True})
        self.assertIsNone(err)
        self.assertTrue(view["public"])
        # Даже с public=true отклонённый админом бот не попадает в каталог.
        names = [b["name"] for b in public_api.public_bots()["bots"]]
        self.assertNotIn("upd_bot", names)

    def test_update_fields_and_public_toggle(self):
        view, err = botfather_api.update_bot("a@localhost", "upd_bot", {
            "display_name": "Echo", "description": "desc", "about_text": "about",
            "tags": "news, weather", "photo": "https://ex.com/p.png",
            "category": "utilities", "commands": ["/start Запуск", "/help Помощь"],
        })
        self.assertIsNone(err)
        self.assertEqual("Echo", view["display_name"])
        self.assertEqual("desc", view["description"])
        self.assertEqual("about", view["about_text"])
        self.assertEqual(["news", "weather"], view["tags"])
        self.assertEqual("https://ex.com/p.png", view["photo"])
        self.assertEqual("utilities", view["category"])
        self.assertEqual([{"command": "start", "description": "Запуск"},
                          {"command": "help", "description": "Помощь"}], view["commands"])
        # Правка контента не отправляет бота на модерацию и не снимает публикацию.
        view, err = botfather_api.update_bot("a@localhost", "upd_bot", {"public": True})
        self.assertIsNone(err)
        self.assertTrue(view["public"])
        self.assertEqual("approved", view["moderation_status"])
        # Невалидные значения отклоняются.
        self.assertEqual((None, "bad_url"),
                         botfather_api.update_bot("a@localhost", "upd_bot", {"photo": "javascript:1"}))
        self.assertEqual((None, "bad_commands"),
                         botfather_api.update_bot("a@localhost", "upd_bot", {"commands": ["плохая"]}))

    def test_unknown_bot_and_foreign_owner(self):
        self.assertEqual((None, "not_found"), botfather_api.update_bot("a@localhost", "nope_bot", {}))
        self.assertEqual((None, "forbidden"), botfather_api.update_bot("b@localhost", "upd_bot", {}))

    def test_overlong_fields_rejected(self):
        self.assertEqual((None, "bad_about_text"),
                         botfather_api.update_bot("a@localhost", "upd_bot", {"about_text": "x" * 200}))
        self.assertEqual((None, "bad_display_name"),
                         botfather_api.update_bot("a@localhost", "upd_bot", {"display_name": "x" * 100}))


class DeleteBotTest(BaseCase):
    def setUp(self):
        super().setUp()
        import json
        with botfather_api._bots_lock():
            botfather_api._write_bots({"del_bot": {"owner": "a@localhost", "public": True,
                                                    "created": "2026-01-01T00:00:00Z"}})

    def test_owner_deletes_bot(self):
        with mock.patch.object(botfather_api, "ej_secret_result",
                               return_value=("", "", 0)):
            res, err = botfather_api.delete_bot("a@localhost", "del_bot")
        self.assertIsNone(err)
        self.assertTrue(res["deleted"])
        with botfather_api._bots_lock():
            self.assertNotIn("del_bot", botfather_api._read_bots())

    def test_foreign_and_unknown_are_rejected(self):
        self.assertEqual((None, "forbidden"), botfather_api.delete_bot("b@localhost", "del_bot"))
        self.assertEqual((None, "not_found"), botfather_api.delete_bot("a@localhost", "nope_bot"))


class PublishAppTest(BaseCase):
    def setUp(self):
        super().setUp()
        self.probe = {
            "ok": True, "status": 200, "final_url": "https://example.com/app",
            "title": "Example App", "description": "Превью приложения",
            "image": "https://example.com/og.png", "icon": "https://example.com/icon.png",
            "checked_at": 1700000000, "error": "",
        }
        self._probe_patch = mock.patch.object(
            botfather_api, "_probe_app_url", side_effect=lambda url: dict(self.probe, final_url=url))
        self._probe_patch.start()
        self.addCleanup(self._probe_patch.stop)

    def test_publish_creates_draft_and_submits_it(self):
        res, err = botfather_api.publish_app("a@localhost", {
            "title": "Мой сервис", "url": "https://example.com/app",
            "description": "полезное", "category": "utilities", "tags": ["news"],
        })
        self.assertIsNone(err)
        self.assertEqual("pending", res["status"])
        items = catalog._load_items_locked()
        self.assertEqual("pending", items[res["id"]]["status"])
        self.assertEqual("a@localhost", items[res["id"]]["owner"])
        # Заявка действительно создана и содержит рабочую ссылку + превью.
        subs, _err2 = submissions.list_mine("a@localhost")
        self.assertEqual(1, len(subs))
        self.assertEqual("pending", subs[0]["submission"]["status"])
        self.assertEqual("https://example.com/app", subs[0]["submission"]["payload"]["url"])
        self.assertEqual("Example App", subs[0]["submission"]["payload"]["preview"]["title"])
        self.assertIn("/api/public/miniapps/review/", res["review_url"])
        self.assertTrue(res["review_url"].startswith("https://"))
        self.assertEqual("https://hydrachat.online/" + res["id"], res["app_url"])
        # В очереди модерации есть ссылка открытия и превью.
        queue = submissions.queue_list(status="pending", kind="submission")
        entry = queue["entries"][0]
        self.assertEqual(res["review_url"], entry["review_url"])
        self.assertEqual("Превью приложения", entry["preview"]["description"])

    def test_preview_fills_missing_description_and_icon(self):
        res, err = botfather_api.publish_app("a@localhost", {
            "title": "App", "url": "https://example.com/app",
        })
        self.assertIsNone(err)
        items = catalog._load_items_locked()
        self.assertEqual("Превью приложения", items[res["id"]]["description"])
        self.assertEqual("https://example.com/icon.png", items[res["id"]]["icon"])
        self.assertEqual("https://example.com/og.png", items[res["id"]]["photo"])

    def test_unreachable_url_rejected(self):
        self.probe = {"ok": False, "error": "url_unreachable", "status": 0}
        self.assertEqual((None, "url_unreachable"),
                         botfather_api.publish_app("a@localhost", {
                             "title": "App", "url": "https://example.com/app",
                         }))
        self.assertEqual({}, catalog._load_items_locked())

    def test_public_url_blocks_private_and_non_https(self):
        self.assertEqual((False, "bad_url"), botfather_api._public_http_url("http://example.com"))
        self.assertEqual((False, "url_private"), botfather_api._public_http_url("https://localhost/app"))
        fake = [(socket.AF_INET, socket.SOCK_STREAM, 6, "", ("127.0.0.1", 443))]
        with mock.patch.object(botfather_api.socket, "getaddrinfo", return_value=fake):
            self.assertEqual((False, "url_private"), botfather_api._public_http_url("https://evil.test/app"))

    def test_publish_uses_provided_short_name_as_id(self):
        res, err = botfather_api.publish_app("a@localhost", {
            "title": "App", "url": "https://example.com/app", "short_name": "my_app",
        })
        self.assertIsNone(err)
        self.assertEqual("my_app", res["id"])

    def test_publish_validation(self):
        self.assertEqual((None, "bad_title"),
                         botfather_api.publish_app("a@localhost", {"url": "https://example.com/app"}))
        self.assertEqual((None, "bad_url"),
                         botfather_api.publish_app("a@localhost", {"title": "T", "url": "http://insecure"}))
        self.assertEqual((None, "bad_user"),
                         botfather_api.publish_app("", {"title": "T", "url": "https://example.com/app"}))


    def test_publish_widget_standalone_and_attached(self):
        items = catalog._load_items_locked()
        items["my_app"] = {"id": "my_app", "type": "miniapp", "title": "My App",
                           "owner": "a@localhost", "status": "published",
                           "url": "https://example.com/app"}
        items["other_app"] = {"id": "other_app", "type": "miniapp", "title": "Other",
                              "owner": "b@localhost", "status": "published",
                              "url": "https://example.com/other"}
        catalog._save_json(catalog.CATALOG_ITEMS_FILE, items)
        res, err = botfather_api.publish_widget("a@localhost", {
            "name": "myname", "title": "Мой виджет",
            "url": "https://example.com/widget.html", "permissions": ["vpn_status"],
            "default_visible": True,
        })
        self.assertIsNone(err)
        self.assertEqual("myname_widget", res["id"])
        self.assertEqual("widget", res["item"]["type"])
        self.assertEqual("standalone", res["item"]["widget_kind"])
        self.assertEqual("", res["item"]["miniapp_id"])
        self.assertEqual(["vpn_status"], res["item"]["permissions"])
        self.assertTrue(res["item"]["default_visible"])
        res2, err2 = botfather_api.publish_widget("a@localhost", {
            "name": "myapp", "title": "Виджет приложения",
            "url": "https://example.com/widget2.html", "miniapp_id": "my_app",
        })
        self.assertIsNone(err2)
        self.assertEqual("myapp_widget", res2["id"])
        self.assertEqual("miniapp", res2["item"]["widget_kind"])
        self.assertEqual("my_app", res2["item"]["miniapp_id"])
        self.assertEqual((None, "miniapp_forbidden"), botfather_api.publish_widget("a@localhost", {
            "name": "foreign", "title": "X", "url": "https://example.com/w.html",
            "miniapp_id": "other_app",
        }))
        self.assertEqual((None, "bad_permissions"), botfather_api.publish_widget("a@localhost", {
            "name": "badperm", "title": "X", "url": "https://example.com/w.html",
            "permissions": ["contacts"],
        }))
        self.assertEqual((None, "bad_short_name"), botfather_api.publish_widget("a@localhost", {
            "name": "x", "title": "X", "url": "https://example.com/w.html",
        }))


class SignInitDataTest(BaseCase):
    def test_round_trip_verifies(self):
        with mock.patch.object(botfather_api.miniapps, "MINIAPP_SECRET", "s3cret"):
            res, err = botfather_api.sign_init_data("Alice@Localhost", app_id="botfather_app")
            self.assertIsNone(err)
            ok, parsed = botfather_api.miniapps.verify_init_data(res["initData"], secret="s3cret")
        self.assertTrue(ok)
        self.assertEqual("alice@localhost", parsed["user"])
        self.assertEqual(str(res["auth_date"]), parsed["auth_date"])

    def test_query_string_is_url_encoded(self):
        with mock.patch.object(botfather_api.miniapps, "MINIAPP_SECRET", "s3cret"):
            res, _ = botfather_api.sign_init_data("a@localhost", app_id="botfather_app")
        # '@' в user не должен ломать парсинг query-строки.
        self.assertIn("user=a%40localhost", res["initData"])
        self.assertEqual(1, res["initData"].count("hash="))

    def test_fails_closed(self):
        for secret in ("", "HydraMiniAppSecret"):
            with mock.patch.object(botfather_api.miniapps, "MINIAPP_SECRET", secret):
                self.assertEqual((None, "no_secret"), botfather_api.sign_init_data("a@localhost", app_id="botfather_app"))
        with mock.patch.object(botfather_api.miniapps, "MINIAPP_SECRET", "s3cret"):
            self.assertEqual((None, "bad_user"), botfather_api.sign_init_data("!!!", app_id="botfather_app"))
            # Legacy-подпись без аудитории запрещена.
            self.assertEqual((None, "bad_app_id"), botfather_api.sign_init_data("a@localhost"))

    def test_signature_changes_with_secret(self):
        with mock.patch.object(botfather_api.miniapps, "MINIAPP_SECRET", "one"):
            a, _ = botfather_api.sign_init_data("a@localhost", auth_date=1000, query_id="q", app_id="botfather_app")
        with mock.patch.object(botfather_api.miniapps, "MINIAPP_SECRET", "two"):
            b, _ = botfather_api.sign_init_data("a@localhost", auth_date=1000, query_id="q", app_id="botfather_app")
        self.assertNotEqual(a["initData"], b["initData"])


if __name__ == "__main__":
    unittest.main(verbosity=2)
