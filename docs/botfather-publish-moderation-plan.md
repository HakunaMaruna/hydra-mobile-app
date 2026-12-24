# BotFather mini app + публикация приложений пользователями + модерация (план реализации)

> Подготовлено по протоколу boss+workers: разведка W1–W4 → cross-review R1–R4.
> Ветка: `feat/botfather-publish-moderation` (worktree `/tmp/opencode/hydra-botfather`).
> Источники фактов: `.opencode/team/reports/W1.md` … `W4.md`, `.opencode/team/reviews/R1.md` … `R4.md`.
> Статус: **план** (реализация — по фазам ниже). Прод при исследовании НЕ менялся.

---

## 0. Резюме (TL;DR) и допущения

**Задача.** Сделать в Hydra mini app **BotFather** (как в Telegram): кнопка запуска внутри приложения, где пользователь создаёт/управляет **ботами** и **mini app**; добавить **пользовательскую публикацию** приложений в каталог и **модерацию**, встроенную в существующую панель управления.

**Вывод по вопросу «как сейчас публикуются приложения».** Системы пользовательской публикации и модерации **нет**. Приложение попадает в каталог только вручную: правкой файла `landing/miniapps/catalog.json` на сервере + дублированием в `MiniAppCatalog.fallback()` в APK. Публичный API каталога (`/api/v1/catalog`) умеет только **читать** и делать пользовательские реакции (install / rating / comments / report) — эндпоинтов создания/публикации нет. У ботов есть только тумблер приватности `/public on|off` в BotFather — без ревью.

**Куда встраивать модерацию.** И W2 (серверная разведка), и W4 (исследование ejabberd) независимо пришли к одному: **внешняя панель + существующий admin-API**, а НЕ плагин внутрь `ejabberd_web_admin`. Всё публичное (`hydrachat.online`, `panel.hydrachat.online`) уже раздаётся Caddy в Docker → один Python-сервис `hg-server-admin-api` (`172.17.0.1:8787`; источник `server-admin/api.py` + `server-admin/hg_panel/*`), который одновременно и API каталога, и backend панели `panel.hydrachat.online`. Там уже есть роли, CSRF, аудит и страница «Жалобы». Добавляем туда страницу «Каталог / Публикации» — ejabberd и Caddy не трогаем.

**Допущения (приняты, т.к. уточняющих вопросов не задаём):**
1. «Встроить модерацию в панель управления ejabberd» трактуем как **страницу в текущей панели `panel.hydrachat.online`** (она и есть панель управления ejabberd в этом проекте), вариант D/A из W2/W4.
2. Идентичность пользователя в API — XMPP-аккаунт (HTTP Basic с логином/паролем XMPP, как уже сделано в `CatalogApi.kt`). Поле `owner` = XMPP JID.
3. MVP без платежей, без передачи владения ботом, без мультиязычия (поля закладываем на будущее).
4. Storage остаётся файловым (JSON + `threading.Lock`), как весь текущий каталог; переход на Postgres — отдельная задача (не в этом плане).
5. BotFather mini app — **веб-приложение** (как остальные mini apps: HTML/JS + `window.Hydra`), а не нативный экран; кнопка запуска ведёт в него.

---

## 1. Как сейчас устроено (факты)

### 1.1. Серверная архитектура (W2, read-only)
- Reverse proxy: **Caddy 2 в Docker** (`hg-server-admin`), конфиг `/opt/haligali-server-admin/Caddyfile`. nginx нет.
- Backend: **один Python stdlib `http.server`** — `/usr/local/bin/hg-ejabberd-admin-api.py` (systemd `hg-server-admin-api`), слушает `172.17.0.1:8787`; ядро в пакете `server-admin/hg_panel/*`.
- Каталог — **JSON-файлы, не БД**: публичный снапшот `/opt/haligali-server-admin/landing/miniapps/catalog.json` (то, что отдаётся по `/miniapps/catalog.json`) + runtime-стор `/var/lib/hg-server-admin/catalog_items.json` (в нём уже есть поля `owner` и `status`, у 3 элементов — `status="published"`).
- Роуты каталога: `@catalogapi path /api/v1/catalog /api/v1/catalog/*` → `8787` (только на `hydrachat.online`); на `panel.hydrachat.online` весь `/api/*` идёт в `8787` общим блоком.
- ejabberd **26.9.0** в Docker (`haligali-ejabberd`): включены web-admin `:5280/admin` и REST `mod_http_api` `:5280/api`; доступен `ejabberdctl`, есть `mod_admin_extra`. ACL admin = `admin@localhost`. Конфиг смонтирован read-only.

### 1.2. Что видит пользователь (W1)
- `BotsActivity` — лента каталога (боты + mini apps): `GET /api/me/bots`, `GET /api/v1/catalog`, статический `miniapps/catalog.json` + хардкод `MiniAppCatalog.fallback()`. BotFather уже закреплён в ленте.
- Клиентский HTTP-клиент `miniapp/CatalogApi.kt` — только чтение/реакции: `GET /api/v1/catalog`, `/catalog/{id}`, `/{id}/comments`, `POST/DELETE .../install`, `POST .../rating`, `.../comments`, `.../report`. **Нет** создания/публикации.
- `BotProfileActivity` — управление **своим** ботом (шлёт команды в BotFather): `/token`, `/public <name> on|off`, `/setname`, `/setdescription`, `/setabouttext`, `/setcommands`, `/settags`, `/setphoto`, `/transfer`, `/revoke`.
- `MyMiniAppsActivity` — установленные приложения (`?installed=true`); управления публикацией нет.
- `CatalogDetailActivity` — install/run/rating/report; поле `status` парсится (`CatalogApi.kt:115`, дефолт `published`), но **нигде не отображается**; `can_install` тоже не используется.

