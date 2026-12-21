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
import threading
import time
import urllib.parse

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
    review_list = [{"user": u, "text": t} for u, t in reviews.items()]
    return {
        "app": app_id,
        "rating": {
            "avg": round(bayes, 2),
            "raw_avg": round(total / n, 2) if n else None,
            "count": n,
            "sum": int(total),
        },
        "reviews": review_list,
    }


def verify_init_data(init_data, secret=None):
    """Verify a Telegram-style initData string. Returns (ok, parsed_dict).

    Security: hash is mandatory; missing/invalid signature fails closed.
    """
    secret = MINIAPP_SECRET if secret is None else str(secret).strip()
    if not secret or secret == "HydraMiniAppSecret":
        return False, {}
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
    # data_check_string: sorted keys, "key=value", joined by "\n"
    dcs = "\n".join("%s=%s" % (k, data[k]) for k in sorted(data.keys()))
    calc = hmac.new(secret.encode("utf-8"), dcs.encode("utf-8"), hashlib.sha256).hexdigest()
    if not hmac.compare_digest(calc, provided_hash):
        return False, data
    # Optional: check auth_date freshness (1 day).
    try:
        auth_date = int(data.get("auth_date", "0"))
        if auth_date and abs(time.time() - auth_date) > 86400:
            return False, data
    except Exception:
        pass
    user = _valid_user(data.get("user") or data.get("username") or data.get("user_id") or "")
    if user:
        data["user"] = user
    return True, data
