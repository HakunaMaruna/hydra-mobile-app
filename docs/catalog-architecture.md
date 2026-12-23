# Целевая архитектура каталога ботов и мини-приложений Hydra

Статус: целевая архитектура. Доработать существующий каталог (вкладка «Боты»), не создавать отдельный продукт.

## Статус реализации (факт)

Реализация завершена для P0 (MVP). Деплой: серверный модуль `server-admin/hg_panel/catalog.py` + маршруты в `server-admin/api.py`, синхронизированная копия на проде (`/usr/local/bin/hg-ejabberd-admin-api.py`), сервис `hg-server-admin-api`, Caddy-маршрут `/api/v1/catalog*` → `172.17.0.1:8787`. Клиент: `ui/BotsActivity.java`, `ui/CatalogDetailActivity.java`, `miniapp/CatalogApi.kt`. Подробности: `docs/catalog-redesign-report.md`.

## 1. Доменная модель (термины)

| Термин | Значение |
|---|---|
| `catalog_item` | Элемент каталога: бот (`type=bot`) или мини-приложение (`type=miniapp`). |
| `catalog_item_stats` | Агрегированная статистика элемента (установки, оценки, комментарии, открытия). |
| `rating` | Оценка 1..5 пользователя по элементу — не более одной на пару пользователь·элемент. |
| `comment` (review) | Текстовый отзыв пользователя к элементу со статусом модерации. |
| `user_item` | Факт добавления элемента пользователем («Мои приложения»), Grundlage счётчика установок. |
| `category` | Категория/тег элемента (например, продуктивность, развлечения, VPS, валюта). |
| `report` (жалоба) | Жалоба пользователя на элемент; при превышении порога — автоскрытие. |
| `viewer_state` | Состояние элемента relative к текущему пользователю: установлен, оценён, заблокирован. |

## 2. Данные (модель сервера)

### catalog_item
| Поле | Тип | Описание |
|---|---|---|
| id | string | Уникальный икон item (slug). |
| type | enum bot/miniapp | Тип элемента. |
| title | string | Название. |
| subtitle | string | Короткое подзаголовок (карточка). |
| description | string | Полное описание (деталка, markdown/plain). |
| icon | string | URL иконки/обложки. |
| photo | string | URL обложки/скриншота по умолчанию. |
| url | string | URL мини-приложения (для miniapp). |
| owner | string | Владелец/разработчик (JID или имя). |
| status | enum | published / moderation / rejected. |
| category | string | Ссылка/слаг категории. |
| tags | string[] | Теги для поиска. |
| is_recommended | boolean | Рекомендовано Hydra (бейдж). |
| is_featured | boolean | В Auswahl编辑 (бейдж featured). |
| created_at / updated_at | timestamp | Даты. |

### catalog_item_stats
| Поле | Тип | Описание |
|---|---|---|
| item_id | string | PK → catalog_item. |
| installs_count | int | Уникальные пользователи с активной `user_item` (добавлено, не удалено). |
| users_count | int | Активные пользователи (открывали за период, опционально). |
| rating_avg | float | Bayesian-средняя (как сейчас: предшествующее 3.5, вес 10). |
| rating_count | int | Число оценок. |
| comments_count | int | Число опубликованных комментариев. |
| opens_count | int | Число открытий (считать осторожно, дребезг). |
| updated_at | timestamp | Время последнего пересчёта агрегата. |

### rating
| Поле | Тип | Описание |
|---|---|---|
| id | string | PK. |
| item_id | string | FK. |
| user_id | string | FK (JID/lokalpart). |
| score | int 1..5 | Оценка. |
| created_at / updated_at | timestamp | |

Правило: одна оценка на пару (user_id, item_id); повторная оценка перезаписывает старую (upsert), не дублируется.

