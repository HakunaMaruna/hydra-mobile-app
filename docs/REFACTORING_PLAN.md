# План рефакторинга Hydra (behavior-preserving)

Дата создания: 2026-12-21  
Статус: **DRAFT для подтверждения (Фаза 0 — без правок кода)**

## 1. Понимание задачи (зафиксировано)

- Цель: **не менять внешнее поведение**, а привести проект в поддерживаемое состояние: убрать god-классы/мусор, разделить ответственность, стабилизировать XMPP/Smack слой, подготовить базу для тестов и дальнейшей Kotlin-миграции.
- Формат работы: **пошагово**, один логический коммит = одно изменение, после каждого шага сборка/тесты (APK только через GitHub Actions), перед пушем — отчёт и подтверждение.
- Приоритет: **безопасность поведения XMPP/OMEMO/MAM/roster/presence** выше красоты архитектуры.
- Ограничения проекта (обязательные): новый Android-код — Kotlin; локальные APK-сборки запрещены; ответы/доки — на русском; существующая Java-база мигрируется поэтапно, не «большим взрывом».

## 2. Текущее состояние (факт, для ориентира)

| Метрика | Значение |
|---|---:|
| Java/Kotlin prod | 190 / 18 |
| JVM tests | 35 |
| `XmppManager.java` | 7146 строк |
| `ChatKitChatActivity.java` | 6331 |
| `MessageAdapter.java` | 5523 |
| `ChatsActivity.java` | 1721 |
| `catch (Throwable ignored)` | 728 (ratchet gate в CI) |

Уже вынесено частично: `MucManager`, `BotManager`, `RoomCatalogManager`, `BotPreviewViewHolder`, `RoomStatusStore`, `ChatStoreFlows`, часть Kotlin-утилит. Это база, а не старт с нуля.

## 3. Целевая архитектура (направление, не одномоментная перепись)

Цель — двигаться к слоям:

```text
app/
├── data/
│   ├── xmpp/                    # Smack-обёртки (НЕ в UI)
│   │   ├── connection/          # XmppConnectionManager, reconnect/backoff, state
│   │   ├── stanza/              # listener/filter/provider регистрация
│   │   ├── mam/                 # XEP-0313
│   │   ├── muc/                 # XEP-0045
│   │   ├── roster/              # roster/presence
│   │   └── omemo/               # OMEMO интеграция
│   ├── local/                   # Room/cache (ChatStore/MessageDb/...)
│   ├── repository/              # реализации
│   └── mapper/
├── domain/
│   ├── model/
│   ├── repository/              # интерфейсы
│   └── usecase/
├── presentation/
│   ├── ui/
│   ├── viewmodel/
│   └── navigation/
├── di/                          # DI-модуль(и); Hilt — целевой вариант
└── core/                        # Result/AppException/dispatchers/errors
```

### Правила целевой формы
- [ ] Файл <= 400 строк, класс <= 200 строк, функция <= 30 строк (ориентир; исключения только обоснованно).
- [ ] Никакого прямого `XMPPConnection` в ViewModel/UI.
- [ ] Smack listeners регистрируются в connection/xmpp слое, наружу — Flow/callback интерфейсы.
- [ ] MAM/roster/presence/MUC операции — через репозитории/use-case, не из UI напрямую.
- [ ] `Result<T>`/`AppException` вместо размазанных null/Throwable.
- [ ] DI через конструктор; глобальный singleton допустим только как временный адаптер.
- [ ] Комментарии только «почему/контракт/edge-case», не «что».

### Ограничения/риски целевой формы
- Hilt/Compose/Room-as-SSoT/полный MVVM — **целевое направление**. Внедрять поэтапно, не ломая текущий рабочий функционал.
- Текущий проект использует singleton `XmppManager` и Activities; резкий переход на Hilt+Compose для всех экранов запрещён как «big bang».
- Любое изменение XMPP-потока требует characterization tests перед дроблением.

