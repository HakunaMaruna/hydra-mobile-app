"""Tests for app account security: password change/reset, recovery email and TOTP 2FA."""
import base64
import email.message
import io
import json
import os
import re
import struct
import tempfile
import time
import unittest
from unittest.mock import patch

from hg_panel import account_security as sec

_REAL_SEND_MAIL_ASYNC = sec.send_mail_async


class AccountSecurityBase(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.db_patch = patch.object(sec, "DB_PATH", os.path.join(self.temp.name, "sec.db"))
        self.key_patch = patch.object(sec, "KEY_FILE", os.path.join(self.temp.name, "security.key"))
        self.db_patch.start()
        self.key_patch.start()
        sec._READY_DB.discard(sec.DB_PATH)
        sec._FERNET.clear()
        self.passwords = {"alice": "OldPass123", "bob": "Bobby12345"}
        self.outbox = []

        def verify(user, pw):
            return self.passwords.get(user) == pw

        def setpw(user, pw):
            self.passwords[user] = pw
            return True

        def send(to, subject, text):
            self.outbox.append({"to": to, "subject": subject, "text": text})

        self.patches = [
            patch.object(sec, "verify_password", side_effect=verify),
            patch.object(sec, "set_password", side_effect=setpw),
            patch.object(sec, "send_mail", side_effect=send),
            # Keep background mail deterministic in tests.
            patch.object(sec, "send_mail_async",
                         side_effect=lambda to, subject, text, username="", ip="": send(to, subject, text)),
        ]
        for p in self.patches:
            p.start()

    def tearDown(self):
        for p in reversed(self.patches):
            p.stop()
        self.db_patch.stop()
        self.key_patch.stop()
        self.temp.cleanup()

    def last_code(self):
        m = re.search(r"\b(\d{6})\b", self.outbox[-1]["text"])
        assert m, "no code in mail"
        return m.group(1)

    def bind_email(self):
        res, err = sec.request_email_code("alice", "alice@example.com", "1.2.3.4")
        self.assertIsNone(err)
        code = self.last_code()
        res, err = sec.verify_email_code("alice", code, "1.2.3.4")
        self.assertIsNone(err)

    def enable_totp(self):
        setup, err = sec.totp_setup("alice", "1.2.3.4")
        self.assertIsNone(err)
        code = sec.totp_code(setup["secret"], int(time.time()) // 30)
        res, err = sec.totp_enable("alice", code, "1.2.3.4")
        self.assertIsNone(err)
        return setup["secret"], res["backupCodes"]


class EmailAndPasswordTest(AccountSecurityBase):
    def test_email_verification_one_time_and_expiry(self):
        res, err = sec.request_email_code("alice", "alice@example.com", "1.2.3.4")
        self.assertIsNone(err)
        code = self.last_code()
        self.assertFalse(sec.get_status("alice")["emailVerified"])
        # Wrong code rejected, then correct code verifies and cannot be reused.
        _, err = sec.verify_email_code("alice", "000000", "1.2.3.4")
        self.assertEqual("invalid_code", err)
        _, err = sec.verify_email_code("alice", code, "1.2.3.4")
        self.assertIsNone(err)
        self.assertTrue(sec.get_status("alice")["emailVerified"])
        _, err = sec.verify_email_code("alice", code, "1.2.3.4")
        self.assertEqual("invalid_code", err)
        # Expired code is rejected.
        res, err = sec.request_email_code("alice", "alice2@example.com", "1.2.3.5")
        self.assertIsNone(err)
        code2 = self.last_code()
        with sec._LOCK:
            conn = sec._connect()
            conn.execute("UPDATE email_codes SET expires_at=? WHERE purpose='verify_email'", (int(time.time()) - 1,))
            conn.commit()
            conn.close()
        _, err = sec.verify_email_code("alice", code2, "1.2.3.4")
        self.assertEqual("invalid_code", err)

    def test_email_validation(self):
        _, err = sec.request_email_code("alice", "not-an-email", "1.2.3.4")
        self.assertEqual("bad_email", err)
        self.assertEqual("", sec.get_status("alice")["email"])

    def test_change_password(self):
        _, err = sec.change_password("alice", "wrong", "NewPass123", "1.2.3.4")
        self.assertEqual("invalid_current_password", err)
        _, err = sec.change_password("alice", "OldPass123", "short", "1.2.3.4")
        self.assertEqual("weak_password", err)
        _, err = sec.change_password("alice", "OldPass123", "OldPass123", "1.2.3.4")
        self.assertEqual("same_password", err)
        res, err = sec.change_password("alice", "OldPass123", "NewPass456", "1.2.3.4")
        self.assertIsNone(err)
        self.assertTrue(res["ok"])
        self.assertEqual("NewPass456", self.passwords["alice"])
        # Old password no longer authenticates.
        _, err = sec.change_password("alice", "OldPass123", "Other12345", "1.2.3.4")
        self.assertEqual("invalid_current_password", err)

    def test_change_password_logout_other_kicks_sessions(self):
        calls = []
        with patch.object(sec, "kick_user_sessions", side_effect=lambda u: calls.append(u) or True):
            res, err = sec.change_password("alice", "OldPass123", "NewPass456", "1.2.3.4", logout_other=False)
            self.assertIsNone(err)
            self.assertEqual([], calls)
            res, err = sec.change_password("alice", "NewPass456", "NewPass789", "1.2.3.4", logout_other=True)
            self.assertIsNone(err)
            self.assertEqual(["alice"], calls)
        # Kick failure must not fail the password change and is audited.
        with patch.object(sec, "kick_user_sessions", side_effect=RuntimeError("boom")):
            res, err = sec.change_password("alice", "NewPass789", "NewPass000", "1.2.3.4", logout_other=True)
        self.assertIsNone(err)
        self.assertTrue(res["ok"])
        self.assertEqual("NewPass000", self.passwords["alice"])
        with sec._LOCK:
            conn = sec._connect()
            events = [r["event"] for r in conn.execute(
                "SELECT event FROM audit_log WHERE username='alice' ORDER BY id").fetchall()]
            conn.close()
        self.assertIn("kick_failed", events)

    def test_forgot_reset_generic_and_one_time(self):
        # Unknown account returns identical success and sends nothing.
        res, err = sec.forgot_password("nobody", "1.2.3.4")
        self.assertEqual(({"ok": True}, None), (res, err))
        self.assertEqual(0, len(self.outbox))
        # Account without verified email: still generic, no mail.
        res, err = sec.forgot_password("alice", "1.2.3.4")
        self.assertEqual(({"ok": True}, None), (res, err))
        self.assertEqual(0, len(self.outbox))
        self.bind_email()
        sec.forgot_password("alice", "1.2.3.5")
        self.assertEqual(2, len(self.outbox))
        code = self.last_code()
        self.assertEqual("alice@example.com", self.outbox[-1]["to"])
        # Reset by email works, consumes code.
        res, err = sec.reset_password("alice@example.com", code, "ResetPass789", "1.2.3.5")
        self.assertIsNone(err)
        self.assertEqual("ResetPass789", self.passwords["alice"])
        _, err = sec.reset_password("alice@example.com", code, "Another123", "1.2.3.5")
        self.assertEqual("invalid_code", err)
        # Weak password rejected before code check.
        _, err = sec.reset_password("alice", "123", "123", "1.2.3.5")
        self.assertEqual("weak_password", err)

    def test_forgot_password_async_mail_and_identical_response(self):
        self.bind_email()
        real_async = _REAL_SEND_MAIL_ASYNC

        def run_sync(to, subject, text, username="", ip=""):
            return real_async(to, subject, text, username, ip).join()

        unknown = patch.object(sec, "send_mail_async", side_effect=run_sync)
        with unknown:
            res_unknown, _ = sec.forgot_password("nobody", "1.2.3.9")
        known = patch.object(sec, "send_mail_async", side_effect=run_sync)
        with known:
            res_known, err = sec.forgot_password("alice", "1.2.3.9")
        self.assertEqual({"ok": True}, res_unknown)
        self.assertEqual({"ok": True}, res_known)
        self.assertIsNone(err)
        self.assertEqual("alice@example.com", self.outbox[-1]["to"])
        with sec._LOCK:
            conn = sec._connect()
            events = [r["event"] for r in conn.execute(
                "SELECT event FROM audit_log WHERE username='alice'").fetchall()]
            conn.close()
        self.assertIn("password_reset_requested", events)

    def test_reset_password_kicks_sessions_best_effort(self):
        self.bind_email()
        sec.forgot_password("alice", "1.2.3.4")
        code = self.last_code()
        calls = []
        with patch.object(sec, "kick_user_sessions", side_effect=lambda u: calls.append(u) or True):
            res, err = sec.reset_password("alice@example.com", code, "ResetPass789", "1.2.3.4")
        self.assertIsNone(err)
        self.assertEqual(["alice"], calls)
        sec.forgot_password("alice", "1.2.3.4")
        code2 = self.last_code()
        with patch.object(sec, "kick_user_sessions", side_effect=RuntimeError("boom")):
            res, err = sec.reset_password("alice@example.com", code2, "ResetPass999", "1.2.3.4")
        self.assertIsNone(err)
        self.assertTrue(res["ok"])
        self.assertEqual("ResetPass999", self.passwords["alice"])
        with sec._LOCK:
            conn = sec._connect()
            events = [r["event"] for r in conn.execute(
                "SELECT event FROM audit_log WHERE username='alice'").fetchall()]
            conn.close()
        self.assertIn("kick_failed", events)

    def test_kick_user_sessions_uses_core_kick_user(self):
        from hg_panel import core
        with patch.object(core, "kick_user", return_value=(2, True)) as mocked:
            self.assertTrue(sec.kick_user_sessions("alice"))
        mocked.assert_called_once_with("alice", core.DOMAIN)
        with patch.object(core, "kick_user", return_value=(None, False)):
            self.assertFalse(sec.kick_user_sessions("alice"))
        with patch.object(core, "kick_user", side_effect=RuntimeError("down")):
            self.assertFalse(sec.kick_user_sessions("alice"))

    def test_email_change_keeps_old_until_new_verified(self):
        self.bind_email()
        res, err = sec.request_email_code("alice", "new@example.com", "1.2.3.4")
        self.assertIsNone(err)
        status = sec.get_status("alice")
        self.assertEqual("alice@example.com", status["email"])
        self.assertTrue(status["emailVerified"])
        code = self.last_code()
        _, err = sec.verify_email_code("alice", code, "1.2.3.4")
        self.assertIsNone(err)
        status = sec.get_status("alice")
        self.assertEqual("new@example.com", status["email"])
        self.assertTrue(status["emailVerified"])

    def test_email_send_failure_keeps_verified_email(self):
        self.bind_email()
        before = sec.get_status("alice")
        self.assertTrue(before["emailVerified"])
        self.assertEqual("alice@example.com", before["email"])
        with patch.object(sec, "send_mail", side_effect=RuntimeError("smtp down")):
            res, err = sec.request_email_code("alice", "new@example.com", "1.2.3.4")
        self.assertIsNone(res)
        self.assertEqual("email_unavailable", err)
        after = sec.get_status("alice")
        self.assertEqual("alice@example.com", after["email"])
        self.assertTrue(after["emailVerified"])
        # No verification code row was created for the failed request.
        with sec._LOCK:
            conn = sec._connect()
            n = conn.execute("SELECT COUNT(*) FROM email_codes WHERE username='alice'").fetchone()[0]
            conn.close()
        self.assertEqual(1, n)

    def test_db_file_permissions_and_cleanup(self):
        sec._ensure_db()
        self.assertEqual(0o600, os.stat(sec.DB_PATH).st_mode & 0o777)
        now = int(time.time())
        with sec._LOCK:
            conn = sec._connect()
            conn.execute("INSERT INTO audit_log(ts, username, event) VALUES (?,?,?)",
                         (now - 200 * 86400, "old", "old_event"))
            conn.execute("INSERT INTO rate_limits(bucket, key, ts) VALUES (?,?,?)",
                         ("old_bucket", "k", now - 2 * 86400))
            conn.commit()
            conn.close()
        old_audit, old_rate = sec._audit_writes, sec._rate_writes
        try:
            sec._audit_writes = 0
            sec._rate_writes = 0
            sec._audit("alice", "fresh_event", "1.2.3.4")
            sec._rate_hit("bucket", "key", 5, 60)
        finally:
            sec._audit_writes, sec._rate_writes = old_audit, old_rate
        with sec._LOCK:
            conn = sec._connect()
            old_a = conn.execute("SELECT COUNT(*) FROM audit_log WHERE event='old_event'").fetchone()[0]
            old_r = conn.execute("SELECT COUNT(*) FROM rate_limits WHERE bucket='old_bucket'").fetchone()[0]
            new_a = conn.execute("SELECT COUNT(*) FROM audit_log WHERE event='fresh_event'").fetchone()[0]
            conn.close()
        self.assertEqual(0, old_a)
        self.assertEqual(0, old_r)
        self.assertEqual(1, new_a)

    def test_password_strength_policy(self):
        self.assertIsNone(sec.validate_new_password("abcdefgh1"))
        for bad in ("short1", "allletters", "12345678", "", None, "a" * 300,
                    "GoodPass1\n", "GoodPass1\r", "GoodPass\x001", "GoodPass1\x7f"):
            self.assertEqual("weak_password", sec.validate_new_password(bad), repr(bad))


class TotpTest(AccountSecurityBase):
    def test_totp_enable_login_replay_disable(self):
        secret, codes = self.enable_totp()
        self.assertEqual(10, len(codes))
        # Secret is not stored in plaintext in SQLite.
        with open(sec.DB_PATH, "rb") as f:
            self.assertNotIn(secret.encode(), f.read())
        status = sec.get_status("alice")
        self.assertTrue(status["totpEnabled"])
        self.assertEqual(10, status["backupCodesLeft"])

        # Login check reports totpRequired only for the right password.
        _, err = sec.check_login_password("alice", "wrong", "1.2.3.4")
        self.assertEqual("invalid_credentials", err)
        res, err = sec.check_login_password("alice", "OldPass123", "1.2.3.4")
        self.assertIsNone(err)
        self.assertTrue(res["totpRequired"])
        res, err = sec.check_login_password("bob", "Bobby12345", "1.2.3.4")
        self.assertIsNone(err)
        self.assertFalse(res["totpRequired"])

        # Enabling consumed the current 30s step, so log in with the next one.
        counter = int(time.time()) // 30 + 1
        code = sec.totp_code(secret, counter)
        now_next = counter * 30 + 5
        with patch.object(sec.time, "time", return_value=now_next):
            _, err = sec.verify_login_totp("alice", "OldPass123", "000000", "1.2.3.4")
            self.assertEqual("invalid_code", err)
            res, err = sec.verify_login_totp("alice", "OldPass123", code, "1.2.3.4")
            self.assertIsNone(err)
            self.assertTrue(res["ok"])
            # Same code cannot be replayed.
            _, err = sec.verify_login_totp("alice", "OldPass123", code, "1.2.3.4")
            self.assertEqual("invalid_code", err)

        # Backup code works once and decrements remaining count.
        bc = codes[0]
        _, err = sec.verify_login_totp("alice", "OldPass123", bc, "1.2.3.4")
        self.assertIsNone(err)
        _, err = sec.verify_login_totp("alice", "OldPass123", bc, "1.2.3.4")
        self.assertEqual("invalid_code", err)
        self.assertEqual(9, sec.get_status("alice")["backupCodesLeft"])

        # Disable requires valid password or code.
        _, err = sec.totp_disable("alice", "wrong", "", "1.2.3.4")
        self.assertEqual("invalid_confirmation", err)
        _, err = sec.totp_disable("alice", "OldPass123", "", "1.2.3.4")
        self.assertIsNone(err)
        self.assertFalse(sec.get_status("alice")["totpEnabled"])
        res, err = sec.check_login_password("alice", "OldPass123", "1.2.3.4")
        self.assertIsNone(err)
        self.assertFalse(res["totpRequired"])

    def test_regenerate_backup_codes(self):
        # Not enabled yet.
        _, err = sec.regenerate_backup_codes("alice", "OldPass123", "1.2.3.4")
        self.assertEqual("not_enabled", err)
        _secret, old_codes = self.enable_totp()
        # Wrong password rejected.
        _, err = sec.regenerate_backup_codes("alice", "wrong", "1.2.3.4")
        self.assertEqual("invalid_confirmation", err)
        res, err = sec.regenerate_backup_codes("alice", "OldPass123", "1.2.3.4")
        self.assertIsNone(err)
        self.assertTrue(res["ok"])
        new_codes = res["backupCodes"]
        self.assertEqual(10, len(new_codes))
        self.assertFalse(set(old_codes) & set(new_codes))
        self.assertEqual(10, sec.get_status("alice")["backupCodesLeft"])
        # Old codes no longer work; new ones do.
        _, err = sec.verify_login_totp("alice", "OldPass123", old_codes[0], "1.2.3.4")
        self.assertEqual("invalid_code", err)
        _, err = sec.verify_login_totp("alice", "OldPass123", new_codes[0], "1.2.3.4")
        self.assertIsNone(err)
        with sec._LOCK:
            conn = sec._connect()
            events = [r["event"] for r in conn.execute(
                "SELECT event FROM audit_log WHERE username='alice'").fetchall()]
            conn.close()
        self.assertIn("backup_codes_regenerated", events)

    def test_totp_crypto_unavailable(self):
        with patch.object(sec, "_fernet", side_effect=sec.TotpUnavailable("totp_unavailable")):
            _, err = sec.totp_setup("alice", "1.2.3.4")
        self.assertEqual("totp_unavailable", err)

    def test_login_second_factor_rate_limit(self):
        _secret, _codes = self.enable_totp()
        for _ in range(8):
            _, err = sec.verify_login_totp("alice", "OldPass123", "000000", "1.2.3.4")
            self.assertEqual("invalid_code", err)
        _, err = sec.verify_login_totp("alice", "OldPass123", "000000", "1.2.3.4")
        self.assertEqual("rate_limited", err)

    def test_totp_window_and_other_user_unaffected(self):
        secret, _codes = self.enable_totp()
        counter = int(time.time()) // 30
        # Previous 30s window is accepted (drift tolerance), far counters not.
        self.assertNotEqual(-1, sec.verify_totp(secret, sec.totp_code(secret, counter - 1), last_counter=-1))
        self.assertEqual(-1, sec.verify_totp(secret, sec.totp_code(secret, counter - 5), last_counter=-1))
        # Bob has no 2FA and can log in with password only.
        res, err = sec.check_login_password("bob", "Bobby12345", "1.2.3.4")
        self.assertIsNone(err)
        self.assertFalse(res["totpRequired"])
        _, err = sec.verify_login_totp("bob", "Bobby12345", "", "1.2.3.4")
        self.assertIsNone(err)

    def test_totp_setup_requires_enable_and_cannot_repeat(self):
        setup, err = sec.totp_setup("alice", "1.2.3.4")
        self.assertIsNone(err)
        self.assertTrue(setup["otpauthUrl"].startswith("otpauth://totp/"))
        self.assertFalse(sec.get_status("alice")["totpEnabled"])
        _, err = sec.totp_enable("alice", "000000", "1.2.3.4")
        self.assertEqual("invalid_code", err)
        code = sec.totp_code(setup["secret"], int(time.time()) // 30)
        _, err = sec.totp_enable("alice", code, "1.2.3.4")
        self.assertIsNone(err)
        _, err = sec.totp_setup("alice", "1.2.3.4")
        self.assertEqual("already_enabled", err)


class AccountSecurityRouteTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        os.environ.setdefault("TICKETS_DB", os.path.join(self.temp.name, "tickets.db"))
        self.db_patch = patch.object(sec, "DB_PATH", os.path.join(self.temp.name, "sec.db"))
        self.key_patch = patch.object(sec, "KEY_FILE", os.path.join(self.temp.name, "security.key"))
        self.db_patch.start()
        self.key_patch.start()
        sec._READY_DB.discard(sec.DB_PATH)
        import api
        self.api = api

    def tearDown(self):
        self.db_patch.stop()
        self.key_patch.stop()
        self.temp.cleanup()

    def _handler(self, path, body=None, me="alice@localhost"):
        h = self.api.Handler.__new__(self.api.Handler)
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
        h._check_auth = lambda method, p, body=None: True
        h._me_user_bare = lambda: me
        return h

    def test_public_allowlist(self):
        h = self.api.Handler.__new__(self.api.Handler)
        h.headers = email.message.Message()
        h.client_address = ("127.0.0.1", 5555)
        h.send_json = lambda obj, code=200: None
        with patch.object(self.api.Handler, "_auth_session", return_value=("", None)):
            for path in ("/api/auth/login/check", "/api/auth/login/verify",
                         "/api/auth/password/forgot", "/api/auth/password/reset"):
                self.assertTrue(self.api.Handler._check_auth(h, "POST", path))
            self.assertTrue(self.api.Handler._check_auth(h, "GET", "/api/me/security"))
            self.assertTrue(self.api.Handler._check_auth(h, "POST", "/api/me/security/totp/setup"))
            self.assertFalse(self.api.Handler._check_auth(h, "GET", "/api/me/security/other"))

    def test_security_status_requires_auth(self):
        h = self._handler("/api/me/security", me="")
        self.api.Handler.do_GET(h)
        self.assertEqual(401, h._responses[-1][1])
        h = self._handler("/api/me/security", me="alice@localhost")
        self.api.Handler.do_GET(h)
        self.assertEqual(200, h._responses[-1][1])
        self.assertFalse(h._responses[-1][0]["totpEnabled"])

    def test_password_reset_routes_generic(self):
        h = self._handler("/api/auth/password/forgot", {"identifier": "nobody"})
        self.api.Handler.do_POST(h)
        self.assertEqual(({"ok": True}, 200), h._responses[-1])
        h = self._handler("/api/auth/password/reset",
                          {"identifier": "nobody", "code": "123456", "newPassword": "Strong123"})
        with patch.object(sec, "reset_password", return_value=(None, "invalid_code")):
            self.api.Handler.do_POST(h)
        self.assertEqual(400, h._responses[-1][1])
        self.assertEqual("invalid_code", h._responses[-1][0]["error"])

    def test_backup_codes_regenerate_route(self):
        cases = [
            ("invalid_confirmation", 403),
            ("not_enabled", 409),
            ("rate_limited", 429),
        ]
        for err_key, status in cases:
            with patch.object(sec, "regenerate_backup_codes", return_value=(None, err_key)):
                h = self._handler("/api/me/security/backup-codes/regenerate", {"password": "x"})
                self.api.Handler.do_POST(h)
            self.assertEqual(status, h._responses[-1][1])
            self.assertEqual(err_key, h._responses[-1][0]["error"])
        with patch.object(sec, "regenerate_backup_codes",
                          return_value=({"ok": True, "backupCodes": ["AAAA-BBBB"]}, None)):
            h = self._handler("/api/me/security/backup-codes/regenerate", {"password": "x"})
            self.api.Handler.do_POST(h)
        self.assertEqual(200, h._responses[-1][1])
        self.assertEqual(["AAAA-BBBB"], h._responses[-1][0]["backupCodes"])

    def test_totp_unavailable_maps_to_503(self):
        for path in ("/api/me/security/totp/setup", "/api/me/security/backup-codes/regenerate"):
            with patch.object(sec, "totp_setup", return_value=(None, "totp_unavailable")), \
                 patch.object(sec, "regenerate_backup_codes", return_value=(None, "totp_unavailable")):
                h = self._handler(path, {"password": "x"})
                self.api.Handler.do_POST(h)
            self.assertEqual(503, h._responses[-1][1])
            self.assertEqual("totp_unavailable", h._responses[-1][0]["error"])

    def test_password_change_route_logout_other_kicks(self):
        calls = []
        with patch.object(sec, "kick_user_sessions", side_effect=lambda u: calls.append(u) or True), \
             patch.object(sec, "change_password", return_value=({"ok": True}, None)) as mocked:
            h = self._handler("/api/me/security/password/change",
                              {"currentPassword": "a", "newPassword": "b", "logoutOther": True})
            self.api.Handler.do_POST(h)
        self.assertEqual(200, h._responses[-1][1])
        self.assertTrue(mocked.call_args.kwargs.get("logout_other"))

    def test_login_check_route(self):
        with patch.object(sec, "check_login_password", return_value=({"ok": True, "totpRequired": True}, None)):
            h = self._handler("/api/auth/login/check", {"username": "alice", "password": "x"})
            self.api.Handler.do_POST(h)
        self.assertEqual(200, h._responses[-1][1])
        self.assertTrue(h._responses[-1][0]["totpRequired"])


if __name__ == "__main__":
    unittest.main()
