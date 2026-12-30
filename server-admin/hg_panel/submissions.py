"""Конвейер пре-модерации каталога (P0 MVP).

Модуль добавляет поверх публичного ``catalog`` слой заявок: черновики владельцев,
ревью оператора панели (approve/reject), апелляции и очередь модерации.
Хранилище — те же JSON-файлы в ``catalog.CATALOG_DATA_DIR``.

Модуль намеренно переиспользует приватные helper'ы ``catalog``
(``_load_json``/``_save_json``/``_now``/``_CATALOG_LOCK``/``_load_items_locked``):
это даёт единую блокировку и общий IO с каталогом, поэтому запись items и
подсчёт статистики не рассинхронизируются между двумя модулями.
"""
import os
import re
import secrets
import time

from . import catalog

# Пути вычисляются из каталога, чтобы тесты патчили один CATALOG_DATA_DIR.
SUBMISSIONS_FILE = os.path.join(catalog.CATALOG_DATA_DIR, "catalog_submissions.json")
MODERATION_LOG_FILE = os.path.join(catalog.CATALOG_DATA_DIR, "moderation_log.json")
APPEALS_FILE = os.path.join(catalog.CATALOG_DATA_DIR, "catalog_appeals.json")

ITEM_STATUSES = ("draft", "pending", "published", "rejected", "moderation", "hidden")
SUBMISSION_STATUSES = ("draft", "pending", "approved", "rejected", "withdrawn")
APPEAL_STATUSES = ("open", "accepted", "declined")
COMMENT_STATUSES = ("pending", "published", "rejected")
MAX_SCREENSHOTS = 6
TITLE_MAX = 64
DESCRIPTION_MAX = 512
TAGS_MAX = 10
TAG_MAX = 32
APPEAL_TEXT_MAX = 500
REVIEW_TOKEN_TTL_SEC = 14 * 86400
PUBLIC_BASE_URL = "https://hydrachat.online"
SHORT_NAME_RE = re.compile(r"^[a-z0-9_]{3,32}$")
ALLOWED_PERMISSIONS = ("network", "storage", "chat", "vpn_status")

# Поля метаданных, которые владелец может задавать/менять в черновике.
_META_FIELDS = ("type", "title", "subtitle", "description", "icon", "photo",
                "url", "screenshots", "category", "tags", "short_name")


# --- низкоуровневые помощники ------------------------------------------------

def _load_map(path):
    """JSON-файл как словарь {id: запись}; иначе пустой словарь."""
    data = catalog._load_json(path)
    if not isinstance(data, dict):
        return {}
    return {k: v for k, v in data.items() if isinstance(v, dict)}


def _load_list(path):
    """Список записей: поддерживаем list, {"entries": [...]} и {id: запись}."""
    data = catalog._load_json(path)
    if isinstance(data, list):
        return [e for e in data if isinstance(e, dict)]
    if isinstance(data, dict):
        entries = data.get("entries")
        if isinstance(entries, list):
            return [e for e in entries if isinstance(e, dict)]
        return [e for e in data.values() if isinstance(e, dict)]
    return []


def _gen_id(prefix, existing):
    """ID формата "<prefix>-<микросекунды>" с защитой от коллизий.

    ``existing`` — словарь или множество уже занятых идентификаторов.
    """
    base = int(time.time() * 1000000)
    candidate = "%s-%d" % (prefix, base)
    while candidate in existing:
        base += 1
        candidate = "%s-%d" % (prefix, base)
    return candidate


def _norm_text(value, limit):
    """Строка без обрезки пробелов; обрезаем по limit (лимиты «≤», не ошибки)."""
    text = str(value or "").strip()
    return text[:limit]


def _norm_tags(value):
    """Теги: список строк в нижнем регистре, ≤TAGS_MAX штук по ≤TAG_MAX символов."""
    if not isinstance(value, (list, tuple)):
        return []
    out = []
    for t in value:
        s = str(t or "").strip().lower()[:TAG_MAX]
        if s and s not in out:
            out.append(s)
        if len(out) >= TAGS_MAX:
            break
    return out


def _norm_permissions(value):
    """Разрешения мини-приложения/виджета: только известные ключи."""
    if value is None:
        return [], True
    if not isinstance(value, (list, tuple)):
        return None, False
    out = []
    for p in value:
        key = str(p or "").strip().lower()
        if not key:
            continue
        if key not in ALLOWED_PERMISSIONS:
            return None, False
        if key not in out:
            out.append(key)
    return out, True


def _norm_screenshots(value):
    """Скриншоты: ≤MAX_SCREENSHOTS, каждый https://. Возвращает (list, ok)."""
    if value is None:
        return [], True
    if not isinstance(value, (list, tuple)):
        return None, False
    out = []
    for s in value:
        s = str(s or "").strip()
        if not s.startswith("https://"):
            return None, False
        out.append(s)
        if len(out) > MAX_SCREENSHOTS:
            return None, False
    return out, True


