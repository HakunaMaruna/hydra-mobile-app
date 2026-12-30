# OMEMO: причина сбоев и исправление (раздел 1.1)

Статус: **исправлено в коде** (раздел 1 плана). Документ фиксирует причину, принятое решение и границы того, что сделано.

## Симптом

Входящие сообщения периодически не расшифровывались с ошибкой:

```
CryptoFailedException: Transported key could not be decrypted, since no suitable message key was provided.
```

В логах это выглядело как «отправитель не адресовал наше устройство», хотя то же сообщение содержало `device id` получателя в списке адресатов.

## Причина (подтверждённая)

Ключ OMEMO-сообщения одноразовый: один ciphertext можно расшифровать ровно один раз. Один и тот же stanza в Hydra доходил до приложения больше одного раза:

- живая доставка и carbon copy;
- replay из MAM для уже прочитанного сообщения;
- гонка между собственным OMEMO-listener Smack и fallback-обработчиком приложения.

Сценарий поломки:

1. Первый обработчик успешно расшифровывает stanza и (внутри Smack/OMEMO) одноразовый ключ сгорает.
2. Второй обработчик пытается расшифровать тот же stanza повторно.
3. Повторная попытка падает с `CryptoFailedException` («no suitable message key»).
4. Ошибка раньше глушилась (`catch (Throwable ignored)`), а пользователь видел «не удалось расшифровать» / BAD_DECRYPT.

Важно: это не была потеря prekeys/identity key и не «сломанная сессия отправителя» как первопричина. Пересборка сессий в таком случае разрушительна (ломает рабочие сессии) и была убрана.

## Что сделано

### 1.1.4 Логирование вместо глушения
- Ошибки расшифровки логируются со stacktrace (`DiagLog`/`OmemoDiag`), без `catch (Throwable ignored)` на критическом пути.

### 1.1.5 Запрос свежих device lists (без пересборки сессий)
- При сбое делается троттлируемый запрос свежих device lists (`requestFreshDeviceLists`, троттлинг 60 с), чтобы подтянуть новые устройства/состояние.
- Автоматическая «пересборка сессии» удалена как разрушительное действие.

### 1.1.1–1.1.3 Ledger одноразовой расшифровки

Добавлен `com.haligali.messenger.util.OmemoDecryptLedger` (чистая Java, unit-тестируемый):

- `begin(key)` — claim: только один поток/путь может расшифровывать конкретный stanza.
- `endDelivered(key)` — расшифровка успешна, plaintext отдан приложению (запоминаем).
- `endConsumed(key)` — расшифровано, но намеренно не показано (key transport / trust / служебное).
- `endFailed(key)` — расшифровка не удалась; ключ не помечается как потраченный, stanza остаётся retryable (это позволяет «вылечить» сообщение после ремонта сессии/ключей).
- `outcome(key)` — что произошло с предыдущей попыткой.

Ключ ledger: `senderBare|stanzaId` (lowercase sender). Если id/sender нет — ledger не блокирует сообщение (`begin(null)` = разрешить), чтобы не терять сообщения.

`OmemoSupport` использует ledger во всех путях расшифровки; повторная попытка для уже расшифрованного stanza не выполняется и не репортится как ошибка.

### 1.1.6 / 1.1.7 Тесты

- `OmemoDecryptLedgerTest` — claim/повтор/ошибка/retry/outcome.
- `OmemoDiagTest` — диагностика.
- `CryptoTwoDeviceTest` (11 тестов) — реальный `Crypto` на JVM, эмуляция доставки на два устройства через ledger (повторная доставка не ломает plaintext и не даёт ложный decrypt-fail).

Для JVM-тестов `Crypto` переведён на `java.util.Base64` (minSdk 26 позволяет).

## Что сознательно не делалось

- **Не** пересобирать OMEMO-сессии автоматически на каждый decrypt-fail.
- **Не** кэшировать ошибки как «потраченный ключ» — ошибка должна оставлять шанс на retry.
- **Не** менять формат хранения/протокол OMEMO.

