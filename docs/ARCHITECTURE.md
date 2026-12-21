# Архитектура Hydra (Android + сервер)

Документ описывает текущее разбиение кода (после рефакторинга раздела 2) и основные потоки данных. Назначение — быстро понять, где искать логику.

## 1. Слои

```
┌──────────────────────────────────────────────────────────────┐
│ UI (Activities/Fragments/Adapters)                           │
│  ChatsActivity  ChatKitChatActivity  Channel*  Space*  ...   │
│  MessageAdapter + ViewHolder'ы + MessageSender/Reaction/Thread│
├──────────────────────────────────────────────────────────────┤
│ Domain / managers (app/src/main/java/com/haligali/messenger) │
│  XmppManager (фасад)                                         │
│   ├─ ConnectionManager      (connect/reconnect/auth)          │
│   ├─ MucManager             (MUC join/leave/config/members)   │
│   ├─ BotManager             (bot API/XMPP операции)           │
│   ├─ RoomCatalogManager     (каталог комнат, TTL/кэш)         │
│   └─ MessageProcessor       (входящие stanza → модель/стор)   │
├──────────────────────────────────────────────────────────────┤
│ Data / util                                                  │
│  ChatStore + Room (SQLite)  ConversationCache  RoomStatusStore│
│  OmemoSupport/OmemoDecryptLedger  Crypto  DiagLog  Notifier   │
├──────────────────────────────────────────────────────────────┤
│ Network                                                      │
│  Smack XMPP (TCP/TLS)  OkHttp/HttpURLConnection (REST)        │
└──────────────────────────────────────────────────────────────┘

Сервер: ejabberd (XMPP, MUC) + Python panel/api (server-admin/hg_panel, api.py)
        + mod_hg_* (Erlang) для комнатных событий/инвайтов/очистки.
```

## 2. Основные классы

### 2.0. Domain/core seam (P3-01, без wiring)

| Класс | Роль |
|---|---|
| `core/model/ChatIdentity.kt` | Доменная идентичность чата (bare JID + тип + optional serverId). |
| `core/model/MessageIdentity.kt` | Доменная идентичность сообщения (stanzaId/localId/chat/sender) + `stableKey()` для дедупа. |
| `core/model/ChatType.kt` | Тип чата (DIRECT/GROUP/CHANNEL/BOT/UNKNOWN). |
| `core/model/DeliveryState.kt` | Состояние доставки/прочтения (PENDING/FAILED/SENT/DELIVERED/READ). |
| `core/model/MessageState.kt` | Минимальное состояние сообщения (delivery/edited/deleted/encrypted). |

Это **только модели** (Kotlin data classes/enums), без зависимостей на Smack/Room/UI и без подключения к legacy-потокам. Wiring запланирован отдельным шагом после стабилизации контрактов.

### 2.1. Фасад и XMPP

| Класс | Роль |
|---|---|
| `XmppManager` | Центральный фасад. Хранит соединение/состояние, даёт публичный API UI. Часть логики вынесена в менеджеры ниже; `XmppManager` делегирует им вызовы. |
| `ConnectionManager` | Подключение/переподключение, логин, состояние соединения, listeners жизненного цикла. |
| `MucManager` | MUC: join/leave, создание/настройка комнат, роли/аффилиации, участники, приглашения. Держит `MultiUserChat` инстансы. |
| `BotManager` | Операции с ботами (BotFather/бот-аккаунты, команды, метаданные). |
| `RoomCatalogManager` | Публичный каталог комнат: загрузка/кэш/TTL (30 сек), нормализация ответа. Сетевые запросы идут через `RequestGate`. |
| `MessageProcessor` | Разбор входящих `Stanza/Message`: тип (chat/groupchat/error/carbon/mam), OMEMO-расшифровка, дедуп, сохранение в `ChatStore`, уведомления, маркеры доставки/прочтения. |

`XmppManager` всё ещё большой (legacy god-class), но новые изменения должны попадать в профильный менеджер, а не обратно в фасад.

### 2.2. UI отправки/чата

| Класс | Роль |
|---|---|
| `ChatKitChatActivity` | Экран чата (UI, lifecycle, биндинг). |
| `MessageAdapter` | Список сообщений (`RecyclerView` + `DiffUtil`). Рендер специализированных превью делегирован в ViewHolder'ы. |
| `LinkPreviewViewHolder` / `BotPreviewViewHolder` / `SpacePreviewViewHolder` | Рендер link/bot/space preview. |
| `MessageSender` | Формирование/отправка исходящих сообщений (текст/медиа/голос/файлы, reply/forward метаданные). |
| `ReactionManager` | Реакции на сообщения. |
| `ThreadManager` | Ответы/редактирование/цитирование (thread/reply state). |

### 2.3. Данные

| Класс | Роль |
|---|---|
| `ChatStore` | Единая точка доступа к локальному хранилищу чатов/сообщений. Чтение при старте — в фоне (`chatstore-load`), запись — debounce в фоне (`chatstore-persist`). |
| `AppDatabase` / Room entities/DAO | SQLite (Room). Схема версионируется миграциями 1→8. |
| `ConversationCache` | Кэш/агрегация списка бесед для UI. |
| `RoomStatusStore` | Локальные статусы комнат: deleted/banned, роль, счётчик участников, last event ts, версия каталога. |
| `PendingOutbox` | Очередь неотправленных сообщений. |
| `RoomEventRules` | Правила свежести событий (`isNewer` по `ts`). |

### 2.4. Безопасность/утилиты