### comment (review)
| Поле | Тип | Описание |
|---|---|---|
| id | string | PK. |
| item_id | string | FK. |
| user_id | string | FK. |
| user_name | string | Отображаемое имя (снимок на момент создания). |
| text | string | Текст отзыва (до 500 znakov). |
| rating | int 1..5 | Опциональная оценка к отзыву. |
| status | enum | published / hidden / removed. |
| created_at | timestamp | |

### user_item (установка/добавление)
| Поле | Тип | Описание |
|---|---|---|
| user_id | string | FK. |
| item_id | string | FK. |
| added_at | timestamp | Время добавления. |
| removed_at | timestamp | NULL = активно (установлено). |

Правило: `installs_count` = число строк с `removed_at IS NULL`. Повторное добавление не удваивает счётчик (вставка/обновление одной строки на пару).

### category
| Поле | Тип | Описание |
|---|---|---|
| id/slug | string | PK. |
| title | string | Название категории. |
| type | enum bot/miniapp/both | Для какого типа элемента доступна. |

### report (жалоба)
| Поле | Тип | Описание |
|---|---|---|
| id | string | PK. |
| item_id | string | FK. |
| user_id | string | FK. |
| reason | enum | spam / illegal / fraud / other. |
| status | enum | open / resolved / dismissed. |
| created_at | timestamp | |

## 3. Серверные правила

**Установки и пользователи:** `installs_count` — уникальные пользователи с активной `user_item`. Повторное добавление не меняет счётчик. Удаление (`removed_at`) уменьшает на 1. Счётчик пересчитывается при изменении `user_item` и кэшируется в `catalog_item_stats`.

**Рейтинг:** Bayesian-средняя `(w * prior + sum) / (w + n)`, prior = 3.5, w = 10 (сохраняет текущее поведение Hydra). Один балл на пользователя; обновление — перезапись. Защита от накрутки minima: нет жёстких лимитов в MVP, rate-limit на эндпоинт оценки (как сейчас: 60 запросов/мин на IP).

**Комментарии и модерация:** комментарий публикуется со статусом `published`. При `N` жалобах (конфигурируемый порог, по умолчанию 3) — автостатус `hidden`. Администратор может установить `removed`. Публичный API не возвращает `user_id` raw — только `user_name` и текст.

**Поиск и сортировка:** по `title`, `subtitle`, `tags`, `description` (FTS если Postgres — `to_tsvector` + GIN индекс; текущее файловое хранилище — регистронезависимый `LIKE` с индексом по popular полям). Сортировка: популярные (`-installs_count`), новые (`-created_at`), по рейтингу (`-rating_avg, -rating_count`), по умолчанию (featured first, затем ранг как сейчас).

**Индексы (рекомендации под Postgres/SQL, адаптировать под текущий стек):**
- `catalog_item(type, status, is_recommended, -created_at)` — полки.
- `catalog_item(type, status, -installs_count)` — популярное.
- `user_item(user_id, removed_at)` — «мои» элементы и проверка состояния CTA.
- `rating(item_id)` — пересчёт средней.
- `comment(item_id, status, -created_at)` — отзывы на деталке.
- FTS-индекс на `(title, subtitle, tags, description)`.

**Кэширование:** кэш каталога на клиенте TTL 5 мин (сохранить), форс-обновление при открытии каталога (существующее). Агрегаты в `catalog_item_stats` пересчитываются при записи (рейтинг, установка, комментарий) и читаются с главного списка без пересчёта на лету.

**Миграции:** только аддитивные изменения таблиц/полей; обратная совместимость с текущим `catalog.json` и JSON-хранилищем оценок; версия схемы фиксируется, миграции наносятся без простоя.

**Текущее хранилище:** файловое JSON (как `miniapp_ratings.json`). Новый модуль каталога реализуется поверх того же файлового хранилища с блокировкой (стиль `hg_panel/miniapps.py`); при переходе на Postgres — применить правила `supabase-postgres-best-practices` (RLS, индексы, пулы соединений).

## 4. API (контракты)

Базовый префикс: `/api/v1/catalog` (существующие эндпоинты miniapps оставить для обратной совместимости).

