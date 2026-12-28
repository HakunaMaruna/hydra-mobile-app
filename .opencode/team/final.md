# Итерация Hydra к эталонам Telegram/Discord — итог

Дата: 2026-12-27 (UTC). Ветка: `main`, HEAD `f1c91e1` (наши коммиты встроены в общую историю).
CI: GitHub Actions `build-apk`, run **2041** (`52175074044`, commit `b99c615`) — **success**.
Release: `build-2041`; APK `app-hydra-beta-2041.apk` скачан, установлен на `emulator-5554` и проверен.
Тестовый аккаунт: `qaw4_2726` (пароль в отчёт не выносится).

## Что сделано

### 1. Безопасность
- **JS-мост мини-аппов и виджетов** (`miniapp/WebMiniApp.kt`, `miniapp/WebWidgetView.kt`):
  - `isTrustedOrigin()` проверяется во всех 27 `@JavascriptInterface` методах; fail-closed.
  - разрешён только `https`; не-https/пустой URL не загружается, мост не регистрируется.
  - `pushInitData` пересчитывает доверие (`refreshTrust`) и отправляет данные только доверенному origin.
  - виджетам разрешены только доверенные домены Hydra (`isTrustedWidgetUrl`: hydrachat.online, h2onetwork.pro и поддомены).
- **Криптография** (`util/Crypto.java`):
  - `parsePublicKey` явно валидирует P-256 (secp256r1): тип ключа, параметры кривой, генератор/порядок/кофактор, координаты в поле, уравнение `y²=x³+ax+b`, не-infinity.
  - добавлен тест `CryptoPointValidationTest` (валидный ключ, off-curve, другая кривая, мусор).
- **Общий контент** (`ui/ShareActivity.java`): лимит текста 32 000 символов, только `content://` потоки, лимит вложения 100 МБ.
- **Профиль**: исправлен показ собственного OMEMO-отпечатка на чужом профиле (см. ниже).
- Ранее уже было: `FLAG_SECURE` на всех окнах, очистка локальных данных при logout, `allowBackup=false`, `usesCleartextTraffic=false`.

### 2. Группы и поиск (Telegram-паттерн «пригласить без друзей»)
- `GroupMembersActivity`: ручное приглашение по `@username` / `username` / полному адресу; валидация, нормализация, защита от дублей и ботов/комнат/себя; строка «Добавить @…», IME Done/Enter, сохранение выбранных при повороте.
- `NewGroupActivity`: убрана авто-подстановка username из названия; форма прокручивается, кнопка «Создать» остаётся видимой над клавиатурой (`adjustResize`).
- `NewChatActivity`, `GlobalSearchActivity`: убран показ `@localhost`; корректный `contentDescription` кнопки очистки («Очистить»); устойчивость к JSON `null`; ввод `@username` без ведущей `@`.
- Новые строки добавлены в `strings.xml`.

### 3. Дизайн и UX
- `BottomIsland`: динамический нижний отступ контента под остров + системную навигацию + зазор (`applyContentClearance`), без хардкода 112/128dp; устранена утечка Activity через `WeakReference`.
- `SettingsActivity`, `ProfileSettingsActivity`, `BotsActivity`, `ChatsActivity` и их layout: контент не перекрывается островом/навигацией; убраны `textAllCaps` у русских заголовков; текстовые `›` заменены на `ic_chevron`; исправлен `ic_chevron` (был направлен вниз).
- `HomeActivity`: выбор темы переведён с системного `AlertDialog` на `ModalUi.showListPicker`.
- Мини-апп (`MiniAppHost.kt`):
  - рейтинг в шапке синхронизирован с каталогом (`/api/v1/catalog/{id}`), рассинхрон «4.6/86 vs 3.5/0» исправлен;
  - диалог оценки: «Отправить» неактивна до выбора звезды;
  - отзывы уходят через `CatalogApi.addComment`.
- `MessageAdapter`: у своих сообщений в личных чатах/каналах убрана подпись ником; подпись канала показывается только у чужих постов.
- `ProfileActivity`: свой профиль показывает свой отпечаток; чужой — отпечатки устройств собеседника из `OmemoTrustStore`/`omemoPeerKeys` (или карточка скрыта, если ключей нет), со статусом «проверен / не проверен / ключ изменился».
- `ChatStore`: live-события `events@host` не попадают в память/ленту/превью.

