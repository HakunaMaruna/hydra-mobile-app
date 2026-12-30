"""Тесты управления ботами/мини-приложениями из панели BotFather.

Покрывают приватность по умолчанию, переключение каталога, фото
(валидация/замена/удаление), владение и удаление. Без сети и без /opt.
"""
import base64
import email.message
import io
import json
import os
import tempfile
import unittest
from unittest import mock

import hg_panel  # noqa: F401
import api  # noqa: E402
from hg_panel import botfather_api, catalog, public_api, submissions


PNG = b"\x89PNG\r\n\x1a\n" + b"\x00" * 24
JPG = b"\xff\xd8\xff\xe0" + b"\x00" * 24
WEBP = b"RIFF\x00\x00\x00\x00WEBP" + b"\x00" * 16


def data_url(mime, raw):
    return "data:%s;base64,%s" % (mime, base64.b64encode(raw).decode())


class ManageBase(unittest.TestCase):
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
        self.avatars_dir = os.path.join(d, "avatars")
        self.photos_dir = os.path.join(d, "miniapp_photos")
        self._env = mock.patch.dict(os.environ, {
            "BOT_AVATARS_DIR": self.avatars_dir,
            "MINIAPP_PHOTOS_DIR": self.photos_dir,
        })
        self._env.start()
        self.addCleanup(self._env.stop)
        patch(public_api, "BOT_AVATARS_DIR", self.avatars_dir)
        _bs = getattr(botfather_api, "botsecrets", None)
        if _bs is not None:
            patch(_bs, "SECRETS_FILE", os.path.join(d, "secrets.json"))
            patch(_bs, "MASTER_KEY_FILE", os.path.join(d, "master.key"))
            patch(_bs, "LOCK_FILE", os.path.join(d, "secrets.json.lock"))
        patch(botfather_api, "_sync_dns", lambda name, delete=False: None)
        patch(botfather_api, "registered_users", lambda: [])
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
        patch(submissions, "MODERATION_LOG_FILE", os.path.join(d, "modlog.json"))
        patch(submissions, "APPEALS_FILE", os.path.join(d, "appeals.json"))
        catalog._ITEMS_CACHE = None
        self.alice = "alice@localhost"
        self.bob = "bob@localhost"

    def tearDown(self):
        for module, name, value in reversed(self._saved):
            setattr(module, name, value)
        catalog._ITEMS_CACHE = None

    def _make_bot(self, owner=None, name="echo_bot"):
        with mock.patch.object(botfather_api, "ej_secret_result",
                               side_effect=lambda args, secret, timeout=8: ("", "", 0)):
            res, err = botfather_api.create_bot(owner or self.alice, name, "Описание")
        self.assertIsNone(err)
        return res

    def _make_app(self, owner=None, **kw):
        payload = {"title": "Моё приложение", "url": "https://example.com/app",
                   "description": "Полезное", "short_name": "my_app"}
        payload.update(kw)
        res, err = botfather_api.create_miniapp(owner or self.alice, payload)
        self.assertIsNone(err, err)
        return res["item"]


