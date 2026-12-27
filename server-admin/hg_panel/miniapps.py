"""Server-side storage for mini-app ratings/reviews and initData verification.

Mini apps are web (WebView) applications; they authenticate to the server
using a signed ``initData`` string (Telegram-style). This module provides:

* per-app aggregated ratings (one score 1..5 per user) and review comments;
* an ``initData`` signature verifier.

Storage is a single JSON file (like bot_favorites.json) guarded by a lock.
"""
import hashlib
import hmac
import json
import os
import re
import secrets
import sys
import threading
import time
import urllib.parse
import uuid

for _p in ("/opt/botapi",
           os.path.abspath(os.path.join(os.path.dirname(__file__), "..", "..", "server", "botapi"))):
    if os.path.isdir(_p) and _p not in sys.path:
        sys.path.insert(0, _p)
try:
    import botsecrets
except Exception:  # pragma: no cover
    botsecrets = None

MINIAPP_RATINGS_FILE = os.environ.get(
    "MINIAPP_RATINGS_FILE", "/var/lib/hg-server-admin/miniapp_ratings.json")
# Secret must be configured explicitly. Empty/default secret fails closed.
MINIAPP_SECRET = os.environ.get("MINIAPP_SECRET", "").strip()
_MINIAPP_LOCK = threading.Lock()
_APP_ID_RE = re.compile(r"^[a-z0-9_]{1,64}$")
_USER_ID_RE = re.compile(r"^[a-z0-9._-]{1,64}(@[a-z0-9.-]{1,128})?$")


def _load():
    try:
        with open(MINIAPP_RATINGS_FILE, "r", encoding="utf-8") as f:
            data = json.load(f)
        return data if isinstance(data, dict) else {}
    except Exception:
        return {}


def _save(data):
    os.makedirs(os.path.dirname(MINIAPP_RATINGS_FILE) or ".", exist_ok=True)
    tmp = MINIAPP_RATINGS_FILE + ".tmp-%d" % os.getpid()
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(data, f, ensure_ascii=False, sort_keys=True)
        f.flush()
        os.fsync(f.fileno())
    os.replace(tmp, MINIAPP_RATINGS_FILE)


def _bucket(data, app_id):
    b = data.get(app_id)
    if not isinstance(b, dict):
        b = {"scores": {}, "reviews": {}}
        data[app_id] = b
    if not isinstance(b.get("scores"), dict):
        b["scores"] = {}
    if not isinstance(b.get("reviews"), dict):
        b["reviews"] = {}
    return b


def _valid_app(app_id):
    return bool(_APP_ID_RE.match(str(app_id or "").strip().lower()))


def _valid_user(user_id):
    user_id = str(user_id or "").strip().lower()
    if not user_id or not _USER_ID_RE.match(user_id):
        return ""
    return user_id


def miniapp_rating_set(app_id, user_id, score):
    app_id = str(app_id or "").strip().lower()
    user_id = _valid_user(user_id)
    if not _valid_app(app_id):
        return None, "bad_app"
    if not user_id:
        return None, "bad_user"
    try:
        score = int(score)
    except (TypeError, ValueError):
        return None, "bad_score"
    if score < 1 or score > 5:
        return None, "bad_score"
    with _MINIAPP_LOCK:
        data = _load()
        b = _bucket(data, app_id)
        b["scores"][user_id] = score
        _save(data)
    return score, None


def miniapp_review_add(app_id, user_id, text):
    app_id = str(app_id or "").strip().lower()
    user_id = _valid_user(user_id)
    if not _valid_app(app_id):
        return None, "bad_app"
    if not user_id:
        return None, "bad_user"
    text = str(text or "").strip()
    if not text:
        return None, "empty"
    if len(text) > 500:
        text = text[:500]
    with _MINIAPP_LOCK:
        data = _load()
        b = _bucket(data, app_id)
        b["reviews"][user_id] = text
        _save(data)
    return text, None


def miniapp_ratings_get(app_id):
    app_id = str(app_id or "").strip().lower()
    if not _valid_app(app_id):
        return None
    with _MINIAPP_LOCK:
        data = _load()
    b = data.get(app_id) or {}
    scores = b.get("scores") if isinstance(b.get("scores"), dict) else {}
    reviews = b.get("reviews") if isinstance(b.get("reviews"), dict) else {}
    vals = [int(v) for v in scores.values() if isinstance(v, (int, float)) and 1 <= v <= 5]
    n = len(vals)
    total = sum(vals)
    # Bayesian average (prior 3.5, weight 10) to match bot catalog.
    bayes = (10 * 3.5 + total) / (10 + n) if n else 3.5
    # Public response: do not expose reviewer user IDs/raw internals.
    public_reviews = []
    for text in reviews.values():
        if isinstance(text, str) and text.strip():
            public_reviews.append({"text": text.strip()[:500]})
    avg = round(bayes, 2)
    return {
        "app": app_id,
        "avg": avg,
        "count": n,
        "rating": {
            "avg": avg,
            "count": n,
        },
        "reviews": public_reviews[:50],
    }


