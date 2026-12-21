#!/usr/bin/env python3
"""
Проверка контраста цветовых пар из ресурсов Android (HG Aurora).

Читает app/src/main/res/values/colors.xml и values-night/colors.xml,
вычисляет относительную яркость (WCAG 2.1) и коэффициент контраста для
заданных пар (текст на фоне). Выходит с кодом 1, если какая-то пара ниже
порога: текст < 4.5:1, крупный текст/иконки >= 18pt или >= 14pt bold < 3:1.

Использование:
    python3 tools/check_contrast.py            # все пары по умолчанию + отчёт
    python3 tools/check_contrast.py --strict   # falling back == 0 при любой ошибке
"""
import argparse
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
VALUES_LIGHT = ROOT / "app/src/main/res/values/colors.xml"
VALUES_DARK = ROOT / "app/src/main/res/values-night/colors.xml"

# Минимальный контраст WCAG 2.1 AA.
MIN_NORMAL = 4.5   # обычный текст (< 18pt / < 14pt bold)
MIN_LARGE = 3.0    # крупный текст (>= 18pt / >= 14pt bold) и иконки/UI


def parse_colors(path):
    """Вернуть dict name -> hex (без #) из colors.xml."""
    colors = {}
    if not path.exists():
        return colors
    text = path.read_text(encoding="utf-8")
    for m in re.finditer(
        r'<color\s+name="([^"]+)">\s*(#?[0-9A-Fa-f]{6,8})\s*</color>', text
    ):
        name, value = m.group(1), m.group(2).lstrip("#")
        if len(value) == 8:
            value = value[2:]  # отрезаем альфа-канал для расчёта яркости
        colors[name] = value.upper()
    return colors


def resolve(name, light, dark):
    """Взять значение токена (поддержка ссылок @color/XXX)."""
    value = light.get(name) or dark.get(name)
    if value is None and name.startswith("@color/"):
        value = light.get(name[7:]) or dark.get(name[7:])
    if value:
        value = value.lstrip("#")
        if len(value) == 8:
            value = value[2:]
    return value


def lum(hex6):
    r, g, b = (int(hex6[i : i + 2], 16) / 255.0 for i in (0, 2, 4))

    def f(c):
        return c / 12.92 if c <= 0.03928 else ((c + 0.055) / 1.055) ** 2.4

    return 0.2126 * f(r) + 0.7152 * f(g) + 0.0722 * f(b)


def contrast(a, b):
    l1, l2 = sorted([lum(a), lum(b)], reverse=True)
    return (l1 + 0.05) / (l2 + 0.05)


# Пары для проверки: (имя, цвет_передовая, цвет_фон, порог, тема).
# Если цвет — None, берётся по умолчанию для темы.
DEFAULT_PAIRS = [
    # Светлая тема.
    ("chats_text_primary на chats_bg (light)", "chats_text_primary", "chats_bg", MIN_NORMAL, "light"),
    ("chats_text_secondary на chats_bg (light)", "chats_text_secondary", "chats_bg", MIN_NORMAL, "light"),
    ("chats_text_muted на chats_bg (light)", "chats_text_muted", "chats_bg", MIN_NORMAL, "light"),
    ("hg_text на hg_bg (light)", "hg_text", "hg_bg", MIN_NORMAL, "light"),
    ("hg_text_2 на hg_bg (light)", "hg_text_2", "hg_bg", MIN_NORMAL, "light"),
    ("hg_text_3 на hg_bg (light)", "hg_text_3", "hg_bg", MIN_LARGE, "light"),
    ("hg_primary как текст на hg_surface (light)", "hg_primary", "hg_surface", MIN_NORMAL, "light"),
    ("hg_island_content на hg_island_surface (light)", "hg_island_content", "hg_island_surface", MIN_NORMAL, "light"),
    ("hg_island_content на chats_bg (light)", "hg_island_content", "chats_bg", MIN_NORMAL, "light"),
    # Тёмная тема.
    ("chats_text_primary на chats_bg (night)", "chats_text_primary", "chats_bg", MIN_NORMAL, "night"),
    ("chats_text_secondary на chats_bg (night)", "chats_text_secondary", "chats_bg", MIN_NORMAL, "night"),
    ("chats_text_muted на chats_bg (night)", "chats_text_muted", "chats_bg", MIN_NORMAL, "night"),
    ("hg_text на hg_bg (night)", "hg_text", "hg_bg", MIN_NORMAL, "night"),
    ("hg_text_2 на hg_bg (night)", "hg_text_2", "hg_bg", MIN_NORMAL, "night"),
    ("hg_text_3 на hg_bg (night)", "hg_text_3", "hg_bg", MIN_LARGE, "night"),
]


def main():
    ap = argparse.ArgumentParser(description="Проверка контраста цветовых пар HG Aurora.")
    ap.add_argument("--strict", action="store_true", help="код 1 при любой отсутствующей паре")
    args = ap.parse_args()

    light = parse_colors(VALUES_LIGHT)
    dark = parse_colors(VALUES_DARK)

    # Добавляем/theme-aware токены островков, если они ещё не определены (baseline).
    light.setdefault("hg_island_surface", "121214")
    light.setdefault("hg_island_content", "F3F3F4")
    dark.setdefault("hg_island_surface", "2A2A2D")
    dark.setdefault("hg_island_content", "F3F3F4")

    failures = 0
    checked = 0
    print(f"{'пара':<52} {'контраст':>9}  {'порог':>6}  {'статус':<7}  (light/{dark})")
    print("-" * 90)

    for name, fg, bg, threshold, theme in DEFAULT_PAIRS:
        fg_val = resolve(fg, light if theme == "light" else dark, dark if theme == "light" else light)
        bg_val = resolve(bg, light if theme == "light" else dark, dark if theme == "light" else light)
        if not fg_val or not bg_val:
            print(f"{name:<52} {'-':>9}  {threshold:>6}  {'MISSING':<7}  (цвет не найден)")
            failures += 1
            continue
        c = contrast(fg_val, bg_val)
        checked += 1
        status = "OK" if c >= threshold else "FAIL"
        if c < threshold:
            failures += 1
        print(f"{name:<52} {c:>8.2f}  {threshold:>6}  {status:<7}  #{fg_val} на #{bg_val}")

    print("-" * 90)
    print(f"Проверено пар: {checked}, не прошло: {failures}")
    if failures:
        print("РЕЗУЛЬТАТ: ЕСТЬ НАРУШЕНИЯ контраста (см. выше).")
        return 1
    print("РЕЗУЛЬТАТ: все пары проходят WCAG AA.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
