# Boss + Workers plan (итерация 2)

## Текущая задача
Продолжение behavior-preserving рефакторинга Hydra по `docs/REFACTORING_PLAN.md`.

## Цель блока
- P2-X6: pure helper для friend-presence decision flow + JVM тест.
- P2-X5: pure helper для MAM cursor/gap policy + JVM тест.

## DoD
- Новые helper+test файлы созданы, отчёты W1/W2 записаны.
- Общие файлы не трогают воркеры (boss интегрирует).
- Boss делает cross-review, интеграцию, commit/push, CI проверку, final report.

## Ограничения
- Не трогать dirty: `server-admin/api.py`, `server-admin/hg_panel/public_api.py`, `app/src/main/java/com/haligali/messenger/util/MetricsReporter.java`, `docs/API_SECURITY_REMEDIATION.md`, `.agent-smith/*`.
- Не собирать APK локально.
- Поведение не менять.

## Статусы
- T1: in_progress
- T2: in_progress
