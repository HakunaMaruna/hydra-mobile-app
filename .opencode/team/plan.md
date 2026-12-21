# Boss + Workers plan (итерация 4 — финальный прогон по планам)

## Цель
Максимально закрыть оставшиеся пункты REMEDIATION_PLAN.md (кроме §6) и REFACTORING_PLAN.md безопасными изменениями, CI-проверкой и отчётом.

## Ограничения
- Не трогать dirty: server-admin/api.py, server-admin/hg_panel/public_api.py, app/src/main/java/com/haligali/messenger/util/MetricsReporter.java, docs/API_SECURITY_REMEDIATION.md, .agent-smith/*.
- Не собирать APK локально.
- §6 REMEDIATION отложен.
- 3.3.* нужен эмулятор (зафиксировать блокер, не делать Espresso без устройства).
- 4.3.2-4.3.4 нужен Firebase/keys (зафиксировать; код/скелет только если безопасно).
- 11.2.1 нужен CI/staging secrets (сделать workflow/job шаблон где возможно).

## Волна A (параллельно)
- T1 (W1): CI/coverage (11.2.2,11.2.3,11.4.1-3) + docs/TESTING_REPORT.
- T2 (W2): UX 10.1.1-10.1.3,10.2.2 (минимальные изменения).
- T3 (W3): docs P4-01-04, P5-05, P3-01 small domain models, REFACTORING status update.
- T4 (W4): code-quality safe seams P2-X5/X6/P5-03 fake client (новые файлы) + characterization tests.

## Статусы
- T1: in_progress
- T2: in_progress
- T3: in_progress
- T4: in_progress