## Коммиты (наши)
- `aaeedfa` fix(security): validate P-256 keys and restrict mini-app bridges
- `0981c48` fix(ui): keep scroll content clear of the bottom island
- `31827ad` fix(groups): invite members by username and clean search labels
- `280f2ea` fix(app): sync mini-app ratings and harden shared content
- `b114f71` docs(team): record security, UI and group iteration
- `80925a0` fix(profile): show peer OMEMO fingerprints instead of own
- `3442dcd` docs(team): finalize W4 QA report and plan status
- `5630dd6` fix(chat): hide own author label in direct chats

Дополнительно параллельная сессия исправила наш ratchet-инцидент коммитом `b99c615` (логирование вместо `catch (Throwable ignored)` в `ProfileActivity`).

## Проверки

### CI
- run **2041** (`b99c615`): unit tests, JaCoCo, ratchet ignored Throwables, build APK, release `build-2041` — **success**.
- `python3 scripts/check_ignored_throwables.py` → 719 при baseline 720, exit 0.
- XML-ресурсы провалидированы, `git diff --check` чист.

### Эмулятор (`emulator-5554`, `com.haligali.messenger.hydrabeta`, build 2041)
Подтверждено:
- авто-вход `qaw4_2726`, список чатов, чат `bob`;
- исходящее `qa_w4_ping` (✓✓) больше не подписано `@qaw4_2726`;
- профиль `bob`: наш отпечаток `2b86…f32b` больше не показывается (карточка скрыта, т.к. ключей собеседника нет);
- свой профиль: свой отпечаток и статус «Сообщения защищены сквозным шифрованием»;
- на build 2037 (тот же код фич): `SettingsActivity` — последний пункт не перекрыт островом; ручное приглашение `bob` в группу без друзей, кнопка «Создать» видна над клавиатурой, авто-username отсутствует; мини-апп VPS — рейтинг `4.6 · 86` совпадает с каталогом, «Отправить» в диалоге оценки неактивна до выбора звезды; `@localhost` в поиске отсутствует;
- W4 baseline: OMEMO init ok, FATAL/ANR/StrictMode = 0.

## Эталоны Telegram/Discord (полный разбор — `reports/W4.md`)
W4 выделил 15 паттернов P0–P2 и топ-5 следующих шагов:
1. Верификация ключей в профиле — **исправлено в этой итерации**.
2. Локализация EN/RU: неполный `values-en` (714/1803 строк), EN/RU-микс на en-устройстве.
3. BotFather: дубли `BotFather` (APP) и `botfather_bot` (BOT), единая карточка бота, `MainButton`/`BackButton` в мини-аппах (сейчас заглушки), серверный бот не всегда отвечает.
4. Непрочитанные/бейдж/свайпы/папки чатов (архив и фильтры уже есть).
5. Контрастная шапка поверх обоев, pinned-сообщения, счётчики канала, topics/форумы, видеозвонки (сейчас звонки только 1:1).

## Остаточные риски и что не сделано
- Локализация `values-en` неполная (глобальный остаток, не регресс итерации).
- В репозитории остаётся публичный debug-keystore для стабильной подписи тестовых сборок; release fail-closed без `HG_KEYSTORE`. Удаление сломает обновления тестовых APK — требует отдельного решения.
- `Crypto.java` (HGENC1): статический ECDH без forward secrecy и legacy-fallback сохранены для совместимости; полноценная замена — OMEMO. Валидация точки добавлена.
- FCM wake-up, групповые звонки, серверные исправления BotFather/модерации — вне клиентской итерации.
- W4 не проверил доставку реального приглашения в созданную группу и события/бейдж на свежем аккаунте.
- В рабочем дереве есть незакоммиченные изменения параллельной сессии (`server-admin/*`, `server/botfather/*`, `landing/*`) — мы их не трогали и не коммитили.

## Артефакты
- Отчёты воркеров: `reports/W1.md` … `reports/W4.md`.
- Ревью: `reviews/R1.md` … `reviews/R3.md`.
- QA-артефакты: `/tmp/opencode/qa-w4/`, скриншоты `/tmp/opencode/s2041_bob_profile.png`, `/tmp/opencode/ng_kbd.png`.
- APK: `/tmp/opencode/apk/app-hydra-beta-2041.apk`.

