# Handoff — Login `AssertionError` fix (2026-12-22)

## Цель
Устранить блокер login `AssertionError` (build-1713, `hydra-light-1`), блокировавший авторизованные UI-сценарии 3.3.1/3.3.2.

## Текущее состояние (origin/main)
- Последние коммиты: `68e7615` (docs), `4bb4364`, `e22f555` (ratchet), `e11f5d0` (диагностика), `c9400b4`.
- CI: все запуски `build-apk` success (включая `68e7615`).
- APK: release `build-1720` (`app-hydra-beta-1720.apk`, ABI `arm64-v8a/armeabi-v7a/x86_64`).

## Что сделано
- Диагностика (без воспроизведения бага): `XmppManager.describe()` теперь включает root cause и верхний фрейм; catch в `ConnectionManager.connectAndLogin` логирует полный stack trace через `DiagLog.e(tag, msg, Throwable)`.
- Проверка на эмуляторе (build-1720, `hydra-light-1`, API 30 x86_64, `-dns-server 8.8.8.8`):
  - чистый login (LoginActivity, `emu_smoke_1713` / пароль, «Войти») -> ChatsActivity, логи `login start` -> `socket connected` -> `authenticated` -> `login ok`;
  - повторный запуск с сохранённым аккаунтом (авто-логин) тоже завершается `login ok`;
  - `AssertionError` в logcat отсутствует.
- UI: каталог каналов открыт авторизованно (New chat -> Browse channels -> ChannelCatalogActivity, видны публичные комнаты).
- Доки `docs/REMEDIATION_PLAN.md`, `docs/TESTING_REPORT.md` обновлены (login-блокер снят, статусы 3.3.1/3.3.2 скорректированы).

## Не завершено
- Полное UI-подтверждение 3.3.1 (fixture-комната `emu_smoke_room_1713` не в списке каталога без join) и 3.3.2 (превью бота по ссылке в сообщении).

## Блокеры (отложены)
- 4.3.2–4.3.4 FCM (Firebase проект/ключи).
- 11.2.1 (CI staging secrets/env `HG_IT_*`).
- 11.2.3 (branch protection в GitHub UI, нет admin token).
- 11.4.3 (фактический % покрытия — нет доступа к артефактам Actions без auth).

## Следующие шаги
1. Довести UI smoke 3.3.1/3.3.2 на эмуляторе (join fixture-комнаты, ссылка на бота).
2. FCM, 11.2.1, 11.2.3, 11.4.3 по отдельности.
