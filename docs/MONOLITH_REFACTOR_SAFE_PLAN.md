# План безопасного разбора монолитов (Hydra)

Дата: 2026-12-22  
Статус: рабочий план (behavior-preserving).  
Основа: `docs/REFACTORING_PLAN.md`, `docs/REFACTORING_AUDIT_PHASE0.md`, фактические размеры кода.

## 0. Базовые метрики (фиксируем до старта)

- [ ] Зафиксировать метрики "до" в этом документе перед первым срезом:
  - [ ] `XmppManager.java` LOC / число методов / число `catch(Throwable ignored)`
  - [ ] `ChatKitChatActivity.java` LOC
  - [ ] `MessageAdapter.java` LOC
  - [ ] `ChatsActivity.java` LOC
  - [ ] Кол-во Kotlin prod файлов / LOC
  - [ ] CI run URL (зелёный baseline)
- [ ] После каждого среза добавлять строку в таблицу прогресса (раздел 8).

## 1. Правила безопасности (обязательные)

- [ ] **Один срез = один риск = один коммит = зелёный CI.**
- [ ] Не менять протокол/поведение (MAM, roster/presence, OMEMO, send/edit/retry) без characterization test.
- [ ] Новый код — Kotlin + KDoc/"почему". Старый Java не переписывать массово.
- [ ] Не добавлять `catch (Throwable ignored)` (ratchet).
- [ ] Не трогать dirty/чужие файлы.
- [ ] APK локально не собирать; проверка только GitHub Actions.
- [ ] Перед удалением legacy-кода: доказательство неиспользуемости (`rg`) + тест/CI.
- [ ] Любой срез с UI: приложить ручной smoke checklist (даже без эмулятора в CI).

## 2. Стоп-точки (только с явным подтверждением)

- [ ] Глобальный DI (Hilt) на весь проект.
- [ ] Массовая миграция UI на Compose.
- [ ] Удаление большого legacy-блока (`XmppManager`/старые Activity/Adapter части).
- [ ] Изменение семантики протокола (MAM sync, friend-presence, OMEMO flow).
- [ ] Перенос сетевой Smack-оркестрации в новый слой одним большим PR.

## 3. Порядок монолитов (по риску/стоимости)

1. **M1 XmppManager (P0)** — только pure seams + точечный wiring (уже начато).
2. **M2 ChatsActivity (P2)** — маленький UI-монолит, отработать паттерн.
3. **M3 MessageAdapter (P1)** — mapper/renderer срезы.
4. **M4 ChatKitChatActivity (P1)** — самый рискованный, последним.

---

## 4. M1 — XmppManager (7133 LOC) безопасный разбор

### M1-A. Подготовка/страховка
- [ ] Составить карту зон по методам: connect/reconnect, MAM, presence/roster/friends, MUC, OMEMO, listeners, send/retry.
- [ ] Для каждой зоны пометить: pure / side-effect / network / storage.
- [ ] Добавить/расширить characterization tests для уже вынесенных seam’ов (`MamCursorPolicy`, `PresenceFriendFlow`, `PresenceRosterHelper`, `MamArchiveHelper`).
- [ ] Зафиксировать "не менять" список: порядок side-effects в friend-flow, MAM gap semantics, dedupe key.

### M1-B. MAM (продолжение P2-X5, низкий риск)
- [ ] Вынести pure helper для вычисления "apply tail result" (какие prefs поля менять) без выполнения prefs.
- [ ] Вынести pure helper для "apply gap result" (какие prefs/chain менять) без выполнения prefs.
- [ ] Подключить helper только в одном месте `syncMam` (один коммит).
- [ ] Добавить JVM tests на эквивалентность веток (complete/incomplete/no-progress/stuck).
- [ ] Проверить CI.
- [ ] Отдельно: вынести per-peer/per-room cursor policy (только pure правила), без сетевого кода.

### M1-C. Presence/Roster/Friends (продолжение P2-X6)
- [ ] Вынести pure decision для `subscribe` state mutations (уже частично) — покрыть тестами все ветки.
- [ ] Вынести pure mapper для roster snapshot/update DTO (без Smack).
- [ ] Оставить side-effects (`FriendsStore`, `ChatStore`, `announceKey`, `emitSocialChanged`) в XmppManager.
- [ ] Один wiring-коммит + CI.

### M1-D. Listener/Facade границы (P2-X4/X7 подготовка)
- [ ] Проверить, что все attach/detach идут через `XmppListenerRegistry`.
- [ ] Добавить тест/контракт на отсутствие прямых add/remove outside registry (grep/тест-guard).
- [ ] Описать минимальный контракт фасада (`XmppClient`/новый узкий interface) для UI.
- [ ] Не переносить сетевые вызовы Smack в этом шаге.

### M1-E. Что НЕ делать в M1 сейчас
- [ ] Не трогать reconnect/backoff/state machine.
- [ ] Не трогать OMEMO encrypt/decrypt/session repair.
- [ ] Не трогать MUC join/conflict/nickname retry.
- [ ] Не дробить `XmppManager` на 10 классов за раз.

**Критерий завершения M1-итерации:** часть решений pure+tested, фасад сохранён, CI зелёный, поведение не изменилось.

---

## 5. M2 — ChatsActivity (1737 LOC) безопасный разбор

### M2-A. Карта и smoke
- [ ] Зафиксировать smoke-checklist: открыть список, архив, папки, удалённая комната, забаненная комната, поиск/фильтр, переход в чат.
- [ ] Составить таблицу методов: UI bind / data query / navigation / side-effects.

