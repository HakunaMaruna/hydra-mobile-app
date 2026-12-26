# Hydra Design System — Craft Pass

Документ-источник правды для визуальной полировки Android-клиента Hydra.
Если сессия прервана — продолжать по чеклисту ниже. Актуальная ветка прохода: `design/bubbles-presence` (от `main`).

## Принципы

1. **Один акцент.** Основной зелёный `hg_primary` — только для главного действия, выбранной вкладки и активного состояния. Ссылки и метаданные — нейтральные, чтобы не рябило.
2. **Спокойная плотность.** Карточки и строки компактнее, но с воздухом между группами. Ничего не «кричит» размером без причины.
3. **Одна иконография.** Контурные иконки 24dp, stroke 2dp, round caps/joins (Lucide). Заливка — только у специальных статусных значков.
4. **Цвет как смысл.** Красный — только для опасных действий (подтверждение удаления), а не для постоянной кнопки. Аватары — уникальный цвет по имени собеседника.
5. **Тёмная тема — полноценная.** Фоны, навигация, остров и стекло берут токены `values-night`; никаких белых панелей.
6. **Motion и отклик.** Нажатия дают ripple/масштаб, состояние кнопки отправки меняется мгновенно и заметно.

## Токены

### Цвет
| Токен | Light | Night | Назначение |
|---|---|---|---|
| `hg_bg` | `#F7F7F8` | тёмный | фон экрана |
| `hg_surface` | `#FFFFFF` | тёмный | поверхность |
| `hg_surface_2` | `#EFEFF1` | тёмный | вторичная поверхность |
| `hg_outline` | `#DEDEE2` | тёмный | границы |
| `hg_text` / `hg_text_2` | `#111113` / `#5F6064` | светлые | текст |
| `hg_primary` | `#20A56A` | `#5ED98A` | единственный акцент |
| `hg_primary_pressed` | `#178554` | — | нажатие акцента |
| `hg_primary_text` | `#178554` | `#5ED98A` | акцентный текст на фоне |
| `hg_on_primary` | `#07130D` | `#0C1A12` | иконка/текст на акценте |
| `hg_bubble_in` → `hg_bubble_in_end` | `#FFFFFF` → `#EDF6F1` | `#21343A` → `#16262B` | входящее сообщение (диагональный градиент под тёмные обои) |
| `hg_bubble_out` → `hg_bubble_out_end` | `#168152` → `#0C5E3B` | `#178252` → `#0B5436` | исходящее сообщение (изумрудный градиент, белый текст) |
| `hg_bubble_in_stroke` / `hg_bubble_out_stroke` | `#DCE8E2` / `#0B5133` | `#2F474E` / `#0A4A2E` | обводка пузырей в тон градиенту |
| `hg_presence_online` / `hg_presence_away` | `#20A56A` / `#D97706` | `#5ED98A` / `#FBBF24` | точка присутствия в шапке личного чата |

Каталог использует `hg_cat_*` (см. `values/catalog.xml`, `values-night/catalog.xml`). `hg_cat_link` = `hg_primary_text`/`hg_primary`; `hg_cat_delete` — только для подтверждённого удаления.

Аватары: палитра `hg_avatar_1..7` (7 насыщенных оттенков, белый текст, читаемы в обеих темах), выбор детерминирован по ключу чата/бота.

### Типографика (`TextAppearance.HG.*`)
Display 28 · H1 22 · H2 18 · Title 16 · TitleLarge 17 · Body 15 · BodyStrong 15 bold · BodyLarge 16 · BodySmall 13 · Label 13 bold · Caption 12 · CaptionStrong 12 bold · Micro 11 bold · Time 11 (tnum).
Заголовки экранов — H1/H2, не больше. Описания в карточках — BodySmall, 1–2 строки.

### Сетка и форма
- Шаг 4dp: `hg_space_1..8` = 4, 8, 12, 16, 20, 24, 28, 32.
- Радиусы: xs 8, sm 12, md 16, bubble 20, bubbleTail 6, sheet 24, island 28.
- Карточка каталога: padding 10dp, margin 12/6, radius 16dp, иконка 48dp radius 12dp.
- Поиск: высота 44dp, radius 12dp.
- Чипсы: высота 36dp, padding 14dp, marginEnd 6dp, radius 18dp (pill). Неактивный — прозрачный + 1dp stroke, активный — заливка `hg_primary` и `hg_on_primary`/контрастный текст.
- Кнопки действий в карточке: 36dp, иконка 20dp, padding 8dp.
- Остров: capsule 56dp, radius 28dp, вкладка 44dp, иконки 26dp, idle alpha 0.75.
- Composer: поле minHeight 48dp; кнопка отправки 48dp. Есть текст/запись → фон `hg_primary`, иконка `hg_on_primary`; пусто → `hg_surface_2` + stroke, иконка микрофона нейтральная.

### Иконки
24dp viewport, stroke 2dp, round cap/join, без заливки (кроме сознательно залитых статусных). `ic_more_vert` — контурный, `ic_play_outline` — контурный play. `ic_chats_pencil`, `ic_widget_add` — stroke 2dp.

