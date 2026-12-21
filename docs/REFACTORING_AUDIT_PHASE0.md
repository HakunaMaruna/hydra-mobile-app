# Фаза 0 — Аудит (без правок кода)

Дата: 2026-12-21  
Статус: черновой аудит (DRAFT для подтверждения). Код не менялся.

## 1. Размеры — крупнейшие файлы

| Строки | Файл | Примечание |
|---:|---|---|
| 7146 | `app/src/main/java/com/haligali/messenger/XmppManager.java` | God-class: connect/listeners/OMEMO/MAM/MUC/send/receive |
| 6331 | `app/src/main/java/com/haligali/messenger/ui/ChatKitChatActivity.java` | God-class UI + domain orchestration |
| 5523 | `app/src/main/java/com/haligali/messenger/ui/MessageAdapter.java` | God-adapter |
| 2142 | `app/src/main/java/com/haligali/messenger/data/ChatStore.java` | большой store/facade |
| 2013 | `app/src/main/java/com/haligali/messenger/ui/ChannelCommentsActivity.java` | большой экран |
| 1721 | `app/src/main/java/com/haligali/messenger/ui/ChatsActivity.java` | список чатов |
| 1485 | `app/src/main/java/com/haligali/messenger/ui/ChannelSettingsActivity.java` | настройки канала |
| 1394 | `app/src/main/java/com/haligali/messenger/ui/CommunityActivity.java` | сообщество |
| 1205 | `app/src/main/java/com/haligali/messenger/util/StickerStore.java` | util/store |
| 1091 | `app/src/main/java/com/haligali/messenger/ui/RichText.java` | форматирование |
| 960 | `app/src/main/java/com/haligali/messenger/MessageProcessor.java` | уже выделен, но крупный |
| 921 | `app/src/main/java/com/haligali/messenger/util/UpdateManager.java` | обновления |
| 907 | `app/src/main/java/com/haligali/messenger/ConnectionManager.java` | уже выделен, но крупный |
| 894 | `app/src/main/java/com/haligali/messenger/util/OmemoSupport.java` | OMEMO support |

## 2. Быстрые метрики

- Java/Kotlin prod: 190/18.
- JVM test classes: 35.
- `catch (Throwable ...)`: 1341; `catch (Throwable ignored)`: 728 (CI ratchet baseline, `scripts/check_ignored_throwables.py`).
- Уже выделены: `MucManager`, `BotManager`, `RoomCatalogManager`, `BotPreviewViewHolder`, `RoomStatusStore`, `ChatStoreFlows`, `MessageProcessor`, `ConnectionManager`.

## 3. Что уже хорошо (не ломать)

- Room events контракт/дедуп/батч (`RoomEventRules`, `mod_hg_room_events`).
- Fail-closed bot preview и rate limits.
- CI ratchet на новые ignored Throwable.
- Интеграционные тесты 3.2.x для живого сервера.
- KPI/metrics контракты и server-admin тесты.

## 4. Ограничения рефакторинга (обязательные)

- НЕ менять внешнее поведение (behavior-preserving), особенно порядок StanzaListener'ов и reconnect.
- Один PR/коммит = одно логическое изменение.
- Перед дроблением крупного класса — characterization tests.
- Не удалять код без доказательства неиспользования (поиск по проекту).
- Комментарии — только «почему/контракт/edge-case».
- Новый Android-код — Kotlin; локальные APK-сборки запрещены.

## 5. Stanza / Connection listeners (XmppManager, ConnectionManager)

### Registration points (поиск по проекту)
| Файл | Строка | Что делает |
|---|---|---|
| `ConnectionManager.java` | 787 | `addAsyncStanzaListener(xmpp.messageListener, StanzaTypeFilter.MESSAGE)` |
| `ConnectionManager.java` | 789 | `addAsyncStanzaListener(xmpp.presenceListener, StanzaTypeFilter.PRESENCE)` |
| `ConnectionManager.java` | 791 | `addAsyncStanzaListener(xmpp.roomEventsListener, StanzaTypeFilter.MESSAGE)` |
| `ConnectionManager.java` | 129 / 661 | `connection.addConnectionListener(connectionListener)` |
| `ConnectionManager.java` | 297 | `ConnectionListener connectionListener = new ConnectionListener()` |
| `XmppManager.java` | 4237 | `StanzaListener messageListener = new StanzaListener() {` |
| `XmppManager.java` | 4247 | `presenceListener` — presence/статусы |
| `XmppManager.java` | 4351 | `roomEventsListener` — headline room events (`op=destroy/settings/member_joined/...`) |
| `XmppManager.java` | 4440 | `removeAsyncStanzaListener(...)` — снятие при re-register на reconnect |

