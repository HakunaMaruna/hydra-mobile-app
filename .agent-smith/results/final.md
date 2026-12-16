# Итог: группы и каналы — эталон Telegram → Hydra (этап 3)

Полный синтез: `smiths/smith-root/outbox/result.md`.
Аудит кода: `smiths/smith-root/private/audit-hydra-groups-channels.md`.
Эталоны: `private/etalons-tg-ux-flow.md`, `etalons-tg-rbac-moderation.md`,
`etalons-tg-advanced.md`, `etalons-tg-data-network.md`,
`etalons-group-messages.md`.

## Сделано и выпущено
- Право писать в группах (FillableForm, роль оккупанта, приоритет прав,
  авторемонт сломанных комнат) — `1057fee`, `931636e`.
- Фото комнат через MUC vCard (XEP-0486), создание/смена/удаление, синхронизация.
- Заголовок отправителя в группах, GROUP → инфо комнаты (не профиль),
  guard `@conference.`, QR группы/канала + QR инвайт-ссылок, DM из профиля —
  `48cc0a7`.
- Релиз **v1.0.10** (тег, APK, latest), зеркала на versionCode **1012**.
- CI: `build-apk` для `48cc0a7` — success.

## Ключевые выводы аудита
- Хранилище чат-центричное (peer-keyed), но нет таблиц members / read_state /
  invites / topics / sync_state; инвайт-токены клиентские, сервер их не проверяет.
- Права — только аффилиации/роли; гранулярные права и пер-медийные ограничения
  на stock mod_muc недостижимы (не имитировать).
- Автоудаление — клиентский отзыв с устройства отправителя; TTL нужен серверный.
- Просмотры, аудит, slow mode, заявки на вступление — только своими модулями.
- Carbons отбрасываются (~4806) — оптимистичная отправка и мультидевайс страдают.

## План
- **MVP (сейчас):** sender header polish (аватар+цвет), счётчик упоминаний,
  превью комнаты, pinned-баннер. Остальное из MVP уже сделано.
- **V2:** `mod_hg_invites`, `mod_hg_readstate`, `mod_hg_audit`, `mod_hg_views`,
  slow mode, серверный TTL, roster+пагинация, передача владения, sync-курсор.
- **V3:** гранулярные права, топики, скрытые списки, опросы.

## Не имитировать
Защита контента, анонимный админ/send-as, peek истории, гранулярные права без
серверной проверки, просмотры без модуля, 7-дневная передача владельца.

## Дополнение 2026-12-15: task-delivery — Bob→Alice и пропажа истории

Полная диагностика: `smiths/smith-root/private/delivery-diagnosis.md`.

**Причина:** сервер получал всё (архив симметричен), терял клиент. XEP-0198 был
отключён и каждое переподключение строило новое соединение → сообщения писались
в мёртвый сокет, а ejabberd держала сессию и mod_offline не работал (spool пуст).
MAM-backfill ломался о лимиты, курсор без верхней границы и дедуп по archive id
(в архиве до 14 копий одного origin_id). Resend-шторм — из-за квитанций,
терявшихся вместе с сессиями, и INSERT IGNORE в markDelivered. История у Bob
пропала из-за clear-for-both (2026-12-13) + серверного пурджа по префиксу +
HistoryDedupe по URL + вечно-пустого Room-load после 3 неудач.

**Фикс (коммит `6f719f2`, CI run 49604589911 — success; серверный бим задеплоен smith-002):**
XEP-0198 resume тем же соединением; gap-окно MAM с верхней границей и дедуп по
stanza id; статусы SQL UPDATE; авторесенд <30 мин → дальше −1; «Очистить у себя»
отдельно от «у обоих», контрол только с числовым штампом; медиа-дедуп не трогает
разные stanza id; Room-load ретраится всегда.

**Осталось:** тест на устройстве; hydranews layout проверить на устройстве.

## Дополнение 2026-12-15 (вечер): v1.0.11 + MVP групп/каналов

