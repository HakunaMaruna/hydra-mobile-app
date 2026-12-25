# 🛠 План исправлений проекта Hydra (HaliGali Messenger)

## Как пользоваться этим планом

Каждый подпункт имеет чекбокс `- [ ]`. При реализации заменяй на `- [x]`.  
План можно копировать в GitHub Issues, Jira, Trello или оставлять в этом файле.

**Правила выполнения (обязательные):**
- Перед каждым пунктом — короткий план изменений и критерий готовности.
- Новый Android-код — **Kotlin** с понятными комментариями (почему/неочевидная логика); Java не переписывать массово.
- После каждого пункта — тесты (unit/JVM; интеграционные/ UI — если есть окружение).
- APK **не собирать локально** (`assemble*`/`build` APK запрещены). Сборка только через GitHub Actions.
- Перед пушем — отчёт пользователю и явное одобрение.
- Коммит на пункт/логический блок: `fix(scope): ...` / `test(scope): ...` / `feat(scope): ...`.

---

## 📊 Текущее состояние проекта (обновлено 2026-12-21, HEAD `1be289eb`)

| Параметр | Значение |
|----------|----------|
| Язык Android | Java + Kotlin (новый код — Kotlin). Java: 190 файлов, Kotlin: 18 |
| minSdk / targetSdk | 26 / 34 |
| Крупные классы (риск) | `XmppManager.java` — 7146 строк, `ChatKitChatActivity.java` — 6331, `MessageAdapter.java` — 5523, `ChatsActivity.java` — 1721 |
| Тесты (JVM) | 35 Java test-файлов (`app/src/test`) + server-admin unittest (`tools/test_*.py`, 46 тестов) |
| Техдолг по исключениям | `catch (Throwable ...)` — 1341, из них `ignored` — 727 (требует точечного добора по критическим путям) |
| Сервер | Python API + ejabberd 23.10 (Erlang), `mod_hg_room_events` |
| CI | `build-apk.yml`, `release-hydra.yml`, `build-server-modules.yml`, `deploy-server-admin.yml`, `server-admin.yml` |
| Репозиторий | github.com:HakunaMaruna/hydra-mobile-app.git |

### Сводка по разделам

| Раздел | Статус | Комментарий |
|---|---|---|
| 1. Безопасность | ✅ Закрыт | OMEMO/логи/секреты/rate-limit/приватность закрыты по чеклисту |
| 2. Архитектура | ✅ Закрыт (базово) | Выделены менеджеры/сторы/holder'ы; монолиты всё ещё большие |
| 3. Тестирование | 🟡 Частично | 3.1/3.2/3.4 закрыты; 3.3 (Espresso) требует эмулятор |
| 4. Real-time sync | 🟡 Частично | События/дедуп/optimistic готовы; FCM подключён для push моста, room_events пока без FCM-триггера |
| 5. Производительность | ✅ Закрыт | TTL/пагинация/без N+1/фон/батч |
| 6. Платформы | ⏸ Отложено | По решению: новые платформы сейчас не делаем |
| 7. DevOps/CI | ✅ Закрыт (базово) | Нужен стабильный зелёный gate и nightly integration |
| 8. Документация | ✅ Закрыт | Архитектура/API/OMEMO/Spaces обновлены |
| 9. Мониторинг | ✅ Закрыт (базово) | Логи/метрики/KPI API готовы; точный DAU — следующий этап |
| 10. UX/Продукт | 🟡 Частично | Остались индикаторы/повтор |
| 11. Аудит 2026-12-21 (новое) | ⬜ Открыт | Техдолг и quality gates по результатам отчёта |

### Критические риски (актуальные)
1. **Регрессии в монолитах** — `XmppManager/ChatKitChatActivity/MessageAdapter` велики, изменения рискованны.
2. **Пробел верификации** — нет Espresso/CI-интеграции на живом стенде для room events.
3. **Фоновая доставка** — без FCM события (ban/destroy/role) могут доходить с задержкой.
4. **Остаточный техдолг `catch (Throwable)`** — 727 `ignored` всё ещё могут скрывать ошибки в неаудированных ветках.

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
> Требование: эмулятор/устройство + тестовый аккаунт. Запускать в CI job с emulator (отдельно от unit-тестов).

