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

- [ ] **1.1. Перевести island-drawable на токены.** (P0, S)
  `bg_chat_header_island.xml`, `bg_chat_header_island_circle.xml`, `bg_chat_title_island.xml` — заменить
  захардкоженные `#121214`/`#2A2A2D` на `@color/hg_island_surface` / `@color/hg_island_stroke`.
  Проверить `bg_chats_island.xml` и `bg_chats_action_pill.xml` (уже на `chats_island_*` — согласовать значения).
  Критерий: hex в этих drawable отсутствует; `grep '#[0-9A-Fa-f]{6}'` по island-drawable пуст.

- [ ] **1.2. Обновить контент на островках.** (P0, S)
  Заменить `chats_text_primary`/`text_primary`/`Color.WHITE` на `hg_island_content` там, где контент лежит
  на островке: `chatkit_activity_chat.xml`, `activity_settings.xml`, `activity_bots.xml`,
  `activity_my_mini_apps.xml`, `MiniAppHost.kt`, `activity_profile_photo.xml`, `activity_favorites.xml`,
  `activity_channel_settings.xml`, `activity_wallpaper_settings.xml`, `activity_cart.xml`,
  `activity_product.xml`, `activity_storefront.xml`, `activity_shops.xml`, `activity_channel_comments.xml`
  и остальные из реестра 0.2. В `MiniAppHost.kt` — также tint `back`/`+`/`×` и текст заголовка/кнопки «Оценить».
  Критерий: на каждом затронутом экране контент читается в light и night; TalkBack-имена сохранены.

- [ ] **1.3. Проверка на реальных фонах.** (P0, S)
  Проверить шапку чата на светлых и тёмных обоях, `activity_settings`, `MiniAppHost` (fullscreen и bottom sheet),
  `activity_bots`, «Мои приложения»; приложить скриншоты light/night в PR (если есть возможность).
  Критерий: нет «тёмное на тёмном»/«светлое на светлом»; контраст по 0.4 проходит.

---

## 4. Этап 2. P1 — читаемость, доступность, mini-app, состояния (~5–8 дней)

### 4A. Контраст и типографика

- [ ] **2.1. Поднять контраст вторичного текста.** (P1, S)
  `chats_text_muted` (`#929397` → не светлее `#6E6F73` для текста на `chats_bg`), проверить `hg_text_3`,
  заменить `hg_primary` как цвет текста на `hg_primary_text`. Обновить время/иконки в `item_chat.xml`,
  hint поиска в `activity_chats.xml`, `activity_bots.xml`.
  Критерий: 11–14sp текст ≥4.5:1, иконки ≥3:1 в обеих темах; визуально не «тяжелее».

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

- [ ] **2.5. Виджеты mini-app.** (P1, S)
  `MiniAppWidgets.kt` / `activity_chats.xml`: кнопки hide/show/plus — 44–48dp (сейчас 32dp), `contentDescription`
  на все; цвета — из токенов темы (убрать `Color.WHITE` на light); анимации 150–200ms с учётом reduced motion
  (`ValueAnimator.areAnimatorsEnabled()`); убрать постоянную пульсацию на каждое обновление; скрытие/показ —
  плавный fade/scale; не возвращать тяжёлые вызовы в клики.
  Критерий: тап-зоны ≥44dp; TalkBack озвучивает; при reduced motion анимаций нет; отклик скрытия/показа <100ms.

- [ ] **2.6. Нижний островок.** (P1, S)
  `island.xml` / `ChatsActivity.java`: `contentDescription` и `selected` на `tabWall/tabChats/tabBots/tabSettings`;
  вернуть подписи или усилить активную капсулу (не только индикатор 18×3); проверить фокус-порядок и 48dp.
  Критерий: TalkBack читает имя вкладки и «выбрано»; активная вкладка различима не только цветом.

### 4C. Чат и композер

- [ ] **2.7. Шапка чата.** (P1, S)
  `chatkit_activity_chat.xml`: 48dp touch delegate для кнопок, вторичные действия — в overflow (где применимо),
  токены островков, проверить читаемость на светлых обоях.
  Критерий: все кнопки ≥48dp; на 320–360dp заголовок не обрезается критично; вторичные действия не мешают.