### GET /api/v1/catalog — лента/полки
Query: `type` (bot/miniapp/all), `category`, `q`, `rating_min`, `sort` (popular|new|rating|installs|default), `installed` (true/false — только для авторизованного), `recommended` (true/false), `limit`, `offset`.

Ответ:
```json
{
  "items": [
    {
      "id": "xytor_vps",
      "type": "miniapp",
      "title": "VPS кабинет",
      "subtitle": "Серверы, баланс, покупка",
      "icon": "server",
      "owner": "xytor",
      "status": "published",
      "category": "infrastructure",
      "tags": ["vps", "balance"],
      "is_recommended": true,
      "is_featured": true,
      "badges": ["recommended"],
      "stats": {"installs_count": 1240, "users_count": 980, "rating_avg": 4.7, "rating_count": 86, "comments_count": 12},
      "viewer": {"installed": true, "my_rating": 5, "can_install": true}
    }
  ],
  "total": 1240,
  "limit": 20,
  "offset": 0
}
```

### GET /api/v1/catalog/{id} — деталка
Ответ включает `catalog_item`, `stats`, `viewer`, `screenshots` (массив URL), `comments` (первая страница), `rating_distribution` `{1:n, 2:n, ...}`.

### GET /api/v1/catalog/search?q=... — поиск
Те же фильтры, что у списка; пустой результат → состояние «ничего не найдено» с предложением категорий.

### POST /api/v1/catalog/{id}/install
Тело: `{}`. Создаёт/обновляет `user_item(user_id, item_id, added_at=now, removed_at=NULL)`. Увеличивает `installs_count` только при первом добавлении. Ответ: `{"installed": true, "installs_count": N}`.

### DELETE /api/v1/catalog/{id}/install
Устанавливает `removed_at=now`. Уменьшает `installs_count`. Ответ: `{"installed": false, "installs_count": N}`.

### POST /api/v1/catalog/{id}/rating
Тело: `{"score": 1..5}`. Upsert `rating`. Пересчёт `rating_avg/count`. Ответ `{"score": 4, "rating_avg": 4.6, "rating_count": 42}`.

### GET /api/v1/catalog/{id}/comments
Пагинация комментариев `status=published`, сортировка `-created_at`.

### POST /api/v1/catalog/{id}/comments
Тело: `{"text": "...", "rating": 1..5 optional}`. Создаёт комментарий со статусом `published` (с модерацией по жалобам).

### POST /api/v1/catalog/{id}/report
Тело: `{"reason": "spam|illegal|fraud|other"}`. Создаёт жалобу; при достижении порога — автоскрытие комментария/элемента на рассмотрение.

### GET /api/v1/catalog/categories
Список категорий с количеством элементов.

## 5. Клиентская архитектура (Android)

### 5.1 Экраны и компоненты

1. **Каталог (эволюция `BotsActivity`):**
   - Шапка: Назад, заголовок «Каталог ботов и мини-приложений», кнопка «Мои мини-приложения» (существующая).
   - Поиск-строка в шапке (как сейчас) + переход на экран поиска при фокусе.
   - Горизонтальные полки: «Рекомендуемое», «Популярное», «Новое» (прокрутка, «Вся лента» → основной список).
   - Основной список: карточки, сетка или список (поддержка обоих форматов).
   - Фильтр-широкий: тип (бот/мини-приложение), категория, рейтинг от…, сортировка, только рекомендуемые, только установленные.
   - Пустые состояния: пустой поиск, ошибка сети, нет интернета.
   - Skeleton-загрузка вместо пустого списка во время загрузки.

2. **Карточка элемента:**
   - Иконка/обложка (квадрат со скруглением, как текущий аватар 52dp, но крупнее в сетке).
   - Название (1 строка), тип: бейдж `бот` или `мини-приложение`.
   - Ярлыки: `Рекомендуемое`, `Популярное`, `Новое`, `Тренд` (правила из §3).
   - Краткое описание (2 строки).
   - Метрики: `★ 4.7 (86)`, `комментариев 12`, установки `1.2К`.
   - CTA-кнопка: `Добавить` → при активной установке `Открыть` (или метка «уже добавлено» с иконкой галочки).
   - Долгий тап: добавить/убрать из favourites (существующее поведение `BotFavorites` сохранить).