def _meta_from_payload(payload, items, self_id=None, require_core=False):
    """Проверить и вычленить метаданные из payload. Возвращает (meta, code).

    ``require_core`` — для create: обязательны title/url/short_name.
    Для update проверяем только присутствующие поля, self_id исключаем из
    проверки уникальности short_name.
    """
    payload = payload if isinstance(payload, dict) else {}
    meta = {}

    def _present(field):
        return require_core or field in payload

    if _present("type"):
        meta["type"] = str(payload.get("type") or "miniapp").strip() or "miniapp"
    if _present("title"):
        title = str(payload.get("title") or "").strip()
        if not (1 <= len(title) <= TITLE_MAX):
            return None, "bad_title"
        meta["title"] = title
    if _present("url"):
        url = str(payload.get("url") or "").strip()
        if not url.startswith("https://"):
            return None, "bad_url"
        meta["url"] = url
    if _present("short_name"):
        short_name = str(payload.get("short_name") or "").strip().lower()
        if not SHORT_NAME_RE.match(short_name):
            return None, "bad_short_name"
        for iid, other in items.items():
            if self_id is not None and iid == self_id:
                continue
            if str(other.get("short_name") or "") == short_name:
                return None, "bad_short_name"
        meta["short_name"] = short_name
    if require_core or "screenshots" in payload:
        shots, ok = _norm_screenshots(payload.get("screenshots"))
        if not ok:
            return None, "bad_screenshots"
        meta["screenshots"] = shots
    for field in ("subtitle", "icon", "photo"):
        if field in payload:
            meta[field] = str(payload.get(field) or "").strip()
    if "description" in payload:
        meta["description"] = _norm_text(payload.get("description"), DESCRIPTION_MAX)
    if "category" in payload:
        meta["category"] = str(payload.get("category") or "").strip()
    if "tags" in payload:
        meta["tags"] = _norm_tags(payload.get("tags"))
    if "permissions" in payload:
        perms, ok = _norm_permissions(payload.get("permissions"))
        if not ok:
            return None, "bad_permissions"
        meta["permissions"] = perms
    if "miniapp_id" in payload:
        mid = str(payload.get("miniapp_id") or "").strip().lower()
        if mid and not catalog.catalog_valid_item_id(mid):
            return None, "bad_miniapp_id"
        meta["miniapp_id"] = mid
    if "open_url" in payload:
        open_url = str(payload.get("open_url") or "").strip()
        if open_url and not open_url.startswith("https://"):
            return None, "bad_url"
        meta["open_url"] = open_url
    if "default_visible" in payload:
        meta["default_visible"] = bool(payload.get("default_visible"))
    return meta, None


def _snapshot(item):
    """Снимок метаданных item — то, что владелец отправляет на ревью."""
    return {
        "type": item.get("type", "miniapp"),
        "title": item.get("title", ""),
        "subtitle": item.get("subtitle", ""),
        "description": item.get("description", ""),
        "icon": item.get("icon", ""),
        "photo": item.get("photo", ""),
        "url": item.get("url", ""),
        "screenshots": list(item.get("screenshots") or []),
        "category": item.get("category", ""),
        "tags": list(item.get("tags") or []),
        "short_name": item.get("short_name", ""),
        "permissions": list(item.get("permissions") or []),
        "miniapp_id": item.get("miniapp_id", ""),
        "open_url": item.get("open_url", ""),
        "default_visible": bool(item.get("default_visible")),
        # Результат серверной проверки URL и OG-превью. Владелец не может
        # подменить его через create/update: поле пишет только publish_app.
        "preview": dict(item.get("preview") or {}),
    }


def _log(actor, action, item_id="", submission_id="", appeal_id="", comment_id="", note=""):
    """Добавить запись в журнал модерации. Файл: {"entries": [...]}."""
    with catalog._CATALOG_LOCK:
        entries = _load_list(MODERATION_LOG_FILE)
        double = "%d-%d" % (time.time_ns(), len(entries))
        entry = {
            "id": "log-%s" % double,
            "ts": catalog._now(),
            "actor": str(actor or ""),
            "action": str(action or ""),
            "item_id": str(item_id or ""),
            "submission_id": str(submission_id or ""),
            "appeal_id": str(appeal_id or ""),
            "comment_id": str(comment_id or ""),
            "note": str(note or ""),
        }
        entries.append(entry)
        catalog._save_json(MODERATION_LOG_FILE, {"entries": entries})
    return entry


def _latest_submission(subs, item_id):
    """Самый свежий submission для item (или None)."""
    matches = [s for s in subs.values() if str(s.get("item_id")) == item_id]
    if not matches:
        return None
    matches.sort(key=lambda s: str(s.get("submitted_at") or s.get("created_at") or ""))
    return matches[-1]


# --- Owner-facing ------------------------------------------------------------

def list_mine(owner, item_type=None):
    """Список моих элементов: [{item, submission}] по убыванию updated_at."""
    uid = catalog.catalog_valid_user(owner)
    if not uid:
        return [], None
    with catalog._CATALOG_LOCK:
        items = catalog._load_items_locked()
        subs = _load_map(SUBMISSIONS_FILE)
        mine = [it for it in items.values() if str(it.get("owner")) == uid]
        if item_type:
            want = str(item_type).strip().lower()
            mine = [it for it in mine if str(it.get("type") or "").lower() == want]
    mine.sort(key=lambda it: str(it.get("updated_at", "")), reverse=True)
    out = [{"item": it, "submission": _latest_submission(subs, it.get("id"))} for it in mine]
    return out, None


def create_draft(owner, payload):
    """Создать черновик элемента. -> (item, None) | (None, code)."""
    uid = catalog.catalog_valid_user(owner)
    if not uid:
        return None, "bad_user"
    payload = payload if isinstance(payload, dict) else {}
    item_id = str(payload.get("id") or "").strip()
    if not catalog.catalog_valid_item_id(item_id):
        return None, "bad_id"
    item_type = str(payload.get("type") or "miniapp").strip().lower() or "miniapp"
    if item_type == "widget" and not item_id.endswith("_widget"):
        return None, "bad_id"
    with catalog._CATALOG_LOCK:
        items = catalog._load_items_locked()
        if item_id in items:
            return None, "exists"
        meta, code = _meta_from_payload(payload, items, require_core=True)
        if code:
            return None, code
        if item_type == "widget" and meta.get("type") not in (None, "widget"):
            return None, "bad_type"
        now = catalog._now()
        item = {
            "id": item_id,
            "type": meta.get("type", "miniapp"),
            "title": meta.get("title", ""),
            "subtitle": meta.get("subtitle", ""),
            "description": meta.get("description", ""),
            "icon": meta.get("icon", ""),
            "photo": meta.get("photo", ""),
            "url": meta.get("url", ""),
            "screenshots": meta.get("screenshots", []),
            "owner": uid,
            "status": "draft",
            "category": meta.get("category", ""),
            "tags": meta.get("tags", []),
            "short_name": meta.get("short_name", ""),
            "permissions": list(meta.get("permissions") or []),
            "miniapp_id": meta.get("miniapp_id", ""),
            "widget_kind": "miniapp" if meta.get("miniapp_id") else "standalone",
            "open_url": meta.get("open_url", ""),
            "default_visible": bool(meta.get("default_visible", False)),
            "is_recommended": False,
            "is_featured": False,
            "badges": [],
            "stats": {},
            "created_at": now,
            "updated_at": now,
        }
        items[item_id] = item
        catalog._save_json(catalog.CATALOG_ITEMS_FILE, items)
    _log(uid, "draft_create", item_id=item_id)
    return item, None


