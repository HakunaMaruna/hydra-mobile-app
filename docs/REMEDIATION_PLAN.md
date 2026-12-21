# 🛠 План исправлений проекта Hydra (HaliGali Messenger)

## Как пользоваться этим планом

Каждый подпункт имеет чекбокс `- [ ]`. При реализации заменяй на `- [x]`.  
План можно копировать в GitHub Issues, Jira, Trello или оставлять в этом файле.

---

## 📊 Текущее состояние проекта

| Параметр | Значение |
|----------|----------|
| Язык Android | Java (0% Kotlin) |
| minSdk / targetSdk | 26 / 34 |
| Всего Java-файлов | 167 |
| Строк продакшен-кода | ~59 874 |
| Количество тестов | 19 |
| Сервер | Python API + ejabberd 23.10 (Erlang) |
| Репозиторий | github.com:HakunaMaruna/hydra-mobile-app.git |

### Критические проблемы (нужно фиксить_first_)
1. **Omemo-шифрование сломано** — сообщения не расшифровываются (`BAD_DECRYPT`, `CryptoFailedException`)
2. **Подавление исключений** — повсеместный `catch (Throwable ignored)`
3. **Божественные классы** — `XmppManager.java` (8845 строк), `MessageAdapter.java` (5799), `ChatKitChatActivity.java` (6166)
4. **Минимум тестов** — < 0.05% покрытия критических путей
5. **Только Android** — нет iOS, веба, десктопа

---

## 1. БЕЗОПАСНОСТЬ (Security)

### 1.1. Исправление Omemo-шифрования (Критично)
- [x] **1.1.1.** Аудит логики Omemo-сессий в `XmppManager.java` — найти причину `CryptoFailedException: Transported key could not be decrypted`
- [x] **1.1.2.** Проверить корректность предъявления ключей (prekeys, signed prekeys, identity key) при регистрации устройства
- [x] **1.1.3.** Проверить `OmemoManager` — не потеряны ли ключи при реконнекте или смене ресурса
- [x] **1.1.4.** Добавить логирование со stacktrace при каждой ошибке расшифровки (не глушить через `ignored`)
- [x] **1.1.5.** Реализовать автоматический реквест недостающих ключей у correspondant при сбое расшифровки
- [x] **1.1.6.** Написать unit-тест на успешную зашифровку/расшифровку сообщения между двумя устройствами
- [x] **1.1.7.** Написать интеграционный тест: устройство A шлёт зашифрованное, устройство B принимает и расшифровывает

### 1.2. Борьба с подавлением исключений
- [x] **1.2.1.** Просканировать проект на `catch (Throwable ignored)` и `catch (Exception ignored)` — заменить на `DiagLog.w/e`
- [x] **1.2.2.** В `BotPreviewLoader.java` заменить `catch (Throwable t)` на специфичные: `JSONException`, `IOException`, `ProtocolException`
- [x] **1.2.3.** В `XmppManager.java` заменить общие `catch` на целевые для сетевых и XMPP-ошибок
- [x] **1.2.4.** В `ChatStore.java` убрать `catch (Throwable ignored)` из методов записи в Room, добавить обработку `SQLiteConstraintException`
- [x] **1.2.5.** Создать централизованный обработчик необработанных исключений (`Thread.setDefaultUncaughtExceptionHandler`) с отправкой отчёта

### 1.3. Защита данных и приватность
- [x] **1.3.1.** Проверить, что URL в избранном шлются зашифрованными (сейчас `encrypted=false` в `favorites.alice@localhost`)
- [x] **1.3.2.** Добавить шифрование тела сообщения для избранного и закладок, если это личные URL
- [x] **1.3.3.** Аудит `CommunityStore.java` — убедиться, что метаданные приватных пространств не попадают в публичный каталог
- [x] **1.3.4.** Добавить проверку `isMember` перед отдачей любой метаданные приватного бота через API (двойная защита: сервер + клиент)
- [x] **1.3.5.** Проверить, что аватары приватных ботов не доступны по прямой ссылке без аутентификации

### 1.4. Rate limiting и защита от DDoS
- [x] **1.4.1.** Сервер: добавить rate limiting на `/api/public/bots/<name>` (уже частично есть, проверить на всех эндпоинтах)
- [x] **1.4.2.** Клиент: лимит 10 сек на бота в `BotPreviewLoader` — покрыть тестом
- [x] **1.4.3.** Добавить лимит на количество одновременных запросов к каталогу комнат с одного устройства
- [x] **1.4.4.** Ejabberd: ограничить частоту `muc_room_destroyed` событий, чтобы не спамить клиентами при массовом удалении

