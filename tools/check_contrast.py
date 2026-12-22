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
    """Вернуть dict name -> raw value (#AARRGGBB or #RRGGBB or @color/...)."""
    colors = {}
    if not path.exists():
        return colors
    text = path.read_text(encoding="utf-8")
    for m in re.finditer(
        r'<color\s+name="([^"]+)">\s*(#[0-9A-Fa-f]{6,8}|@color/[A-Za-z0-9_]+)\s*</color>',
        text,
    ):
        colors[m.group(1)] = m.group(2).strip()
    return colors


def resolve(name, light, dark, _seen=None):
    """Взять hex (RRGGBB) токена; рекурсивно разворачивает @color/ ссылки."""
    if _seen is None:
        _seen = set()
    if not name or name in _seen:
        return None
    _seen.add(name)
    ref = name[7:] if name.startswith("@color/") else name
    value = light.get(ref)
    if value is None:
        value = dark.get(ref)
    if value is None:
        return None
    if value.startswith("@color/"):
        return resolve(value, light, dark, _seen)
    value = value.lstrip("#")
    if len(value) == 8:
        value = value[2:]  # отрезаем альфа-канал для расчёта яркости
    if len(value) != 6:
        return None
    return value.upper()


def lum(hex6):
    r, g, b = (int(hex6[i : i + 2], 16) / 255.0 for i in (0, 2, 4))

    def f(c):
        return c / 12.92 if c <= 0.03928 else ((c + 0.055) / 1.055) ** 2.4

    return 0.2126 * f(r) + 0.7152 * f(g) + 0.0722 * f(b)


def contrast(a, b):
    l1, l2 = sorted([lum(a), lum(b)], reverse=True)
    return (l1 + 0.05) / (l2 + 0.05)