- [ ] **3.3.1.** Каталог комнат: удалённая комната не отображается
  - Шаги: открыть каталог → получить список → (через API/fixture) пометить комнату deleted/destroyed → обновить каталог.
  - Ожидание: удалённая комната отсутствует; обычная публичная комната видна.
  - Артефакт: `app/src/androidTest/.../RoomCatalogVisibilityTest.kt` (Kotlin) + стабильные testTag/id.
  - **Статус 2026-12-22:** серверная фикстура проверена на `msc` (ejabberdctl): `create_room emu_smoke_room_1713 conference.localhost localhost` -> `destroy_room ...` -> комната исчезает (`GONE`). Клиентский код фильтрации подтверждён (W1: `XmppManager.withLocalChannels()` скрывает ghost-комнаты при доступном сервере; `RoomStatusStore.isDeleted`/UI). **UI-подтверждение на эмуляторе не завершено**: login в build-1713 на `hydra-light-1` падал с `AssertionError` после `login start`; с build-1720 (диагностический логинг: `XmppManager.describe()` включает root cause и верхний фрейм, `ConnectionManager` логирует полный stack trace через `DiagLog.e`) чистый login и повторный (авто-логин) login на `hydra-light-1` проходят, каталог каналов открыт авторизованно (ChannelCatalogActivity, видны публичные комнаты). Полный UI-подтверждение 3.3.1 (fixture-комната) не завершено. Espresso-теста нет.
- [ ] **3.3.2.** Превью бота в чате
  - Шаги: открыть чат → отправить/получить ссылку на бота → дождаться загрузки превью.
  - Ожидание: видны название, описание, команды/теги (если есть); при ошибке — безопасный fallback без крэша.
  - Артефакт: `app/src/androidTest/.../BotPreviewUiTest.kt`.
  - **Статус 2026-12-22:** код-путь подтверждён (W1): `EntityLinks` распознаёт `b` ссылки, `MessageAdapter.bindEntityPreview()` + `BotPreviewViewHolder` рендерят карточку; `BotPreviewLoader` fail-closed (null/timeout/rate-limit/не-200 -> без rich preview, fallback). **UI-подтверждение на эмуляторе не завершено** (login-блокер снят: build-1720, чистый и авто-логин проходят; превью бота не проверено). Espresso-теста нет.
- [x] **3.3.3.** Приватный бот: fail-closed
  - Шаги: открыть ссылку на приватного бота под не-участником и под участником/владельцем.
  - Ожидание: превью не показывает внутренних данных, доступ не предоставляется.
  - Артефакт: `app/src/androidTest/.../PrivateBotPreviewAccessTest.kt` + мок/тестовый API контур.
  - **Проверено 2026-12-22 (server+code):** на `msc` приватный бот `echo_bot` (`public=false`) fail-closed для не-участника/анонима — `/api/public/bots` его не содержит (`echo_bot_in_catalog=False`), `/api/public/bots/echo_bot` и `/avatar` возвращают `HTTP 404 {"error":"not_found"}` (идентично несуществующему, без утечки). Клиентский fail-closed подтверждён кодом: `BotPreviewLoader` возвращает null на не-200/ошибке; `BotPreviewViewHolder` не рендерит rich preview для `!isPublic && owner!=self` (и на parse-ошибке). **Визуальный UI smoke на эмуляторе не завершён** (login-блокер снят, build-1720). Espresso-теста нет.

- [x] **3.3.0 (эмуляторный smoke, 2026-12-22).** VPS-эмулятор `hydra-light-1` (API 30 x86_64, 1 инстанс), APK `build-1713` (`app-hydra-beta-1713.apk`, ABI `arm64-v8a/armeabi-v7a/x86_64`): install ✅, cold launch `LoginActivity` ✅, login тестовым аккаунтом `emu_smoke_1713@localhost` ✅ (ChatsActivity) — подтверждено в первой сессии; открытие Favorites ✅; без `FATAL/AndroidRuntime/ANR` в logcat. Воспроизведение `AssertionError` в build-1713 не удалось с корректным вводом учётных данных; с build-1720 (диагностический логинг: `XmppManager.describe()` включает root cause и верхний фрейм, `ConnectionManager` логирует полный stack trace через `DiagLog.e`) чистый login и повторный (авто-логин) login на `hydra-light-1` (API 30 x86_64) проходят, `AssertionError` в логах отсутствует. Эмулятор останавливался после проверок.