def update_draft(owner, item_id, payload):
    """Обновить черновик/отклонённый элемент. -> (item, None) | (None, code)."""
    uid = catalog.catalog_valid_user(owner)
    if not uid:
        return None, "forbidden"
    with catalog._CATALOG_LOCK:
        items = catalog._load_items_locked()
        item = items.get(str(item_id or ""))
        if not item:
            return None, "not_found"
        if str(item.get("owner")) != uid:
            return None, "forbidden"
        if item.get("status") not in ("draft", "rejected"):
            return None, "bad_status"
        meta, code = _meta_from_payload(payload, items, self_id=item.get("id"))
        if code:
            return None, code
        for field, value in meta.items():
            item[field] = value
        item["updated_at"] = catalog._now()
        items[item["id"]] = item
        catalog._save_json(catalog.CATALOG_ITEMS_FILE, items)
    _log(uid, "draft_update", item_id=item["id"])
    return item, None


def delete_item(owner, item_id):
    """Удалить элемент и его submissions. -> (True, None) | (None, code)."""
    uid = catalog.catalog_valid_user(owner)
    if not uid:
        return None, "forbidden"
    with catalog._CATALOG_LOCK:
        items = catalog._load_items_locked()
        item = items.get(str(item_id or ""))
        if not item:
            return None, "not_found"
        if str(item.get("owner")) != uid:
            return None, "forbidden"
        # Владелец может удалить свой элемент на любом статусе, включая
        # опубликованный: он исчезает из каталога и из его списка.
        del items[item["id"]]
        catalog._save_json(catalog.CATALOG_ITEMS_FILE, items)
        subs = _load_map(SUBMISSIONS_FILE)
        for sid in [s for s in subs if str(subs[s].get("item_id")) == item["id"]]:
            del subs[sid]
        catalog._save_json(SUBMISSIONS_FILE, subs)
    # Фото мини-приложения хранится отдельным файлом в предсказуемом каталоге.
    # Удаляем его вместе с записью, чтобы после удаления не оставался «хвост».
    try:
        photo_dir = os.environ.get("MINIAPP_PHOTOS_DIR", "/opt/botfather/miniapp_photos")
        for ext in (".png", ".jpg", ".jpeg", ".webp"):
            path = os.path.join(photo_dir, item["id"] + ext)
            if os.path.isfile(path):
                os.remove(path)
    except Exception:
        pass
    _log(uid, "item_delete", item_id=item["id"])
    return True, None


def get_owned_item(owner, item_id):
    """Вернуть копию записи владельца. -> (item, None) | (None, code)."""
    uid = catalog.catalog_valid_user(owner)
    if not uid:
        return None, "bad_user"
    with catalog._CATALOG_LOCK:
        item = catalog._load_items_locked().get(str(item_id or ""))
        if not item:
            return None, "not_found"
        if str(item.get("owner")) != uid:
            return None, "forbidden"
        return dict(item), None


def is_item_public(item):
    """Публичность для каталога: status=published и явно не public=False.

    Старые опубликованные записи не имеют поля ``public`` — для обратной
    совместимости они считаются публичными. Приватный элемент всегда имеет
    public=False и не попадает в выдачу.
    """
    item = item or {}
    return item.get("status") == "published" and item.get("public") is not False


def update_owned_item(owner, item_id, payload):
    """Обновить настройки своего элемента на любом статусе.

    В отличие от update_draft (только черновик/отклонённый) панель управления
    позволяет менять профиль уже опубликованного мини-приложения. Статус,
    владелец, тип и публичность здесь не меняются — для этого есть
    set_item_public.
    """
    uid = catalog.catalog_valid_user(owner)
    if not uid:
        return None, "bad_user"
    payload = payload if isinstance(payload, dict) else {}
    allowed = ("title", "subtitle", "description", "icon", "photo", "url",
               "screenshots", "category", "tags", "short_name")
    safe = {k: payload.get(k) for k in allowed if k in payload}
    # Пустой short_name из формы не должен считаться попыткой сменить slug.
    if "short_name" in safe and not str(safe.get("short_name") or "").strip():
        safe.pop("short_name", None)
    # Внешнюю photo-ссылку принимаем только по HTTPS; загруженное фото
    # меняется отдельным owner-эндпоинтом и сюда не приходит.
    if "photo" in safe:
        photo = str(safe.get("photo") or "").strip()
        if photo and not photo.startswith("https://"):
            return None, "bad_url"
        safe["photo"] = photo
    with catalog._CATALOG_LOCK:
        items = catalog._load_items_locked()
        item = items.get(str(item_id or ""))
        if not item:
            return None, "not_found"
        if str(item.get("owner")) != uid:
            return None, "forbidden"
        meta, code = _meta_from_payload(safe, items, self_id=item.get("id"))
        if code:
            return None, code
        for field, value in meta.items():
            item[field] = value
        item["updated_at"] = catalog._now()
        items[item["id"]] = item
        catalog._save_json(catalog.CATALOG_ITEMS_FILE, items)
    _log(uid, "item_update", item_id=item["id"])
    return dict(item), None


