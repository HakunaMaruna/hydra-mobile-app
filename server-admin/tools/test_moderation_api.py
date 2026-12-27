"""Тесты API-слоя публикации/модерации мини-приложений (T6, воркер B).

Уровень api.py без сети: проверяем allowlist-роутинг (_check_auth) для
owner- и admin-путей, маппинг кодов ошибок в HTTP и диспетчеризацию хендлеров
на замоканном hg_panel.submissions. Реальный сокет не поднимается.

Прогон: cd server-admin && PYTHONDONTWRITEBYTECODE=1 PYTHONPATH=. \
        python3 tools/test_moderation_api.py
"""

import email.message
import io
import json
import sys
import types
import unittest
from unittest.mock import patch

# Важно: сначала импортируем локальный hg_panel. api.py вставляет
# /opt/haligali-server-admin в sys.path[0]; если пакет уже закэширован, он
# остаётся локальным (иначе на стендах с устаревшим /opt тянется чужой код).
import hg_panel  # noqa: F401

# hg_panel.submissions пишет параллельный воркер A (T5.md). Пока модуля нет —
# подставляем заглушку, чтобы тестировать именно API-слой (роутинг/allowlist),
# а не логику конвейера.
try:  # pragma: no cover - зависит от порядка воркеров
    import hg_panel.submissions  # noqa: F401
except Exception:
    _stub = types.ModuleType("hg_panel.submissions")
    for _name in (
        "list_mine", "item_status", "create_draft", "update_draft", "submit",
        "withdraw", "file_appeal", "delete_item", "queue_list", "queue_get",
        "list_items", "log_list", "list_appeals", "approve", "reject",
        "set_item_status", "set_feature", "approve_comment", "reject_comment",
        "resolve_appeal",
    ):
        setattr(_stub, _name, lambda *a, **k: None)
    sys.modules["hg_panel.submissions"] = _stub
    hg_panel.submissions = _stub

import api  # noqa: E402

# Все функции конвейера, которые вызывает api.py (контракт T5 §A).
SUBMISSIONS_FNS = (
    "list_mine", "item_status", "create_draft", "update_draft", "submit",
    "withdraw", "file_appeal", "delete_item", "queue_list", "queue_get",
    "list_items", "log_list", "list_appeals", "approve", "reject",
    "set_item_status", "set_feature", "approve_comment", "reject_comment",
    "resolve_appeal",
)

USER = "app1@localhost"


def _handler(path, body=None):
    """Инстанс Handler без сокета: send_json/audit/_check_auth — заглушки."""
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


class ContractTest(unittest.TestCase):
    def test_api_references_frozen_submissions_interface(self):
        for name in SUBMISSIONS_FNS:
            self.assertTrue(hasattr(api.submissions, name),
                            "api.py должен использовать submissions.%s" % name)

    def test_error_code_mapping(self):
        self.assertEqual(404, api._miniapp_error_code("not_found"))
        self.assertEqual(403, api._miniapp_error_code("forbidden"))
        self.assertEqual(409, api._miniapp_error_code("exists"))
        self.assertEqual(409, api._miniapp_error_code("bad_status"))
        self.assertEqual(429, api._miniapp_error_code("too_many"))
        self.assertEqual(400, api._miniapp_error_code("bad_title"))
        self.assertEqual(400, api._miniapp_error_code("note_required"))
        self.assertEqual(400, api._miniapp_error_code(""))
        self.assertEqual(502, api._miniapp_error_code("url_http_404"))
        self.assertEqual(502, api._miniapp_error_code("url_unreachable"))
        self.assertEqual(400, api._miniapp_error_code("url_private"))


