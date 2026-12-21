# API событий комнат (ejabberd → клиент)

Спецификация headline-событий, которые `mod_hg_room_events` рассылает участникам MUC-комнаты. Статус внедрения и деплой — в `docs/REALTIME_SYNC.md`.

## Транспорт

- XMPP message type: `headline`.
- Отправитель: `server@<host>/events`.
- Получатели: пользователи, которые сейчас в комнате (`muc_online_users`). Офлайн-участник получит событие при следующем подключении через `mod_offline` (см. ограничение 5.4.1/REALTIME_SYNC).
- Тело (`<body>`) — JSON UTF-8, один объект.

## Формат

### Одиночное событие (плоский JSON)

```json
{"op":"destroy","jid":"news@conference.host","ts":1797786372055}
```

### Пакет (batch)

Если за окно буферизации накопилось несколько событий для одного получателя, модуль отправляет один stanza:

```json
{
  "op": "batch",
  "events": [
    {"op":"member_joined","jid":"news@conference.host","by":"alice@host","count":42,"ts":1797786372055},
    {"op":"member_left","jid":"news@conference.host","by":"bob@host","count":41,"ts":1797786372056}
  ]
}
```

Клиент обязан поддерживать оба формата (плоский и `batch`).

## Общие поля

| Поле | Тип | Обяз. | Описание |
|---|---|---:|---|
| `op` | string | да | Тип события (`destroy`, `ban`, `settings`, `member_joined`, `member_left`, `role_changed`, `batch`) |
| `jid` | string | да (кроме `batch`) | Bare JID комнаты (`name@conference.host`) |
| `ts` | integer | рекомендуется | Время события, unix milliseconds. Используется для идемпотентности |

## События

### `destroy` — комната удалена

```json
{"op":"destroy","jid":"news@conference.host","ts":1797786372055}
```

| Поле | Тип | Описание |
|---|---|---|
| `jid` | string | JID удалённой комнаты |
| `ts` | integer | Метка времени |

Источник: IQ удаления комнаты (`muc#owner destroy`) до фактического уничтожения, чтобы получатели ещё были известны. Дедупликация с хуком `room_destroyed` — по ключу `{destroy, RoomJid}`.

Поведение клиента: пометить комнату удалённой локально (`RoomStatusStore`), убрать из активного каталога/списка.

### `ban` — пользователь забанен (outcast)

```json
{"op":"ban","jid":"news@conference.host","by":"moderator@host","ts":1797786372055}
```

| Поле | Тип | Описание |
|---|---|---|
| `jid` | string | JID комнаты |
| `by` | string | Кто выдал ban (bare JID) |
| `ts` | integer | Метка времени |

Источник: `muc_process_iq` (`muc#admin`, affiliation=`outcast`). Отправляется самому забаненному участнику.

Поведение клиента: пометить комнату как banned для себя, закрыть доступ к отправке.

### `settings` — изменены настройки комнаты

```json
{"op":"settings","jid":"news@conference.host","ts":1797786372055,"fields":{"title":"Новости","description":"коротко"}}
```

| Поле | Тип | Описание |
|---|---|---|
| `jid` | string | JID комнаты |
| `fields` | object | Изменённые поля (только присутствующие ключи) |
| `fields.title` | string | Новое название |
| `fields.description` | string | Новое описание |
| `ts` | integer | Метка времени |

Источник: `muc_process_iq` (конфиг комнаты), читается до применения. Отправитель проверяется по affiliation (`owner`/`admin`).

Поведение клиента: обновить локальные метаданные комнаты, если `ts` новее локальной версии.

### `member_joined` — участник вошёл

```json
{"op":"member_joined","jid":"news@conference.host","by":"alice@host","count":42,"ts":1797786372055}
```

| Поле | Тип | Описание |
|---|---|---|
| `jid` | string | JID комнаты |
| `by` | string | Bare JID вошедшего |
| `count` | integer | Текущее число участников после входа |
| `ts` | integer | Метка времени |

Источник: хук `join_room` (ejabberd 23.10).

Поведение клиента: обновить счётчик участников в `RoomStatusStore`.

### `member_left` — участник вышел

```json
{"op":"member_left","jid":"news@conference.host","by":"alice@host","count":41,"ts":1797786372055}
```

| Поле | Тип | Описание |
|---|---|---|
| `jid` | string | JID комнаты |
| `by` | string | Bare JID вышедшего |
| `count` | integer | Текущее число участников после выхода |
| `ts` | integer | Метка времени |

Источник: хук `leave_room` (ejabberd 23.10).

Поведение клиента: обновить счётчик участников в `RoomStatusStore`.

### `role_changed` — изменена роль/affiliation

```json
{"op":"role_changed","jid":"news@conference.host","ts":1797786372055,"user":"alice@host","affiliation":"admin","role":"ADMIN","by":"owner@host"}
```

| Поле | Тип | Описание |
|---|---|---|
| `jid` | string | JID комнаты |
| `user` | string | Bare JID пользователя, чья роль изменилась |
| `affiliation` | string | Новая affiliation (`owner`, `admin`, `member`, `outcast`, `none`, ...) |
| `role` | string | Роль, как её отдаёт ejabberd/XMPP (`ADMIN` и т.п.) |
| `by` | string | Кто изменил роль |
| `ts` | integer | Метка времени |

Источник: `muc_process_iq` (`muc#admin`).

Поведение клиента: если `user` — текущий пользователь, обновить собственную роль в `RoomStatusStore` (только если событие новее). Полные права при открытии настроек всё равно сверяются с сервером.

## Идемпотентность и порядок

- Клиент хранит последний применённый `ts` на комнату (`RoomEventRules.isNewer`).
- Событие применяется только если его `ts > lastTs` для этой комнаты.
- Событие без `ts` считается актуальным (применяется), чтобы не терять легаси/нестандартные сообщения.
- `destroy`/`ban` дополнительно дедуплицируются по смыслу (повторное применение безопасно).
- Для `settings`/`role_changed` событие может прийти чуть раньше фактического применения комнатой; клиент обрабатывает это идемпотентно.

## Батчинг и дедупликация на сервере

Реализация: `server/ejabberd/mod_hg_room_events.erl`, чистая логика — `server/ejabberd/hg_room_events_json.erl`.

- События буферизуются и группируются по получателю.
- Для одного получателя одинаковые события дедуплицируются (ключ включает `op` и `jid`; см. реализацию `single_event/group`).
- При нескольких событиях за окно отправляется один `batch`.
- Тесты: `server/ejabberd/hg_room_events_json_tests.erl` (запуск в CI и локально через `erlc`+`erl -noshell`).

## Ограничения

- Получатели — текущие онлайн-участники комнаты (не все аффилированные). Расширение до полного состава требует чтения состояния комнаты.
- `room_destroyed` без IQ (сбой процесса) может дать событие без получателей; нормальный путь — IQ destroy.
- FCM/push для пробуждения офлайн-клиента не реализован (раздел 4.3).

## Связанные документы

- `docs/REALTIME_SYNC.md` — план/статус/деплой.
- `docs/REMEDIATION_PLAN.md` — разделы 4 и 5.4.
- `server/ejabberd/mod_hg_room_events.erl` — модуль.
- `server/ejabberd/hg_room_events_json.erl` — JSON/батчинг.
