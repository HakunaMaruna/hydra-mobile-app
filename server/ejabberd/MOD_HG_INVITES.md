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

## Фаза 2 (следующий шаг)

- server-admin HTTP API поверх этих команд (как остальные admin-операции).
- Клиент: `ChannelInviteLinks` читает/пишет через API вместо локальных
  prefs; redeem вызывается при открытии инвайт-ссылки до join;
  pending → экран «заявка отправлена», approve админом → аффилиация member.
- Статистика по ссылкам из `hg_invite_redemption` (кто/когда/по какому токену).