### 1.3. BotFather сегодня (W3)
- Серверный XMPP-бот `botfather@localhost` (`server/botfather/botfather.py`, ~1537 строк). Команды: `/newbot` (`:952`), `/mybots` (`:1019`), `/show` (`:1040`), `/public` (`:1056`), `/settags` (`:1074`), `/transfer` (`:1097`), `/token` (`:1137`), `/setname|/setdescription|/setabouttext|/setcommands|/setphoto` (`:772-784`), `/revoke` (`:878`); алиасы `/newtoken→/token`, `/deletebot→/revoke` (`:108`). **`/newapp` не реализован.**
- В клиенте **нет** UI создания бота — только ввод команды в чате (клиент лишь пересылает текст: `BotManager.sendBotFatherCommand`).
- Токен выдаётся только в защищённом ECDH-чате (`HGKEY1:`/`HGENC1:`).

### 1.4. Модерация сегодня (W2/W3)
- Есть только **жалобы**: серверные (`catalog.py:645`, статусы `open`; автоскрытие при `open_count >= REPORT_HIDE_THRESHOLD=3` → `status="moderation"`, `catalog.py:663-664`) и панельные (`hg_panel/reports.py`, `new/resolved/dismissed`). В панели есть страница «Жалобы».
- Read-only эндпоинт `GET /api/v1/catalog/admin/reports` (`api.py:1091`) — **не подключён** к UI (`grep catalog server-admin/app.js` → 0).
- **Нет** статусов `draft/pending/rejected/approved`, нет очереди заявок, нет роли ревьюера, нет UI модерации элементов каталога.

### 1.5. Сводка «есть / нет»

| Возможность | Сейчас | Где |
|---|---|---|
| Создание бота (через BotFather-чат) | ✅ | `botfather.py:952` |
| Кнопка/UI «Создать бота» в клиенте | ❌ | — |
| Публикация mini app пользователем | ❌ | только ручной JSON |
| Статусы каталога `published/moderation` | ✅ | `catalog.py:142,313,664` |
| Статусы `draft/pending/rejected/approved` | ❌ | — |
| Роль ревьюера/куратора каталога | ❌ | — |
| Роли панели `viewer/operator/admin` | ✅ | `hg_panel/auth.py` |
| Админ-UI модерации элементов каталога | ❌ | — |
| Жалобы + автоскрытие | ✅ (частично) | `catalog.py`, `reports.py` |
| mini app BotFather (как у Telegram) | ❌ | — |

---

## 2. Эталон Telegram (W4) — что переносим

- BotFather — единая точка жизненного цикла бота: `/newbot` (имя + username → токен), `/mybots` (интерактивное меню), `/setname`/`/setdescription` (≤512)/`/setabouttext` (≤120)/`/setuserpic`/`/setcommands`, `/token` (перевыпуск), `/deletebot`. Есть и нативный mini app (`t.me/botfather?startapp`).
- Публикация mini app = привязать **Main Mini App**: HTTPS-URL + метаданные (title, short name/slug, описание, иконка/превью) → кнопка **Launch app** на профиле, ссылка `t.me/<bot>/<app>`.
- Статусы у Telegram **неявные**; явная модель `draft → pending → published/rejected` (+ `featured`) — **наш вклад** (у нас по требованию есть модерация).
- Метаданные-эталон: название, slug, описание (≤512), short description (≤120), иконка, скриншоты/превью, категория, HTTPS-URL.
- ejabberd без форка расширяется: (A) `ejabberdctl`/`mod_http_api`, (B) плагин `ejabberd_web_admin` (hooks `webadmin_menu_*`/`webadmin_page_*`), (C) свои `request_handlers`, (D) внешняя админка + REST/OAuth2. **Рекомендация — D** (совпадает с нашей архитектурой).

**Переносим 1:1:** единая точка создания/управления ботами, публикация через HTTPS-URL + метаданные, прямые ссылки запуска, каталог/категории/featured/рейтинг/жалобы, владение (`owner` = JID), явные статусы (наш вклад).
**Упрощаем:** витрина (featured вручную админом), платежи — вырезаем, одна локаль, BotFather как web-UI.
**Иначе:** модерация обязательна (в отличие от Telegram), глобального поиска нет, передача владения — не в MVP.

---

## 3. Целевая архитектура

```
                    ┌──────────────────────── Caddy (hydrachat.online / panel.hydrachat.online)
                    │
  [Клиент Hydra]    │   /miniapps/botfather/*  → статика mini app BotFather (HTML/JS)
   │  window.Hydra  │   /miniapps/catalog.json → публичный снапшот каталога
   │  (JS-мост)     │   /api/v1/*  , /api/me/* , /api/*  → 172.17.0.1:8787
   │                │
   ▼                ▼
 ┌──────────────────────────────────────────────┐
 │  hg-server-admin-api  (Python http.server)     │   ← единый backend
 │  server-admin/api.py + server-admin/hg_panel/* │
 │  ├── catalog.py         (каталог, реакции)     │
 │  ├── NEW: submissions.py (заявки, статусы)     │
 │  ├── NEW: miniapps_admin.py (approve/reject)   │
 │  └── auth/роли/CSRF/audit (уже есть)           │
 └───────────────┬───────────────────────────────┘
                 │  JSON-файлы (/var/lib/hg-server-admin/*)
                 │  при необходимости — мост к ejabberd через mod_http_api/ejabberdctl
                 ▼
        ┌─────────────────┐        ┌────────────────────────────┐
        │  ejabberd 26.9  │        │  BotFather (XMPP-бот)        │
        │  Docker         │        │  server/botfather/botfather.py│
        └─────────────────┘        └────────────────────────────┘
                 ▲
                 │  XMPP (botfather@localhost)
        [Клиент: чат-команды /newbot и т.п.]
```

