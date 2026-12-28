#!/usr/bin/env python3
"""Выдать дефолтный аватар всем пользователям без фото (одноразовый backfill).

Боты (имена из /opt/botfather/bots.json и заканчивающиеся на "bot")
пропускаются: им дефолтный человеческий аватар не нужен.
Скрипт идемпотентный: пользователям с уже установленным PHOTO ничего не меняется.
"""
import sys

sys.path.insert(0, "/opt/haligali-server-admin")
from hg_panel.core import DOMAIN, bots_load, registered_users  # noqa: E402
from hg_panel.default_avatars import assign_default_avatar, has_avatar_photo  # noqa: E402


def _bot_names():
    try:
        return {str(k).lower() for k in (bots_load() or {}).keys()}
    except Exception:
        return set()


def main():
    bots = _bot_names()
    assigned = []
    skipped = []
    for raw in registered_users() or []:
        user = str(raw).strip().lower().split("/")[0].split("@")[0]
        if not user:
            continue
        if user.endswith("bot") or user in bots:
            skipped.append((user, "bot"))
            continue
        if has_avatar_photo(user, DOMAIN):
            skipped.append((user, "has_photo"))
            continue
        picked = assign_default_avatar(user, DOMAIN)
        if picked:
            assigned.append((user, picked))
            print("assigned", user, picked)
        else:
            skipped.append((user, "failed"))
    print("---")
    print("assigned:", len(assigned))
    for u, p in skipped:
        print("skipped", u, p)


if __name__ == "__main__":
    main()