class BotPhotoTest(ManageBase):
    def test_new_bot_private_and_bot_photo_lifecycle(self):
        res = self._make_bot()
        self.assertIs(False, res["bot"]["public"])
        self.assertIs(False, res["bot"]["has_avatar"])

        got, err = botfather_api.save_bot_photo(self.alice, "echo_bot", data_url="not-a-data-url")
        self.assertEqual((None, "bad_photo_format"), (got, err))

        got, err = botfather_api.save_bot_photo(self.alice, "echo_bot", data_url=data_url("image/png", PNG))
        self.assertIsNone(err)
        self.assertTrue(got["bot"]["has_avatar"])
        self.assertTrue(os.path.isfile(os.path.join(self.avatars_dir, "echo_bot.png")))

        # Замена другим форматом убирает старый файл.
        got, err = botfather_api.save_bot_photo(self.alice, "echo_bot", data_url=data_url("image/jpeg", JPG))
        self.assertIsNone(err)
        self.assertFalse(os.path.exists(os.path.join(self.avatars_dir, "echo_bot.png")))
        self.assertTrue(os.path.isfile(os.path.join(self.avatars_dir, "echo_bot.jpg")))

        # Чужой владелец не может менять/читать фото.
        self.assertEqual((None, "forbidden"),
                         botfather_api.save_bot_photo(self.bob, "echo_bot", data_url=data_url("image/webp", WEBP)))
        self.assertEqual((None, "forbidden"), botfather_api.bot_photo(self.bob, "echo_bot"))
        raw, err = botfather_api.bot_photo(self.alice, "echo_bot")
        self.assertIsNone(err)
        self.assertEqual(JPG, raw[0])
        self.assertEqual("image/jpeg", raw[1])

        # Удаление фото.
        got, err = botfather_api.save_bot_photo(self.alice, "echo_bot", remove=True)
        self.assertIsNone(err)
        self.assertFalse(got["bot"]["has_avatar"])
        self.assertFalse(os.path.exists(os.path.join(self.avatars_dir, "echo_bot.jpg")))

    def test_photo_too_large_and_mime_mismatch_rejected(self):
        self._make_bot()
        big = data_url("image/png", PNG + b"x" * (botfather_api.PHOTO_DATA_MAX_BYTES + 1))
        got, err = botfather_api.save_bot_photo(self.alice, "echo_bot", data_url=big)
        self.assertEqual((None, "photo_too_large"), (got, err))
        got, err = botfather_api.save_bot_photo(self.alice, "echo_bot", data_url=data_url("image/png", JPG))
        self.assertEqual((None, "bad_photo_format"), (got, err))