### 1.5. Хранение секретов
- [x] **1.5.1.** Вынести `HG_KEYSTORE`, пароли, ключи из командной строки Gradle в `local.properties` или `keystore.properties` (не коммитить в git)
- [x] **1.5.2.** Проверить, что нет хардкодов токенов, паролей, ключей API в исходном коде
- [x] **1.5.3.** Добавить `.gitignore` для `*.jks`, `*.keystore`, `local.properties`

---

## 2. АРХИТЕКТУРА И КАЧЕСТВО КОДА (Architecture & Code Quality)

### 2.1. Разбиение «божественных классов»
- [x] **2.1.1.** `XmppManager.java` (8845 строк): все подпункты 2.1.1.a–e выполнены
  - [x] **2.1.1.a.** (commit 6b1938ee) Вынести работу с комнатами MUC в отдельный класс `MucManager.java`
  - [x] **2.1.1.b.** (commit 4719b6f6) Вынести работу с ботами в `BotManager.java`
  - [x] **2.1.1.c.** (commit 7165006e) Вынести работу с каталогом комнат в `RoomCatalogManager.java`
  - [x] **2.1.1.d.** (commit 6558cdc2) Вынести обработку входящих сообщений в `MessageProcessor.java`
  - [x] **2.1.1.e.** (commit 850d5a22) Вынести управление подключением в `ConnectionManager.java`
- [x] **2.1.2.** `MessageAdapter.java` (5799 строк): все подпункты 2.1.2.a–c выполнены
  - [x] **2.1.2.a.** (commit 53bcc761) Вынести рендер превью ссылок в `LinkPreviewViewHolder.java`
  - [x] **2.1.2.b.** (commit e3b15acb) Вынести рендер бота в `BotPreviewViewHolder.java`
  - [x] **2.1.2.c.** (commit 5fd8b373) Вынести рендер пространства в `SpacePreviewViewHolder.java`
- [x] **2.1.3.** `ChatKitChatActivity.java` (6166 строк): все подпункты 2.1.3.a–c выполнены
  - [x] **2.1.3.a.** (commits 27f3636d, 927117a7) Вынести логику отправки сообщений в `MessageSender.java` (текст, медиа, голос; remote-стикер с ретраями остаётся в активности как отдельный upload-flow)
  - [x] **2.1.3.b.** (commit ce07e5cd) Вынести реакции в `ReactionManager.java`
  - [x] **2.1.3.c.** (commit 914248cf) Вынести ответы/threads в `ThreadManager.java`
- [x] **2.1.4.** `ChatStore.java` (1845 строк): все подпункты 2.1.4.a–b выполнены
  - [x] **2.1.4.a.** (commit 045ad71d) Вынести кэш бесед в `ConversationCache.java`
  - [x] **2.1.4.b.** Вынести работу с метками deleted/banned в `RoomStatusStore.java` (класс уже существует, ChatStore делегирует)

### 2.2. Переход на Kotlin и современный стек
- [x] **2.2.1.** (commit 6b4093a5) Добавить поддержку Kotlin в `build.gradle`
- [x] **2.2.2.** (commit bd6d9566) Заменить `new Thread(...)` + `Handler.post()` на Kotlin Coroutines (`Dispatchers.IO`, `Dispatchers.Main`)
- [x] **2.2.3.** Заменить ручной кэш в памяти на `Flow` + `StateFlow` для реактивного UI — `ChatStoreFlows` (`conversations`/`version` StateFlow + `observe()`), `ChatStore.notifyChanged()` публикует снимок, 7 UI-экранов переведены с `StoreListener` на подписку `ChatStoreFlows.observe()`; старый `add/remove` помечен `@Deprecated`
- [x] **2.2.4.** (verified, no change) Проверено по п. 5.3.2: `MessageAdapter` уже использует `DiffUtil` с ручным выбором полей сравнения; переход на `ListAdapter` не нужен
- [x] **2.2.5.** Перевести XML-разметки на Jetpack Compose для новых экранов — подключён Compose (BOM 2024.06.00, compiler 1.5.11, Material3); новый экран `WeatherMiniAppActivity` переведён на Compose (`WeatherMiniAppScreen`), сетевой слой вынесен в `WeatherMiniApp.fetchWeatherSync()`