## 4. Фазы выполнения (чекбоксы)

## Фаза 0 — Аудит (без правок кода)
- [x] **P0-01** Построить карту модулей/пакетов/ключевых классов (обновить `docs/AGENT_CODEMAP.md`).
- [x] **P0-02** Таблица файлов >400 строк (начальный срез) — `docs/REFACTORING_AUDIT_PHASE0.md`.
- [x] **P0-03** Инвентаризация запахов (срез): `!!` не найдено в Kotlin; `lateinit` (3, OmemoDevicesActivity); `Log.d` (1, WebMiniApp); `getInstance()` в UI/Calendar; `catch(Throwable ignored)=728` (ratchet). Детали: `REFACTORING_AUDIT_PHASE0.md`, `TECH_DEBT_EXCEPTIONS.md`.
- [x] **P0-04** Доля Java/Kotlin (prod): 190/18 (срез; детали в аудите).
- [x] **P0-05** XMPP-аудит: где регистрируются StanzaListener/ConnectionListener, reconnect, roster push, presence, MAM, OMEMO, resource conflict (начальный срез).
- [x] **P0-06** Приоритизированный план P0/P1/P2 с риском и зависимостями.
- [x] **P0-07** Подтверждение плана пользователем (стоп-точка).

## Фаза 1 — Инфраструктура (behavior-preserving)
- [x] **P1-01** Проверить/добавить lint-проверки (Android Lint/ktlint/detekt) — только если не ломает CI.
  - Добавлен baseline `app/lint.xml` (permissive для legacy; security/correctness видимы). Полный ktlint/detekt/CI lint-gate отложен: требует отдельного подключения плагинов и тюнинга legacy-нарушений (риск сломать CI).
- [x] **P1-02** Зафиксировать базовые типы: `Result<T>/AppException` (есть) + недостающие error/dispatcher abstractions.
  - `app/src/main/java/com/haligali/messenger/util/AppResult.kt` поверх существующего `AppException.java` (дубликат не создавался). В `AppException.Code` добавлены XMPP/OMEMO/VALIDATION/PERMISSION. JVM тест: `AppResultTest.kt`.
  - Dispatcher abstraction не добавлялась: coroutines не подключены в `app/build.gradle`; добавлять зависимость/класс без использования — лишний риск (зафиксировано в DI strategy).
- [x] **P1-03** Ввести интерфейс `XmppClient`/адаптер вокруг текущего `XmppManager` (без смены поведения).
  - `XmppClient.kt` (узкий контракт) + `XmppManagerClientAdapter.kt` (делегирование). Structural test: `XmppClientContractTest.java`.
- [x] **P1-04** Стандартизовать логирование (DiagLog/Timber-адаптер), убрать `println`/сырой `Log` из нового кода.
  - В `DiagLog` добавлен `d(...)`. `WebMiniApp.kt` переведён с `android.util.Log.d` на `DiagLog.d` (behavior-preserving). Полная замена legacy `Log.*` по проекту — отдельная инкрементальная волна.
- [x] **P1-05** Определить DI-стратегию перехода: текущий singleton -> адаптер -> Hilt-модуль (поэтапно).
  - Док: `docs/DI_STRATEGY_P1_05.md`.

## Фаза 2 — Дробление God-классов (по одному за итерацию)
- [ ] **P2-00** Шаблон итерации: карта ответственностей → characterization tests → выделение → тесты/CI → коммит.

### XmppManager (P0)
- [x] **P2-X1** Карта ответственностей XmppManager (connection, auth, listeners, MAM, OMEMO, muc, presence, send/receive).
  - Артефакт: `docs/XMPP_MANAGER_RESPONSIBILITIES.md`.
