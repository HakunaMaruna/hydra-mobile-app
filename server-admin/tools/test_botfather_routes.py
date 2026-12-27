"""Тесты роутинга BotFather mini app (P3) на уровне api.py.

Без сети и без замков: проверяем allowlist (_check_auth), маппинг кодов
ошибок, диспетчеризацию хендлеров на замоканном hg_panel.botfather_api и то,
что POST /api/v1/miniapps/initdata не перехватывается общим regex'ом
miniapps (регрессия: иначе он уходит в update_draft).

Прогон: cd server-admin && PYTHONDONTWRITEBYTECODE=1 PYTHONPATH=. \
        python3 tools/test_botfather_routes.py
"""
import email.message
import io
import json
import unittest
from unittest.mock import patch

import hg_panel  # noqa: F401  (локальный пакет — см. test_moderation_api)

import api  # noqa: E402

USER = "app1@localhost"


def _handler(path, body=None):
    """Handler без сокета: send_json/audit/_check_auth — заглушки."""
    h = api.Handler.__new__(api.Handler)
    h.path = path
    h.headers = email.message.Message()
    h.client_address = ("127.0.0.1", 5555)
    h._responses = []
    raw = json.dumps(body).encode() if body is not None else b""
    h.rfile = io.BytesIO(raw)
    h.wfile = io.BytesIO()
    if body is not None:
        h.headers["Content-Length"] = str(len(raw))
    h.send_json = lambda obj, code=200: h._responses.append((obj, code))
    h.audit = lambda *a, **k: None
    h._check_auth = lambda method, p: True
    return h


class ErrorCodeTest(unittest.TestCase):
    def test_new_codes_mapped(self):
        self.assertEqual(409, api._miniapp_error_code("bot_exists"))
        self.assertEqual(409, api._miniapp_error_code("no_token"))
        self.assertEqual(400, api._miniapp_error_code("bad_bot_name"))
        self.assertEqual(400, api._miniapp_error_code("reserved"))
        self.assertEqual(429, api._miniapp_error_code("quota_exceeded"))
        self.assertEqual(502, api._miniapp_error_code("register_failed"))


class AuthAllowlistTest(unittest.TestCase):
    def setUp(self):
        self.h = api.Handler.__new__(api.Handler)
        self.h.headers = email.message.Message()
        self.h.client_address = ("127.0.0.1", 5555)
        self.h.send_json = lambda obj, code=200: None
        self.p = patch.object(api.Handler, "_auth_session", return_value=("", None))
        self.p.start()

    def tearDown(self):
        self.p.stop()

    def test_botfather_paths_self_authenticated(self):
        for method, path in (
            ("POST", "/api/v1/miniapps/initdata"),
            ("GET", "/api/v1/botfather/bots"),
            ("POST", "/api/v1/botfather/bots"),
            ("GET", "/api/v1/botfather/bots/echo_bot"),
            ("GET", "/api/v1/botfather/bots/echo_bot/token"),
            ("POST", "/api/v1/botfather/bots/echo_bot/token"),
            ("POST", "/api/v1/botfather/bots/echo_bot/update"),
            ("GET", "/api/v1/botfather/apps"),
            ("POST", "/api/v1/botfather/apps"),
            ("GET", "/api/v1/botfather/widgets"),
            ("POST", "/api/v1/botfather/widgets"),
            ("GET", "/api/v1/widgets"),
            ("GET", "/api/v1/widgets/vpn_widget"),
            ("GET", "/api/v1/widgets/mine"),
            ("POST", "/api/v1/widgets"),
            ("POST", "/api/v1/widgets/myname_widget/submit"),
        ):
            self.assertTrue(api.Handler._check_auth(self.h, method, path),
                            "%s %s должен быть self-authenticated" % (method, path))

    def test_mutation_of_other_owners_bots_needs_auth(self):
        # POST на «чужой» ресурс без allowlist-записи — не проходит без сессии.
        for method, path in (
            ("DELETE", "/api/v1/botfather/bots/echo_bot"),
            ("PUT", "/api/v1/botfather/bots/echo_bot"),
            ("POST", "/api/v1/botfather/bots/echo_bot"),
        ):
            self.assertFalse(api.Handler._check_auth(self.h, method, path),
                             "%s %s не должен быть allowlisted" % (method, path))