## Итерация 2 (по «Продолжай»): локализация, MainButton/BackButton, шапка чата
- Коммиты: `3eafb41 feat(i18n): complete English localization`, `c6a6c64 feat(miniapp): wire native MainButton and BackButton`, `13a7123 fix(chat): strengthen header scrim over wallpapers`, `26de738 docs(team): record localization, miniapp and header iteration`, `0be2c68 fix(miniapp): hide host island under mini-app overlay`.
- EN-локализация: `values-en/strings.xml` — 1813 `<string>` (полное покрытие RU-ключей, +1089), 8/8 plurals, `report_reasons`; XML валиден, 0 пропусков/лишних/дублей/расхождений плейсхолдеров/кириллицы; исправлен `omemo_err_no_jid` → «No secure chat address»; `auth_terms_text` восстановлен по R5.
- MainButton/BackButton: `WebMiniApp.kt` — `MiniAppChrome`, volatile-состояние кнопок, `attachChrome`, `applyMainButtonState`, `resetMiniAppUi`, `dispatchMainButtonClick`, `handleBackPressed`, `backButtonSetListener`, `pageGeneration`; `MiniAppHost.kt` — нативная нижняя панель `mainButtonBar`/`mainButton` (52dp, тема, nav insets), chrome без захвата Activity (`bar.post`, `button.context`), переатачивание при restore, скрытие острова хоста под оверлеем (`setHostIslandHidden`) и возврат при minimize/close; `landing/miniapps/hydra-gate.js` — фасад `Hydra.MainButton`/`Hydra.BackButton`, события `mainButtonClicked`/`backButtonClicked`, DOM-обёртка `addEventListener/removeEventListener` для back.
- Шапка чата: `chatkit_activity_chat.xml` (`chatHeaderScrim`, 140dp, не кликабелен), `ChatKitChatActivity.java` (`applyChatHeaderScrimTheme`/`refreshChatHeaderScrim`, тёмная/светлая тема), `bg_chat_header_scrim.xml` (`#FA000000 → #D9000000 → #00000000`).
- CI: run **2048** (`52193545480`, commit `0be2c68`) — **success**; release `build-2048`, APK `/tmp/opencode/apk/app-hydra-beta-2048.apk` установлен на `emulator-5554`.
- Smoke 2048: EN UI полностью (`Chats`, `Search users and chats`, `Bots & apps`, `Launch`, `Rating: 4.6 · reviews: 86`); VPS мини-апп открыт, через CDP `Hydra.mainButtonSetText('Test main'); Hydra.mainButtonShow()` нативная кнопка появилась (`[16,740][464,792]`), остров скрыт; тап по кнопке → `window.__mbClicks=1`; `Hydra.backButtonShow()/SetListener(true)` + системный back → `window.__bbClicks=1`, мини-апп не закрылся; minimize → остров и dock видны; restore → остров снова скрыт, состояние кнопки сохранено; close → остров виден, оверлей закрыт. Scrim шапки на тёмных обоях читаем (`/tmp/opencode/scrim2047.png`); прежние фиксы (fingerprint в профиле, своя подпись, рейтинг, остров настроек, ручное приглашение) подтверждены в 2047/2048.
- Остаточные риски итерации 2: серверные названия/описания мини-аппов и каталога остаются на русском; два BotFather (`botfather_bot` BOT и `BotFather` APP) — серверный каталог; default MainButton «Resume/Продолжить» — компромисс; полный EN для серверного контента и остальные пункты W4 (непрочитанные/папки/свайпы, pinned/topics/видеозвонки, BotFather-меню, звонки) — следующий этап; debug-keystore, legacy Crypto fallback/static ECDH, FCM/group calls — без изменений.
- Артефакты итерации 2: `reports/W5.md,W6.md,W7.md`, `reviews/R5.md,R6.md,R7.md`, `/tmp/opencode/ui2048_*.xml`, `/tmp/opencode/cdp_eval.py`, `/tmp/opencode/apk/app-hydra-beta-2048.apk`.

