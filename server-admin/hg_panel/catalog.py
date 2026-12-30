"""Server-side catalog of bots and mini-applications (P0 MVP).

File-based JSON storage guarded by a threading lock, styled after
``hg_panel/miniapps.py``. All data files live in ``CATALOG_DATA_DIR``
(default ``/var/lib/hg-server-admin``) and are rewritten atomically
(tmp file + ``os.replace`` + fsync).

Models: catalog_item, catalog_item_stats, rating, comment, user_item,
category, report. No secrets are read or stored here; behaviour is
configured through environment variables only.

Runtime counters (active unique user_items, per-user ratings, published
comments) are layered on top of the seeded editorial baseline from the
landing catalog so installing or rating one item does not collapse the
pre-existing audience numbers.
"""
import json
import os
import re
import threading
import time

CATALOG_DATA_DIR = os.environ.get("CATALOG_DATA_DIR", "/var/lib/hg-server-admin")
LANDING_CATALOG_JSON = os.environ.get(
    "LANDING_CATALOG_JSON",
    "/opt/haligali-server-admin/landing/miniapps/catalog.json",
)
LANDING_WIDGETS_JSON = os.environ.get(
    "LANDING_WIDGETS_JSON",
    "/opt/haligali-server-admin/landing/widgets/catalog.json",
)

CATALOG_ITEMS_FILE = os.path.join(CATALOG_DATA_DIR, "catalog_items.json")
CATALOG_STATS_FILE = os.path.join(CATALOG_DATA_DIR, "catalog_stats.json")
CATALOG_RATINGS_FILE = os.path.join(CATALOG_DATA_DIR, "catalog_ratings.json")
CATALOG_COMMENTS_FILE = os.path.join(CATALOG_DATA_DIR, "catalog_comments.json")
CATALOG_USER_ITEMS_FILE = os.path.join(CATALOG_DATA_DIR, "catalog_user_items.json")
CATALOG_REPORTS_FILE = os.path.join(CATALOG_DATA_DIR, "catalog_reports.json")
CATALOG_CATEGORIES_FILE = os.path.join(CATALOG_DATA_DIR, "catalog_categories.json")
CATALOG_ROOM_APPS_FILE = os.path.join(CATALOG_DATA_DIR, "catalog_room_apps.json")

_CATALOG_LOCK = threading.Lock()

ITEM_ID_RE = re.compile(r"^[a-z0-9_]{1,64}$")
ROOM_JID_RE = re.compile(r"^[a-z0-9._-]{1,64}@[a-z0-9.-]{1,128}$")
USER_ID_RE = re.compile(r"^[a-z0-9._-]{1,64}(@[a-z0-9.-]{1,128})?$")
REASONS = ("spam", "illegal", "fraud", "other")

BAYESIAN_PRIOR = 3.5
BAYESIAN_WEIGHT = 10
REPORT_HIDE_THRESHOLD = max(1, int(os.environ.get("CATALOG_REPORT_HIDE_THRESHOLD", "3") or "3"))
COMMENT_MAX_LEN = 500
# Комментарии проходят пре-модерацию: новый отзыв создаётся в статусе "pending"
# и виден публично только после одобрения (status="published").
COMMENT_STATUSES = ("pending", "published", "rejected")

_DEFAULT_STATS = {
    "installs_count": 0,
    "users_count": 0,
    "rating_avg": BAYESIAN_PRIOR,
    "rating_count": 0,
    "comments_count": 0,
    "opens_count": 0,
}

# Virtual bot layer: public bots (public_api.public_bots()) are exposed through
# the same /api/v1/catalog endpoints as mini-apps but never persisted into
# catalog_items.json (their source is /opt/botfather/bots.json). Tests patch
# this function to keep landing-seed expectations deterministic.
BOT_AVATAR_EXTS = (".png", ".jpg", ".jpeg", ".webp")


def _public_bot_items():
    """Build catalog items for public bots (type="bot"), keyed by bot name."""
    try:
        from hg_panel import public_api
        data = public_api.public_bots()
    except Exception:
        return {}
    out = {}
    base = (os.environ.get("CATALOG_PUBLIC_BASE", "https://hydrachat.online") or "").rstrip("/")
    avatars_dir = getattr(public_api, "BOT_AVATARS_DIR", "") or ""
    for entry in (data.get("bots") or []):
        if not isinstance(entry, dict):
            continue
        name = str(entry.get("name") or "").strip().lower()
        if not catalog_valid_item_id(name):
            continue
        # Fail-closed: only explicitly public entries enter the catalog.
        if entry.get("public") is not True:
            continue
        photo = ""
        if base and avatars_dir:
            for ext in BOT_AVATAR_EXTS:
                if os.path.exists(os.path.join(avatars_dir, name + ext)):
                    photo = "%s/api/public/bots/%s/avatar" % (base, name)
                    break
        featured = bool(entry.get("featured"))
        out[name] = {
            "id": name,
            "type": "bot",
            "title": str(entry.get("displayName") or name),
            "subtitle": "",
            "description": str(entry.get("description") or ""),
            "icon": "",
            "photo": photo,
            "url": "",
            "jid": str(entry.get("jid") or (name + "@localhost")),
            "owner": str(entry.get("owner") or ""),
            "status": "published",
            "category": "",
            "tags": list(entry.get("tags") or []),
            "is_recommended": False,
            "is_featured": featured,
            "badges": ["featured"] if featured else [],
            "screenshots": [],
            "stats": {},
            "created_at": str(entry.get("created") or ""),
            "updated_at": _now(),
        }
    return out


def _bot_favorites_for(uid):
    """Server-side favourites (переиспользуется как viewer.installed для ботов)."""
    uid = catalog_valid_user(uid)
    if not uid:
        return set()
    try:
        from hg_panel import public_api
        return set(public_api.bot_favorites(uid) or [])
    except Exception:
        return set()


def _resolve_item_locked(items, item_id):
    """Stored mini-app first, then the virtual public-bot layer."""
    item = items.get(item_id)
    if item is not None:
        return item
    return _public_bot_items().get(item_id)


_ITEMS_CACHE = None  # catalog_items dict, seeded once from landing catalog.json
_REMOVED_IDS_CACHE: set[str] = set()


