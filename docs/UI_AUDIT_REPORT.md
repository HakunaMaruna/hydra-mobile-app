# UI/UX-аудит Hydra Android

Дата: 2026-12-22  
Объект: `app-hydraBeta-debug.apk`, build-1724 (GitHub Actions run `51132118070`, commit `e004744`), установлен на эмулятор `hydra-light-1` (Android 11 / API 30, x86_64, 1080×1920, 420 dpi, ~2.625 px/dp). Между `e004744` и базой аудита `13ed580` изменён только `util/OmemoSupport.java` (фикс OMEMO gate), на UI не влияет.  
Окружение: тестовый аккаунт `emu_smoke_1713@localhost` (сохранённая сессия), локали en-US и ru-RU, темы Noir (тёмная, включена по умолчанию) и светлая.  
Связанный документ: [`UI_IMPROVEMENT_PLAN.md`](UI_IMPROVEMENT_PLAN.md).

---

## 0. Краткий итог (TL;DR)

**Хорошо**
- Есть единая система токенов (`hg_*`), две темы, Inter как базовый шрифт, кастомный брендинг Hydra Aurora.
- Тёмная тема (дефолтный Noir) в списке чатов, настройках, профиле и ботах читаемая: контраст основных пар ≥ 4.5:1, у большинства иконочных кнопок цели 48 dp.
- Диалоги/шиты используют общий стиль, в разметке нет пропущенных `contentDescription` у кликабельных `ImageView`/`ImageButton` (проверено скриптом), есть поддержка reduced-motion в виджетах.
- Пустые состояния «Избранное», «Загрузки» и контактов не падают и дают понятный текст.

