# Отчёт по тестированию

Дата обновления: 2026-12-21 (W3/T3, docs/report scope)

## Актуальный срез (факты из репозитория)

- JVM-тесты (Android, `app/src/test/java`): **44 Java + 1 Kotlin** файлов.
- Server-admin тесты (`server-admin/tools/test_*.py`): **6** файлов.
- Prod-код (`app/src/main/java`): **190 Java + 33 Kotlin** файлов (включая новые `core/model/*` seam-модели, добавленные в этом проходе).
- `catch (Throwable ignored)` (ratchet): **727** (baseline 727, `scripts/check_ignored_throwables.py`).

## CI / coverage (проверяемо)

- `.github/workflows/build-apk.yml`:
  - запускает `python3 scripts/check_ignored_throwables.py` (ratchet);
  - запускает unit tests: `./gradlew :app:testAliceDebugUnitTest --no-daemon`;
  - собирает debug APK через GitHub Actions (локальные APK-сборки запрещены правилами проекта).
- `app/build.gradle`: для `debug` включён `testCoverageEnabled true` (Jacoco instrumentation hook).
- **JaCoCo (11.4.1, код добавлен в репозитории):** в `app/build.gradle` добавлены задачи `jacocoAliceDebugUnitTestReport` (полный) и `jacocoCriticalCoverageReport` (data/util/MucManager/BotManager/RoomCatalogManager). В `build-apk.yml`/`pr-gate.yml` добавлены шаги генерации и upload artifact `jacoco-coverage-*` (XML+HTML). Фактический % покрытия не снимался локально; брать из CI-артефакта.
- **PR gate (11.2.2):** добавлен `.github/workflows/pr-gate.yml` (`pull_request`) — ratchet + `:app:testAliceDebugUnitTest`.
- **Build APK gate (11.2.3):** `build-apk.yml` убран из `pull_request`, оставлен для push/main + release/publish path.

## Что уже покрыто (по предыдущему срезу + существующим тестам)

### JVM / unit
- Room events / правила свежести: `RoomEventRulesTest` и связанные тесты.
- Bot preview / parsing / cache / rate-limit / fail-closed: `BotPreviewLoaderTest`, `BotPreviewLoaderAdversarialTest`.
- Store/DB/helper логика: `ChatStoreTest`, `RoomEventStoreTest`, `RoomStatusStoreTest`, `AppResultTest` и др.
- MAM/presence/registry/helpers: `MamArchiveHelperTest`, `MamCursorPolicyTest`, `PresenceRosterHelperTest`, `PresenceFriendFlowTest`, `RoomEventParserTest`, `XmppListenerRegistryContractTest`, `ConnectionManagerContractTest`, `XmppClientContractTest`.

### Integration-like (живой сервер, skip если недоступен)
- `RoomDeleteCycleTest.java` — удаление/исчезновение комнаты.
- `RoomBanTest.java` — бан/доступ.
- `RoomLeaveTest.java` — leave/rollback сценарии.
Примечание: эти тесты зависят от живого стенда и в обычном CI могут пропускаться (`Assume`).

### Server-admin
- Пакет `server-admin/tools/test_*.py` (6 файлов) покрывает public rooms/KPI/room-events contract/admin API и др. (запуск: `cd server-admin && PYTHONPATH=. python3 -m unittest discover -s tools -p 'test_*.py'`).

## Ограничения / что не подтверждено

- Процент покрытия (line/branch) **не измерялся** в этом проходе и не заявляется.
- Полный прогон Gradle/CI в этом чате не запускался (и APK локально не собирался).
- Espresso/UI instrumentation (раздел 3.3.1–3.3.3 REMEDIATION_PLAN) остаётся блокером: нужны тестовый аккаунт + серверные данные; Espresso-тестов в репозитории нет.
- 2026-12-22 (VPS `hydra-light-1`, API 30 x86_64, 1 эмулятор): install/launch smoke для `build-1713` (`app-hydra-beta-1713.apk`, ABI включает `x86_64`) пройден — `LoginActivity` стартует, без `FATAL/AndroidRuntime` в logcat. Эмулятор остановлен после проверки.

## Следующие шаги (безопасные)

1. Закрыть 11.4.1: добавить генерацию/публикацию JaCoCo XML/HTML артефакта в CI.
2. Добавить nightly/staging прогон integration-like тестов на живом стенде (11.2.1).
3. Отдельно завести instrumentation job для Espresso (3.3.x).
