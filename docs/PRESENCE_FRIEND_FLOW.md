# PRESENCE_FRIEND_FLOW (P2-X6, friend-presence seam)

## Назначение

Pure decision-helper для friend-presence веток в `XmppManager.presenceListener`
(`subscribe` / `subscribed` / `unsubscribed`).

Цель P2-X6: вынести решение "какие side-effects нужны" из Smack/Android/store кода,
чтобы логику можно было unit-тестировать без поведения-изменений.

Файлы:
- `app/src/main/java/com/haligali/messenger/util/PresenceFriendFlow.kt`
- `app/src/test/java/com/haligali/messenger/util/PresenceFriendFlowTest.java`

## Контракт (1:1 с XmppManager)

Вход:
- `event`: `SUBSCRIBE | SUBSCRIBED | UNSUBSCRIBED`
- `alreadyFriends`: `FriendsStore.isFriend(fromBare)` (актуально для `SUBSCRIBE`)
- `iAsked`: `FriendsStore.hasOutgoing(fromBare)` (актуально для `SUBSCRIBE`)

Выход (`Decision`) — явные флаги side-effects:

| event | условие | outcome | sendSubscribedPresence | addFriend | removeOutgoing | removeIncoming | addIncoming | announceKey | emitSocialChanged |
|---|---|---|---:|---:|---:|---:|---:|---:|---:|
| SUBSCRIBE | `alreadyFriends OR iAsked` | `MUTUAL_SUBSCRIBE_ACCEPTED` | yes | yes | yes | yes | no | yes | yes |
| SUBSCRIBE | иначе | `INCOMING_REQUEST` | no | no | no | no | yes | no | yes |
| SUBSCRIBED | — | `OUTGOING_APPROVED` | no | yes | yes | no | no | yes | yes |
| UNSUBSCRIBED | — | `OUTGOING_DECLINED_OR_REVOKED` | no | no | yes | no | no | no | yes |

Соответствие коду:
- `SUBSCRIBE` mutual: `sendPresenceSafely(subscribed)`, `FriendsStore.add`, `removeOutgoing`, `removeIncoming`, `announceKey(..., true)`, `emitSocialChanged()`.
- `SUBSCRIBE` incoming: `FriendsStore.addIncoming`, `emitSocialChanged()`.
- `SUBSCRIBED`: `FriendsStore.add`, `FriendsStore.removeOutgoing`, `announceKey(..., true)`, `emitSocialChanged()`.
- `UNSUBSCRIBED`: `FriendsStore.removeOutgoing`, `emitSocialChanged()`.

## Что намеренно НЕ в helper

- Smack/Android типы, `sendPresenceSafely`, `FriendsStore`, `announceKey`, `emitSocialChanged`.
- Логи `DiagLog` (наблюдаемость; порядок/текст остаются в call-site).
- Нормализация JID/self-check/игнор своих presence (остаётся в `XmppManager`).
- Изменение порядка side-effects в самом `XmppManager` (этот шаг только выделяет decision-seam).

## Риски / заметки

- **Риск дрейфа контракта:** если XmppManager изменит friend-flow ветки, helper+тесты нужно обновить синхронно. Тесты фиксируют текущий контракт.
- **Порядок side-effects:** helper фиксирует набор действий, но не исполняет их; при интеграции в XmppManager порядок должен остаться как сейчас.
- **`announceKey` только на mutual/approved:** это текущее поведение (чтобы новый peer мог сразу шифровать). Не менять без отдельного решения.
- **`UNSUBSCRIBED` чистит только outgoing:** текущее поведение сохранено (входящий pending не трогается).

## Статус

P2-X6 seam подготовлен (pure helper + JVM тесты + контракт). Интеграция в `XmppManager` — отдельный безопасный шаг (не в этом T1 scope).
