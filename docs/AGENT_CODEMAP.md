# AGENT CODEMAP (Hydra)

Короткая карта проекта для агентов. Цель: не тратить токены на поиск.

## 1. Корень

- `app/` — Android-клиент (основной код).
- `server-admin/` — Python admin/public API (`api.py`, `hg_panel/*`, `tools/*`).
- `server/ejabberd/` — Erlang-модули ejabberd (`mod_hg_room_events.erl`, `hg_room_events_json.erl`).
- `docs/` — спецификации, планы, отчёты, runbook.
- `.github/workflows/` — CI/CD.
- `scripts/` — служебные проверки (в т.ч. ratchet по Throwable).

## 2. Android: где что лежит

### Вход/ядро
- `app/src/main/java/com/haligali/messenger/XmppManager.java` — монолитный XMPP-фасад (подключение, listeners, OMEMO, MAM, отправка/приём, room events).
- `app/src/main/java/com/haligali/messenger/XmppListenerRegistry.kt` — регистрация core stanza listeners (message/presence/roomEvents) в прежнем порядке (P2-X4).
- `app/src/main/java/com/haligali/messenger/MucManager.java` — MUC-операции (вынесено).
- `app/src/main/java/com/haligali/messenger/BotManager.java` — бот-операции (вынесено).
- `app/src/main/java/com/haligali/messenger/RoomCatalogManager.java` — каталог комнат/пагинация/кэш (вынесено).

### Данные/хранилище
- `app/src/main/java/com/haligali/messenger/data/ChatStore.java` — фасад данных чата.
- `app/src/main/java/com/haligali/messenger/data/RoomStatusStore.java` — deleted/banned/ts/role/count (room state).
- `app/src/main/java/com/haligali/messenger/data/ChatStoreFlows.kt` — StateFlow-обёртка для UI.
- `app/src/main/java/com/haligali/messenger/data/MessageDb.java` / Room entities — локальная БД.
- `app/src/main/java/com/haligali/messenger/data/ConversationCache.java` — кэш бесед.

### UI
- `app/src/main/java/com/haligali/messenger/ui/ChatsActivity.java` — список чатов.
- `app/src/main/java/com/haligali/messenger/ui/ChatKitChatActivity.java` — экран чата (крупный).
- `app/src/main/java/com/haligali/messenger/ui/MessageAdapter.java` — адаптер сообщений (крупный).
- `app/src/main/java/com/haligali/messenger/ui/BotPreviewViewHolder.java` — превью бота.
- `app/src/main/res/layout/` — XML layout.

### Утилиты/сеть
- `app/src/main/java/com/haligali/messenger/util/BotPreviewLoader.java` — загрузка превью бота (кэш/rate-limit/fail-closed).
- `app/src/main/java/com/haligali/messenger/util/RoomEventRules.kt` — правила применения room events (ts/dedup).
- `app/src/main/java/com/haligali/messenger/util/RoomEventParser.kt` — pure-парсинг headline room events (batch/malformed), вынесен из `XmppManager` (P2-X2).
- `app/src/main/java/com/haligali/messenger/util/AppResult.kt` — Kotlin Result-обёртка поверх существующего `AppException.java` (P1-02). В `AppException.Code` добавлены XMPP/OMEMO/VALIDATION/PERMISSION.
- `app/src/main/java/com/haligali/messenger/XmppClient.kt` / `XmppManagerClientAdapter.kt` — seam-интерфейс поверх XmppManager (P1-03, behavior-preserving).
- `app/src/main/java/com/haligali/messenger/XmppListenerRegistry.kt` — централизованная регистрация core stanza + invitation + connection listeners (P2-X4, порядок/guards сохранены).
- `app/src/main/java/com/haligali/messenger/util/MamArchiveHelper.kt` — pure helper для MAM dedupe key (P2-X5, seam).
- `app/src/main/java/com/haligali/messenger/util/PresenceRosterHelper.kt` — pure маппинг presence type/mode -> статус (P2-X6 seam).
- `app/src/main/java/com/haligali/messenger/util/PresenceFriendFlow.kt` — pure decision для friend-presence веток (P2-X6 seam, пока не подключён).
- `app/src/main/java/com/haligali/messenger/util/MamCursorPolicy.kt` — pure MAM cursor/gap/chain policy (P2-X5 seam, пока не подключён).
- `docs/PRESENCE_ROSTER_RESPONSIBILITIES.md` — карта Presence/Roster (P2-X6).
- `docs/CHATKIT_ACTIVITY_RESPONSIBILITIES.md` — карта ChatKitChatActivity (P2-C1).
- `docs/MESSAGE_ADAPTER_RESPONSIBILITIES.md` — карта MessageAdapter (P2-M1).
- `docs/CHATS_ACTIVITY_RESPONSIBILITIES.md` — карта ChatsActivity (P2-L1).
- `docs/DI_STRATEGY_P1_05.md` — стратегия поэтапного DI (singleton -> adapter -> Hilt).
- `app/src/main/java/com/haligali/messenger/util/Metrics.java` / `MetricsReporter.kt` — метрики.
- `app/src/main/java/com/haligali/messenger/util/ApiJson.kt` / `AppException.kt` / `Result.kt` — парсинг/ошибки.