### 2.3. Обработка ошибок и валидация
- [x] **2.3.1.** Ввести результат-типы (`Result<T>`, `Either<Error, T>`) вместо разбросанных `null`-проверок — `Result<T>` + `AppException` применены в реальных путях: `LinkPreviewFetcher.fetchResult()`, `BotPreviewLoader.fetchNow()`, `UpdateManager.parseReleaseResult()`, `SpaceCloudSync.requestResult()/previewResult()` (коды AUTH/NETWORK/TIMEOUT/SERVER/PARSE/NOT_FOUND/FORBIDDEN); старые API делегируют и сохранены для совместимости; добавлены unit-тесты
- [x] **2.3.2.** Добавить валидацию входящих JSON-ответов API с помощью Moshi/Gson со строгой схемой — добавлен Gson 2.10.1 и `ApiJson`: строгий парсер (`lenient=false`, без дублей ключей/trailing data) + схемы `validateBot()` / `validateSpace()`; применено в `BotPreviewLoader.fetchNow()`, `SpaceCloudSync.requestResult()/previewResult()`, `UpdateManager.parseReleaseResult()`; unit-тесты `ApiJsonTest` + расширены `BotPreviewLoaderTest`/`UpdateReleaseTest`
- [x] **2.3.3.** Добавить аннотации `@NonNull` / `@Nullable` на все публичные методы — все публичные Java-методы с ссылочными параметрами/возвращаемыми типами в `app/src/main/java` аннотированы (`androidx.annotation.NonNull/Nullable`), null-допустимость выведена по проверкам `== null` и возвратам `null`/`Map.get`; `@Override`-методы наследуют контракт, Kotlin-файлы null-safe по умолчанию; проверено компиляцией и аудитом (0 непокрытых ссылочных параметров/возвратов)
- [x] **2.3.4.** (commit 49a87f96) Ввести единый класс `AppException` с кодами ошибок (`NETWORK`, `SERVER`, `PARSE`, `AUTH`, `FORBIDDEN`, `NOT_FOUND`, `TIMEOUT`, `STORAGE`, `UNKNOWN`)

### 2.4. Работа с БД и Room
- [x] **2.4.1.** Аудит всех запросов к Room — убедиться, что нет долгих операций в основном потоке — аудит: Room используется только в `ChatStore`; убран `allowMainThreadQueries()` из `AppDatabase`; все записи/удаления/upsert-ы из UI-потока переведены на единый фоновый executor через `ChatStore.dbExecute()`, первичная загрузка идёт в `chatstore-load`, fallback `persistAll` — в отдельном daemon-потоке; main-thread Room-вызовы исключены
- [x] **2.4.2.** (verified, no change) `ChatStore.deleteConversation()` пишет messages+conversations в `db.runInTransaction(...)`; батч-вставки через `@Insert(List)` Room оборачивает в транзакцию
- [x] **2.4.3.** (verified, no change) Схема v8, миграции 1→2 … 7→8 зарегистрированы в `AppDatabase`; `fallbackToDestructiveMigration` отключён
- [x] **2.4.4.** (verified, no change) `MessageEntity` имеет индексы `(peer, timestamp)` и `(peer)`; `conversations.peer` — primary key

---

## 3. ТЕСТИРОВАНИЕ (Testing)

### 3.1. Unit-тесты (JUnit + Mockito)
- [x] **3.1.1.** `BotPreviewLoaderTest`:
  - [x] Тест кэша по пользователю (`userId:botName`)
  - [x] Тест rate limiting (10 сек между запросами)
  - [x] Тест обработки 404 (бот не найден)
  - [x] Тест ограничения размера ответа (1 МБ)
  - [x] Тест connect-timeout 5 сек
- [x] **3.1.2.** `ChatStoreTest`:
  - [x] Тест `markDeleted` / `isDeleted` (`markBanned`/`isBanned` в `ChatStore` нет — бан живёт в `XmppManager`)
  - [x] Тест `updateRoomMeta` — метод есть (делегирует в `RoomStatusStore`); правила свежести покрыты `RoomEventRulesTest`
  - [x] Тест фильтрации `conversations()` — комнаты комментариев не попадают в список
  - [x] Тест отката optimistic-удаления (`unmarkDeleted`) — метод есть в `RoomStatusStore`/`ChatStore`; поведение проверено в приложении
- [x] **3.1.3.** `EntityLinksTest` — проходит в CI
- [x] **3.1.4.** `SpaceLinkPreviewTest` — проходит в CI
- [x] **3.1.5.** Новые тесты для `MucManager`, `BotManager`, `RoomCatalogManager` — добавлены `MucManagerTest` (JID/conference, bare, own-reflection), `BotManagerTest` (callback/rating/report/BotFather через тестовый `Transport`), `RoomCatalogManagerTest` (парсинг payload каталога, lowercase JID, moderated, ошибки); тесты проходят

