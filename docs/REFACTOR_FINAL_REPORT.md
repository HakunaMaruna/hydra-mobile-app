# Refactor Final Report (P5-05)

Дата: 2026-12-21  
Scope этого отчёта: W3/T3 (docs + малые core/model модели). Без выдуманных процентов покрытия и CI-статусов.

## 1) До / После (факты)

| Метрика | До (зафиксировано в `docs/REFACTORING_PLAN.md`, срез 2026-12-21) | После (факт из репозитория на 2026-12-21) | Комментарий |
|---|---:|---:|---|
| Prod Java/Kotlin файлы (`app/src/main/java`) | 190 / 18 | 190 / 33 | +5 Kotlin файлов за счёт `core/model/*` (P3-01 seam). |
| JVM test файлы (`app/src/test/java`) | 35 | 44 Java + 1 Kotlin (45) | Рост по сравнению с ранним срезом; подробный состав в `docs/TESTING_REPORT.md`. |
| `XmppManager.java` (строк) | 7146 | 7133 | Монолит всё ещё большой; изменения были точечными/seam-based. |
| `ChatKitChatActivity.java` (строк) | 6331 | 6300 | Без крупного дробления в этом проходе. |
| `MessageAdapter.java` (строк) | 5523 | 5541 | Без крупного дробления в этом проходе. |
| `ChatsActivity.java` (строк) | 1721 | 1737 | Без крупного дробления в этом проходе. |
| `catch (Throwable ignored)` | 728 (ratchet gate в CI) | 727 (baseline 727, ratchet OK) | Проверено `python3 scripts/check_ignored_throwables.py`. |
| Listener registration вне registry | Часть listeners была размазана (исторически) | Core + invitation + connection listeners регистрируются через `XmppListenerRegistry` (по P2-X4); полный аудит всех listener-точек в этом проходе не выполнялся | Считать "все вынесены" нельзя без отдельного аудита. |

## 2) Что закрыто в этом проходе (T3 scope)

- **P3-01 (частично):** добавлены малые domain/core Kotlin-модели без wiring в legacy:
  - `app/src/main/java/com/haligali/messenger/core/model/ChatIdentity.kt`
  - `app/src/main/java/com/haligali/messenger/core/model/ChatType.kt`
  - `app/src/main/java/com/haligali/messenger/core/model/DeliveryState.kt`
  - `app/src/main/java/com/haligali/messenger/core/model/MessageIdentity.kt`
  - `app/src/main/java/com/haligali/messenger/core/model/MessageState.kt`
- **P4-01:** KDoc добавлен в публичные API новых Kotlin-классов (`core/model/*`).
- **P4-02 (частично):** добавлена секция "Почему" в `docs/ARCHITECTURE.md`; точечные комментарии "почему" в legacy production-коде не добавлялись (ограничение scope + запрет трогать старый код).
- **P4-03:** обновлён `docs/ARCHITECTURE.md` (добавлен core/model seam, секция "Почему", ссылка на финальный отчёт).
- **P4-04:** обновлён `docs/AGENT_CODEMAP.md` (добавлена секция P3-01/P5-05).
- **P5-05:** создан этот отчёт.
- **Testing report обновлён:** `docs/TESTING_REPORT.md` (актуальный срез, без выдуманных процентов покрытия).

## 3) Что не закрыто / не делалось

- **P3-01 мапперы + wiring:** не реализованы (осознанно, чтобы не трогать legacy production-код).
- **P4-02 полностью:** не расставлены точечные "почему"-комментарии в старых Java/Kotlin файлах вокруг MAM/RSM/reconnect/OMEMO/resource conflict.
- **P5-01..P5-04:** characterization/full test expansion/fake client/dead-code cleanup — не в scope T3.
- **REMEDIATION 11.4.1:** JaCoCo XML/HTML отчёт в CI артефакт не подтверждён (в `build-apk.yml` видны tests+ratchet, но не шаг публикации coverage report).
- **Покрытие:** процент не измерялся.

## 4) CI / качество (только подтверждённое)

- GitHub Actions workflow `build-apk.yml` содержит: ratchet на ignored Throwable + запуск `testAliceDebugUnitTest` + сборку debug APK.
- В `app/build.gradle` включён `testCoverageEnabled true` для debug (JaCoCo instrumentation hook).
- Локальные APK/Gradle сборки в этом проходе **не запускались**.

## 5) Риски / следующий безопасный шаг

- Риск: новые `core/model` пока не используются, поэтому ценность проявится только после аккуратного wiring с characterization tests.
- Следующий шаг: маленький маппер/adapter слой (новые Kotlin файлы) + JVM tests на маппинг, без изменения поведения XMPP/Store.
