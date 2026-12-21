# Presence / Roster — карта ответственностей (P2-X6, стартовый срез)

Дата: 2026-12-21

## Где сейчас (факт по коду)

### XmppManager (`app/src/main/java/com/haligali/messenger/XmppManager.java`)
- `presenceListener` (~4247-4312) — входящие `Presence` stanza:
  - `unavailable` -> `ChatStore.STATUS_OFFLINE`
  - `available` + `away|xa|dnd` -> `ChatStore.STATUS_AWAY`
  - `available` + иначе (`chat`/null/другое) -> `ChatStore.STATUS_ONLINE`
  - `subscribe` -> friend-request flow (mutual/входящий), `sendPresenceSafely(subscribed)`, `FriendsStore` updates, `announceKey`, `emitSocialChanged()`
  - `subscribed` -> подтвердить исходящий запрос, `FriendsStore` updates, `announceKey`, `emitSocialChanged()`
  - `unsubscribed` -> снять outgoing, `emitSocialChanged()`
  - ошибки глушатся `catch (Throwable ignored) {}` (риски скрытых регрессий).
- `sendPresenceSafely(c, to, type)` (~4198-4213) — guard (null/disconnected/not-authenticated), отправка `PresenceBuilder`, log-only при ошибке.
- `requestFriend/acceptFriend/declineFriend` (~4138-4205) — исходящие presence subscribe/subscribed/unsubscribed + обновление `FriendsStore` + `announceKey`.
- `applyOnlinePrivacy()` (~3869-3895) — публикует `available`/`unavailable` в зависимости от `PrivacyPrefs.isOnlineHidden()` (broadcast privacy, не меняет статус контактов).
- `userExists(...)` (~6731+) — проверка roster entry через `Roster.getInstanceFor(c).getEntry(...)` (read-only использование roster).

### ConnectionManager (`app/src/main/java/com/haligali/messenger/ConnectionManager.java`)
- Инициализация roster store (XEP-0237) (~283-295): `DirectoryRosterStore` + `Roster.getInstanceFor(c).setRosterStore(store)`.
- Фоновый "roster sync" после authenticated (~420-450): поток `roster-sync` читает `roster.getEntries()`, фильтрует `none/remove`, добавляет bare JID в `FriendsStore`, логирует `versioningSupported`, вызывает `xmpp.flushPendingControls()`.
- На `authenticated` также вызываются `xmpp.applyOnlinePrivacy()` и `xmpp.refreshBlockList()` (см. ConnectionManager authenticated блок).

### Замечание по именам из задачи
Методов с именами `refreshRoster` / `applyPresenceSnapshot` / `probePresence` в `XmppManager.java` не найдено. Фактические аналоги:
- "refresh roster" — фоновый roster-sync в `ConnectionManager` (после auth).
- "presence snapshot/apply" — нет отдельного snapshot-метода; статус обновляется инкрементально через `presenceListener`, а self-presence публикается через `applyOnlinePrivacy()`.

## Риски (behavior-sensitive)
- Порядок side-effects в friend-request flow (`sendPresenceSafely`/`FriendsStore`/`announceKey`/`emitSocialChanged`) влияет на взаимную подписку и первый OMEMO-сообщение.
- Маппинг статуса (`away/xa/dnd -> away`, иначе online) завязан на UI (`ChatStore` статусные индикаторы).
- `presenceListener` ловит `Throwable` и молча игнорирует — реальные ошибки легко скрыть.
- Roster sync в `ConnectionManager` работает в фоне с retry/sleep; меняет локальный `FriendsStore` и триггерит control flush.
- `applyOnlinePrivacy()` шлёт broadcast unavailable/available: изменение может сломать ожидание "онлайн-скрыт, но соединение живое".

## Безопасный seam (сделано в P2-X6 старт)
- `app/src/main/java/com/haligali/messenger/util/PresenceRosterHelper.kt`
  - `statusForPresence(type, mode)` — pure маппинг presence type/mode -> `ChatStore` статус (`online/offline/away`) или `null` если тип не должен менять статус.
  - `isAwayMode(mode)` — pure правило для `away/xa/dnd`.
  - Без Smack/Android типов; строки нормализуются defensively (поведение для валидных Smack-значений не меняется).
- `app/src/test/java/com/haligali/messenger/util/PresenceRosterHelperTest.java` — JVM контракт на маппинг и edge-cases.

## Следующие шаги (не в этом срезе)
1. Подключить `PresenceRosterHelper` в `XmppManager.presenceListener` минимальным делегированием (сохранить порядок friend-flow веток).
2. Добавить characterization tests для friend-request веток (subscribe/subscribed/unsubscribed) через небольшой порт/фейк (без Smack network).
3. Рассмотреть выделение roster-sync/friend-presence orchestration из `ConnectionManager`/`XmppManager` только после фиксации контрактов по side-effects.
4. Не менять регистрацию listeners/порядок (P2-X4 контракт) и не трогать OMEMO announce-последовательность.