**Принципы:**
1. Ничего в ejabberd/Caddy не трогаем: вся модерация — новые роуты в существующем admin-API (`/api/*` уже проксируется в 8787) + новая страница в SPA панели.
2. Mini app BotFather — обычное веб-приложение каталога (как `weather_app`), т.е. кладётся в `landing/miniapps/botfather/` и регистрируется в `catalog.json`. Оно общается с теми же `/api/v1/*` и с BotFather-XMPP-методами через новый API.
3. Единый источник правды для заявок — новый файл-стор (`catalog_submissions.json`), чтобы не ломать существующий `catalog_items.json`.
4. Публичный каталог по-прежнему отдаёт только `status="published"` (клиент fail-closed уже фильтрует).

---

## 4. Модель данных

### 4.1. `catalog_item` (расширяем существующие поля)
| Поле | Тип | Статус | Описание |
|---|---|---|---|
| id | string slug | есть | Уникальный id. |
| type | bot \| miniapp | есть | Тип. |
| title/subtitle/description/icon/photo/url | string | есть | Метаданные. |
| owner | string (JID) | есть | Владелец. |
| status | enum | **расширяем** | Новый набор: `draft → pending → published \| rejected` (+ `moderation` = автоскрытие, `hidden` = снято админом). |
| category/tags | | есть | Категория/теги. |
| is_featured / is_recommended | bool | есть | Ставит только админ. |
| created_at / updated_at | ts | есть | Даты. |
| **reviewer** | string (JID) | новое | Кто рассмотрел. |
| **review_note** | string | новое | Причина отклонения/комментарий. |
| **submitted_at / reviewed_at** | ts | новое | Тайминги ревью. |
| **short_name** | string | новое | Slug для ссылки `hydra://app/<id>` (аналог `t.me/<bot>/<app>`). |

### 4.2. `catalog_submission` (заявка на публикацию)
Отдельная сущность (файл `catalog_submissions.json`), чтобы история ревью и «черновики» не мешались с опубликованным каталогом:
| Поле | Тип | Описание |
|---|---|---|
| id | string | PK заявки. |
| item_id | string | Связанный `catalog_item` (создаётся со `status=draft`). |
| owner | string (JID) | Автор (из HTTP Basic). |
| payload | object | Снимок метаданных на момент подачи (title/description/url/icon/screenshots/category/tags). |
| status | enum | `draft / pending / approved / rejected / withdrawn`. |
| created_at / submitted_at / decided_at | ts | Тайминги. |
| reviewer / review_note | string | Ревью. |
| revision | int | Номер попытки (после reject можно подать заново). |

**Жизненный цикл:** `draft` (черновик владельца) → `pending` (отправлено на модерацию) → `approved` (item становится `published`) | `rejected` (item остаётся `draft`/скрыт, есть `review_note`, можно исправить и переподать) → при жалобах `published → moderation` (авто) → админ может `hidden`/`published`.

### 4.3. Роли и права
- Используем существующие роли панели `viewer / operator / admin` (`hg_panel/auth.py`). Модерация каталога — минимум `operator`, удаление/featured — `admin`.
- Владелец приложения — обычный XMPP-пользователь (не роль панели): может подавать/править/снимать **свои** заявки (проверка `owner == JID`).
- Введём псевдо-право `catalog:moderate` (маппинг на роль), чтобы в будущем вынести отдельного «куратора».

### 4.4. Журнал модерации
`moderation_log.json` (append-only): `{ts, actor, action, item_id, submission_id, note}`. Действия: `submit/approve/reject/hide/unhide/feature/report_hide`. Нужен для аудита и апелляций. В панели — вкладка «История» внутри страницы каталога.

---

## 5. Спецификация API

### 5.1. Существующие (не ломаем)
| Метод + путь | Назначение |
|---|---|
| `GET /api/v1/catalog` | Публичная лента (только `published`). |
| `GET /api/v1/catalog/{id}(/comments)` | Деталка + отзывы. |
| `POST/DELETE /api/v1/catalog/{id}/install` | Установка/удаление. |
| `POST /api/v1/catalog/{id}/rating` | Оценка. |
| `POST /api/v1/catalog/{id}/comments` | Отзыв. |
| `POST /api/v1/catalog/{id}/report` | Жалоба. |
| `GET /api/v1/catalog/admin/reports` | Жалобы для админки (read-only). |
| `GET /api/me/bots`, `GET /api/me/bots/favorites` | Боты пользователя. |

### 5.2. Новые — публикация (для владельца, Basic-auth XMPP)
| Метод + путь | Тело/параметры | Действие |
|---|---|---|
| `GET /api/v1/miniapps/mine` | — | Мои элементы и их заявки со статусами. |
| `POST /api/v1/miniapps` | `{id,title,subtitle,description,url,icon,photo,screenshots[],category,tags[],short_name}` | Создать черновик (`status=draft`, `owner=JID`). |
| `PUT /api/v1/miniapps/{id}` | те же поля | Обновить свой черновик/заявку (только owner). |
| `POST /api/v1/miniapps/{id}/submit` | `{}` | Отправить на модерацию: `draft → pending`. |
| `POST /api/v1/miniapps/{id}/withdraw` | `{}` | Отозвать заявку (`pending → draft`). |
| `DELETE /api/v1/miniapps/{id}` | — | Удалить свой непубликованный элемент. |
| `GET /api/v1/miniapps/{id}/status` | — | Текущий статус + `review_note` (для экрана «Мои публикации»). |

