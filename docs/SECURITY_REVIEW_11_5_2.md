# Security review 11.5.2 — admin session / metrics endpoint

Дата: 2026-12-21

## Область

- `/api/metrics/client` (ingest агрегатов клиента)
- admin session token (`hg_panel/auth.py`, `api.py`)

## Что проверено

### Admin session token
- Генерация: `secrets.token_urlsafe(32)` (новый токен на логин), CSRF — отдельный `secrets.token_urlsafe(32)`.
- Хранение: in-memory `_sessions` (не персистится на диск). Рестарт процесса инвалидирует сессии.
- TTL: `ADMIN_SESSION_TTL` (по умолчанию 43200 сек = 12 часов). Просроченные сессии удаляются при проверке.
- Cookie: `hg_admin_session`, `HttpOnly`, `SameSite=Strict`, `Max-Age`, `Secure` по умолчанию (`ADMIN_COOKIE_SECURE=1`, выключать только для локальной отладки).
- Ротация: новый токен при каждом успешном логине; logout удаляет сессию (`_drop_session`).

### /api/metrics/client
- Auth: требуется admin-auth (`_check_auth`), endpoint не публичный.
- Rate limit: добавлен `rate_hit("metrics_client", ip, 30, 60)` (30 req/min/IP) — защита от спама даже при компрометированной сессии.
- Body limit: общий `MAX_JSON_BODY` в `read_json()` + `body_too_large`.
- Payload validation: `schema==1`, allow-list метрик, reject unknown keys (anti-PII/content), значения числовые/ограничены.
- Логи: не логируем payload/контент/ключи; обычный audit/request путь API.

## Риски / follow-up

- Для мобильного клиента (когда `MetricsReporter` будет включён) нужен отдельный механизм авторизации устройства (service token / install-bound token), не admin cookie.
- In-memory sessions не шарятся между процессами; при горизонтальном масштабировании нужен shared store.
- Рассмотреть отдельный лимит на размер `metrics` и на количество install_id/day.
