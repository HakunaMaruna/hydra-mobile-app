# MAM cursor/gap policy (P2-X5)

Дата: 2026-12-21

## Назначение

`util/MamCursorPolicy.kt` — pure helper с решениями по MAM cursor/gap, вынесенными 1:1 из `XmppManager` (`resyncArchiveFromScratch`, `syncMam`) без Smack/Android/IO.

Цель: сделать ветки cursor/gap тестируемыми JVM-тестами, не меняя поведение.

## Что покрыто (только явно видимая логика)

| Функция | Поведение из XmppManager |
|---|---|
| `normalizeSince(rawSinceMs, nowMs)` | Курсор не уходит в будущее: `min(mam_since, nowMs)`. |
| `overlapStart(sinceMs)` | Tail sync: `since>0 ? max(0, since-2min) : 0` (перекрытие на second-precision/clock skew). |
| `isGapWindowValid(gapSinceMs, gapUntilMs)` | Невалидное окно `gapUntil>0 && gapUntil<=gapSince` должно отбрасываться (иначе Smack start>=end ломает sync). |
| `isGapMode(gapUntilMs)` / `queryStartFrom(...)` | Gap mode запрашивает `[gapSince, gapUntil)`, иначе tail с overlap от cursor. |
| `clampMaxTs(maxTs, nowMs)` | `maxTs > nowMs+60s` => clamp к `nowMs` (защита от будущих stamp). |
| `shouldThrottleGlobalSync(now,last,3000ms)` | Глобальный sync не чаще раза в 3с. |
| `resolveGapAfterSync(...)` | Gap mode: complete => clear gap+reset chain; incomplete+oldestTs>0 => сдвиг upper bound (`oldestTs+1000`, принудительный прогресс `gapUntil-1`), reset chain; если прогресса нет — clear gap+reset chain; если oldestTs<=0 — без изменений. |
| `resolveTailAfterSync(...)` | Tail mode: incomplete+oldestTs>0 => открыть gap window `[startFrom, oldestTs+1000]`; cursor `mam_since` двигается только вперёд (`maxTs > currentSince`). |
| `shouldChainGap(...)` / `nextGapChain(...)` | Цепочка gap-rounds только при активном gap, непустой странице и `mamGapChain < 5`; инкремент только в ветке chain. |
| `shouldResetGapChainWhenNoGap(gapUntilMs)` | Если gap отсутствует после sync (`gap_until <= 0`) — chain сбрасывается. |
| `resyncFromScratchState()` | Полный resync: `mam_since=0`, удалить gap window, `mamGapChain=0`. |

## Контракт / границы

- **Pure**: нет Android, Smack, prefs, сети, потоков.
- **Без угадывания**: решения соответствуют видимым веткам `XmppManager.syncMam`/`resyncArchiveFromScratch`.
- **Не покрыто** (остаётся в XmppManager): Smack MAM query/paging, обработка результатов, запись в ChatStore/prefs, `lastMamSync` мутация, фактический вызов `syncMam(...)`, per-peer heal/rotation.

## Тесты

`app/src/test/java/com/haligali/messenger/util/MamCursorPolicyTest.java` покрывает реальные ветки: clamp cursor/maxTs, overlap, invalid gap window, gap/tail startFrom, gap resolution (complete/progress/forced-progress/no-progress/no-oldest), tail resolution, chain guards/reset, resync state.