**Валидация (сервер, обяз.):** `url` — только `https://`; `title` 1..64; `description` ≤512; `short_name` `^[a-z0-9_]{3,32}$` и уникален; `screenshots` ≤6, только https; `id` уникален и не занят чужим. Ошибки — `400` c JSON `{error, field}`.

### 5.3. Новые — модерация (панель, роль operator/admin, CSRF+сессия)
| Метод + путь | Тело | Действие |
|---|---|---|
| `GET /api/v1/catalog/admin/queue` | `?status=pending&limit&offset` | Очередь заявок (+ фильтры `type`, `category`, `q`). |
| `GET /api/v1/catalog/admin/queue/{submissionId}` | — | Карточка заявки + дифф с текущим item. |
| `POST /api/v1/catalog/admin/queue/{submissionId}/approve` | `{note?}` | `pending → approved`; item → `published`. |
| `POST /api/v1/catalog/admin/queue/{submissionId}/reject` | `{note}` | `pending → rejected`; item остаётся непубличным. |
| `POST /api/v1/catalog/admin/items/{id}/status` | `{status: published\|hidden, note?}` | Снять/вернуть элемент (в т.ч. вернуть из `moderation`). |
| `POST /api/v1/catalog/admin/items/{id}/feature` | `{featured:\|recommended: bool}` | Выставить витрину. |
| `GET /api/v1/catalog/admin/items` | `?status&type&q` | Все элементы (включая скрытые) для панели. |
| `GET /api/v1/catalog/admin/log` | `?limit&offset` | Журнал модерации. |

**Ответы** — единый конверт `{ok: true, item|submission|items}` либо `{error, code}`. Все операции модерации пишут в `moderation_log.json` и в аудит-БД панели.

### 5.4. Bot-операции mini app BotFather (прокси к XMPP-боту)
Mini app не может напрямую говорить по XMPP, поэтому admin-API даёт тонкие обёртки к `botfather.py` (тот же `owner` = JID из Basic):
| Метод + путь | Тело | Действие |
|---|---|---|
| `POST /api/v1/botfather/bots` | `{username, name}` | Создать бота (аналог `/newbot`); вернуть токен один раз. |
| `GET /api/v1/botfather/bots` | — | Список моих ботов (токены маскированы). |
| `PATCH /api/v1/botfather/bots/{name}` | `{name?,description?,about?,commands?,tags?,photo?}` | Аналог `/set*`. |
| `POST /api/v1/botfather/bots/{name}/token` | `{}` | Перевыпуск токена (аналог `/token`). |
| `POST /api/v1/botfather/bots/{name}/public` | `{public: bool}` | Аналог `/public on|off`. |
| `DELETE /api/v1/botfather/bots/{name}` | — | Аналог `/revoke`. |
| `POST /api/v1/botfather/apps` | `{bot, title, short_name, url, description, icon}` | Аналог `/newapp` — создаёт заявку на публикацию mini app. |

> Реализация обёрток: либо вызывать модуль `botfather.py` напрямую (если admin-API и BotFather в одном процессе/хосте), либо класть задачу в очередь и обрабатывать внутри XMPP-бота. Рекомендация: **прямой вызов функций** `botfather`-логики, вынесенной в импортируемый модуль (рефактор `botfather.py`: бизнес-логика отдельно от XMPP-транспорта). Это убирает зависимость от открытого ECDH-чата в клиенте.

---

## 6. BotFather mini app: кнопка запуска и UI/UX

### 6.1. Кнопка запуска (то, что просил пользователь)
- **Клиент.** В `BotsActivity` BotFather уже первым во «УСТАНОВЛЕННЫЕ»/«Системные» (`fallbackBots()`). Добавляем:
  1. Спец-карточку **«BotFather — создать бота/приложение»** в шапке раздела «Боты и приложения» (отдельный `item_bot_catalog` с кнопкой «Открыть BotFather»).
  2. Пункт меню `⋮` в `BotsActivity`: **«Создать бота»** и **«Опубликовать приложение»** → открывают BotFather mini app.
  3. В `MyMiniAppsActivity` — пункт **«Мои публикации»** (список своих mini app со статусами) и кнопка **«Опубликовать новое»**.
- **Механика запуска.** Открытие mini app идёт обычным путём: `MiniAppRegistry.open("botfather")` → `MiniAppHost.show` → `WebMiniApp` (WebView). BotFather mini app регистрируется в каталоге как `type:"web"`, `url: https://hydrachat.online/miniapps/botfather/index.html`.
- **Fallback-канал.** Кнопка «Создать бота» дополнительно предлагает «написать @botfather» (открыть чат), если mini app недоступен офлайн.

### 6.2. Экраны BotFather mini app (web UI)
Одностраничное приложение (как остальные mini apps) с 4 вкладками:

1. **Мои боты**
   - список ботов (имя, @username, статус public/private, кнопки «Токен», «Опубликовать», «Удалить»);
   - «Создать бота» → форма: отображаемое имя + username (`_bot`-суффикс, валидация как в `Usernames.BOT_RE`) → показывает токен **один раз** с предупреждением «скопируйте и не показывайте»;
   - редактирование: название, описание (≤512), «о себе» (≤120), команды, теги, фото.
2. **Мои приложения**
   - список mini apps с **бейджем статуса** (`Черновик / На проверке / Опубликовано / Отклонено`);
   - «Создать приложение» → форма: выбор бота-владельца, title, short_name (slug), HTTPS-URL, описание, категория, теги, иконка, до 6 скриншотов;
   - кнопки «Отправить на проверку», «Отозвать», «Редактировать»; при `rejected` видно `review_note`.
3. **Каталог** — то, что сейчас в `BotsActivity` (превью публичного каталога).
4. **Помощь** — справка по командам и правилам публикации.