### M2-B. Pure mappers (первый вынос)
- [ ] Создать Kotlin `ChatListRowUiModel` (минимальные поля).
- [ ] Вынести pure mapper: conversation + store flags -> row model (title/preview/status/deleted/banned/archived).
- [ ] Добавить JVM tests на deleted/banned/normal/archive cases.
- [ ] Подключить mapper точечно (без изменения layout).

### M2-C. Filter/sort policy
- [ ] Вынести pure filter/sort policy (папка/архив/поиск) в Kotlin helper.
- [ ] Тесты на пустой поиск, archive, deleted/banned visibility.
- [ ] Wiring одним коммитом.

### M2-D. Навигация/действия
- [ ] Оставить Activity как coordinator; вынести только чистые решения "можно открыть / показать баннер / показать deleted toast".
- [ ] Не менять Intent-контракты.

**Критерий M2:** Activity тоньше по логике решений, UI-поведение прежнее.

---

## 6. M3 — MessageAdapter (5558 LOC) безопасный разбор

### M3-A. Карта и инварианты
- [ ] Зафиксировать инварианты: stable IDs/diff, bind не падает, retry/decrypt callbacks работают, bot-preview не ломает скролл.
- [ ] Составить список секций bind (text/media/poll/bot/buttons/reactions/status).

### M3-B. Preview/format mappers (pure)
- [ ] Вынести `MessagePreviewMapper` (Kotlin) для preview-текста (бот/системные/медиа/пустые).
- [ ] Вынести `MessageStatusUiMapper` (статус/время/ошибки/retry видимость).
- [ ] JVM tests на основные кейсы.

### M3-C. UiModel
- [ ] Ввести `MessageRowUiModel` только для одной секции (например status+preview).
- [ ] Подключить в одном bind-пути.
- [ ] Не трогать media/poll/reactions одновременно.

### M3-D. ViewHolder/Binder дробление
- [ ] Выделить binder по одному типу сообщений за коммит.
- [ ] После каждого binder — CI + smoke checklist.

**Критерий M3:** bind-ветки проще, маппинг тестируемый, регрессий в retry/preview нет.

---

## 7. M4 — ChatKitChatActivity (6317 LOC) безопасный разбор

### M4-A. Подготовка (без рефактора)
- [ ] Smoke checklist: открыть чат, отправить текст, retry failed, decrypt retry, media attach, edit, reply, забаненная комната, bot preview.
- [ ] Карта side-effects: XMPP send, storage, UI state, permissions, media picker.

### M4-B. Малые выносы
- [ ] Вынести pure mapper состояния composer/send/retry (без Android вызовов).
- [ ] Вынести pure mapper ошибок отправки/дешифровки в UI state.
- [ ] Вынести helper форматирования/валидации ввода (pure).

### M4-C. Оркестрация по одной фиче
- [ ] Send/retry flow -> отдельный coordinator (1 фича).
- [ ] OMEMO/decrypt retry UI state -> отдельный coordinator.
- [ ] Media attach -> отдельный coordinator.
- [ ] Каждый шаг отдельно + CI + smoke.

### M4-D. Ограничения
- [ ] Не смешивать send/media/OMEMO/call/background sync в одном коммите.
- [ ] Не менять контракты Intent/Bundle/Result codes.

**Критерий M4:** Activity остаётся coordinator’ом, но решения/маппинг вынесены и тестируемы.

---

## 8. Таблица прогресса (заполнять по факту)

| Дата | Срез | Файлы | Что вынесено | Тесты/CI | Риск | Статус |
|---|---|---|---|---|---|---|
| 2026-12-21 | M1/P2-X6 | PresenceRosterHelper + XmppManager | status mapping | JVM test + CI ✅ | низкий | done |
| 2026-12-21 | M1/P2-X5 | MamCursorPolicy + XmppManager | MAM policy wiring | JVM tests + CI ✅ | низкий | done |
| 2026-12-21 | M1/P2-X6 | PresenceFriendFlow + XmppManager | friend-flow decision | JVM tests + CI ✅ | средний | done |
|  |  |  |  |  |  |  |

## 9. Чеклист готовности каждого среза (DoD)

- [ ] Поведение не изменилось (или расхождение задокументировано).
- [ ] Есть characterization/unit test.
- [ ] `python3 scripts/check_ignored_throwables.py` проходит.
- [ ] CI зелёный (ссылка на run).
- [ ] `docs/AGENT_CODEMAP.md` обновлён.
- [ ] Если вынесен новый seam — обновлён `docs/REFACTORING_PLAN.md`.
- [ ] Краткий отчёт: что вынесено, что не тронуто, риск.

## 10. Ближайшие 5 срезов (рекомендуемый порядок)

- [ ] **S1 (M1-B):** pure helper "apply MAM result decision" (без prefs IO) + tests.
- [ ] **S2 (M2-B):** `ChatListRowUiModel` + mapper для deleted/banned/archive preview + tests.
- [ ] **S3 (M3-B):** `MessagePreviewMapper` (bot/system/media placeholder) + tests.
- [ ] **S4 (M1-C):** roster/friend pure decision mapper + tests (без side-effects).
- [ ] **S5 (M4-B):** pure mapper для retry/decrypt UI-state в MessageAdapter/ChatKit (без orchestration).

## 11. Что считать успехом

- [ ] Монолиты уменьшаются по ответственности, а не только по LOC.
- [ ] Критичная логика покрыта JVM tests.
- [ ] CI стабильно зелёный на main.
- [ ] Новые изменения в чатах/XMPP делаются через маленькие seam’ы, а не правкой 5k+ класса целиком.