### Тесты
- `app/src/test/java/com/haligali/messenger/` — JVM тесты (unit + integration-like с `Assume` для живого сервера).
- Важные: `RoomDeleteCycleTest.java`, `RoomBanTest.java`, `RoomLeaveTest.java`, `RoomEventRulesTest.java`, `BotPreviewLoaderTest.java`, `RoomCatalogManagerTest.java`.

## 3. Сервер

### API
- `server-admin/api.py` — HTTP API/роутинг.
- `server-admin/hg_panel/core.py` — core/rooms/users/ejabberd helpers.
- `server-admin/hg_panel/public_api.py` — публичные endpoints (каталог/rooms/bots/spaces) + rate-limit.
- `server-admin/hg_panel/metrics.py` — samples/history метрик.
- `server-admin/hg_panel/kpi.py` — KPI ingest/summary (11.5.2/9.2.2).
- `server-admin/hg_panel/auth.py` — admin auth/session.

### Тесты server-admin
- `server-admin/tools/test_*.py` (запуск: `cd server-admin && PYTHONPATH=. python3 -m unittest discover -s tools -p 'test_*.py'`).

### ejabberd events
- `server/ejabberd/mod_hg_room_events.erl` — модуль событий.
- `server/ejabberd/hg_room_events_json.erl` — JSON/группировка/escape (pure).
- `server/ejabberd/hg_room_events_json_tests.erl` — тесты.

## 4. CI/CD

- `.github/workflows/build-apk.yml` — unit tests + debug APK (GitHub Actions). Есть ratchet `catch (Throwable ignored)`.
- `.github/workflows/release-hydra.yml` — release APK/AAB по тегу.
- `.github/workflows/deploy-server-admin.yml` — деплой server-admin на msc.
- `.github/workflows/build-server-modules.yml` — сборка ejabberd beams.
- `.github/workflows/server-admin.yml` — проверки server-admin.

## 5. Документы (источники правды)

- `docs/REMEDIATION_PLAN.md` — основной план/чеклисты (безопасность, синк, тесты, техдолг).
- `docs/REFACTORING_PLAN.md` — план поэтапного рефакторинга (этот курс).
- `docs/ARCHITECTURE.md` — текущая архитектура.
- `docs/API_ROOM_EVENTS.md` — контракт room events.
- `docs/REALTIME_SYNC.md` — realtime sync.
- `docs/ROOM_EVENTS_RUNBOOK.md` — runbook проверки/rollback.
- `docs/THREAT_MODEL_11_5_1.md` — threat model.
- `docs/TECH_DEBT_EXCEPTIONS.md` — инвентаризация ignored Throwable.
- `docs/TESTING_REPORT.md` — тестовый отчёт.
- `docs/SECURITY_REVIEW_11_5_2.md` — review auth/rate-limit метрик.
- `docs/REFACTOR_FINAL_REPORT.md` — итог P5-05 (до/после, факты, незакрытое).

## 5.1. P3-01 / P5-05 (добавлено)

### P3-01 (domain/core модели, без wiring)
- `app/src/main/java/com/haligali/messenger/core/model/ChatIdentity.kt` — identity чата (bare JID/type/serverId).
- `app/src/main/java/com/haligali/messenger/core/model/MessageIdentity.kt` — identity сообщения + `stableKey()`.
- `app/src/main/java/com/haligali/messenger/core/model/ChatType.kt` — enum типа чата.
- `app/src/main/java/com/haligali/messenger/core/model/DeliveryState.kt` — enum доставки.
- `app/src/main/java/com/haligali/messenger/core/model/MessageState.kt` — состояние сообщения (delivery/edited/deleted/encrypted).

Ограничение: модели не подключены к legacy `XmppManager/ChatStore/UI` (только seam для следующих итераций).

### P5-05 (финальный отчёт)
- `docs/REFACTOR_FINAL_REPORT.md` — сводка до/после по фактам из репозитория/доков (без выдуманных процентов покрытия и CI-статусов).
## 6. Быстрые команды (без локальной APK-сборки)

```bash
# server-admin tests
cd server-admin && PYTHONPATH=. python3 -m unittest discover -s tools -p 'test_*.py'

# ratchet по ignored Throwable
python3 scripts/check_ignored_throwables.py

# поиск точек входа
rg -n "class XmppManager|roomEventsListener|applyRoomEvent" app/src/main/java
```

## 7. Осторожно

- Не запускать локальные `./gradlew assemble*` / APK build.
- Не трогать чужие незакоммиченные изменения в рабочем дереве.
- Перед push — отчёт и подтверждение пользователя.