def _now():
    return time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())


def catalog_valid_user(user_id):
    """Normalise and validate a user id (JID or localpart). Returns '' when invalid."""
    user_id = str(user_id or "").strip().lower()
    if not user_id or not USER_ID_RE.match(user_id):
        return ""
    return user_id


def catalog_valid_item_id(item_id):
    return bool(ITEM_ID_RE.match(str(item_id or "").strip()))


def _valid_score(score):
    try:
        score = int(score)
    except (TypeError, ValueError):
        return None
    return score if 1 <= score <= 5 else None


def _load_json(path):
    try:
        with open(path, "r", encoding="utf-8") as f:
            data = json.load(f)
    except Exception:
        return None
    return data


def _save_json(path, data):
    os.makedirs(os.path.dirname(path) or ".", exist_ok=True)
    tmp = "%s.tmp-%d" % (path, os.getpid())
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(data, f, ensure_ascii=False, sort_keys=True)
        f.flush()
        os.fsync(f.fileno())
    os.replace(tmp, path)


def _badges_for(app):
    badges = []
    if bool(app.get("is_recommended") or app.get("recommended")):
        badges.append("recommended")
    if bool(app.get("is_featured") or app.get("featured")):
        badges.append("featured")
    return badges


def _seed_items_from_landing():
    """Build initial items from landing/miniapps/catalog.json (run once)."""
    global _ITEMS_CACHE, _REMOVED_IDS_CACHE
    if _ITEMS_CACHE is not None:
        return _ITEMS_CACHE
    _ITEMS_CACHE = {}
    _REMOVED_IDS_CACHE = set()
    try:
        with open(LANDING_CATALOG_JSON, "r", encoding="utf-8") as f:
            landing = json.load(f)
    except Exception:
        return _ITEMS_CACHE
    apps = landing.get("apps") if isinstance(landing, dict) else None
    if not isinstance(apps, list):
        return _ITEMS_CACHE
    raw_removed = landing.get("removed_ids") if isinstance(landing, dict) else None
    if isinstance(raw_removed, list):
        _REMOVED_IDS_CACHE = {
            str(item).strip().lower() for item in raw_removed if str(item).strip()
        }
    for idx, app in enumerate(apps):
        if not isinstance(app, dict):
            continue
        item_id = str(app.get("id") or "item-%d" % idx).strip().lower()
        if not catalog_valid_item_id(item_id):
            item_id = "item-%d" % idx
        _ITEMS_CACHE[item_id] = {
            "id": item_id,
            "type": "miniapp",
            "title": str(app.get("title") or item_id),
            "subtitle": str(app.get("subtitle") or ""),
            "description": str(app.get("description") or ""),
            "icon": str(app.get("icon") or ""),
            "photo": str(app.get("photo") or ""),
            "url": str(app.get("url") or ""),
            "owner": str(app.get("owner") or "hydra"),
            "status": "published",
            "category": str(app.get("category") or ""),
            "tags": [str(t).strip().lower() for t in (app.get("tags") or []) if str(t).strip()],
            "is_recommended": bool(app.get("is_recommended") or app.get("recommended")),
            "is_featured": bool(app.get("is_featured") or app.get("featured")),
            "badges": _badges_for(app),
            "permissions": [str(p).strip() for p in (app.get("permissions") or []) if str(p).strip()],
            "screenshots": [str(s) for s in (app.get("screenshots") or []) if str(s).strip()],
            "stats": app.get("stats") if isinstance(app.get("stats"), dict) else {},
            "created_at": _now(),
            "updated_at": _now(),
        }
    # Виджеты — отдельная сущность каталога. Они лежат в отдельном landing-
    # файле, но публикуются через тот же /api/v1/catalog (type="widget") и
    # dedicated /api/v1/widgets. На APK клиент ничего не хардкодит.
    try:
        with open(LANDING_WIDGETS_JSON, "r", encoding="utf-8") as f:
            wlanding = json.load(f)
    except Exception:
        wlanding = {}
    # Виджеты отключены в базовой версии продукта: landing-каталог виджетов
    # больше не попадает в общий каталог.
    wlist = None
    if False and isinstance(wlist, list):
        raw_w_removed = wlanding.get("removed_ids") if isinstance(wlanding, dict) else None
        if isinstance(raw_w_removed, list):
            _REMOVED_IDS_CACHE.update(
                str(item).strip().lower() for item in raw_w_removed if str(item).strip()
            )
        for add_idx, w in enumerate(wlist):
            if not isinstance(w, dict):
                continue
            wid = str(w.get("id") or "widget-%d" % add_idx).strip().lower()
            if not catalog_valid_item_id(wid):
                continue
            if not wid.endswith("_widget"):
                wid = (wid[:56] + "_widget")[:64]
            mid = str(w.get("miniapp_id") or w.get("miniappId") or "").strip().lower()
            if mid and not catalog_valid_item_id(mid):
                mid = ""
            open_url = str(w.get("open_url") or w.get("openUrl") or "").strip()
            _ITEMS_CACHE[wid] = {
                "id": wid,
                "type": "widget",
                "title": str(w.get("title") or wid),
                "subtitle": str(w.get("subtitle") or ""),
                "description": str(w.get("description") or ""),
                "icon": str(w.get("icon") or ""),
                "photo": str(w.get("photo") or ""),
                "url": str(w.get("url") or ""),
                "open_url": open_url,
                "miniapp_id": mid,
                "widget_kind": "miniapp" if mid else "standalone",
                "default_visible": bool(w.get("default_visible") or w.get("defaultVisible")),
                "owner": str(w.get("owner") or "hydra"),
                "status": "published",
                "category": str(w.get("category") or ""),
                "tags": [str(t).strip().lower() for t in (w.get("tags") or []) if str(t).strip()],
                "is_recommended": bool(w.get("is_recommended") or w.get("recommended")),
                "is_featured": bool(w.get("is_featured") or w.get("featured")),
                "badges": _badges_for(w),
                "permissions": [str(p).strip() for p in (w.get("permissions") or []) if str(p).strip()],
                "screenshots": [str(s) for s in (w.get("screenshots") or []) if str(s).strip()],
                "short_name": str(w.get("short_name") or "").strip().lower(),
                "stats": w.get("stats") if isinstance(w.get("stats"), dict) else {},
                "created_at": _now(),
                "updated_at": _now(),
            }
    return _ITEMS_CACHE


