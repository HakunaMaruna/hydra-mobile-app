# Final (boss-workers)

## Текущая задача
Продолжение security remediation API (`docs/API_SECURITY_REMEDIATION.md`) — п.5/п.7 остатки + smoke/msc + безопасный hardening.

## Результат
- T2: MetricsReporter умеет передавать optional ingest token из SharedPreferences `hg_metrics.ingest_token` (fallback system property `hg.metrics.token`) в header `X-Metrics-Token`; без токена поведение прежнее.
- T4: server-side public hardening (rate-limit buckets для public list/detail endpoints, bounds для users/rooms/stickers). Босс исправил регрессию совместимости: rooms без limit не обрезаются до 200 (legacy no-limit + hard ceiling 2000, explicit limit cap 200).
- T1: аудит использования /api/public/* Android-клиентом; по фактам применён safe fix — public miniapp ratings больше не отдают reviews/user IDs/raw internals (Android использует только avg/count).
- T3: msc disk audit/cleanup (journald vacuum, apt clean, docker builder prune, старые /tmp deploy dirs, disabled snap revisions). Дополнительно удалены старые /root/hg-backup-* (оставлены последние 2) для разблокировки деплоя; это deploy backup-копии кода, не БД.
- Босс: исправлен баг public rooms (`_p` undefined) найденный при smoke; miniapp auth gate whitelist был исправлен ранее в этом же проходе.

## Cross-review
См. `.opencode/team/reviews/cross-review.md`.
- Блокер T4 (rooms no-limit compat) исправлен.
- T2 без отчётного файла, но изменения проверены по diff.

## Проверки
- `python3 -m py_compile server-admin/api.py server-admin/hg_panel/public_api.py server-admin/hg_panel/miniapps.py server-admin/hg_panel/core.py` — OK.
- msc deploy — OK (`hg-server-admin-api` active, health 200).
- Smoke msc: `GET /api/public/rooms` -> 200, keys rooms/serverTime/total/hasMore, total=10 hasMore=False.
- Smoke msc: `GET /api/public/miniapps/weather/ratings` -> только avg/count/reviews=[] (без user IDs).
- Smoke msc: miniapp signed rating -> 200; unsigned/no-hash -> 401.
- Metrics endpoint без auth/token -> 401.

## Коммиты/деплой
- `3777312f` fix: allow public miniapp verify/rating endpoints in auth gate (задеплоено)
- `09204f01` fix: stabilize public rooms/miniapp hardening (задеплоено)

## Риски / допущения
- APK не собирался локально; MetricsReporter token support проверен только статически (код/дифф).
- Клиент MetricsReporter пока не отправляет token автоматически (нужно задать `hg_metrics.ingest_token` на устройстве или добавить UI/конфиг; сервер готов).
- П.7 закрыт частично: поля ботов/rooms публичного каталога не минимизированы агрессивно (owner/stats остаются) из-за риска несовместимости; miniapp ratings минимизированы безопасно.
- На msc диск был 100% из-за накопления /root/hg-backup-* от деплоев; после очистки ~71%. Нужна retention policy.
- Signed miniapp smoke использовал тестовые данные через локальный HMAC на msc (секрет не выводился).

## Следующий шаг
1. Добавить retention для `/root/hg-backup-*` в deploy_remote.sh (оставлять последние N).
2. Закрыть п.7 полностью после подтверждения контракта public bots/rooms полей (убрать owner/internal counters, если клиенты готовы).
3. Настроить `METRICS_INGEST_TOKEN` на msc и безопасный механизм доставки токена в клиент (без хардкода в git).
