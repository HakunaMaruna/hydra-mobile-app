# Hydra (Android) — обзор безопасности, 27.12.2026

Ветка: `main` (origin/main `f0cab6f1`), срез от 26.12.2026.
Метод: статический разбор исходников (206 Java/Kotlin файлов приложения, манифест, ресурсы, Gradle).
Сборка, линт и динамические проверки не выполнялись — выводы только по коду.

## Сводка

| # | Находка | Уровень | Файл |
|---|---------|---------|------|
| 1 | Debug-keystore с закоммиченным паролем | Высокий | `app/build.gradle:70-72`, `keystore/haligali-debug.jks` |
| 2 | Самописное E2EE: нет forward secrecy, фиксированные HKDF salt/info, откат на legacy SHA-256 | Высокий | `util/Crypto.java` |
| 3 | JS-мост мини-приложений `Hydra`: часть методов без проверки origin | Высокий | `miniapp/WebMiniApp.kt`, `miniapp/WebWidgetView.kt` |
| 4 | Локальные данные не шифруются: SQLite, SharedPreferences, кэш медиа | Средний | `db/AppDatabase.java`, `util/MediaStore.java` |
| 5 | Нет `FLAG_SECURE` на экранах переписки | Средний | все Activity чатов |
| 6 | Экспортированные компоненты: `ChatsActivity` (hydra://), `ShareActivity`, `LoginActivity` | Средний | `AndroidManifest.xml` |
| 7 | Диагностический лог хранит peer-идентификаторы | Низкий | `util/DiagLog.java` |
| 8 | Публичный ключ контакта принимается без валидации кривой | Низкий | `util/Crypto.java:184` |

Положительно: `allowBackup=false`, `usesCleartextTraffic=false`, `network_security_config`; `SecretBox` шифрует пароль XMPP и приватный ключ через AndroidKeyStore (AES-256-GCM); `HtmlSanitizer` — строгий allowlist; `FileProvider` ограничен подкаталогами; `DiagLog` во внутренней памяти; OMEMO TOFU-доверие с блокировкой untrusted.

## 1. Debug-keystore и пароль в репозитории (высокий)

`app/build.gradle:70-72`: `storePassword debugPass ?: "haligali"`, `keyPassword debugKeyPass ?: "haligali"`. Файл `keystore/haligali-debug.jks` закоммичен. Любой может подписать APK тем же ключом, что и тестовые сборки (alice, bob, hydraBeta). Если релизный флеввор не получает `HG_KEYSTORE`/`HG_*`, release подписывается этим debug-ключом (в `release-hydra.yml` это помечено как audit #5, но фолбэк живёт).

Рекомендация: удалить keystore и пароль из репозитория; генерировать debug-ключ локально; в release — падать при отсутствии `HG_KEYSTORE`, а не откатываться на debug.

## 2. Криптография сообщений (высокий)

`util/Crypto.java` — самописная схема `HGENC1`:
- ECDH P-256 на статической долговременной паре → нет forward secrecy;
- HKDF-SHA256 с фиксированными `HKDF_SALT = "Hydra/ECDH-HKDF/v1"` и `HKDF_INFO = "Hydra/ECDH/fallback"` (~248-249);
- `decryptFrom` пробует HKDF-ключ, затем legacy `SHA-256(ECDH)` — откат на слабый ключ;
- собственные `scalarMultiply`/`ecAdd` на BigInteger (118-160) — не constant-time;
- `parsePublicKey` (184) — без проверки, что точка лежит на P-256 (invalid-curve).

Код помечен в javadoc как "demo-grade, NOT XEP-0384 OMEMO". Для продукта нужен Smack OMEMO (Double Ratchet, X3DH, верификация устройств). Минимум — убрать legacy-fallback, per-pair salt/ротация, валидация точки.

## 3. JS-мост мини-приложений (высокий)

`miniapp/WebMiniApp.kt`: `webView.addJavascriptInterface(bridge, "Hydra")`. Часть методов закрыта `isTrustedOrigin()` (`getUserId`, `getVpnStatus`), но `rateApp`, `reviewApp`, `getInstalledState`, `setWidgetData`/`getWidgetData`, `themeParams`, `initDataUnsafe` — без проверки origin. `WebWidgetView.kt:69` добавляет тот же мост; `shouldOverrideUrlLoading` возвращает true, но страница грузится с произвольного `widget.url`.

Рекомендация: проверять origin во всех `@JavascriptInterface`-методах; `setAllowFileAccess(false)`, `setAllowContentAccess(false)` в WebMiniApp; запретить `file://`/`content://`.

## 4. Данные на устройстве (средний)

- SQLite (`db/AppDatabase.java`) без шифрования (SQLCipher не подключён): тексты, имена, превью.
- `SharedPreferences` `haligali_prefs`, `haligali_keys` — открытые XML (секреты through SecretBox — ок).
- `MediaStore` кладёт расшифрованные медиа в `cacheDir/media` и временный `upload_plain_<ts>.bin`.
- `network_security_config.xml` — без явных trust-anchors и pinning.

Рекомендация: SQLCipher/шифрование полей; шифровать и чистить кэш расшифрованных медиа; pinning для своих доменов.

## 5. Скриншоты и недавние приложения (средний)

`FLAG_SECURE` не выставляется нигде. На Android 13+ снимок экрана виден в переключателе приложений. Рекомендация: `getWindow().setFlags(FLAG_SECURE, FLAG_SECURE)` в `ChatKitChatActivity`, `ChatActivity`, `ChannelCommentsActivity`, `CallActivity`, просмотрщиках медиа и QR.

## 6. Экспортированные компоненты (средний)

`AndroidManifest.xml`: `ChatsActivity` — `exported=true`, `hydra://` (`autoVerify=false`) и https-хосты; любое приложение может открыть диплинк. `ShareActivity` — `exported=true` (SEND/SEND_MULTIPLE `*/*`). `LoginActivity` — лаунчер. `BootReceiver` — с `RECEIVE_BOOT_COMPLETED`. Рекомендация: валидировать схему/хост и параметры диплинков, ограничить размер/MIME для ShareActivity.

## 7. Диагностический лог (низкий)

`DiagLog` пишет в `filesDir/logs/hydra.log` (до 2 МБ), содержит peer JID и id сообщений (без текстов). Рекомендация: не логировать идентификаторы в релизе, чистить при logout.

## 8. Прочее

- `ArticleEditorActivity`: WebView с JS и мостом `AndroidEditor`, локальный `EDITOR_URL` — убедиться, что в него не попадает несанированный контент.
- `HtmlSanitizer` (allowlist, DROP_CONTENT_TAGS, лимит 512 КБ) — замечаний нет.
- `SecretBox` (AndroidKeyStore, AES-256-GCM, fail-closed) — замечаний нет.
- `file_paths.xml` — корни ограничены подкаталогами — ок.

## Приоритеты

1. Убрать debug-keystore/пароль из репозитория и запретить фолбэк release-подписи.
2. Закрыть JS-мост мини-приложений проверкой origin во всех методах.
3. Перейти на OMEMO или устранить legacy-fallback и фиксированные соли.
4. Шифрование локальной БД и кэша медиа, `FLAG_SECURE`.
5. Ужесточить диплинки и ShareActivity.

---
Отчёт подготовлен статическим анализом; исправлений в код не вносилось.