### Motion и haptics
- Нажатия: ripple; карточки — `selectableItemBackground` / лёгкий press-state.
- Переключение вкладок острова: cross-fade 120–180ms; без пружин и задержек.
- Reduced motion: системные анимации Android учитываются существующей инфраструктурой; не добавлять бесконечных декоративных анимаций.
- Haptics: только на значимых действиях (отправка/запись/переключение) через существующие хелперы, не на каждом клике.

## Спецификации компонентов

### Каталог (`activity_bots.xml`, `item_bot_catalog.xml`)
- Шапка 56dp, title H2 18sp bold, поиск 44dp radius 12, фильтр-иконка tint по состоянию.
- Чипсы компактные 36dp, без «тяжёлых» заливок у неактивных.
- Карточка: иконка 48dp, имя + бейджи, описание до 2 строк, одна meta-строка: `@username · rating · installs` (username акцентным цветом, остальное muted). Отдельная строка ссылки убрана.
- Pills категорий — muted, 11sp.
- Кнопка установки/запуска — контурная иконка, tint `hg_cat_link`; удаление — `hg_cat_text_muted` (danger только в диалоге).
- Секции списка: верх 14dp, низ 6dp, letterSpacing 0.08, Caption bold.

### Остров (`island.xml`, `BottomIsland.java`)
- Capsule 56dp/radius 28dp, 4 вкладки 44dp, иконки 26dp.
- Активная вкладка — `chats_accent`, остальные — `chats_icon_muted` alpha 0.75.
- Кнопка нового чата 52dp, иконка контурная stroke 2.

### Чаты (`activity_chats.xml`, `item_chat.xml`)
- Строка minHeight 72dp, avatar 48dp, уникальный цвет по палитре для буквенного аватара, фото перекрывает.
- Заголовок 17sp bold, превью 13sp muted, время 11sp tnum.

### Чат и composer (`composer_bar.xml`, `ChatKitChatActivity.java`)
- Пузыри: два оттенка в каждом пузыре — диагональный `LinearGradient (0,0,w,h)` в `BubbleDrawable`; fallback-drawable `bubble_*.xml` с angle 315. Обводка своя у входящих/исходящих. Контраст белого текста на исходящем ≥4.5:1 в самой светлой точке. Хвост асимметричный; дата-разделитель — chip.
- Присутствие в шапке личного чата: вместо текста «В сети»/«Отошёл»/«Не в сети» — точка 8dp (`ic_presence_dot`) справа от имени, tint `hg_presence_online`/`hg_presence_away`; offline — без точки. Подзаголовок показывается только для «печатает…» (`hg_primary_text`), метки «модератор» и автоудаления; иначе `GONE`, пилюля имени в одну строку. В группах/каналах — прежний счётчик/адрес.
- Кнопка отправки: состояние selected при наличии текста/записи/превью записи; акцентная заливка.
- Верхний scrim (`bg_chat_top_scrim.xml`, 112dp, gradient angle 270 = сверху вниз) под плавающей шапкой: сообщения не просвечивают сквозь статус-бар и glass-пилюли, градиент от `hg_chat_scrim_*` к прозрачному.

### Мини-приложения (`miniapp/MiniAppHost.kt`)
- Кнопка «свернуть» (`ic_minimize`, черта `_`) в правом островке действий между `+` и `×`; все три кнопки 44dp.
- Сворачивание: контейнер с живым WebView отцепляется и сохраняет состояние (без перезагрузки). Анимация 160ms Accelerate: alpha→0, scale→0.94, сдвиг вниз 24dp; затем док появляется 190ms Decelerate (alpha/scale 0.9→1, сдвиг 16dp).
- Док — компактный плавающий «стек» круглых плашек-чат-хедов без фоновой полосы: круги 44dp (кольцо 2dp `bg_miniapp_dock_bubble`, буква 16sp bold из палитры, elevation 6dp), наложены веером с шагом 34dp (перекрытие 10dp; правые выше по z), ширина для 5 приложений ~180dp, справа 12dp. На каждой плашке маленький крестик 22dp (`bg_miniapp_dock_close`, `ic_close`) слева сверху; тап по плашке — развернуть (220ms Decelerate, alpha 0→1, scale 0.96→1, сдвиг 16dp), крестик или долгое нажатие — закрыть именно эту сессию и освободить её WebView. В чате стек поднимается над композером (и панелью запуска): `bottomMargin = composerHost.height + 12dp (+ botStartBar.height + 8dp)`, в остальных экранах — 104dp (над островом).
- В фоне допускается до **5** свёрнутых мини-приложений (`MAX_MINIMIZED = 5`): открытие нового не закрывает свёрнутые; 6-е вытесняет самое старое (FIFO). Повторный запуск уже свёрнутого приложения разворачивает его же сессию без дубля. Пока открыто активное мини-приложение, стек скрыт и возвращается при закрытии/сворачивании.
- Стек «переезжает» на активный экран через `BaseActivity.onResume` → `MiniAppHost.onActivityResume`. Свёрнутые сессии переживают уничтожение исходной Activity (back из чата в список чатов): `onActivityDestroyed` отцепляет контейнер/док от умирающего окна, WebView остаются живыми, следующая Activity получает стек в `onResume`. Back в развёрнутом окне закрывает приложение.
- Стрелка «вниз» (`jumpBottom`) при наличии свёрнутых мини-приложений переезжает влево (`Gravity.BOTTOM|START`, `marginStart 12dp`) и поднимается над стеком (`bottomMargin = dockBottomMargin + 52dp`); без свёрнутых возвращается вправо (`BOTTOM|END`, `marginEnd 10dp`). Позицию обновляют `MiniAppHost.updateJumpBottom(activity)` из `attachDock/detachDock` и `ChatKitChatActivity.updateJumpBottom()/onResume()`.

