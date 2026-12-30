"""Tests for the guided BotFather dialogue (no XMPP, no ejabberd needed).

Run:  python3 -m unittest server/botfather/test_botfather_dialog.py
Needs slixmpp and cryptography (same as the service itself).
"""
import importlib.util
import os
import sys
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
spec = importlib.util.spec_from_file_location("botfather_mod", os.path.join(HERE, "botfather.py"))
bf = importlib.util.module_from_spec(spec)
sys.modules["botfather_mod"] = bf
spec.loader.exec_module(bf)

USER = "alice@localhost"
OTHER = "bob@localhost"


class FakeBotFather(bf.BotFather):
    """BotFather without a connection: records what it would send."""

    def __init__(self):
        self.sent = []          # (to, text) sent through send_text/send_plain
        self.secrets_sent = []  # (to, text) credentials (encrypted path)
        self._force_plain = True
        self.has_key = True
        self.registered = set()
        self.priv = None
        self.peers = {}
        self.bots = bf.load_json(bf.BOTS_FILE, {}) or {}
        self.ratings = {}
        self.reports = []
        self._report_times = {}
        self.user_state = {}

    def __del__(self):  # slixmpp's __del__ expects a real connection object
        pass

    # transport: record what would go on the wire (before encryption)
    def send_plain(self, bare, text):
        self.sent.append((bare, text))

    def send_secret(self, bare, markup):
        if not self.has_key:
            self.sent.append((bare, "🔒 нет защищённого чата"))
            return False
        self.secrets_sent.append((bare, bf.html_markup(markup)))
        return True

    def shared_key(self, bare):
        return b"k" * 32 if self.has_key else None

    def say(self, text, who=USER):
        self.sent.clear()
        self.secrets_sent.clear()
        self.handle_command(who, text)
        return "\n".join(t for _b, t in self.sent)

    def last_secret(self):
        return self.secrets_sent[-1][1] if self.secrets_sent else ""


class DialogTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        base = self.tmp.name
        bf.BOTS_FILE = os.path.join(base, "bots.json")
        bf.BOTS_LOCK = bf.BOTS_FILE + ".lock"
        bf.PENDING.clear()
        self.fake_users = set()
        self.ctl_calls = []

        def fake_ctl(*args):
            self.ctl_calls.append(args)
            if args[0] == "register":
                self.fake_users.add(args[1])
            if args[0] == "unregister":
                self.fake_users.discard(args[1])
            return 0, ""

        bf.ejabberdctl = fake_ctl
        bf.registered_users = lambda: set(self.fake_users)
        # Старый XMPP-бот в проде отключён в пользу botfather_app; тесты
        # диалога проверяют его логику с явно включёнными командами.
        self._old_cmds_enabled = bf.XMPP_COMMANDS_ENABLED
        bf.XMPP_COMMANDS_ENABLED = True
        self.b = FakeBotFather()

    def tearDown(self):
        bf.XMPP_COMMANDS_ENABLED = self._old_cmds_enabled
        self.tmp.cleanup()
        bf.PENDING.clear()

    # --- name validation -------------------------------------------------
    def test_name_problem(self):
        self.assertEqual(bf.name_problem("echo_bot"), "")
        self.assertEqual(bf.name_problem("@Echo_Bot"), "")
        self.assertIn("_bot", bf.name_problem("mybot"))
        self.assertIn("my_bot", bf.name_problem("mybot"))
        self.assertIn("начинаться с буквы", bf.name_problem("1abc_bot"))
        self.assertIn("латиницу", bf.name_problem("мой_bot"))
        self.assertIn("короткое", bf.name_problem("a_bot"))
        self.assertIn("длинное", bf.name_problem("a" * 30 + "_bot"))
        self.assertIn("пусто", bf.name_problem("  "))

    def test_reserved_names_are_rejected(self):
        # Регрессия: раньше список содержал только основы (botfather, support),
        # а имя обязано заканчиваться на _bot — поэтому проверка была мертва.
        for name in ("botfather_bot", "support_bot", "hgmonitor_bot",
                     "admin_bot", "tokenbot_bot", "@BotFather_Bot"):
            reason = bf.name_problem(name)
            self.assertIn("занято системой", reason, name)
            self.assertEqual("", bf.name_problem("echo_bot"), "echo_bot должен быть допустим")

    def test_reserved_name_not_created(self):
        self.b.say("/newbot")
        out = self.b.say("botfather_bot")
        self.assertIn("занято системой", out)
        self.assertNotIn("botfather_bot", self.fake_users)
        self.assertEqual(bf.pending_get(USER)["flow"], "newbot")
        out = self.b.say("/newbot support_bot")
        self.assertIn("занято системой", out)
        self.assertNotIn("support_bot", self.fake_users)

    def test_reserved_is_reachable_for_suffixed_names(self):
        # Каждое имя с суффиксом _bot не должно считаться допустимым, если
        # его основа зарезервирована.
        for stem in ("admin", "support", "botfather", "tokenbot"):
            self.assertIn("занято системой", bf.name_problem(stem + "_bot"), stem)

    # --- /newbot guided ----------------------------------------------------
    def test_newbot_asks_name_then_creates(self):
        out = self.b.say("/newbot")
        self.assertIn("следующим сообщением", out)
        self.assertIn("_bot", out)
        self.assertEqual(bf.pending_get(USER)["flow"], "newbot")

        out = self.b.say("my_test_bot")
        self.assertEqual(bf.pending_get(USER), None)
        self.assertIn("my_test_bot", self.b.last_secret())
        self.assertIn("Токен", self.b.last_secret())
        self.assertIn("my_test_bot", self.fake_users)
        rec = bf.load_json(bf.BOTS_FILE, {})["my_test_bot"]
        self.assertEqual(rec["owner"], USER)
        self.assertTrue(rec["token"])

    def test_newbot_bad_name_keeps_asking(self):
        self.b.say("/newbot")
        out = self.b.say("mybot")
        self.assertIn("_bot", out)
        self.assertEqual(bf.pending_get(USER)["flow"], "newbot")
        self.assertNotIn("mybot", self.fake_users)
        self.b.say("my_bot")
        self.assertIn("my_bot", self.fake_users)
        self.assertIsNone(bf.pending_get(USER))

    def test_newbot_taken_name_keeps_asking(self):
        self.b.say("/newbot")
        self.fake_users.add("taken_bot")
        out = self.b.say("taken_bot")
        self.assertIn("занято", out)
        self.assertEqual(bf.pending_get(USER)["flow"], "newbot")

    def test_newbot_one_line_still_works(self):
        self.b.say("/newbot echo_bot")
        self.assertIn("echo_bot", self.fake_users)
        self.assertIn("Токен", self.b.last_secret())
        self.assertIsNone(bf.pending_get(USER))

    def test_newbot_without_secure_chat_does_not_create(self):
        self.b.has_key = False
        self.b.say("/newbot")
        out = self.b.say("echo_bot")
        self.assertIn("защищённом чате", out)
        self.assertNotIn("echo_bot", self.fake_users)
        # still waiting: after the key arrives the same name works
        self.assertEqual(bf.pending_get(USER)["flow"], "newbot")
        self.b.has_key = True
        self.b.say("echo_bot")
        self.assertIn("echo_bot", self.fake_users)

    def test_cancel(self):
        self.b.say("/newbot")
        self.assertIn("Отменено", self.b.say("/cancel"))
        self.assertIsNone(bf.pending_get(USER))
        self.assertIn("Я BotFather", self.b.say("echo_bot"))
        self.assertIn("нечего", self.b.say("/cancel"))

    def test_other_command_replaces_dialog(self):
        self.b.say("/newbot")
        self.b.say("/mybots")
        self.assertIsNone(bf.pending_get(USER))

    def test_pending_expires(self):
        bf.pending_set(USER, now=1000.0, flow="newbot")
        self.assertIsNone(bf.pending_get(USER, now=1000.0 + bf.PENDING_TTL_SEC + 1))
        self.assertIsNone(bf.pending_get(USER))  # removed once expired

    def test_dialog_is_per_user(self):
        self.b.say("/newbot", who=USER)
        self.assertIsNone(bf.pending_get(OTHER))
        out = self.b.say("echo_bot", who=OTHER)
        self.assertIn("Я BotFather", out)
        self.assertNotIn("echo_bot", self.fake_users)

    # --- tokens inside BotFather ---------------------------------------------
    def _make(self, name, owner=USER, token="tok-" + "x" * 30):
        self.fake_users.add(name)
        bots = bf.load_json(bf.BOTS_FILE, {}) or {}
        bots[name] = {"owner": owner, "created": "2026-12-15T00:00:00+00:00", "token": token,
                      "token_sha256": "h", "public": True, "tags": []}
        bf.save_json(bf.BOTS_FILE, bots)
        self.b.bots = bots

    def test_show_one_bot_no_questions(self):
        self._make("echo_bot")
        self.b.say("/show")
        self.assertIn("tok-xxxx", self.b.last_secret())
        self.assertIsNone(bf.pending_get(USER))

    def test_show_picks_among_several(self):
        self._make("a_bot", token="TOKEN-A-" + "1" * 24)
        self._make("b_bot", token="TOKEN-B-" + "2" * 24)
        out = self.b.say("/show")
        self.assertIn("1. @a_bot", out)
        self.assertIn("2. @b_bot", out)
        self.b.say("2")
        self.assertIn("TOKEN-B-", self.b.last_secret())
        self.assertIsNone(bf.pending_get(USER))

    def test_show_by_name_and_foreign_bot(self):
        self._make("a_bot")
        self._make("c_bot", owner=OTHER)
        self.b.say("/show a_bot")
        self.assertIn("a_bot", self.b.last_secret())
        out = self.b.say("/show c_bot")
        self.assertEqual(self.b.secrets_sent, [])
        self.assertIn("не найден", out)

    def test_show_never_plaintext(self):
        self._make("a_bot")
        self.b.has_key = False
        out = self.b.say("/show a_bot")
        self.assertNotIn("tok-", out)
        self.assertIn("защищённ", out)

    def test_foreign_bot_not_offered_in_pick(self):
        self._make("a_bot")
        self._make("c_bot", owner=OTHER)
        self._make("d_bot")
        out = self.b.say("/token")
        self.assertNotIn("c_bot", out)
        out = self.b.say("c_bot")
        self.assertIn("Не нашёл", out)
        self.assertEqual(bf.pending_get(USER)["flow"], "pick")

    def test_token_rotation_from_dialog(self):
        self._make("a_bot", token="OLD" + "o" * 40)
        self.b.say("/newtoken")  # alias, single bot
        new = bf.load_json(bf.BOTS_FILE, {})["a_bot"]["token"]
        self.assertNotEqual(new, "OLD" + "o" * 40)
        self.assertIn(new, self.b.last_secret())
        self.assertTrue(any(c[0] == "change_password" for c in self.ctl_calls))

    def test_mybots_masks_tokens(self):
        self._make("a_bot", token="SECRET" + "s" * 30)
        out = self.b.say("/mybots")
        self.assertIn("•••ssss", out)
        self.assertNotIn("SECRET", out)

    # --- other management dialogs ----------------------------------------------
    def test_setname_dialog_and_validation_retry(self):
        self._make("a_bot")
        out = self.b.say("/setname")
        self.assertIn("название", out)
        out = self.b.say("x" * 70)
        self.assertIn("длиннее 64", out)
        self.assertEqual(bf.pending_get(USER)["flow"], "value")
        self.b.say("Мой Бот")
        self.assertIsNone(bf.pending_get(USER))
        self.assertEqual(bf.load_json(bf.BOTS_FILE, {})["a_bot"]["display_name"], "Мой Бот")

    def test_setdescription_with_bot_given_asks_only_text(self):
        self._make("a_bot")
        self._make("b_bot")
        out = self.b.say("/setdescription b_bot")
        self.assertIn("@b_bot", out)
        self.b.say("Эхо-бот для тестов")
        self.assertEqual(bf.load_json(bf.BOTS_FILE, {})["b_bot"]["description"], "Эхо-бот для тестов")

    def test_public_dialog(self):
        self._make("a_bot")
        self.b.say("/public")
        out = self.b.say("maybe")
        self.assertIn("on или off", out)
        self.b.say("off")
        self.assertFalse(bf.load_json(bf.BOTS_FILE, {})["a_bot"]["public"])

    def test_newbot_created_private_by_default(self):
        # Creation must not equal publication (Discord-style opt-in):
        # a fresh bot is hidden from the catalog until /public on.
        self.b.say("/newbot")
        self.b.say("fresh_bot")
        rec = bf.load_json(bf.BOTS_FILE, {})["fresh_bot"]
        self.assertFalse(rec["public"])
        self.assertIn("не опубликован", self.b.last_secret())

    def test_owner_cannot_rate_own_bot_but_other_user_can(self):
        self._make("a_bot")  # owned by USER (alice)
        old_ratings_file = bf.RATINGS_FILE
        bf.RATINGS_FILE = os.path.join(self.tmp.name, "ratings.json")
        try:
            out = self.b.say("HGRATE1:a_bot:5", who=USER)
            self.assertIn("Владелец не может оценивать", out)
            self.assertEqual(self.b.ratings.get("a_bot", {}), {})
            self.b.say("HGRATE1:a_bot:4", who=OTHER)
            self.assertEqual(self.b.ratings["a_bot"][OTHER], 4)
        finally:
            bf.RATINGS_FILE = old_ratings_file

    def test_setcommands_dialog_and_clear(self):
        self._make("a_bot")
        self.b.say("/setcommands")
        self.b.say("start Начать\nhelp Помощь")
        cmds = bf.load_json(bf.BOTS_FILE, {})["a_bot"]["commands"]
        self.assertEqual([c["command"] for c in cmds], ["start", "help"])
        self.b.say("/setcommands")
        self.b.say("-")
        self.assertEqual(bf.load_json(bf.BOTS_FILE, {})["a_bot"]["commands"], [])

    def test_revoke_dialog_needs_confirmation(self):
        self._make("a_bot")
        out = self.b.say("/revoke")
        self.assertIn("Удалить @a_bot", out)
        self.assertIn("a_bot", self.fake_users)
        self.b.say("нет")
        self.assertIn("a_bot", self.fake_users)
        self.b.say("/revoke")
        self.b.say("да")
        self.assertNotIn("a_bot", self.fake_users)
        self.assertNotIn("a_bot", bf.load_json(bf.BOTS_FILE, {}))

    def test_revoke_one_line_unchanged_for_app(self):
        self._make("a_bot")
        self.b.say("/revoke a_bot")
        self.assertNotIn("a_bot", self.fake_users)

    def test_no_bots_message(self):
        out = self.b.say("/show")
        self.assertIn("нет ботов", out)
        self.assertIn("/newbot", out)
        self.assertIsNone(bf.pending_get(USER))

    def test_app_one_line_commands_unchanged(self):
        self._make("a_bot")
        self.b.say("/setname a_bot Новое имя")
        self.assertEqual(bf.load_json(bf.BOTS_FILE, {})["a_bot"]["display_name"], "Новое имя")
        self.b.say("/setabouttext a_bot коротко")
        self.assertEqual(bf.load_json(bf.BOTS_FILE, {})["a_bot"]["about_text"], "коротко")
        self.b.say("/token a_bot")
        self.assertTrue(self.b.last_secret())
        self.assertIsNone(bf.pending_get(USER))