- **Релиз v1.0.11 опубликован** (тег, APK 14 304 356 байт, latest→v1.0.11; пин 12/1.0.11).
- **MVP п.6–9 сделан** (коммит `65ed377`, GitHub CI success): аватарка+цвет отправителя,
  счётчик упоминаний (Room v8), disco-превью комнаты до вступления, список пинов
  с честной пометкой «на этом устройстве». Зеркала — тестовый канал 1017.
- Сборки только на GitHub Actions. На устройстве проверить: Bob→Alice при рваной
  сети, превью закрытой комнаты (disco может отказать — fallback), hydranews layout.
- Отдельно: внешний аудит `docs/CODE-AUDIT-2026-12-15.md` (756444a) — P0 по TLS/
  OMEMO/подписи релиза; в эту задачу не входил, нужна отдельная работа.

## Дополнение: настройки группы + V2 mod_hg_invites (фаза 1)

- «Группа открывалась как настройки канала»: фикс `f4783b0` (CI ✓) — детект типа
  по disco-флагу moderated + групповые подписи/карточки на экране комнаты.
- **V2 mod_hg_invites задеплоен и проверен на проде**: серверные токены инвайтов
  (только SHA-256 хеши), срок/лимит/отзыв, pending-заявки с approve, атрибуция.
  Команды `ejabberdctl hg-invite-*`; бим собран только в GitHub Actions (OTP27).
- Фаза 2: server-admin API + клиент на серверных токенах вместо локальных.

## Дополнение 2026-12-15 (утро): аудио + UI fixes + bot onboarding


**Аудио-URL fix** (commit в main `4d7f327`):
- `MediaStore.java:38`: `UPLOAD_URL` с IP `201.8.90.241` → hostname `hydra.h2onetwork.pro`.
- Android `network_security_config` блокирует cleartext traffic; domain-config
  для `hydra.h2onetwork.pro` + `backup.h2onetwork.pro` теперь пропускает соединение.
- Проблема: аудио-сообщения Bob→Alice не воспроизводились на Android 9+ из-за
  ошибки "Cleartext traffic not permitted".

**Маршрутизация sendMessage** (commit `4d7f327`):
- `XmppManager.java:3884`: убран `XmppManager.isConferenceJid(toBareJid)` из условия.
- Раньше любое JID с "conference" ошибочно маршрутизировалось в channel sending.
- Теперь `ChatStore.isChannel(toBareJid)` используется корректно, а тип комнаты
  вычисляется через `detectRoomType` (диско-флаг `muc#roomconfig_moderatedroom`) и
  хранится в `ChatStore.types`.

**Перемещение visibilityBadge** (commit `4d7f327`):
- `item_chat.xml`: `visibilityBadge` (public/private пометка) перемещен с левой
  стороны на правую — теперь он появляется **после времени последнего сообщения**, а
  не рядом с названием чата. Это устраняет наложение на названия групп и каналов.

**Bot onboarding** (уже в коде, commit `c560f25`):
- `/start` в чате с ботом показывает приветствие и не создает тикет.
- Тикет создается только при первом реальном сообщении (текст, фото или документ).
- Кнопка `/start` добавлена в интерфейс (botStartBar) — tap sends /start и скрывает бар.
- Support bot: `/start` и `/help` только приветствие, unknown commands — guidance only.

## Языковая настройка (12 декабря 2026)

- **Глобальный язык**: Русский (РУС) — включен permanently
- **Locale**:  — применен ко всей коммуникации внутри Agent Smith framework
- **Протокол**: все задачи, отчеты, коммиты ведутся на русском
- **Перевод**: при необходимости используется английский как технический язык для идентификаторов


## Дополнение 2026-12-15 (вечер): «не могу писать в группу» + CertificateException

Скриншот релиза: открытая группа (`ch1797346409604@conference.localhost`,
сервер: `moderated=false`) показывалась read-only каналом, тост —
`CertificateException: Hostname...`.

