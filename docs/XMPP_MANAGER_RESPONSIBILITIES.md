# XmppManager — Responsibility Map (P2-X1)

Дата: 2026-12-21

## Обзор
Singleton `XmppManager` — центральный фасад XMPP-стека (7146 строк). Содержит Connection, Stanza listeners (message/presence/roomEvents), MAM, OMEMO, MUC, Presence, reconnect watchdog. **Цель карты**: выделить ответственность каждого блока перед дроблением и написать characterization tests (P2-X2).

## 1. Конфигурация и инициализация
| Компонент | Ключевые поля | Зависимости | Входные точки |
|-----------|---------------|-------------|--------------|
| `XmppManager(Context ctx)` | `ctx`, `conn`, `crypto`, `prefs`, `keyPrefs`, `mucManager`, `botManager`, `roomCatalogManager`, `messageProcessor`, `connectionManager` | `Context.getSharedPreferences`, `MucManager(this)`, `BotManager(this)`, `RoomCatalogManager(this)`, `MessageProcessor(this)`, `ConnectionManager(this)` | Создается через `XmppManager.get(ctx)` (Singleton). Конструктор инициализируетPrefs, Random resource, MUC/боты/каталог/процессор/менеджер соединения. Риск: NPE если ctx null; resource-conflict при reuse одного ресурса на переподключениях (конфликт watchdog — см. P2-X3). |

## 2. Stanza Listeners (входящие сообщения)
| Слушатель | Тип Stanza | Фильтр | Ключевая логика | Входные точки |
|-----------|------------|--------|----------------|--------------|
| `messageListener` | `Message` (любое) | `StanzaTypeFilter.MESSAGE` | Вызывает `handleIncoming(stanza)` → try/catch + DiagLog.w. Логирует провал и продолжает. | Регистрируется в `ConnectionManager.attachMessageListener(connection)` (строки 787-791) и вызывается Smack'ом при поступлении message. Деакт регистрации — `detachListener(connection, listener)` (строка 4440). Риск: порядок вызова влияет на то, какие сообщения обработаны первыми при reconnect. |
| `presenceListener` | `Presence` | `StanzaTypeFilter.PRESENCE` | Обрабатывает `Presence.Type.available/unavailable/subscribe/subsubscribed/unsubscribed`, mode `away/xa/dnd`. Вызывает `sendPresenceSafely`, обновляет `ChatStore.setStatus`, FriendsStore, emitSocialChanged. Также вызывает `announceKey(fromBare, true)` для OMEMO session announcement. | Регистрируется в `ConnectionManager` (строка 789). Вызывается при каждом presence stanza. Критически важна для multi-device state sync. Риск: если `presenceListener` бросает исключение — catch в `processStanza` съедает его (`catch (Throwable ignored)`), что может скрыть сбой подписки. |
| `roomEventsListener` | `Message` headline (body starts `{`) | `StanzaTypeFilter.MESSAGE` + check `body.startsWith("{")` | Парсит JSON-тел: `evt.optString("op")` → `destroy`/`ban`/`settings`/`member_joined`/`member_left`/`role_changed`. Вызывает `applyRoomEvent(evt)` → `RoomStatusStore.markDeleted/ban/updateRoomMeta/markMemberJoined/markMemberLeft/setOwnRole`. Вызывает `ChatStore.notifyListeners()`. Логгирует `JSONException` (пропускает невалидный événement, не ломает слушатель). | Регистрируется в `ConnectionManager` (строка 791). Единственный путь, через который приходят события уничтожения/бана/настройки комнаты из `mod_hg_room_events`. Риск: порядок обработки roomEventsListener относительно messageListener/presenceListener влияет на состояние OMEMO (комната может стать незашифрованной после reconnect, если не переподписаться — см. P2-X3 примечания). |
| `invitationListener` (внутри `attachMessageListener`) | `MUC Invitation` | Вызывается через `MultiUserChatManager.getInstanceFor(connection).addInvitationListener` | Защита от дублей: `if (invitationAttachedFor != connection)` — на resumes (XEP-0198) тот же connection не накапливает дубли приглашений. Логирует ошибки try/catch. | Регистрируется внутри `attachMessageListener` при первом подключении connection. Риск: если connection меняется (reconnect) без очистки старого, invitationListener может дублироваться (хотя guard есть). |

## 3. MAM / Archive (XEP-0313)
| Компонент | Метод | Args | Зависимость | Риск |
|-----------|-------|------|------------|------|
| `syncMam(c)` | `MamManager.getInstanceFor(conn)` | None | `AbstractXMPPConnection` | Запускается при `authenticated` ConnectionListener. Синхронизация user archive + room archives. Queryid/RSM pagination. Риск: если `mam.isSupported()` false — тихо возвращается; page failures log-warn. |
| `resyncArchiveFromScratch()` | Сброс `mam_since`, вызов `syncMam(c)` | None | `prefs + conn` | Запускается при открытии чата, если история пустая. Риск: перечитывает весь archive, может переписать timestamp already-on-screen messages (старое поведение, отмечено в коде). |
| `syncArchiveForPeer(@Nullable String peer)` | `MamManager.getInstanceFor(conn).queryArchive(MamQueryArgs.builder().limitResultsToJid(...).setResultPageSizeTo(100).queryLastPage()` | peer Jid | `conn + peer Jid` | Per-peer self-heal: fetch only this peer's MAM history. Цикл pagePrevious до localOldest. Риск: bekannteRun >= 2 останавливает walk; одна fully-stored page может быть duplicates. |
| `insertArchiveBatch` | Объединитель страниц MAM результатов | target, ext, cutoff | inner | Shared между user и room archive sync. Риск: порядок merge (prepend older vs append newer) критичен для хронологичности. |

