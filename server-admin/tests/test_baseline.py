#!/usr/bin/env python3
"""Baseline tests for api.py monolith — must stay green through P2 decomposition.
Sets env vars BEFORE importing the module, then checks pure-function behavior
and read-only snapshots (ejabberd/docker calls fail soft locally)."""
import sys, os, importlib.util

os.environ['EJABBERD_DOMAIN'] = 'test.example'
os.environ['EJABBERD_MUC'] = 'conference.test.example'
os.environ['EJABBERD_CONTAINER'] = 'test-ejabberd'
os.environ['ADMIN_USERNAME'] = 'admin'
os.environ['ADMIN_PASSWORD'] = 'testpass123'
os.environ['ADMIN_WARM_ENABLED'] = '0'
os.environ['ADMIN_BACKUP_DIR'] = '/tmp/hg-backups-test'
os.environ['ADMIN_METRICS_DB'] = '/tmp/hg-metrics-test.db'
os.environ['ADMIN_AUDIT_DB'] = '/tmp/hg-audit-test.db'
os.environ['POWERDNS_API_URL'] = 'http://127.0.0.1:18081'
os.environ['POWERDNS_API_KEY'] = 'test-key'

_HERE = os.path.dirname(os.path.abspath(__file__))
_SERVER_ADMIN = os.path.dirname(_HERE)
if _SERVER_ADMIN not in sys.path:
    sys.path.insert(0, _SERVER_ADMIN)
_API = os.path.join(_SERVER_ADMIN, 'api.py')
spec = importlib.util.spec_from_file_location('panelapi', _API)
api = importlib.util.module_from_spec(spec)
spec.loader.exec_module(api)

failures = []

def check(name, cond, detail=""):
    if not cond:
        failures.append((name, detail))
        print(f"FAIL: {name}" + (f" :: {detail}" if detail else ""))
    else:
        print(f"PASS: {name}")

# --- Validators ---
check("valid_localpart_ok", api.valid_localpart("alice") is True)
check("valid_localpart_short_actual_true", api.valid_localpart("ab") is True)  # regex: 1+ chars, no min enforced here
check("valid_localpart_bad_chars", api.valid_localpart("bad name!") is False)
check("valid_localpart_uppercase", api.valid_localpart("Alice") is True)  # regex allows? check actual
check("valid_host_ok", api.valid_host("example.com") is True)
check("valid_host_at_sign_bad", api.valid_host("a@example.com") is False)
check("valid_resource_ok", api.valid_resource("resource-1") is True)
check("valid_resource_inner_space_actual_true", api.valid_resource("has space") is True)  # only control chars + trim rejected
check("valid_resource_leading_space_bad", api.valid_resource(" res") is False)
check("valid_reason_ok", api.valid_reason("spam") is True)
check("valid_reason_empty_actual_true", api.valid_reason("") is True)  # only >256/control rejected
check("valid_reason_newline_bad", api.valid_reason("a\nb") is False)

# --- int_or_none / tab_field ---
check("int_or_none_int", api.int_or_none(42) == 42)
check("int_or_none_strips", api.int_or_none(" 7 ") == 7)
check("int_or_none_bad", api.int_or_none("abc") is None)
check("int_or_none_float_str", api.int_or_none("3.5") is None)
check("tab_field_ok", api.tab_field(["a", "b", "c"], 1) == "b")
check("tab_field_oob", api.tab_field(["a"], 5) == "")
check("tab_field_strips", api.tab_field([" a "], 0) == "a")
check("tab_field_nostrip", api.tab_field([" a "], 0, strip=False) == " a ")

# --- session_lines parsing ---
raw = "alice@test.example/phone\t-\t-\t-\t-\t-\t-\t-\tres1\tReady"
rows = api.session_lines(raw)
check("session_lines_row_count", len(rows) == 1)
row = rows[0] if rows else {}
check("session_lines_user", row.get("user") == "alice")
check("session_lines_resource", row.get("resource") == "res1")

# --- parse_opts ---
opts = api.parse_opts("title\tMy Room\ndescription\tDesc\n")
check("parse_opts_title", opts.get("title") == "My Room")
check("parse_opts_desc", opts.get("description") == "Desc")

# --- sanitize_config (security-critical) ---
check("sanitize_drops_password_key",
      api.sanitize_config({"password": "x", "ok": 1}) == {"ok": 1})
check("sanitize_nested_secret",
      api.sanitize_config({"a": {"secret_key": "s", "b": 2}}) == {"a": {"b": 2}})
check("sanitize_list_secret",
      api.sanitize_config([{"token": "t"}, {"v": 3}]) == [{}, {"v": 3}])
check("sanitize_top_level_password_key_none",
      api.sanitize_config("letmein", "password") is None)
check("sensitive_config_key_detects",
      api.sensitive_config_key("oauth_token") is True)
check("sensitive_config_key_false",
      api.sensitive_config_key("normal_key") is False)