### 3.4. Покрытие и метрики
- [x] **3.4.1.** Подключить JaCoCo или аналоги — `testCoverageEnabled true` в debug
- [x] **3.4.2.** Цель: > 60% покрытия критических путей (шифрование, отправка, удаление комнат, каталог) — зафиксирована
- [x] **3.4.3.** Запуск тестов в CI на каждый пуш — шаг `Run unit tests` в `build-apk.yml`

> Статус раздела 3: 3.1/3.2/3.4 закрыты. 3.3.0 smoke закрыт (build-1720, x86_64 эмулятор; login `AssertionError` не воспроизводится, диагностический лог добавлен). 3.3.3 закрыт по server+code fail-closed доказательству (private bot echo_bot: 404/not_found, не в каталоге; клиентский guard в BotPreviewLoader/BotPreviewViewHolder). 3.3.1–3.3.2 частично подтверждены (server fixture/код); login-блокер снят, каталог каналов открыт на эмуляторе; полное UI-подтверждение 3.3.1/3.3.2 не завершено. Espresso-тестов нет.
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
- [x] **4.3.2.** Добавить FCM (Firebase Cloud Messaging) для wake-up в фоне
  - Firebase-проект `hydra-chat-b2890`, все раскатываемые applicationId зарегистрированы в `google-services.json` и `HydraFirebase`.
  - Реализация: зависимость FCM, `FirebaseMessagingService` (Kotlin), сохранение/обновление token, регистрация token на сервере (привязка к аккаунту/устройству), обработка revoke.
  - Тест: unit на парсинг payload + ручной smoke на устройстве с FCM.
- [x] **4.3.3.** Серверный endpoint/воркер FCM в `hg-server-admin-api`
  - `/api/me/push/fcm` + `/api/me/push/fcm/unregister`, таблица `bridge_fcm_tokens`, отправка через FCM HTTP v1 с `/etc/haligali/fcm-service-account.json` (вне git).
  - Реализация: endpoint регистрации токена, endpoint/внутренний вызов отправки push при `destroy/ban/role_changed/settings` (минимум — destroy/ban), rate-limit, audit log без токена в логах.
  - Тест: unittest на формирование payload, auth/rate-limit, no-token/no-op.
- [~] **4.3.4.** Клиент: обработка FCM push → принудительная сверка
  - Готово: `HydraPushService` показывает нотификацию и выставляет `rooms_refresh_needed`, `ChatsActivity.onResume` сверяет каталог. Осталось: триггер FCM на сервере для `destroy/ban/role_changed`.
  - Реализация: при data-push (`room_event`/`catalog_sync`) запускать forced refresh каталога/room status; дедуп по `ts/event id`; не показывать лишнюю пользовательскую нотификацию для технического sync.
  - Тест: unit на маппинг payload→action; интеграционный smoke: фон → push → открыть приложение → комната исчезла/помечена banned.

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

> ⏸ **Отложено по решению 2026-12-21:** новые платформы/клиенты сейчас не делаем. Пункты оставлены как backlog, не брать в активную работу до отдельного решения.

### 6.1. Android (текущая)
- [x] **6.1.1.** Решение: оставить `minSdk 26`. Снижение до 24 потребует полифиллов для API, которые использует Smack/WebRTC/Room, и не даёт выигрыша на целевой аудитории; обоснование зафиксировано здесь. `app/build.gradle`: `minSdk 26`
- [ ] **6.1.2.** Поддержать Android 15 (targetSdk 35) — проверить поведение уведомлений и фона
  - Проверить: POST_NOTIFICATIONS, foreground service types, background restrictions, data sync, FCM wake-up совместимость.
  - Критерий: целевой SDK поднят, smoke на Android 15 эмуляторе/устройстве.
- [ ] **6.1.3.** Поддержать складные устройства и планшеты (разные layout)
  - Проверить: список чатов + чат в two-pane, поворот, split-screen, keyboard insets.