| Класс | Роль |
|---|---|
| `OmemoSupport` | Интеграция OMEMO (Smack), encrypt/decrypt, trust/device lists. |
| `OmemoDecryptLedger` | Дедуп одноразовых OMEMO-расшифровок (`begin/endDelivered/endConsumed/endFailed`). |
| `Crypto` | Локальное шифрование/ключи (AES-GCM и т.п.), Base64 через `java.util.Base64`. |
| `RequestGate` | Лимит параллельных запросов + дедуп по ключу (`tryBegin/end`, `call`). |
| `DiagLog` | Диагностическое логирование; есть `installCrashHandler()`. |

## 3. Потоки данных

### 3.1. Отправка сообщения

```
UI (ChatKitChatActivity)
  -> MessageSender (собирает payload/метаданные)
  -> XmppManager/MucManager (send stanza)
  -> Smack XMPP connection
  -> сервер ejabberd -> получатель
  <- ack/carbon/receipt
  -> ChatStore (статус delivered/read) -> UI update
```

Исходящие сначала попадают в локальное состояние/Outbox (чтобы UI реагировал сразу), фактическая отправка — через XMPP.

### 3.2. Входящее сообщение

```
Smack listener (ConnectionManager/XmppManager wiring)
  -> MessageProcessor.processStanza(...)
      -> проверка error/stanza-id/dedup
      -> OMEMO decrypt (OmemoSupport + OmemoDecryptLedger)
      -> нормализация (chat/groupchat, reply/reaction/marker/media)
      -> ChatStore.save/upsert + RoomStatusStore updates
      -> Notifier / UI callbacks
```

Критичное правило OMEMO: один stanza расшифровывается один раз (см. `docs/OMEMO_FIX.md`).

### 3.3. События комнаты (real-time)

```
Действие в комнате (destroy/settings/join/leave/role/ban)
  -> ejabberd hooks
  -> mod_hg_room_events (+ hg_room_events_json batching)
  -> XMPP headline (server@host/events), JSON op/batch
  -> XmppManager.roomEventsListener
  -> RoomEventRules.isNewer(ts)
  -> RoomStatusStore / ChatStore / refresh UI
```

Спецификация событий: `docs/API_ROOM_EVENTS.md`.

### 3.4. Каталог комнат

```
ChannelCatalogActivity
  -> XmppManager/RoomCatalogManager
  -> GET /api/public/rooms?since=&limit=&offset=  (через RequestGate)
  -> merge с локальным состоянием (deleted/banned/version)
  -> пагинированный список в UI (PAGE_SIZE=30)
```

## 4. Потоки и выполнение

- Сеть/XMPP/БД — не в UI-потоке. Исторически использовались `new Thread(...)`; по плану 2.2.2 часть заменена на Kotlin Coroutines (`Dispatchers.IO/Main`).
- `ChatStore`: фоновая загрузка `chatstore-load`, debounce-запись `chatstore-persist`.
- Тяжёлые каталожные запросы ограничены `RequestGate` (семафор + дедуп одинаковых ключей).
- UI обновляется через callbacks/listeners на главном потоке.

## 5. Серверная часть (контекст)

| Компонент | Роль |
|---|---|
| `server-admin/api.py` | HTTP API (админка + public endpoints). |
| `server-admin/hg_panel/*` | Бизнес-логика panel (spaces, public_api, бот-каталог, rooms и т.д.). |
| `server/ejabberd/mod_hg_room_events.erl` | События комнат (headline JSON/batch). |
| `server/ejabberd/hg_room_events_json.erl` | Чистая JSON/батч-логика (тестируется отдельно). |
| `server/ejabberd/mod_hg_invites.erl`, `mod_hg_clear.erl` | Инвайты/очистка (см. исходники и docs). |

## 6. Границы и правила

- Новая XMPP/комнатная/ботовая/каталожная логика — в профильный менеджер, не в `XmppManager`.
- Ошибки не глушить пустым `catch`; логировать через `DiagLog` (раздел 1.2).
- Секреты не хардкодить и не коммитить (раздел 1.5).
- Изменения схемы Room — только через миграции.

## 7. Связанные документы

- `docs/REMEDIATION_PLAN.md` — общий план.
- `docs/REALTIME_SYNC.md`, `docs/API_ROOM_EVENTS.md` — события комнат.
- `docs/OMEMO_FIX.md` — OMEMO.
- `docs/SPACES-PLAN.md` — пространства.
- `docs/TESTING_REPORT.md` — тесты.
- `docs/REFACTOR_FINAL_REPORT.md` — итог до/после (P5-05).

## 8. Почему так (P4-02, коротко)

- **XmppManager остаётся фасадом:** legacy-код и UI уже завязаны на него; резкий разрыв опасен для XMPP/OMEMO/MAM/presence. Поэтому вынос делается seam-ами и делегированием.
- **Сначала pure/helper seam, потом wiring:** `RoomEventParser`, `MamArchiveHelper`, `MamCursorPolicy`, `Presence*` и `core/model` дают тестируемые точки без изменения протокольного поведения.
- **Порядок listeners критичен:** reconnect/MAM/OMEMO/presence чувствительны к side-effects; регистрации централизуются только при сохранении порядка (см. `XmppListenerRegistry`).
- **Room/Store пишет в фоне:** избегаем блокировок UI и гонок с lifecycle; статус комнаты отделён в `RoomStatusStore`.
- **Fail-closed для приватных/ботов/preview:** при неполных данных лучше скрыть/не раскрыть, чем показать лишнее (privacy > convenience).
- **Новый код — Kotlin, маленькими шагами:** снижает риск регрессий в монолитах и упрощает дальнейшую миграцию без big-bang.