## Итерация 3 (по «Доделывай»): непрочитанные в списке и в чате
- Коммит: `a0c0b38 feat(chats): add unread filter and unread badge on scroll-down button` (в истории поверх чужого `a7e37be fix(voice): keep screen on during audio recording`).
- Фильтр «Непрочитанные»: `ChatsActivity.java` — чип `unread` между `Channels` и `Archive`, `matchesTypeFilter()` проверяет `ChatStore.unreadCount(c.peer) > 0`, `updateEmptyState()` показывает «Все сообщения прочитаны» / «All messages read» вместо пустого состояния «нет чатов» при пустом результате; строки `filter_unread`/`no_unread_chats` в `values` и `values-en`.
- Бейдж «Вниз (N)»: `chatkit_activity_chat.xml` — `jumpBottom` обёрнут в `FrameLayout` с `ImageButton` + `TextView jumpBottomBadge` (`bg_unread_badge`, `hg_on_primary`), совместимость с `MiniAppHost.updateJumpBottom()` сохранена (`FrameLayout.LayoutParams`); `ChatKitChatActivity.java` — `jumpBottom` тип `View`, бейдж показывается при `pendingUnread > 0` и видимой стрелке, сбрасывается при `scrollToBottom()`.
- Проверено до работы: pinned-панель (`pinnedBar`, `PinnedStore`, `refreshPinnedBar`, `showPinnedList`, `jumpToMessage`) уже реализована — не дублировалась. Swipe-действия (T9) отложены: требуют переноса `ListView` → `RecyclerView`.
- CI: run **2051** (`52234930053`, commit `a0c0b38`) — **success**; release `build-2051`, APK `/tmp/opencode/apk/app-hydra-beta-2051.apk` установлен на `emulator-5554`.
- Smoke 2051: чипы `All/Direct/Groups/Channels/Unread/Archive` все помещаются на 480px ([302,138][370,170] и [378,138][448,170]); тап `Unread` → «All messages read» [159,565][321,595]; возврат `All` → чаты `bob`, `hynews`; открытие `bob` без crash (`logcat -b crash` пуст). Дампы: `/tmp/opencode/ui2051_*.xml`.
- Остаточные риски итерации 3: swipe/папки с групповыми фильтрами, topics/форум, видео/групповые звонки, BotFather-дубли и меню команд (сервер), FCM, debug-keystore, legacy Crypto fallback/static ECDH.

## Итерация 4 (по «Доделывай»): swipe-действия в списке чатов
- Коммиты: `ca7dcc1 feat(chats): add swipe-to-archive and swipe-to-mute gestures`, `30e9d89 fix(chats): cancel pending long-press on swipe gestures`; отчёт задачи `.opencode/team/tasks/T9.md` обновлён.
- Реализация без переноса `ListView` → `RecyclerView` (избежали большого рефакторинга `ConversationAdapter`):
  - `item_chat.xml`: корень заменён на `FrameLayout`, добавлены `swipeBg` и `swipeIcon` под строкой чата.
  - `ChatsActivity.java`: `setupSwipeGestures()` — `OnTouchListener` на списке перехватывает только горизонтальный жест (`|dx| > slop` и `|dx| > 1.5|dy|`), сдвигает строку через `translationX`, подложка/иконка по направлению; порог срабатывания 35% ширины строки, отмена возвращается анимацией в 0.
  - влево: archive/unarchive через `ChatFolders.setArchived` + Toast `chat_archived`/`chat_unarchived` (синий `hg_tag_chat_text` / серый `hg_text_2`, `ic_archive`); вправо: `MuteStore.toggle` + Toast `chat_muted`/`chat_unmuted` (серый / зелёный `hg_primary`, `ic_volume_off`/`ic_volume_on`).
  - Найден и исправлен на smoke баг: `AbsListView` взводит pending long-press на `ACTION_DOWN`, а при перехвате `MOVE/UP` его `onTouchEvent` не вызывается → после свайпа открывалось меню чата. Фикс: `list.cancelPendingInputEvents()` при начале свайпа + защита `swipeFinishedAt` (600 мс) в `setOnItemLongClickListener`.