class BasicAuthHelperTest(unittest.TestCase):
    """Регрессия: ej_secret/ej_secret_result отсутствовали в `import *`
    (не были в __all__ core), _me_user_bare ловил NameError как «неверный
    пароль» и все Basic-эндпоинты (включая /api/v1/miniapps/initdata) отдавали
    401 — мини-приложение BotFather показывало гейт «Откройте из Hydra»."""

    def test_secret_helpers_are_imported(self):
        import hg_panel.core as core
        self.assertIs(api.ej_secret, core.ej_secret)
        self.assertIs(api.ej_secret_result, core.ej_secret_result)

    def test_me_user_bare_calls_check_password(self):
        import base64
        user = "basiccheck"
        pw = "Tmp-pass"
        h = _handler("/api/v1/miniapps/initdata", {})
        h.headers["Authorization"] = "Basic " + base64.b64encode(
            (user + ":" + pw).encode()).decode()
        api._ME_AUTH_FAILS.pop(user + "|127.0.0.1", None)
        with patch.object(api, "ej_secret_result", return_value=("", "", 0)) as m:
            self.assertEqual(user + "@localhost", api.Handler._me_user_bare(h))
        args = m.call_args[0][0]
        self.assertEqual(["check_password", user, "localhost"], args)
        self.assertEqual(pw, m.call_args[0][1])


class InitDataRouteTest(unittest.TestCase):
    def test_dispatches_to_signer_with_basic_user(self):
        h = _handler("/api/v1/miniapps/initdata", {})
        with patch.object(api.Handler, "_me_user_bare", return_value=USER), \
                patch.object(api.botfather_api, "sign_init_data",
                             return_value=({"initData": "user=x&hash=y"}, None)) as m:
            api.Handler.do_POST(h)
        self.assertEqual(({"initData": "user=x&hash=y"}, 200), h._responses[-1])
        self.assertEqual(USER, m.call_args[0][0])

    def test_not_hijacked_by_miniapps_generic_route(self):
        # Регрессия: "initdata" матчится общим regex'ом /api/v1/miniapps/<id>,
        # поэтому ветка подписи обязана идти раньше и не звать update_draft.
        h = _handler("/api/v1/miniapps/initdata", {"user_id": USER})
        with patch.object(api.Handler, "_me_user_bare", return_value=USER), \
                patch.object(api.botfather_api, "sign_init_data",
                             return_value=({"initData": "x"}, None)), \
                patch.object(api.submissions, "update_draft") as m:
            api.Handler.do_POST(h)
        self.assertFalse(m.called)
        self.assertEqual(200, h._responses[-1][1])

    def test_missing_basic_auth_is_401(self):
        h = _handler("/api/v1/miniapps/initdata", {})
        with patch.object(api.Handler, "_me_user_bare", return_value=""), \
                patch.object(api.botfather_api, "sign_init_data") as m:
            api.Handler.do_POST(h)
        self.assertEqual(({"error": "unauthorized"}, 401), h._responses[-1])
        self.assertFalse(m.called)

    def test_no_secret_is_500(self):
        h = _handler("/api/v1/miniapps/initdata", {})
        with patch.object(api.Handler, "_me_user_bare", return_value=USER), \
                patch.object(api.botfather_api, "sign_init_data",
                             return_value=(None, "no_secret")):
            api.Handler.do_POST(h)
        self.assertEqual(({"error": "no_secret"}, 500), h._responses[-1])