**Плохо (главное)**
1. **Светлая тема в чате нечитаема.** Пузыри и обои остаются тёмными (`hg_bubble_in` #2A2F3A, дефолтный wallpaper тёмный), а текст переключается на `hg_text` #111113 → контраст **1.41:1**, вторичный текст **2.67:1**; иконки статус-бара тёмные на тёмных обоях. См. [`chat-light-broken-contrast.png`](ui-audit/chat-light-broken-contrast.png).
2. **Сообщения уходят под прозрачную шапку/статус-бар без scrim, а плашка вступления обрезана навигацией.** При открытии/скролле верхние пузыри рисуются с `y=0` под часами и шапкой; медиа статьи канала тоже начинается под статус-баром; `channelJoinBar` перекрыт системной навигационной панелью. См. [`chat-dark-messages-under-status.png`](ui-audit/chat-dark-messages-under-status.png), [`channel-dark-joinbar.png`](ui-audit/channel-dark-joinbar.png).
3. **Контент настроек виден под плавающим островом и обрезается.** При дефолтном масштабе шрифта приложения **115%** (`ThemePrefs.getFontScale` = `1.15f`) «Хранилище и кэш» просвечивает под капсулой острова, а нижние строки обрезаны. См. [`settings-dark-overlap.png`](ui-audit/settings-dark-overlap.png), [`settings-overlap-crop.png`](ui-audit/settings-overlap-crop.png).
4. **Нижняя навигация ломается на длинной подписи.** «Боты и приложения» переносится в две строки внутри 48 dp-вкладки и упирается в нижний край; на светлой теме это особенно заметно. См. [`chats-light.png`](ui-audit/chats-light.png), [`bots-light-ru.png`](ui-audit/bots-light-ru.png).
5. **Локализация en-US даёт «смешанный» интерфейс.** В `values-en/strings.xml` **441** строка против **1391** в `values/strings.xml` (~32%); при системном en-US пользователь видит «New group», «Read more», «My QR code» рядом с русскими строками. Плюс в `BotsActivity.java:680` захардкожено `"app"` (видно даже в ru-RU). См. [`new-chat-menu-mixed-en.png`](ui-audit/new-chat-menu-mixed-en.png), [`bots-light-en-mixed.png`](ui-audit/bots-light-en-mixed.png).

---

## 1. Методика и ограничения

**Что сделано**
- Инвентаризация исходников: `app/src/main/res/layout` (105 layout-файлов, 45 `activity_*.xml`, 19 списков на `ListView` против 9 на `RecyclerView`), `values/`, `values-night/`, `values-en/`, drawables (341), шрифты (Inter + Rubik), Java/Kotlin-код UI-пакетов.
- Прогон готового APK на эмуляторе (APK локально не собирался, скачан из артефакта `hydra-apks-1724`): холодный запуск, авто-логин, список чатов, фильтры, чат канала `@hydranews`, чат `@events`, профиль, настройки, избранное, загрузки, боты, поиск/новый чат, стена, переключение темы, переключение локали ru-RU.
- Скриншоты через `adb exec-out screencap -p`, иерархия и bounds через `uiautomator dump`, геометрия тач-целей пересчитана из px в dp при 420 dpi.
- Контраст посчитан по WCAG 2.1 (relative luminance); также запущен `python3 tools/check_contrast.py` (15 пар, 1 fail).
- Эталоны: сравнение на уровне паттернов/принципов с Material 3, WCAG, Telegram, Signal, WhatsApp, Google Messages, Element/Conversations ([Material accessibility](https://m3.material.io/foundations/accessible-design/accessibility-basics), [Android touch targets](https://developer.android.com/guide/topics/ui/accessibility/apps#large-controls), [WCAG contrast](https://www.w3.org/WAI/WCAG21/Understanding/contrast-minimum.html), [Material motion](https://m3.material.io/styles/motion/overview), [Android edge-to-edge](https://developer.android.com/develop/ui/views/layout/edge-to-edge), [Signal Android](https://github.com/signalapp/Signal-Android), [Telegram Android](https://github.com/DrKLO/Telegram), [Element Android](https://github.com/element-hq/element-android)). Это сравнение принципов, а не попиксельное сравнение свежих скриншотов эталонов.

**Проверено на эмуляторе**
- Все перечисленные экраны и состояния: светлая/тёмная тема, ru-RU/en-US, 115% шрифт (дефолт приложения), пустые списки, bottom sheet, диалог меню «Создать», клавиатура на логине/регистрации.

**Ограничения**
- Авторизованный сценарий проверен на сохранённой сессии и авто-логине. Чистый вход с паролем `emu_smoke_1713` не повторялся (пароль не хранится в репозитории). Для экранов логина/регистрации использовался отдельный build `app-alice-debug.apk` (чистая установка, без входа).
- Не все ~75 Activity и не все edge-кейсы (звонки, WebView-мини-аппы, редактор статей, приглашения/капча) проверены в обеих темах.
- Перф-профилирование списков и реальные voiceover/TalkBack-прогоны не проводились; accessibility проверена по иерархии и коду.
- Ветка аудита: `docs/ui-audit-2026-12-22` от `origin/main` (`13ed580`). Код приложения в этом проходе не менялся.

---

## 2. Скриншоты и артефакты

Все скриншоты лежат в [`docs/ui-audit/`](ui-audit/). Ключевые:

| Файл | Что показывает |
|---|---|
| [`chats-dark-default.png`](ui-audit/chats-dark-default.png) | Дефолтный Noir: список чатов, сырой JSON в превью `@events`, виджеты, остров |
| [`chats-light.png`](ui-audit/chats-light.png) | Светлая тема, ru-RU: тёмные виджеты на светлом фоне, сырой JSON, вкладка «Боты и приложения» в две строки |
| [`settings-dark-overlap.png`](ui-audit/settings-dark-overlap.png) | Настройки, Noir: контент под островом, обрезка на 115% |
| [`settings-overlap-crop.png`](ui-audit/settings-overlap-crop.png) | Кроп низа настроек: «Хранилище и кэш» просвечивает под островом |
| [`settings-light.png`](ui-audit/settings-light.png) | Настройки, светлая тема, ru-RU: та же обрезка |
| [`chat-light-broken-contrast.png`](ui-audit/chat-light-broken-contrast.png) | **Ключевой дефект:** светлая тема + чат: тёмные обои/пузыри и тёмный текст, тёмные иконки статус-бара |
| [`chat-dark-messages-under-status.png`](ui-audit/chat-dark-messages-under-status.png) | Чат `@events` в Noir: верхние сообщения под часами/шапкой, сырой JSON, URL-превью |
| [`channel-dark-joinbar.png`](ui-audit/channel-dark-joinbar.png) | Канал `@hydranews`: картинка/статья под статус-баром, обрезанная плашка «Вступить» |
| [`profile-light-ru.png`](ui-audit/profile-light-ru.png) | Профиль, светлая тема, ru-RU: нормальный контраст, минорные замечания |
| [`bots-light-ru.png`](ui-audit/bots-light-ru.png) | Боты, ru-RU: бейдж `app` не переведён, вкладка острова в две строки |
| [`search-light-ru.png`](ui-audit/search-light-ru.png) | Экран поиска/нового чата: вкладки обрезаны справа, пустое состояние отсутствует |
| [`new-chat-menu-mixed-en.png`](ui-audit/new-chat-menu-mixed-en.png) | en-US: смесь «New group» / «Channel catalog» с русским, меню «Создать» |
| [`bots-light-en-mixed.png`](ui-audit/bots-light-en-mixed.png) | en-US: «SERVICE», «4 users», `app` рядом с русским текстом |
| [`wall-light-en-mixed.png`](ui-audit/wall-light-en-mixed.png) | Стена, en-US: «Catalog», «Wall settings» и русский контент |
| [`login-dark.png`](ui-audit/login-dark.png) | Логин: нейтральная серая CTA «Войти», поля без подписей |
| [`login-filled-dark.png`](ui-audit/login-filled-dark.png) | Логин с клавиатурой: кнопка всё ещё серая, фокус поля — primary-обводка |
| [`register-dark.png`](ui-audit/register-dark.png) | Регистрация: клавиатура закрывает CTA/капчу |
| [`widgets-crop.png`](ui-audit/widgets-crop.png) | Кроп виджетов: анимация облаков поверх текста, тёмные карточки на светлой теме |
| [`favorites-dark-empty.png`](ui-audit/favorites-dark-empty.png) | Пустое состояние «Избранное» — только текст |
| [`downloads-sheet-dark.png`](ui-audit/downloads-sheet-dark.png) | Bottom sheet «Загрузки» |

Локальные артефакты вне репозитория: `/tmp/opencode/hydra-audit/shots/` (полный набор), `/tmp/opencode/hydra-audit/logcat-first-launch-dns-loopback.txt` (лог падения логина из-за DNS), `/tmp/opencode/hydra-audit/ui.py` (adb/ui-хелпер).

---

## 3. Сравнение с эталонами

Оценка: «Эталон» — собирательный паттерн Telegram / Signal / WhatsApp / Google Messages / Element/Conversations + Material 3/WCAG, а не конкретный пиксель-скриншот.

| Критерий | Hydra (факт) | Эталон | Разрыв | Приоритет |
|---|---|---|---|---|
| Согласованность тем (light/dark) | Светлая тема в `ChatKitChatActivity` оставляет тёмные пузыри/обои с тёмным текстом; виджеты всегда тёмные | Signal/Telegram/Google Messages перекрашивают все поверхности и текст; контраст ≥ 4.5:1 | Критический: чат в светлой теме нечитаем | **P0** |
| Безопасные зоны (status bar / app bar) | Сообщения начинаются с `y=0` под статус-баром и шапкой; статья канала тоже | Edge-to-edge с scrim/inset или padding списка под app bar (Material 3, Telegram) | Верхние сообщения и картинки перекрыты | **P0** |
| Нижняя навигация и контент | Плавающий остров; под ним просвечивает контент настроек; длинная подпись в 2 строки | 3–5 коротких подписей, непрозрачная/адаптивная панель, контент с bottom inset (WhatsApp, Google Messages) | Обрезка/наложение, ломаная сетка вкладки | **P0** |
| Типографика и масштаб шрифта | 23 разных `textSize` в layout; токены `TextAppearance.HG` применены в 5 layout; дефолт приложения 115%; обрезка строк | Material 3 type scale + проверка 100–200% font scale, `maxLines`/`ellipsize` | Переполнения на дефолтном 115% | **P1** |
| Доступность касаний | Чипы фильтров 31 dp, поиск 40 dp, иконки композера 44 dp | ≥ 48 dp (Material) / ≥ 44 pt (Apple), Telegram/Signal | Часть целей меньше 48 dp | **P0** |
| Контраст токенов | Тёмная тема ≥ 4.5:1; светлая: `hg_primary` как текст 3.16:1, `hg_primary_text` на контейнере 4.04:1, пузырь 1.41:1 | WCAG AA 4.5:1 для текста; Signal/Telegram проверяют палитры | Есть провалы в светлой теме | **P0/P1** |
| Локализация | en-US 441 строка из 1391; смесь языков; `app` захардкожен | Полные строки для каждого заявленного locale; CI-проверка переводов | en-US выглядит сломанным; `app` виден и в ru | **P1** |
| Служебные события и превью | В пузырях и списке чатов сырой JSON `{"op":"member_joined",...}`; превью ссылки дублирует голый URL | Telegram/WhatsApp показывают человекочитаемые системные сообщения; превью с заголовком/доменом | Технический шум, непонятно пользователю | **P1** |
| Иерархия CTA | «Войти» — серея поверхность с обводкой, как поле ввода | Залитая primary-кнопка (Signal, Telegram, Google) | Главное действие не выделено | **P1** |
| Пустые/загрузочные состояния | «Избранное» — одна строка; поиск — пустой экран | Иллюстрация/иконка + подсказка + действие (Telegram/Signal) | Пусто и незавершённо | **P2** |
| Motion | 4 XML-анимации; reduced-motion только в 4 местах; нет haptic-отклика в ключевых действиях | Спокойные микропереходы, единые easing/duration, уважение reduced motion | Мало системного motion, но нет и грубых тормозов | **P2** |
| Производительность списков | 19 экранов на `ListView`/`BaseAdapter` | `RecyclerView` + `DiffUtil`/`ListAdapter` (Telegram/Element) | Риск джанка/отсутствия анимаций при росте списков | **P2** |

---

## 4. Детальные находки

### 4.1 Удобство (UX)

**F-UX-1 (P0) — светлая тема ломает чат.**  
Факт: после выключения «Тёмной темы Noir» в настройках список чатов, профиль, боты и настройки становятся светлыми, но `ChatKitChatActivity` остаётся с тёмными обоями и тёмными пузырями, а текст и иконки статус-бара — тёмными. Скриншоты [`chat-light-broken-contrast.png`](ui-audit/chat-light-broken-contrast.png), [`chat-dark-messages-under-status.png`](ui-audit/chat-dark-messages-under-status.png).  
Причина в коде: `MessageAdapter.java:1123-1124` берёт `hg_bubble_in/out` (в `values/colors.xml:54-59` это тёмные цвета, они же не переопределяются на светлые), `MessageAdapter.java:1203-1204` ставит входящему тексту `hg_text` (#111113 в light), а `WallpaperStore` по умолчанию использует `wallpaper_default` (тёмный). Итог: **1.41:1** для основного текста, **2.67:1** для вторичного.  
Ещё по коду: `hydra_navy` = `#111111` (`values/colors.xml:109`) используется в `bg_hydra_card` для логина и не имеет светлого варианта — в светлой теме карточка логина останется тёмной, при этом поля/кнопки/сегмент станут светлыми. На эмуляторе светлый логин не снимался, помечено как «по коду».

**F-UX-2 (P1) — сырые технические данные в UI.**  
В списке чатов превью `@events` показывает `{"op":"member_joined","jid":"hydranews_comments@..."}`, а внутри чата это же лежит в пузырях с пустым `body` и превью ссылки `https://conference.localhost` (скриншоты [`chats-dark-default.png`](ui-audit/chats-dark-default.png), [`chat-dark-messages-under-status.png`](ui-audit/chat-dark-messages-under-status.png)). `@hydranews` в списке — «1 подписчик», а в шапке канала — «0 subscribers» ([`channel-dark-joinbar.png`](ui-audit/channel-dark-joinbar.png)).  
Это тестовые системные события, но UI не должен показывать JSON как сообщение и должен согласованно считать подписчиков.

**F-UX-3 (P0) — плашка вступления в канал обрезана.**  
На [`channel-dark-joinbar.png`](ui-audit/channel-dark-joinbar.png) нижняя плашка `channelJoinBar` (bounds `[42,1674][1038,1794]`) перекрыта системной навигационной панелью: вторая строка подсказки «Подпишитесь, чтобы читать новые публикации» и нижний край кнопки «Вступить» обрезаны, системные кнопки «Назад/Домой/Обзор» лежат поверх. Кнопка «⬇ Скачать APK» вплотную примыкает к плашке. В `ChatKitChatActivity.java:659-661` для `channelJoinBar` нет insets-listener с `navigationBars()/ime()`.

**F-UX-4 (P1) — поиск/новый чат без пустого состояния.**  
На [`search-light-ru.png`](ui-audit/search-light-ru.png) горизонтальный ряд вкладок обрезан справа («Пространства» не помещается), под ним полностью пустой экран без подсказки «Начните вводить имя, @username или название канала». Аналогично «Избранное» — только текст без иконки/действия ([`favorites-dark-empty.png`](ui-audit/favorites-dark-empty.png)).

**F-UX-5 (P2) — виджет «+» ведёт в тупик.**  
В `MiniAppWidgets.kt:325-330` при пустом списке доступных виджетов показывается только тост «Все виджеты уже добавлены». В каталоге всего два мини-аппа (`MiniAppCatalog.kt:115,132`), и оба включены по умолчанию (`MiniAppWidgets.kt:44`), поэтому кнопка «+» ничего не открывает и не объясняет, что новых виджетов нет.

**F-UX-6 (P2) — профиль: статус и присутствие.**  
В [`profile-light-ru.png`](ui-audit/profile-light-ru.png) кольцо аватара окрашено в primary (зелёный) даже при статусе «не в сети» — зелёное кольцо читается как «онлайн». Статус с маленькой буквы и без точки-индикатора. В `ProfileActivity` кольцо не связано с presence.

### 4.2 Анимации и motion

- **F-MOT-1 (P2) — минимальный motion-язык.** В `res/anim` всего 4 файла (`hg_popup_enter/exit`, `hg_tab_enter/exit`); `BottomIsland.java:291,302` использует `overridePendingTransition`, а из 100 строк анимационного кода в Java/Kotlin reduced-motion проверяется только в 4 местах (`MiniAppWidgets.kt:167,299` и ещё два). При системном «уменьшить анимацию» часть переходов/виджетов всё равно анимируется.
- **F-MOT-2 (P2) — нет тактильного отклика.** В ключевых действиях (long-press сообщения, переключение вкладок, отправка) не найден `performHapticFeedback`; в Telegram/Signal долгий тап подтверждается вибрацией. Проверено поиском по коду.
- **F-MOT-3 (P2) — появление виджетов.** `MiniAppWidgets.kt:167-176` использует `OvershootInterpolator` (260 мс) — приятно, но на фоне строгого Aurora-стиля и отсутствия анимаций у остальных списков выглядит точечно; стоит либо распространить спокойный easing (150–220 мс) на чипы/табы, либо убрать overshoot.

### 4.3 Цвета и контраст

- **F-COL-1 (P0)**: см. F-UX-1 — контраст пузырей в светлой теме 1.41:1 / 2.67:1; тёмные иконки статус-бара на тёмном чате.
- **F-COL-2 (P1)**: `tools/check_contrast.py` фиксирует 1 провал из 15 пар: `hg_primary` (#20A56A) как текст на `hg_surface` (#FFFFFF) в светлой теме — **3.16:1** (порог 4.5). Дополнительно: `hg_primary` на `hg_bg` #F7F7F8 — 2.95:1; `hg_primary_text` (#178554) на `hg_primary_container` (#E3F3EA) — 4.04:1. В тёмной теме эти же токены проходят.
- **F-COL-3 (P1)**: светлая тема сохраняет тёмные виджеты (`WebMiniApp.kt:184-190`: `0xCC1A1D24`, белый текст) и тёмную карточку логина (`hydra_navy` #111111). На светлом фоне виджеты выглядят как «вырезанные» из тёмной темы — см. [`chats-light.png`](ui-audit/chats-light.png), [`widgets-crop.png`](ui-audit/widgets-crop.png).
- **F-COL-4 (P2)**: в Java/Kotlin 52 хардкод-цвета (`Color.parseColor`, `0xFF...`), в основном `WeatherAnimView.kt` (цвета облаков/солнца/дождя) и `AvatarStore.java`; в layout хардкода hex нет (0) — это плюс.

### 4.4 Иконки

- **F-ICO-1 (P1)**: иконка `ic_bot`/подпись на вкладке «Боты и приложения» в `island.xml:60-70` не помещается: вкладка 48 dp, `labelBots` 11sp без `maxLines`/`ellipsize`; в иерархии `labelBots` `[463,1665][653,1728]` упирается в низ вкладки. Иконка при этом съезжает вверх на 6 dp относительно соседних.
- **F-ICO-2 (P2)**: стилистика иконок смешанная: контурные 24 dp в острове/шапке, цветные растровые аватары ботов, `android.R.drawable.ic_delete` в редакторе виджетов (`MiniAppWidgets.kt:133`) вместо собственной иконки. В Telegram/Signal набор иконок единый (24 dp, одинаковая толщина штриха).
- **F-ICO-3 (P0, a11y, quick)**: у кнопки `wallScrollDown` (`activity_wall.xml`/`WallActivity`) `contentDescription="Назад"` вместо «Прокрутить вниз»/«К новым публикациям» — скринридер вводит в заблуждение (видно в дампе экрана «Стена»).

### 4.5 Кнопки и интерактивные элементы

- **F-BTN-1 (P1)**: главная CTA логина/регистрации «Войти» использует `bg_button.xml` — `hg_surface_2` + обводка; на скриншоте [`login-filled-dark.png`](ui-audit/login-filled-dark.png) она визуально почти не отличается от поля ввода, хотя форма заполнена. В светлой теме будет светло-серая кнопка на тёмной карточке (см. F-COL-3).
- **F-BTN-2 (P0, quick)**: чипы фильтров (`Все`, `Личные`, `Группы`, `Каналы`, `Архив`) имеют высоту 82 px = **31.2 dp** (при норме ≥48 dp Material; в Telegram/Signal чипы ~32–36 dp визуально, но тач-зона расширяется до 44–48 dp). Поиск — 105 px = **40 dp**. Кнопки композера 116 px = **44.2 dp**.
- **F-BTN-3 (P0, quick)**: у выбранного чипа состояние передаётся только цветом (в `uiautomator` `checked=false`, `selected=false`); нет `stateDescription`/selected-семантики, что плохо и для TalkBack, и для контраста в высококонтрастном режиме.
- **F-BTN-4 (P1)**: на экране регистрации клавиатура закрывает CTA и блок «Проверка безопасности» (`register-dark.png`, видимая область заканчивается на y≈1124, блок капчи начинается на y=1077 и обрезан). Нужен `imePadding`/прокрутка к активному полю.

### 4.6 Типографика

- **F-TYP-1 (P1)**: в 105 layout-файлах **23 разных значения `textSize`** (9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 24, 26, 28, 34, 48, 52, 72, 96 sp + `@dimen/hg_text_body`), а токены `TextAppearance.HG.*` применены только в **5** layout-файлах. Шрифт по умолчанию в теме — Inter (`styles.xml:67`), но Rubik всё ещё подключён в 8 ресурсах (`item_bot_catalog`, `activity_article_editor`, `dialog_channel_invite_preview`, `activity_wall`, `item_message`, `activity_login`, `activity_channel_invite`, `font/rubik.xml`).
- **F-TYP-2 (P1)**: дефолтный масштаб шрифта приложения — **115%** (`ThemePrefs.getFontScale` возвращает `1.15f`, `ThemePrefs.java:34`). При нём ломаются: подпись вкладки острова, нижние строки настроек, строка «Размер текста сообщений» (обрезана на y=1568), подписи виджетов (3 строки в 96×64 dp).
- **F-TYP-3 (P2)**: статья канала — сплошная «стена» текста из коммитов (скриншот [`channel-dark-joinbar.png`](ui-audit/channel-dark-joinbar.png)), без абзацев/списков; ссылка «Read more» (в en-US) выглядит как обычный зелёный текст без аффорданса. В ru-RU «Читать полностью» — то же самое.
- **F-TYP-4 (P2)**: в меню/секциях встречаются английские слова при ru-RU: бейдж `app` в ботах (`BotsActivity.java:680`), «hydra://stickerpack» в `MessageAdapter.java:3059,3141` (техническая строка, не переведена).

### 4.7 Компоновка и отступы

- **F-LAY-1 (P0)**: см. скриншоты `chat-dark-messages-under-status.png`, `chat-light-broken-contrast.png`: viewport списка начинается с `y=0`, шапка `chatHeader` занимает `[0,0][1080,246]`, статус-бар — `[0,0][1080,63]`; список прокручен к последним сообщениям, и верхний видимый пузырь рисуется с `y=0` под часами/шапкой без scrim/подложки. При прокрутке вверх `paddingTop` списка (см. `refreshChatListTopPadding`) отодвигает первый элемент, но прозрачная шапка не защищает контент в остальных позициях.
- **F-LAY-2 (P0)**: настройки: `activity_settings.xml:16` — `ScrollView` с `layout_weight=1`, ниже `include @layout/island` (`:313`), но контент всё равно виден под островом (из-за `clipChildren=false`/прозрачной капсулы и отсутствия нижнего padding у контента); в `settings-overlap-crop.png` «Хранилище и кэш» просвечивает сквозь капсулу, ниже виден только верх «Размер кэша».
- **F-LAY-3 (P0)**: `island.xml:10-81` — капсула 62 dp, вкладки 48 dp; длинная подпись «Боты и приложения» (`labelBots`, `island.xml:68`, 11 sp) переносится в 2 строки и выходит к нижней границе вкладки; на скриншоте [`bots-light-ru.png`](ui-audit/bots-light-ru.png) нижняя строка почти касается края.
- **F-LAY-4 (P1)**: нижняя плашка канала `channelJoinBar` обрезана (см. F-UX-3); вёрстка статьи канала начинается с `y=0` (картинка уходит под статус-бар).
- **F-LAY-5 (P2)**: виджет-карточки фиксированные 96×64 dp (`MiniAppWidgets.kt:38-39`), внутри `WebMiniApp.kt:228-233` заголовок 13sp в одну строку + подзаголовок 12sp до 2 строк; при погодном анимированном фоне (`WeatherAnimView`) облака рисуются поверх области текста и снижают читаемость ([`widgets-crop.png`](ui-audit/widgets-crop.png)).
- **F-LAY-6 (P2)**: на логине много пустого пространства вокруг карточки и нет визуальных подписей полей (только placeholder «Пароль»; поле логина показывает предзаполненное `alice` без подписи «Имя пользователя/домен»). В Telegram/Signal у полей есть постоянные labels/icons.

### 4.8 Accessibility

- **F-A11Y-1 (P0)**: цели касания < 48 dp: чипы фильтров 31 dp, поиск 40 dp, композер 44 dp (см. F-BTN-2).
- **F-A11Y-2 (P1)**: контраст в светлой теме ниже AA: пузырь 1.41:1, вторичный текст 2.67:1, `hg_primary` 3.16:1 (см. F-COL-1/2).
- **F-A11Y-3 (P0)**: семантика выбранных элементов: чипы не выставляют `selected/checked`/stateDescription; `wallScrollDown` имеет неверный `contentDescription="Назад"`; `tabSettings`/`tabBots` озвучивают длинные списки как `contentDescription` при том, что у вкладки уже есть подпись внутри (`labelBots` дублируется в description) — скринридер дважды читает текст вкладки.
- **F-A11Y-4 (P1)**: светлая тема и `windowLightStatusBar=true` в `styles.xml:61,79` (без night-override) приводят к тёмным иконкам статус-бара на тёмном фоне чата; нужно переключать `WindowInsetsControllerCompat.isAppearanceLightStatusBars` по теме/фону.
- **F-A11Y-5 (P2)**: reduced-motion покрыт только в 4 местах (см. F-MOT-1); анимированные виджеты и переходы вкладок не проверяют `ValueAnimator.areAnimatorsEnabled()`.
- **F-A11Y-6 (P2)**: размер шрифта 115% по умолчанию и отсутствие прогона на 200% — риск обрезания в острове, виджетах, шапках; нужно тестировать на 200% и добавить `maxLines`/`ellipsize`.

---

## 5. Проблемы с воспроизведением и непроверенное

1. **Login `AssertionError` из прошлого хендоффа (`build-1713/1720`) на этом прогоне не является UI-дефектом.** При первом запуске с дефолтным DNS эмулятора `xmpp.hydrachat.online` резолвился в `127.0.0.1` (на хосте VPS в `/etc/hosts` прописаны `hydrachat.online` и поддомены на loopback), из-за чего Smack падал на `RemoteXmppTcpConnectionEndpoints.lookup:102`. После перезапуска эмулятора с `-dns-server 8.8.8.8` домен резолвится в публичный `213.171.30.186`, авто-логин прошёл, чаты загрузились. Это среда эмулятора, а не приложение; логика логина в UI-аудите не приговорена.
2. **Чистый вход по паролю не проверялся**: сессия `emu_smoke_1713@localhost` уже была сохранена после перезапуска; пароль тестового аккаунта в репозитории отсутствует. Для проверки логина/регистрации использовался отдельный `app-alice-debug.apk` без отправки формы.
3. **Кнопка «+» виджетов** не открывает диалог, потому что все 2 доступных виджета уже добавлены; это подтверждено кодом (`MiniAppWidgets.kt:325-330`) и отсутствием изменения UI после тапа; тост был слишком коротким для скриншота.
4. **Светлый логин**: не снимался на эмуляторе; вывод о тёмной карточке (`hydra_navy`) сделан по `values/colors.xml:109` и отсутствию `hydra_navy` в `values-night/colors.xml` — требует подтверждения скриншотом после фикса.
5. **Ошибки/краши**: в посещённых сценариях приложение не падало; систематический сбор `FATAL EXCEPTION`/ANR по всем экранам не проводился. Полный список переходов и точные дампы экранов сохранены локально в `/tmp/opencode/hydra-audit/`.
6. **ru-RU**: переключение локали выполнено через `setprop persist.sys.locale ru-RU` + рестарт фреймворка; скриншот RU-логина не успел сняться (adb отвалился на последнем шаге) — RU-экраны чатов/настроек/профиля/ботов/поиска сняты.
7. **Эталоны**: сравнение с Telegram/Signal/WhatsApp/Google Messages/Element — по публичным паттернам и гайдлайнам, свежие скриншоты этих приложений в рамках аудита не собирались.

---

## 6. Вывод и следующие действия

Аудит фиксирует, что дизайн-система Hydra Aurora уже даёт основу (тёмная тема, токены, остров, карточки, типографика Inter), но **светлая тема чата, системные отступы и нижний остров ломают базовую читаемость и компоновку**; к этому добавляются пробелы локализации и доступности. Приоритетный порядок исправлений и критерии приёмки — в [`UI_IMPROVEMENT_PLAN.md`](UI_IMPROVEMENT_PLAN.md).

**Следующие шаги**
1. Взять P0 из плана (6 пунктов) отдельными небольшими PR: `P0-1` (светлая палитра чата + статус-бар), `P0-2` (верхние insets/scrim чата, канала и стены), `P0-3` (нижняя плашка канала и nav inset), `P0-4` (остров и нижний отступ Settings/Chats/Bots), `P0-5` (CTA логина/регистрации и IME), `P0-6` (тач-таргеты и семантика).
2. Добавить в CI проверку контраста (`tools/check_contrast.py` расширить парами светлой темы и пузырей) и `lint` на непереведённые/захардкоженные строки; ручной чек-лист 2 темы × 2 локали × 100/115/150/200%.
3. После P0 — P1 (сырые JSON/события, локализация EN/RU, виджеты, контраст токенов, типографика, статья канала, профиль, поиск/пустые состояния).
4. P2 (RecyclerView, motion/haptics/reduced-motion, единые иконки, добивка хардкод-цветов, полный TalkBack/200% прогон) планировать отдельным циклом без риска для функциональности.