## Ограничения / остаточный риск

- Если stanza не имеет стабильного id, ledger не может дедуплицировать её (безопасный fallback — не терять сообщение).
- Реальный wire-level интеграционный тест с двумя живыми XMPP-аккаунтами/OMEMO-стеками не автоматизирован в CI; покрытие — JVM-тесты логики + ручная проверка на устройствах.
- Ошибки, не связанные с повторной расшифровкой (реально отсутствующий ключ, повреждённый payload, несовместимое устройство), по-прежнему будут видны в логах — и это правильно.

## Дополнение 25.12.2026: почему OMEMO перестал отправляться

- `OmemoMessage.Sent.isMissingRecipients()` в Smack 4.5 означает «пропущено хотя бы одно устройство получателя», а не «нет получателей». В PEP-списках накопились старые device id от переустановок; любой пропуск (read-only/недоступный bundle) отменял весь OMEMO-отправку и уводил чат в HGENC1 навсегда.
- Теперь `OmemoSupport.hasUsableRecipients()` логирует причину по каждому пропущенному устройству и отменяет отправку только если пропущены все устройства либо среди них есть untrusted/changed identity. Один мёртвый старый device больше не блокирует OMEMO.
- `OmemoSupport.isAvailable()` повторяет инициализацию, если она ещё не завершилась/упала; условие выбора OMEMO в `XmppManager.sendMessage` больше не читает `available` напрямую (раньше short-circuit не давал выполнить retry).
- `HGKEY1`-пинг-понг остановлен: ответ на unchanged key отправляется только если наше предыдущее сообщение этому пиру не было ответом; обычное проактивное объявление ключа троттлится 10 минутами. Раньше обе стороны отвечали каждые 10 секунд, забивая архив и MAM.
- Ошибка доставки (`<message type='error'>`) теперь помечает локальное исходящее сообщение как failed (`status=-1`, «!»), а не оставляет вечную «✓».
- Unit-тест: `OmemoSendPolicyTest`.

## Связанные файлы

- `app/src/main/java/com/haligali/messenger/util/OmemoSupport.java`
- `app/src/main/java/com/haligali/messenger/util/OmemoDecryptLedger.java`
- `app/src/main/java/com/haligali/messenger/util/OmemoDiag.java`
- `app/src/main/java/com/haligali/messenger/util/Crypto.java`
- `app/src/test/java/com/haligali/messenger/util/OmemoDecryptLedgerTest.java`
- `app/src/test/java/com/haligali/messenger/util/CryptoTwoDeviceTest.java`
- `app/src/test/java/com/haligali/messenger/util/OmemoDiagTest.java`
- `docs/REMEDIATION_PLAN.md` (раздел 1.1)

## Дополнение 25.12.2026 (2): stale device без bundle — `UndecidedOmemoIdentityException`

- В PEP-списках бывают device id без bundle-ноды (у bob: `1533751420`, `1028667945`). Smack при `encrypt()` пытается скачать их bundle, молча пропускает ошибку, а затем `getFingerprint()` не находит identity key и бросает `UndecidedOmemoIdentityException` **до** создания `OmemoMessage.Sent`.
- Поэтому `hasUsableRecipients()`/`skippedDevices` не помогали: OMEMO падал целиком в обоих направлениях (у bob — из-за собственных stale-устройств) и уходил в HGENC1.
- Теперь `OmemoSupport.encryptPruningStale()` ловит `UndecidedOmemoIdentityException`, проверяет, что у устройства реально нет identity key (`store.loadOmemoIdentityKey(...) == null`), переводит только такие device id в inactive в локальном кэше и повторяет `encrypt()` (до 4 попыток). Устройства с реальным identity key/untrusted остаются fail-closed.
- `pruneKnownStale()` не даёт PEP-refresh'у вернуть недавно мёртвые device id в active (TTL 10 минут).
- Для direct-чата добавлена проверка `hasIntendedRecipient()`: среди intended-устройств должно быть хотя бы одно устройство самого peer, иначе OMEMO не отправляется (после prune можно было бы зашифровать только для своих других устройств).
- `smack-omemo-signal` объявляет libsignal только в runtime-scope; добавлена явная зависимость `org.whispersystems:signal-protocol-java:2.8.1` для компиляции вызова `loadOmemoIdentityKey()`.
- Unit-тест: `OmemoSendPolicyTest.directSendNeedsAtLeastOnePeerDevice`.

