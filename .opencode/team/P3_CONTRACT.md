# P3 — замороженный контракт (BotFather mini app)

Источник: `docs/botfather-publish-moderation-plan.md` §6, §9 (P3). P0+P1+P2 уже в `main`.

## Идентичность (все owner-роуты)

Сервер резолвит владельца `_miniapp_uid` в порядке:
1. HTTP Basic (логин/пароль XMPP нативного клиента) — основной путь клиента;
2. **подписанный** `initData` (веб-мини-приложение): параметры `user`, `auth_date`,
   `query_id`, `hash` = HMAC-SHA256(MINIAPP_SECRET, «key=value через \n» по
   отсортированным ключам). Неподписанный/просроченный (>86400 c) — отказ;
3. переходный fallback `user_id` (тело для POST, query для GET).

Для GET веб-мини-приложение передаёт `initData` **в query-строке**.

## Новые серверные роуты

### 1. `POST /api/v1/miniapps/initdata` (Basic-auth нативного клиента)
Ответ: `{"initData":"user=<jid>&auth_date=<ts>&query_id=<uuid>&hash=<hex>","auth_date":<ts>,"user":"<jid>"}`
Назначение: клиент получает серверно-подписанный initData и передаёт его в WebView.
Секрет (`MINIAPP_SECRET`) остаётся только на сервере.

### 2. `/api/v1/botfather/*` — owner-scoped (auth `_miniapp_uid`)

| Метод | Путь | Тело/query | Ответ |
|---|---|---|---|
| GET | `/api/v1/botfather/bots` | — | `{"bots":[Bot]}` |
| POST | `/api/v1/botfather/bots` | `{name, description?}` | `{"ok":true,"name","jid","profile_url","token","bot":Bot}` |
| GET | `/api/v1/botfather/bots/{name}` | — | `{"bot":Bot}` |
| GET | `/api/v1/botfather/bots/{name}/token` | — | `{"name","token"}` |
| POST | `/api/v1/botfather/bots/{name}/token` | `{}` | `{"name","token"}` (перевыпуск) |
| POST | `/api/v1/botfather/bots/{name}/update` | `{display_name?,description?,about_text?,tags?[],public?}` | `{"ok":true,"bot":Bot}` |
| POST | `/api/v1/botfather/apps` | `{title, url, short_name?, description?, icon?, category?, tags?[]}` | `{"ok":true,"id","status":"pending","item":Item}` |
| GET | `/api/v1/botfather/apps` | — | алиас `GET /api/v1/miniapps/mine` |

`Bot` (ответ списка/деталей):
```
{ "name","jid","username","display_name","owner","description","about_text",
  "tags":[...], "public":bool, "created","profile_url",
  "has_token":bool, "token_masked":"•••xxxx", "commands_count":int }
```
Токен в списках **маскируется**; полностью — только в create/reissue/show.

Коды ошибок (`_miniapp_error_code`): `bad_bot_name`(400), `reserved`(400),
`bot_exists`(409), `quota_exceeded`(429), `register_failed`(502),
`not_found`(404), `no_token`(409), `bad_url`(400), `bad_title`(400).
Идентичность (как в P1 owner-роутах): `bad_signature`(401), `bad_user`(400).
`POST /api/v1/miniapps/initdata`: `unauthorized`(401), `bad_user`(401), `no_secret`(500).

Квоты создания (как в `botfather.py`): ≤5 ботов на владельца, ≤3 в сутки.
Reserved-имена — как `RESERVED` в `botfather.py` (botfather, support, admin, …).

### Публикация приложения
`POST /api/v1/botfather/apps` = `submissions.create_draft(owner, payload)` →
`submissions.submit(owner, id)` → статус `pending`. Rate-limit `botfather_apps` ≤10/60 c.

### Хранилище ботов
Общий файл `/opt/botfather/bots.json` (env `BOTS_FILE`), как у XMPP-бота и панели.
Запись — под `fcntl.flock(BOTS_FILE + ".lock", LOCK_EX)` + atomic replace.
Схема записи: `{owner, created, token, token_sha256, webhook_url, webhook_secret,
public, tags, description, about_text, display_name, commands}`.

## Веб-мини-приложение (`landing/miniapps/botfather/index.html`)
URL: `https://hydrachat.online/miniapps/botfather/index.html` (одностраничное, self-contained HTML+CSS+JS).
`window.Hydra` доступен только внутри приложения; вне его — `user_id`-fallback заблокирован, показываем «Откройте из приложения Hydra».

Вкладки:
1. **Боты** — список моих ботов (public/masked token), создать (`/newbot`), показать/выпустить токен, public on/off, редактировать (имя/описание/о нас/теги).
2. **Публикация** — форма: название, URL (https), short_name, описание, иконка, категория, теги → `POST /api/v1/botfather/apps` → тост «отправлено на модерацию».
3. **Мои публикации** — `GET /api/v1/miniapps/mine`: карточки со статусом (Черновик/На модерации/Опубликовано/Отклонено + review_note), действия Отправить/Отозвать/Оспорить (апелляция).
4. **Помощь** — как создать бота/приложение, ссылка на docs.

Идентичность: `Hydra.initData()` → во всех запросах (POST — поле `initData`, GET — query `initData`).
Тема/тактильность — через `Hydra.themeParams()`, `Hydra.hapticSelection()` (мягко, при отсутствии — no-op).

## Регистрация приложения
- `landing/miniapps/catalog.json` — добавить запись `id:"botfather"`, `type:"web"`,
  `url:"https://hydrachat.online/miniapps/botfather/index.html"`, `icon:"botfather"`,
  `category:"utilities"`, `fullscreen:true`, `permissions:["network"]`, `featured:true`.
- `MiniAppCatalog.fallback()` в APK — та же запись (офлайн-кэш).

## Клиент
- `BotsActivity`: пункты меню `⋮` → «Создать бота» и «Опубликовать приложение» —
  открывают `MiniAppRegistry.open(this, "botfather")`.
- `MyMiniAppsActivity`: пункт меню → «Мои публикации» (тот же mini app).
- `WebMiniApp`: до `loadUrl` получить подписанный initData (`POST /api/v1/miniapps/initdata`
  с Basic) и вернуть его из `bridge.initData()`; при недоступности — прежний неподписанный
  фолбэк (dev), с коротким таймаутом, загрузку страницы не блокировать дольше ~2 c.
- `CatalogApi`: функция `fetchSignedInitData(context)` для шага выше (Basic-авторизация).

## Приёмка
- Сервер: `python3 tools/test_botfather_api.py`, `test_initdata.py` — зелёные.
- Панель/мини-аппа: `node -c` + DOM-прогон JS с мок-API.
- CI: `server-admin` (валидация) + `pr-gate` (Kotlin unit-тесты).
