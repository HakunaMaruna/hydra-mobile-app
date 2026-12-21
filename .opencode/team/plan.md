# Boss + Workers plan (итерация 3)

## Текущая задача
Продолжение behavior-preserving рефакторинга Hydra по `docs/REFACTORING_PLAN.md`.

## Цель блока
Минимально подключить pure helpers в XmppManager без изменения поведения:
- P2-X6: PresenceFriendFlow.decide() в presenceListener friend-flow.
- P2-X5: MamCursorPolicy (normalizeSince/overlapStart/clampMaxTs) в очевидных местах syncMam/resync.

## DoD
- XmppManager использует helpers в безопасных точках.
- CI green.
- План/кодмапа обновлены.

## Статусы
- T1: in_progress (explore patch proposal)
- T2: in_progress (explore patch proposal)
- Boss: integrate