**Мост `window.Hydra`:** `getUserId()`, тема (`themeParams`), `openLink`, `haptic*`, `mainButton*`, `cloudStorage*`. Идентичность для API — через `initData()`; **важно:** сейчас `initData` в клиенте НЕ подписывается (`WebMiniApp` `initData()` без HMAC) — для сценариев публикации это риск (см. §8), фиксим подпись.

### 6.3. Связь с существующим BotFather
- Все операции «Мои боты» mini app транслируются в новый API `POST /api/v1/botfather/*`, который вызывает бизнес-логику `botfather.py` (без ECDH-чата). XMPP-канал и команды **остаются** — mini app просто более удобный фронт, поведение и данные общие (`/opt/botfather/bots.json`).
- «БОТ/APP»-ярлыки в каталоге уже реализованы (прошлая работа) — mini app их использует как есть.

---

## 7. Модерация в панели управления (встраивание)

**Решение: Вариант D (W4) = Вариант A (W2).** Все реализации — в существующем admin-API и SPA панели; ejabberd/Caddy не трогаем.

**Новая страница панели** `data-page="catalog"` (в `server-admin/index.html` + `app.js`), разделы:
1. **Очередь публикаций** — таблица `pending`-заявок (тип, название, владелец, дата, кнопка «Открыть»). Внутри карточки — метаданные, превью, дифф с предыдущей версией, кнопки **Принять / Отклонить (обязательный комментарий)**, ссылка на живой URL.
2. **Элементы каталога** — все элементы (включая `moderation`/`hidden`), фильтры по `status/type/category`, действия «Опубликовать/Скрыть», «Featured», «Recommended».
3. **Жалобы** — уже существующая страница `reports` **+** подключить `GET /api/v1/catalog/admin/reports` (сейчас не подключён).
4. **История** — `moderation_log.json` с фильтрами (кто/что/когда).

**Права:** `viewer` — только просмотр; `operator` — approve/reject/hide; `admin` — + `featured`/удаление/смена статусов. Использует существующую сессию/CSRF/аудит панели (`hg_panel/auth.py`).

**Альтернативы (обоснованно отклонены):**
- **B (плагин `ejabberd_web_admin`)** — единый вход, но: правка боевого read-only `ejabberd.yml`, сборка/монтирование `.beam` строго под 26.9, данные каталога вне ejabberd → мост, архаичный UI. Дорого/хрупко.
- **C (свой сервис + `/admin`)** — дублирует панель/сессии/логины, лишний сервис.

---

## 8. Безопасность, секреты, анти-абуз

- **Идентичность.** Все пользовательские вызовы — HTTP Basic (XMPP-логин/пароль), как уже в `CatalogApi`. `owner` берётся **только** из auth-контекста, не из тела.
- **Подпись `initData`.** Починить HMAC-подпись `initData()` в клиенте (`WebMiniApp`) — сейчас не подписана; для операций публикации/владельческих проверок это обязательный шаг. Сервер проверяет подпись перед создающими операциями.
- **Валидация URL.** Только `https://`, без приватных хостов (SSRF-фильтр), с ограничением размера ответа.
- **Токены ботов.** Выдаются один раз, маскируются в списках; никогда не логируются (уже учтено: `log_skip @bot` в Caddy). Хранить только хэш для Bot API (как сейчас — SHA-256 digest).
- **Анти-абуз.** Rate-limit на создание ботов (`/newbot`: ≤3/сутки, ≤5 всего — уже в BotFather), на `submit` (например ≤5/сутки), на жалобы. Капча — переиспользовать `/api/auth/captcha`.
- **Анти-накрутка.** Рейтинг — Bayesian (prior 3.5, weight 10, как сейчас); один голос на пользователя.
- **Идемпотентность/гонки.** Файловый стор под `threading.Lock` + atomic write (`tmp` → `os.replace`), как в `catalog.py`.
- **Аудит.** Все модерационные действия — в `moderation_log.json` и в аудит-БД панели; неизменяемость (append-only).
- **Права/секреты.** Роли и `reviewer` не должны утекать в публичный API; `GET /api/public/*` не расширять.

---

## 9. Пошаговый план по фазам

### P0 — Фундамент: данные и статусы (сервер)
- P0.1 Расширить модель `catalog_item`: `reviewer, review_note, submitted_at, reviewed_at, short_name`; ввести полный enum статусов (`catalog.py`).
- P0.2 Добавить стор заявок `catalog_submissions.json` + `moderation_log.json` (atomic write, `threading.Lock`).
- P0.3 Реализовать функции: `create_submission`, `submit`, `withdraw`, `approve`, `reject`, `set_item_status`, `feature` (в новом `hg_panel/submissions.py`).
- **Приёмка:** unit-тесты (`server-admin/tools/test_submissions.py`) на переходы статусов и права владельца; публичный каталог по-прежнему отдаёт только `published`; существующие тесты `test_catalog.py` зелёные.

### P1 — API публикации (сервер)
- P1.1 Роуты владельца: `GET /api/v1/miniapps/mine`, `POST/PUT/DELETE /api/v1/miniapps[/{id}]`, `POST .../submit|withdraw`, `GET .../status`.
- P1.2 Валидация полей (HTTPS, лимиты, slug, уникальность), ошибки `{error, field}`.
- P1.3 Basic-auth → `owner` из контекста; проверка владения при update/delete.
- **Приёмка:** интеграционные тесты (создать → submit → статус pending → withdraw); посторонний не может править чужой элемент; лимиты/rate-limit работают.