class BotsRouteTest(unittest.TestCase):
    def setUp(self):
        self._orig_uid = api.Handler._miniapp_uid
        self.p = patch.object(api.Handler, "_miniapp_uid",
                              return_value=(USER, ""))
        self.p.start()
        self.addCleanup(self.p.stop)

    def test_list_returns_bots(self):
        h = _handler("/api/v1/botfather/bots?user_id=" + USER)
        with patch.object(api.botfather_api, "list_bots",
                          return_value={"bots": [{"name": "echo_bot"}]}) as m:
            api.Handler.do_GET(h)
        self.assertEqual(({"bots": [{"name": "echo_bot"}]}, 200), h._responses[-1])
        self.assertEqual(USER, m.call_args[0][0])

    def test_list_accepts_signed_initdata_in_query(self):
        # Веб-мини-приложение не имеет пароля: идентичность идёт подписью в query.
        h = _handler("/api/v1/botfather/bots?initData=user%3D" + USER + "%26hash%3Dx")
        with patch.object(api.Handler, "_miniapp_uid", self._orig_uid), \
                patch.object(api, "verify_init_data",
                          return_value=(True, {"user": USER, "app_id": "botfather_app"})) as v, \
                patch.object(api.botfather_api, "list_bots",
                             return_value={"bots": []}) as m:
            api.Handler.do_GET(h)
        self.assertTrue(v.called)
        self.assertEqual(USER, m.call_args[0][0])

    def test_foreign_app_audience_rejected(self):
        # initData стороннего мини-приложения нельзя переиспользовать в BotFather.
        h = _handler("/api/v1/botfather/bots?initData=user%3D" + USER + "%26app_id%3Dother_app%26hash%3Dx")
        with patch.object(api.Handler, "_miniapp_uid", self._orig_uid), \
                patch.object(api, "verify_init_data",
                          return_value=(True, {"user": USER, "app_id": "other_app"})), \
                patch.object(api.botfather_api, "list_bots") as m:
            api.Handler.do_GET(h)
        self.assertEqual(({"error": "bad_signature"}, 401), h._responses[-1])
        self.assertFalse(m.called)

    def test_v2_bot_audience_allowed(self):
        # Per-bot v2-подпись не требует legacy app_id.
        h = _handler("/api/v1/botfather/bots?initData=user%3D" + USER + "%26hash%3Dx")
        with patch.object(api.Handler, "_miniapp_uid", self._orig_uid), \
                patch.object(api, "verify_init_data",
                          return_value=(True, {"user": USER, "bot": "echo_bot", "signature_version": "2"})), \
                patch.object(api.botfather_api, "list_bots",
                             return_value={"bots": []}) as m:
            api.Handler.do_GET(h)
        self.assertEqual(200, h._responses[-1][1])
        self.assertEqual(USER, m.call_args[0][0])

    def test_bad_signature_is_401(self):
        h = _handler("/api/v1/botfather/bots?initData=user%3D" + USER + "%26hash%3Dbad")
        with patch.object(api.Handler, "_miniapp_uid", self._orig_uid), \
                patch.object(api, "verify_init_data", return_value=(False, {})):
            api.Handler.do_GET(h)
        self.assertEqual(({"error": "bad_signature"}, 401), h._responses[-1])

    def test_missing_identity_is_400(self):
        h = _handler("/api/v1/botfather/bots")
        with patch.object(api.Handler, "_miniapp_uid", self._orig_uid), \
                patch.object(api.Handler, "_me_user_bare", return_value=""), \
                patch.object(api.botfather_api, "list_bots") as m:
            api.Handler.do_GET(h)
        self.assertEqual(({"error": "bad_user"}, 400), h._responses[-1])
        self.assertFalse(m.called)

    def test_create_dispatches_and_returns_token(self):
        h = _handler("/api/v1/botfather/bots", {"user_id": USER, "name": "echo_bot"})
        payload = {"name": "echo_bot", "jid": "echo_bot@localhost",
                   "profile_url": "https://hydrachat.online/echo_bot",
                   "token": "tok", "bot": {"name": "echo_bot"}}
        with patch.object(api.botfather_api, "create_bot",
                          return_value=(payload, None)) as m, \
                patch.object(api, "invalidate_caches", lambda: None):
            api.Handler.do_POST(h)
        self.assertEqual(({"ok": True, **payload}, 200), h._responses[-1])
        self.assertEqual((USER, "echo_bot", ""), m.call_args[0])

    def test_create_conflict_is_409(self):
        h = _handler("/api/v1/botfather/bots", {"user_id": USER, "name": "echo_bot"})
        with patch.object(api.botfather_api, "create_bot",
                          return_value=(None, "bot_exists")):
            api.Handler.do_POST(h)
        self.assertEqual(({"error": "bot_exists"}, 409), h._responses[-1])

    def test_get_bot_returns_view(self):
        h = _handler("/api/v1/botfather/bots/echo_bot?user_id=" + USER)
        with patch.object(api.botfather_api, "get_bot",
                          return_value=({"name": "echo_bot"}, None)) as m:
            api.Handler.do_GET(h)
        self.assertEqual(({"bot": {"name": "echo_bot"}}, 200), h._responses[-1])
        self.assertEqual((USER, "echo_bot"), m.call_args[0])

    def test_get_foreign_bot_is_403(self):
        h = _handler("/api/v1/botfather/bots/echo_bot?user_id=" + USER)
        with patch.object(api.botfather_api, "get_bot",
                          return_value=(None, "forbidden")):
            api.Handler.do_GET(h)
        self.assertEqual(({"error": "forbidden"}, 403), h._responses[-1])

    def test_show_token_get(self):
        h = _handler("/api/v1/botfather/bots/echo_bot/token?user_id=" + USER)
        with patch.object(api.botfather_api, "bot_token",
                          return_value=({"name": "echo_bot", "token": "tok"}, None)) as m:
            api.Handler.do_GET(h)
        self.assertEqual(({"name": "echo_bot", "token": "tok"}, 200), h._responses[-1])
        self.assertEqual((USER, "echo_bot"), m.call_args[0])
        self.assertFalse(m.call_args.kwargs.get("reissue"))

    def test_reissue_token_post(self):
        h = _handler("/api/v1/botfather/bots/echo_bot/token", {"user_id": USER})
        with patch.object(api.botfather_api, "bot_token",
                          return_value=({"name": "echo_bot", "token": "new"}, None)) as m:
            api.Handler.do_POST(h)
        self.assertEqual(({"ok": True, "name": "echo_bot", "token": "new"}, 200),
                         h._responses[-1])
        self.assertEqual((USER, "echo_bot"), m.call_args[0])
        self.assertTrue(m.call_args.kwargs.get("reissue"))

    def test_no_token_is_409(self):
        h = _handler("/api/v1/botfather/bots/echo_bot/token?user_id=" + USER)
        with patch.object(api.botfather_api, "bot_token",
                          return_value=(None, "no_token")):
            api.Handler.do_GET(h)
        self.assertEqual(({"error": "no_token"}, 409), h._responses[-1])

    def test_update_dispatches(self):
        h = _handler("/api/v1/botfather/bots/echo_bot/update",
                     {"user_id": USER, "public": True})
        with patch.object(api.botfather_api, "update_bot",
                          return_value=({"name": "echo_bot", "public": True}, None)) as m, \
                patch.object(api, "invalidate_caches", lambda: None):
            api.Handler.do_POST(h)
        self.assertEqual(({"ok": True, "bot": {"name": "echo_bot", "public": True}}, 200),
                         h._responses[-1])
        self.assertEqual(USER, m.call_args[0][0])
        self.assertEqual("echo_bot", m.call_args[0][1])
        self.assertTrue(m.call_args[0][2]["public"])