def _load_items_locked():
    """Items store merged with landing-catalog seed (new items from catalog.json
    appear on restart; already stored items keep their stored values but get the
    editorial fields refreshed from the landing catalog when those change)."""
    data = _load_json(CATALOG_ITEMS_FILE)
    items = data if isinstance(data, dict) else {}
    seed = _seed_items_from_landing()
    changed = not isinstance(data, dict) or not data
    for item_id, seeded in seed.items():
        if item_id not in items:
            items[item_id] = seeded
            changed = True
            continue
        stored = items[item_id]
        if not isinstance(stored, dict):
            items[item_id] = seeded
            changed = True
            continue
        # Refresh media/editorial payload (screenshots, badges, description, stats)
        # while preserving moderation status and timestamps.
        for field in ("screenshots", "badges", "is_recommended", "is_featured",
                      "description", "subtitle", "title", "photo", "url", "category",
                      "tags", "icon", "owner", "stats", "permissions",
                      "miniapp_id", "widget_kind", "default_visible", "open_url", "short_name"):
            if field in seeded and stored.get(field) != seeded.get(field):
                # Never overwrite an already-populated screenshots list with an empty one.
                if field == "screenshots" and stored.get("screenshots") and not seeded.get("screenshots"):
                    continue
                stored[field] = seeded[field]
                changed = True
    # Удаляем из runtime-стора только явно перечисленные `removed_ids`:
    # случайное исчезновение записи из landing catalog (например, после
    # перезаписи catalog.json при деплое) не должно молча убирать mini app
    # из выдачи. Пользовательские публикации (owner = JID) не трогаем.
    if seed:
        for item_id in list(items.keys()):
            stored = items.get(item_id)
            if not isinstance(stored, dict):
                continue
            if stored.get("owner") == "hydra" and item_id in _REMOVED_IDS_CACHE:
                items.pop(item_id, None)
                changed = True
    if changed:
        _save_json(CATALOG_ITEMS_FILE, items)
    return items


def _base_counters(item):
    """Editorial baseline stats stored on the item itself (never mutated by runtime)."""
    s = item.get("stats") if isinstance(item.get("stats"), dict) else {}

    def _num(keys, default):
        for key in keys:
            if key in s and s.get(key) is not None:
                try:
                    return float(s[key])
                except (TypeError, ValueError):
                    continue
        return float(default)

    rating_avg = _num(("ratingAvg", "rating_avg"), -1)
    if not (1.0 <= rating_avg <= 5.0):
        rating_avg = -1.0
    return {
        "installs": max(0, int(_num(("installs", "installs_count"), 0))),
        "users": max(0, int(_num(("users", "users_count"), 0))),
        "rating_avg": rating_avg,
        "rating_count": max(0, int(_num(("ratingCount", "rating_count"), 0))),
        "comments": max(0, int(_num(("commentsCount", "comments_count"), 0))),
    }


def _compute_stats(item, user_items, ratings, comments, prev=None):
    """Consistent counters = seeded editorial baseline + live user activity."""
    iid = item.get("id")
    base = _base_counters(item)
    active = 0
    for uitems in (user_items or {}).values():
        ui = uitems.get(iid) if isinstance(uitems, dict) else None
        if isinstance(ui, dict) and not ui.get("removed_at"):
            active += 1
    item_ratings = ratings.get(iid) if isinstance(ratings, dict) else None
    scores = [
        int(v) for v in (item_ratings or {}).values()
        if isinstance(v, (int, float)) and 1 <= int(v) <= 5
    ] if isinstance(item_ratings, dict) else []
    live_n = len(scores)
    base_n = base["rating_count"]
    total_count = base_n + live_n
    total_sum = (base["rating_avg"] * base_n if base["rating_avg"] > 0 else 0.0) + sum(scores)
    bayes = (BAYESIAN_WEIGHT * BAYESIAN_PRIOR + total_sum) / (BAYESIAN_WEIGHT + total_count)
    item_comments = comments.get(iid) if isinstance(comments, dict) else None
    live_comments = sum(
        1 for c in (item_comments if isinstance(item_comments, list) else [])
        if isinstance(c, dict) and c.get("status") == "published"
    )
    opens = 0
    if isinstance(prev, dict):
        try:
            opens = max(0, int(prev.get("opens_count", 0) or 0))
        except (TypeError, ValueError):
            opens = 0
    return {
        "installs_count": base["installs"] + active,
        "users_count": base["users"] + active,
        "rating_avg": round(bayes, 2),
        "rating_count": total_count,
        "comments_count": base["comments"] + live_comments,
        "opens_count": opens,
        "updated_at": _now(),
    }


def _load_stats_locked(items):
    """Read stats and recompute from source-of-truth data so counters never drift."""
    data = _load_json(CATALOG_STATS_FILE)
    stored = data if isinstance(data, dict) else {}
    user_items = _load_json(CATALOG_USER_ITEMS_FILE) or {}
    ratings = _load_json(CATALOG_RATINGS_FILE) or {}
    comments = _load_json(CATALOG_COMMENTS_FILE) or {}
    if not isinstance(user_items, dict):
        user_items = {}
    if not isinstance(ratings, dict):
        ratings = {}
    if not isinstance(comments, dict):
        comments = {}
    stats = {}
    for item_id, item in items.items():
        if not isinstance(item, dict):
            continue
        stats[item_id] = _compute_stats(
            item, user_items, ratings, comments, prev=stored.get(item_id))
    return stats


def _recompute_stats_locked(stats, user_items, ratings, comments, item_id, item=None):
    if item is None:
        item = {"id": item_id}
    st = _compute_stats(item, user_items or {}, ratings or {}, comments or {},
                        prev=stats.get(item_id))
    stats[item_id] = st
    return st


def _is_bot_item(item):
    return str((item or {}).get("type") or "").lower() == "bot"