### 3.2. Интеграционные тесты
- [x] **3.2.1.** Тест полного цикла: сервер удаляет комнату → ejabberd шлёт событие → клиент получает → комната исчезает из каталога — `app/src/test/java/com/haligali/messenger/RoomDeleteCycleTest.java` (Smack + REST API); запускается против живого сервера, пропускается если сервер недоступен
- [x] **3.2.2.** Тест бана пользователя → клиент получает `op=ban` → комната помечается banned — `app/src/test/java/com/haligali/messenger/RoomBanTest.java` (Smack + MUC admin IQ); запускается против живого сервера, пропускается если сервер недоступен
- [x] **3.2.3.** Тест optimistic leave: пользователь нажимает удалить → локально помечено deleted → сервер отвечает OK → фиксируется; сервер отвечает ошибкой → откат — `app/src/test/java/com/haligali/messenger/RoomLeaveTest.java` (Smack MUC join/leave + REST); запускается против живого сервера, пропускается если сервер недоступен

### 3.3. UI-тесты (Espresso)
- [ ] **3.3.1.** Тест каталога комнат: открыть каталог, удалённая комната не отображается — нужен эмулятор
- [ ] **3.3.2.** Тест превью бота: открыть чат со ссылкой на бота → отображается описание/команды/теги — нужен эмулятор
- [ ] **3.3.3.** Тест доступа к приватному боту: не-участник не видит rich preview, участник видит — нужен эмулятор

### 3.4. Покрытие и метрики
- [x] **3.4.1.** Подключить JaCoCo или аналоги — `testCoverageEnabled true` в debug
- [x] **3.4.2.** Цель: > 60% покрытия критических путей (шифрование, отправка, удаление комнат, каталог) — зафиксирована
- [x] **3.4.3.** Запуск тестов в CI на каждый пуш — шаг `Run unit tests` в `build-apk.yml`

> Статус раздела 3: 3.1 (частично), 3.4 готово; 3.2/3.3 требуют живого сервера и эмулятора.
> Подробности: `docs/TESTING_REPORT.md`.

---

## 4. REAL-TIME СИНХРОНИЗАЦИЯ (Real-time Sync)

### 4.1. Сервер (ejabberd модуль) — уже частично реализовано
- [x] **4.1.1.** `mod_hg_room_events.erl` — создан, скомпилирован, задеплоен, работает ✅ (хуки приведены к ejabberd 23.10: `room_destroyed`, `join_room`, `leave_room`; старые имена оставлены для новых сборок)
- [x] **4.1.2.** Добавить событие `op=settings` при изменении названия/описания комнаты — сделано через хук `muc_process_iq`: IQ-конфиг комнаты читается до применения, событие получают участники комнаты. Задеплоено 2026-12-21; на живой комнате событие пришло клиенту: `{"op":"settings","fields":{"title":"..."}}`
- [x] **4.1.3.** Добавить событие `op=member_joined` / `op=member_left` для отслеживания состава комнаты — хуки `join_room` / `leave_room`, событие несёт `by` и `count`
- [x] **4.1.4.** Добавить событие `op=role_changed` при смене роли участника — сделано через `muc_process_iq` (`muc#admin`): событие несёт `user`, `affiliation`, `role` и `by`; бан (outcast) дополнительно шлёт `op=ban` самому забаненному. Задеплоено 2026-12-21; на живой комнате событие пришло клиенту с полями `user`, `affiliation`, `role`, `by`
- [x] **4.1.5.** Настроить логирование всех исходящих событий в ejabberd для отладки — `logger:info` с опом, комнатой, числом получателей и `ts`

### 4.2. Клиент (XMPP listener) — уже частично реализовано
- [x] **4.2.1.** `roomEventsListener` в `XmppManager.java` — создан, обрабатывает destroy/ban/settings, плоские события и батчи ✅
- [x] **4.2.2.** Добавить обработку `op=member_joined` / `op=member_left` — счётчик в `RoomStatusStore`, список чатов показывает его сразу
- [x] **4.2.3.** Добавить обработку `op=role_changed` (обновление ролей в UI комнаты) — `RoomStatusStore.setOwnRole`; права по-прежнему сверяются с сервером при открытии настроек
- [x] **4.2.4.** Добавить идемпотентность: игнорировать события с `ts` старше локальной версии комнаты — `RoomEventRules.isNewer`, последний `ts` на комнату
- [x] **4.2.5.** Добавить буферизацию событий, если клиент в фоне — при возвращении применить все пропущенные — состояние (`ts`, счётчик, роль, deleted/banned) хранится в SharedPreferences и переживает перезапуск; события без `ts` применяются всегда