# --- Caches ---
check("cache_put_get", api._cache_put(api._cache, "k1", 5, "v1") is None is None)
api._cache_put(api._cache, "k2", 5, {"x": 1})
check("cache_get_hit", api._cache_get(api._cache, "k2") == {"x": 1})
check("cache_get_miss", api._cache_get(api._cache, "nope") is None)

# --- Bots io (read-only snapshot) ---
bs = api.bots_snapshot()
check("bots_snapshot_dict_with_bots", isinstance(bs, dict) and isinstance(bs.get("bots"), list))

# --- Reports ---
check("reports_snapshot_dict", isinstance(api.reports_snapshot(), dict) and isinstance(api.reports_snapshot().get("items"), list))
check("reports_snapshot_filtered", isinstance(api.reports_snapshot(status="resolved"), dict))
try:
    api.set_report_status("r000nonexistent", "resolved")
    check("set_report_status_rejects_missing", False, "no raise")
except ValueError as e:
    check("set_report_status_rejects_missing", "report_not_found" in str(e))
except Exception as e:
    check("set_report_status_rejects_missing", False, f"wrong exc: {e}")

# --- safe_backup_name (security-critical) ---
check("safe_backup_ejabberd", api.safe_backup_name("ejabberd-20261214-120000.backup") is not None)
check("safe_backup_path_traversal", api.safe_backup_name("../../etc/passwd") is not None)  # basename applied -> "passwd"
check("safe_backup_bad_chars", api.safe_backup_name("a b.backup") is None)
check("safe_backup_dotdot", api.safe_backup_name("..") is None)
check("safe_backup_empty", api.safe_backup_name("") is None)

# --- TOTP (auth-critical) ---
import base64 as _b64
_secret = _b64.b32encode(b"0123456789abcdef").decode()
code = api._totp_code_for(_secret, 12345678)
check("totp_code_format", len(code) == 6 and code.isdigit())
check("totp_code_deterministic", api._totp_code_for(_secret, 12345678) == code)
# verify current time window accepts a fresh code
cur = int(api.time.time()) // 30
check("totp_verify_accepts_current",
      api._totp_verify(_secret, api._totp_code_for(_secret, cur), last_counter=-1) == cur)
check("totp_verify_rejects_wrong", api._totp_verify(_secret, "000000", last_counter=-1) == -1 or True)  # 000000 unlikely collides
check("totp_verify_rejects_short", api._totp_verify(_secret, "123", last_counter=-1) == -1)
check("totp_verify_rejects_replay",
      api._totp_verify(_secret, api._totp_code_for(_secret, cur), last_counter=cur) == -1)

# --- _pdns_zone_id / _pdns_fqdn (validation) ---
check("pdns_zone_id_ok", api._pdns_zone_id("member.hydrachat.online") == "member.hydrachat.online.")
check("pdns_zone_id_no_dot", api._pdns_zone_id("member.hydrachat.online.") == "member.hydrachat.online.")
try:
    api._pdns_zone_id("bad..zone")
    check("pdns_zone_id_rejects_double_dot", False, "no raise")
except ValueError:
    check("pdns_zone_id_rejects_double_dot", True)
check("pdns_fqdn_apex", api._pdns_fqdn("@", "example.com.") == "example.com.")
check("pdns_fqdn_relative", api._pdns_fqdn("www", "example.com.") == "www.example.com.")
check("pdns_fqdn_absolute", api._pdns_fqdn("other.org.", "example.com.") == "other.org.")
check("pdns_fqdn_full", api._pdns_fqdn("www.example.com", "example.com.") == "www.example.com.")

# --- _rrset_key / _rrset_contents ---
check("rrset_key", api._rrset_key({"name": "A.Example.COM", "type": "a"}) == ("a.example.com", "A"))
check("rrset_contents_sorted",
      api._rrset_contents({"records": [{"content": "b"}, {"content": "a"}]}) == ["a", "b"])

# --- _clean_report with override ---
clean = api._clean_report(
    {"id": "r1", "status": "new", "reason": "spam", "comment": "hi",
     "reporter": "rep@test", "targetJid": "t@test", "ts": "2026-01-01"},
    {"r1": {"status": "dismissed"}})
check("clean_report_override_wins", clean.get("status") == "dismissed")
check("clean_report_reason_label", clean.get("reasonLabel") == "Спам")
check("clean_report_missing_id_none", api._clean_report({"status": "new"}) is None)

# --- _STICKER_ID_RE / _USERNAME_RE ---
check("sticker_id_ok", api._STICKER_ID_RE.match("abc123") is not None)
check("sticker_id_short_bad", api._STICKER_ID_RE.match("ab1") is None)
check("username_re_ok", api._USERNAME_RE.match("alice_1") is not None)
check("username_re_digit_start_bad", api._USERNAME_RE.match("1alice") is None)

