# Анализ: XMPP vs Matrix для HaliGali / hydra-mobile-app

Прогон на живом Synapse 1.167 (pip `matrix-synapse==1.167.0`, `server_name=localhost`,
порт 8008, SQLite), скрипты-верификаторы: `spike.py` (27 проверок), `spike2.py` (10),
`spike3.py` (8), `spike4.py` (9), `spike5.py` (8) — **62/62 проверки пройдены**.
Скрипты и отчёт-черновик: `/tmp/opencode/matrix-spike/`.

## 1. Исходные данные проекта

| Компонент | Текущее решение |
|---|---|
| Мобильный клиент | Android, Java 17, `minSdk 26`, `compileSdk 34`, AGP 8.5.0 |
| Транспорт | Smack 4.5.0; основной оверлей — `XmppManager.java` (~4752 строки, ~130 публичных членов, 110 вызовов `XmppManager.get(...)` в 29 файлах); UI ~50 файлов / ~20.8k строк; `ChatStore` ~1573 строки |
| Сервер | ejabberd (включая `mod_hg_clear.erl`) |
| Admin/backend | `server-admin/api.py` (3078 строк, 59 упоминаний ejabberd), `server/botapi/botapi.py` (903, slixmpp), `server/botfather/botfather.py` (709) |
| Медиа | собственный сервер `http://201.8.90.241:8081`, заливка зашифрованного байта; в сообщение попадают URL + ключ (AES-GCM, ключ 32 байта) |
| Ботпротокол | кастомный текст (`HGBBTN1:`, `HGDEL1:`, …) — переживёт перенос в `org.haligali.*` полях события |
| E2EE | OMEMO сейчас отключён в 1:1; собственный ECDH+AES-GCM без forward secrecy; каналы — plaintext |

## 2. Что Matrix закрыл без переписывания UI

Все основные фичи продукта имеют нативное соответствие в Matrix Client-Server API
и проверены на живом сервере:

| Фича | Matrix-эндпоинт/механика | Статус проверки |
|---|---|---|
| Логин по паролю, список устройств | `/login`, `/devices` | 27 |
| Мультидевайс (сессии, логаут одного устройства) | `/devices` + `POST /logout` | 10 |
| Поиск пользователей | `/user_directory/search` | 27 |
| DM-комната + инвайт + `m.direct` | `createRoom` trusted_private_chat + join | 27 |
| Каналы: broadcast (power levels) | `m.room.power_levels`, проверено что bob без прав получает 403 | 27 |
| Каналы: бан/разбан | `/rooms/{id}/ban`, `/unban` | 27 |
| Каталог каналов / алиасы | `publicRooms`, `/directory/room/{alias}` | 27 |
| Пространства (для каналов) | `m.space` + `m.space.child` | 27 |
| Отправка и доставка в комнате | `PUT /rooms/{id}/send/m.room.message` | 27 |
| История и пагинация | `/rooms/{id}/messages?dir=b`, сквозные `from`-токены | 10 |
| Редактирование | `m.replace` (relates_to) | 27 |
| Реакции | `m.annotation` | 27 |
| Треды (комментарии к постам канала) | `m.thread` + `m.in_reply_to` | 27 |
| Redaction | `/rooms/{id}/redact/{eventId}` | 27 |
| Read receipts, unread-количества | `/rooms/{id}/receipt/m.read`, `unread_notifications` | 27, 9 |
| Typing | `PUT /rooms/{id}/typing/{userId}` | 27 |
| Presence | `PUT /presence/{userId}/status` | 9 |
| Поиск по сообщениям (незашифрованные комнаты) | `/search` (room_events) | 9 |
| Медиа | `/_matrix/media/v3/upload` | 27 |
| Push-регистрация (pusher) | `POST /pushers/set` | 10 |
| Кастомные поля в событиях | любые `org.haligali.*` в `content` | 27 |
| Теги/закрепы | `/user/{uid}/rooms/{rid}/tags` | 9 |

Данные замера (Synapse 1.167, реальное время на этой машине):

| Измерение | Значение |
|---|---|
| Доставка сообщения через long-poll sync | ~0.21 с от отправки до пробуждения получателя |
| Отправка 60 сообщений подряд | без ошибок |
| Пагинация истории (20 на страницу) | 70 событий за 5 страниц, сквозные токены |
| Initial sync, 20 комнат | ~91.6 КБ |
| Инкрементальный sync | ~140 байт |
| Sync с `timeline.limit=1` | ~58.8 КБ (в основном state комнат; лечится lazy-load members и фильтрами) |
| AAR `matrix-android-sdk2` 1.6.62 | 9.4 МБ |
| AAR rust SDK `sdk-android` 26.12.02 | 95.8 МБ (все ABI, JNA, kotlinx-coroutines 1.7.3, kotlin-stdlib 1.9.25) |