3. **Деталка элемента:**
   - Обложка, название, тип, владелец, категория, теги.
   - Описание, скриншоты (горизонтальная галерея).
   - Рейтинг со звёздами + распределение, количество отзывов.
   - Список отзывов с пагинацией, кнопка «Написать отзыв».
   - CTA: `Добавить` / `Открыть` + кнопка «Пожаловаться», «Поделиться».

4. **Поиск:** строка поиска, недавние запросы (опционально, локально), подсказки, фильтры (кнопка), пустое состояние.

5. **Мои мини-приложения (`MyMiniAppsActivity`):** сохранить как есть, синхронизировать состояние установки с серверным `user_item` (добавить/убрать).

### 5.2 Модель состояния UI
`Loading` → `Success(items)` / `Empty(query)` / `Error(retry)`. Каждый экран обрабатывает 4 состояния; скелетоны во время начальной загрузки; статус-текст при ошибке с кнопкой «Повторить».

### 5.3 Кэширование и пагинация
- Память: последний ответ списка, деталки, комментарии.
- Диск: `SharedPreferences` как сейчас (TTL 5 мин) + форс-обновление при открытии каталога (`refreshCatalogForce`).
- Инвалидация: после `install/remove/rating/comment` — обновить счётчики карточки и состояние CTA без полной перезагрузки списка (оптимистичное обновление + синхро с сервером).

### 5.4 Интеграция в навигацию без поломки сценариев
- Точка входа остаётся вкладка «Боты» → тот же `BotsActivity` с расширенным UI.
- `BotProfileActivity` для ботов оставить без изменений (обратная совместимость).
- `MiniAppChatActivity` для открытия мини-приложений оставить (открытие по `app.open()`).
- `MyMiniAppsActivity` оставить как личную полку; добавить в неё серверную синхронизацию установок.
- `WebMiniAppBridge` (`window.Hydra`) оставить; добавить `getInstalledState()` опционально для мини-апп.

## 6. Визуальные и интерфейсные решения (обоснование)

- **Тёмная тема Hydra** (`#111318` фон, `#FFFFFF` основной текст) — сохранить идентичность приложения.
- **Карточка:** закругленные углы, тень/обводка как у текущего `item_bot_catalog.xml`, выделение при нажатии (`selectableItemBackground`).
- **Бейджи типа:** компактные pill-бейджи рядом с названием (опыт Discord/Slack).
- **Ярлыки:** цветовые pill-бейджи поверх карточки (опыт мобилных сторов).
- **CTA:** состояние кнопки `Добавить`/`Открыть` даёт явную обратную связь (опыт App Store/Google Play).
- **Обратная связь:** хэптик при добавлении/оценке (существующий `hapticImpact` в `WebMiniAppBridge` и нативный `HapticFeedback` на клиенте).
- **Анимации:**appear карточек при прокрутке (stagger), краткий отклик кнопки на нажатие, плавное появление скелетонов → контента (принципы Stripe/Linear: мало анимаций, но верно подобранные).

### Wireframe: экран каталога (ASCII)

```
┌─────────────────────────────────────────────┐
│ ◀  Каталог ботов и мини-приложений   [Мои]  │
├─────────────────────────────────────────────┤
│ 🔍 Поиск ботов и мини-приложений... [×]     │
├─────────────────────────────────────────────┤
│ [Рекомендуемое ▸] [Популярное ▸] [Новое ▸]  │
├─────────────────────────────────────────────┤
│                                             │
│  [иконка]  VPS кабинет   [бот] [рекоменд.]  │
│      Серверы, баланс, покупка                 │
│      ★ 4.7 (86)   комм. 12   установки 1.2K  │
│          [+ Добавить]                         │
│                                             │
│  [иконка]  Курс валют   [мини-апп] [популярное]│
│      Актуальный курс                          │
│      ★ 4.2 (34)   комм. 5   установки 890    │
│          [Открыть]                            │
│                                             │
│         (скелетон / пустое состояние / ошибка)│
└─────────────────────────────────────────────┘
```

