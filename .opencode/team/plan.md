# Boss + Workers plan (текущая задача)

## Текущая задача (не переформулировать)
Продолжение security remediation API (`docs/API_SECURITY_REMEDIATION.md`): закрыть остатки после аудита/фиксов (п.5 metrics контракт, п.7 public catalog hardening, smoke на msc, аудит диска msc), без локальных APK-сборок и с аккуратным деплоем на msc.

## Цель этого блока
Параллельно собрать факты и внести безопасные улучшения:
- T1: факт-аудит использования public API полей Android-клиентом (для safe hardening п.7).
- T2: клиентский token-support для MetricsReporter (без хардкода секрета, без APK build).
- T3: аудит диска/логов/служб на msc + безопасная очистка + smoke-check API.
- T4: консервативный server-side hardening public endpoints (rate/pagination/минимизация риска без ломки известных полей) + docs.

## Definition of Done
- У каждого воркера отчёт `.opencode/team/reports/Tn.md`.
- Изменения только в своём scope; нет конфликтов/чужих файлов.
- Cross-review проведён, замечания в `.opencode/team/reviews/`.
- Босс интегрирует/фиксит, проверяет (py_compile, git diff/status, msc health/logs), коммит+push, при необходимости деплой msc.
- Итог в `.opencode/team/final.md`.

## Ограничения
- APK не собирать локально (только GitHub Actions).
- На msc — аккуратно: проверка состояния, backup не нужен для read-only/логов, не удалять данные БД/прод данные; чистить только безопасные кэши/tmp/docker build cache/journald по необходимости.
- Не трогать dirty чужие файлы: `app/src/main/java/com/haligali/messenger/miniapp/MiniAppWidgets.kt`, `.agent-smith/*`.
- Новый/изменённый код — с понятными комментариями где неочевидно.

## Статусы
- T1: in_progress
- T2: in_progress
- T3: in_progress
- T4: in_progress