def miniapp_missing_fields(item):
    """Каких полей не хватает для публикации мини-приложения в каталоге."""
    item = item or {}
    missing = []
    if not str(item.get("title") or "").strip():
        missing.append("title")
    if not str(item.get("description") or "").strip():
        missing.append("description")
    if not (str(item.get("photo") or "").strip() or str(item.get("icon") or "").strip()):
        missing.append("photo")
    return missing


def set_item_public(owner, item_id, make_public):
    """Переключить приватность мини-приложения.

    Публичный сразу попадает в каталог (status=published), приватный —
    скрывается (status=draft). Перед публикацией проверяются обязательные
    поля: title, description, photo/icon. При нехватке возвращается
    ``missing_fields:<csv>``, чтобы интерфейс подсветил конкретные поля.
    """
    uid = catalog.catalog_valid_user(owner)
    if not uid:
        return None, "bad_user"
    with catalog._CATALOG_LOCK:
        items = catalog._load_items_locked()
        item = items.get(str(item_id or ""))
        if not item:
            return None, "not_found"
        if str(item.get("owner")) != uid:
            return None, "forbidden"
        item_type = str(item.get("type") or "").lower()
        if item_type not in ("miniapp", ""):
            return None, "bad_type"
        if make_public:
            if item.get("status") == "pending":
                return None, "moderation_pending"
            if item.get("status") not in ("draft", "published"):
                return None, "moderation_rejected"
            missing = miniapp_missing_fields(item)
            if missing:
                return None, "missing_fields:" + ",".join(missing)
            item["public"] = True
            item["status"] = "published"
            item["published_at"] = catalog._now()
            item.pop("review_note", None)
        else:
            # Отзываем активную заявку, если владелец закрывает доступ.
            if item.get("status") == "pending":
                subs = _load_map(SUBMISSIONS_FILE)
                sub = _latest_submission(subs, item["id"])
                if sub and sub.get("status") == "pending":
                    sub["status"] = "withdrawn"
                    sub["decided_at"] = catalog._now()
                    subs[sub["id"]] = sub
                    catalog._save_json(SUBMISSIONS_FILE, subs)
            item["public"] = False
            if item.get("status") == "published":
                item["status"] = "draft"
        item["updated_at"] = catalog._now()
        items[item["id"]] = item
        catalog._save_json(catalog.CATALOG_ITEMS_FILE, items)
    _log(uid, "item_privacy", item_id=item["id"],
         note="public" if make_public else "private")
    return dict(item), None


def set_item_photo(owner, item_id, photo_url, has_photo, version=""):
    """Записать ссылку на фото/иконку и флаг наличия файла."""
    uid = catalog.catalog_valid_user(owner)
    if not uid:
        return None, "bad_user"
    with catalog._CATALOG_LOCK:
        items = catalog._load_items_locked()
        item = items.get(str(item_id or ""))
        if not item:
            return None, "not_found"
        if str(item.get("owner")) != uid:
            return None, "forbidden"
        item["photo"] = str(photo_url or "")
        item["has_photo"] = bool(has_photo)
        if has_photo:
            item["photo_updated"] = str(version or catalog._now())
        else:
            item.pop("photo_updated", None)
        item["updated_at"] = catalog._now()
        items[item["id"]] = item
        catalog._save_json(catalog.CATALOG_ITEMS_FILE, items)
    _log(uid, "item_photo", item_id=item["id"])
    return dict(item), None


def submit(owner, item_id):
    """Отправить черновик на ревью. -> (submission, None) | (None, code).

    Одна активная запись на item: при повторной отправке (после reject/withdraw)
    переиспользуем id, увеличивая revision.
    """
    uid = catalog.catalog_valid_user(owner)
    if not uid:
        return None, "forbidden"
    with catalog._CATALOG_LOCK:
        items = catalog._load_items_locked()
        item = items.get(str(item_id or ""))
        if not item:
            return None, "not_found"
        if str(item.get("owner")) != uid:
            return None, "forbidden"
        if item.get("status") not in ("draft", "rejected"):
            return None, "bad_status"
        subs = _load_map(SUBMISSIONS_FILE)
        now = catalog._now()
        prev = _latest_submission(subs, item["id"])
        if prev:
            sub_id = prev.get("id")
            revision = int(prev.get("revision", 1) or 1) + 1
        else:
            sub_id = _gen_id("sub", subs)
            revision = 1
        submission = {
            "id": sub_id,
            "item_id": item["id"],
            "owner": uid,
            "payload": _snapshot(item),
            "status": "pending",
            "created_at": (prev.get("created_at") if prev else now) or now,
            "submitted_at": now,
            "decided_at": None,
            "reviewer": "",
            "review_note": "",
            "revision": revision,
            # Одноразовая ссылка для проверки приложения вне Hydra: сервер
            # проверяет токен, ставит короткий cookie и редиректит в приложение.
            "review_token": secrets.token_urlsafe(18),
            "review_expires_at": int(time.time()) + REVIEW_TOKEN_TTL_SEC,
        }
        subs[sub_id] = submission
        catalog._save_json(SUBMISSIONS_FILE, subs)
        item["status"] = "pending"
        item["submitted_at"] = now
        item["updated_at"] = now
        items[item["id"]] = item
        catalog._save_json(catalog.CATALOG_ITEMS_FILE, items)
    _log(uid, "submit", item_id=item["id"], submission_id=submission["id"])
    return submission, None


def withdraw(owner, item_id):
    """Отозвать заявку (pending -> withdrawn), item -> draft."""
    uid = catalog.catalog_valid_user(owner)
    if not uid:
        return None, "forbidden"
    with catalog._CATALOG_LOCK:
        items = catalog._load_items_locked()
        item = items.get(str(item_id or ""))
        if not item:
            return None, "not_found"
        if str(item.get("owner")) != uid:
            return None, "forbidden"
        if item.get("status") != "pending":
            return None, "bad_status"
        subs = _load_map(SUBMISSIONS_FILE)
        submission = _latest_submission(subs, item["id"])
        if not submission or submission.get("status") != "pending":
            return None, "bad_status"
        now = catalog._now()
        submission["status"] = "withdrawn"
        submission["decided_at"] = now
        subs[submission["id"]] = submission
        catalog._save_json(SUBMISSIONS_FILE, subs)
        item["status"] = "draft"
        item["updated_at"] = now
        items[item["id"]] = item
        catalog._save_json(catalog.CATALOG_ITEMS_FILE, items)
    _log(uid, "withdraw", item_id=item["id"], submission_id=submission["id"])
    return submission, None