## 4. OMEMO
| Точка входа | Что делает | Риск |
|-------------|------------|------|
| `announceKey(fromBare, true)` (из presenceListener) | Announces OMEMO session key при подписке/подписании. | Без этого peer не может сразу отправлять encrypted messages (first message error "no key"). |
| `setupOmemo(c)` (из ConnectionListener.authenticated) | Вызывается в отдельном потоке после auth. Инициализирует OMEMO manager, PEP publish. | Synchronous PEP publish может блокировать login screen — в коде есть комментарий, что resultOk=true разблокирует UI до завершения OMEMO init. |
| `omemoSupport` (util/OmemoSupport.java) | OMEMO manager rebind на reconnect; `IllegalStateException` при повторном init. | Зависит от статического состояния manager. |

## 5. Presence / Roster
| Метод | Что делает | Зависимость |
|------|------------|------------|
| `sendPresenceSafely(c, to, type)` | Отправляет Presence stanza (subscribed/unsubscribed/unavailable/available/away/xa/dnd). Проверяет `c != null && to != null && c.isConnected() && c.isAuthenticated()`. В catch(log-only) на сбой отправки. | `AbstractXMPPConnection` |
| `FriendsStore` операции (add/remove/incoming/outgoing) | Уровни дружбы/подписки. Вызывается из `presenceListener`. | `ChatStore` / `FriendsStore` |
| `sendPresenceSafely` при `subscribe` | После mutual subscription отправляет `subscribed` и вызывает `announceKey`. | Критично для OMEMO-first-message. |
| `roomEventsListener` presence-отношения | Обрабатывает `subscribe/unsubscribe` в контексте headline-сообщений, а не pure Presence stanzas. | Влияет на `FriendsStore`. |

## 6. Reconnect / Watchdog
| Компонент | Детализация | Риск |
|-----------|--------------|------|
| `ConnectionManager.connectionListener` | `connected` → re-attach messageListener; `authenticated` → attachMessageListener + `setupOmemo(c)` in thread + syncMAM + joinChannels + syncBookmarks + refreshBlockList + refreshContactAvatars + resendFailedTextMessages. | Огромный блок инициализации при каждом входе; любое исключение catch+log, UI блокируется только `resultOk = true` сразу, OMEMO init runs async. |
| `ConnectionManager.enableAutoReconnect(connection)` | `ReconnectionManager.getInstanceFor(connection).disableAutomaticReconnection();` then `startWatchdog()`. | Watchdog заменяет Smack'овский reconnect thread. Комментарий: "our manual reconnect used to race and produce duplicate sessions (conflict loop)". |
| `startWatchdog()` | `private final Thread watchdog = new Thread(...)` с `loop` и `Thread.sleep(500)`. Ограничение: "один reconnect attempt at a time" (одиночный полёт). | Если включен Smack auto-reconnect + own watchdog — дублирование сессий (conflict loop). Включен только один из них. |
| `XmppManager.lastConnectedAt` | `volatile long` — epoch ms последнего successful connect. Используется для игнорирования call offers во время initial sync window. | Используется emitConnected. |
| `"connection dropped live messages during reconnects"` (~XmppManager ~945) | Known behaviour note. | При reconnect могут теряться сообщения, пришедшие во время окна sync. |

## 7. Resource Conflict / Setrole / Closeold
| Комментарии в коде (~XmppManager ~3143, ~3160) | "locked out on the next reconnect" — политика `closeold` или `setrole` (умолчание ejabberd/Smack) влияет на multi-device поведение. | **Важно**: при выделении `RosterManager`/roster push слой нужно зафиксировать текущую политику, иначе multi-device поведение изменится. |

## 8. Точки входа для других модулей
| Модуль | Вызывает XmppManager метод | Контекст |
|--------|------------------------|----------|
| `ConnectionManager` | `attachMessageListener`, `enableAutoReconnect`, `startWatchdog`, `connectionListener` (connected/authenticated) | — |
| `DiagLog` | `w("XMPP", ...)`, `i("XMPP", ...)`, `w("MUC", ...)`, `w("ROSTER", ...)`, `w("MAM", ...)`, `e("OMEMO", ...)` | Все логирование XMPP-событий. |
| `FriendsStore`, `ChatStore` | `setStatus`, `markDeleted`, `markBanned`, `markMemberJoined/Left`, `setOwnRole` (из `roomEventsListener` → `applyRoomEvent`) | — |