class FormattingTest(DialogTest):
    """Same fixtures; checks the wire format of the messages."""

    def test_markup_helpers(self):
        self.assertEqual(bf.text_markup("a <b> & c\nd"), "a &lt;b&gt; &amp; c<br>d")
        self.assertEqual(bf.html_markup("<b>x</b>\ny"), "<b>x</b><br>y")
        self.assertEqual(bf.code("a<b"), "<code>a&lt;b</code>")
        self.assertNotIn("\n", bf.html_markup("1\n2\r\n3"))

    def test_plain_messages_are_escaped_and_have_no_raw_newlines(self):
        out = self.b.say("/setname a_bot")  # no bots yet
        self.assertNotIn("\n", out)
        self.b.send_text(USER, "Используйте /show <имя>\nи всё")
        wire = self.b.sent[-1][1]
        self.assertIn("&lt;имя&gt;", wire)
        self.assertNotIn("<имя>", wire)
        self.assertIn("<br>", wire)

    def test_token_is_copyable_code_span(self):
        tok = "AbC-123_" + "x" * 35
        self._make("echo_bot", token=tok)
        self.b.say("/show echo_bot")
        msg = self.b.last_secret()
        self.assertIn("<code>%s</code>" % tok, msg)
        self.assertEqual(msg.count("<code>"), msg.count("</code>"))
        self.assertNotIn("\n", msg)
        self.assertLess(len(msg), 700)

    def test_created_message_has_copyable_token_and_server(self):
        self.b.say("/newbot echo_bot")
        msg = self.b.last_secret()
        tok = bf.load_json(bf.BOTS_FILE, {})["echo_bot"]["token"]
        self.assertIn("<code>%s</code>" % tok, msg)
        self.assertIn("<code>%s:%s</code>" % (bf.HOST_PUBLIC, bf.PORT), msg)
        self.assertIn("<b>Бот создан!</b>", msg)
        self.assertNotIn("\n", msg)
        self.assertLess(len(msg), 900)
        self.assertNotIn("xmpp", msg.lower())
        self.assertNotIn("jid", msg.lower())

    def test_reissue_message_has_copyable_token(self):
        self._make("a_bot", token="OLD" + "o" * 40)
        self.b.say("/token a_bot")
        new = bf.load_json(bf.BOTS_FILE, {})["a_bot"]["token"]
        self.assertIn("<code>%s</code>" % new, self.b.last_secret())

    def test_user_text_cannot_inject_markup(self):
        self._make("a_bot")
        bots = bf.load_json(bf.BOTS_FILE, {})
        bots["a_bot"]["description"] = "<script>x</script><b>hi</b>"
        bf.save_json(bf.BOTS_FILE, bots)
        out = self.b.say("/mybots")
        self.assertNotIn("<script>", out)
        self.assertIn("&lt;script&gt;", out)
        self.assertNotIn("<b>hi</b>", out)

    def test_help_is_formatted(self):
        out = self.b.say("/help")
        self.assertIn("<b>BotFather — справка</b>", out)
        self.assertIn("Добро пожаловать!", out)
        self.assertIn("<b>Быстрый старт</b>", out)
        self.assertIn("<code>/newbot</code>", out)
        self.assertNotIn("\n", out)
        self.assertEqual(out.count("<code>"), out.count("</code>"))
        self.assertEqual(out.count("<b>"), out.count("</b>"))
        for word in ("xmpp", "ejabberd", "jabber", "jid"):
            self.assertNotIn(word, out.lower())

    def test_start_shows_welcome(self):
        out = self.b.say("/start")
        self.assertIn("<b>BotFather — справка</b>", out)
        self.assertIn("Добро пожаловать!", out)
        self.assertIn("<code>/newbot</code>", out)
        self.assertIn("<code>/help</code>", out)

    def test_dialog_prompts_are_formatted(self):
        out = self.b.say("/newbot")
        self.assertIn("<code>_bot</code>", out)
        self.assertNotIn("\n", out)
        out = self.b.say("mybot")
        self.assertIn("Имя не подходит", out)
        self.assertIn("my_bot", out)

    # --- inline buttons (HGCB1) ---------------------------------------------
    def test_menu_buttons_one_per_row(self):
        # Кнопки меню идут друг за другом (по одной в ряд), а не парами.
        for row in bf.MENU_BUTTONS:
            self.assertEqual(len(row), 1, row)

    def test_hgcb1_plain_executes_command(self):
        self._make("echo_bot")
        out = self.b.say("HGCB1:m1:/mybots")
        self.assertIn("@echo_bot", out)
        self.assertNotIn("Здравствуйте", out)

    def test_hgcb1_encrypted_executes_command(self):
        # Регрессия: нажатие кнопки после HGKEY-обмена приходило шифрованным
        # HGENC1, а ветка HGCB1 смотрела только в сырое тело — бот отвечал
        # приветствием вместо команды (прод, 24.12).
        from cryptography.hazmat.primitives.asymmetric import ec
        from cryptography.hazmat.primitives import serialization
        from cryptography.hazmat.primitives.ciphers.aead import AESGCM
        import base64 as _b64
        import os as _os
        import types as _types

        self._make("echo_bot")
        server_priv = ec.generate_private_key(ec.SECP256R1())
        client_priv = ec.generate_private_key(ec.SECP256R1())
        self.b.priv = server_priv
        pub_der = client_priv.public_key().public_bytes(
            serialization.Encoding.DER,
            serialization.PublicFormat.SubjectPublicKeyInfo)
        self.b.peers[USER] = _b64.b64encode(pub_der).decode()
        # ключ считаем тем же путём, что и сервер при decrypt()
        import types as _t
        self.b.shared_key = _t.MethodType(bf.BotFather.shared_key, self.b)
        key = self.b.shared_key(USER)
        self.assertIsNotNone(key)
        iv = _os.urandom(12)
        ct = AESGCM(key).encrypt(iv, b"HGCB1:m1:/mybots", None)
        body = "HGENC1:" + _b64.b64encode(iv + ct).decode()
        # Транспорт не шифруем повторно: проверяем именно команду, не клиенту-bytes.
        self.b._deliver = lambda bare, markup: self.b.sent.append((bare, markup))
        self.b.send_with_buttons = lambda bare, text, buttons: self.b.sent.append((bare, text))
        self.b.sent.clear()
        self.b.on_message({"type": "chat",
                            "from": _types.SimpleNamespace(bare=USER),
                            "body": body})
        out = "\n".join(t for _b, t in self.b.sent)
        self.assertIn("@echo_bot", out)
        self.assertNotIn("Здравствуйте", out)


    def test_publishapp_wizard_sends_url_and_preview(self):
        from unittest import mock
        calls = []
        res = {
            "id": "app_test", "status": "pending",
            "preview": {"title": "Example App", "description": "Краткое описание"},
            "app_url": "https://hydrachat.online/app_test",
            "review_url": "https://hydrachat.online/api/public/miniapps/review/tok123",
        }
        def fake_publish(owner, payload):
            calls.append((owner, payload))
            return res, None
        with mock.patch.object(bf, "_publish_miniapp", side_effect=fake_publish):
            out = self.b.say("/publishapp")
            self.assertIn("HTTPS", out)
            out = self.b.say("http://example.com/app")
            self.assertIn("HTTPS", out)
            out = self.b.say("https://example.com/app")
            self.assertIn("название", out.lower())
            out = self.b.say("Example App")
            self.assertIn("описание", out.lower())
            out = self.b.say("-")
        self.assertEqual(1, len(calls))
        owner, payload = calls[0]
        self.assertEqual(USER, owner)
        self.assertEqual("https://example.com/app", payload["url"])
        self.assertEqual("Example App", payload["title"])
        self.assertEqual("", payload["description"])
        self.assertIn("Example App", out)
        self.assertIn("https://example.com/app", out)
        self.assertIn("review/tok123", out)
        self.assertIsNone(bf.pending_get(USER))

    def test_publishapp_error_is_reported(self):
        from unittest import mock
        with mock.patch.object(bf, "_publish_miniapp", return_value=(None, "url_unreachable")):
            self.b.say("/publishapp")
            self.b.say("https://example.com/app")
            self.b.say("Example App")
            out = self.b.say("desc")
        self.assertIn("Не удалось открыть", out)
        self.assertIsNone(bf.pending_get(USER))


if __name__ == "__main__":
    unittest.main()