# Пары для проверки: (имя, цвет_передний, цвет_фон, порог, тема).
DEFAULT_PAIRS = [
    # Светлая тема.
    ("chats_text_primary на chats_bg (light)", "chats_text_primary", "chats_bg", MIN_NORMAL, "light"),
    ("chats_text_secondary на chats_bg (light)", "chats_text_secondary", "chats_bg", MIN_NORMAL, "light"),
    ("chats_text_muted на chats_bg (light)", "chats_text_muted", "chats_bg", MIN_NORMAL, "light"),
    ("hg_text на hg_bg (light)", "hg_text", "hg_bg", MIN_NORMAL, "light"),
    ("hg_text_2 на hg_bg (light)", "hg_text_2", "hg_bg", MIN_NORMAL, "light"),
    ("hg_text_3 на hg_bg (light)", "hg_text_3", "hg_bg", MIN_LARGE, "light"),
    ("hg_primary_text на hg_surface (light)", "hg_primary_text", "hg_surface", MIN_NORMAL, "light"),
    ("hg_primary_text на hg_bg (light)", "hg_primary_text", "hg_bg", MIN_NORMAL, "light"),
    ("hg_primary_text на hg_primary_container (light)", "hg_primary_text", "hg_primary_container", MIN_NORMAL, "light"),
    ("hg_bubble_in_text на hg_bubble_in (light)", "hg_bubble_in_text", "hg_bubble_in", MIN_NORMAL, "light"),
    ("hg_bubble_in_meta на hg_bubble_in (light)", "hg_bubble_in_meta", "hg_bubble_in", MIN_NORMAL, "light"),
    ("hg_bubble_in_text на hg_quote_in (light)", "hg_bubble_in_text", "hg_quote_in", MIN_NORMAL, "light"),
    ("hg_bubble_in_meta на hg_quote_in (light)", "hg_bubble_in_meta", "hg_quote_in", MIN_NORMAL, "light"),
    ("hg_primary_text на hg_bubble_in (light)", "hg_primary_text", "hg_bubble_in", MIN_NORMAL, "light"),
    ("hg_bubble_out_text на hg_bubble_out (light)", "hg_bubble_out_text", "hg_bubble_out", MIN_NORMAL, "light"),
    ("hg_meta_on_primary на hg_bubble_out (light)", "hg_meta_on_primary", "hg_bubble_out", MIN_NORMAL, "light"),
    ("hg_on_primary на hg_primary (light)", "hg_on_primary", "hg_primary", MIN_NORMAL, "light"),
    ("hg_tick_read на hg_bubble_in (light)", "hg_tick_read", "hg_bubble_in", MIN_LARGE, "light"),
    ("hg_danger_text на hg_bubble_in (light)", "hg_danger_text", "hg_bubble_in", MIN_NORMAL, "light"),
    ("chats_text_primary на glass_mid (light)", "chats_text_primary", "chats_island_glass_mid", MIN_NORMAL, "light"),
    ("chats_text_secondary на glass_mid (light)", "chats_text_secondary", "chats_island_glass_mid", MIN_NORMAL, "light"),
    # Тёмная тема.
    ("chats_text_primary на chats_bg (night)", "chats_text_primary", "chats_bg", MIN_NORMAL, "night"),
    ("chats_text_secondary на chats_bg (night)", "chats_text_secondary", "chats_bg", MIN_NORMAL, "night"),
    ("chats_text_muted на chats_bg (night)", "chats_text_muted", "chats_bg", MIN_NORMAL, "night"),
    ("hg_text на hg_bg (night)", "hg_text", "hg_bg", MIN_NORMAL, "night"),
    ("hg_text_2 на hg_bg (night)", "hg_text_2", "hg_bg", MIN_NORMAL, "night"),
    ("hg_text_3 на hg_bg (night)", "hg_text_3", "hg_bg", MIN_LARGE, "night"),
    ("hg_bubble_in_text на hg_bubble_in (night)", "hg_bubble_in_text", "hg_bubble_in", MIN_NORMAL, "night"),
    ("hg_bubble_in_meta на hg_bubble_in (night)", "hg_bubble_in_meta", "hg_bubble_in", MIN_NORMAL, "night"),
    ("hg_bubble_in_text на hg_quote_in (night)", "hg_bubble_in_text", "hg_quote_in", MIN_NORMAL, "night"),
    ("hg_bubble_in_meta на hg_quote_in (night)", "hg_bubble_in_meta", "hg_quote_in", MIN_NORMAL, "night"),
    ("hg_primary_text на hg_bubble_in (night)", "hg_primary_text", "hg_bubble_in", MIN_NORMAL, "night"),
    ("hg_bubble_out_text на hg_bubble_out (night)", "hg_bubble_out_text", "hg_bubble_out", MIN_NORMAL, "night"),
    ("hg_meta_on_primary на hg_bubble_out (night)", "hg_meta_on_primary", "hg_bubble_out", MIN_NORMAL, "night"),
    ("hg_on_primary на hg_primary (night)", "hg_on_primary", "hg_primary", MIN_NORMAL, "night"),
    ("hg_tick_read на hg_bubble_in (night)", "hg_tick_read", "hg_bubble_in", MIN_LARGE, "night"),
    ("hg_danger_text на hg_bubble_in (night)", "hg_danger_text", "hg_bubble_in", MIN_NORMAL, "night"),
    ("chats_text_primary на glass_mid (night)", "chats_text_primary", "chats_island_glass_mid", MIN_NORMAL, "night"),
    ("chats_text_secondary на glass_mid (night)", "chats_text_secondary", "chats_island_glass_mid", MIN_NORMAL, "night"),
]


def main():
    ap = argparse.ArgumentParser(description="Проверка контраста цветовых пар HG Aurora.")
    ap.add_argument("--strict", action="store_true", help="код 1 при любой отсутствующей паре")
    args = ap.parse_args()

    light = parse_colors(VALUES_LIGHT)
    dark = parse_colors(VALUES_DARK)

    failures = 0
    checked = 0
    print(f"{'пара':<52} {'контраст':>9}  {'порог':>6}  статус")
    print("-" * 92)

    for name, fg, bg, threshold, theme in DEFAULT_PAIRS:
        theme_map = light if theme == "light" else dark
        other = dark if theme == "light" else light
        fg_val = resolve(fg, theme_map, other)
        bg_val = resolve(bg, theme_map, other)
        if not fg_val or not bg_val:
            print(f"{name:<52} {'-':>9}  {threshold:>6}  MISSING  ({fg}={fg_val} {bg}={bg_val})")
            failures += 1
            continue
        c = contrast(fg_val, bg_val)
        checked += 1
        status = "OK" if c >= threshold else "FAIL"
        if c < threshold:
            failures += 1
        print(f"{name:<52} {c:>8.2f}  {threshold:>6}  {status:<7}  #{fg_val} на #{bg_val}")

    print("-" * 92)
    print(f"Проверено пар: {checked}, не прошло: {failures}")
    if failures:
        print("РЕЗУЛЬТАТ: ЕСТЬ НАРУШЕНИЯ контраста (см. выше).")
        return 1
    print("РЕЗУЛЬТАТ: все пары проходят WCAG AA.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
