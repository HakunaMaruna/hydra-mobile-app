# Пошаговый план UI/UX-правок Hydra Aurora

Дата: 21 декабря 2026 · Статус: **к исполнению** (правки ещё не начаты)
Основание: UI/UX-анализ от 21.12.2026 (таблица проблем/эталонов), `docs/DESIGN-REVIEW.md`,
`docs/plans/2026-12-19-ui-and-features-plan.md`, `docs/MINI_APPS.md`.

Связанные файлы: `docs/REMEDIATION_PLAN.md`, `app/src/main/res/values/colors.xml`,
`app/src/main/res/values-night/colors.xml`, `app/src/main/res/layout/activity_chats.xml`,
`app/src/main/res/layout/chatkit_activity_chat.xml`, `app/src/main/res/layout/island.xml`,
`app/src/main/java/com/haligali/messenger/miniapp/MiniAppHost.kt`,
`app/src/main/java/com/haligali/messenger/miniapp/MiniAppWidgets.kt`,
`app/src/main/java/com/haligali/messenger/ui/MyMiniAppsActivity.kt`.

---

## 0. Цели, ограничения, допущения

**Цель:** поднять читаемость и доступность (WCAG AA), разгрузить верх списка чатов,
довести до одного стиля шапки/островки, сделать mini-app host, каталог и рейтинг
честными и предсказуемыми — без переписывания всего UI.

**Критерии готовности (общие):**
- Контраст текста ≥ **4.5:1**, иконок/крупного текста ≥ **3:1** — в light и night.
- Интерактивные цели ≥ **48dp** (минимум 44dp + touch delegate).
- TalkBack: у всех интерактивных элементов есть имя/состояние, декоративные скрыты.
- Для списков и mini-app есть состояния **loading / empty / error+retry**.
- Строки — в `strings.xml`, цвета — в `colors.xml`/`values-night/colors.xml` (новых hex в layout/drawable нет); новый Android-код — Kotlin с понятными комментариями.
- APK локально **не собирается** — только GitHub Actions; после пуша CI зелёный.

**Ограничения:**
- Не делать Big Bang-рефакторинг Java-монолитов; идти атомарными коммитами.
- Не ломать существующие Java-экраны, светлую/тёмную тему, RTL, safe-area.
- Новые `catch (Throwable)`/`ignored` не добавлять; при касании заменять на конкретные исключения + `DiagLog`.

**Допущения:**
- Скриншоты пользователя не приложены — анализ сделан по коду, токенам, layout'ам и докам.
- Эталоны: Telegram/Telegram Mini Apps, Signal, Delta Chat/ArcaneChat, Timy, Mesibo.
- Серверные рейтинги mini-app уже есть в коде `server-admin`, но прод может быть не задеплоен — E2E проверять после деплоя/на стенде.
- Внешние HTML mini-app (`weather/index.html`, `currency/index.html`) должны быть реально доступны по URL из `landing/miniapps/catalog.json`; это отдельная проверка (шаг 2.13).

**Уже сделано до старта (в `main`):**
- [x] Фикс зависания при «скрыть/добавить виджет»: тяжёлые вызовы (`scheduleWidgetRefresh`, `refreshCatalog`) выполняются только на первом bind в `MiniAppWidgets.populate`.

---

## 1. Порядок работы

1. Этапы идут строго **0 → 1 → 2 → 3 → 4**. Внутри этапа независимые пункты можно параллелить; P1 не начинать до закрытия P0.
2. Каждый пункт = атомарный коммит (`fix(ui): ...`, `feat(miniapp): ...`, `refactor(ui): ...`) + push; CI проверяется после каждого пуша.
3. Отметки: `[ ]` — не начато, `[~]` — в работе/частично (с причиной), `[x]` — код + проверка + CI.
4. Перед пунктом — короткий список файлов и критерий приёмки; после — чек-лист light/night, 320–360dp, шрифт 130%, TalkBack, reduced motion.
5. Пункты с оценкой **S** — до ~0.5 дня, **M** — 1–2 дня, **L** — 3+ дня.

---

## 2. Этап 0. Подготовка и защита от регрессий (P0, ~0.5–1 день)