def item_status(owner, item_id):
    """Статус моего элемента. -> (dict, None) | (None, "not_found")."""
    uid = catalog.catalog_valid_user(owner)
    if not uid:
        return None, "not_found"
    with catalog._CATALOG_LOCK:
        items = catalog._load_items_locked()
        item = items.get(str(item_id or ""))
        if not item or str(item.get("owner")) != uid:
            return None, "not_found"
        submission = _latest_submission(_load_map(SUBMISSIONS_FILE), item["id"])
    return {
        "item_id": item["id"],
        "status": item.get("status"),
        "submission": submission,
        "review_note": item.get("review_note", ""),
        "reviewer": item.get("reviewer", ""),
        "updated_at": item.get("updated_at", ""),
    }, None


def file_appeal(owner, item_id, text):
    """Подать апелляцию по отклонённому/скрытому элементу."""
    uid = catalog.catalog_valid_user(owner)
    if not uid:
        return None, "forbidden"
    text = str(text or "").strip()
    if not text:
        return None, "empty"
    text = text[:APPEAL_TEXT_MAX]
    with catalog._CATALOG_LOCK:
        items = catalog._load_items_locked()
        item = items.get(str(item_id or ""))
        if not item:
            return None, "not_found"
        if str(item.get("owner")) != uid:
            return None, "forbidden"
        if item.get("status") not in ("rejected", "hidden", "moderation"):
            return None, "bad_status"
        appeals = _load_map(APPEALS_FILE)
        for ap in appeals.values():
            if str(ap.get("item_id")) == item["id"] and ap.get("status") == "open":
                return None, "too_many"
        appeal = {
            "id": _gen_id("appeal", appeals),
            "item_id": item["id"],
            "owner": uid,
            "text": text,
            "status": "open",
            "created_at": catalog._now(),
            "resolved_at": None,
            "resolver": "",
            "resolution_note": "",
        }
        appeals[appeal["id"]] = appeal
        catalog._save_json(APPEALS_FILE, appeals)
    _log(uid, "appeal_file", item_id=item["id"], appeal_id=appeal["id"])
    return appeal, None


# --- Admin-facing ------------------------------------------------------------

def _brief(text, n=80):
    return str(text or "").strip()[:n]


def _review_url(record):
    """Ссылка ревьюера: валидирует токен, ставит cookie и открывает приложение."""
    token = str((record or {}).get("review_token") or "").strip()
    if not token:
        return ""
    return "%s/api/public/miniapps/review/%s" % (PUBLIC_BASE_URL, token)


def set_url_preview(item_id, preview):
    """Сохранить результат серверной проверки URL (только из publish_app)."""
    with catalog._CATALOG_LOCK:
        items = catalog._load_items_locked()
        item = items.get(str(item_id or ""))
        if not item:
            return None, "not_found"
        item["preview"] = dict(preview or {})
        item["updated_at"] = catalog._now()
        items[item["id"]] = item
        catalog._save_json(catalog.CATALOG_ITEMS_FILE, items)
        return item, None


def find_review_token(token):
    """Найти активную заявку по токену ревью. -> (submission, item) | (None, None)."""
    token = str(token or "").strip()
    if not token:
        return None, None
    now = int(time.time())
    with catalog._CATALOG_LOCK:
        subs = _load_map(SUBMISSIONS_FILE)
        items = catalog._load_items_locked()
    for sub in subs.values():
        if str(sub.get("review_token") or "") != token:
            continue
        if sub.get("status") not in ("pending", "approved", "rejected"):
            continue
        try:
            exp = int(sub.get("review_expires_at") or 0)
        except (TypeError, ValueError):
            exp = 0
        if exp and now > exp:
            continue
        item = items.get(str(sub.get("item_id")))
        if item:
            return sub, item
    return None, None


def _queue_entry(kind, record, item=None):
    """Нормализованная запись очереди модерации.

    Кроме кратких полей для таблицы отдаём карточке модератора полные
    метаданные заявки (URL, описание, скриншоты, причина решения), чтобы
    решение можно было принять не открывая исходный JSON.
    """
    item = item if isinstance(item, dict) else {}
    item_title = item.get("title", "")
    if kind == "submission":
        payload = record.get("payload") if isinstance(record.get("payload"), dict) else {}

        def pick(key, default=""):
            value = payload.get(key)
            if value in (None, "", [], ()):
                value = item.get(key, default)
            return default if value is None else value

        title = payload.get("title") or item_title
        return {
            "kind": "submission", "id": record.get("id"), "title": title,
            "owner": record.get("owner", ""), "user_id": "",
            "item_id": record.get("item_id", ""), "status": record.get("status", ""),
            "created_at": record.get("submitted_at") or record.get("created_at", ""),
            "type": pick("type", "miniapp"),
            "subtitle": pick("subtitle"),
            "description": pick("description"),
            "url": pick("url"),
            "category": pick("category"),
            "tags": list(pick("tags", []) or []),
            "short_name": pick("short_name"),
            "icon": pick("icon"),
            "photo": pick("photo"),
            "permissions": list(pick("permissions", []) or []),
            "miniapp_id": pick("miniapp_id"),
            "open_url": pick("open_url"),
            "default_visible": bool(pick("default_visible", False)),
            "screenshots": list(pick("screenshots", []) or []),
            "revision": record.get("revision", 1),
            "submitted_at": record.get("submitted_at", ""),
            "decided_at": record.get("decided_at") or "",
            "reviewer": record.get("reviewer", ""),
            "review_note": record.get("review_note", ""),
            "item_status": item.get("status", ""),
            "preview": dict(payload.get("preview") or item.get("preview") or {}),
            "review_url": _review_url(record),
            "app_url": "%s/%s" % (PUBLIC_BASE_URL, record.get("item_id", "")),
        }
    if kind == "appeal":
        return {
            "kind": "appeal", "id": record.get("id"), "title": _brief(record.get("text")),
            "owner": record.get("owner", ""), "user_id": "",
            "item_id": record.get("item_id", ""), "status": record.get("status", ""),
            "created_at": record.get("created_at", ""),
            "text": record.get("text", ""), "item_title": item_title,
            "resolved_at": record.get("resolved_at") or "",
            "resolver": record.get("resolver", ""),
            "resolution_note": record.get("resolution_note", ""),
        }
    return {
        "kind": "comment", "id": record.get("id"), "title": _brief(record.get("text")),
        "owner": record.get("user_id", ""), "user_id": record.get("user_id", ""),
        "item_id": record.get("item_id", ""), "status": record.get("status", ""),
        "created_at": record.get("created_at", ""),
        "text": record.get("text", ""), "rating": record.get("rating"),
        "item_title": item_title,
        "reviewer": record.get("reviewer", ""),
        "review_note": record.get("review_note", ""),
    }


