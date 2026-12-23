"""Паритет правил имён ботов между XMPP-BotFather и BotFather mini app (P3).

Оба фронта пишут в один `/opt/botfather/bots.json` и создают XMPP-аккаунты,
поэтому резервирование имён и квоты обязаны совпадать. Иначе пользователь
обходит запрет через mini app или XMPP-бота. Раньше `RESERVED` в
`server/botfather/botfather.py` хранил основы без `_bot` и был недостижим.

Прогон: cd server-admin && PYTHONDONTWRITEBYTECODE=1 PYTHONPATH=. \
        python3 tools/test_botname_rules_parity.py
"""
import importlib.util
import os
import sys
import types
import unittest

import hg_panel  # noqa: F401  (локальный пакет — см. test_moderation_api)

from hg_panel import botfather_api

REPO_ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
BOT_PATH = os.path.join(REPO_ROOT, "server", "botfather", "botfather.py")


def _load_botfather():
    # botfather.py наследует slixmpp.ClientXMPP, а slixmpp в CI-раннере панели
    # может отсутствовать. Для проверки чистых правил (RESERVED/name_problem/
    # квоты) реальный XMPP-клиент не нужен — подставляем минимальную заглушку.
    if "slixmpp" not in sys.modules:
        try:
            import slixmpp  # noqa: F401
        except ImportError:
            stub = types.ModuleType("slixmpp")

            class _ClientXMPP:
                pass

            stub.ClientXMPP = _ClientXMPP
            sys.modules["slixmpp"] = stub
    spec = importlib.util.spec_from_file_location("botfather_parity_mod", BOT_PATH)
    mod = importlib.util.module_from_spec(spec)
    sys.modules["botfather_parity_mod"] = mod
    spec.loader.exec_module(mod)
    return mod


try:
    bf = _load_botfather()
except ImportError as exc:  # cryptography недоступна даже при заглушке slixmpp
    bf = None
    _IMPORT_ERROR = exc
else:
    _IMPORT_ERROR = None


@unittest.skipIf(bf is None, "server/botfather/botfather.py не импортируется: %s" % _IMPORT_ERROR)
class BotNameRulesParityTest(unittest.TestCase):
    def test_reserved_bot_names_are_reachable_in_xmpp_bot(self):
        for name in ("botfather_bot", "support_bot", "hgmonitor_bot",
                     "admin_bot", "tokenbot_bot"):
            self.assertIn("занято системой", bf.name_problem(name), name)
            self.assertIn(name, bf.RESERVED, name)

    def test_every_miniapp_reserved_name_is_reserved_by_xmpp_bot(self):
        # mini app проверяет вступление точного имени в RESERVED до формы.
        missing = sorted(n for n in botfather_api.RESERVED if n not in bf.RESERVED)
        self.assertEqual([], missing)

    def test_every_xmpp_reserved_name_is_reserved_by_miniapp(self):
        # Обратное включение: сервисные аккаунты (основы без _bot) mini app
        # тоже должны отклонять кодом reserved, а не трактовать как кривую форму.
        missing = sorted(n for n in bf.RESERVED if n not in botfather_api.RESERVED)
        self.assertEqual([], missing)

    def test_same_verdict_on_candidate_names(self):
        # Для имён, которые вообще могут быть созданы (с _bot), вердикт
        # «допустимо/отклонено» должен совпадать у обоих фронтов.
        candidates = [s + "_bot" for s in sorted(bf._RESERVED_STEMS)]
        candidates += ["echo_bot", "my_cool_bot", "a1_bot", "aa_bot",
                       "a_bot", "mybot", "1abc_bot", "мой_bot"]
        for name in candidates:
            xmpp_reason = bf.name_problem(name)
            api_code = botfather_api.name_problem(name)
            self.assertEqual(bool(xmpp_reason), bool(api_code), name)
            if api_code and name not in botfather_api.RESERVED:
                self.assertEqual("bad_bot_name", api_code, name)
            if name in botfather_api.RESERVED:
                self.assertEqual("reserved", api_code, name)
                self.assertIn("занято системой", xmpp_reason, name)

    def test_quota_constants_match(self):
        self.assertEqual(bf.BOT_QUOTA_PER_OWNER, botfather_api.BOT_QUOTA_PER_OWNER)
        self.assertEqual(bf.BOT_CREATE_WINDOW_SEC, botfather_api.BOT_CREATE_WINDOW_SEC)
        self.assertEqual(bf.BOT_CREATE_MAX_PER_WINDOW,
                         botfather_api.BOT_CREATE_MAX_PER_WINDOW)


if __name__ == "__main__":
    unittest.main(verbosity=1)