class AuthAllowlistTest(unittest.TestCase):
    """_check_auth: owner-пути self-authenticated, admin-модерация — нет."""

    def setUp(self):
        self.h = api.Handler.__new__(api.Handler)
        self.h.headers = email.message.Message()
        self.h.client_address = ("127.0.0.1", 5555)
        self.h.send_json = lambda obj, code=200: None
        self.patcher = patch.object(api.Handler, "_auth_session",
                                    return_value=("", None))
        self.patcher.start()

    def tearDown(self):
        self.patcher.stop()

    def test_owner_paths_self_authenticated(self):
        for method, path in (
            ("GET", "/api/v1/miniapps/mine"),
            ("GET", "/api/v1/miniapps/app1/status"),
            ("POST", "/api/v1/miniapps"),
            ("POST", "/api/v1/miniapps/app1"),
            ("POST", "/api/v1/miniapps/app1/submit"),
            ("POST", "/api/v1/miniapps/app1/withdraw"),
            ("POST", "/api/v1/miniapps/app1/appeal"),
            ("DELETE", "/api/v1/miniapps/app1"),
        ):
            self.assertTrue(api.Handler._check_auth(self.h, method, path),
                            "%s %s должен быть self-authenticated" % (method, path))

    def test_admin_moderation_not_allowlisted(self):
        for method, path in (
            ("GET", "/api/v1/catalog/admin/queue"),
            ("GET", "/api/v1/catalog/admin/queue/sub-1"),
            ("GET", "/api/v1/catalog/admin/items"),
            ("GET", "/api/v1/catalog/admin/log"),
            ("GET", "/api/v1/catalog/admin/appeals"),
            ("POST", "/api/v1/catalog/admin/queue/sub-1/approve"),
            ("POST", "/api/v1/catalog/admin/queue/sub-1/reject"),
            ("POST", "/api/v1/catalog/admin/items/app1/status"),
            ("POST", "/api/v1/catalog/admin/appeals/ap-1/resolve"),
            ("GET", "/api/v1/botfather/admin/queue"),
            ("GET", "/api/v1/botfather/admin/metrics"),
            ("POST", "/api/v1/botfather/admin/bots/echo_bot/approve"),
            ("POST", "/api/v1/botfather/admin/bots/echo_bot/reject"),
        ):
            self.assertFalse(api.Handler._check_auth(self.h, method, path),
                             "%s %s без сессии не должен проходить" % (method, path))

    def test_admin_paths_pass_with_session_and_csrf(self):
        sess = {"user": "root", "role": "admin", "csrf": "c-token"}
        self.h.headers["X-CSRF-Token"] = "c-token"
        with patch.object(api.Handler, "_auth_session",
                          return_value=("tok", sess)):
            self.assertTrue(api.Handler._check_auth(
                self.h, "GET", "/api/v1/catalog/admin/queue"))
            self.assertTrue(api.Handler._check_auth(
                self.h, "POST", "/api/v1/catalog/admin/queue/sub-1/approve"))
        # viewer (read-only) не проходит на POST-модерацию даже с сессией
        self.h.headers["X-CSRF-Token"] = "c-token"
        with patch.object(api.Handler, "_auth_session", return_value=(
                "tok", {"user": "v", "role": "viewer", "csrf": "c-token"})):
            self.assertFalse(api.Handler._check_auth(
                self.h, "POST", "/api/v1/catalog/admin/queue/sub-1/approve"))