## 3. Что Matrix НЕ закрыл (и почему)

1. **«Доставлено» на каждое сообщение.** Ack отправки = сервер принял событие.
   Отдельного per-message delivery receipt в спецификации нет. Есть read receipts
   (`m.read`) и `unread_notifications`. Для «доставлено» нужен свой receipt-тип.
2. **«Очистить историю у обоих».** Нет серверного purge для всех участников.
   Ближайшее: redaction всех событий (локальные копии у клиентов не удаляются)
   и room upgrade + retention policy.
3. **Импорт истории из XMPP.** `?ts=` для бэкдейтинга Synapse учитывает только
   appservice (`requester.app_service_id`). Админу и обычному пользователю — игнорирование.
   Значит миграцию истории нужно делать через appservice-импортёр (matrix-import)
   или прямую загрузку в БД; per-user export API нет.
4. **Каталог каналов требует конфига сервера.** По умолчанию Synapse **отклоняет**
   публикацию комнаты в каталог (`room_list_publication_rules` без прав = deny).
   Нужно задать правила (например `user_id: "*"`, `alias: "*"`, `room_id: "*"`,
   `action: allow`) и алиас.
5. **Медиа: неавторизованный download мёртв.** По умолчанию Synapse отдаёт 404 на
   `/_matrix/media/v3/download/...`; рабочий путь —
   `/_matrix/client/v1/media/download/{server}/{id}` с access token. Пайплайн
   `MediaStore` и веб-страницы нужно переделать (токен + authenticated media).
6. **Rate limits по умолчанию мешают ботам/шлюзам.** `rc_login`, `rc_room_creation`,
   `rc_joins`, `rc_invites` нужно поднимать для бот-API и фоновых фетчей.
7. **Поиск по сообщениям работает только в незашифрованных комнатах** (server-side
   search). В E2EE-комнатах результаты — у клиента.
8. **Боты** в Matrix — обычные пользователи или appservice. Инлайн-кнопки переходят
   на кастомный `content` (у нас уже есть такой протокол).

Подтверждения E2EE из spike3 (все 8):

- загрузка device keys (`m.olm.v1.curve25519-aes-sha2`, `m.megolm.v1.aes-sha2`);
- one-time keys (`signed_curve25519:<device_id>`), query чужого устройства, claim;
- to-device `m.room.encrypted` событие;
- megolm key backup (версия + сессия);
- cross-signing (master key, self/user signing) — с настоящим Ed25519-скриптом;
- создание зашифрованной комнаты (`m.room.encryption`, megolm).

Админ-API Synapse (spike5, все 8):

- создание пользователя, смена пароля, деактивация (логин после деактивации — 403);
- список/удаление устройств; whois.

## 4. SDK и сборка (проверено намеренно)

- `org.matrix.android:matrix-android-sdk2` (1.6.62): AAR 9.4 МБ, Realm 10.19,
  Kotlin 1.9.24, Dagger, WorkManager. **Но**: классы этого AAR собраны с Java 21
  (class file major 65). Проект с JDK 17 (`javac -source/-target 17`) не может
  компилировать код, ссылающийся на эти классы («bad class file: wrong version 65»).
- Версии SDK ≤ 1.6.10 (и 1.5.x) — Java 11 (major 55), совместимы с текущим JDK 17.
- 1.6.36+ тянет `androidx.core 1.16`, а оно требует **AGP ≥ 8.6 и compileSdk ≥ 35**
  (проверено намеренно: AAR metadata check падает на AGP 8.5/compileSdk 34).
- rust SDK `org.matrix.rustcomponents:sdk-android` 26.12.02: AAR 95.8 МБ, требует
  Kotlin (kotlin-stdlib 1.9.25, coroutines 1.7.3, JNA 5.18.1). Это добавляет Kotlin
  во «Java-only» проект.
- minSdk 26 подходит обоим SDK.
- Сборочная среда этой песочницы: JDK 21 не запускается (PaX), поэтому проверку
  версии с Java 21 классами здесь сделать нельзя; проверка линковки API
  выполнена на версии 1.6.10 (проект с JDK 17/compileSdk 34 не проходит
  AAR metadata для 1.6.36+). На версии 1.6.10 скопированная в /tmp проект с
  зависимостью `org.matrix.android:matrix-android-sdk2:1.6.10` и
  компилируемым probe-классом (`Matrix`, `MatrixConfiguration`, `Session`)
  успешно проходит `:app:compileHydraDebugJavaWithJavac` под текущим JDK 17.

## 5. За и против миграции XMPP → Matrix