def derive_initdata_secret(bot_token):
    """Ключ подписи initData для конкретного бота (Telegram-схема).

    secret_key = HMAC_SHA256(key="WebAppData", msg=bot_token).
    Утечка/компрометация одного бота не позволяет подписывать данные
    для других ботов.
    """
    return hmac.new(b"WebAppData", str(bot_token or "").encode("utf-8"),
                    hashlib.sha256).digest()


def _initdata_dcs(data):
    return "\n".join("%s=%s" % (k, data[k]) for k in sorted(data.keys()))


def sign_init_data_v2(bot_token, user, bot, app_id="", auth_date=None,
                      query_id=None):
    """Подписать initData per-bot ключом. -> (initData, data_dict)."""
    if auth_date is None:
        auth_date = int(time.time())
    query_id = str(query_id or uuid.uuid4().hex)
    data = {
        "user": str(user),
        "bot": str(bot),
        "auth_date": str(int(auth_date)),
        "query_id": query_id,
        "signature_version": "2",
    }
    if app_id:
        data["app_id"] = str(app_id)
    dcs = _initdata_dcs(data)
    calc = hmac.new(derive_initdata_secret(bot_token),
                    dcs.encode("utf-8"), hashlib.sha256).hexdigest()
    pairs = [(k, data[k]) for k in sorted(data.keys())] + [("hash", calc)]
    return urllib.parse.urlencode(pairs), data


def verify_init_data(init_data, secret=None, expected_app_id=None,
                     expected_bot=None, max_age=86400):
    """Verify a Telegram-style initData string. Returns (ok, parsed_dict).

    Security: hash is mandatory; missing/invalid signature fails closed.
    Поддерживает два формата (dual-mode переходного периода):
      * v2 — подпись per-bot ключом, обязательны поля ``bot`` и
        ``signature_version=2``; ключ берётся из секретов бота;
      * legacy — общий MINIAPP_SECRET (будет отключён после перехода).
    expected_app_id/expected_bot привязывают подпись к аудитории.
    """
    if not isinstance(init_data, str) or not init_data.strip():
        return False, {}
    try:
        params = urllib.parse.parse_qsl(init_data, keep_blank_values=True)
    except Exception:
        return False, {}
    data = {}
    provided_hash = ""
    for k, v in params:
        if k == "hash":
            provided_hash = str(v or "").strip()
        else:
            data[k] = v
    if not provided_hash:
        return False, data
    dcs = _initdata_dcs(data)
    is_v2 = str(data.get("signature_version") or "") == "2" or "bot" in data
    if is_v2:
        bot = str(data.get("bot") or "").strip().lower()
        if not bot or botsecrets is None:
            return False, data
        try:
            bot_token = botsecrets.get_api_token(bot)
        except Exception:
            bot_token = ""
        if not bot_token:
            return False, data
        calc = hmac.new(derive_initdata_secret(bot_token),
                        dcs.encode("utf-8"), hashlib.sha256).hexdigest()
        max_age = min(int(max_age), 300)
    else:
        sec = MINIAPP_SECRET if secret is None else str(secret).strip()
        if not sec or sec == "HydraMiniAppSecret":
            return False, data
        calc = hmac.new(sec.encode("utf-8"), dcs.encode("utf-8"),
                        hashlib.sha256).hexdigest()
        max_age = min(int(max_age), 300)
    if not hmac.compare_digest(calc, provided_hash):
        return False, data
    # Audience binding: если приложение/бот ожидаются — они должны совпасть.
    if expected_app_id and str(data.get("app_id") or "") != str(expected_app_id):
        return False, data
    if expected_bot and str(data.get("bot") or "").strip().lower() != str(expected_bot).strip().lower():
        return False, data
    try:
        auth_date = int(data.get("auth_date", "0"))
    except Exception:
        return False, data
    if auth_date <= 0 or abs(time.time() - auth_date) > max_age:
        return False, data
    user = _valid_user(data.get("user") or data.get("username") or data.get("user_id") or "")
    if not user:
        return False, data
    if is_v2:
        # Per-bot initData is valid only for a bot owned by that user.
        try:
            with open(os.environ.get("BOTS_FILE", "/opt/botfather/bots.json"), encoding="utf-8") as f:
                bots = json.load(f)
            owner = str(((bots or {}).get(bot) or {}).get("owner") or "").strip().lower()
        except Exception:
            owner = ""
        if not owner or owner != user:
            return False, data
    data["user"] = user
    return True, data