def _viewer_installed(item, uid, user_items, bot_favorites=None):
    """installed = active user_item (mini-app) OR server favourites (bot)."""
    if not uid:
        return False
    ui = (user_items.get(uid) or {}).get(item["id"]) if isinstance(user_items.get(uid), dict) else None
    if isinstance(ui, dict) and not ui.get("removed_at"):
        return True
    if _is_bot_item(item) and bot_favorites and item["id"] in bot_favorites:
        return True
    return False


def _item_public(item, stats, user_items, ratings, uid=None, bot_favorites=None):
    st = stats.get(item["id"])
    if not isinstance(st, dict):
        st = _DEFAULT_STATS
    viewer = {"installed": False, "my_rating": None, "can_install": True}
    if uid:
        viewer["installed"] = _viewer_installed(item, uid, user_items, bot_favorites)
        item_ratings = ratings.get(item["id"]) if isinstance(ratings, dict) else None
        if isinstance(item_ratings, dict) and uid in item_ratings:
            try:
                viewer["my_rating"] = int(item_ratings[uid])
            except (TypeError, ValueError):
                viewer["my_rating"] = None
        viewer["can_install"] = not viewer["installed"]
    return {
        "id": item["id"],
        "type": item.get("type", "miniapp"),
        "title": item.get("title", ""),
        "subtitle": item.get("subtitle", ""),
        "description": item.get("description", ""),
        "icon": item.get("icon", ""),
        "photo": item.get("photo", ""),
        "url": item.get("url", ""),
        "open_url": item.get("open_url", ""),
        "miniapp_id": item.get("miniapp_id", ""),
        "widget_kind": item.get("widget_kind") or ("miniapp" if item.get("miniapp_id") else "standalone"),
        "default_visible": bool(item.get("default_visible")),
        "screenshots": [str(x) for x in (item.get("screenshots") or []) if str(x).strip()][:8],
        "owner": item.get("owner", ""),
        "status": item.get("status", "published"),
        "category": item.get("category", ""),
        "created_at": str(item.get("created_at", "")),
        "tags": item.get("tags") or [],
        "is_recommended": bool(item.get("is_recommended")),
        "is_featured": bool(item.get("is_featured")),
        "badges": item.get("badges") or [],
        "permissions": [str(p) for p in (item.get("permissions") or []) if str(p).strip()],
        "stats": {
            "installs_count": int(st.get("installs_count", 0)),
            "users_count": int(st.get("users_count", 0)),
            "rating_avg": float(st.get("rating_avg", BAYESIAN_PRIOR)),
            "rating_count": int(st.get("rating_count", 0)),
            "comments_count": int(st.get("comments_count", 0)),
        },
        "viewer": viewer,
    }


def _search_tokens(q):
    return [t for t in re.split(r"\s+", str(q or "").strip().lower()) if t]


def _item_matches_tokens(item, tokens):
    if not tokens:
        return True
    haystack = " ".join([
        str(item.get("id", "")), str(item.get("title", "")), str(item.get("subtitle", "")),
        str(item.get("description", "")), str(item.get("category", "")),
        str(item.get("owner", "")),
        " ".join(str(t) for t in (item.get("tags") or [])),
    ]).lower()
    return all(t.lstrip("#") in haystack for t in tokens)


def catalog_list(item_type=None, category=None, q=None, sort="default",
                 limit=20, offset=0, installed_for=None, recommended=None,
                 viewer_for=None, miniapp_id=None, widget_kind=None):
    """Публичная лента каталога с фильтрами, поиском и сортировкой."""
    limit = max(1, min(int(limit or 20), 100))
    offset = max(0, int(offset or 0))
    uid = catalog_valid_user(installed_for)
    viewer_uid = catalog_valid_user(viewer_for) or uid
    tokens = _search_tokens(q)
    want_recommended = None
    if isinstance(recommended, str):
        want_recommended = recommended.lower() == "true"
    elif recommended is not None:
        want_recommended = bool(recommended)
    with _CATALOG_LOCK:
        items = _load_items_locked()
        stats = _load_stats_locked(items)
        ratings = _load_json(CATALOG_RATINGS_FILE) or {}
        if not isinstance(ratings, dict):
            ratings = {}
        user_items = _load_json(CATALOG_USER_ITEMS_FILE) or {}
        if not isinstance(user_items, dict):
            user_items = {}
        comments = _load_json(CATALOG_COMMENTS_FILE) or {}
        if not isinstance(comments, dict):
            comments = {}
        # Virtual layer: public bots are listed next to mini-apps but never
        # persisted into catalog_items.json. Stored items win on id conflicts.
        all_items = dict(items)
        for bid, bot in _public_bot_items().items():
            if bid not in all_items:
                all_items[bid] = bot
                stats[bid] = _compute_stats(bot, user_items, ratings, comments)
        bot_favs = _bot_favorites_for(uid) if uid else set()
        viewer_bot_favs = _bot_favorites_for(viewer_uid) if viewer_uid else set()
        filtered = []
        for item in all_items.values():
            if item.get("status") != "published":
                continue
            # Явно приватный элемент (public=False) не попадает в каталог,
            # даже если статус успел побыть published. Старые записи без поля
            # public остаются видимыми для обратной совместимости.
            if item.get("public") is False:
                continue
            # Виджеты отключены в базовой версии продукта: в ленту не попадают.
            if str(item.get("type") or "").lower() == "widget":
                continue
            if item_type and item.get("type") != item_type:
                continue
            if miniapp_id:
                if str(item.get("miniapp_id") or "").strip().lower() != str(miniapp_id).strip().lower():
                    continue
            if widget_kind:
                want_kind = str(widget_kind).strip().lower()
                if want_kind == "attached":
                    want_kind = "miniapp"
                kind = str(item.get("widget_kind") or ("miniapp" if item.get("miniapp_id") else "standalone")).lower()
                if kind != want_kind:
                    continue
            if category and str(item.get("category", "")).lower() != str(category).lower():
                continue
            if want_recommended is not None and bool(item.get("is_recommended")) != want_recommended:
                continue
            if uid and not _viewer_installed(item, uid, user_items, bot_favs):
                continue
            if not _item_matches_tokens(item, tokens):
                continue
            filtered.append(item)

        def _st(it):
            return stats.get(it.get("id")) or {}

        def _trend_score(it):
            st = _st(it)
            installs = int(st.get("installs_count", 0) or 0)
            rating_cnt = int(st.get("rating_count", 0) or 0)
            rating_avg = float(st.get("rating_avg", BAYESIAN_PRIOR) or BAYESIAN_PRIOR)
            comments = int(st.get("comments_count", 0) or 0)
            return installs * 2 + rating_cnt * rating_avg + comments * 3

        if sort == "popular":
            filtered.sort(
                key=lambda i: (-int(_st(i).get("installs_count", 0)),
                               -float(_st(i).get("rating_avg", 0))))
        elif sort == "trending":
            filtered.sort(key=lambda i: (-_trend_score(i), str(i.get("created_at", ""))))
        elif sort == "new":
            filtered.sort(key=lambda i: str(i.get("created_at", "")), reverse=True)
        elif sort == "rating":
            filtered.sort(
                key=lambda i: (-float(_st(i).get("rating_avg", 0)),
                               -int(_st(i).get("rating_count", 0))))
        else:  # default: featured first, then recommended, then newest
            filtered.sort(key=lambda i: str(i.get("created_at", "")), reverse=True)
            filtered.sort(key=lambda i: (0 if i.get("is_featured") else 1,
                                         0 if i.get("is_recommended") else 1))
        total = len(filtered)
        page = filtered[offset:offset + limit]
        out = [_item_public(i, stats, user_items, ratings, uid=viewer_uid,
                            bot_favorites=viewer_bot_favs) for i in page]
    return {"items": out, "total": total, "limit": limit, "offset": offset}


