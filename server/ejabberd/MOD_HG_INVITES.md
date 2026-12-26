# mod_hg_invites — серверные инвайт-токены (V2, фаза 1)

Серверная истина для инвайт-ссылок комнат вместо клиентских токенов
(`ChannelInviteLinks`, где сервер токен никогда не видел).

## Что делает модуль

- Генерирует токены (32 hex-символа, `crypto:strong_rand_bytes(16)`),
  хранит **только SHA-256 хеш**; плейнтекст возвращается один раз при создании.
- Mnesia `disc_copies`: `hg_invite` (срок, лимит использований, отзыв,
  request-needed) и `hg_invite_redemption` (атрибуция {room,user} → токен,
  статус pending/approved; идемпотентно на пользователя).
- `redeem`: проверка отзыва/срока/лимита, инкремент uses, запись атрибуции.
  Для request-needed возвращает `pending`.
- Апрув заявки = статус + стоковая MUC-аффилиация member
  (`ejabberdctl set_room_affiliation`), которую выставляет вызывающий
  (server-admin). Кастомных MUC-хуков не требуется: ejabberd 26.9 не даёт
  надёжного join-хука, а members-only комната и так не пускает чужих.

## Команды (ejabberdctl, policy restricted)

```
hg-invite-create    room creator days maxuses requestneeded   -> {invite_token}
hg-invite-revoke    token                                     -> rescode
hg-invite-list      room                                      -> {invites, string}
hg-invite-redeem    token user room                           -> {status, atom}
hg-invite-approve   room user                                 -> rescode
hg-invite-reject    room user                                 -> rescode
hg-invite-pending   room                                      -> {pending, string}
```

`days=0` — бессрочно, `maxuses=0` — без лимита, `requestneeded=true|false`.
`revoke` принимает плейнтекст токена или его sha256-hex.

## Сборка и деплой

1. Сборка — только GitHub Actions (`build-server-modules.yml`, OTP 27,
   как в проде): артефакт `ejabberd-beams` с `mod_hg_invites.beam`
   (+ переcompiled `mod_hg_clear.beam` для сверки).
2. На сервере (копирование файла, без сборки): бэкап текущего бима,
   копирование нового в ebin ejabberd, в `ejabberd-pgsql.yml`:
   ```yaml
   modules:
     mod_hg_invites: {}
   ```
   `docker restart haligali-ejabberd`.
3. Проверка: `ejabberdctl hg-invite-create ...`, `hg-invite-list`,
   `hg-invite-redeem ...` — сверка с ожидаемыми результатами.
4. Откат: убрать модуль из конфига, вернуть бэкап бима (или удалить новый),
   рестарт.

## Фаза 2 (реализовано)

- **XMPP IQ-интерфейс** `urn:haligali:invites:0` (регистрируется в `start/2`
  через `gen_iq_handler` на `ejabberd_sm` + `ejabberd_local`):
  - `create` / `list` / `pending` / `approve` / `reject` — только owner/admin
    комнаты (аффилиация проверяется через `mod_muc_room:get_state/1` +
    `mod_muc_room:get_affiliation/2` для онлайн-комнаты; если комната офлайн,
    берутся сохранённые аффилиации из `mod_muc:restore_room/3` — владелец
    может управлять ссылками и в пустом канале/группе);
  - `redeem` — сам себе: прямая ссылка сразу выдаёт аффилиацию `member`
    (`mod_muc_room:change_item/5`), request-needed остаётся `pending`;
  - `revoke` — создатель токена или админ комнаты;
  - `approve` — статус + аффилиация `member`; outcast токеном не воскрешается.
- **server-admin HTTP API** поверх ejabberdctl-команд:
  `POST /api/rooms/<room>/invites/{create,revoke,redeem,approve,reject}` и
  `GET /api/rooms/<room>/invites[/pending]`; approve дополнительно выставляет
  `set_room_affiliation member`. Токены в аудит не пишутся (только префикс хеша).
- Клиент: создание ссылок и redeem при открытии инвайт-ссылки идут через IQ;
  локальные prefs `ChannelInviteLinks` остаются только кэшем плейнтекстов
  для экрана настроек (сервер плейнтексты не хранит и не отдаёт).

## Фаза 3 (следующий шаг)

- Экран заявок комнаты в клиенте (`pending` → approve/reject из приложения).
- Статистика по ссылкам из `hg_invite_redemption` (кто/когда/по какому токену)
  в админ-панели.
- Push-уведомление пользователю после approve его заявки.