### Что делают слушатели (выдержки кода)
- `messageListener` — обработка входящих сообщений.
- `presenceListener` — `Presence.Type.available/unavailable`, режим `away/xa`, `sendPresenceSafely()` (~4192-4263), обработка подписок `subscribe/subscribed/unsubscribe/unsubscribed`.
- `roomEventsListener` — headline room events; комната/кэш/статус комнаты.
- `ConnectionListener` — own watchdog вместо Smack `ReconnectionManager` (`disableAutomaticReconnection()`).

### Риск
Все StanzaListener'ы зарегистрированы в монолитном `XmppManager`/`ConnectionManager`. Порядок регистрации/удаления влияет на дедуп, OMEMO decrypt и room events. Перед выделением — characterization tests порядка вызовов.

## 6. MAM / RSM / XEP-0313

| Место | Что |
|---|---|
| `XmppManager.java` 2128–2145 | `MamManager.getInstanceFor(conn)`, `MamQueryArgs.builder()`, `mam.queryArchive(args)` — user archive sync |
| `XmppManager.java` 2358–2381 | `MamManager.getInstanceFor(c, roomJidXmpp)` — room archive per room |
| `XmppManager.java` 4506–4576 | `MamManager.getInstanceFor(connection)` + `MamQueryArgs` + `queryArchive(args)` — путь #3 |
| Комментарии | queryArchive страницы, MAM page failed attempts, fetch counts |

### Риск
MAM-запросы размазаны по монолиту. QueryID/RSM-пагинация и self-heal (rewind cursor) должны быть задокументированы перед выделением `MamManager`/`ArchiveRepository`.

## 7. OMEMO

| Файл | Что |
|---|---|
| `util/OmemoSupport.java` | OMEMO manager rebind на reconnect; `IllegalStateException` на повторном init |
| `XmppManager.java` 945, 993 | OMEMO probe stale после reconnect; комната остаётся без шифрования если не переподписаться |
| `ui/ChatKitChatActivity.java` 1487, 1492-1494, 1618 | Group OMEMO, decrypt retry, `encrypted` флаг |

### Риск
OMEMO 상태 (identity/trust/session) привязан к переподключению; удаление/очистка ключей на reconnect ломает шифрование до пересинка.

## 8. Ростер / Presence / Resource conflict

| Место | Что |
|---|---|
| `XmppManager.java` ~4192–4263 | `sendPresenceSafely()` (subscribe/subscribed/unsubscribe/unsubscribed/unavailable/available), mode away/xa |
| `XmppManager.java` ~3143, 3160 | Комментарии: "locked out on the next reconnect" — политика closeold/setrole влияет на multi-device |
| `XmppManager.java` 4432 | "Remove a stanza listener before re-adding it on reconnect" |

### Риск
Политика разрешения конфликта ресурса (setrole/closeold) не задокументирована; выделение `RosterManager`/roster push требует фиксации текущего поведения.

## 9. Reconnect / backoff (ConnectionManager — P0)

| Место | Что |
|---|---|
| `ConnectionManager.java` 44 | "XMPP connection management: connect/login/register, reconnection watchdog..." |
| `ConnectionManager.java` 399-403 | Smack's `ReconnectionManager` отключён; вместо него own single-flight watchdog ("conflict loop" — расе и дублирование сессий) |
| `ConnectionManager.java` 405-408 | duplications если включить оба |
| `ConnectionManager.java` 561, 578 | "Background watchdog: one reconnect attempt at a time" |
| `ConnectionManager.java` 690 | "Ensure connection is alive (reconnect if needed). Safe to call from UI" |
| `ConnectionManager.java` 746 | "would block reconnects forever" |
| `XmppManager.java` 6145, 6218 | Wait briefly for in-progress connect/reconnect instead of dropping |

### Риск
Watchdog + Smack reconnect — потенциальный конфликт; при дроблении сохранять singleflight и тайминги.

## 9.x Kotlin/Java smells (финальный срез Фазы 0)
- **Kotlin**: `lateinit` в `OmemoDevicesActivity.kt` (3 поля: `currentView`, `listView`, `adapter`).
- **Kotlin**: `Log.d` в `miniapp/WebMiniApp.kt:393` (1 вхождение).
- **Kotlin**: `!!` — не найдено быстрым `rg` (нужен confirmatory проход).
- **Java**: `getInstance()`/`Calendar.getInstance()` в UI (`LoginActivity`, `FavoritesActivity`, `CommunityUi`, `ChatsActivity`, `MessageAdapter`) — не XMPP, не угроза.
- **Java**: `Log.println` в `DiagLog.java:124` — централизованный логгер, не удалять вслепую.

## 10. Резюме Фазы 0

