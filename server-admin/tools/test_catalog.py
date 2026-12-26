"""Tests for server-side catalog (hg_panel.catalog): stats, ratings, installs, comments, reports."""
import json
import os
import tempfile
import unittest

from hg_panel import catalog


class CatalogTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        d = self.tmp.name
        landing = {
            "apps": [
                {"id": "weather_app", "title": "Погода", "subtitle": "Город",
                 "description": "Прогноз", "category": "utilities",
                 "tags": ["погода", "прогноз"], "screenshots": ["s1.png"],
                 "is_featured": True, "is_recommended": False,
                 "stats": {"installs": 980, "users": 780, "ratingAvg": 4.4,
                           "ratingCount": 64, "commentsCount": 9}},
                {"id": "currency_app", "title": "Курс валют", "subtitle": "Актуальный курс",
                 "description": "Курсы", "category": "finance", "tags": ["курс"],
                 "is_featured": False, "is_recommended": True,
                 "stats": {"installs": 560, "users": 450, "ratingAvg": 4.1,
                           "ratingCount": 28, "commentsCount": 4}},
                {"id": "hidden_app", "title": "Скрытое", "subtitle": "",
                 "description": "x", "category": "utilities", "tags": [],
                 "stats": {}},
            ]
        }
        self.landing_path = os.path.join(d, "landing.json")
        with open(self.landing_path, "w", encoding="utf-8") as f:
            json.dump(landing, f)

        self._patches = {
            "LANDING_CATALOG_JSON": self.landing_path,
            "CATALOG_ITEMS_FILE": os.path.join(d, "items.json"),
            "CATALOG_STATS_FILE": os.path.join(d, "stats.json"),
            "CATALOG_RATINGS_FILE": os.path.join(d, "ratings.json"),
            "CATALOG_COMMENTS_FILE": os.path.join(d, "comments.json"),
            "CATALOG_USER_ITEMS_FILE": os.path.join(d, "user_items.json"),
            "CATALOG_REPORTS_FILE": os.path.join(d, "reports.json"),
            "CATALOG_CATEGORIES_FILE": os.path.join(d, "categories.json"),
            "CATALOG_ROOM_APPS_FILE": os.path.join(d, "room_apps.json"),
            "LANDING_WIDGETS_JSON": os.path.join(d, "no_widgets.json"),
        }
        self._saved = {}
        for name, val in self._patches.items():
            self._saved[name] = getattr(catalog, name)
            setattr(catalog, name, val)
        catalog._ITEMS_CACHE = None
        self._saved_threshold = catalog.REPORT_HIDE_THRESHOLD
        catalog.REPORT_HIDE_THRESHOLD = 2
        # Боты — виртуальный слой из /opt/botfather; тесты seed фиксируют пустой.
        self._saved_bots_fn = catalog._public_bot_items
        catalog._public_bot_items = lambda: {}

        items = catalog._load_items_locked()
        items["hidden_app"]["status"] = "moderation"
        catalog._save_json(catalog.CATALOG_ITEMS_FILE, items)

    def tearDown(self):
        for name, val in self._saved.items():
            setattr(catalog, name, val)
        catalog.REPORT_HIDE_THRESHOLD = self._saved_threshold
        catalog._public_bot_items = self._saved_bots_fn
        catalog._ITEMS_CACHE = None

    def test_list_filters_search_sort_and_viewer(self):
        res = catalog.catalog_list()
        self.assertEqual(2, res["total"])
        ids = [i["id"] for i in res["items"]]
        self.assertEqual(["weather_app", "currency_app"], ids)

        by_type = catalog.catalog_list(item_type="miniapp", category="utilities")
        self.assertEqual(["weather_app"], [i["id"] for i in by_type["items"]])

        found = catalog.catalog_list(q="прогноз")
        self.assertEqual(["weather_app"], [i["id"] for i in found["items"]])

        rec = catalog.catalog_list(recommended=True)
        self.assertEqual(["currency_app"], [i["id"] for i in rec["items"]])

        popular = catalog.catalog_list(sort="popular")
        self.assertEqual("weather_app", popular["items"][0]["id"])
        page = catalog.catalog_list(limit=1, offset=1)
        self.assertEqual(2, page["total"])
        self.assertEqual(1, len(page["items"]))

        # viewer state: installed & my_rating
        catalog.catalog_install("alice@localhost", "weather_app")
        catalog.catalog_rating("weather_app", "alice@localhost", 5)
        mine = catalog.catalog_list(installed_for="alice@localhost")
        self.assertEqual(["weather_app"], [i["id"] for i in mine["items"]])
        it = mine["items"][0]
        self.assertTrue(it["viewer"]["installed"])
        self.assertEqual(5, it["viewer"]["my_rating"])
        self.assertEqual(64 + 1, it["stats"]["rating_count"])

        # viewer_for (unfiltered feed): viewer state present without hiding other items
        feed = catalog.catalog_list(viewer_for="alice@localhost")
        self.assertEqual(2, feed["total"])
        by_id = {i["id"]: i for i in feed["items"]}
        self.assertTrue(by_id["weather_app"]["viewer"]["installed"])
        self.assertEqual(5, by_id["weather_app"]["viewer"]["my_rating"])
        self.assertFalse(by_id["currency_app"]["viewer"]["installed"])

    def test_baseline_stats_preserved_after_install_and_uninstall(self):
        before = catalog.catalog_get("weather_app")["stats"]
        self.assertEqual(980, before["installs_count"])
        self.assertEqual(64, before["rating_count"])

        res, err = catalog.catalog_install("alice@localhost", "weather_app")
        self.assertIsNone(err)
        self.assertEqual(981, res["installs_count"])
        # repeated install is unique
        res2, _ = catalog.catalog_install("alice@localhost", "weather_app")
        self.assertEqual(981, res2["installs_count"])
        # second user increments once
        res3, _ = catalog.catalog_install("bob@localhost", "weather_app")
        self.assertEqual(982, res3["installs_count"])
        # uninstall returns to previous active count
        un, err = catalog.catalog_uninstall("alice@localhost", "weather_app")
        self.assertIsNone(err)
        self.assertFalse(un["installed"])
        self.assertEqual(981, un["installs_count"])

    def test_rating_upsert_and_distribution(self):
        _, err = catalog.catalog_rating("weather_app", "alice@localhost", 5)
        self.assertIsNone(err)
        res, err = catalog.catalog_rating("weather_app", "alice@localhost", 1)
        self.assertIsNone(err)
        self.assertEqual(1, res["score"])
        self.assertEqual(65, res["rating_count"])
        detail = catalog.catalog_get("weather_app", user_id="alice@localhost")
        self.assertEqual(1, detail["viewer"]["my_rating"])
        self.assertEqual(1, detail["rating_distribution"]["1"])
        self.assertEqual(0, detail["rating_distribution"]["5"])
        self.assertEqual(9, detail["stats"]["comments_count"])

    def test_comments_and_categories(self):
        comment, err = catalog.catalog_add_comment("weather_app", "alice@localhost", "alice", "Отлично", 5)
        self.assertIsNone(err)
        # Пре-модерация: новый комментарий создаётся pending и публично не виден.
        self.assertEqual("pending", comment["status"])
        page, total = catalog.catalog_get_comments("weather_app", limit=10, offset=0)
        self.assertEqual(0, total)
        self.assertEqual([], page)
        detail = catalog.catalog_get("weather_app")
        self.assertEqual(9, detail["stats"]["comments_count"])
        self.assertEqual(0, detail["comments_total"])

        # После одобрения комментарий появляется в публичной ленте и в счётчике.
        moderated = catalog.catalog_list_comments(status="pending")
        self.assertEqual(1, moderated["total"])
        approved, err = catalog.catalog_set_comment_status(comment["id"], "published", reviewer="admin")
        self.assertIsNone(err)
        self.assertEqual("published", approved["status"])
        page, total = catalog.catalog_get_comments("weather_app", limit=10, offset=0)
        self.assertEqual(1, total)
        self.assertEqual("Отлично", page[0]["text"])
        detail = catalog.catalog_get("weather_app")
        self.assertEqual(10, detail["stats"]["comments_count"])
        self.assertEqual(1, detail["comments_total"])

        cats = catalog.catalog_categories()
        by_id = {c["id"]: c["items_count"] for c in cats}
        self.assertEqual(1, by_id["utilities"])
        self.assertEqual(1, by_id["finance"])

    def test_report_and_admin_reports_and_auto_hide(self):
        catalog.catalog_report("weather_app", "alice@localhost", "spam")
        res, err = catalog.catalog_report("weather_app", "bob@localhost", "fraud")
        self.assertIsNone(err)
        self.assertTrue(res["auto_hidden"])
        self.assertEqual(2, res["open_reports"])
        admin = catalog.catalog_admin_reports()
        self.assertEqual(2, admin["total"])
        self.assertEqual(2, admin["counts"]["open"])
        self.assertIsNone(catalog.catalog_get("weather_app"))

    def test_room_apps_attach_detach_and_visibility(self):
        room = "news@conference.localhost"
        self.assertEqual((None, "bad_room"),
                         catalog.catalog_room_app_add("bad room", "weather_app", "alice@localhost"))
        res, err = catalog.catalog_room_app_add(room, "weather_app", "alice@localhost")
        self.assertIsNone(err)
        self.assertEqual(["weather_app"], [a["id"] for a in res["apps"]])
        self.assertEqual(1, res["total"])

        # Idempotent add and insertion order preserved.
        res, err = catalog.catalog_room_app_add(room, "weather_app", "alice@localhost")
        self.assertIsNone(err)
        self.assertEqual(["weather_app"], [a["id"] for a in res["apps"]])
        res, err = catalog.catalog_room_app_add(room, "currency_app", "alice@localhost")
        self.assertIsNone(err)
        self.assertEqual(["weather_app", "currency_app"], [a["id"] for a in res["apps"]])

        # Unpublished / unknown items cannot be attached.
        _, err = catalog.catalog_room_app_add(room, "hidden_app", "alice@localhost")
        self.assertEqual("not_found", err)
        _, err = catalog.catalog_room_app_add(room, "missing_app", "alice@localhost")
        self.assertEqual("not_found", err)

        # Viewer state comes from the catalog; can_manage is passed by the API.
        catalog.catalog_install("bob@localhost", "weather_app")
        got = catalog.catalog_room_apps(room, viewer_uid="bob@localhost", can_manage=True)
        self.assertTrue(got["can_manage"])
        by_id = {a["id"]: a for a in got["apps"]}
        self.assertTrue(by_id["weather_app"]["viewer"]["installed"])
        self.assertEqual(981, by_id["weather_app"]["stats"]["installs_count"])

        # If an item is unpublished after being attached, it disappears from the room.
        items = catalog._load_json(catalog.CATALOG_ITEMS_FILE)
        items["currency_app"]["status"] = "moderation"
        catalog._save_json(catalog.CATALOG_ITEMS_FILE, items)
        got = catalog.catalog_room_apps(room)
        self.assertEqual(["weather_app"], [a["id"] for a in got["apps"]])

        res, err = catalog.catalog_room_app_remove(room, "weather_app", "alice@localhost")
        self.assertIsNone(err)
        self.assertEqual([], res["apps"])
        # Removing an absent item is harmless.
        res, err = catalog.catalog_room_app_remove(room, "weather_app", "alice@localhost")
        self.assertIsNone(err)
        self.assertEqual([], res["apps"])

    def test_room_widgets_attach_detach_and_separate_from_apps(self):
        wfile = os.path.join(self.tmp.name, "widgets.json")
        with open(wfile, "w", encoding="utf-8") as f:
            json.dump({"widgets": [
                {"id": "vpn_widget", "title": "VPN",
                 "url": "https://hydrachat.online/widgets/vpn/index.html"},
                {"id": "weather_widget", "title": "Погода",
                 "miniapp_id": "weather_app",
                 "url": "https://hydrachat.online/widgets/weather/index.html"},
            ]}, f)
        catalog.LANDING_WIDGETS_JSON = wfile
        catalog._ITEMS_CACHE = None
        room = "news@conference.localhost"

        res, err = catalog.catalog_room_app_add(room, "vpn_widget", "alice@localhost")
        self.assertIsNone(err)
        self.assertEqual([], [a["id"] for a in res["apps"]])
        self.assertEqual(["vpn_widget"], [w["id"] for w in res["widgets"]])
        self.assertEqual(1, res["total"])

        res, err = catalog.catalog_room_app_add(room, "weather_app", "alice@localhost")
        self.assertIsNone(err)
        self.assertEqual(["weather_app"], [a["id"] for a in res["apps"]])
        self.assertEqual(["vpn_widget"], [w["id"] for w in res["widgets"]])
        self.assertEqual(2, res["total"])
        self.assertEqual("widget", catalog.catalog_room_item_type("vpn_widget")[0])
        self.assertEqual("miniapp", catalog.catalog_room_item_type("weather_app")[0])

        got = catalog.catalog_room_apps(room, viewer_uid="alice@localhost",
                                        can_manage=True, can_manage_widgets=True)
        self.assertTrue(got["can_manage"])
        self.assertTrue(got["can_manage_widgets"])
        self.assertEqual(["vpn_widget"], [w["id"] for w in got["widgets"]])

        res, err = catalog.catalog_room_app_remove(room, "vpn_widget", "alice@localhost")
        self.assertIsNone(err)
        self.assertEqual([], [w["id"] for w in res["widgets"]])
        self.assertEqual(["weather_app"], [a["id"] for a in res["apps"]])

    def test_missing_seed_editorial_item_is_preserved(self):
        # Случайно пропавшая из landing seed запись не должна исчезать из API.
        items = catalog._load_json(catalog.CATALOG_ITEMS_FILE)
        items["botfather"] = {"id": "botfather", "type": "miniapp", "title": "BotFather",
                              "owner": "hydra", "status": "published", "url": "/old"}
        items["user_app"] = {"id": "user_app", "type": "miniapp", "title": "User app",
                             "owner": "alice@localhost", "status": "published"}
        catalog._save_json(catalog.CATALOG_ITEMS_FILE, items)
        loaded = catalog._load_items_locked()
        self.assertIn("botfather", loaded)
        self.assertIn("user_app", loaded)
        self.assertIn("weather_app", loaded)
        # Состояние сохраняется на диск.
        on_disk = catalog._load_json(catalog.CATALOG_ITEMS_FILE)
        self.assertIn("botfather", on_disk)
        self.assertIn("user_app", on_disk)

    def test_explicit_removed_ids_are_pruned(self):
        items = catalog._load_json(catalog.CATALOG_ITEMS_FILE)
        items["botfather"] = {"id": "botfather", "type": "miniapp", "title": "BotFather",
                              "owner": "hydra", "status": "published", "url": "/old"}
        items["user_app"] = {"id": "user_app", "type": "miniapp", "title": "User app",
                             "owner": "alice@localhost", "status": "published"}
        catalog._save_json(catalog.CATALOG_ITEMS_FILE, items)
        with open(self.landing_path, encoding="utf-8") as f:
            landing = json.load(f)
        # removed_ids не должен затрагивать пользовательские публикации (owner = JID).
        landing["removed_ids"] = ["botfather", "user_app"]
        with open(self.landing_path, "w", encoding="utf-8") as f:
            json.dump(landing, f)
        catalog._ITEMS_CACHE = None
        loaded = catalog._load_items_locked()
        self.assertNotIn("botfather", loaded)
        self.assertIn("user_app", loaded)
        self.assertIn("weather_app", loaded)
        on_disk = catalog._load_json(catalog.CATALOG_ITEMS_FILE)
        self.assertNotIn("botfather", on_disk)
        self.assertIn("user_app", on_disk)

    def test_widget_entity_standalone_and_attached(self):
        wfile = os.path.join(self.tmp.name, "widgets.json")
        with open(wfile, "w", encoding="utf-8") as f:
            json.dump({"widgets": [
                {"id": "vpn_widget", "title": "VPN", "url": "https://hydrachat.online/widgets/vpn/index.html",
                 "open_url": "https://hydrachat.online/miniapps/vpn/index.html",
                 "permissions": ["vpn_status"], "default_visible": True},
                {"id": "weather_widget", "title": "Погода", "url": "https://hydrachat.online/widgets/weather/index.html",
                 "miniapp_id": "weather_app", "permissions": ["network"]},
            ]}, f)
        saved = catalog.LANDING_WIDGETS_JSON
        catalog.LANDING_WIDGETS_JSON = wfile
        catalog._ITEMS_CACHE = None
        try:
            res = catalog.catalog_list(item_type="widget")
            self.assertEqual(2, res["total"])
            by_id = {i["id"]: i for i in res["items"]}
            self.assertEqual("standalone", by_id["vpn_widget"]["widget_kind"])
            self.assertEqual("miniapp", by_id["weather_widget"]["widget_kind"])
            self.assertEqual("weather_app", by_id["weather_widget"]["miniapp_id"])
            self.assertEqual(["vpn_status"], by_id["vpn_widget"]["permissions"])
            self.assertTrue(by_id["vpn_widget"]["default_visible"])
            attached = catalog.catalog_list(item_type="widget", miniapp_id="weather_app")
            self.assertEqual(["weather_widget"], [i["id"] for i in attached["items"]])
            standalone = catalog.catalog_list(item_type="widget", widget_kind="standalone")
            self.assertEqual(["vpn_widget"], [i["id"] for i in standalone["items"]])
            self.assertIsNotNone(catalog.catalog_widget_get("vpn_widget"))
            self.assertIsNone(catalog.catalog_widget_get("weather_app"))
        finally:
            catalog.LANDING_WIDGETS_JSON = saved
            catalog._ITEMS_CACHE = None

    def test_bad_inputs_are_rejected(self):
        self.assertEqual((None, "bad_score"), catalog.catalog_rating("weather_app", "alice@localhost", 9))
        self.assertEqual((None, "bad_user"), catalog.catalog_install("", "weather_app"))
        self.assertEqual((None, "bad_item"), catalog.catalog_install("alice@localhost", "../x"))
        self.assertEqual((None, "bad_reason"), catalog.catalog_report("weather_app", "alice@localhost", "x"))
        self.assertEqual((None, "empty"), catalog.catalog_add_comment("weather_app", "alice@localhost", "a", "  "))


if __name__ == "__main__":
    unittest.main()
