# Handoff — Refactoring plan (2026-12-21)

## Цель
Behavior-preserving рефакторинг по `docs/REFACTORING_PLAN.md` (фазы 0–5), без локальных APK-сборок (только GitHub Actions).

## Текущее состояние (origin/main)
- Последние релевантные коммиты: `2be3df4a` (P2-X4 invitation registry), `8d63863f` (revert failed RoomEventAction extraction), `27c9da76` (docs/codemap), `a41f5b79` (P2-X4 core registry), `fb5875ee` (RoomEventParser), `a237bb59` (P2-X1 map/tests).
- CI: `8d63863f` success; `2be3df4a` был in_progress при последней проверке (GitHub API rate-limit помешал финальному poll). Проверить: https://github.com/HakunaMaruna/hydra-mobile-app/actions

## Что сделано
- Фаза 0 (срез): аудит, карта, ответственность XmppManager, P0/P1/P2 таблица.
  - `docs/REFACTORING_AUDIT_PHASE0.md`
  - `docs/XMPP_MANAGER_RESPONSIBILITIES.md`
  - `docs/AGENT_CODEMAP.md`
- P2-X1 ✅: карта ответственностей XmppManager.
- P2-X2 🟡:
  - `XmppManagerListenerContractTest.java` (structural reflection contract).
  - `util/RoomEventParser.kt` + `RoomEventParserTest.java` (JVM contract, behavior-preserving) — зелёный.
  - Попытка `RoomEventAction` extraction откачена после 2 red CI (Run unit tests, логи недоступны) — зафиксировано в плане.
- P2-X4 🟡:
  - `XmppListenerRegistry.kt`: `attachCoreListeners` + `attachInvitationListener` (порядок/guard сохранены).
  - `ConnectionManager.attachMessageListener()` делегирует в registry.
  - Осталось: reconnect/ConnectionListener lifecycle.

## Не трогать (чужие dirty changes в рабочем дереве)
- `.agent-smith/*`
- `app/src/main/java/com/haligali/messenger/miniapp/MiniAppHost.kt` (локальная незакоммиченная правка другой сессии)
- ранее встречались dirty UI-файлы (`ChatsActivity/ChatKitChatActivity/MessageAdapter/BotPreviewViewHolder/Conversation*/item_message.xml/strings.xml`) — перед работой проверить `git status`.

## Следующие безопасные шаги
1. Подтвердить CI для `2be3df4a`; если red — фикс по логам (макс 3 цикла), иначе продолжать.
2. P2-X4 остаток: аккуратно вынести reconnect/ConnectionListener wiring/state (без изменения singleflight/conflict-loop поведения).
3. P2-X3: карта/characterization `ConnectionManager` reconnect/backoff, затем маленькое выделение адаптера.
4. P2-X2: characterization reconnect/MAM/presence order (fake/mock seam), затем вернуться к RoomEventAction с воспроизводимой причиной падения.
5. Дальше по `REFACTORING_PLAN.md`: P2-X5/X6/X7, затем P2-C/M/L.

## Блокеры
- 3.3.* Espresso — нужен эмулятор/устройство.
- 4.3.2-4.3.4 FCM — Firebase проект/`google-services.json`/server key.
- 11.2.1 staging integration — CI secrets/доступ.
- Нет Android SDK локально; любые сборки/тесты Android — через GitHub Actions.