### За (только стратегические причины)

1. **E2EE на уровне протокола**: Olm (device keys + one-time keys) и Megolm
   (room encryption, key backup, cross-signing) работают на сервере; клиент получит
   это из SDK (matrix-android-sdk2 или rust SDK). Сейчас E2EE отключён в 1:1
   (`if (false && encryptOn ...)`) и есть собственный крипт без forward secrecy.
2. **Мультидевайс и push из коробки**: устройства, сессии, pushers, пуш-события.
3. **Стандартные каналы, модерация, история, redaction** — уже в Matrix.
4. **Решение проблемы каналов в каталоге** — `publicRooms` + алиасы (после настройки
   `room_list_publication_rules`).
5. **Единый стандарт для серверов** (Synapse + appservice) вместо ejabberd +
   docker-exec вызовов.

### Против

1. **Стоимость миграции**: транспортный оверлей (`XmppManager`, 4752 строки,
   ~130 публичных членов, 110 вызовов в 29 файлах) заменяется новой `MatrixManager`
   с тем же интерфейсом; нужно сопоставить ~130 API: каналы (MUC→комнаты с power
   levels), история (MAM→`/messages` + локальный ChatStore), медиа (свой сервер
   остаётся), боты (Telegram-подобный протокол → кастомный content), серверные
   сервисы (`server-admin`, `botapi`, `botfather`) переписываются под Synapse
   admin API / appservice.
2. **Потеря функциональности**: per-message delivered, двунаправленная очистка
   истории, импорт истории из XMPP (нужен appservice-импортёр).
3. **Требования к среде**: реальный домен + HTTPS (сейчас cleartext HTTP,
   `usesCleartextTraffic=true`; Matrix-клиент требует HTTPS), Postgres (или другие
   нативные данные), push-gateway (Sygnal и т.п.) для доставки пушей.
4. **Toolchain**: для актуальных версий SDK нужен AGP 8.6 + compileSdk 35 и JDK 21
   (для 1.6.36+) либо выбор старой версии 1.6.10 (Java 11 bytecode) — это
   либо даунгрейд тулчейна, либо деградированный SDK.
5. **Размер бинарного**: rust SDK AAR 95.8 МБ против 9.4 МБ у matrix-android-sdk2.

### Сравнительная оценка

| Критерий | XMPP сейчас | Matrix (после миграции) |
|---|---|---|
| Стабильность/надёжность | нестабилен (полсокеты, half-open socket), но контролируем | стабилен, но новые риски (новый сервер, push, TLS) |
| E2EE | отключён в 1:1, собственный ECDH без forward secrecy | нативно Olm + Megolm (с forward secrecy), multi-device key backup |
| Мультидевайс | сложно (XMPP push/XEP-0350), нестабильно | из коробки |
| Каналы/модерация | MUC, собственные | power levels, ban, каталог, алиасы |
| История | MAM | `/messages` + токены; импорт из XMPP нужен appservice |
| Боты | Telegram-подобный протокол + slixmpp | кастомные события + appservice |
| Пуш | через сервер | пusher + push-gateway |
| Разработчик | 1 транспортный слой | 2 (Matrix SDK + Synapse) + серверные сервисы |

## 6. Рекомендация

Переписывать с XMPP на Matrix имеет смысл, **только если главная цель** —
E2EE на уровне протокола, мультидевайс, push из коробки и интероп с экосистемой
Matrix (Element и т.п.). Если цель — «чинить нестабильность XMPP», дешевле
продолжить чинить XMPP: спайк показал, что Matrix не добавит стабильности сам по себе,
а потребует нового сервера, TLS, Postgres, push-gateway и переписывания трёх
серверных сервисов.

При миграции, порядок работ:

1. Зафиксировать контракт `MatrixManager` (тот же API, что у `XmppManager`),
   чтобы UI и `ChatStore` не менялись (слои 29 файлов, 50 файлов UI).
2. Поднять Synapse + конфиг: `room_list_publication_rules`, rate limits,
   media (authenticated), TLS.
3. Заменить транспортные слои: `App.java`, `XmppManager.java`, `OmemoSupport.java`;
   `ChatStore` остаётся кэшем (initial sync ~90 КБ на 20 комнат — приемлемо).
4. Перевести боты и admin: `botapi.py`, `botfather.py`, `server-admin/api.py`
   на Matrix client API / admin API / appservice.
5. Мигрировать историю через appservice-импортёр.
6. E2EE: включить Olm/Megolm в SDK, решить медиа (свой сервер или `EncryptedFile`).
7. Заполнить пробелы: per-message delivered (custom receipt), двунаправленная
   очистка (redaction + retention), push (push-gateway).