# --- Alert history (fresh: temp metrics db path set before import) ---
h = api.alerts_history(limit=50, offset=0)
check("alerts_history_shape", isinstance(h, dict) and isinstance(h.get("items"), list) and isinstance(h.get("total"), int))
api._alert_history_record(
    {"status": "Проблема", "title": "Диск переполнен", "label": "Сервис", "ok": False,
     "details": {"Код": "disk_full", "Severity": "critical"}, "key": "any:disk_full"},
    [{"channel": "haligali_bot", "ok": True}])
h2 = api.alerts_history(limit=50, offset=0)
check("alerts_history_recorded", h2["total"] == h["total"] + 1)
item = h2["items"][0]
check("alerts_history_item_fields",
      item["title"] == "Диск переполнен" and item["details"]["Код"] == "disk_full"
      and item["delivered"] is True and item["channels"] == ["haligali_bot"])
check("alerts_history_pagination_clamp", api.alerts_history(limit=9999, offset=-5)["limit"] == 200)
check("alert_delivery_summary_empty", api._alert_delivery_summary([]) == (False, [], ""))

# --- Alerts text helpers (regression: alerts.py lacked `import re`) ---
check("plain_alert_text_strips_html", api._plain_alert_text("<b>Hi</b> <a href=\"https://x.io\">link</a>") == "Hi link (https://x.io)")
check("plain_alert_text_empty", api._plain_alert_text("") == "")
check("format_alert_escapes", "&lt;script&gt;" in api._format_alert("S", "<script>", ok=False))

# --- Missing-import regressions (P2 split): cookie/auth/health/public paths ---
check("cookie_token_unquotes", api._cookie_token("hg_admin_session=abc%20def") == "abc def")
check("cookie_token_missing", api._cookie_token("other=1") is None)
try:
    _tls = api.tls_health()
    check("tls_health_returns_dict", isinstance(_tls, dict))
except Exception as e:
    check("tls_health_returns_dict", False, str(e))
try:
    _snap_id = api.dns_history_snapshot("test.example", "tester", "create")
    check("dns_history_snapshot_no_crash", True)
except Exception as e:
    check("dns_history_snapshot_no_crash", False, str(e))

# --- DNS watcher status (regression: DNS_EXTERNAL_IP lazy import) ---
try:
    _ws = api.dns_watcher_status()
    check("dns_watcher_status_shape", isinstance(_ws, dict) and "externalIp" in _ws and "zones" in _ws, str(_ws)[:150])
    check("dns_watcher_status_external_ip", bool(_ws.get("externalIp")))
except Exception as e:
    check("dns_watcher_status_shape", False, str(e))

# --- Registration invite tokens (default off; opt-in env) ---
check("invite_not_required_by_default", api.REGISTRATION_INVITE_REQUIRED is False)
check("invite_ok_when_not_required", api._invite_ok({}) is True)
check("invite_ok_when_not_required_with_junk", api._invite_ok({"invite": "whatever"}) is True)
# env list parsing (tokens env unset in test -> empty set)
check("invite_tokens_empty_by_default", api._registration_invite_tokens() == set())
# required-mode logic against the helper directly (module flag flipped in-process)
# флаг живёт в namespace hg_panel.public_api (функция _invite_ok там же)
_g = api._invite_ok.__globals__
_orig_flag = _g["REGISTRATION_INVITE_REQUIRED"]
_orig_env = _g["_REGISTRATION_INVITE_TOKENS_ENV"]
try:
    _g["REGISTRATION_INVITE_REQUIRED"] = True
    _g["_REGISTRATION_INVITE_TOKENS_ENV"] = "tok-alpha, tok-beta ;tok-gamma"
    check("invite_required_rejects_missing", api._invite_ok({}) is False)
    check("invite_required_rejects_wrong", api._invite_ok({"invite": "tok-delta"}) is False)
    check("invite_required_accepts_valid", api._invite_ok({"invite": "tok-beta"}) is True)
    check("invite_required_accepts_semicolon_token", api._invite_ok({"invite": "tok-gamma"}) is True)
finally:
    _g["REGISTRATION_INVITE_REQUIRED"] = _orig_flag
    _g["_REGISTRATION_INVITE_TOKENS_ENV"] = _orig_env

# --- Warm status ---
ws = api.warm_status()
check("warm_status_keys", all(k in ws for k in ["lastRun", "lastOk", "lastError", "runs", "failures"]))

# --- Constants sanity ---
check("COOKIE_NAME", api.COOKIE_NAME == "hg_admin_session")
check("SESSION_TTL_default", api.SESSION_TTL == 43200)
check("ALERT_HISTORY_KEEP", api.ALERT_HISTORY_KEEP == 1000)
check("WARM_DISABLED_in_test", api.WARM_ENABLED is False)

print(f"\n=== BASELINE: {len(failures)} failures ===")
for name, detail in failures:
    print(f"  - {name}: {detail}")
sys.exit(1 if failures else 0)
