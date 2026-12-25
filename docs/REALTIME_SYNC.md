# Real-time sync — план и статус (раздел 4)

Документ закрывает раздел 4 `docs/REMEDIATION_PLAN.md` и служит спецификацией
событий (пункт 8.1.2).

## План работ

| Пункт | Что нужно было сделать | Как сделано |
|-------|------------------------|-------------|
| 4.1.1 | Модуль событий комнат на сервере | `server/ejabberd/mod_hg_room_events.erl`, батчинг в `hg_room_events_json.erl` |
| 4.1.2 | Событие `op=settings` при смене названия/описания | Хук `muc_process_iq`: конфиг комнаты читается до применения, событие получают участники |
| 4.1.3 | События `member_joined` / `member_left` | Хуки `join_room` / `leave_room` (23.10) + счётчик участников |
| 4.1.4 | Событие `role_changed` | Хук `muc_process_iq` (`muc#admin`): `user`, `affiliation`, `role`, `by`; outcast шлёт `ban` самому забаненному |
| 4.1.5 | Логирование исходящих событий | `logger:info` с опом, комнатой, числом получателей |
| 4.2.1 | Клиентский слушатель событий | `XmppManager.roomEventsListener` |
| 4.2.2 | Обработка `member_joined` / `member_left` | `RoomStatusStore` хранит счётчик, его берёт список чатов |
| 4.2.3 | Обработка `role_changed` | `RoomStatusStore.setOwnRole` — роль применяется, если событие новее |
| 4.2.4 | Идемпотентность по `ts` | `RoomEventRules.isNewer` + последний `ts` на комнату |
| 4.2.5 | Буферизация для фона | Статус/счётчик/роль переживают смерть процесса (SharedPreferences) |
| 4.3.2–4.3.4 | FCM push | Подключён для push по входящим сообщениям моста: токен регистрируется на `/api/me/push/fcm`, сервер шлёт FCM HTTP v1 (`hydra-chat-b2890`); общие XMPP room_events FCM пока не покрывает |
| 4.4.2 | Optimistic rename/description/role/ban | Rename и описание: локально сразу + откат при ошибке сервера |
| 4.5.1 | Версия/`updated_at` комнаты в API | `/api/public/rooms`: поля `version`, `updatedAt` |
| 4.5.2 | Клиент сравнивает версии | `ChannelSettings.catalogVersion`, неизменённые комнаты не перезаписываются |
| 4.5.3 | Сверка через `?since=<ms>` | Сервер фильтрует по `updatedAt`, клиент хранит точку синхронизации |

## Формат событий

Одно событие — плоский JSON, несколько — батч (см. `hg_room_events_json.erl`):

```json
{"op":"destroy","jid":"news@conference.host","ts":1797786372055}
{"op":"member_joined","jid":"news@conference.host","by":"alice@host","count":42,"ts":1797786372055}
{"op":"member_left","jid":"news@conference.host","by":"alice@host","count":41,"ts":1797786372055}
{"op":"settings","jid":"news@conference.host","ts":1797786372055,"fields":{"title":"Новости","description":"коротко"}}
{"op":"role_changed","jid":"news@conference.host","ts":1797786372055,"user":"alice@host","affiliation":"admin","role":"ADMIN","by":"owner@host"}
{"op":"batch","events":[ ... ]}
```

События получают только участники комнаты. Клиент применяет событие, если его
`ts` больше последнего применённого `ts` для этой комнаты. Событие без `ts`
считается актуальным.

## Сборка и деплой модуля

1. Сборка — только GitHub Actions (`build-server-modules.yml`): шаг
   «Compile room-events module against ejabberd 26.09 headers» качает исходники
   релиза `26.09` и пакет `xmpp-1.13.5` (оттуда `xmpp_codec.hrl` и `jid.hrl`),
   собирает бим и кладёт его в артефакт `ejabberd-beams` вместе с
   `hg_room_events_json.beam`.
2. На сервере под `user1` (есть `docker` и `sudo`):

```sh
cd ~/hydra-deploy/beams   # сюда положены бимы из артефакта
TS=$(date +%Y%m%d-%H%M%S); mkdir -p ~/hydra-deploy/backup/$TS
sudo cp -a /opt/haligali/ejabberd/ejabberd-pgsql.yml ~/hydra-deploy/backup/$TS/
# бимы лежат в /opt/ejabberd/modules и подключаются bind-mount'ом, поэтому
# docker cp не нужен; после замены файла на хосте контейнер надо перезапустить,
# иначе он продолжит использовать старый inode.
sudo cp mod_hg_room_events.beam hg_room_events_json.beam /opt/ejabberd/modules/
docker restart haligali-ejabberd
```

3. В `ejabberd-pgsql.yml` в секции `modules:` должна быть строка
   `mod_hg_room_events: {}` (добавлена 2026-12-21).
4. Проверка: `docker logs haligali-ejabberd | grep room_events` — при заходе в
   комнату появляется `op=member_joined`, при смене названия — `op=settings`.

> Оба бима (`mod_hg_room_events`, `hg_room_events_json`) подключены bind-mount'ом
> из `/opt/ejabberd/modules`, как `mod_hg_clear` и `mod_hg_invites`: пересоздание
> контейнера их не теряет. Обновление бима требует перезапуска контейнера,
> потому что bind-mount файла привязан к inode.

## Ограничения

- Ни одна версия ejabberd не вызывает хук на смену настроек комнаты или
  аффилиации. Поэтому `settings` и `role_changed` строятся из хука
  `muc_process_iq`: IQ читается до применения комнатой, отправитель
  проверяется по аффилиации (`owner` или `admin`), событие уходит в буфер.
  Событие может прийти на мгновение раньше, чем комната применит изменение;
  клиент применяет оба опа идемпотентно по `ts`.
- Хук `room_destroyed` в ejabberd 24.10 и новее передаёт четвёртый аргумент
  (`Persistent`). Модуль выбирает арность по версии (`destroy_arity/0`),
  поэтому `destroy` работает и на старых, и на новых сборках.
- `room_destroyed` срабатывает уже после того, как комната выгнала всех
  участников, поэтому список получателей пуст. Событие `destroy` берётся из
  IQ удаления (`muc_process_iq`, `muc#owner` + `destroy`), пока участники ещё
  известны; событие из `room_destroyed` гасится ключом дедупликации
  `{destroy, RoomJid}`. Если комнату удаляют не через IQ (сбой процесса), в
  журнале останется строка `op=destroy ... recipients=0`.
- FCM подключён для входящих сообщений Telegram-моста: `HydraFcmRegistration`
  отправляет токен на `/api/me/push/fcm`, воркер моста шлёт FCM HTTP v1 от
  сервисного аккаунта `/etc/haligali/fcm-service-account.json`. Для общих
  XMPP room_events (`destroy/ban/role_changed`) серверный триггер пока не
  добавлен — они по-прежнему доходят через XMPP/archive.