- CI: run **2053** (`52261604272`, `ca7dcc1`) и run **2054** (коммит `30e9d89`) — **success**; release `build-2054`, APK `/tmp/opencode/apk/app-hydra-beta-2054.apk` установлен на `emulator-5554`.
- Smoke 2054: свайп влево по `bob` → `archived_json=["bob@localhost"]`, строка исчезла из All, меню не открылось; свайп вправо по `hynews` → `m_hynews@conference.localhost=true`, меню не открылось; tap по `webe2e2726` открыл `ChatKitChatActivity`; long-press (700 мс) открыл меню корректно; `logcat -b crash` пуст. Тестовые префы `chat_mute.xml`/`chat_folders.xml` очищены после проверки. Дампы: `/tmp/opencode/ui2054_*.xml`.
- Остаточные риски итерации 4: папки/групповые фильтры, topics/форум, видео/групповые звонки, BotFather-дубли и меню команд (серверная часть), FCM, debug-keystore, legacy Crypto fallback/static ECDH.
- Артефакты итерации 4: `.opencode/team/tasks/T9.md`, `/tmp/opencode/ui2054_*.xml`, `/tmp/opencode/apk/app-hydra-beta-2054.apk`.

## Итерация 5 (по «Приступаем»): меню команд BotFather в чате
- Коммит: `ad0e09d feat(bots): add BotFather quick-command menu in chat`; задача `.opencode/team/tasks/T11.md`.
- Проверено до работы: серверный каталог `/api/v1/catalog` уже не содержит дубль `botfather` (APP) — остались `botfather_bot` (bot) и `botfather_app` (miniapp), поэтому клиентская дедупликация не потребовалась; чужие серверные файлы и коммиты не трогались.
- Реализация: `composer_bar.xml` — `botCommandBar` (`HorizontalScrollView`) + `botCommandList`, скрыты по умолчанию; `ChatKitChatActivity.java` — `setupBotCommandBar()` из `setupBotStartBar()`, показывает чипы корневых команд BotFather (`/newbot`, `/mybots`, `/publishapp`, `/publishwidget`, `/menu`, `/help`) только для `botfather_bot`/`botfather`; тап заполняет композер (`input.setText(cmd)` + focus + `updateSendIcon()`) без автоотправки, чтобы можно было дописать аргументы.
- CI: commit `ad0e09d` вошёл в release **build-2061** (GitHub API был под rate-limit, статус подтверждён по странице релиза `build-2061` с `ad0e09d` и доступному ассету); APK `/tmp/opencode/apk/app-hydra-beta-2061.apk` (62M) установлен на `emulator-5554`.
- Smoke 2061: в чате `botfather_bot` все 6 чипов видны над композером (`/newbot` [8,575][79,606] … `/help` [443,575][480,606]), `/start`-бар и «Open the app» на месте; тап `/newbot` подставил `/newbot` в `input` без отправки сообщения; в обычном чате `bob` панель команд скрыта; `logcat -b crash` пуст. Дампы: `/tmp/opencode/ui2061_*.xml`, скриншот `/tmp/opencode/s2061.png`.
- Остаточные риски итерации 5: меню команд для произвольных ботов пока не подтягивается (серверный `/api/v1/catalog` не отдаёт `commands`, `/api/me/bots` — только свои боты); папки/групповые фильтры, topics/форум, видео/групповые звонки, FCM, debug-keystore, legacy Crypto fallback/static ECDH.
- Артефакты итерации 5: `.opencode/team/tasks/T11.md`, `/tmp/opencode/ui2061_*.xml`, `/tmp/opencode/apk/app-hydra-beta-2061.apk`.

## Итерация 6 (по «Продолжай» / «Доделай»): папки чатов в списке
- Коммиты: `e56608c feat(chats): add custom folder filter strip with unread counters`, `df890ef feat(chats): add move-to-folder action in chat context menu`; задача `.opencode/team/tasks/T12.md`.
- Реализация:
  - `activity_chats.xml`: полоса `folderFilters` (`HorizontalScrollView`) + `folderChips` под `typeFilters`, скрыта пока папок нет.
  - `ChatsActivity.java`: `makeFilterChip()` (общий стиль чипов с ripple), `renderFolderFilters()` (чип «All chats», папки с суммой непрочитанных `ChatStore.unreadCount`, «+ New folder» → `promptCreateFolder(null)`), поле `folderFilter` (AND с `typeFilter`), фильтрация по `ChatFolders.folderOf`, отдельный empty state `no_chats_in_folder`.
  - `chat_context_menu.xml`: пункт `actionFolder` («Move to folder» / «Folder: %1$s») после Pin; `ChatsActivity.showChatMenu` открывает `showFolderPicker(c)`.
  - Строки `no_chats_in_folder`, `chat_folder`, `chat_folder_in` в RU и EN.