- **ownOccupant никогда не находил себя** (главный баг): сравнивался наш bare JID
  с `full.asBareJid()`, а это всегда JID комнаты. Итог: `isOwnParticipant`
  всегда false → обычный участник группы не мог писать; `detectRoomType`
  падал в CHANNEL; repair CHANNEL→GROUP не срабатывал. Фикс: `ChannelRoles.ownOccupant`
  (real JID или ник = username), тот же матчинг в resolve/isOutcast.
- **sendMessage маршрутизация**: в `4d7f327` ошибочно убрали conference-check →
  GROUP-сообщения шли direct-путём (type=chat на bare JID комнаты) и терялись.
  Восстановлено: все conference JID → MUC-отправитель; reply-цитата теперь
  пробрасывается в MUC (раньше терялась и там).
- **TLS**: на origin уже сделан правильно (audit #1) — хост `xmpp.hydrachat.online`,
  SecurityMode.required, верифаер на TCP-хост. Наш дубль снят, взят origin.
- **detectRoomType**: unknown больше не форсит CHANNEL при stored GROUP;
  второй источник — MUCOwner-конфиг-форма; repair при join поллит occupants.
- **UI**: refresh() переразрешает права при починке типа CHANNEL→GROUP
  (троттлинг 3с), композер разблокируется без переоткрытия чата.
- **Релиз v1.0.13 опубликован** (тег на `386b188`, APK hydra-1.0.13.apk 12 480 670 байт, latest→v1.0.13). Первый проход упал на lintVital: duplicate `@+id/pinIcon` от переноса бейджа — убран, пересборка зелёная. Подпись: debug-fallback (HG_KEYSTORE_B64 не задан, audit #5).
- **Релиз v1.0.14 опубликован** (APK + latest.json в ассетах; содержит OMEMO-фикс `493f543`).
- **Гонка релизов**: `release-hydra` существовал в ДВУХ workflow (release-hydra.yml и job в build-apk.yml) — оба собирали свой APK и клали в один ассет `--clobber`, отчего latest.json указывал на хэш чужой сборки (зеркало: SHA mismatch). Исправлено вручную для 1.0.14 (манифест пересчитан от фактического ассета), дубль-job удалён из build-apk.yml — единственный издатель release-hydra.yml.
- **Шифрование DM (alice↔dslonim)**: архив — сотни HGKEY1/мин. Петля: decrypt-fail сносил ключ + force-announce в обход троттлинга, вторая сторона отвечала так же. Фикс: floor 10с внутри announceKey(force) для всех вызывающих; архивный decrypt-fail больше не сносит текущий ключ. ⚠️-плейсхолдеры лечатся повторной доставкой того же stanza при MAM-синке.
- **hydranews «группа»**: параллельный фикс `42e1db7` (stored-тип авторитетен, CHANNEL не перетипируется от роли participant, one-time repairLegacyRoomKinds, kind в invite reason) — вошёл в эту же сборку; свой вариант детекта снят во избежание дубля.
- **Бейдж «Публичная» в списке чатов**: перенесён в строку времени (слева от времени, верхний правый угол).
- **Релиз v1.0.15 опубликован** (APK 12 484 382 байт + latest.json, sha манифеста == ассету — гонки издателей больше нет; зеркало: hydra 1.0.15 vc15). Содержит: crypto-фикс петли ключей (`1892e79`), бейдж у времени + пин 15 (`9e2d1bf`), parallel `42e1db7` (каналы остаются каналами).
- **Инвайты не создавались** (клиент писал `<create><create room=.../></create>`): клиентский IQ-строитель чинит атрибуты на родном элементе; серверный `mod_hg_invites` распаковывает вложенный элемент (бим задеплоен, ejabberd здоров) — установленные сборки заработали без обновления.
- **OMЕМО dslonim→alice**: fallback-тело «doesn't seem to support» сохранялось раньше расшифровки и дедупило настоящий текст. Фикс: прямой decrypt в handleIncoming (live + MAM replay), ⚠️-плейсхолдер при неудаче, heal уже сохранённых fallback/плейсхолдеров через ChatStore.healMessageText.
- **Релиз v1.0.16 опубликован** (APK 12 484 390 + latest.json, sha сходится, зеркало hydra 1.0.16 vc16). Бейдж у времени, инвайт-пикер +12dp от скроллбара, адрес группы — фирменная модалка dialog_input_name/ModalUi.
- **Инвайты E2E**: вложенный IQ падал на `bad_room` — raw codec держит xmlns в attrs внешнего элемента. Распаковка исправлена (бим задеплоен повторно), сырой slixmpp-клиент: NESTED и FLAT оба минтят токен. Тестовые юзер/комната убраны.
- **Диплинк-превью**: EntityLinks (web/hydra:///subdomain/@mention) + entity-карточка в MessageAdapter (чаты/комментарии/посты), join-токены redeem'ятся перед входом. Стрелка вниз в DM: отступ от высоты композера.
- **Релиз v1.0.18 опубликован** (APK 12 492 506 + latest.json, sha сходится, зеркало hydra 1.0.18 vc18).
- **Круглые аватарки (1.0.19)**: у authorPhoto/entityPhoto не было фона и outlineProvider — clipToOutline резал по прямоугольнику. Добавлены background=@drawable/avatar_bg и outlineProvider=background (тот же приём, что в item_chat/каталогах); комментарии рендерятся тем же MessageAdapter — один фикс на группы, комментарии, стену и DM. Заодно groupPhotoPreview при создании группы.
- **Медиа по HTTPS (1.0.19)**: медиа-стор жил на http://hydra.h2onetwork.pro:8081, а манифест запрещает cleartext — вся отправка медиа (голосовые и не только) падала с Cleartext HTTP traffic. Caddy на hydra.h2onetwork.pro проксирует /upload и /files/* на haligali-media:8081 (задеплоено, живой тест загрузки успешен); PUBLIC медиа-сервера, UPLOAD_URL клиента и botapi переведены на https; лимит загрузок берёт реальный IP из X-Forwarded-For. Старые URL (http IP:8081) переписываются на https-хост в MediaStore.normalizeDownloadUrl при скачивании.
- **Релиз v1.0.19 опубликован** (APK 12 492 510, sha 1eabf7c1de77…, манифест и зеркало совпадают). Эталон отката: тег v1.0.19 (efe6e1a); прошлый эталон v1.0.18 сохранён.
- **Навыки**: создан @lang (общение и отчёты только на русском) и @noserver (все сборки только на GitHub Actions) в ~/.agents/skills/ с симлинками в ~/.config/opencode/skills/.
- **Скрытый бот в каталоге (фикс, 1.0.20)**: у `hydra_updates_bot` в bots.json не было ключа `public`, и fail-open цепочка (panel API → генератор catalog.json → клиент optBoolean(…,true)) показывала его всем. Теперь fail-closed на всех слоях; запись бота исправлена под flock; генератор каталога повешен на cron */15; зеркало на бэкапе тоже фильтрует приватных. Живая проверка: бота нет ни в panel API, ни в статическом catalog.json, ни в зеркале.
- **Теги и поиск (1.0.20)**: поле «Теги» в настройках каналов/групп (панель POST /api/me/rooms/tags с проверкой owner/admin; локальное зеркало ChannelSettings) и в профиле бота (/settags). Общий SearchTokens: токены, AND, #тег-фильтры, веса полей, ё→е; применён в каталоге ботов, каталоге каналов и списке чатов. Серверный поиск/FTS не нужен: каталоги целиком в памяти клиента.
- **Релиз v1.0.20 опубликован** (APK 12 515 946, sha 5ea38e68…, latest.json и зеркало backup.h2onetwork.pro совпадают, vc20). Эталон отката: тег v1.0.20; прошлый эталон v1.0.19 сохранён.