### P2 — Модерация в панели (сервер + SPA)
- P2.1 Роуты модерации: `admin/queue`, `admin/queue/{id}/{approve|reject}`, `admin/items`, `admin/items/{id}/status|feature`, `admin/log`; подключить существующий `admin/reports`.
- P2.2 Страница `data-page="catalog"` в SPA: очередь, элементы, жалобы, история; права viewer/operator/admin; CSRF.
- P2.3 Аудит: писать `moderation_log.json` + аудит-БД панели.
- **Приёмка:** e2e через UI панели (approve → элемент появился в публичном каталоге; reject с причиной; hide/unhide; featured); проверка прав для роли `viewer`.

### P3 — BotFather mini app (клиент + web + мост к XMPP-боту)
- P3.1 Рефактор `botfather.py`: вынести бизнес-логику из XMPP-транспорта в импортируемые функции.
- P3.2 Роуты `POST/GET/PATCH /api/v1/botfather/*` (обёртки), включая `POST /api/v1/botfather/apps` (аналог `/newapp`).
- P3.3 Веб-приложение `landing/miniapps/botfather/` (4 вкладки, см. §6.2) + регистрация в `catalog.json` и `MiniAppCatalog.fallback()`.
- P3.4 Клиент: спец-карточка/кнопка «Открыть BotFather», пункты меню `BotsActivity`, экран «Мои публикации» в `MyMiniAppsActivity`, бейджи статуса.
- P3.5 Клиент: подпись `initData()` (HMAC) и передача в API.
- **Приёмка:** на эмуляторе (`hydra-light-1`, APK только из GitHub Actions): кнопка открывает mini app; создание бота показывает токен один раз; создание приложения уходит в `pending`; бейдж статуса виден в «Мои публикации».

### P4 — Полировка и наблюдаемость (опционально)
- P4.1 Уведомления автору о решении модерации (через BotFather-сообщение).
- P4.2 Метрики: число заявок, средн. время ревью, отказы; страница в дашборде панели.
- P4.3 Апелляции (автор может оспорить `rejected`/`hidden`).

**Зависимости:** P1 ← P0; P2 ← P0 (частично независима от P1); P3 ← P1. Параллельно можно вести: {P0→P1} и {P2 на существующих данных} и {веб-UI BotFather}.

---

## 10. Тестирование и приёмка

- **Сервер (Python, `unittest`):** новые `test_submissions.py`, `test_moderation_api.py`; расширить `test_catalog.py`. Запуск: `python3 -m unittest discover server-admin/tools`.
- **Клиент (JVM):** расширить `CatalogApiTest`, `MiniAppCatalogTest`, `BotsCatalogMappingTest`; новый тест парсинга статуса/бейджей.
- **Проверка правил проекта:** `python3 scripts/check_ignored_throwables.py` (731/731), XML-валидация ресурсов, `./gradlew :app:compileHydraBetaDebugKotlin` (только компиляция; APK — НЕ локально).
- **Сборка APK:** только GitHub Actions (workflow), артефакт → установка на эмулятор `hydra-light-1`.
- **E2E на эмуляторе:** сценарий «создать бота → создать мини-приложение → отправить на проверку → (в панели) принять → увидеть в каталоге клиента».
- **Регресс:** публичный каталог не должен показывать `draft/pending/rejected`; существующие install/rating/report не сломаны.

---

## 11. Риски, допущения, открытые вопросы

**Риски:**
1. **Единая точка отказа:** каталог + публичный API + вся панель живут в одном процессе `hg-server-admin-api.py` (147 KB монолит). Рост логики → выделить `hg_panel/`-модули, следить за тестами.
2. **Файловое хранилище без транзакций:** возможны гонки; обязательны блокировки + atomic write; при росте — миграция на Postgres (`ejabberd-postgres` уже есть).
3. **Два параллельных каталога** (`hg_panel/miniapps.py` и `hg_panel/catalog.py`) — риск расхождения; в плане модерации опираемся на `catalog.py`, старые mini app-эндпоинты — унифицировать отдельной задачей.
4. **Неподписанный `initData`** — риск подделки владельца; исправляем в P3.5 до включения создающих операций.
5. **Правки боевого admin-API** — митигация: изменения только в git-источнике + деплой копии, сначала тесты, потом релиз; бэкап файлов состояния.
6. **Рассинхрон клиента и `catalog.json`:** `MiniAppCatalog.fallback()` дублирует сервер — после появления публикаций источником правды должен стать API, fallback — только офлайн-кеш (стратегия: API-first).

**Открытые вопросы (решены в итерации 1 — см. §13):**
- ~~Отдельный «куратор каталога»?~~ → решено: хватает `operator`/`admin`.
- ~~Способ доставки токена бота?~~ → решено: показ один раз + `/token`.
- ~~Модерация отзывов/комментариев?~~ → решено: пре-модерация в том же пайплайне.
- ~~Апелляции в MVP?~~ → решено: да, в MVP.
- ~~Источник правды каталога?~~ → решено: API-first, `fallback()` = офлайн-кеш.

---

## 12. Итоги cross-review (R1–R4)

| Ревью | Объект | Вердикт | Ключевое |
|---|---|---|---|
| R1 | W2 (сервер) | **OK** | Пути/стек/catalog.py и авто-скрытие подтверждены по git-копии; прод не менялся. |
| R2 | W3 (repo) | **OK** | `file:line` статусов и отсутствие `/newapp` подтверждены; выявлен риск «двух каталогов». |
| R3 | W4 (эталоны) | **OK** | Независимое подтверждение выбора варианта D; корректно помечены неопределённости Telegram. |
| R4 | W1 (клиент) | **OK** | API-контракт и пробелы подтверждены; в план добавлены кнопка запуска, «Мои публикации», подпись `initData`. |