### Wireframe: деталка (ASCII)

```
┌─────────────────────────────────────────────┐
│ ◀  VPS кабинет                     [ share ]│
├─────────────────────────────────────────────┤
│ [обложка/скриншоты, гориз. галерея]         │
│ VPS кабинет   [мини-приложение] [рекоменд.] │
│      ★ 4.7 ★★★★☆  (86 оценок, 12 отзывов)   │
│      xytor  •  infrastructure  •  #vps #balance│
├─────────────────────────────────────────────┤
│ Личный кабинет VPS: баланс, покупка и       │
│ управление серверами. ... (описание)        │
├─────────────────────────────────────────────┤
│                    [ Открыть ] [ Пожаловаться ]│
├─────────────────────────────────────────────┤
│  Отзывы                                       │
│  user1 ★★★★★  Отличное приложение...        │
│  user2 ★★★☆☆                                │
│         [+ Написать отзыв]                  │
└─────────────────────────────────────────────┘
```

## 7. Связь с существующим кодом (что меняется)

| Сущность | Файл | Изменение |
|---|---|---|
| Экран каталога | `ui/BotsActivity.java` + `item_bot_catalog.xml` | полки, бейджи типа/ярлыки, CTA-кнопка, поиск с фильтрами, скелетоны, пустые состояния |
| Модель элемента | `ui/BotsActivity.java#BotEntry` | добавить поля `badges`, `type`, `is_recommended`, `viewer_state`; `installs_count` отдельно от `users` |
| Каталог данных | `miniapp/MiniAppCatalog.kt` | поддержка пагинации, категорий, полок; оставить TTL 5 мин и форс-обновление |
| Манифест | `miniapp/MiniAppManifest.kt` | оставить существующие поля; добавить `category`, `screenshots`, `badges` при необходимости |
| Оценки/отзывы | `miniapp/MiniAppRatingStore.kt` + сервер `hg_panel/miniapps.py` | синхронизация с серверным `rating`/`comment`; UI списка отзывов |
| Мои приложения | `ui/MyMiniAppsActivity.kt` | серверная синхронизация `user_item` |
| Мост | `miniapp/WebMiniApp.kt` (`WebMiniAppBridge`) | опционально `getInstalledState()` для мини-апп |
| Сервер API | `api.py`, `hg_panel/miniapps.py` | новый модуль каталога (§4), JSON-хранилище, миграция агрегатов |

---

## Приложение A: SQL-схема (ERD в markdown)

Текущий стек файловый (JSON); схема ниже — для перехода на Postgres/SQL. Применить правила `supabase-postgres-best-practices` (индексы, RLS, пулы соединений).