class MiniappManageTest(ManageBase):
    def test_new_miniapp_private_then_publish_validates_and_catalog_toggles(self):
        item = self._make_app(description="", icon="")
        iid = item["id"]
        self.assertIs(False, item["public"])
        self.assertEqual("draft", item["status"])
        self.assertEqual(0, catalog.catalog_list()["total"])

        # Публикация без описания и фото/иконки запрещена и сообщает поля.
        res, err = botfather_api.set_miniapp_public(self.alice, iid, True)
        self.assertIsNone(res)
        self.assertEqual("missing_fields:description,photo", err)
        self.assertEqual(0, catalog.catalog_list()["total"])

        # Добавляем описание и фото.
        res, err = botfather_api.update_miniapp(self.alice, iid, {"description": "Описание для каталога"})
        self.assertIsNone(err)
        res, err = botfather_api.save_miniapp_photo(self.alice, iid, data_url=data_url("image/png", PNG))
        self.assertIsNone(err)
        self.assertTrue(res["item"]["has_photo"])
        self.assertTrue(os.path.isfile(os.path.join(self.photos_dir, iid + ".png")))
        self.assertEqual(0, catalog.catalog_list()["total"])

        # Публикуем — сразу в каталоге; фото доступно публично.
        res, err = botfather_api.set_miniapp_public(self.alice, iid, True)
        self.assertIsNone(err)
        self.assertTrue(res["item"]["public"])
        self.assertEqual("published", res["item"]["status"])
        listed = catalog.catalog_list()
        self.assertEqual(1, listed["total"])
        self.assertEqual(iid, listed["items"][0]["id"])
        self.assertIsNotNone(catalog.catalog_get(iid, self.alice))
        self.assertIsNotNone(botfather_api.public_miniapp_photo(iid))
        self.assertIsNotNone(botfather_api.miniapp_photo(self.alice, iid))

        # Приватный — исчезает из каталога и публичного фото.
        res, err = botfather_api.set_miniapp_public(self.alice, iid, False)
        self.assertIsNone(err)
        self.assertFalse(res["item"]["public"])
        self.assertEqual(0, catalog.catalog_list()["total"])
        self.assertIsNone(catalog.catalog_get(iid, self.alice))
        self.assertIsNone(botfather_api.public_miniapp_photo(iid))
        self.assertIsNotNone(botfather_api.miniapp_photo(self.alice, iid))

    def test_owner_checks_and_delete_removes_photo(self):
        item = self._make_app()
        iid = item["id"]
        botfather_api.save_miniapp_photo(self.alice, iid, data_url=data_url("image/png", PNG))
        # Замена и удаление фото владельцем.
        res, err = botfather_api.save_miniapp_photo(self.alice, iid, data_url=data_url("image/jpeg", JPG))
        self.assertIsNone(err)
        self.assertTrue(res["item"]["has_photo"])
        self.assertFalse(os.path.exists(os.path.join(self.photos_dir, iid + ".png")))
        self.assertTrue(os.path.isfile(os.path.join(self.photos_dir, iid + ".jpg")))
        res, err = botfather_api.save_miniapp_photo(self.alice, iid, remove=True)
        self.assertIsNone(err)
        self.assertFalse(res["item"]["has_photo"])
        self.assertFalse(os.path.exists(os.path.join(self.photos_dir, iid + ".jpg")))
        botfather_api.save_miniapp_photo(self.alice, iid, data_url=data_url("image/png", PNG))
        # Чужой владелец не может читать/менять/удалять.
        self.assertEqual((None, "forbidden"), botfather_api.update_miniapp(self.bob, iid, {"title": "X"}))
        self.assertEqual((None, "forbidden"), botfather_api.set_miniapp_public(self.bob, iid, True))
        self.assertEqual((None, "forbidden"), botfather_api.save_miniapp_photo(self.bob, iid, remove=True))
        self.assertEqual((None, "forbidden"), botfather_api.miniapp_photo(self.bob, iid))
        self.assertEqual((None, "forbidden"), submissions.delete_item(self.bob, iid))

        # Владелец удаляет — запись и файл фото исчезают.
        ok, err = submissions.delete_item(self.alice, iid)
        self.assertIsNone(err)
        self.assertTrue(ok)
        self.assertFalse(os.path.exists(os.path.join(self.photos_dir, iid + ".png")))
        self.assertEqual([], botfather_api.list_miniapps(self.alice)[0]["items"])

    def test_private_miniapp_photo_not_served_publicly(self):
        item = self._make_app()
        iid = item["id"]
        botfather_api.save_miniapp_photo(self.alice, iid, data_url=data_url("image/webp", WEBP))
        self.assertIsNone(botfather_api.public_miniapp_photo(iid))
        self.assertFalse(any(x["id"] == iid for x in catalog.catalog_list()["items"]))
        raw, err = botfather_api.miniapp_photo(self.alice, iid)
        self.assertIsNone(err)
        self.assertEqual(WEBP, raw[0])
        self.assertEqual("image/webp", raw[1])

    def test_list_new_app_and_legacy_published_visibility(self):
        # Старая опубликованная запись без поля public остаётся видимой.
        with catalog._CATALOG_LOCK:
            items = catalog._load_items_locked()
            items["legacy_app"] = {"id": "legacy_app", "type": "miniapp", "title": "Legacy",
                                   "description": "old", "status": "published",
                                   "owner": self.alice, "url": "https://example.com/legacy"}
            catalog._save_json(catalog.CATALOG_ITEMS_FILE, items)
        self.assertEqual(1, catalog.catalog_list()["total"])
        item = self._make_app()
        res, err = botfather_api.list_miniapps(self.alice)
        self.assertIsNone(err)
        self.assertTrue(any(x["id"] == item["id"] for x in res["items"]))