- [ ] **2.8. Композер.** (P1, S)
  `composer_bar.xml`: `replyCancel` 36→48dp (или touch delegate), `botStartBtn` 44→48dp, `send` disabled при пустом
  вводе (визуально и логически), reply-строка с ellipsize; проверить шрифт 130%.
  Критерий: пустой ввод не отправляется; все тапы ≥48dp; reply/format/mention не ломают layout.

- [ ] **2.9. Чат: даты, группировка, свайп-ответ.** (P1, M/L)
  Сначала исследовать текущую реализацию (`MessageAdapter`/`ChatKitChatActivity`), затем по одной фиче за коммит:
  разделители дат → группировка сообщений → свайп-ответ.
  Критерий: даты не дублируются; группировка не ломает реакции/ответы/выделение; свайп не конфликтует со скроллом.

### 4D. Mini-app host, рейтинг, каталог

- [ ] **2.10. `MiniAppHost`: bottom sheet и шапка.** (P0/P1, M)
  `MiniAppHost.kt`: для `bottomSheet` — scrim/dim, handle, скругление верхних углов, тематический фон;
  шапка в тон; `+`/`×` — 48dp; `+` показывает состояние «Уже на экране»/«Добавлено» и не дублирует виджет;
  строки вынести в `strings.xml` («Добавить к себе», «Закрыть», «Оценить», «Спасибо», «Комментарий…» и др.).
  Критерий: визуально читается как bottom sheet, а не белый прямоугольник; нет дублей/ложных действий.

- [ ] **2.11. WebView: загрузка/ошибка/повтор.** (P1, M)
  `MiniAppHost.kt`: progress при загрузке, понятный экран ошибки сети/404 с кнопкой «Повторить»,
  обработка недоступного URL; убрать «белый экран».
  Критерий: оффлайн/404 → сообщение + retry; после retry — повторная загрузка; при загрузке виден индикатор.

- [ ] **2.12. Рейтинг mini-app: честные состояния.** (P1, M)
  `MiniAppHost.kt`: до ответа — «Загрузка…» (не «— · 0 отзывов»); при ошибке — inline-ошибка + retry;
  «Отправить» disabled без оценки/текста; Toast «Спасибо» только при успехе; после успеха перечитать `/ratings`
  и обновить UI; строки — в ресурсы.
  Критерий: нет ложного успеха; нет мигания «0 отзывов»; повторная отправка и обновление работают.

- [ ] **2.13. Каталог mini-app и `weather_web`.** (P1, S)
  Убрать/перенести `weather_web` из `BotsActivity.systemBots()`, синхронизировать с `landing/miniapps/catalog.json`;
  проверить доступность внешних HTML mini-app по URL (если не выложены — заглушка/ссылка на каталог, не пустой WebView).
  Критерий: в каталоге нет призрачных приложений; клик открывает экран с загрузкой/ошибкой.

- [ ] **2.14. Каталог ботов/мини-приложений.** (P1, M)
  `activity_bots.xml` / `BotsActivity`: back `contentDescription` → `@string/back`; «Мои» → строка в `strings.xml`
  и зона ≥48dp; сегмент «Боты / Мини-приложения» (или явные заголовки); общий item-карточка
  (иконка/название/описание/рейтинг/действие); убрать программную сборку строк; `ProgressBar` → state/skeleton.
  Критерий: карточки одинаковы, рейтинг/статус читаемы, пустой/ошибочный список понятен.

- [ ] **2.15. «Мои приложения».** (P1, M)
  `MyMiniAppsActivity.kt` / `activity_my_mini_apps.xml`: item XML + RecyclerView/ListView с item-layout,
  отступы 12dp; клик по строке = «Открыть»; primary «Открыть», secondary «Виджет»/«На экране» с состоянием;
  ripple/disabled; empty state «Пока нет приложений» + CTA; строки в `strings.xml`.
  Критерий: нет «уезжающих» карточек без отступов; все кнопки отзывчивы; состояние виджета обновляется.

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
