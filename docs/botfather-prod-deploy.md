# Выкладка BotFather (P0–P4 + #10–#12) на прод `msc`

Runbook ручной выкладки. Автоматический `deploy-server-admin` пока запустить
нельзя (секреты `HG_DEPLOY_*` не настроены) — но даже с секретами обычный
`deploy_remote.sh` эту задачу НЕ решает: он умеет ставить только `server-admin/`
артефакт. Для BotFather нужны ещё три вещи вне артефакта (ниже, §3).

Всё делается скриптами из репо, они идемпотентны и откатываются:
`server-admin/tools/package_botfather_extras.sh`,
`server-admin/tools/deploy_botfather_remote.sh`.

## 1. Почему прод расходится с `main`

| Файл на проде | md5 | Чем отличается от `main` |
|---|---|---|
| `/usr/local/bin/hg-ejabberd-admin-api.py` (2471) | `a096ba4b…` | + bridge (`/api/me/bridge/*`), + P0–P4 (api.py main = 2998 строк с bridge-оверлеем) |
| `/usr/local/bin/…` vs `/opt/haligali-server-admin/api.py` (2426) | `91393423…` | **на проде они уже разные**; systemd запускает `/usr/local/bin/...` |
| `hg_panel/bridge.py` | `714eb543…` | = ветка `design/p2-3-theme-presets`; в `main` его нет (PR #13 вернул) |
| `hg_panel/{botfather_api,submissions}.py` | — | в `main` есть, на проде НЕТ |
| `hg_panel/catalog.py` | `c8641994…` | старый (комментарии без пре-модерации) |
| `app.js` (1992) / `index.html` | `0a5e1148…` / `803b922a…` | без модерации/сводки/BotFather UI |
| `landing/miniapps/botfather_app/` | — | на проде есть (index.html + shot1..3.png) |
| `/opt/botfather/botfather.py` (1537) | `18d31cfe…` | без паритета `RESERVED` (#10) |
| `Caddyfile` | `2f9a243d…` | = `main` до PR #13: нет `@miniappapi` |

`main` после PR #13 (= `c35a0c9f`) содержит bridge-оверлей в `server-admin/api.py`
и `hg_panel/bridge.py`, а также маршрут `@miniappapi` в `server-admin/Caddyfile`
(`/api/v1/botfather*` и `/api/v1/miniapps*` → `172.17.0.1:8787`). Без него
`hydrachat.online` отдаёт на эти пути 404 из `file_server`, и mini app
(она ходит same-origin, `var API='/api/v1'`) не работает.

## 2. Что делает выкладка (5 шагов)

1. `server-admin/` артефакт (из `main`): `api.py` (с bridge), `hg_panel/*`
   (+`botfather_api.py`, `submissions.py`, обновлённый `catalog.py`, `bridge.py`),
   `app.js`, `index.html`, `Caddyfile`. `__pycache__` удаляется.
   `api.py` дублируется в `/usr/local/bin/hg-ejabberd-admin-api.py` (systemd).
   `Caddyfile` пишется **in-place** (truncate): он bind-mount в контейнер.
2. `landing/miniapps/botfather_app/{index.html,shot1..3.png}` + **аддитивный** merge
   прод-`landing/miniapps/catalog.json`: дописывается только запись `botfather_app`;
   существующие `weather_app, max_web, currency_app, xytor_vps, bridge` не трогаются
   (в репо `catalog.json` нет `max_web`/`bridge` → класть его целиком нельзя).
3. `/opt/botfather/botfather.py` ← версия из `server/botfather/botfather.py`
   (паритет `RESERVED`, PR #10). Файл `root:root 644`, владельца сохраняем.
4. `systemctl restart hg-server-admin-api` + `systemctl restart hg-botfather`,
   ожидание `http://172.17.0.1:8787/api/health` (до 30 с).
5. `docker exec hg-server-admin caddy validate ...` → `caddy reload` и сверка
   md5 `Caddyfile` внутри контейнера с новым (`/opt/haligali-server-admin/Caddyfile`
   монтируется в контейнер как `/etc/caddy/Caddyfile`; если контейнер видит
   старый inode — `docker restart hg-server-admin`).

`hg-botfather` перезапускается со старым `bots.json` (`/opt/botfather/bots.json`,
0600) — данные не трогаем. Рабочие данные API (`/var/lib/hg-server-admin/*.json`,
SQLite) не трогаем. `tickets.py`, `uploads/`, `landing/{docs,bots,apk,...}`
на проде остаются как есть.

Запись `botfather_app` в `catalog.json` + рестарт API → `hg_panel/catalog.py`
`_load_items_locked()` доливает новый item в `catalog_items.json` (editorial-поля
берутся из записи, статусы/таймстемпы существующих не меняются).

## 3. Подготовка (на машине, где есть репо и SSH-доступ к `msc`)

```sh
# 1) артефакт и extras из одной и той же ревизии main
git pull --ff-only origin main
./server-admin/tools/package_deploy.sh /tmp/opencode/server-admin-deploy.tgz
./server-admin/tools/package_botfather_extras.sh /tmp/opencode/botfather-extras.tgz

# 2) залить на прод (как делает workflow, но руками)
scp /tmp/opencode/server-admin-deploy.tgz /tmp/opencode/botfather-extras.tgz msc:/tmp/
scp server-admin/tools/deploy_botfather_remote.sh msc:/tmp/deploy_botfather_remote.sh
```

## 4. Предпросмотр (DRY-RUN — по умолчанию, ничего не меняет)

```sh
ssh msc 'DRY_RUN=1 bash /tmp/deploy_botfather_remote.sh \
  /tmp/server-admin-deploy.tgz /tmp/botfather-extras.tgz'
```

Печатает md5 текущих файлов прода, проверки (`py_compile`, запись `botfather`
ссылается на существующие скриншоты), план и будущий список `apps`.
Dry-run сам по себе — уже проверка: он упадёт, если на проде нет `bridge.py`
или `/usr/local/bin/...api.py` без `/api/me/bridge` (защита от «сломать мост»).

## 5. Выкладка

```sh
ssh msc 'DRY_RUN=0 bash /tmp/deploy_botfather_remote.sh \
  /tmp/server-admin-deploy.tgz /tmp/botfather-extras.tgz'
```

Положительный исход — в конце `[bf-deploy] ГОТОВО` и smoke-строка:
`botfather/bots=400 miniapps/mine=400 catalog=200 page=200 health=200 panel_botfather=400`
(400 `bad_user` — норма: без initData/Basic роуты обязаны отклонять запрос, а не отдавать 404/500).
Скрипт сам делает побайтовую сверку артефакта на диске, проверяет `cmp api.py
/usr/local/bin/...`, active-статусы юнитов и md5 Caddyfile в контейнере.

## 6. Откат

Бэкап создаётся ДО изменений: `/root/hg-bf-backup-<ts>/server-admin/`
(копия `/opt/haligali-server-admin/` без `landing/apk` и `landing/updates`),
`api-bin.py` и `botfather.py`. Хранятся 2 последних бэкапа (`hg-bf-backup-*`).

```sh
# вручную
ssh msc 'ROLLBACK_DIR=/root/hg-bf-backup-<ts> bash /tmp/deploy_botfather_remote.sh'
```

При `DRY_RUN=0` откат срабатывает и автоматически (trap на любой ошибке после
бэкапа): возвращает файлы, `api.py` в `/usr/local/bin`, `botfather.py`,
перезапускает сервисы, делает `caddy reload`. Откат удаляет
`landing/miniapps/botfather_app/` (после установки она есть, в старом бэкапе — нет;
rsync с бэкапом её бы не удалил) и проверяет health.

## 7. Ручной smoke после выкладки

```sh
curl -sk -o /dev/null -w '%{http_code}\n' https://hydrachat.online/api/v1/botfather/bots
# 400 bad_user (до выкладки было 404)
curl -sk -o /dev/null -w '%{http_code}\n' https://hydrachat.online/api/v1/miniapps/mine
# 400 bad_user
curl -sk -o /dev/null -w '%{http_code}\n' https://hydrachat.online/miniapps/botfather_app/index.html
# 200
curl -sk https://hydrachat.online/miniapps/catalog.json | python3 -c \
  'import json,sys; print([a["id"] for a in json.load(sys.stdin)["apps"]])'
# weather_app, max_web, currency_app, xytor_vps, bridge, botfather_app
curl -sk https://hydrachat.online/api/v1/catalog | python3 -c \
  'import json,sys; d=json.load(sys.stdin); print([a.get("id") for a in d.get("items", d.get("data", []))][:20])'
# бот должен появиться в списке
curl -sk https://panel.hydrachat.online/api/health
ssh msc 'systemctl is-active hg-server-admin-api hg-botfather; sudo -n docker logs --tail 30 hg-server-admin 2>&1 | tail -10'
```

UI: `https://panel.hydrachat.online/` → пункт «Модерация» (бейдж, вкладки
Очередь/Элементы/Апелляции/Журнал/Метрики), на дашборде блок «Модерация · сводка».
Mini app — из APK (открывает `https://hydrachat.online/miniapps/botfather_app/index.html`,
подпись initData приходит из `POST /api/v1/miniapps/initdata` — требует,
чтобы `MINIAPP_SECRET` на проде совпадал с тем, что подписывает/проверяет
`hg_panel/botfather_api.py`; на проде он задан в `/etc/hg-server-admin/panel.env`).

## 7.1. Фото и управление из панели BotFather

Новая панель (вкладки «Мои боты» / «Мои мини-приложения») работает через
owner-scoped эндпоинты `GET/POST /api/v1/botfather/miniapps`,
`POST /api/v1/botfather/bots/<name>/photo`,
`POST /api/v1/botfather/miniapps/<id>/(update|privacy|photo)` и
`GET /api/v1/botfather/{bots/<name>|miniapps/<id>}/photo`.
Публичное фото мини-приложения отдаётся только для `status=published` и
`public != false`: `GET /api/public/miniapps/<id>/photo`.

Файлы фото хранятся в `BOT_AVATARS_DIR` (по умолчанию `/opt/botfather/avatars`)
и `MINIAPP_PHOTOS_DIR` (по умолчанию `/opt/botfather/miniapp_photos`, создаётся
API при первой загрузке, процесс работает от root). Если эти переменные заданы
в конфигурации panel, каталог должен быть доступен на запись пользователю API;
при смене пути старые фото нужно перенести вручную.

## 8. Что НЕ входит

- Переезд на Postgres/транзакции и разбор монолита `api.py` (отдельные долги,
  см. `docs/botfather-publish-moderation-plan.md` § «Технические долги»).
- `deploy-server-admin.yml` (workflow) не меняется; после настройки секретов
  `HG_DEPLOY_*` он будет выкладывать `server-admin/` артефакт, но landing и
  `/opt/botfather` всё равно останутся ручными шагами (их нет в артефакте).
- Прод-`/opt/botfather/bots.json` и прочие данные не трогаются.