class AppsRouteTest(unittest.TestCase):
    def setUp(self):
        self.p = patch.object(api.Handler, "_miniapp_uid",
                              return_value=(USER, ""))
        self.p.start()
        self.addCleanup(self.p.stop)

    def test_publish_dispatches(self):
        h = _handler("/api/v1/botfather/apps",
                     {"user_id": USER, "title": "App", "url": "https://example.com/app"})
        payload = {"id": "app1", "status": "pending", "item": {"id": "app1"}}
        with patch.object(api.botfather_api, "publish_app",
                          return_value=(payload, None)) as m, \
                patch.object(api, "invalidate_caches", lambda: None):
            api.Handler.do_POST(h)
        self.assertEqual(({"ok": True, **payload}, 200), h._responses[-1])
        self.assertEqual(USER, m.call_args[0][0])

    def test_publish_bad_url_is_400(self):
        h = _handler("/api/v1/botfather/apps", {"user_id": USER, "title": "T", "url": "http://x"})
        with patch.object(api.botfather_api, "publish_app",
                          return_value=(None, "bad_url")):
            api.Handler.do_POST(h)
        self.assertEqual(({"error": "bad_url"}, 400), h._responses[-1])

    def test_apps_get_is_alias_for_mine(self):
        h = _handler("/api/v1/botfather/apps?user_id=" + USER)
        with patch.object(api.submissions, "list_mine",
                          return_value=([{"id": "app1"}], None)) as m:
            api.Handler.do_GET(h)
        self.assertEqual(({"ok": True, "items": [{"id": "app1"}]}, 200), h._responses[-1])
        self.assertEqual(USER, m.call_args[0][0])


if __name__ == "__main__":
    unittest.main(verbosity=2)