def catalog_widget_get(item_id, user_id=None):
    """Деталка виджета: как catalog_get, но только для type='widget'."""
    data = catalog_get(item_id, user_id=user_id)
    if not data or (data.get("item") or {}).get("type") != "widget":
        return None
    return data


def catalog_get(item_id, user_id=None):
    """Деталка элемента: карточка + статистика + скриншоты + отзывы + распределение оценок."""
    if not catalog_valid_item_id(item_id):
        return None
    uid = catalog_valid_user(user_id)
    with _CATALOG_LOCK:
        items = _load_items_locked()
        item = _resolve_item_locked(items, item_id)
        if not item or item.get("status") != "published" or item.get("public") is False:
            return None
        ratings = _load_json(CATALOG_RATINGS_FILE) or {}
        comments = _load_json(CATALOG_COMMENTS_FILE) or {}
        user_items = _load_json(CATALOG_USER_ITEMS_FILE) or {}
        if not isinstance(ratings, dict):
            ratings = {}
        if not isinstance(comments, dict):
            comments = {}
        if not isinstance(user_items, dict):
            user_items = {}
        stats = _load_stats_locked(items)
        if item_id not in stats:
            stats[item_id] = _compute_stats(item, user_items, ratings, comments)
        bot_favs = _bot_favorites_for(uid) if uid else set()
        item_ratings = ratings.get(item_id)
        dist = {1: 0, 2: 0, 3: 0, 4: 0, 5: 0}
        if isinstance(item_ratings, dict):
            for v in item_ratings.values():
                if isinstance(v, (int, float)) and 1 <= int(v) <= 5:
                    dist[int(v)] = dist.get(int(v), 0) + 1
        item_comments = comments.get(item_id)
        pub = [
            c for c in (item_comments if isinstance(item_comments, list) else [])
            if isinstance(c, dict) and c.get("status") == "published"
        ]
        pub.sort(key=lambda c: str(c.get("created_at", "")), reverse=True)
        public_item = _item_public(item, stats, user_items, ratings, uid=uid,
                                   bot_favorites=bot_favs)
    return {
        "item": public_item,
        "stats": public_item["stats"],
        "viewer": public_item["viewer"],
        "screenshots": public_item["screenshots"],
        "comments": pub[:50],
        "comments_total": len(pub),
        "rating_distribution": {str(k): v for k, v in dist.items()},
    }


def catalog_install(user_id, item_id):
    """Добавить элемент пользователю (user_item upsert). Учёт установок уникален."""
    uid = catalog_valid_user(user_id)
    if not uid:
        return None, "bad_user"
    if not catalog_valid_item_id(item_id):
        return None, "bad_item"
    with _CATALOG_LOCK:
        items = _load_items_locked()
        item = _resolve_item_locked(items, item_id)
        if not item:
            return None, "not_found"
        user_items = _load_json(CATALOG_USER_ITEMS_FILE) or {}
        if not isinstance(user_items, dict):
            user_items = {}
        per_user = user_items.get(uid)
        if not isinstance(per_user, dict):
            per_user = {}
        ui = per_user.get(item_id)
        now = _now()
        if not (isinstance(ui, dict) and not ui.get("removed_at")):
            per_user[item_id] = {"added_at": now, "removed_at": None}
            user_items[uid] = per_user
            _save_json(CATALOG_USER_ITEMS_FILE, user_items)
        stats = _load_stats_locked(items)
        ratings = _load_json(CATALOG_RATINGS_FILE) or {}
        comments = _load_json(CATALOG_COMMENTS_FILE) or {}
        st = _recompute_stats_locked(stats, user_items, ratings, comments, item_id, item)
        if item_id in items:
            _save_json(CATALOG_STATS_FILE, stats)
    return {"installed": True, "installs_count": int(st.get("installs_count", 0))}, None