| Зона | Находка | Риск / Действие |
|---|---|---|
| Stanza listeners (XmppManager) | 3 слушателя (message/presence/roomEvents) монолитны; регистр./снятие в `ConnectionManager` | Перед выделением: characterization tests порядка вызовов.
| MAM (XmppManager) | `queryArchive` c RSM pagination; peer/user archive; self-heal | Зафиксировать queryid/RSM rules до дробления.
| Presence/Roster (XmppManager) | subscribe/unsubscribe/mode; `sendPresenceSafely`; resource conflict notes | Докулить policy и entrypoints.
| Reconnect (ConnectionManager+XmppManager) | watchdog singleflight, `disableAutomaticReconnection`, "conflict loop"; live msgs lost; OMEMO cleared | Critical path: characterization tests + cautious re-org.
| Smells | 1 `lateinit`, 1 `Log.d` (Kotlin); `Calendar.getInstance()`, `Log.println` (Java UI) | Minimal risk; не блокер.
| All | 728 `catch (Throwable ignored)` | Already in CI ratchet gate.

## 11. Финальная таблица P0/P1/P2 (завершение Фазы 0)

| Приоритет | Зона | Задача | Риск | Действие | Статус |
|---|---|---|---|---|---|
| **P0** | XmppManager | P2-X1: Карта ответственностей (connection, auth, listeners, MAM, OMEMO, MUC, presence, send/receive) | Высокий | Зафиксировано в `XMPP_MANAGER_RESPONSIBILITIES.md` | ✅ |
| **P0** | XmppManager | P2-X2: Characterization tests для stanza/listener порядка и критических сценариев | Средний | Структурный контракт + `RoomEventParser` + JVM тесты; остальное (reconnect/MAM order) — след. итерация | 🟡 |
| **P0** | ConnectionManager | P2-X3: Выделить XmppConnectionManager (connect/reconnect/backoff/state) | Высокий | Выделить класс, вынести connect/reconnect/backoff | ⏳ |
| **P0** | ConnectionManager | P2-X3: зафиксировать extraction connect/reconnect/backoff/state | Средний | `ConnectionManager` уже выделен; добавлен contract test | 🟢 |
| **P0** | ConnectionManager | P2-X4: Выделить регистрацию слушателей в XmppListenerRegistry | Средний | Core+invitation+connection attach вынесены в `XmppListenerRegistry` (guards/order сохранены) | 🟢 |
| **P0** | XmppManager (MAM) | P2-X5: Выделить MAM/Archive слой | Высокий | Карта + MamArchiveHelper.stanzaKey seam + тест; paging/cursor orchestration остаётся | 🟡 |
| **P0** | XmppManager (Presence/Roster) | P2-X6: Выделить Presence/Roster слой | Высокий | Карта + PresenceRosterHelper seam + тест; roster-sync/friend-flow orchestration остаётся | 🟡 |
| **P1** | ChatKitChatActivity | P2-C1: карта ответственностей | Средний | Карта создана (`CHATKIT_ACTIVITY_RESPONSIBILITIES.md`) | 🟡 |
| **P1** | MessageAdapter | P2-M1: карта ответственностей | Средний | Карта создана (`MESSAGE_ADAPTER_RESPONSIBILITIES.md`) | 🟡 |
| **P2** | ChatsActivity | P2-L1: карта ответственностей | Средний | Карта создана (`CHATS_ACTIVITY_RESPONSIBILITIES.md`) | 🟡 |
| **P1** | XmppManager | P2-X5: Выделить MAM/Archive слой | Средний | Выделить MamManager, ArchiveRepository, тесты | ⏳ |
| **P1** | XmppManager | P2-X6: Выделить Presence/Roster слой | Средний | Выделить PresenceManager, RosterRepository, тесты | ⏳ |
| **P1** | ChatKitChatActivity | P2-C1: Карта ответственностей (UI bind, send, media, reactions, threads, permissions, OMEMO UI) | Средний | Выделить use-case/manager | ⏳ |
| **P1** | MessageAdapter | P2-M1: Карта ответственностей (bind, preview, reactions, status, media, menus) | Средний | Выделить рендереры/мапперы | ⏳ |
| **P1** | ChatsActivity | P2-L1: Карта ответственностей (list, filters, room actions, sync state) | Средний | Выделить list state mapping / actions | ⏳ |

Ключевые принципы: behavior-preserving (порядок StanzaListener'ов, reconnect, MAM не меняется); characterization tests до любого рефакторинга; минимальный риск; один коммит = одно изменение.

## 12. Стоп-точка

Код не менялся. Нужное подтверждение: фиксировать таблицу P0/P1/P2 и начинать **Итерацию 1** (первый безопасный рефакторинг — `XmppManager` listener registry / connection state, без изменения поведения).