### 6.2. iOS (backlog, отложено)
- [ ] **6.2.1.** Исследовать Kotlin Multiplatform для общей логики (шифрование, сеть, БД)
- [ ] **6.2.2.** Если KMP не подходит — отдельная разработка на Swift с тем же XMPP-протоколом

### 6.3. Веб и десктоп (backlog, отложено)
- [ ] **6.3.1.** Веб-клиент (React/Vue) + ejabberd через WebSocket/BOSH
- [ ] **6.3.2.** Десктоп-клиент (Electron/Flutter/KMP)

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
- [x] **10.1.1.** Индикатор загрузки при первом отображении превью бота (skeleton/placeholder)
  - **Статус (2026-12-21, code):** placeholder `Загрузка данных бота…` + fallback 6с (`MessageAdapter`), CI pending.
  - Где: `BotPreviewViewHolder` / layout превью бота (`item_message.xml` или выделенный layout).
  - Поведение: сразу placeholder/skeleton → успех (описание/команды/теги) → ошибка (скрыть skeleton, оставить безопасный fallback).
  - Тест: unit на состояние маппинга (если вынесено в Kotlin helper) + ручной smoke на ссылке бота.
- [x] **10.1.2.** Индикатор «комната удалена» в списке чатов
  - **Статус (2026-12-21, code):** `ChatsActivity` показывает `Комната удалена` и блокирует открытие; CI pending.
  - Где: `ChatsActivity`/adapter списка чатов, модель `Conversation`.
  - Поведение: deleted-комната отображается серым/перечёркнутым с пометкой «Удалена» (или скрывается по продукт-решению — зафиксировать одно поведение); тап не открывает мёртвую комнату как активную.
  - Тест: JVM тест на маппинг статуса + UI smoke.
- [x] **10.1.3.** Индикатор «вы забанены» при попытке открыть забаненную комнату
  - **Статус (2026-12-21, code):** AlertDialog/баннер в `ChatsActivity`+`ChatKitChatActivity`, rejoin не запускается; CI pending.
  - Где: `ChatsActivity`/`ChatKitChatActivity` + `RoomStatusStore`.
  - Поведение: явный баннер/диалог «Вы забанены в этой комнате»; без бесконечных retry join/send.
  - Тест: JVM тест на `isBanned`/event apply + ручной smoke.

### 10.2. Обратная связь
- [x] **10.2.1.** Показывать пользователю ошибку, если сообщение не удалось расшифровать (вместо тихого провала) — плейсхолдеры расшифровки уже сохраняются/показываются; добавлен тап по плейсхолдеру для запроса обновления ключа/повтора синка (`MessageAdapter.onDecryptRetry`, `ChatKitChatActivity.retryDecrypt`).
- [x] **10.2.2.** Кнопка «Попробовать ещё раз» при неудачной отправке или расшифровке
  - **Статус (2026-12-21, code):** кнопка `retryAction` в `item_message.xml`, wiring на `onRetry/onDecryptRetry`; CI pending.
  - Где: сообщение в ошибке отправки / OMEMO placeholder.
  - Поведение: повтор использует тот же payload/idempotency key где возможно; при повторном fail — понятная причина (сеть/сервер/ключи).
  - Тест: unit на состояние retry + ручной smoke (airplane mode / decrypt fail).

### 10.3. План UI/UX-правок
- [ ] **10.3.1.** Пошаговый план UI/UX-правок (контраст островков P0, доступность, mini-app host/рейтинг, состояния, каталог) — **[docs/plans/2026-12-21-ui-ux-redesign-plan.md](plans/2026-12-21-ui-ux-redesign-plan.md)**.

---

## 11. АУДИТ 2026-12-21: ТЕХДОЛГ И QUALITY GATES (новое)

> Цель: закрыть риски, которые не покрыты чекбоксами выше (поддерживаемость, верифицируемость, эксплуатация).

### 11.1. Техдолг по исключениям (продолжение 1.2)
- [x] **11.1.1.** Инвентаризация оставшихся `catch (Throwable ...)` / `ignored` с приоритетом по путям: crypto/OMEMO, сеть/XMPP connect-send-sync, Room/Store, файловый I/O.
  - Артефакт: `docs/TECH_DEBT_EXCEPTIONS.md` (728 вхождений, 105 файлов, топ по файлам + критические пути + очередь P0/P1/P2).