def catalog_uninstall(user_id, item_id):
    """Удалить элемент у пользователя (removed_at)."""
    uid = catalog_valid_user(user_id)
    if not uid:
        return None, "bad_user"
    if not catalog_valid_item_id(item_id):
        return None, "bad_item"
    with _CATALOG_LOCK:
        items = _load_items_locked()
        item = _resolve_item_locked(items, item_id)
        if not item:
            return None, "not_found"
        user_items = _load_json(CATALOG_USER_ITEMS_FILE) or {}
        if not isinstance(user_items, dict):
            user_items = {}
        per_user = user_items.get(uid)
        if not isinstance(per_user, dict):
            per_user = {}
        ui = per_user.get(item_id)
        if isinstance(ui, dict) and not ui.get("removed_at"):
            ui["removed_at"] = _now()
            per_user[item_id] = ui
            user_items[uid] = per_user
            _save_json(CATALOG_USER_ITEMS_FILE, user_items)
        stats = _load_stats_locked(items)
        ratings = _load_json(CATALOG_RATINGS_FILE) or {}
        comments = _load_json(CATALOG_COMMENTS_FILE) or {}
        st = _recompute_stats_locked(stats, user_items, ratings, comments, item_id, item)
        if item_id in items:
            _save_json(CATALOG_STATS_FILE, stats)
    return {"installed": False, "installs_count": int(st.get("installs_count", 0))}, None


def catalog_rating(item_id, user_id, score):
    """Установить/обновить оценку 1..5 (upsert на пару пользователь·элемент)."""
    if not catalog_valid_item_id(item_id):
        return None, "bad_item"
    uid = catalog_valid_user(user_id)
    if not uid:
        return None, "bad_user"
    score = _valid_score(score)
    if score is None:
        return None, "bad_score"
    with _CATALOG_LOCK:
        items = _load_items_locked()
        item = _resolve_item_locked(items, item_id)
        if not item:
            return None, "not_found"
        ratings = _load_json(CATALOG_RATINGS_FILE) or {}
        if not isinstance(ratings, dict):
            ratings = {}
        per_item = ratings.get(item_id)
        if not isinstance(per_item, dict):
            per_item = {}
        per_item[uid] = score
        ratings[item_id] = per_item
        _save_json(CATALOG_RATINGS_FILE, ratings)
        stats = _load_stats_locked(items)
        user_items = _load_json(CATALOG_USER_ITEMS_FILE) or {}
        comments = _load_json(CATALOG_COMMENTS_FILE) or {}
        st = _recompute_stats_locked(stats, user_items, ratings, comments, item_id, item)
        if item_id in items:
            _save_json(CATALOG_STATS_FILE, stats)
    return {
        "score": score,
        "rating_avg": float(st.get("rating_avg", BAYESIAN_PRIOR)),
        "rating_count": int(st.get("rating_count", 0)),
    }, None


def catalog_get_comments(item_id, limit=20, offset=0):
    """Получить опубликованные комментарии элемента (страница)."""
    if not catalog_valid_item_id(item_id):
        return [], 0
    limit = max(1, min(int(limit or 20), 100))
    offset = max(0, int(offset or 0))
    with _CATALOG_LOCK:
        comments = _load_json(CATALOG_COMMENTS_FILE) or {}
        if not isinstance(comments, dict):
            comments = {}
        item_comments = comments.get(item_id)
        pub = [
            c for c in (item_comments if isinstance(item_comments, list) else [])
            if isinstance(c, dict) and c.get("status") == "published"
        ]
        pub.sort(key=lambda c: str(c.get("created_at", "")), reverse=True)
        total = len(pub)
        page = pub[offset:offset + limit]
    return page, total


def catalog_add_comment(item_id, user_id, user_name, text, rating=None):
    """Добавить комментарий. Создаётся на модерацию (status="pending"),
    публично виден только после одобрения оператором панели."""
    if not catalog_valid_item_id(item_id):
        return None, "bad_item"
    uid = catalog_valid_user(user_id)
    if not uid:
        return None, "bad_user"
    text = str(text or "").strip()
    if not text:
        return None, "empty"
    if len(text) > COMMENT_MAX_LEN:
        text = text[:COMMENT_MAX_LEN]
    rating = _valid_score(rating) if rating is not None else None
    user_name = str(user_name or uid).strip()[:64] or uid
    with _CATALOG_LOCK:
        items = _load_items_locked()
        item = _resolve_item_locked(items, item_id)
        if not item:
            return None, "not_found"
        comments = _load_json(CATALOG_COMMENTS_FILE) or {}
        if not isinstance(comments, dict):
            comments = {}
        per_item = comments.get(item_id)
        if not isinstance(per_item, list):
            per_item = []
        comment = {
            "id": "%s-%d" % (item_id, int(time.time() * 1000000)),
            "item_id": item_id,
            "user_id": uid,
            "user_name": user_name,
            "text": text,
            "rating": rating,
            "status": "pending",
            "created_at": _now(),
        }
        per_item.insert(0, comment)
        comments[item_id] = per_item
        _save_json(CATALOG_COMMENTS_FILE, comments)
        stats = _load_stats_locked(items)
        ratings = _load_json(CATALOG_RATINGS_FILE) or {}
        user_items = _load_json(CATALOG_USER_ITEMS_FILE) or {}
        _recompute_stats_locked(stats, user_items, ratings, comments, item_id, item)
        if item_id in items:
            _save_json(CATALOG_STATS_FILE, stats)
    return comment, None


def catalog_list_comments(status=None, item_id=None, limit=50, offset=0):
    """Список комментариев для модерации (все статусы, свежие сверху).

    Публичный catalog_get_comments отдаёт только ``published``; здесь же видны
    ``pending``/``rejected`` — это вход для очереди модератора. ``counts`` считаем
    по всему набору до фильтра, как в ``catalog_admin_reports``.
    """
    limit = max(1, min(int(limit or 50), 200))
    offset = max(0, int(offset or 0))
    status = str(status or "").strip().lower()
    want_item = str(item_id or "").strip()
    with _CATALOG_LOCK:
        data = _load_json(CATALOG_COMMENTS_FILE) or {}
        if not isinstance(data, dict):
            data = {}
        all_comments = []
        for iid, per_item in data.items():
            # Комментарии хранятся как {item_id: [comment, ...]}; поле item_id
            # внутри записи может отсутствовать у старых данных — проставляем.
            for c in (per_item if isinstance(per_item, list) else []):
                if not isinstance(c, dict):
                    continue
                c = dict(c)
                c.setdefault("item_id", iid)
                all_comments.append(c)
    counts = {}
    for c in all_comments:
        st = str(c.get("status") or "pending").lower()
        counts[st] = counts.get(st, 0) + 1
    if status:
        all_comments = [c for c in all_comments if str(c.get("status", "")).lower() == status]
    if want_item:
        all_comments = [c for c in all_comments if str(c.get("item_id")) == want_item]
    all_comments.sort(key=lambda c: str(c.get("created_at", "")), reverse=True)
    total = len(all_comments)
    page = all_comments[offset:offset + limit]
    return {"comments": page, "total": total, "limit": limit, "offset": offset, "counts": counts}