**Согласованность:** W2 и W4 независимо сошлись на «встраиваем модерацию в существующую панель/admin-API, ejabberd не форкаем».

---

## 13. Утверждённые решения (заказчик, итерация 1)

| # | Вопрос | Решение |
|---|---|---|
| 1 | Объём работ | **Реализовать P0+P1 автономно** (серверный фундамент + API публикации), далее P2/P3. |
| 2 | Роль куратора | **Хватает `operator`/`admin`**; право `catalog:moderate` маппим на `operator`. Отдельная роль не вводится. |
| 3 | Токен бота в mini app | **Показ один раз** при создании + повторно через `/token` (перевыпуск). |
| 4 | Модерация отзывов/комментариев | **Пре-модерация в том же пайплайне:** новый комментарий создаётся со `status="pending"`, публикуется после `approve` в очереди модерации. |
| 5 | Источник правды каталога | **API-first:** серверный API — единственный источник; `MiniAppCatalog.fallback()` → только офлайн-кеш. |
| 6 | Хранилище заявок/статусов | **Файловый JSON + `threading.Lock` + atomic write** (как весь каталог); Postgres — отдельная задача. |
| 7 | Апелляции | **В MVP:** автор может оспорить `rejected`/`hidden`; апелляция идёт в ту же очередь. |
| 8 | Судьба PR #2 | **Смержить план в `main`**, реализацию вести отдельными ветками/PR по фазам. |

**Влияние на план:**
- **§4.2** — у комментариев появляется жизненный цикл `pending → published | rejected`; они попадают в ту же очередь модерации (новый тип объекта `comment`).
- **§4.4** — в журнал добавляются действия `comment_approve/comment_reject/appeal_file/appeal_resolve`.
- **§5.2** — `POST /api/v1/catalog/{id}/comments` меняет поведение: комментарий становится `pending` (не виден публично до одобрения).
- **§5.2/§5.3** — новый набор эндпоинтов апелляций: `POST /api/v1/miniapps/{id}/appeal` (владелец), `GET/POST /api/v1/catalog/admin/appeals[...]` (панель).
- **§9** — пре-модерация комментариев и апелляции переезжают из P4 в **MVP** (P0 модель + P2 UI); P4 остаётся только метрики/уведомления.

---

## 14. Статус реализации

### ✅ P0 — модель/статусы/стор (сделано, PR #3)
- `server-admin/hg_panel/submissions.py` (новый): `list_mine`, `create_draft`, `update_draft`,
  `delete_item`, `submit`, `withdraw`, `item_status`, `file_appeal`; админ-часть:
  `queue_list`, `queue_get`, `approve`, `reject`, `set_item_status`, `set_feature`,
  `list_items`, `log_list`, `approve_comment`, `reject_comment`, `list_appeals`,
  `resolve_appeal`; внутренний `_log`. Хранилище — JSON в `CATALOG_DATA_DIR`
  (`catalog_submissions.json`, `catalog_appeals.json`, `moderation_log.json`) под
  `catalog._CATALOG_LOCK` + atomic write.
- `server-admin/hg_panel/catalog.py`: новый комментарий → `status="pending"`;
  добавлены `catalog_list_comments(status, item_id, limit, offset)` и
  `catalog_set_comment_status(comment_id, status, reviewer, note)` (публичный
  счётчик считает только `published`). Публичные `catalog_list`/`catalog_get`/
  `_item_public` не ослаблены (`reviewer`/`review_note` наружу не отдаются).
- Тесты: `tools/test_submissions.py` (+9), `tools/test_catalog.py` обновлён под пре-модерацию.

### ✅ P1 — API публикации и модерации (сделано, PR #3)
- owner-роуты (self-auth Basic → signed `initData` → `user_id`, rate-limit):
  `GET /api/v1/miniapps/mine`, `GET /api/v1/miniapps/{id}/status`,
  `POST /api/v1/miniapps`, `POST /api/v1/miniapps/{id}`,
  `POST /api/v1/miniapps/{id}/(submit|withdraw|appeal)`, `DELETE /api/v1/miniapps/{id}`.
- admin-роуты (admin-сессия + CSRF + role-gate, `actor` из сессии):
  `GET /api/v1/catalog/admin/queue[/{id}]`, `/items`, `/log`, `/appeals`;
  `POST .../queue/{id}/approve|reject`, `.../queue/comment/{id}/approve|reject`,
  `.../items/{id}/status|feature`, `.../appeals/{id}/resolve`.
- Единый маппинг код→HTTP `_miniapp_error_code`; `reject` требует `note`.
- Тесты: `tools/test_moderation_api.py` (+22). Все серверные `tools/test_*.py` — OK.

### ✅ P2 — UI модерации в SPA (сделано, PR #5)
- `server-admin/index.html`: пункт меню «Модерация» + бейдж ожидающих заявок.
- `server-admin/app.js`: `renderModeration` с вкладками Очередь/Элементы/Апелляции/Журнал;
  одобрение/отклонение заявок и отзывов, статусы/флаги элементов, решения по апелляциям;
  бейдж и автообновление (30 c). Опирается на admin-роуты P1 (`/api/v1/catalog/admin/*`).

### ✅ P3 — BotFather mini app (сделано, PR #6)
- **Сервер:** `server-admin/hg_panel/botfather_api.py` (новый) — owner-scoped боты и
  публикация приложений поверх общего `BOTS_FILE` (`fcntl.flock` + atomic replace, 0600):
  `list_bots/get_bot/create_bot/bot_token/update_bot/publish_app/sign_init_data`,
  `name_problem`/`creation_denied` (квоты ≤5 ботов на владельца, ≤3 в сутки — как у XMPP-бота).
  Регистрация бота — `ejabberdctl register` + `check_password`, перевыпуск — `change_password`.
  `sign_init_data` подписывает Telegram-style `initData` HMAC-SHA256(`MINIAPP_SECRET`)
  (секрет не хранится в APK).
