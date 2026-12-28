"""Дефолтные аватары для пользователей без фото.

В AVATAR_DIR лежат 5 картинок (нарезаны из одной картинки). Новому
пользователю (и существующему пользователю без PHOTO) выдаётся случайный
дефолтный аватар в vCard, пока он не загрузит своё фото.
Клиент читает аватар из vCard-temp (XEP-0054), поэтому достаточно
PHOTO TYPE + PHOTO BINVAL через ejabberdctl.
"""
import base64
import os
import random
import threading

from hg_panel.core import DOMAIN, ej_result

AVATAR_DIR = "/opt/haligali/default-avatars"
_AVATAR_EXT = (".jpg", ".jpeg", ".png")
_avatar_lock = threading.Lock()
_avatar_pool = None


def _avatar_files():
    """Список файлов-аватаров (кэшируется; None — каталог ещё не читали)."""
    global _avatar_pool
    with _avatar_lock:
        if _avatar_pool is None:
            try:
                names = sorted(
                    n for n in os.listdir(AVATAR_DIR)
                    if not n.startswith(".") and n.lower().endswith(_AVATAR_EXT)
                )
            except OSError:
                names = []
            _avatar_pool = names
    return _avatar_pool


def has_avatar_photo(user, host=DOMAIN):
    """True, если в vCard пользователя уже есть непустой PHOTO BINVAL."""
    out, _err, code = ej_result(["get_vcard2", user, host, "PHOTO", "BINVAL"], timeout=10)
    return code == 0 and bool((out or "").strip())


def assign_default_avatar(user, host=DOMAIN):
    """Ставит случайный дефолтный аватар, только если фото ещё нет.

    Возвращает имя файла аватара или None (нет картинок / фото уже есть /
    ошибка ejabberdctl). Существующее фото никогда не перезаписывается.
    """
    user = str(user or "").strip().lower().split("@")[0]
    if not user:
        return None
    names = _avatar_files()
    if not names:
        return None
    try:
        if has_avatar_photo(user, host):
            return None
        name = random.choice(names)
        with open(os.path.join(AVATAR_DIR, name), "rb") as f:
            raw = f.read()
        if not raw:
            return None
        mime = "image/png" if name.lower().endswith(".png") else "image/jpeg"
        _out, _err, code = ej_result(["set_vcard2", user, host, "PHOTO", "TYPE", mime], timeout=10)
        if code != 0:
            return None
        b64 = base64.b64encode(raw).decode("ascii")
        _out, _err, code = ej_result(["set_vcard2", user, host, "PHOTO", "BINVAL", b64], timeout=15)
        if code != 0:
            return None
        return name
    except Exception:
        return None