- [x] **P2-X2** Characterization tests для stanza/listener порядка и критических сценариев (старт).
  - `app/src/test/java/com/haligali/messenger/XmppManagerListenerContractTest.java` — структурный контракт (reflection).
  - `app/src/main/java/com/haligali/messenger/util/RoomEventParser.kt` + `RoomEventParserTest.java` — вынесен парсинг room events (behavior-preserving), покрыт JVM тестами.
  - Попытка вынести RoomEventAction (JSON->action) откачена: CI unit-tests fail (причина не подтверждена без логов); оставлено как следующий кандидат с локальным воспроизведением в CI-совместимой среде.
  - TODO: characterization для reconnect/MAM/presence order на Smack mock/fake (следующая итерация).
- [x] **P2-X3** Выделить `XmppConnectionManager` (connect/reconnect/backoff/state).
  - Фактический extraction уже существует как `ConnectionManager.java` (connect/login/register, watchdog/reconnect, stream/carbons/ping wiring). Переименование не делалось (риск массовых ссылок без пользы).
  - Добавлен structural contract test `ConnectionManagerContractTest.java` (API surface/ключевые методы).
- [x] **P2-X4** Выделить регистрацию слушателей в `XmppListenerRegistry`/stanza layer.
  - [x] Core listeners (message/presence/roomEvents) вынесены в `XmppListenerRegistry.attachCoreListeners` (порядок сохранён).
  - [x] Invitation listener attach вынесен в `XmppListenerRegistry.attachInvitationListener` (guard по identity connection сохранён).
  - [x] ConnectionListener attach вынесен в `XmppListenerRegistry.attachConnectionListener` (identity-guard, тот же listener объект). Lifecycle/state владельца подключения остаётся в `ConnectionManager` (осознанно).
- [ ] **P2-X5** Выделить MAM/Archive слой.
  - [x] Карта ответственностей: `docs/MAM_ARCHIVE_RESPONSIBILITIES.md`.
  - [x] Safe seam: `util/MamArchiveHelper.kt` (`stanzaKey`, null-safe) + делегирование из `XmppManager`; JVM test `MamArchiveHelperTest.java`.
  - [x] Safe seam: `util/MamCursorPolicy.kt` (pure cursor/gap/chain policy) + JVM test + `docs/MAM_CURSOR_POLICY.md`; подключены безопасные точки в `syncMam` (throttle/normalize/clamp/queryStartFrom) + chain/reset/resyncFromScratchState + tail/gap resolution (`resolveTailAfterSync`/`resolveGapAfterSync`).
  - [ ] Вынос cursor/gap/paging policy в wiring + сетевой sync orchestration (после characterization).
- [ ] **P2-X6** Выделить Presence/Roster слой.
  - [x] Карта ответственностей: `docs/PRESENCE_ROSTER_RESPONSIBILITIES.md`.
  - [x] Safe seam: `util/PresenceRosterHelper.kt` (`statusForPresence/isAwayMode`, pure) + JVM test; `XmppManager.presenceListener` делегирует status-mapping (friend-flow порядок сохранён).
  - [x] Safe seam: `util/PresenceFriendFlow.kt` (pure decision для subscribe/subscribed/unsubscribed) + JVM test + `docs/PRESENCE_FRIEND_FLOW.md`; подключён в `XmppManager.presenceListener` с сохранением порядка side-effects/logging.
  - [ ] Вынести roster-sync/friend-presence orchestration (после characterization side-effects).
- [ ] **P2-X7** Оставить `XmppManager` тонким фасадом/адаптером совместимости.

### ChatKitChatActivity (P1)
- [x] **P2-C1** Карта ответственностей (UI bind, send, media, reactions, threads, permissions, OMEMO UI).
  - Артефакт: `docs/CHATKIT_ACTIVITY_RESPONSIBILITIES.md`.
- [ ] **P2-C2** Characterization/UI smoke сценарии.
- [ ] **P2-C3** Вынос send/media orchestration в use-case/manager.
- [ ] **P2-C4** Вынос OMEMO UI/retry состояния.
- [ ] **P2-C5** Уменьшение Activity до координации UI.