class ManageRoutesTest(ManageBase):
    def _handler(self, path, body=None):
        h = api.Handler.__new__(api.Handler)
        h.path = path
        h.headers = email.message.Message()
        h.client_address = ("127.0.0.1", 5555)
        h._responses = []
        h._images = []
        raw = json.dumps(body).encode() if body is not None else b""
        h.rfile = io.BytesIO(raw)
        h.wfile = io.BytesIO()
        if body is not None:
            h.headers["Content-Length"] = str(len(raw))
        h.send_json = lambda obj, code=200: h._responses.append((obj, code))
        h.send_image = lambda raw, mime, cache="": h._images.append((len(raw), mime))
        h.audit = lambda *a, **k: None
        h._check_auth = lambda method, p: True
        return h

    def test_allowlist_new_paths(self):
        h = api.Handler.__new__(api.Handler)
        h.headers = email.message.Message()
        h.client_address = ("127.0.0.1", 5555)
        h.send_json = lambda obj, code=200: None
        with mock.patch.object(api.Handler, "_auth_session", return_value=("", None)):
            for method, path in (
                ("GET", "/api/v1/botfather/miniapps"),
                ("POST", "/api/v1/botfather/miniapps"),
                ("POST", "/api/v1/botfather/miniapps/app1_app/update"),
                ("POST", "/api/v1/botfather/miniapps/app1_app/privacy"),
                ("POST", "/api/v1/botfather/miniapps/app1_app/photo"),
                ("POST", "/api/v1/botfather/bots/echo_bot/photo"),
                ("GET", "/api/v1/botfather/bots/echo_bot/photo"),
                ("GET", "/api/v1/botfather/miniapps/app1_app/photo"),
            ):
                self.assertTrue(api.Handler._check_auth(h, method, path), "%s %s" % (method, path))

    def test_privacy_missing_fields_response_and_photo_upload(self):
        self._make_bot()
        with mock.patch.object(api.Handler, "_miniapp_uid", return_value=(self.alice, "")):
            h = self._handler("/api/v1/botfather/bots/echo_bot/photo",
                              {"data_url": data_url("image/png", PNG)})
            api.Handler.do_POST(h)
            self.assertEqual(200, h._responses[-1][1])
            self.assertTrue(h._responses[-1][0]["bot"]["has_avatar"])

            # GET фото отдаёт байты через send_image.
            h2 = self._handler("/api/v1/botfather/bots/echo_bot/photo")
            api.Handler.do_GET(h2)
            self.assertEqual([(len(PNG), "image/png")], h2._images)

        with mock.patch.object(api.Handler, "_miniapp_uid", return_value=(self.alice, "")):
            h3 = self._handler("/api/v1/botfather/miniapps", {"title": "App", "url": "https://example.com/a"})
            api.Handler.do_POST(h3)
            self.assertEqual(200, h3._responses[-1][1])
            iid = h3._responses[-1][0]["item"]["id"]
            h4 = self._handler("/api/v1/botfather/miniapps/" + iid + "/privacy", {"public": True})
            api.Handler.do_POST(h4)
            self.assertEqual(400, h4._responses[-1][1])
            self.assertEqual("missing_fields", h4._responses[-1][0]["error"])
            self.assertEqual(["description", "photo"], h4._responses[-1][0]["missing"])

    def test_public_miniapp_photo_route_checks_visibility(self):
        item = self._make_app()
        iid = item["id"]
        botfather_api.save_miniapp_photo(self.alice, iid, data_url=data_url("image/png", PNG))
        h = self._handler("/api/public/miniapps/%s/photo" % iid)
        api.Handler.do_GET(h)
        self.assertEqual(({"error": "not_found"}, 404), h._responses[-1])

        res, err = botfather_api.set_miniapp_public(self.alice, iid, True)
        self.assertIsNone(err)
        h2 = self._handler("/api/public/miniapps/%s/photo" % iid)
        api.Handler.do_GET(h2)
        self.assertEqual([(len(PNG), "image/png")], h2._images)


if __name__ == "__main__":
    unittest.main(verbosity=2)