class OwnerDispatchTest(unittest.TestCase):
    """Диспетчеризация owner-роутов на замоканном submissions."""

    def setUp(self):
        # Идентичность владельца теперь только Basic/initData; в юнит-тесте
        # подменяем резолвер, чтобы проверить именно диспетчеризацию.
        self._orig_miniapp_uid = api.Handler._miniapp_uid
        self.p = patch.object(api.Handler, "_miniapp_uid",
                              return_value=(USER, ""))
        self.p.start()
        self.addCleanup(self.p.stop)

    def test_mine_returns_items(self):
        h = _handler("/api/v1/miniapps/mine?user_id=" + USER)
        with patch.object(api.submissions, "list_mine",
                          return_value=([{"id": "app1"}], None)) as m:
            api.Handler.do_GET(h)
        self.assertEqual(({"ok": True, "items": [{"id": "app1"}]}, 200),
                         h._responses[-1])
        self.assertEqual(USER, m.call_args[0][0])

    def test_status_not_found_is_404(self):
        h = _handler("/api/v1/miniapps/app1/status?user_id=" + USER)
        with patch.object(api.submissions, "item_status",
                          return_value=(None, "not_found")):
            api.Handler.do_GET(h)
        self.assertEqual(({"error": "not_found"}, 404), h._responses[-1])

    def test_create_dispatches_with_resolved_uid(self):
        body = {"user_id": USER, "id": "app1", "title": "App"}
        h = _handler("/api/v1/miniapps", body)
        with patch.object(api.submissions, "create_draft",
                          return_value=({"id": "app1"}, None)) as m:
            api.Handler.do_POST(h)
        self.assertEqual(({"ok": True, "item": {"id": "app1"}}, 200),
                         h._responses[-1])
        self.assertEqual(USER, m.call_args[0][0])

    def test_create_exists_is_409(self):
        h = _handler("/api/v1/miniapps", {"user_id": USER, "id": "app1"})
        with patch.object(api.submissions, "create_draft",
                          return_value=(None, "exists")):
            api.Handler.do_POST(h)
        self.assertEqual(({"error": "exists"}, 409), h._responses[-1])

    def test_submit_forbidden_is_403(self):
        h = _handler("/api/v1/miniapps/app1/submit", {"user_id": USER})
        with patch.object(api.submissions, "submit",
                          return_value=(None, "forbidden")):
            api.Handler.do_POST(h)
        self.assertEqual(({"error": "forbidden"}, 403), h._responses[-1])

    def test_appeal_empty_is_400(self):
        h = _handler("/api/v1/miniapps/app1/appeal",
                     {"user_id": USER, "text": ""})
        with patch.object(api.submissions, "file_appeal",
                          return_value=(None, "empty")):
            api.Handler.do_POST(h)
        self.assertEqual(({"error": "empty"}, 400), h._responses[-1])

    def test_bad_user_is_400(self):
        h = _handler("/api/v1/miniapps/app1/submit", {})
        # нет Basic/initData → bad_user, submissions не вызывается
        with patch.object(api.Handler, "_miniapp_uid", return_value=("", "bad_user")), \
                patch.object(api.submissions, "submit") as m:
            api.Handler.do_POST(h)
        self.assertEqual(({"error": "bad_user"}, 400), h._responses[-1])
        self.assertFalse(m.called)

    def test_user_id_fallback_removed(self):
        # Голый user_id в query/теле больше не доказывает личность.
        h = _handler("/api/v1/miniapps/mine?user_id=" + USER)
        with patch.object(api.Handler, "_miniapp_uid", self._orig_miniapp_uid), \
                patch.object(api.submissions, "list_mine") as m:
            api.Handler.do_GET(h)
        self.assertEqual(({"error": "bad_user"}, 400), h._responses[-1])
        self.assertFalse(m.called)

    def test_delete_dispatches(self):
        h = _handler("/api/v1/miniapps/app1?user_id=" + USER)
        with patch.object(api.submissions, "delete_item",
                          return_value=(True, None)) as m, \
                patch.object(api, "invalidate_caches", lambda: None):
            api.Handler.do_DELETE(h)
        self.assertEqual(({"ok": True}, 200), h._responses[-1])
        self.assertEqual((USER, "app1"), m.call_args[0])