## Дополнение 25.12.2026 (3): экран «это устройство» и OTA-зеркала

- `KeyVerificationActivity` показывал «Ключ ещё не готов. Попробуйте позже.» без автообновления: если экран открыли во время reconnect/инициализации OMEMO или публикации bundle, сообщение оставалось до ручного нажатия «Обновить». Теперь экран опрашивает `ownFingerprint()` каждые 1.5 с, пока ключ не станет доступен, и затем сам обновляет список ключей.
- `OmemoSupport.ownFingerprint()` теперь пишет в `DiagLog` причину, по которой ключ временно недоступен (`ownFingerprint unavailable: ...`, с троттлингом раз в 15 с), чтобы отличить офлайн/незавершённую инициализацию от повреждённого ключа.
- Зеркала OTA `backup.h2onetwork.pro` и `hydrachat.online` отставали (1925/1850), поэтому устройства без доступа к GitHub не получали сборку 1926 с prune stale-устройств. Оба зеркала обновлены до 1926, а `sync-updates.py` теперь синхронизирует и `hydrachat.online/updates/latest.json`.

## Дополнение 25.12.2026 (4): повреждённый локальный OMEMO-store

- `FileBasedOmemoStore` Smack пишет файлы ключей не атомарно. Если процесс убили во время генерации ключей, в `<filesDir>/omemo/OMEMO_Store/<jid>/<deviceId>/` остаётся пустой/обрезанный `identityKeyPair` (или каталог без него). `localDeviceIdsOf()` всё равно возвращает этот deviceId, Smack выбирает **наименьший** id, `loadOmemoIdentityKeyPair()` бросает `CorruptedOmemoKeyException`, и `initialize()` падает навсегда: bundle не публикуется, eigene ключ не готов, а PEP-listener продолжает републиковать мёртвый deviceId в devicelist.
- Перед созданием `OmemoManager` (важно: он выбирает deviceId в конструкторе) `OmemoSupport` проверяет все локальные device-каталоги. Каталоги с отсутствующим или повреждённым identity key переименовываются в `<id>.broken-<timestamp>` (данные не удаляются) и фиксируются в `DiagLog`. После этого Smack выбирает здоровый локальный id или генерирует новый и публикует bundle.
- `OMEMO init failed` теперь логирует stack trace; добавлен лог `local OMEMO device ids=[...]` и `init start ...`.
- Unit-тест: `OmemoStoreRepairTest`.

## Дополнение 30.12.2026: старые ключи после обновления (архив HGENC1)

- `ConnectionManager.resetStaleContactKeysOnce()` при первом запуске новой версии удалял все текущие ключи собеседников (`key:<peer>`) без переноса в историю. После обновления архивные сообщения HGENC1 под этими ключами перестали расшифровываться (`AEADBadTagException: BAD_DECRYPT`).
- Теперь одноразовая миграция переносит каждый текущий ключ в `keyhist:<peer>` перед удалением; история хранит до 16 предыдущих ключей (`XmppManager.MAX_CONTACT_KEY_HISTORY`) с дедупликацией.
- Живой сбой расшифровки больше не удаляет текущий ключ собеседника: ключ остаётся (история тоже), запрашивается только повторный обмен ключом.
- Плейсхолдеры расшифровки при прокрутке/открытии чата запускают тихий авто-ретрай (не чаще раза в 30 с на чат), без необходимости нажимать на сообщение.
- Unit-тест: `com.haligali.messenger.KeyHistoryTest`.