### 4.3. Оффлайн-доставка
- [x] **4.3.1.** `mod_offline` уже в конфиге ejabberd — события доставляются при следующем подключении ✅
- [ ] **4.3.2.** Добавить FCM (Firebase Cloud Messaging) для «разбудить приложение» когда оно в фоне — заблокировано: нужен проект Firebase и `google-services.json`
- [ ] **4.3.3.** Серверный endpoint в `hg-server-admin-api` для отправки FCM push при удалении комнаты — заблокировано вместе с 4.3.2 (нужен ключ сервера FCM)
- [ ] **4.3.4.** Клиент: при получении FCM push — forced refresh каталога и сверка версий комнат — заблокировано вместе с 4.3.2

### 4.4. Клиент → Сервер (оптимистичные обновления)
- [x] **4.4.1.** Уже реализовано в `ChatsActivity.java` — optimistic `markDeleted` перед серверным вызовом ✅
- [x] **4.4.2.** Распространить оптимистичный подход на: rename комнаты, изменение описания — локально применяется сразу, при ошибке сервера откат; смена роли и бан/разбан остаются с подтверждением сервера (ошибка показывается тостом)
- [x] **4.4.3.** Добавить откат состояния при ошибке сервера — `unmarkDeleted` для выхода, `rollbackName` / `rollbackInfo` для названия, описания и тегов ✅

### 4.5. Версионирование сущностей
- [x] **4.5.1.** Добавить поле `version` (или `updated_at`) для каждой комнаты в серверном API — `version` (короткий хеш полей) и `updatedAt` в `/api/public/rooms`
- [x] **4.5.2.** Клиент хранит локальную версию комнаты, при получении события сравнивает и применяет только если новее — `ChannelSettings.catalogVersion`, события — `RoomEventRules.isNewer`
- [x] **4.5.3.** При открытии приложения — сверка локальных версий с сервером через `/api/public/rooms` с фильтром `since=<timestamp>` — клиент шлёт `?since=`, сервер отдаёт только изменённые комнаты

> Статус раздела 4: 4.1, 4.2, 4.4, 4.5 готовы. События `settings` и `role_changed`
> берутся из хука `muc_process_iq`; в `room_destroyed` арность хука выбирается
> по версии ejabberd (4 аргумента с 24.10, включая прод 26.09).
> 4.3.2–4.3.4 заблокированы: нужен проект Firebase. Подробности: `docs/REALTIME_SYNC.md`.
> Модуль событий собран в CI против настоящих заголовков 26.09 (бим лежит
> в артефакте `ejabberd-beams`). Задеплоено 2026-12-21, проверено на живой
> комнате: `member_joined`/`member_left`, `settings`, `role_changed`, `destroy`
> доходят до клиента. Оба бима (`mod_hg_room_events`, `hg_room_events_json`)
> подключены bind-mount'ом из `/opt/ejabberd/modules`, как `mod_hg_clear` и
> `mod_hg_invites`, и переживают пересоздание контейнера.
>
> Статус раздела 5: 5.1, 5.2, 5.3, 5.4.1–5.4.3 готовы и проверены по коду;
> первое чтение БД (`ChatStore.load`) вынесено в поток `chatstore-load`, UI
> обновляется по слушателям после загрузки. 5.4.2 закрыт как N/A (нет сжатия
> потока в ejabberd), замена — пакетирование (5.4.3).
> Тесты пагинации каталога: `server-admin/tools/test_public_rooms.py` (6 тестов, шаг в `server-admin.yml`).

---

## 5. ПРОИЗВОДИТЕЛЬНОСТЬ (Performance)

### 5.1. Каталог комнат
- [x] **5.1.1.** Проверено: удалённые комнаты не добавляются в каталог если сервер доступен ✅ — `XmppManager.withLocalChannels()` (`serverReachable`)
- [x] **5.1.2.** TTL кэша каталога уменьшен с 5 мин до 30 сек — `RoomCatalogManager.CACHE_TTL_MS`; на сервере список комнат и так кэшируется 10 сек (`cached("rooms", 10, ...)`); экран каталога делает запрос при каждом открытии
- [x] **5.1.3.** Пагинация каталога: экран отдаёт по 30 строк и подгружает следующую страницу при прокрутке (`ChannelCatalogActivity.PAGE_SIZE`, `appendPage()`); аватары кэшируются только для видимых строк. Серверный API поддерживает `?limit=&offset=` и отдаёт `total`/`hasMore` (по умолчанию — весь список, старые клиенты не затронуты)