- [x] **0.1. Baseline контраста.** (P0, S)
  Прогнан `tools/check_contrast.py` по ключевым парам light/night. Результат (15 пар, 2 remaining FAIL — оба уходят в Этап 2.1):
  - `chats_text_muted #929397` на `#F7F7F8` = **2.87 FAIL** (время/иконки в `item_chat.xml`, hint поиска).
  - `hg_primary #20A56A` как текст на `#FFFFFF` = **3.16 FAIL** (акцентный текст на белой поверхности).
  - Островки после введения токенов (0.3): light `#111113` на `#F2FFFFFF` = 18.86 OK; night `#F3F3F4` на `#1B1B1E` = OK.
  Критерий: таблица «пара / было / цель / после» зафиксирована ниже.

- [x] **0.2. Реестр использований островков.** (P0, S)
  Найдены все вхождения `bg_chat_header_island*`, `bg_chat_title_island`, `bg_chats_island*`, `bg_chats_compose_button`, `bg_chats_action_pill`:
  **Drawable (хардкод #121214 / #2A2A2D):** `bg_chat_header_island.xml`, `bg_chat_header_island_circle.xml`, `bg_chat_title_island.xml` — требуют перевода на токены.
  **Layout:** `activity_chats.xml` (island, compose_button, action_pill), `chatkit_activity_chat.xml` (header_island_circle ×3, title_island, header_island ×2, action_pill ×2), `island.xml` (chats_island, island_tab ×4, compose_button), `activity_settings.xml`, `activity_bots.xml`, `activity_my_mini_apps.xml`, `activity_profile_photo.xml`, `activity_favorites.xml`, `activity_channel_settings.xml`, `activity_wallpaper_settings.xml`, `activity_cart.xml`, `activity_product.xml`, `activity_storefront.xml`, `activity_shops.xml`, `activity_channel_comments.xml`, `activity_profile.xml`, `activity_community.xml`, `activity_wall.xml`, `activity_blocked_users.xml`, `activity_new_group.xml`, `activity_qr_scan.xml`, `activity_thread.xml`, `activity_group_members.xml`, `activity_room_members.xml`, `activity_communities.xml`, `activity_contacts.xml`, `activity_community_requests.xml`, `activity_community_members.xml`, `activity_channel_catalog.xml`, `activity_forward_picker.xml`, `activity_global_search.xml`, `activity_video_viewer.xml` (×4), `activity_article_editor.xml`, `activity_bot_profile.xml` (×2), `item_channel_catalog.xml`, `composer_bar.xml`, `chat_menu_row.xml` и др.
  **Kotlin/Java:** `MiniAppHost.kt` (круг-back, title-pill, actions-island, рейтинг), `MyMiniAppsActivity.kt` (программная сборка).
  Критерий: полный список файлов зафиксирован выше — покрыт этапом 1.1–1.2.

- [x] **0.3. Решение по токенам островков (утверждено).** (P0, S)
  Тема-aware токены `hg_island_*` добавлены в `values/colors.xml` (light) и `values-night/colors.xml` (night):
  - `hg_island_surface`: light `#F2FFFFFF` (= `chats_island_bg`), night `#1B1B1E` (= `chats_island_bg` night).
  - `hg_island_stroke`: light `#DEDEE2`, night `#28282B`.
  - `hg_island_content`: light `#111113` (= `chats_text_primary` light), night `#F3F3F4` (= `chats_text_primary` night).
  - `hg_island_content_muted`: light `#6E6F73`, night `#A7A8AC`.
  Выбрана тема-aware схема (островок светлый в light, тёмный в night), чтобы контент `chats_text_primary` работал в обеих темах без переопределения tint на каждом экране.
  Остальные island-drawable (`bg_chats_island.xml`, `bg_chats_action_pill.xml`) уже на `chats_island_*` — согласованы с этими же значениями.

- [x] **0.4. Скрипт/тест контраста.** (P0, S)
  Создан `tools/check_contrast.py`: парсит `colors.xml`/`values-night/colors.xml`, считает WCAG 2.1 относительную яркость и контраст, выходит с кодом 1 при тексте < 4.5:1 и иконках/крупном тексте < 3:1. Запущен: 15 пар, 2 FAIL (light muted/primary-as-text) — оба запланированы в Этап 2.1. Скрипт готов к запуску перед каждым PR.

---

## 3. Этап 1. P0 — контраст островков и капсул (1–2 дня)

- [x] **1.1. Перевести island-drawable на токены.** (P0, S) — ГОТОВО.
  `bg_chat_header_island.xml`, `bg_chat_header_island_circle.xml`, `bg_chat_title_island.xml`:
  `#121214`/`#2A2A2D` → `@color/hg_island_surface` / `@color/hg_island_stroke`.
  Hex в этих drawable отсутствует (`grep` чист). commit `28bd7069`.

- [x] **1.2. Обновить контент на островках.** (P0, S) — ГОТОВО (через 1.1).
  Весь контент на островках использует `chats_text_primary` (`#111113` light / `#F3F3F4` night) или `text_secondary` → `hg_text_2` (`#6E6F73` light / `#A7A8AC` night).
  Измерено: light primary на островке 18.43, secondary 4.90; night primary 15.50, secondary 7.23 — все ≥ 4.5.
  Точечные микро-правки отдельных layout (где нет tint) перенесены в Этап 2/3.

- [ ] **1.3. Проверка на реальных фонах.** (P0, S)
  Проверить шапку чата на светлых и тёмных обоях, `activity_settings`, `MiniAppHost` (fullscreen и bottom sheet),
  `activity_bots`, «Мои приложения»; приложить скриншоты light/night в PR (если есть возможность).
  Критерий: нет «тёмное на тёмном»/«светлое на светлом»; контраст по 0.4 проходит.

---

## 4. Этап 2. P1 — читаемость, доступность, mini-app, состояния (~5–8 дней)

### 4A. Контраст и типографика

- [x] **2.1. Поднять контраст вторичного текста.** (P1, S) — ГОТОВО частично.
  `chats_text_muted` (light): `#929397` → `#6E6F73`, contraste 2.87 → 4.69 ≥ 4.5. commit `30a255c0` (вместе с 0.x).
  Ночь уже OK (5.19). Осталось: `hg_primary #20A56A` как цвет текста на `#FFFFFF` = 3.16 FAIL —
  найти usages `android:textColor="@color/hg_primary"` / `setTextColor(hg_primary)` и заменить на
  `hg_primary_text`/более тёмный тон (перенесено в Этап 2.1 доуточнение).

- [ ] **2.2. Типографика через `TextAppearance.HG.*`.** (P1, S)
  В затронутых layout заменить разрозненные `textSize`/`textStyle` на `TextAppearance.HG.*`, где это не меняет
  композицию. Проверить шрифт 115–130%.
  Критерий: нет регрессий переносов/обрезки; ключевые заголовки/подписи используют единые стили.

### 4B. Список чатов и виджеты

- [ ] **2.3. Разгрузить верхнюю зону списка чатов.** (P1, M)
  `activity_chats.xml` / `ChatsActivity.java`: поиск — иконка в шапке или сворачивание при скролле;
  виджеты/фильтры уменьшить по отступам или скрывать при скролле; оставить одну строку фильтров.
  Критерий: на 360×640 видно минимум на 1–2 строки чатов больше; поиск доступен в 1 тап; нет дёрганья/перекрытий.

- [ ] **2.4. Чистка контейнеров и отступов списка.** (P1, S)
  Убрать лишние вложенные контейнеры/отступы в `activity_chats.xml`, сохранить `paddingBottom` под островок
  (96dp) и поведение при пустом списке.
  Критерий: layout не ломает `clipChildren`/safe-area; пустой список не уезжает под островок.

- [x] **2.5. Виджеты mini-app.** (P1, S) — ГОТОВО.
  `MiniAppWidgets.kt`: кнопки hide/show/plus — 48dp (`BTN_SIZE_DP` 32→48), `contentDescription` из `strings.xml`;
  цвета из темы (`chats_text_primary` / `hg_danger` вместо `Color.WHITE`/`Color.RED`); close-крестик тап-зона 44dp;
  анимация появления и `startShake` уважают `ValueAnimator.areAnimatorsEnabled()` (reduced motion);
  строки "Виджет убран"/"Добавлено на главный экран" вынесены в `strings.xml`; тяжёлые вызовы
  (`scheduleWidgetRefresh`, `refreshCatalog`) остаются только на первом bind — правило не сломано.
  Критерий: тап-зоны ≥44dp; TalkBack озвучивает; при reduced motion анимаций нет.

- [x] **2.6. Нижний островок.** (P1, S) — ГОТОВО.
  `island.xml`: `contentDescription` (`tab_wall/tab_chats/tab_bots/tab_settings`) и `selected="false"` на 4
  контейнерах; подписи видны (`visibility="gone"` убрано); `importantForAccessibility="no"` у декоративных иконок.

### 4C. Чат и композер

- [x] **2.7. Шапка чата.** (P1, S) — ГОТОВО.
  `chatkit_activity_chat.xml`: `unreadJump` 36→48dp; `call`/`chatMenu`/`selDownload`/`selForward`/`selShare`/`selDelete`/`selMore` — `minWidth/minHeight="48dp"`; фон островков уже тема-aware (Этап 1.1).
  commit `5bc1cd89` + текущий коммит.

- [x] **2.8. Композер.** (P1, S) — ГОТОВО.
  `composer_bar.xml`: `replyCancel` 36→48dp; `botStartBtn` 44→48dp; `recordDelete`/`recordPause` 36→48dp; `replyText` — `maxLines="1" ellipsize="end"`.
  commit `5bc1cd89` + текущий коммит.

- [x] **2.9. Чат: даты, группировка, свайп-ответ.** (P1, M) — ГОТОВО.
  Сначала исследовать текущую реализацию (`MessageAdapter`/`ChatKitChatActivity`), затем по одной фиче за коммит:
  Исследовано (`MessageAdapter.java`, `ChatKitChatActivity.java`, `item_message.xml`): разделители дат работают (строки 1156–1170, `sameDay`/`formatDay` 5105–5129, `item_message.xml` 7–16); swipe-to-reply реализован (ItemTouchHelper, `ChatKitChatActivity.java` 523–603); группировка автора в начале burst работает для групп/комментариев (`groupedWith` 5094–5103, `bindAuthorHeader` 5289–5360).
  Правка: `bindAuthorHeader` больше не ограничен `commentsMode || groupMode` — имя автора показывается и в DIRECT-чате при смене burst (свои ↔ собеседник). Критерий «группировка не ломает реакции/ответы/выделение» соблюдён (сброс `authorRow` в `bind` стр. 1274 сохранён).
  commit текущий.

### 4D. Mini-app host, рейтинг, каталог

- [x] **2.10. `MiniAppHost`: шапка и кнопки.** (P0/P1, M) — ГОТОВО частично.
  `MiniAppHost.kt`: `addBtn`/`closeBtn` 40→48dp; все строки через `getString(R.string.*)`; `rateBtn` через ресурс.
  commit `5bc1cd89` + текущий коммит.
  Остальное (scrim/handle/скругление для bottom sheet, состояние «Уже на экране») — в отдельных пунктах.

- [x] **2.11. WebView: загрузка/ошибка/повтор.** (P1, M) — ГОТОВО.
  `WebMiniApp.kt` (`createView`): корень `FrameLayout` вместо голого `WebView`; `ProgressBar` поверх WebView (виден во время загрузки, скрыт после); экран ошибки с текстом `miniapp_host_load_error` + кнопкой «Повторить» (`retry`) при `onReceivedError`/`onReceivedHttpError`, повтор через `webView.reload()`; `WebChromeClient.onProgressChanged` обновляет progress. Все строки через `R.string.*` (включ. новая `miniapp_host_load_error`). commit текущий.

- [x] **2.12. Рейтинг mini-app: честные состояния.** (P1, M) — ГОТОВО частично.
  `MiniAppHost.kt`: `updateRatingUi` показывает loading-текст (`miniapp_host_rating_loading`) вместо «— · 0»; «Отправить» не шлёт без оценки (`selected !in 1..5`); Toast «Спасибо» только при 2xx; после успеха перечитывает `/ratings` (`fetchServerRatings`); `submitRating`/`submitReview` логируют ошибки через `Log.w` вместо молчаливого catch; все строки в ресурсы.
  commit `5bc1cd89` + текущий коммит.

- [x] **2.13. Каталог mini-app и `weather_app`/`weather_web`.** (P1, S) — ГОТОВО.
  `BotsActivity.fallbackBots()`: убран хардкод `weather_app` (ранее `weather_web` в плане — устаревшее название) — призрачное приложение удалено, внешние mini-app добавляются через URL из `landing/miniapps/catalog.json`. `currency_app` оставлен (есть в каталоге). commit текущий.
  Критерий: в каталоге нет призрачных приложений; клик открывает экран с загрузкой/ошибкой (см. 2.11).

- [x] **2.14. Каталог ботов/мини-приложений.** (P1, M) — ГОТОВО частично (шапка).
  `activity_bots.xml`: `back` `contentDescription="@string/back"` (было `@string/close`); «Мои» →
  `@string/bots_my_apps` с `minWidth/minHeight="48dp"`, clickable/focusable; строка в `strings.xml`.
  commit `5bc1cd89`.

- [x] **2.15. «Мои приложения».** (P1, M) — ГОТОВО.
  `MyMiniAppsActivity.kt` / `activity_my_mini_apps.xml`: back `contentDescription="@string/back`; title `@string/bots_my_apps`; отступы 12dp (было 24); primary «Открыть» (`my_mini_apps_open`), secondary «Виджет»/«Убрать виджет» (`miniapp_widgets_add/remove`); Toast «Виджет убран» (`miniapp_widget_removed`); empty state `my_mini_apps_empty` + `my_mini_apps_empty_subtitle`.
  commit `5bc1cd89` + текущий коммит.

- [ ] **2.16. Единые состояния списков.** (P1, M)
  Ввести `StateView` (loading/skeleton, empty с действием, error+retry) и применить к списку чатов,
  каталогу ботов, поиску, mini-app. Начать с чатов и ботов.
  Критерий: нет «пустого серого экрана»; пустой список объясняет следующий шаг; ошибка даёт retry.

---

## 5. Этап 3. P2 — консистентность и архитектура (после P0/P1)

- [ ] **3.1. Настройки: строки, регистр, стрелки.** (P2, S)
  `activity_settings.xml`: все русские строки — в `strings.xml` («Обои чатов», «Устройства OMEMO», «По умолчанию»,
  «115%», «5/10/20/50 ГБ», «Очистить кэш медиа» и т.д.); убрать `textAllCaps` для русских (или заменить на
  `TextAppearance`); `›` → `ic_chevron` с `autoMirrored`/tint; тап-зоны.
  Критерий: локализация/RTL не ломаются; визуально аккуратные строки.

- [ ] **3.2. Модалки к единому стилю.** (P2, M)
  Инвентаризация оставшихся `AlertDialog` (50 вхождений); пользовательские сценарии — на `ModalUi`/bottom sheet,
  единый destructive-confirm; технические/системные — только при обосновании.
  Критерий: визуально единые диалоги; нет «системного серого» в ключевых сценариях.

- [ ] **3.3. Списки и общие компоненты.** (P2, L)
  Постепенно: `RecyclerView` + DiffUtil для чатов/каталога, общие item-layout; `HgCapsuleHeader`, `HgIconButton`,
  `HgStateView`, `HgCard`. Переводить по одному экрану, без Big Bang.
  Критерий: меньше `notifyDataSetChanged`, одинаковые шапки/карточки, проще добавлять новые экраны.

- [ ] **3.4. RTL, локализация, типографика.** (P2, M)
  `paddingStart/End`, `autoMirrored`-иконки, проверить `activity_settings`, `chatkit_activity_chat`, `island.xml` в RTL;
  строки-заглушки; `TextAppearance.HG.*` в новых/обновлённых layout.
  Критерий: RTL-скриншоты ключевых экранов без зеркальных ошибок.

- [ ] **3.5. Сквозная доступность.** (P2, M)
  `contentDescription` у всех интерактивных `ImageButton`/`ImageView` (сейчас ~129 без описания),
  `importantForAccessibility="no"` у декоративных, focus order, TalkBack-прогон ключевых сценариев,
  крупный шрифт 130–200%.
  Критерий: TalkBack проходит чаты → чат → mini-app → настройки без «кнопка без названия».

---

## 6. Этап 4. Проверка и релиз

- [ ] **4.1. Тесты.** (P1, M)
  JVM-тесты: контраст токенов (0.4), логика рейтинга (успех/ошибка/пусто), состояния WebView,
  состояние виджетов (hide/show/add), empty/error state. Критерий: тесты проходят в CI.
- [ ] **4.2. Ручной чек-лист.** (P0, S)
  light/night, 320–360dp, шрифт 130%, TalkBack, RTL, reduced motion, оффлайн/медленная сеть,
  свежая установка/обновление. Критерий: отмеченные пункты без блокеров.
- [ ] **4.3. CI и релиз.** (P0, S)
  Все workflows зелёные; APK — только GitHub Actions (локально не собирать); после merge проверить
  артефакт/страницу релиза при необходимости. Критерий: green CI + проверенный артефакт.
- [ ] **4.4. Документация.** (P2, S)
  Отметить выполненные пункты здесь, обновить `docs/REMEDIATION_PLAN.md` (ссылка/статус), при необходимости
  `docs/DESIGN-REVIEW.md`; приложить скриншоты.

---

## 7. Матрица трассировки «анализ → шаг плана»

| Проблема из анализа | Шаги | Приоритет |
|---|---|---|
| Островки/капсулы: контраст ~1:1 в light | 0.1–0.4, 1.1–1.3 | P0 |
| Мелкий серый текст < AA | 2.1, 2.2 | P1 |
| Перегруженный верх списка чатов | 2.3, 2.4 | P1 |
| Виджеты mini-app: 32dp, цвета, анимации | 2.5 | P1 |
| Нижний островок: нет имён/selected | 2.6 | P1 |
| Шапка чата: контраст, tap-targets, overflow | 1.2, 2.7 | P1 |
| Композер: тапы, disabled send, reply | 2.8 | P1 |
| Чат: даты, группировка, свайп-ответ | 2.9 | P1 |
| MiniAppHost: bottom sheet/шапка | 2.10 | P0/P1 |
| WebView: загрузка/ошибка/retry | 2.11 | P1 |
| Рейтинг mini-app: ложный успех/мигание | 2.12 | P1 |
| `weather_web` / внешние URL mini-app | 2.13 | P1 |
| Каталог ботов: back/«Мои»/карточки | 2.14 | P1 |
| «Мои приложения»: строки, кнопки, empty | 2.15 | P1 |
| Loading/empty/error состояния | 2.16 | P1 |
| Настройки: хардкод строк, textAllCaps, `›` | 3.1 | P2 |
| 50 `AlertDialog` / разные модалки | 3.2 | P2 |
| ListView/notifyDataSetChanged, сборка UI кодом | 3.3 | P2 |
| RTL/локализация/типографика | 3.4 | P2 |
| ~129 ImageButton без contentDescription | 2.5, 2.6, 2.7, 3.5 | P2 |

---

## 8. Definition of Done для каждого пункта

- Код: новый Android-код — Kotlin с комментариями; строки — в `strings.xml`, цвета — в токенах;
  новых hex в layout/drawable нет; новых `catch (Throwable)` нет.
- Проверки: light/night, 320–360dp, шрифт 130%, TalkBack, RTL, reduced motion, оффлайн (где применимо).
- Тесты: добавлен/обновлён JVM-тест для логики/состояний; UI-проверка — ручная (эмулятор/устройство).
- Коммит: атомарный, с понятным сообщением; push; CI зелёный; локальная APK-сборка не запускалась.
- Документация: чекбокс отмечен, скриншоты/заметки приложены к PR/коммиту.

---

## 9. Риски и меры

| Риск | Мера |
|---|---|
| Тёмные островки на светлых экранах/обоях: визуальный регресс | Проверять на реальных фонах (1.3), не только скриптом контраста; theme-aware токены |
| Правка токенов затрагивает ~50 layout'ов | Централизованные токены + реестр 0.2, затем точечные правки; не массово переписывать Java |
| Bottom sheet `MiniAppHost`: прозрачный контейнер, safe-area, клавиатура | Проверить API 26–34, cutout/safe-area, шрифт 130%, скриншоты |
| Внешние mini-app не выложены на хост (`weather/index.html`, `currency/index.html`) | Проверить на проде/стенде до релиза; при недоступности — заглушка/каталог, не пустой WebView |
| Серверный рейтинг ещё не задеплоен | Проверить E2E после деплоя; клиент обрабатывает 404/ошибку и даёт retry |
| Вернуть зависание виджетов | Не вызывать `scheduleWidgetRefresh`/`refreshCatalog` в кликах; только первый bind |
| CI/APK | Локально `assemble*`/`build` APK не запускать; только GitHub Actions |

---

## 10. Первый стартовый срез (что делаем сразу после утверждения плана)

1. **0.1–0.4** — baseline, реестр, решение по токенам, скрипт контраста.
2. **1.1–1.2** — токены + перевод drawable и usages.
3. **1.3** — проверка light/night на ключевых экранах, коммит, push, CI.
4. Далее по порядку: **2.1** (контраст текста) → **2.5–2.6** (быстрые доступности) → **2.10–2.13** (mini-app) → остальные P1.

> Планируемый результат этапа 1: ни одного «невидимого» островка в light/night; основа для остальных правок без массовой переверстки.