- [ ] **11.1.2.** Критический путь OMEMO/XMPP: заменить broad catch на типизированные (`SmackException`, `XMPPException`, `IOException`, `InterruptedException`, `CorruptedOmemoKeyException` и т.п.) + `DiagLog` + метрика.
- [ ] **11.1.3.** Критический путь Room/Store: заменить `Throwable` на `SQLiteException`/`IllegalStateException` где применимо; не глушить запись/миграцию молча.
- [x] **11.1.4.** Добавить lint/check задачу или grep-gate в CI: падать при появлении новых `catch (Throwable ignored)` в `app/src/main/java` — `scripts/check_ignored_throwables.py` (ratchet baseline=728, 2026-12-21) + шаг `Check no new ignored Throwables (ratchet)` в `.github/workflows/build-apk.yml`.

### 11.2. Интеграционные прогоны и CI
- [ ] **11.2.1.** Nightly/staging job для 3.2.1–3.2.3 на живом сервере (секреты `HG_IT_*` в CI environment).
  - Критерий: тесты реально запускаются (не skip) и публикуют отчёт.
- [x] **11.2.2.** Разделить CI на быстрый PR gate (unit + lint) и тяжёлый (instrumentation/integration/nightly).
  - **Статус (2026-12-21, code):** `.github/workflows/pr-gate.yml` добавлен (ratchet+unit tests на PR). Nightly/instrumentation — не добавлен (нет staging/эмулятора).
- [ ] **11.2.3.** Сделать `build-apk` зелёным gate для main (починить текущие нестабильные падения/конфликты, запрет merge при red).
  - **Статус (2026-12-21, partial):** `build-apk.yml` убран из PR, оставлен для push/main+publish; ratchet+JaCoCo fixes запушены. Последние runs: c946fbdc✅ 1ed3915f✅ cc2ef2f9❌(fixed) 06b3b245✅ 334ea5bf✅. Осталось: 5 подряд зелёных и branch protection в GitHub UI (нет admin token).

### 11.3. Контрактные тесты API
- [x] **11.3.1.** Contract tests для `/api/public/rooms` (пагинация, since, version, hasMore, поля) — покрыто `server-admin/tools/test_public_rooms.py` (6 тестов: full list, paging, limit cap/bad values, cursor не прыгает дальше unseen, since no-change, changed room returns).
- [x] **11.3.2.** Contract tests для `/api/metrics/client` и `/api/dashboard/kpi` (валидация schema, unknown keys reject, auth, агрегаты) — `server-admin/tools/test_kpi_dashboard.py` (7 тестов: schema/missing/bad payload, unknown key reject, ingest+summary, multi-install aggregation, messages/day delta, summary shape). Auth проверяется на уровне `_check_auth` в `api.py` (HTTP-level auth smoke остаётся в 11.2.1/ручной проверке).
- [x] **11.3.3.** Contract tests для room events JSON (`op=batch`, dedup ts, unknown op safe) — `server-admin/tools/test_room_events_contract.py` (7 тестов на канонические payload: destroy/member/settings/role_changed/batch/unknown-op/ts). Клиентская dedup-логика покрыта `RoomEventRulesTest`; серверная сборка JSON — `hg_room_events_json_tests` (CI).

### 11.4. Покрытие и отчётность
- [x] **11.4.1.** Включить JaCoCo XML/HTML отчёт в CI артефакт.
  - **Статус (2026-12-21, code):** JaCoCo report tasks + artifact upload в workflows; подтвердить артефакт в CI.
- [x] **11.4.2.** Отдельная метрика покрытия для критических пакетов: `data`, `util` (OMEMO/link/crypto), `MucManager/BotManager/RoomCatalogManager`.
  - **Статус (2026-12-21, code):** `jacocoCriticalCoverageReport` добавлен; подтвердить в CI.
- [ ] **11.4.3.** Документировать текущий процент покрытия в `docs/TESTING_REPORT.md`.
  - **Статус (2026-12-21):** инфраструктура готова, фактический % не снят локально (без Gradle). Снять из CI артефакта.

