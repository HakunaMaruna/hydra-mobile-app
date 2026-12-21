# Фаза 0 — Аудит (initial snapshot, без правок кода)

Дата: 2026-12-21  
Статус: черновой аудит для подтверждения плана. Код не менялся.

## 1. Размеры (крупнейшие файлы)

| Строки | Файл | Примечание |
|---:|---|---|
| 7146 | `app/src/main/java/com/haligali/messenger/XmppManager.java` | God-class: connect/listeners/OMEMO/MAM/MUC/send/receive |
| 6331 | `app/src/main/java/com/haligali/messenger/ui/ChatKitChatActivity.java` | God-class UI+domain orchestration |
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
- `catch (Throwable ...)`: 1341; `catch (Throwable ignored)`: 728 (ratchet gate).
- Уже выделены: `MucManager`, `BotManager`, `RoomCatalogManager`, `BotPreviewViewHolder`, `RoomStatusStore`, `ChatStoreFlows`, `MessageProcessor`, `ConnectionManager`.

## 3. Что уже хорошо (не ломать)

- Room events контракт/дедуп/батч (`RoomEventRules`, `mod_hg_room_events`).
- Fail-closed bot preview и rate limits.
- CI ratchet на новые ignored Throwable.
- Интеграционные тесты 3.2.x для живого сервера.
- KPI/metrics контракты и server-admin тесты.

## 4. Основные зоны риска

- `XmppManager` — центральная точка: любая ошибка ломает подключение/OMEMO/сообщения/комнаты.
- `ChatKitChatActivity` и `MessageAdapter` — смешение UI, домена, медиа, крипто-статусов.
- OMEMO/MAM/reconnect — поведение зависит от порядка listener'ов и таймингов.
- Много broad catch/ignored — скрытые регрессии.

## 5. P0/P1/P2 (предварительно)

### P0 (сначала)
- Карта ответственностей + characterization tests для `XmppManager` (connect, incoming stanza routing, OMEMO decrypt path, room events, reconnect).
- Выделение listener registry / connection state без изменения поведения.
- Инвентаризация listener registration points.

### P1
- Дробление `ChatKitChatActivity` по use-case (send/media/retry/reactions), не UI rewrite.
- Дробление `MessageAdapter` на рендереры/мапперы.
- Java->Kotlin для новых выделяемых классов.

### P2
- Остальные большие Activities/util stores.
- Дальнейшее снижение Throwable ignored по P0 путям.

## 6. Незавершённые пункты аудита (следующий шаг Фазы 0)

- [ ] Подсчитать классы >200 строк (точный список).
- [ ] Инвентаризировать `StanzaListener`/`ConnectionListener`/`addAsyncStanzaListener`.
- [ ] Найти MAM/RSM места (`MamManager`, queryid, paging).
- [ ] Найти roster/presence/resource conflict обработку.
- [ ] Найти `!!`, `lateinit`, `println`, `Log.` в Kotlin/Java.
- [ ] Отметить дублирование stanza parsing/dispatch.
- [ ] Подготовить финальную таблицу P0/P1/P2 с риском и порядком PR.

## 7. Стоп-точка

Код не менялся. Нужное подтверждение: начинать ли Фазу 0 полностью (с таблицами/поиском по listeners/MAM/roster/presence) и в каком формате фиксировать результаты.