```sql
-- Каталог: один элемент — бот или мини-приложение
CREATE TABLE catalog_item (
    id            TEXT PRIMARY KEY,
    type          TEXT NOT NULL CHECK (type IN ('bot','miniapp')),
    title         TEXT NOT NULL,
    subtitle      TEXT NOT NULL DEFAULT '',
    description   TEXT NOT NULL DEFAULT '',
    icon          TEXT NOT NULL DEFAULT '',
    photo         TEXT NOT NULL DEFAULT '',
    url           TEXT NOT NULL DEFAULT '',
    owner         TEXT NOT NULL DEFAULT '',
    status        TEXT NOT NULL DEFAULT 'published' CHECK (status IN ('published','moderation','rejected')),
    category      TEXT REFERENCES category(slug),
    tags          TEXT[] NOT NULL DEFAULT '{}',
    is_recommended BOOLEAN NOT NULL DEFAULT FALSE,
    is_featured   BOOLEAN NOT NULL DEFAULT FALSE,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at    TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

-- Агрегированная статистика (один ряд на элемент, пересчитывается при записи)
CREATE TABLE catalog_item_stats (
    item_id        TEXT PRIMARY KEY REFERENCES catalog_item(id) ON DELETE CASCADE,
    installs_count INT NOT NULL DEFAULT 0,
    users_count    INT NOT NULL DEFAULT 0,
    rating_avg     REAL NOT NULL DEFAULT 3.5,
    rating_count   INT NOT NULL DEFAULT 0,
    comments_count INT NOT NULL DEFAULT 0,
    opens_count    INT NOT NULL DEFAULT 0,
    updated_at     TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

-- Одна оценка 1..5 на пару пользователь·элемент
CREATE TABLE rating (
    id            TEXT PRIMARY KEY,
    item_id       TEXT NOT NULL REFERENCES catalog_item(id) ON DELETE CASCADE,
    user_id       TEXT NOT NULL,
    score         INT NOT NULL CHECK (score BETWEEN 1 AND 5),
    created_at    TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at    TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE (item_id, user_id)
);

-- Отзыв/комментарий с модерацией
CREATE TABLE comment (
    id         TEXT PRIMARY KEY,
    item_id    TEXT NOT NULL REFERENCES catalog_item(id) ON DELETE CASCADE,
    user_id    TEXT NOT NULL,
    user_name  TEXT NOT NULL DEFAULT '',
    text       TEXT NOT NULL,
    rating     INT CHECK (rating BETWEEN 1 AND 5),
    status     TEXT NOT NULL DEFAULT 'published' CHECK (status IN ('published','hidden','removed')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

-- Факт добавления элемента пользователем (установка)
CREATE TABLE user_item (
    user_id    TEXT NOT NULL,
    item_id    TEXT NOT NULL REFERENCES catalog_item(id) ON DELETE CASCADE,
    added_at   TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    removed_at TIMESTAMPTZ NULL,
    PRIMARY KEY (user_id, item_id)
);

-- Категории
CREATE TABLE category (
    slug   TEXT PRIMARY KEY,
    title  TEXT NOT NULL,
    type   TEXT NOT NULL DEFAULT 'both' CHECK (type IN ('bot','miniapp','both'))
);

-- Жалобы
CREATE TABLE report (
    id         TEXT PRIMARY KEY,
    item_id    TEXT NOT NULL REFERENCES catalog_item(id) ON DELETE CASCADE,
    user_id    TEXT NOT NULL,
    reason     TEXT NOT NULL CHECK (reason IN ('spam','illegal','fraud','other')),
    status     TEXT NOT NULL DEFAULT 'open' CHECK (status IN ('open','resolved','dismissed')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

-- Индексы (производительность полок, поиска, счётчиков)
CREATE INDEX idx_catalog_shelves   ON catalog_item(type, status, is_recommended, created_at DESC);
CREATE INDEX idx_catalog_popular   ON catalog_item(type, status, installs_count DESC) -- через stats
CREATE INDEX idx_stats_item        ON catalog_item_stats(item_id);
CREATE INDEX idx_rating_item       ON rating(item_id);
CREATE INDEX idx_comment_item      ON comment(item_id, status, created_at DESC);
CREATE INDEX idx_user_item_user    ON user_item(user_id, removed_at);
CREATE INDEX idx_report_item       ON report(item_id, status);

-- RLS (при переходе на Postgres): чтение published всем, запись — аутентифицированным,
-- модификация user_item/rating/comment только владельцу строки.
```

### ERD (маркдавн)

```
catalog_item 1 ──┬── 1 catalog_item_stats
                │
                1 ──┬── N rating     (user_id + item_id уникальны)
                    1 ──┬── N comment
                    1 ──┬── N report
category 1 ─────────┬ N catalog_item
user 1 ─────────────┬ N user_item   (installs_count = COUNT WHERE removed_at IS NULL)
user 1 ─────────────┬ N rating
user 1 ─────────────┬ N comment
```