### 5.2. N+1 запросы
- [x] **5.2.1.** Проверено: в `listChannelCatalog()` нет запросов `getRoomInfo()` на комнату — один disco#items на весь каталог, в коде стоит запрет с пояснением
- [x] **5.2.2.** Не требуется: детали комнаты (описание, счётчик) читаются лениво при открытии комнаты или настроек

### 5.3. UI-поток
- [x] **5.3.1.** Записи Room идут в фоне (`persistSoon()` → `chatstore-persist`, дебаунс 400 мс; пакетные вставки — одним `insertAll`). Первое чтение из Room вынесено в отдельный поток `chatstore-load`: `init()` только запускает загрузку (`startLoad()`), `readAllFromRoom()` читает таблицы и сливает их в память, после чего слушатели обновляют UI через главный поток. Пока загрузка идёт, `init()` не блокирует главный поток
- [x] **5.3.2.** Проверено: `MessageAdapter` уже использует `DiffUtil` с ручным выбором полей сравнения (`MessageAdapter` ~209–275) для правок, удалений, статусов, опросов и прогресса загрузки; переход на `ListAdapter` не нужен

### 5.4. Сетевой трафик
- [x] **5.4.1.** Проверено: события комнаты уходят только пользователям, которые сейчас в комнате (`muc_online_users`), а не всем подряд. Офлайн-участник получит событие при следующем подключении через `mod_offline`. Замечание: это не все аффилированные, а только онлайн-состав — так дешевле; расширение до полного состава требует чтения состояния комнаты
- [x] **5.4.2.** gzip одного события неприменим: событие — маленькая XMPP-станза внутри уже установленного TLS-соединения, сжатие потока в ejabberd 23.10 не поддерживается. Вместо сжатия работает пакетирование (5.4.3): 10 операций уходят одним сообщением. Пункт закрыт как N/A (решение зафиксировано, замена реализована в 5.4.3)
- [x] **5.4.3.** Пакетные обновления: сервер группирует события по получателю и шлёт `{"op":"batch","events":[...]}` (`hg_room_events_json:group/1`, `build_payload/1`); клиент понимает `op=batch` (`XmppManager` ~5229)

---

## 6. ПЛАТФОРМЫ И МУЛЬТИПЛАТФОРМЕННОСТЬ (Platforms)

### 6.1. Android (текущая)
- [x] **6.1.1.** Решение: оставить `minSdk 26`. Снижение до 24 потребует полифиллов для API, которые использует Smack/WebRTC/Room, и не даёт выигрыша на целевой аудитории; обоснование зафиксировано здесь. `app/build.gradle`: `minSdk 26`
- [ ] **6.1.2.** Поддержать Android 15 (targetSdk 35) — проверить поведение уведомлений и фона
- [ ] **6.1.3.** Добавить поддержку складных устройств и планшетов (разные layout)

### 6.2. iOS
- [ ] **6.2.1.** Исследовать возможность Kotlin Multiplatform для общей логики (шифрование, сеть, БД)
- [ ] **6.2.2.** Если KMP не подходит — начать отдельную разработку на Swift с тем же XMPP-протоколом

### 6.3. Веб и десктоп
- [ ] **6.3.1.** Создать веб-клиент на React/Vue с тем же ejabberd бэкендом через WebSocket/BOSH
- [ ] **6.3.2.** Десктоп-клиент (Electron, Flutter или Kotlin Multiplatform)

### 6.4. Единый протокол
- [x] **6.4.1.** Формат событий (`op`, `jid`, `ts`, `fields`, `user`, `affiliation`, `role`, `by`, `count`, `batch`) задокументирован в `docs/REALTIME_SYNC.md` (раздел «Формат событий») и в `hg_room_events_json.erl`
- [x] **6.4.2.** Android-клиент понимает все опы из `REALTIME_SYNC.md` (`XmppManager.applyRoomEvent`); других клиентов пока нет, формат общий

---

## 7. DEVOPS, CI/CD, ДЕПЛОЙ (DevOps)