def queue_list(kind=None, status="pending", item_type=None, category=None, q=None,
               limit=50, offset=0):
    """Очередь модерации: заявки + комментарии + апелляции."""
    limit = max(1, min(int(limit or 50), 200))
    offset = max(0, int(offset or 0))
    status = (status or "").strip().lower() if status is not None else ""
    kind = (kind or "").strip().lower() if kind else ""
    want_type = (item_type or "").strip().lower() if item_type else ""
    want_cat = (category or "").strip().lower() if category else ""
    tokens = catalog._search_tokens(q)

    with catalog._CATALOG_LOCK:
        items = catalog._load_items_locked()
    entries = []
    if kind in ("", "submission"):
        for sub in _load_map(SUBMISSIONS_FILE).values():
            if status and str(sub.get("status", "")).lower() != status:
                continue
            entries.append(_queue_entry("submission", sub, items.get(str(sub.get("item_id")))))
    if kind in ("", "appeal") and (status == "" or status in APPEAL_STATUSES):
        for ap in _load_map(APPEALS_FILE).values():
            if status and str(ap.get("status", "")).lower() != status:
                continue
            entries.append(_queue_entry("appeal", ap, items.get(str(ap.get("item_id")))))
    if kind in ("", "comment") and (status == "" or status in COMMENT_STATUSES):
        comments = catalog.catalog_list_comments(status=status or None, limit=500, offset=0)["comments"]
        for c in comments:
            entries.append(_queue_entry("comment", c, items.get(str(c.get("item_id")))))

    # Фильтры по элементу (тип/категория) и текстовый поиск.
    def _keep(entry):
        item = items.get(str(entry.get("item_id"))) or {}
        if want_type and str(item.get("type", "")).lower() != want_type:
            return False
        if want_cat and str(item.get("category", "")).lower() != want_cat:
            return False
        if tokens:
            hay = (str(entry.get("title", "")) + " " + str(item.get("title", ""))).lower()
            if not all(t.lstrip("#") in hay for t in tokens):
                return False
        return True

    entries = [e for e in entries if _keep(e)]
    counts = {}
    for e in entries:
        counts[e["kind"]] = counts.get(e["kind"], 0) + 1
    entries.sort(key=lambda e: str(e.get("created_at", "")), reverse=True)
    total = len(entries)
    page = entries[offset:offset + limit]
    return {"entries": page, "total": total, "limit": limit, "offset": offset, "counts": counts}


def queue_get(entry_id):
    """Найти запись очереди по id (submission/appeal/comment)."""
    entry_id = str(entry_id or "").strip()
    if not entry_id:
        return None, "not_found"
    for sub in _load_map(SUBMISSIONS_FILE).values():
        if str(sub.get("id")) == entry_id:
            return _queue_entry("submission", sub), None
    for ap in _load_map(APPEALS_FILE).values():
        if str(ap.get("id")) == entry_id:
            return _queue_entry("appeal", ap), None
    for c in catalog.catalog_list_comments(limit=200, offset=0)["comments"]:
        if str(c.get("id")) == entry_id:
            return _queue_entry("comment", c), None
    return None, "not_found"


def approve(actor, submission_id, note=""):
    """Одобрить заявку: submission -> approved, item -> published."""
    with catalog._CATALOG_LOCK:
        subs = _load_map(SUBMISSIONS_FILE)
        sub = subs.get(str(submission_id or ""))
        if not sub:
            return None, "not_found"
        if sub.get("status") != "pending":
            return None, "bad_status"
        items = catalog._load_items_locked()
        item = items.get(str(sub.get("item_id")))
        now = catalog._now()
        sub["status"] = "approved"
        sub["decided_at"] = now
        sub["reviewer"] = str(actor or "")
        sub["review_note"] = str(note or "")
        subs[sub["id"]] = sub
        catalog._save_json(SUBMISSIONS_FILE, subs)
        if item:
            item["status"] = "published"
            item["reviewer"] = str(actor or "")
            item["review_note"] = str(note or "")
            item["reviewed_at"] = now
            item["updated_at"] = now
            items[item["id"]] = item
            catalog._save_json(catalog.CATALOG_ITEMS_FILE, items)
    _log(actor, "approve", item_id=sub.get("item_id", ""), submission_id=sub["id"], note=note)
    return sub, None


