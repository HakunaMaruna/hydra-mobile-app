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

## 2026-12-23 — Главный экран (вкладка «Чаты»): reorder виджетов + бейдж непрочитанных

Проверка на эмуляторе `hydra-light-1` (API 30 x86_64, 1080×1920, density 420), APK из GitHub Actions (run 1792, артефакт `hydra-apks-1792`), аккаунт `emu_smoke_1713@localhost`, темы Noir и светлая.

### Бейдж непрочитанных на иконке «Чаты»
- Подложка — акцент темы `hg_primary`, текст — `hg_on_primary`; форма pill (radius 10dp), `minWidth/minHeight 20dp`.
- Попиксельно с скриншотов: Noir `#5ED98A` / текст `#0C1A12` (контраст ≈10:1); светлая `#20A56A` / текст `#07130D` (контраст ≈6:1).
- Кейс «99+» (>99): капсула ≈35×20 dp; при `fontScale 130%` — ≈38×20 dp, текст «99+» не обрезается и не разъезжается.
- Mention-бейдж и другие бейджи не затронуты.

### Виджеты мини-приложений: reorder + сохранение
- Long-press → режим правки (крестики удаления) + тактильный отклик; drag по горизонтали меняет порядок, соседи плавно сдвигаются (index-based модель).
- Свайп в обычном режиме = скролл (edit-mode не включается); тап по виджету открывает мини-приложение.
- Проверка на устройстве (`/tmp/opencode/verify_widgets2.py`): `prefs=None/UI=weather,currency` → long-press+drag → `prefs=currency,weather` (pixel diff ≈14.7k) → холодный старт → `UI=currency,weather` (совпал с prefs). `FATAL/AndroidRuntime/StackOverflow/ANR` = 0.

### Исправлен сопутствующий баг (scoped-fix)
- `XmppManager.ownBareJid()` до завершения логина возвращал `"null@domain"` (поле `username` ещё `null`) → per-user `SharedPreferences` (порядок виджетов) на холодном старте читались из файла `miniapp_widgets_null.xml`, и сохранённый порядок игнорировался. Теперь fallback берёт сохранённый аккаунт из `haligali_prefs`. Подтверждено на устройстве (выше).

## Ограничения / что не подтверждено

- Процент покрытия (line/branch) **не измерялся** в этом проходе и не заявляется.
- Полный прогон Gradle/CI в этом чате не запускался (и APK локально не собирался).
- 2026-12-22 (VPS `hydra-light-1`, API 30 x86_64, 1 эмулятор, build-1713 x86_64): install+launch+login+Favorites smoke пройден (аккаунт `emu_smoke_1713@localhost`); без `FATAL/AndroidRuntime/ANR`.
- 2026-12-22 (build-1720, hydra-light-1, x86_64): login `AssertionError` в повторной сессии не воспроизводится; чистый login и авто-логин (повторный запуск с сохранённым аккаунтом) проходят, `AssertionError` в логах отсутствует. Диагностический лог добавлен (`describe()` включает root cause и верхний фрейм; `DiagLog.e` логирует полный stack trace).
- 3.3.3 (private bot fail-closed) подтверждён server+code: `echo_bot` (`public=false`) не в `/api/public/bots`, карточка/аватар -> `HTTP 404 {"error":"not_found"}`; клиент `BotPreviewLoader/BotPreviewViewHolder` fail-closed.
- 3.3.1 server fixture подтверждён: `create_room/destroy_room emu_smoke_room_1713` на msc работает (комната исчезает). UI-подтверждение не завершено (fixture-комната не в списке каталога без join; каталог каналов открыт на эмуляторе).
- 3.3.2 код-путь подтверждён (EntityLinks/MessageAdapter/BotPreviewLoader fallback). UI-подтверждение не завершено (превью бота не проверено на эмуляторе).
- Espresso/UI instrumentation тестов в репозитории нет.

## Следующие шаги (безопасные)

1. Закрыть 11.4.1: добавить генерацию/публикацию JaCoCo XML/HTML артефакта в CI.
2. Добавить nightly/staging прогон integration-like тестов на живом стенде (11.2.1).
3. Отдельно завести instrumentation job для Espresso (3.3.x).
