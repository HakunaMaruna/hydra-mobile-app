# План remediation по security-аудиту API

Дата аудита: 2026-04-15  
Область: `server-admin/` (panel/admin API), связанные клиентские вызовы (`app/`), конфиг `server-admin/Caddyfile`.  
Ограничения: APK локально не собирать; серверный деплой только вручную по SSH на `msc`; изменения в этом репозитории.

## Порядок работ (сначала высокий риск / быстрый безопасный фикс)

- [x] 1. Miniapp `initData`: запретить dev-mode без `hash` (fail-closed), брать `user` только из подписанных данных, валидировать формат user/app.
  - Факт: `server-admin/hg_panel/miniapps.py` — `verify_init_data()` теперь отклоняет пустой/дефолтный secret, требует `hash`, проверяет HMAC и свежесть `auth_date`; user валидируется regex.
  - Факт: `server-admin/api.py` — `/api/public/miniapps/{app}/rating|review` берёт `user_id` только из подписанного payload (`parsed.user`), fallback на `body.userId/user` удалён.
- [x] 2. Miniapp secret: убрать небезопасный дефолт, fail-closed если `MINIAPP_SECRET` не задан/пустой.
  - Факт: `MINIAPP_SECRET` читается из env без дефолтного секрета; пустой/`HydraMiniAppSecret` => reject.
- [x] 3. Upload: убрать `svg` из allowlist (stored XSS same-origin риск), оставить безопасные форматы.
  - Факт: `server-admin/hg_panel/files.py` — `svg` удалён из `ALLOWED_EXT`/`IMAGE_EXT`.
- [x] 4. API ошибки: не возвращать `str(e)` наружу в 500-ответах; логировать detail на сервере.
  - Факт: `server-admin/api.py` — generic `{"error":"internal_error"}` для 500 в общих handler-ах + server log; captcha ошибка тоже без `details`.
- [x] 5. Клиент/контракт метрик: задокументировать рассинхрон (`/api/metrics/client` требует admin session+CSRF, клиент шлёт без auth). Кодовый фикс требует отдельного server-side ingestion дизайна.
  - Факт: сервер `api.py:POST /api/metrics/client` -> `_check_auth` (admin+CSRF). Клиент `app/src/main/java/com/haligali/messenger/util/MetricsReporter.java` по умолчанию шлёт POST JSON без auth cookie/CSRF на `.../api/admin/metrics/client`; при наличии локального токена (SharedPreferences `hg_metrics` / `ingest_token`, fallback system property `hg.metrics.token`) добавляет header `X-Metrics-Token` (значение не логируется).
  - Решение: нужен отдельный ingestion endpoint/токен (device/install signature или ограниченный shared token) + rate limit + schema allowlist; не использовать admin session для фонового клиента.
- [x] 6. Секреты в argv (`check_password/register/change_password` через `ejabberdctl` args) — убраны из host argv.
  - Факт: `server-admin/hg_panel/core.py` добавлен `ej_secret_result/ej_secret` (пароль передаётся через stdin в `docker exec -i ... sh -c`, host argv не содержит секрет).
  - Факт: заменены вызовы в `server-admin/api.py` (`_me_user_bare` check_password, register, change_password) и `server-admin/hg_panel/public_api.py` (public register).
  - Ограничение: ejabberdctl внутри контейнера всё ещё получает пароль позиционным аргументом (ограничение CLI); риск снижен на хосте/в audit процессов хоста.
- [~] 7. Публичный каталог (`/api/public/*`): минимальный hardening без ломающего продукт изменения.
  - Факт: добавлен отдельный rate limit на `/api/public/users` (60/60s на IP) поверх общего `public_read`.
  - Факт (2026-04-15, T4): в `server-admin/api.py` добавлены отдельные rate-limit buckets для публичных list/detail GET endpoint-ов, где не было per-endpoint лимита: `public_roles` (120/60s), `public_bots` (120/60s), `public_rooms` (120/60s), `public_stickers` (120/60s), `public_sticker_get` (180/60s), `public_miniapp_ratings` (120/60s). Существующие лимиты для spaces list/detail/photo, bot avatar/detail, users сохранены.
  - Факт (bounds, без удаления полей ответов): `public_rooms()` (`hg_panel/public_api.py`) cap-ает явный `limit` до `MAX_ROOMS_PAGE=200`; для legacy-клиентов без `limit` сохранена совместимость (без пагинации), но добавлен hard safety ceiling 2000; `offset` ограничен до 100000. `public_sticker_list()` ограничен `MAX_STICKERS_PAGE=500` (опциональный `limit` query поддержан); `public_users()` сохраняет min длину `q=2` и max результат 50, добавлен defensive cap длины `q` до 64 символов; `list_public_catalog()` для spaces уже ограничивал `limit<=100` и `q<=100`.
  - Осталось (продуктовое): минимизация полей/anti-scraping/политика выдачи по согласованному контракту клиентов; при необходимости отдельный пагинационный контракт для stickers list (сейчас только ограничение размера ответа).
- [x] 8. Прогнать таргетные проверки, обновить этот документ статусами/заметками, подготовить отчёт.
  - Проверка: `python3 -m py_compile server-admin/api.py server-admin/hg_panel/miniapps.py server-admin/hg_panel/files.py server-admin/hg_panel/kpi.py server-admin/hg_panel/public_api.py server-admin/hg_panel/auth.py` — OK.
  - APK не собирался локально. Сервер не деплоился.

## Критерии готовности
- [x] Пункты 1-4 реализованы в коде.
- [x] Синтаксис/компиляция затронутых частей проверены.
- [x] Документ обновлён фактическими статусами.
- [x] Деплой не выполнялся отсюда (только инструкции/готовность к ручному деплою).

## Остаточные риски / следующие шаги
- [x] `MINIAPP_SECRET` настроен в `/etc/hg-server-admin/panel.env` на `msc` (chmod 600) и подключён через systemd drop-in `EnvironmentFile`; значение не выводилось.
- [ ] Проверить реальные клиенты miniapp: они должны присылать подписанный `initData` с `hash` и `user`.
- [x] Спроектировать безопасный metrics ingestion (п.5): server token (`METRICS_INGEST_TOKEN`) + rate limit + schema allowlist; admin fallback сохранён.
- [ ] Настроить/раскатать клиентский metrics ingest token (prefs `hg_metrics.ingest_token`) и подтвердить совместимость endpoint/контракта на реальном клиенте (без APK-сборки в этом чате).
- [ ] Убрать секреты из argv ejabberdctl (п.6), проверить на `msc`.
- [ ] Доработать политику публичного каталога (п.7): согласовать минимальный набор полей и anti-scraping.
- [x] Задеплоен `server-admin/` на `msc` по SSH (tarball + `deploy_remote.sh` на сервере). Health OK (`/api/health`), сервис `hg-server-admin-api` active. Проверено наличие фиксов в `/usr/local/bin/hg-ejabberd-admin-api.py` и `/opt/haligali-server-admin/hg_panel/*`.

## Допущения
- Принято fail-closed поведение для miniapp без `hash`/секрета как безопасное по умолчанию (возможна несовместимость со старыми неподписанными клиентами).
- SVG убран из upload без замены на sandbox CDN (минимальный безопасный фикс).
- Изменения ограничены кодом репозитория; runtime-конфиг на `msc` не менялся.
