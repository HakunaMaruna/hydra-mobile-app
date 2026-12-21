# API событий комнат (ejabberd → клиент)

Спецификация серверных real-time событий комнат Hydra. Источник истины по реализации: `server/ejabberd/mod_hg_room_events.erl`, форматирование/батчинг — `server/ejabberd/hg_room_events_json.erl`, клиентский обработчик — `XmppManager.roomEventsListener` / `applyRoomEvent()`.

Связанный документ по деплою и статусу: `docs/REALTIME_SYNC.md`.

## Транспорт

- XMPP stanza: `<message type="headline">` от сервера к bare-JID участника.
- Тело (`<body>`) — JSON-объект UTF-8 (одно событие) или батч.
- Доставка только участникам конкретной комнаты (affiliated members/known recipients), не broadcast по всему серверу.
- Доставка best-effort: событие не блокирует MUC-операцию; ошибки логируются на сервере (`mod_hg_room_events ... failed`).

## Конверт

### Одно событие (legacy/совместимая форма)

```json
{"op":"destroy","jid":"news@conference.localhost","ts":1797786372055}
```

### Батч

Сервер буферизует события на ~`1000 ms` (`FLUSH_MS`) и отправляет один stanza на получателя. Одинаковое событие `{op, roomJid}` (или более узкий ключ для role/settings) подавляется на `30000 ms` (`DEDUPE_MS`) для того же получателя.

```json
{
  "op": "batch",
  "events": [
    {"op":"member_joined","jid":"news@conference.localhost","by":"alice@localhost","count":42,"ts":1797786372055},
    {"op":"settings","jid":"news@conference.localhost","ts":1797786372056,"fields":{"title":"Новости"}}
  ]
}
```

Если в буфере осталось одно событие, сервер отправляет плоский объект (без `batch`) для обратной совместимости со старыми клиентами.

## Общие поля

| Поле | Тип | Обяз. | Описание |
|---|---|---:|---|
| `op` | string | да | Тип события. |
| `jid` | string | да | Bare JID комнаты (`room@conference.domain`). |
| `ts` | number (ms epoch) | да* | Время генерации на сервере, миллисекунды Unix epoch. Клиент применяет событие, если `ts` новее последнего применённого `ts` для комнаты; событие без `ts` считается актуальным. |
| `by` | string | нет | Bare JID инициатора (кто выполнил действие), если известен. |

\* Сервер всегда ставит `ts`; клиенту следует быть терпимым к отсутствию.

## События

### `destroy` — комната удалена

```json
{"op":"destroy","jid":"news@conference.localhost","by":"owner@localhost","ts":1797786372055}
```

Источник: `muc_process_iq` (IQ удаления комнаты `muc#owner` + `destroy`, пока участники ещё известны) и/или хуки `room_destroyed` / `muc_room_destroyed` (legacy). Дубликаты гасятся дедупликацией `{destroy, roomJid}`.

Клиент: `RoomStatusStore.markDeleted(jid, ts)`.

### `ban` — пользователь забанен (outcast)

```json
{"op":"ban","jid":"news@conference.localhost","by":"admin@localhost","ts":1797786372055}
```

Источник: `muc_process_iq` (`muc#admin`, affiliation `outcast`). Отправляется целевому пользователю; `role_changed` для того же пользователя тоже отправляется (с dedupe-ключом по пользователю/аффилиации).

Клиент: `RoomStatusStore.markBanned(jid, ts)`.

### `settings` — настройки комнаты изменены

```json
{
  "op":"settings",
  "jid":"news@conference.localhost",
  "ts":1797786372055,
  "fields":{"title":"Новости","description":"Коротко о главном"}
}
```

Поля `fields` (только изменённые/присутствующие в submit):

| Поле | Источник XMPP | Описание |
|---|---|---|
| `title` | `muc#roomconfig_roomname` / `roomname` | Название комнаты. |
| `description` | `muc#roomconfig_roomdesc` / `roomdesc` | Описание комнаты. |

Источник: `muc_process_iq` (`muc#owner` config submit). Отправитель должен быть `owner` комнаты. Событие может прийти чуть раньше подтверждения комнаты; применяется идемпотентно по `ts`.

Клиент: `RoomStatusStore.updateRoomMeta(jid, fields, ts)`.

### `member_joined` / `member_left` — участник вошёл/вышел

```json
{"op":"member_joined","jid":"news@conference.localhost","by":"alice@localhost","count":42,"ts":1797786372055}
{"op":"member_left","jid":"news@conference.localhost","by":"alice@localhost","count":41,"ts":1797786372055}
```

| Поле | Тип | Описание |
|---|---|---|
| `by` | string | Bare JID вошедшего/вышедшего. |
| `count` | number | Текущее число affiliated members после изменения; `-1` если неизвестно. |

Источник: хуки `join_room` / `leave_room`.

Клиент: `RoomStatusStore.markMemberJoined/markMemberLeft(jid, ts, count)`.

### `role_changed` — изменена роль/аффилиация участника

```json
{
  "op":"role_changed",
  "jid":"news@conference.localhost",
  "ts":1797786372055,
  "user":"alice@localhost",
  "affiliation":"admin",
  "role":"ADMIN",
  "by":"owner@localhost"
}
```

| Поле | Тип | Описание |
|---|---|---|
| `user` | string | Bare JID пользователя, чья роль изменилась. |
| `affiliation` | string | Новая affiliation (`owner`, `admin`, `member`, `outcast`, `none`, ...). |
| `role` | string | Верхний регистр affiliation для удобства клиента. |
| `by` | string | Кто изменил роль. |

Источник: `muc_process_iq` (`muc#admin` items), только от `owner`/`admin`. Событие не шлётся, если affiliation фактически не изменилась.

Клиент: применяет только если `user` совпадает с собственным bare JID (`RoomStatusStore.setOwnRole`).

## Гарантии и ограничения

- **Не гарантия доставки:** headline без MAM/ack; при офлайне событие может быть потеряно. Клиент должен уметь восстанавливаться через обычную синхронизацию каталога/состояния комнат.
- **Идемпотентность:** клиент обязан применять по `ts` (last-write-wins per room/status field).
- **Порядок:** не гарантирован между разными stanza; внутри батча — в порядке буфера.
- **Дедупликация на сервере:** одинаковый `{op, roomJid}` подавляется в окне 30 сек на получателя; `settings`/`role_changed` используют более узкий ключ.
- **Совместимость:** новый клиент понимает и плоский объект, и `batch`; старый клиент понимает плоский объект (сервер его и отправляет при одиночном событии).
- **Ограничение ejabberd 23.10+:** нет нативного хука на изменение конфига/аффилиации, поэтому `settings`/`role_changed` вычисляются из `muc_process_iq` до применения изменения комнатой.

## Версионирование

Текущий формат — неявная v1 (поле `op` + `ts`). При несовместимых изменениях добавлять новое поле `v` или новый `op`, сохраняя старые события до миграции клиентов.