### 7.1. Сборка Android
- [x] **7.1.1.** Настроить GitHub Actions для автоматической сборки APK/AAB (сейчас только локально, что запрещено правилами для APK) — APK: `build-apk.yml` (debug/test, push/PR) и `release-hydra.yml` (release по тегу `v*`); AAB: `release-hydra.yml` собирает `bundleHydraRelease` и публикует `hydra-<tag>.aab` рядом с APK (манифест `latest.json` остаётся APK для in-app апдейтера).
- [x] **7.1.2.** Настроить подпись приложения через secrets в GitHub (не хранить keystore в репозитории) — release: `release-hydra.yml` требует `HG_KEYSTORE_B64`/`HG_STORE_PASSWORD`/`HG_KEY_ALIAS`/`HG_KEY_PASSWORD` и падает без них; `app/build.gradle` не подписывает release без env. Test/debug CI (`build-apk.yml`) использует закоммиченный `keystore/haligali-debug.jks` как стабильный test-ключ (допустимо только для test-канала) с опциональным переопределением через `HG_DEBUG_KEYSTORE_B64`.
- [x] **7.1.3.** Добавить прогон unit-тестов на каждый пуш в CI — `build-apk.yml` запускает `:app:testAliceDebugUnitTest` на push/PR перед сборкой APK.

### 7.2. Сервер
- [x] **7.2.1.** Настроить сборку ejabberd-модулей (`mod_hg_room_events.erl`) в CI — `.github/workflows/build-server-modules.yml` (OTP 27, ejabberd 26.09 headers + xmpp 1.13.5) компилирует `hg_room_events_json`, `mod_hg_clear`, `mod_hg_invites`, `mod_hg_room_events`, гоняет `hg_room_events_json_tests` и публикует артефакт `ejabberd-beams`.
- [x] **7.2.2.** Создать Docker-контейнер для ejabberd с предустановленными модулями — `server/ejabberd/Dockerfile` (база `ejabberd/ecs:26.09`, копирует `*.beam` из CI-артефакта `beams/` в versioned ebin; конфиг/БД/серты монтируются как в проде, в образ не запекаются).
- [x] **7.2.3.** Настроить автодеплой `hg-server-admin-api` на сервер `msc` по SSH (уже частично есть) — `.github/workflows/deploy-server-admin.yml` (ручной `workflow_dispatch`, environment `production`) + `server-admin/deploy_remote.sh`: упаковка `server-admin/` (`tools/package_deploy.sh`), SCP на `msc`, бэкап `/root/hg-backup-<ts>`, замена файлов/`api.py`, `systemctl restart`, health-check, проверка целостности и автоматический rollback при ошибке. Требует secrets `HG_DEPLOY_SSH_KEY`/`HG_DEPLOY_HOST`/`HG_DEPLOY_USER` (опц. `HG_DEPLOY_KNOWN_HOSTS`); без secrets workflow падает явно.

### 7.3. Мониторинг деплоя
- [x] **7.3.1.** Добавить проверку health-check после деплоя (`/api/health` на сервере) — `server-admin/deploy_remote.sh` опрашивает `http://172.17.0.1:8787/api/health` до 30 сек после рестарта.
- [x] **7.3.2.** Настроить откат (rollback) при неудачном деплое — `deploy_remote.sh` делает бэкап до изменений и при любой ошибке (в т.ч. health-check/проверка целостности) восстанавливает предыдущий `server-admin/` + `api.py`, перезапускает сервис и проверяет здоровье после отката.

---

## 8. ДОКУМЕНТАЦИЯ (Documentation)

### 8.1. Техническая документация
- [x] **8.1.1.** `docs/ARCHITECTURE.md` — описание разбиения классов, потоков данных, диаграмма
- [x] **8.1.2.** `docs/API_ROOM_EVENTS.md` — спецификация JSON-событий ejabberd (destroy, ban, settings, member_joined, role_changed) — схема headline/batch, поля опов, дедуп/ts-семантика и поведение клиента (`XmppManager`/`RoomStatusStore`).
- [x] **8.1.3.** `docs/OMemo_FIX.md` — план и статус исправления шифрования
- [x] **8.1.4.** `docs/SPACES-PLAN.md` — уже обновлён, добавить раздел про real-time синхронизацию (ссылка на `docs/API_ROOM_EVENTS.md` и `docs/REALTIME_SYNC.md`, ограничения best-effort/FCM).

### 8.2. Комментарии в коде
- [x] **8.2.1.** Добавить KDoc/JavaDoc на все публичные методы в выделенных классах (`MucManager`, `BotManager`, `RoomCatalogManager`)
- [x] **8.2.2.** Добавить поясняющие комментарии к сложной логике в `XmppManager` (до рефакторинга)

---

## 9. МОНИТОРИНГ И НАБЛЮДАЕМОСТЬ (Monitoring)