def reject(actor, submission_id, note):
    """Отклонить заявку (note обязателен): submission/item -> rejected."""
    note = str(note or "").strip()
    if not note:
        return None, "note_required"
    with catalog._CATALOG_LOCK:
        subs = _load_map(SUBMISSIONS_FILE)
        sub = subs.get(str(submission_id or ""))
        if not sub:
            return None, "not_found"
        if sub.get("status") != "pending":
            return None, "bad_status"
        items = catalog._load_items_locked()
        item = items.get(str(sub.get("item_id")))
        now = catalog._now()
        sub["status"] = "rejected"
        sub["decided_at"] = now
        sub["reviewer"] = str(actor or "")
        sub["review_note"] = note
        subs[sub["id"]] = sub
        catalog._save_json(SUBMISSIONS_FILE, subs)
        if item:
            item["status"] = "rejected"
            item["reviewer"] = str(actor or "")
            item["review_note"] = note
            item["updated_at"] = now
            items[item["id"]] = item
            catalog._save_json(catalog.CATALOG_ITEMS_FILE, items)
    _log(actor, "reject", item_id=sub.get("item_id", ""), submission_id=sub["id"], note=note)
    return sub, None


def set_item_status(actor, item_id, status, note=""):
    """Ручная смена статуса элемента (published/hidden/moderation)."""
    if status not in ("published", "hidden", "moderation"):
        return None, "bad_status"
    with catalog._CATALOG_LOCK:
        items = catalog._load_items_locked()
        item = items.get(str(item_id or ""))
        if not item:
            return None, "not_found"
        item["status"] = status
        if note:
            item["review_note"] = str(note)
        item["updated_at"] = catalog._now()
        items[item["id"]] = item
        catalog._save_json(catalog.CATALOG_ITEMS_FILE, items)
    _log(actor, "set_status", item_id=item["id"], note=note)
    return item, None


def set_feature(actor, item_id, featured=None, recommended=None):
    """Проставить/снять флаги featured/recommended."""
    with catalog._CATALOG_LOCK:
        items = catalog._load_items_locked()
        item = items.get(str(item_id or ""))
        if not item:
            return None, "not_found"
        if featured is not None:
            item["is_featured"] = bool(featured)
        if recommended is not None:
            item["is_recommended"] = bool(recommended)
        item["updated_at"] = catalog._now()
        items[item["id"]] = item
        catalog._save_json(catalog.CATALOG_ITEMS_FILE, items)
    _log(actor, "feature", item_id=item["id"])
    return item, None


def list_items(status=None, item_type=None, q=None, limit=50, offset=0):
    """Админ-список элементов (все статусы). counts — по всем статусам."""
    limit = max(1, min(int(limit or 50), 200))
    offset = max(0, int(offset or 0))
    status = (status or "").strip().lower() if status else ""
    want_type = (item_type or "").strip().lower() if item_type else ""
    tokens = catalog._search_tokens(q)
    with catalog._CATALOG_LOCK:
        items = list(catalog._load_items_locked().values())
    counts = {}
    for it in items:
        st = str(it.get("status") or "draft").lower()
        counts[st] = counts.get(st, 0) + 1
    filtered = []
    for it in items:
        if status and str(it.get("status", "")).lower() != status:
            continue
        if want_type and str(it.get("type", "")).lower() != want_type:
            continue
        if not catalog._item_matches_tokens(it, tokens):
            continue
        filtered.append(it)
    filtered.sort(key=lambda it: str(it.get("updated_at", "")), reverse=True)
    total = len(filtered)
    page = filtered[offset:offset + limit]
    return {"items": page, "total": total, "limit": limit, "offset": offset, "counts": counts}


def log_list(limit=50, offset=0):
    """Журнал модерации (свежие сверху)."""
    limit = max(1, min(int(limit or 50), 200))
    offset = max(0, int(offset or 0))
    entries = _load_list(MODERATION_LOG_FILE)
    entries.sort(key=lambda e: str(e.get("ts", "")), reverse=True)
    total = len(entries)
    page = entries[offset:offset + limit]
    return {"entries": page, "total": total, "limit": limit, "offset": offset}


def approve_comment(actor, comment_id, note=""):
    """Одобрить комментарий (публикация)."""
    result, code = catalog.catalog_set_comment_status(comment_id, "published", reviewer=actor, note=note)
    if code:
        return None, code
    _log(actor, "comment_approve", comment_id=str(comment_id or ""), note=note)
    return result, None


def reject_comment(actor, comment_id, note=""):
    """Отклонить комментарий."""
    result, code = catalog.catalog_set_comment_status(comment_id, "rejected", reviewer=actor, note=note)
    if code:
        return None, code
    _log(actor, "comment_reject", comment_id=str(comment_id or ""), note=note)
    return result, None


def list_appeals(status="open", limit=50, offset=0):
    """Список апелляций для админки."""
    limit = max(1, min(int(limit or 50), 200))
    offset = max(0, int(offset or 0))
    status = (status or "").strip().lower() if status else ""
    appeals = list(_load_map(APPEALS_FILE).values())
    counts = {}
    for ap in appeals:
        st = str(ap.get("status") or "open").lower()
        counts[st] = counts.get(st, 0) + 1
    if status:
        appeals = [ap for ap in appeals if str(ap.get("status", "")).lower() == status]
    appeals.sort(key=lambda ap: str(ap.get("created_at", "")), reverse=True)
    total = len(appeals)
    page = appeals[offset:offset + limit]
    return {"appeals": page, "total": total, "limit": limit, "offset": offset, "counts": counts}


