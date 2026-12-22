# Каталог ботов и мини-приложений Hydra — план внедрения P0 (MVP)

## Текущая задача
Доработать Существующий каталог (вкладка «Боты» → «Каталог ботов и мини-приложений»): серверный модуль каталога, полки, бейджи типа/ярлыки, CTA «Добавить/Открыть», деталка элемента, поиск, синхронизация оценок/отзывов. Не создавать отдельный продукт. Не собирать APK локально.

## Ограничения (жёсткие)
- APK локально НЕ собирать — только GitHub Actions.
- Эмулятор `hydra-light-1` только по правилам AGENTS.md (1 шт., preflight, стоп после теста). Если эмулятор недоступен — проверка по коду/макетам, блокер зафиксировать явно.
- Два воркера не редактируют один и тот же файл. Босс — единственный интегратор.
- Секреты (xytor token, RollyPay, HMAC) — только env/.env, не в коде/коммитах/логах.

## DoD (итог итерации)
1. Сервер: `GET /api/v1/catalog` (лента/полки/фильтры/пагинация), `GET /api/v1/catalog/{id}` (деталка), `POST/DELETE /api/v1/catalog/{id}/install`, `POST /api/v1/catalog/{id}/rating`, `GET/POST /api/v1/catalog/{id}/comments`, `POST /api/v1/catalog/{id}/report`, `GET /api/v1/catalog/categories`. JSON-хранилище с блокировкой, агрегаты в stats, без секретов в коде.
2. Клиент-список: полки «Рекомендуемое/Популярное/Новое», карточка с типом/рейтингом/ярлыками/счётчиками, CTA «Добавить»→«Открыть», пустые состояния/скелетон/ошибка.
3. Клиент-деталка+поиск: экран детализации (обложка, скриншоты, рейтинг, отзывы, CTA, пожаловаться/поделиться), поиск по названию/описанию/тегам с пустым состоянием.
4. Оценки/отзывы: синхрон `MiniAppRatingStore` ↔ сервер `rating`/`comment`, мост `getInstalledState()`, состояние CTA синхронизировано с `user_item`.
5. `catalog.json` обогащён: категории, `badges`, `screenshots`, `recommended/featured` (xytor_vps остаётся рекомендованным).

## Риски/допущения
- Кэш каталога 5 мин (есть форс-рефреш при открытии) — допустимо для P0.
- Файловое JSON-хранилище не масштабируется — агрегаты в `catalog_item_stats`, переход на Postgres позже.
- Эмулятор может быть недоступен — проверка по коду/макетам.
- Существующие API `POST /api/public/miniapps/{id}/rating|review` оставляют для обратной совместимости.

## Распределение (4 блока, файлы не пересекаются)
- T1 (W1, server): `hg_panel/catalog.py` (новое), `api.py` (маршруты), `landing/miniapps/catalog.json` (обогащение). Ссылки: `hg_panel/miniapps.py`, `public_api.py`.
- T2 (W2, client-list): `BotsActivity.java`, `item_bot_catalog.xml`, `activity_bots.xml` (полки), `MiniAppCatalog.kt`, `MiniAppManifest.kt`.
- T3 (W3, client-detail+search): новые `CatalogDetailActivity.java`+`activity_catalog_detail.xml`, `CatalogSearchActivity.java`+`activity_catalog_search.xml`. Читает модель (не пишет).
- T4 (W4, ratings+bridge): `MiniAppRatingStore.kt`, `WebMiniApp.kt` ( мост, getInstalledState), `MiniAppChatActivity.kt`.

Статусы: все `done`.