class AdminDispatchTest(unittest.TestCase):
    """Диспетчеризация admin-модерации: actor из сессии, JSON-ответ."""

    def setUp(self):
        self.p = patch.object(api.Handler, "_auth_session",
                              return_value=("tok", {"user": "root", "role": "admin"}))
        self.p.start()
        self.p2 = patch.object(api, "invalidate_caches", lambda: None)
        self.p2.start()

    def tearDown(self):
        self.p2.stop()
        self.p.stop()

    def test_queue_get_dispatches(self):
        data = {"entries": [], "total": 0, "limit": 50, "offset": 0, "counts": {}}
        h = _handler("/api/v1/catalog/admin/queue")
        with patch.object(api.submissions, "queue_list", return_value=data) as m:
            api.Handler.do_GET(h)
        self.assertEqual((data, 200), h._responses[-1])
        self.assertTrue(m.called)

    def test_queue_status_all_disables_status_filter(self):
        data = {"entries": [], "total": 0, "limit": 50, "offset": 0, "counts": {}}
        h = _handler("/api/v1/catalog/admin/queue?status=all")
        with patch.object(api.submissions, "queue_list", return_value=data) as m:
            api.Handler.do_GET(h)
        self.assertEqual((data, 200), h._responses[-1])
        self.assertEqual("", m.call_args.kwargs.get("status"))

    def test_queue_entry_get_dispatches(self):
        entry = {"kind": "submission", "id": "sub-1"}
        h = _handler("/api/v1/catalog/admin/queue/sub-1")
        with patch.object(api.submissions, "queue_get",
                          return_value=(entry, None)):
            api.Handler.do_GET(h)
        self.assertEqual(({"ok": True, "entry": entry}, 200), h._responses[-1])

    def test_items_and_log_and_appeals_dispatch(self):
        h = _handler("/api/v1/catalog/admin/items")
        with patch.object(api.submissions, "list_items",
                          return_value={"items": [], "total": 0}):
            api.Handler.do_GET(h)
        self.assertEqual(200, h._responses[-1][1])

        h = _handler("/api/v1/catalog/admin/log")
        with patch.object(api.submissions, "log_list",
                          return_value={"entries": [], "total": 0}):
            api.Handler.do_GET(h)
        self.assertEqual(200, h._responses[-1][1])

        h = _handler("/api/v1/catalog/admin/appeals")
        with patch.object(api.submissions, "list_appeals",
                          return_value={"appeals": [], "total": 0}):
            api.Handler.do_GET(h)
        self.assertEqual(200, h._responses[-1][1])

    def test_approve_uses_actor_and_returns_json(self):
        h = _handler("/api/v1/catalog/admin/queue/sub-1/approve", {"note": "ok"})
        with patch.object(api.submissions, "approve",
                          return_value=({"id": "sub-1"}, None)) as m:
            api.Handler.do_POST(h)
        self.assertEqual(({"ok": True, "submission": {"id": "sub-1"}}, 200),
                         h._responses[-1])
        self.assertEqual("root", m.call_args[0][0])

    def test_reject_requires_note(self):
        h = _handler("/api/v1/catalog/admin/queue/sub-1/reject", {})
        with patch.object(api.submissions, "reject") as m:
            api.Handler.do_POST(h)
        self.assertEqual(({"error": "note_required"}, 400), h._responses[-1])
        self.assertFalse(m.called)

    def test_comment_reject_requires_note(self):
        h = _handler("/api/v1/catalog/admin/queue/comment/app1-1/reject", {})
        with patch.object(api.submissions, "reject_comment") as m:
            api.Handler.do_POST(h)
        self.assertEqual(({"error": "note_required"}, 400), h._responses[-1])
        self.assertFalse(m.called)

    def test_item_status_dispatches(self):
        h = _handler("/api/v1/catalog/admin/items/app1/status",
                     {"status": "hidden"})
        with patch.object(api.submissions, "set_item_status",
                          return_value=({"id": "app1"}, None)) as m:
            api.Handler.do_POST(h)
        self.assertEqual(({"ok": True, "item": {"id": "app1"}}, 200),
                         h._responses[-1])
        self.assertEqual(("root", "app1", "hidden", ""), m.call_args[0])

    def test_appeal_resolve_bad_status_is_409(self):
        # Общий маппинг T6: bad_status -> 409 (единый контракт для всех роутов).
        h = _handler("/api/v1/catalog/admin/appeals/ap-1/resolve",
                     {"decision": "maybe"})
        with patch.object(api.submissions, "resolve_appeal",
                          return_value=(None, "bad_status")):
            api.Handler.do_POST(h)
        self.assertEqual(({"error": "bad_status"}, 409), h._responses[-1])

    def test_admin_queue_without_session_is_401(self):
        h = _handler("/api/v1/catalog/admin/queue")
        del h._check_auth  # вернуть реальный _check_auth класса
        with patch.object(api.Handler, "_auth_session", return_value=("", None)):
            api.Handler.do_GET(h)
        self.assertEqual(({"error": "unauthorized"}, 401), h._responses[-1])


if __name__ == "__main__":
    unittest.main()