- CI: run **2064** (`e56608c`) и run **2065** (`df890ef`) — **success**; APK `/tmp/opencode/apk/app-hydra-beta-2065.apk` (62M) установлен на `emulator-5554`.
- Smoke 2065: на Chats полоса папок скрыта (папок нет); long-press `bob` → меню с «Move to folder»; тап → «Choose a folder» («No folder», «New folder»); создание папки `Work` → полоса папок появилась (`All chats` [16,176][93,208], `Work` [101,176][159,208], `+ New folder` [167,176][267,208]); тап `Work` → в списке только `bob`; тап `All chats` → все чаты (`webe2e2726`, `bob`, `botfather_bot`, `hynews`); `+ New folder` открывает диалог создания; `logcat -b crash` пуст. Тестовый `chat_folders.xml` удалён после проверки. Дампы `/tmp/opencode/ui2065_*.xml`.
- Остаточные риски итерации 6: папки локальные (SharedPreferences, без синхронизации), один чат — одна папка, счётчик непрочитанных локальный; topics/форум, видео/групповые звонки, FCM, debug-keystore, legacy Crypto fallback/static ECDH — без изменений.
- Артефакты итерации 6: `.opencode/team/tasks/T12.md`, `/tmp/opencode/ui2065_*.xml`, `/tmp/opencode/apk/app-hydra-beta-2065.apk`.

## Итерация 7 (по «Потом посмотри почему в github just пропали все посты»): веб-история комнаты
- Диагностика: бот `githubjust-bot` (Docker на `msc`, `/opt/githubjust-bot`) работает и постит раз в час в `githubjust@conference.localhost`; в БД ejabberd `archive` 71 запись (посты с 26.12 + служебные HGVIEW1). Android-клиент историю показывает (26.12+). Проблема была только в веб-клиенте (PWA `app.hydrachat.online`): `openChat` запрашивал MAM комнаты только при пустом кэше, а `fetchMam(peer)` слал запрос в личный архив без `to` и с фильтром `with=roomJid` (в архиве комнаты from=room/nick → 0 результатов), поэтому виделись только посты текущей сессии (7), а при пустом кэше канал выглядел пустым.
- Фикс (`9e0d03e fix(web): load full MUC MAM history without with-filter`): в `server-admin/web/app.js` `fetchMam` для MUC добавляет `to=roomJid` и не ставит `with`-фильтр; `openChat` для комнат всегда однократно запрашивает MAM (`mamRoomsRequested`), объединяет с живыми сообщениями и рендерит; `logout()` очищает `mamRoomsRequested`; `server-admin/web/sw.js` — `CACHE = 'hydra-web-v20'`.
- Деплой: бэкапы `app.js.bak-20261228-151207-mamrooms` и `sw.js.bak-20261228-151207-mamrooms` на msc; `app.js` (`c64f6574`) и `sw.js` (`4450278f`) установлены в `/opt/haligali-server-admin/web`, прод отдаёт те же md5.
- Проверка на проде (чистый профиль chrome-headless, qaw4_2726): открытие `githubjust` → 47 элементов, старый пост `morluto/rea` (26 декабря) и новый `files-community/Files` (11:59) на месте; переключение bob ↔ githubjust и `location.reload()` — по-прежнему 47 без дублей; JS-ошибок нет.
- Остаточные риски: в веб-истории показывается последняя страница MAM (max=100, RSM-догрузка старых при скролле не реализована); остальные пункты W4 (topics/форум, видео/групповые звонки, FCM) и известные ограничения безопасности без изменений.
- Артефакты итерации 7: `/tmp/opencode/chrome3.log`, `/tmp/opencode/chrome-web3` (чистый профиль), бэкапы на `msc`.