### MessageAdapter (P1)
- [x] **P2-M1** Карта ответственностей (bind, preview, reactions, status, media, menus).
  - Артефакт: `docs/MESSAGE_ADAPTER_RESPONSIBILITIES.md`.
- [ ] **P2-M2** Вынести оставшиеся preview/renderers/view-holders.
- [ ] **P2-M3** Вынести model->UI mappers.
- [ ] **P2-M4** Упростить diff/bind, убрать дубли.

### ChatsActivity (P2)
- [x] **P2-L1** Карта ответственностей (list, filters, room actions, sync state).
  - Артефакт: `docs/CHATS_ACTIVITY_RESPONSIBILITIES.md`.
- [ ] **P2-L2** Вынести list state mapping / actions.

## Фаза 3 — Java → Kotlin (по фичам)
- [ ] **P3-01** domain/core модели и мапперы. *(частично, 2026-12-21 W3/T3: добавлены малые Kotlin data class/enum в `core/model` для chat/message identity+state; мапперы и wiring не делались)*
- [ ] **P3-02** data/xmpp адаптеры/обёртки (новые, маленькие).
- [ ] **P3-03** presentation state/viewmodel для новых/рефакторимых экранов.
- [ ] **P3-04** UI-фрагменты/Compose только точечно, где уже есть граница.

## Фаза 4 — Документация и комментарии
- [x] **P4-01** KDoc на публичных API новых Kotlin-классов. *(для новых `core/model/*`; старые файлы не трогались по scope T3)*
- [ ] **P4-02** Комментарии «почему» для MAM/RSM, roster push, presence probes, reconnect backoff, resource conflict, OMEMO. *(частично: добавлена секция "Почему" в `docs/ARCHITECTURE.md`; точечные KDoc/комментарии в legacy-коде требуют отдельного прохода по разрешённым файлам)*
- [x] **P4-03** Обновить `docs/ARCHITECTURE.md` под фактическую структуру.
- [x] **P4-04** Обновить `docs/AGENT_CODEMAP.md` после каждого крупного переноса.

## Фаза 5 — Тесты и финализация
- [ ] **P5-01** Characterization tests для критических XMPP flows.
- [ ] **P5-02** Unit tests для domain/viewmodel/use-case (новых).
- [x] **P5-03** Fake XmppClient для тестов без реального сервера.
  - `app/src/test/java/com/haligali/messenger/core/xmpp/FakeXmppClient.kt` + `FakeXmppClientTest.java` (W4).
- [ ] **P5-04** Удаление доказанно мёртвого кода.
- [x] **P5-05** Финальный отчёт до/после (строки, Kotlin доля, тесты, ignored Throwable, listeners вне registry). *(см. `docs/REFACTOR_FINAL_REPORT.md`)*

## 5. Стоп-точки (обязательные)

- [ ] Перед первой правкой кода после Фазы 0 — подтверждение пользователя.
- [ ] Перед внедрением Hilt как глобального DI — отдельное подтверждение.
- [ ] Перед массовым переносом UI на Compose — отдельное подтверждение.
- [ ] Перед удалением большого legacy-блока — доказательство неиспользуемости + тест/поиск.

## 6. Definition of Done для итерации

- [ ] Поведение сохранено (или расхождение задокументировано и подтверждено).
- [ ] Есть тест/characterization check.
- [ ] Нет новых `catch (Throwable ignored)` (ratchet).
- [ ] Новый код — Kotlin (если это новый модуль/класс).
- [ ] Док обновлён (`AGENT_CODEMAP`/plan).
- [ ] Коммит маленький и логичный.
- [ ] Пуш только после отчёта и подтверждения.

## 7. Что НЕ делаем в этом плане

- Не переписываем приложение с нуля.
- Не мигрируем все экраны на Compose одномоментно.
- Не внедряем Hilt «везде» одним PR.
- Не меняем XMPP-протокол/формат событий без совместимости.
- Не делаем локальные APK-сборки.