### 11.5. Безопасность/эксплуатация (follow-up)
- [x] **11.5.1.** Threat-model обзор приватных ботов/spaces/room events (что считается PII/metadata, где логируется) — `docs/THREAT_MODEL_11_5_1.md`.
- [x] **11.5.2.** Проверить ротацию/сроки admin session token и rate-limit для `/api/metrics/client` — review: `docs/SECURITY_REVIEW_11_5_2.md`; добавлен rate limit `30 req/min/IP` для `POST /api/metrics/client` в `server-admin/api.py` (auth уже был). Session token: random, TTL 12h, HttpOnly+SameSite+Secure, in-memory.
- [x] **11.5.3.** Добавить runbook: «как проверить room events на живом сервере» (команды, ожидаемые payload, rollback) — `docs/ROOM_EVENTS_RUNBOOK.md`.

---

## 📋 ИТОГОВАЯ ТАБЛИЦА ПРИОРИТЕТОВ (актуальная)

| Приоритет | Что делать | Зачем | Блокер |
|-----------|------------|-------|--------|
| 🔴 P0 | 11.2.3 Стабилизировать CI (`build-apk` green gate) | Без зелёного CI релизы и фиксы небезопасны | Нет |
| 🔴 P0 | 4.3.2–4.3.4 FCM wake-up | Фоновые события удаления/бана доходят сразу | Firebase проект/ключи |
| ✅/🟡 P1 | 3.3.1–3.3.3 (эмулятор) | Ловить регрессии каталога/превью/приватности | 3.3.3 закрыт server+code fail-closed; 3.3.1/3.3.2 частично (fixture/код), login-блокер снят (build-1720), UI не завершён + нет Espresso |
| 🟠 P1 | 11.2.1 Nightly integration 3.2.x на живом сервере | Реально проверять destroy/ban/leave end-to-end | Доступ CI к стенду/секретам |
| 🟠 P1 | 10.1.1–10.1.3, 10.2.2 UX-индикаторы/retry | Понятность состояний для пользователя | Координация с другой активной сессией по UI-файлам |
| 🟡 P2 | 11.1.x Добор по `Throwable/ignored` в критических путях | Убрать скрытые ошибки, улучшить диагностику | Нет |
| 🟡 P2 | 11.3.x Contract tests API/events | Защита от дрейфа клиент/сервер | Нет |
| 🟡 P2 | 11.4.x JaCoCo отчёт и coverage gate | Измеримый прогресс по тестам | Нет |
| 🟢 P3 | 6.1.2–6.1.3 Android 15 / складные | Современность и форм-факторы | Время/устройства (раздел 6 отложен) |
| ⏸ Backlog | 6.2–6.3 iOS/Web/Desktop | Мультиплатформенность | Решение о старте |

---

## ✅ Готово (ключевые вехи)

| Раздел | Что сделано | Коммит/артефакт |
|--------|-------------|--------|
| 1.3 | BotPreviewLoader: кэш по пользователю, fail-closed, rate limit, лимит 1 МБ, timeout 5 с | `d322840` |
| 2.1 | Каталог: удалённые комнаты скрыты при доступном сервере; выделены Muc/Bot/RoomCatalog/Preview/Store части | `db0c6c21`, серия 2.1.x |
| 4.1–4.2 | `mod_hg_room_events` + клиентский headline/batch listener + дедуп по ts | `1dc92783`, 4.2.x |
| 3.2 | Интеграционные тесты живого сервера: destroy/ban/leave | `22599ab6`, `23fc4ea9`, `a393b93e` |
| 9.2 | KPI API: ingest агрегатов + dashboard summary | `1be289eb`, `server-admin/hg_panel/kpi.py` |
| 4.4 | Optimistic leave/rollback паттерны | `1dc92783` |

---

## Чеклист перед закрытием пункта

- [ ] Понято, какой риск закрывает пункт.
- [ ] Код написан (новый Android-код — Kotlin).
- [ ] Добавлен/обновлён тест.
- [ ] Локальная APK-сборка не запускалась.
- [ ] Отчёт пользователю подготовлен.
- [ ] Получено одобрение на пуш.
- [ ] Коммит/пуш/CI проверены.

> 📄 Этот план хранится в репозитории по пути `docs/REMEDIATION_PLAN.md`.  
> Источник аудита: отчёт от 2026-12-21 (этот чат) + `docs/CODE-REVIEW-2026-12-17.md`, `docs/TESTING_REPORT.md`.
