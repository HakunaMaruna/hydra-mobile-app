# Glassmorphism для UI Hydra (каталог ботов/мини-приложений)

Дата: 2026-12-23. Цель: «матовое стекло» на существующих поверхностях каталога, без изменения цветовой палитры (hue/брендинг/акценты не тронуты).

## Токены (только alpha изменён; базовые оттенки берутся из палитры)

| Токен | Light (`values/glass_tokens.xml`) | Night (`values-night/glass_tokens.xml`) | Что меняет |
|---|---|---|---|
| `hg_glass_surface` | `#B8FFFFFF` (alpha 0.72 от `hg_surface` #FFFFFF) | `#B81B1B1E` (alpha 0.72 от `hg_surface` #1B1B1E) | Поверхность «стекла» (solid в drawable). |
| `hg_glass_stroke` | `#80DEDEE2` (alpha 0.5 от `hg_outline` #DEDEE2) | `#8028282B` (alpha 0.5 от `hg_outline` #28282B) | Border alpha для рамки стекла. |
| `hg_glass_muted` | `#CC6E6F73` (alpha 0.8 от `hg_text_2` #6E6F73) | `#CCA7A8AC` (alpha 0.8 от `hg_text_2` #A7A8AC) | text-muted alpha (для текста на стеклянных поверхностях). |

Отсутствие настоящего blur в Android XML: blur невозможен на уровне `<shape>`; «стекло» реализовано как полупрозрачная поверхность (alpha) + тонкая рамка. Реальный blur (RenderScript/RenderEffect) не применялся.

## Новые drawable

- `bg_glass_sheet` — стеклянная карточка для диалогов (радиус 20dp, solid `hg_glass_surface`, stroke `hg_glass_stroke`).
- `bg_glass_search` — стеклянная версия `bg_input` (радиус `@dimen/hg_radius_sheet`), для поисковой строки ленты каталога.

## Где применено

- `activity_bots.xml`: поисковая строка ленты каталога → `@drawable/bg_glass_search`.
- `BotsActivity.openFilters()`: корневой `LinearLayout` диалога фильтров → `@drawable/bg_glass_sheet`.
- `CatalogDetailActivity.showReviewDialog()`: корневой `FrameLayout` диалога отзыва → `@drawable/bg_glass_sheet`.

## Не изменено

- Существующие цвета (`hg_*`, legacy-алиасы) не тронуты; новые токены добавлены отдельно.
- Цвета текста на остальных поверхностях не изменены (только добавлен токен `hg_glass_muted`).

## Проверка

- XML всех новых файлов промоутнут (валидный aapt-ресурс после сборки в CI).
- Скриншоты до/после (build-1768 → build-1771, эмулятор `hydra-light-1`):
  - `docs/screenshots/catalog/glass-search-before.png` / `glass-search-after.png` — поисковая строка ленты каталога.
  - `docs/screenshots/catalog/glass-filters-before.png` / `glass-filters-after.png` — диалог фильтров.
- CI: run `51296503931` (feat) и `51298661077` (docs) — success.