def resolve_appeal(actor, appeal_id, decision, note=""):
    """Обработать апелляцию: accepted -> элемент возвращается на ревью."""
    if decision not in ("accepted", "declined"):
        return None, "bad_status"
    with catalog._CATALOG_LOCK:
        appeals = _load_map(APPEALS_FILE)
        appeal = appeals.get(str(appeal_id or ""))
        if not appeal:
            return None, "not_found"
        now = catalog._now()
        appeal["status"] = decision
        appeal["resolved_at"] = now
        appeal["resolver"] = str(actor or "")
        appeal["resolution_note"] = str(note or "")
        appeals[appeal["id"]] = appeal
        catalog._save_json(APPEALS_FILE, appeals)
        if decision == "accepted":
            items = catalog._load_items_locked()
            item = items.get(str(appeal.get("item_id")))
            if item and item.get("status") in ("rejected", "hidden", "moderation"):
                item["status"] = "pending"
                item["review_note"] = "appeal accepted"
                item["updated_at"] = now
                items[item["id"]] = item
                catalog._save_json(catalog.CATALOG_ITEMS_FILE, items)
                # Re-open a pending submission so the item actually appears
                # in the moderation queue again.
                subs = _load_map(SUBMISSIONS_FILE)
                has_pending = any(str(s.get("item_id")) == str(item["id"]) and str(s.get("status")) == "pending"
                                  for s in subs.values())
                if not has_pending:
                    sub_id = _gen_id("sub", subs)
                    owner = str(appeal.get("user") or item.get("owner") or appeal.get("actor") or "")
                    subs[sub_id] = {
                        "id": sub_id,
                        "item_id": item["id"],
                        "user_id": owner,
                        "status": "pending",
                        "kind": "appeal",
                        "created_at": catalog._now(),
                        "updated_at": catalog._now(),
                        "review_note": "appeal accepted",
                        "payload": {},
                    }
                    catalog._save_json(SUBMISSIONS_FILE, subs)
    _log(actor, "appeal_resolve", item_id=appeal.get("item_id", ""),
         appeal_id=appeal["id"], note=note)
    return appeal, None

# --- Metrics (P4.2) ----------------------------------------------------------

def _parse_ts(value):
    """ISO8601 UTC ('...Z') -> epoch seconds (float) или None."""
    s = str(value or "").strip()
    if not s:
        return None
    # Надёжный разбор без зависимости от tz локали: считаем как UTC.
    try:
        base = s.rstrip("Z")
        if "." in base:
            base = base.split(".", 1)[0]
        parts = base.replace("T", "-").replace(":", "-").split("-")
        if len(parts) >= 6:
            y, mo, d, hh, mm, ss = [int(x) for x in parts[:6]]
            import calendar
            return float(calendar.timegm((y, mo, d, hh, mm, ss, 0, 0, 0)))
    except Exception:
        return None
    return None


def moderation_metrics():
    """Сводные метрики модерации (read-only) для дашборда/вкладки «Метрики».

    Считается по сторам каталога: submissions/appeals/items/comments +
    moderation_log. Не меняет состояние.
    """
    with catalog._CATALOG_LOCK:
        subs = list(_load_map(SUBMISSIONS_FILE).values())
        appeals = list(_load_map(APPEALS_FILE).values())
        items = list(catalog._load_items_locked().values())
        comments_raw = catalog._load_json(catalog.CATALOG_COMMENTS_FILE) or {}
        log_entries = _load_list(MODERATION_LOG_FILE)

    # Заявки (submissions)
    sub_counts = {k: 0 for k in ("draft", "pending", "approved", "rejected", "withdrawn")}
    review_secs = []
    decided = 0
    for s in subs:
        st = str(s.get("status") or "").lower()
        if st in sub_counts:
            sub_counts[st] += 1
        if st in ("approved", "rejected"):
            decided += 1
            a = _parse_ts(s.get("submitted_at"))
            b = _parse_ts(s.get("decided_at"))
            if a is not None and b is not None and b >= a:
                review_secs.append(b - a)
    avg_review_sec = int(sum(review_secs) / len(review_secs)) if review_secs else None
    # median
    med_review_sec = None
    if review_secs:
        rs = sorted(review_secs)
        mid = len(rs) // 2
        med_review_sec = int(rs[mid] if len(rs) % 2 else (rs[mid - 1] + rs[mid]) / 2)

    approved_n = sub_counts.get("approved", 0)
    rejected_n = sub_counts.get("rejected", 0)
    decided_n = approved_n + rejected_n
    reject_rate = round((rejected_n / decided_n) * 100, 1) if decided_n else None

    # Элементы каталога
    item_counts = {}
    for it in items:
        st = str(it.get("status") or "draft").lower()
        item_counts[st] = item_counts.get(st, 0) + 1

    # Апелляции
    appeal_counts = {"open": 0, "accepted": 0, "declined": 0}
    for ap in appeals:
        st = str(ap.get("status") or "open").lower()
        if st in appeal_counts:
            appeal_counts[st] += 1

    # Комментарии (все item_id)
    comment_counts = {"pending": 0, "published": 0, "rejected": 0}
    if isinstance(comments_raw, dict):
        for per in comments_raw.values():
            for c in (per if isinstance(per, list) else []):
                if isinstance(c, dict):
                    st = str(c.get("status") or "").lower()
                    if st in comment_counts:
                        comment_counts[st] += 1

    # Последние действия
    recent = []
    try:
        entries_sorted = sorted(log_entries, key=lambda e: str(e.get("ts", "")), reverse=True)
        for e in entries_sorted[:10]:
            recent.append({
                "ts": e.get("ts", ""),
                "actor": e.get("actor", ""),
                "action": e.get("action", ""),
                "item_id": e.get("item_id", ""),
                "note": str(e.get("note") or "")[:120],
            })
    except Exception:
        recent = []

    return {
        "submissions": {
            "total": len(subs),
            "by_status": sub_counts,
            "decided": decided_n,
            "approved": approved_n,
            "rejected": rejected_n,
            "reject_rate_pct": reject_rate,
            "avg_review_sec": avg_review_sec,
            "median_review_sec": med_review_sec,
        },
        "items": {"total": len(items), "by_status": item_counts},
        "appeals": {"total": len(appeals), "by_status": appeal_counts},
        "comments": {"total": sum(comment_counts.values()), "by_status": comment_counts},
        "queue_pending": sub_counts.get("pending", 0) + comment_counts.get("pending", 0) + appeal_counts.get("open", 0),
        "recent": recent,
    }