- **Роуты (`server-admin/api.py`):** `POST /api/v1/miniapps/initdata` (Basic-auth) и
  `GET|POST /api/v1/botfather/bots`, `GET|POST /api/v1/botfather/bots/{name}[/token]`,
  `POST /api/v1/botfather/bots/{name}/update`, `GET|POST /api/v1/botfather/apps`
  (идентичность `_miniapp_uid`: Basic → подписанный `initData` → `user_id`; для GET —
  `initData` в query). Новые коды ошибок в `_miniapp_error_code`.
- **Веб-мини-приложение:** `landing/miniapps/botfather/index.html` (self-contained, 4 вкладки:
  Боты / Публикация / Мои публикации / Помощь) + регистрация в `landing/miniapps/catalog.json`.
- **Клиент (APK):** `MiniAppCatalog.fallback()` — запись `botfather`;
  `CatalogApi.fetchSignedInitData/parseInitData`; `WebMiniApp` досылает подписанный `initData`
  в JS-мост (dev-фолбэк при недоступности); `BotsActivity`/`MyMiniAppsActivity` — пункты меню
  «Создать бота»/«Опубликовать приложение»/«Мои публикации» → `MiniAppRegistry.open(this, "botfather")`.
- **Тесты/CI:** `tools/test_botfather_api.py`, `tools/test_botfather_routes.py`,
  `scripts/test_botfather_miniapp.js` (DOM-прогон JS); в CI добавлены прогон серверных
  `tools/test_*.py` (`server-admin.yml`) и валидация мини-приложения (`pr-gate.yml`).
- Контракт заморожен в `.opencode/team/P3_CONTRACT.md`.
- **Скриншоты для каталога:** `landing/miniapps/botfather/shot1..3.png` (360×640, стиль как у weather/currency) — запись `botfather` в `landing/miniapps/catalog.json` ссылалась на них, но файлов в репо не было (404 в карточке/деталях). `pr-gate.yml` теперь проверяет существование файлов скриншотов.

### ✅ P4 — Метрики и уведомления модерации (сделано)
- **P4.2 Метрики:** `hg_panel/submissions.py` — `moderation_metrics()` (read-only): счётчики
  заявок/элементов/апелляций/отзывов по статусам, среднее и медианное время ревью
  (`decided_at - submitted_at`), доля отказов, последние действия. Роут
  `GET /api/v1/catalog/admin/metrics` (admin-сессия, не allowlist). Вкладка «Метрики» в SPA
  модерации (`server-admin/app.js`): карточки + таблицы по статусам + последние действия.
- **P4.1 Уведомления:** `_catalog_mod_notify()` в `api.py` — best-effort уведомление владельцу
  о решении (`approved/rejected/hidden/appeal_accepted/appeal_declined`) через Bot API gateway
  (`ADMIN_ALERT_BOT_API`, `/bot<TOKEN>/sendMessage`), токен берётся из настроенного алерт-бота
  панели (`ADMIN_ALERT_BOT_TOKEN` / `ADMIN_ALERT_BOT_NAME`). Гейт `CATALOG_MOD_NOTIFY=0` для
  отключения; при отсутствии токена/ошибке — тихий no-op, исход модерации не меняется.
- **Тесты:** `server-admin/tools/test_moderation_metrics.py` (метрики + notify: env-gate,
  no-token, успешная отправка, no-raise). Тест добавлен в явный список шага
  «Run panel unit tests» в `.github/workflows/server-admin.yml` (PR #8).

### ⏳ Дальше (опционально)
- Расширенные уведомления автору от имени отдельного BotFather-бота (когда у BotFather появится
  выделенный токен/канал доставки).
- Сделано (follow-up P4.2): компактная сводка «Модерация · сводка» на общем дашборде
  (`renderDashboardInner` → `GET /api/v1/catalog/admin/metrics`, кнопка «Открыть метрики» →
  вкладка «Метрики»); ошибка/401 метрик дашборд не ломают (блок просто не рисуется).
  Тест `scripts/test_panel_moderation_summary.js` подключён в CI (`server-admin.yml`).

**Технические долги:** монолит `server-admin/api.py`; два параллельных каталога
(`hg_panel/miniapps.py` vs `catalog.py`); файловый стор без транзакций (Postgres — отдельная задача).

### 🔧 Долг закрыт: паритет правил имён BotFather (XMPP ↔ mini app)
- В `server/botfather/botfather.py` `RESERVED` хранил основы без `_bot` (`botfather`,
  `support`, `admin`, …), а `name_problem`/`_create_bot` проверяют имя, обязанное
  заканчиваться на `_bot` → список был недостижим: `botfather_bot`, `support_bot`,
  `hgmonitor_bot`, `admin_bot`, `tokenbot_bot` проходили проверку.
- Теперь оба модуля (`server/botfather/botfather.py` и `server-admin/hg_panel/botfather_api.py`)
  строят `RESERVED` из `_RESERVED_STEMS` + производных `<основа>_bot` + системные боты
  (`hgmonitor_bot`). `name_problem` в XMPP-боте проверяет `RESERVED` до формы имени и
  отвечает «Это имя занято системой, выберите другое.»
- Паритет закреплён тестом `server-admin/tools/test_botname_rules_parity.py` (равенство
  `RESERVED` в обе стороны, одинаковый вердикт по кандидатам, равенство квот) и регрессией
  в `server/botfather/test_botfather_dialog.py`; тест добавлен в CI (`server-admin.yml`,
  триггер также на `server/botfather/botfather.py`).