def catalog_set_comment_status(comment_id, status, reviewer="", note=""):
    """Сменить статус комментария (модерация). Возвращает (comment, None) | (None, code).

    Ищем запись по всем item_id, т.к. хранилище — словарь {item_id: [comment, ...]}.
    Пересчитываем статистику элемента: ``comments_count`` учитывает только published.
    """
    if status not in COMMENT_STATUSES:
        return None, "bad_status"
    comment_id = str(comment_id or "").strip()
    if not comment_id:
        return None, "not_found"
    with _CATALOG_LOCK:
        data = _load_json(CATALOG_COMMENTS_FILE) or {}
        if not isinstance(data, dict):
            data = {}
        found = None
        found_item = None
        for iid, per_item in data.items():
            for c in (per_item if isinstance(per_item, list) else []):
                if isinstance(c, dict) and str(c.get("id")) == comment_id:
                    found = c
                    found_item = iid
                    break
            if found is not None:
                break
        if found is None:
            return None, "not_found"
        found["status"] = status
        found["reviewed_at"] = _now()
        if reviewer:
            found["reviewer"] = str(reviewer)
        if note:
            found["review_note"] = str(note)
        comments = data
        _save_json(CATALOG_COMMENTS_FILE, comments)
        item_id = str(found.get("item_id") or found_item or "")
        if item_id:
            items = _load_items_locked()
            item = items.get(item_id)
            if item:
                stats = _load_stats_locked(items)
                ratings = _load_json(CATALOG_RATINGS_FILE) or {}
                user_items = _load_json(CATALOG_USER_ITEMS_FILE) or {}
                _recompute_stats_locked(stats, user_items, ratings, comments, item_id, item)
                _save_json(CATALOG_STATS_FILE, stats)
        result = dict(found)
    return result, None


def catalog_report(item_id, user_id, reason):
    """Пожаловаться на элемент. При превышении порога — автоскрытие элемента."""
    if not catalog_valid_item_id(item_id):
        return None, "bad_item"
    uid = catalog_valid_user(user_id)
    if not uid:
        return None, "bad_user"
    if reason not in REASONS:
        return None, "bad_reason"
    with _CATALOG_LOCK:
        items = _load_items_locked()
        item = _resolve_item_locked(items, item_id)
        if not item:
            return None, "not_found"
        reports = _load_json(CATALOG_REPORTS_FILE) or {}
        if not isinstance(reports, dict):
            reports = {}
        for r in reports.values():
            if (isinstance(r, dict) and r.get("item_id") == item_id
                    and r.get("user_id") == uid and r.get("status") == "open"):
                return None, "already_reported"
        report = {
            "id": "report-%d" % int(time.time() * 1000000),
            "item_id": item_id,
            "user_id": uid,
            "reason": reason,
            "status": "open",
            "created_at": _now(),
        }
        reports[report["id"]] = report
        _save_json(CATALOG_REPORTS_FILE, reports)
        open_count = sum(
            1 for r in reports.values()
            if isinstance(r, dict) and r.get("item_id") == item_id and r.get("status") == "open"
        )
        auto_hidden = False
        # Virtual bots are not stored in catalog_items.json: never persist them
        # as a side effect of auto-hiding; moderation happens via BotFather.
        if open_count >= REPORT_HIDE_THRESHOLD and item_id in items:
            item["status"] = "moderation"
            item["updated_at"] = _now()
            _save_json(CATALOG_ITEMS_FILE, items)
            auto_hidden = True
        stats = _load_stats_locked(items)
        ratings = _load_json(CATALOG_RATINGS_FILE) or {}
        comments = _load_json(CATALOG_COMMENTS_FILE) or {}
        user_items = _load_json(CATALOG_USER_ITEMS_FILE) or {}
        _recompute_stats_locked(stats, user_items, ratings, comments, item_id, item)
        if item_id in items:
            _save_json(CATALOG_STATS_FILE, stats)
    return {
        "report": report,
        "open_reports": open_count,
        "auto_hidden": auto_hidden,
    }, None


def catalog_categories():
    """Список категорий с количеством опубликованных элементов."""
    with _CATALOG_LOCK:
        items = _load_items_locked()
        cats = {}
        for item in items.values():
            if item.get("status") != "published" or item.get("public") is False:
                continue
            slug = str(item.get("category") or "").strip()
            if not slug:
                continue
            if slug not in cats:
                cats[slug] = {"id": slug, "title": slug, "type": "both", "items_count": 0}
            cats[slug]["items_count"] += 1
        # Explicitly declared categories (from store) complete the list.
        data = _load_json(CATALOG_CATEGORIES_FILE)
        if isinstance(data, dict):
            for slug, cat in data.items():
                if isinstance(cat, dict) and str(cat.get("id") or slug).strip():
                    s = str(cat.get("id") or slug).strip()
                    entry = cats.setdefault(s, {"id": s, "title": str(cat.get("title") or s),
                                                "type": str(cat.get("type") or "both"), "items_count": 0})
                    entry["title"] = str(cat.get("title") or entry["title"])
                    entry["type"] = str(cat.get("type") or entry["type"])
    return sorted(cats.values(), key=lambda c: (-c["items_count"], c["title"]))


def catalog_admin_reports(status=None, limit=50, offset=0):
    """Список жалоб для админки (read-only)."""
    limit = max(1, min(int(limit or 50), 200))
    offset = max(0, int(offset or 0))
    status = (status or "").strip().lower()
    with _CATALOG_LOCK:
        data = _load_json(CATALOG_REPORTS_FILE) or {}
        if isinstance(data, dict):
            reports = [r for r in data.values() if isinstance(r, dict)]
        elif isinstance(data, list):
            reports = [r for r in data if isinstance(r, dict)]
        else:
            reports = []
    counts = {}
    for r in reports:
        st = str(r.get("status") or "open").lower()
        counts[st] = counts.get(st, 0) + 1
    if status:
        reports = [r for r in reports if str(r.get("status", "")).lower() == status]
    reports.sort(key=lambda r: str(r.get("created_at", "")), reverse=True)
    total = len(reports)
    page = reports[offset:offset + limit]
    return {"reports": page, "total": total, "limit": limit, "offset": offset, "counts": counts}


