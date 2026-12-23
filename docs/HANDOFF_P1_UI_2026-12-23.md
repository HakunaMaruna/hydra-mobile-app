# Handoff — P1 UI-аудит (типошкала, каталог, пустые состояния, движение)

Дата: 23.12.2026 · Ветка: `design/p1-aurora-pass` · База: `main` (`eaca4c95`)
Аудит и план: `docs/ui-visual-audit.md` (P0 закрыт ранее, merge `e3f5dbe8`).

## Что сделано в P1

### P1-3. Каталог стал тема-зависимым
- `values/catalog_dark.xml` (только тёмный) → `values/catalog.xml` (light) +
  `values-night/catalog.xml` (dark). Палитра `hg_cat_*` опирается на общие токены `hg_*`,
  поэтому в светлой теме исчез «чёрный модуль».
- Добавлен токен «текст на акценте» `hg_cat_on_link` (light `#FFFFFF`, night `#0C1A12`) —
  текст на активном чипе/акцентных кнопках больше не берётся из фона.
- Бейджи («БОТ»/«ПРИЛОЖЕНИЕ»/«НОВЫЙ») — светлая заливка + константный тёмный текст
  `hg_cat_on_badge` в обеих темах.
- Акцент каталога — брендовый зелёный (`hg_cat_link`), не голубой.
- Затронуто: `activity_bots.xml`, `activity_my_mini_apps.xml`, `item_bot_catalog.xml`,
  `bg_badge_new.xml`, `bg_cat_chip_active.xml`, `BotsActivity.java`, `MyMiniAppsActivity.kt`.
- Проверить: light-текст на акцентных заливках читается; понять, что `CatalogSearchActivity`
  (`activity_catalog_search.xml`) не использует `hg_cat_*` и остаётся на общих токенах.

### P1-1. Типошкала внедрена массово
- Шкала `TextAppearance.HG.*` (`values/styles.xml`) расширена: `Display, H1, H2, Title,
  BodyLarge, Body, BodyStrong, BodySmall, Label, Caption, CaptionStrong, Micro, Time`.
- Скриптовая миграция точных совпадений (размер + начертание) по всем `layout/*.xml`:
  **~593 из 710** литеральных `android:textSize` заменены на `textAppearance`,
  **103 из 108** layout'ов используют шкалу.
- Осталось 117 литералов вне шкалы (14/17/19/20/26sp и т.п.) — это либо нестандартные
  размеры, либо italic. Миграция инкрементальная, довести в P2.

### P1-4. Единые пустые состояния
- Новый переиспользуемый компонент `layout/include_empty_state.xml`: иконка + заголовок +
  подсказка + опциональное действие (скрыт по умолчанию).
- Применён на: список чатов (`activity_chats.xml`, с действием «Начать новый чат»),
  «Избранное» (`activity_favorites.xml`, иконка-звёздочка), «Загрузки»
  (`dialog_downloads.xml`), глобальный поиск (`activity_global_search.xml`).
- Логика обновлена в `ChatsActivity`, `FavoritesActivity`, `GlobalSearchActivity`.

### P1-5. Движение
- Ripple на тапах: новый токен `hg_ripple` (light/night) + `drawable/bg_tab_ripple.xml`;
  применён на вкладки нижнего острова (`island.xml`) и чипсы/табы в коде.
- Cross-fade контента при смене фильтра чатов и вкладок поиска (`crossFadeList()`).
- Переключение основных вкладок уже шло через cross-fade (`hg_tab_enter/exit`, `BottomIsland`).
- Бесконечная «тряска» виджетов — только в режиме редактирования и с уважением к
  `ValueAnimator.areAnimatorsEnabled()` (`MiniAppWidgets.kt`); менять не нужно.

## Что осознанно отложено

- **P1-2 (единая навигация-хост)** — крупный рефакторинг, вынесен в ADR:
  `docs/adr/0001-navigation-host.md` (обоснование + критерии приёмки).
- **Единая гарнитура (inter vs rubik)** — миграция шрифтов отдельной задачей (P2);
  не трогали, чтобы не ломать метрики текущих экранов.
- **Остаток типошкалы (117 литералов)** — P2, инкрементально экранами.

## Проверка

- Сборка — только GitHub Actions (`hydra-apks-<versionCode>`), локально APK не собирать.
- Эмулятор `hydra-light-1` (1 шт., `/usr/local/bin/hydra-emu.sh`), APK из artifact.
- Чек-лист: каталог в light+noir; light-текст на акцентных кнопках; пустые состояния на
  «Избранном»/«Загрузках»/поиске/списке чатов; ripple на острове и чипсах; cross-fade при
  смене вкладок/фильтров; шрифт 1.0/1.15/1.3 без клиппинга.

## Файлы

- Токены/стили: `values/colors.xml`, `values-night/colors.xml`, `values/styles.xml`,
  `values/catalog.xml`, `values-night/catalog.xml`.
- Drawable: `bg_tab_ripple.xml`, `bg_badge_new.xml`, `bg_cat_chip_active.xml`.
- Layout: `include_empty_state.xml`, `island.xml`, `activity_chats.xml`,
  `activity_favorites.xml`, `dialog_downloads.xml`, `activity_global_search.xml`,
  каталог (`activity_bots.xml`, `activity_my_mini_apps.xml`, `item_bot_catalog.xml`) + ~100
  layout'ов с миграцией типошкалы.
- Код: `ChatsActivity.java`, `FavoritesActivity.java`, `GlobalSearchActivity.java`,
  `BotsActivity.java`, `MyMiniAppsActivity.kt`.