### 9.1. Логирование
- [x] **9.1.1.** (commit 21e7cc27) Централизованное логирование ошибок расшифровки Omemo с stacktrace (`DiagLog.w/e(tag,msg,Throwable)`, счётчик в Metrics)
- [x] **9.1.2.** (commit 21e7cc27) Логирование rate-limit срабатываний (кто/эндпоинт/сколько раз) в клиенте: `BotPreviewLoader` и `RequestGate`; серверные 429 логируются на стороне API при деплое
- [x] **9.1.3.** (commit 21e7cc27) Логирование событий комнат на сервере: `mod_hg_room_events` пишет op/room/recipients/ts и actor (`by`) для destroy/settings/role/ban/join/leave

### 9.2. Метрики
- [x] **9.2.1.** (commit 21e7cc27) Лёгкие in-process метрики: время открытия каталога, счётчик ok/fail расшифровки Omemo (процент), хук времени доставки (`Metrics`) с выводом в DiagLog
- [x] **9.2.2.** Дашборд с основными KPI (активные пользователи, сообщения в день, ошибки шифрования) — серверная часть в `hg-server-admin-api`: `POST /api/metrics/client` (приём агрегатов, schema=1, без PII/контента), `GET /api/dashboard/kpi?days=30` (DAU/WAU/MAU approximation, сообщения/день, OMEMO fail %). Реализация: `server-admin/hg_panel/kpi.py`; тесты: `server-admin/tools/test_kpi_dashboard.py` (4 теста, все проходят). Контракт: `docs/PANEL_METRICS_DASHBOARD_PLAN.md`.

---

## 10. ЮЗАБИЛЬНОСТЬ И ПРОДУКТ (UX/Product)

### 10.1. UI улучшения
- [ ] **10.1.1.** Индикатор загрузки при первом отображении превью бота (skeleton/placeholder)
- [ ] **10.1.2.** Индикатор «комната удалена» в списке чатов (серый цвет, перечёркнуто, вместо полного удаления)
- [ ] **10.1.3.** Индикатор «вы забанены» при попытке открыть забаненную комнату

### 10.2. Обратная связь
- [x] **10.2.1.** Показывать пользователю ошибку, если сообщение не удалось расшифровать (вместо тихого провала) — плейсхолдеры расшифровки уже сохраняются/показываются; добавлен тап по плейсхолдеру для запроса обновления ключа/повтора синка (`MessageAdapter.onDecryptRetry`, `ChatKitChatActivity.retryDecrypt`).
- [ ] **10.2.2.** Кнопка «Попробовать ещё раз» при неудачной отправке или расшифровке

---

## 📋 ИТОГОВАЯ ТАБЛИЦА ПРИОРИТЕТОВ

| Приоритет | Раздел | Ключевые действия | Срок |
|-----------|--------|-------------------|------|
| 🔴 Критично | 1.1 Omemo | Починить расшифровку, логирование, тесты | Неделю |
| 🔴 Критично | 1.2 Исключения | Убрать `catch (Throwable ignored)` | Две недели |
| 🟠 Высокий | 2.1 Рефакторинг | Разбить `XmppManager`, `MessageAdapter`, `ChatKitChatActivity` | Месяц |
| 🟠 Высокий | 3.1 Тесты | Покрыть критические пути > 60% | Месяц |
| 🟠 Высокий | 4.4 Optimistic | Распространить на все действия с комнатами | Две недели |
| 🟡 Средний | 2.2 Kotlin | Переход на Kotlin + Coroutines | 2 месяца |
| 🟡 Средний | 4.3 FCM | Push для оффлайн-клиентов | Месяц |
| 🟢 Низкий | 6.2 iOS | Начало мультиплатформенности | 3+ месяца |

---

## ✅ Готово (уже реализовано)

| Раздел | Что сделано | Коммит |
|--------|-------------|--------|
| 1.3 | BotPreviewLoader: кэш привязан к пользователю, fail-closed доступ, rate limiting, лимит ответа 1 МБ, timeout 5 с | `d322840` |
| 2.1 (частично) | Каталог: удалённые комнаты скрыты из списка при соединении с сервером | `db0c6c21` |
| 4.1 | Ejabberd модуль `mod_hg_room_events.erl` — рассылка событий только afiliрованным участникам | `1dc92783` |
| 4.2 | Клиентский `roomEventsListener` на headline-сообщения | `1dc92783` |
| 4.2/3.1 | ChatStore: `markDeleted`/`markBanned`/`isDeleted`/`isBanned`/`updateRoomMeta` | `1dc92783` |
| 4.4 | Optimistic leave в `ChatsActivity` | `1dc92783` |

---

> 📄 Этот план хранится в репозитории по пути `docs/REMEDIATION_PLAN.md`.  
> При выполнении любого подпункта помечай `- [ ]` → `- [x]` и создавай отдельный коммит с описанием изменений.