def catalog_valid_room(room_jid):
    """Validate a canonical room JID (localpart@muc-service)."""
    room = str(room_jid or "").strip().lower()
    return room if ROOM_JID_RE.match(room) else ""


def _room_apps_locked():
    data = _load_json(CATALOG_ROOM_APPS_FILE)
    return data if isinstance(data, dict) else {}


def _room_entry_ids_locked(room, kind):
    """Read the normalized id list for one room item kind (apps/widgets)."""
    raw = _room_apps_locked().get(room)
    if isinstance(raw, dict):
        ids = raw.get(kind)
    elif isinstance(raw, list) and kind == "apps":
        # Старый формат хранил только список приложений.
        ids = raw
    else:
        ids = []
    out = []
    seen = set()
    for value in (ids if isinstance(ids, list) else []):
        item_id = str(value or "").strip().lower()
        if catalog_valid_item_id(item_id) and item_id not in seen:
            out.append(item_id)
            seen.add(item_id)
    return out


def _room_entry_apps_locked(room):
    return _room_entry_ids_locked(room, "apps")


def _room_entry_widgets_locked(room):
    return _room_entry_ids_locked(room, "widgets")


def catalog_room_item_type(item_id):
    """Return (type, status) of a catalog item for permission checks."""
    item_id = str(item_id or "").strip().lower()
    if not catalog_valid_item_id(item_id):
        return "", ""
    with _CATALOG_LOCK:
        item = _load_items_locked().get(item_id)
        if not isinstance(item, dict):
            return "", ""
        return str(item.get("type") or "").lower(), str(item.get("status") or "")


def catalog_room_apps(room_jid, viewer_uid=None, can_manage=False,
                      can_manage_widgets=False):
    """Return published mini-apps and widgets attached to a room.

    Apps and widgets are stored separately per room so the API can expose
    them as distinct sections while keeping insertion order. Unpublished or
    missing items are skipped so no broken launch button is left behind.
    """
    room = catalog_valid_room(room_jid)
    if not room:
        return None
    uid = catalog_valid_user(viewer_uid)
    with _CATALOG_LOCK:
        items = _load_items_locked()
        app_ids = _room_entry_apps_locked(room)
        widget_ids = _room_entry_widgets_locked(room)
        stats = _load_stats_locked(items)
        ratings = _load_json(CATALOG_RATINGS_FILE) or {}
        user_items = _load_json(CATALOG_USER_ITEMS_FILE) or {}
        if not isinstance(ratings, dict):
            ratings = {}
        if not isinstance(user_items, dict):
            user_items = {}
        bot_favs = _bot_favorites_for(uid) if uid else set()

        def _collect(ids, want_type):
            out = []
            for item_id in ids:
                item = items.get(item_id)
                if not isinstance(item, dict):
                    continue
                if str(item.get("type") or "").lower() != want_type:
                    continue
                if item.get("status") != "published" or item.get("public") is False:
                    continue
                out.append(_item_public(item, stats, user_items, ratings, uid=uid,
                                        bot_favorites=bot_favs))
            return out

        apps = _collect(app_ids, "miniapp")
        # Виджеты отключены в базовой версии: комната их не отдаёт.
        widgets = []
    return {
        "room": room,
        "apps": apps,
        "widgets": widgets,
        "total": len(apps) + len(widgets),
        "can_manage": bool(can_manage),
        "can_manage_widgets": bool(can_manage_widgets),
    }


def _save_room_apps_locked(room, apps, widgets, actor):
    data = _room_apps_locked()
    data[room] = {
        "apps": list(apps),
        "widgets": list(widgets),
        "updated_at": _now(),
        "updated_by": catalog_valid_user(actor) or "",
    }
    _save_json(CATALOG_ROOM_APPS_FILE, data)


def catalog_room_app_add(room_jid, item_id, actor):
    """Attach a published mini-app or widget to a room (idempotent)."""
    room = catalog_valid_room(room_jid)
    if not room:
        return None, "bad_room"
    item_id = str(item_id or "").strip().lower()
    if not catalog_valid_item_id(item_id):
        return None, "bad_item"
    with _CATALOG_LOCK:
        items = _load_items_locked()
        item = items.get(item_id)
        if not isinstance(item, dict):
            return None, "not_found"
        if item.get("status") != "published" or item.get("public") is False:
            return None, "not_found"
        item_type = str(item.get("type") or "").lower()
        if item_type == "widget":
            # Виджеты отключены в базовой версии продукта.
            return None, "widgets_disabled"
        if item_type not in ("miniapp", "widget"):
            return None, "not_miniapp"
        app_ids = _room_entry_apps_locked(room)
        widget_ids = _room_entry_widgets_locked(room)
        target = app_ids if item_type == "miniapp" else widget_ids
        if item_id not in target:
            target.append(item_id)
            _save_room_apps_locked(room, app_ids, widget_ids, actor)
    return catalog_room_apps(room, None, False), None


def catalog_room_app_remove(room_jid, item_id, actor):
    """Detach a mini-app or widget from a room (idempotent)."""
    room = catalog_valid_room(room_jid)
    if not room:
        return None, "bad_room"
    item_id = str(item_id or "").strip().lower()
    if not catalog_valid_item_id(item_id):
        return None, "bad_item"
    with _CATALOG_LOCK:
        app_ids = _room_entry_apps_locked(room)
        widget_ids = _room_entry_widgets_locked(room)
        changed = False
        if item_id in app_ids:
            app_ids = [x for x in app_ids if x != item_id]
            changed = True
        if item_id in widget_ids:
            widget_ids = [x for x in widget_ids if x != item_id]
            changed = True
        if changed:
            _save_room_apps_locked(room, app_ids, widget_ids, actor)
    return catalog_room_apps(room, None, False), None