## Чеклист статусов

- [x] Исследование текущего UI, токенов и ограничений (ветка `origin/main` bc7160fa)
- [x] `docs/DESIGN.md` создан и поддерживается
- [x] Каталог: плотность карточки, meta-строка вместо `linkLabel`, чипсы, поиск, секции
- [x] Каталог: контурный `ic_play_outline`, muted delete, press-state
- [x] Иконки: `ic_more_vert` контурный, `ic_chats_pencil`/`ic_widget_add` stroke 2
- [x] Остров: 26dp иконки, 56dp capsule, alpha idle 0.75
- [x] Composer: акцентная кнопка отправки (selector + selected state)
- [x] Аватары: `util/AvatarPalette.java` + палитра `hg_avatar_1..7`, применение в чатах/каталоге
- [x] Чат: верхний scrim под плавающей шапкой (`bg_chat_top_scrim.xml`)
- [x] Проверка: grep dangling-ресурсов, git diff, сборка APK через GitHub Actions `build-apk.yml` (run 51652050512)
- [x] Установка APK на эмулятор `hydra-light-1`, проверка тёмной/светлой темы, скриншоты в `docs/screenshots/craft-pass/`
- [x] Коммит и push ветки `design/craft-pass`
- [x] Настройки/«Мои мини-приложения»/профиль бота: нижний отступ 112dp под остров, радиус карточек 16dp
- [x] Пустое состояние чатов: короткий заголовок + подсказка-субтитр
- [x] Motion/haptics: `PressScale` (120/180 мс) на действиях и чипсах, `UiHaptics.tap/confirm/longPress`
- [x] Аватары: перемешивание хэша (Murmur3 finalizer) против соседних совпадений
- [x] Шапка чата: более плотные glass-пилюли (`chat_header_glass_*`)
- [x] Присутствие в шапке: точка online/away вместо текста, offline и пустой subtitle скрыты
- [x] Пузыри: два оттенка (диагональный градиент) под тёмные стандартные обои, свои stroke-цвета, белый текст на исходящих
- [x] Мини-приложения: кнопка «свернуть», живой WebView в фоне (1 сессия), док-плашка с анимацией, переносом между экранами и подъёмом над композером и панелью запуска; сессия переживает уход с исходного экрана
- [x] Мини-приложения: до 5 свёрнутых сессий, горизонтальная лента-карусель, тап — развернуть, крестик — закрыть одну, 6-е вытесняет самое старое, повторный запуск разворачивает существующую сессию, лента скрыта под активным окном
- [x] Стрелка «вниз»: при свёрнутых мини-приложениях слева над лентой, без них — справа
- [x] Защита запуска мини-приложения от `RuntimeException` (сообщение вместо падения приложения)
- [x] Проверка bubbles/minimize: CI run 51664518400, эмулятор hydra-light-1 (light/AMOLED), скриншоты в `docs/screenshots/bubbles/`
- [x] Проверка карусели/стрелки: CI run 51767123087 (ветка `fix/miniapp-dock-carousel`), эмулятор hydra-light-1, скриншоты в `docs/screenshots/miniapp/`
- [x] Альтернатива ленте: плавающий стек круглых плашек-чат-хедов (без полосы), CI run 51921353095 (ветка `design/miniapp-bubble-stack`), проверено на эмуляторе, скриншоты в `docs/screenshots/miniapp/`

## Как продолжить

- Репозиторий: клон `/tmp/opencode/hydra-bubble2`, ветка `design/miniapp-bubble-stack` (remote `https://github.com/HakunaMaruna/hydra-mobile-app.git`).
- APK локально **не собирать**. После push:
  `gh workflow run build-apk.yml --ref design/miniapp-bubble-stack`, затем `gh run list --workflow=build-apk.yml` и скачать артефакт `hydra-apks-<run>`.
- Эмулятор: preflight `free -h; uptime; /usr/local/bin/hydra-emu.sh status`, запуск только 1: `/usr/local/bin/hydra-emu.sh start hydra-light-1 5554` (добавить `-dns-server 8.8.8.8,1.1.1.1` для логина), аккаунт `emu_smoke_1713`, host `xmpp.hydrachat.online:5222`. После тестов `hydra-emu.sh stop all`.
- Не трогать `/tmp/opencode/hydra-design` (чужие незакоммиченные файлы).
- Строки — в `strings.xml` (RU/EN), существующие токены `hg_*`, `chats_*`; комментарии в коде на русском/понятные.
