"""Модерация ботов BotFather (панель управления).

Боты хранятся в общем ``/opt/botfather/bots.json`` (его же читают XMPP-бот
BotFather и Bot API). Модерация не заводит отдельное хранилище: статус
хранится в самой записи бота, чтобы публичный каталог, BotFather mini app и
панель всегда видели одно и то же состояние.

Статусы:
  * ``pending``  — новый бот, ждёт решения модератора;
  * ``approved`` — одобрен (владелец может включать публичность);
  * ``rejected`` — отклонён (бот скрыт из каталога, владелец видит причину).

Старые записи без поля ``moderation_status`` считаются одобренными
(обратная совместимость): уже существующие боты не пропадают из каталога.
"""
import time

from . import botfather_api, catalog, submissions

BOT_MOD_STATUSES = ("pending", "approved", "rejected")


def bot_moderation_status(rec):
    """Нормализованный статус модерации записи бота."""
    st = str((rec or {}).get("moderation_status") or "approved").strip().lower()
    return st if st in BOT_MOD_STATUSES else "approved"


def bot_is_public_allowed(rec):
    """Можно ли показывать бота в публичном каталоге (статус одобрен)."""
    return bot_moderation_status(rec) == "approved"


def _entry(name, rec):
    """Безопасное представление бота для панели (без токенов)."""
    rec = rec or {}
    return {
        "name": name,
        "jid": name + "@" + botfather_api.DOMAIN,
        "owner": str(rec.get("owner") or ""),
        "display_name": rec.get("display_name") or rec.get("displayName") or name,
        "description": rec.get("description") or "",
        "about_text": rec.get("about_text") or rec.get("about") or "",
        "tags": list(rec.get("tags") or []),
        "public": rec.get("public") is True,
        "created": rec.get("created") or "",
        "moderation_status": bot_moderation_status(rec),
        "moderation_note": str(rec.get("moderation_note") or ""),
        "reviewer": str(rec.get("reviewer") or ""),
        "reviewed_at": rec.get("reviewed_at") or "",
        "profile_url": botfather_api.profile_url(name),
    }


def list_bots(status="pending", q="", limit=50, offset=0):
    """Очередь/список ботов для модерации. -> dict с entries/total/counts."""
    try:
        limit = max(1, min(200, int(limit or 50)))
        offset = max(0, int(offset or 0))
    except Exception:
        limit, offset = 50, 0
    want = str(status or "").strip().lower()
    query = str(q or "").strip().lower()
    with botfather_api._bots_lock():
        bots = botfather_api._read_bots()
    counts = {st: 0 for st in BOT_MOD_STATUSES}
    entries = []
    for name in sorted(bots):
        rec = bots.get(name) or {}
        st = bot_moderation_status(rec)
        counts[st] = counts.get(st, 0) + 1
        if want and want != "all" and st != want:
            continue
        if query:
            hay = " ".join((name, str(rec.get("owner") or ""),
                            str(rec.get("display_name") or rec.get("displayName") or ""),
                            str(rec.get("description") or ""))).lower()
            if query not in hay:
                continue
        entries.append(_entry(name, rec))
    # Свежие заявки — выше; остальные по имени.
    entries.sort(key=lambda e: (e["moderation_status"] != "pending",
                                _neg_ts(e["created"]), e["name"]))
    total = len(entries)
    return {
        "ok": True,
        "entries": entries[offset:offset + limit],
        "total": total,
        "counts": counts,
    }


def _neg_ts(raw):
    """Отрицательный timestamp для сортировки «новые сверху»."""
    s = str(raw or "").strip()
    if not s:
        return 0.0
    try:
        from datetime import datetime
        return -datetime.fromisoformat(s.replace("Z", "+00:00")).timestamp()
    except Exception:
        return 0.0


def get_bot(name):
    """Карточка бота для модератора. -> (entry, None) | (None, 'not_found')."""
    name = str(name or "").strip().lower()
    with botfather_api._bots_lock():
        rec = botfather_api._read_bots().get(name)
    if not rec:
        return None, "not_found"
    return _entry(name, rec), None


def _decide(actor, name, new_status, note=""):
    name = str(name or "").strip().lower()
    actor = str(actor or "")
    note = str(note or "").strip()
    with botfather_api._bots_lock():
        bots = botfather_api._read_bots()
        rec = bots.get(name)
        if not rec:
            return None, "not_found"
        cur = bot_moderation_status(rec)
        # approve — только из очереди pending; reject также снимает с
        # публикации уже одобренного бота (revoke без отдельного статуса).
        if new_status == "approved":
            if cur != "pending":
                return None, "bad_status"
        elif new_status == "rejected":
            if cur not in ("pending", "approved"):
                return None, "bad_status"
        else:
            return None, "bad_status"
        rec["moderation_status"] = new_status
        rec["moderation_note"] = note
        rec["reviewer"] = actor
        rec["reviewed_at"] = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())
        if new_status == "rejected":
            # Отклонённый бот не должен оставаться в публичном каталоге.
            rec["public"] = False
        bots[name] = rec
        botfather_api._write_bots(bots)
    submissions._log(actor, "bot_approve" if new_status == "approved" else "bot_reject",
                     item_id=name, note=note)
    return _entry(name, rec), None


def approve(actor, name, note=""):
    """Одобрить бота: pending -> approved."""
    return _decide(actor, name, "approved", note)


def reject(actor, name, note):
    """Отклонить/снять бота (причина обязательна): pending|approved -> rejected."""
    note = str(note or "").strip()
    if not note:
        return None, "note_required"
    return _decide(actor, name, "rejected", note)


def metrics():
    """Сводка модерации ботов + последние действия из журнала модерации."""
    data = list_bots(status="all", limit=1, offset=0)
    counts = data.get("counts") or {}
    log = submissions.log_list(limit=200, offset=0)
    recent = [e for e in (log.get("entries") or [])
              if str(e.get("action") or "").startswith("bot_")]
    return {
        "ok": True,
        "bots": {"total": sum(counts.values()), "by_status": counts},
        "pending": counts.get("pending", 0),
        "recent": recent[:20],
    }
