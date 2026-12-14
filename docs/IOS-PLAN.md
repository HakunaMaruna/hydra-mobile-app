# Hydra iOS — подробный план реализации

> Цель: сделать нативное iOS-приложение (Swift/SwiftUI), совместимое с текущим сервером/протоколом Hydra (XMPP + OMEMO + media API), чтобы его можно было реализовать по этапам.

## 0) Исходное состояние (что уже есть)

- Android-клиент: Java, Android SDK, Room, Smack, OMEMO (Signal store), собственный media upload/download.
- Сервер: ejabberd (XMPP, MAM, MUC, OMEMO), media-сервис (`/upload`, `/files/<id>`), admin/landing на Caddy.
- Текущий media-протокол: клиент шифрует файл локально (AES-GCM), загружает ciphertext на media endpoint, в сообщение кладёт JSON payload `HGMEDIA1:{...}` с `url/key/mime/name/kind/...`.
- Ограничения: E2EE (сервер не читает сообщения), один аккаунт/одно устройство как текущая модель (позже multi-device), медиа-сервис простой.

## 1) Стратегия

**Рекомендуемый путь:** нативный iOS-клиент (SwiftUI + Swift Package Manager), отдельный репозиторий или папка `ios/` в монорепо, **без портирования Android-кода 1:1**.

Причины:
- нативный UX/пуши/фоновые ограничения iOS;
- проще корректно сделать APNs, Keychain, iCloud backup, Share/Files;
- серверный протокол уже общий (XMPP/HTTP), его нужно переиспользовать.

Альтернатива (позже): вынести общий протокол в спецификацию/KMP, но для MVP не блокировать.

## 2) Целевая архитектура iOS

### Стек
- Язык: Swift 5.10+
- UI: SwiftUI
- Минимум iOS: 16+ (можно 17+ если нужен упрощённый SwiftUI)
- Сборка: Xcode + SPM
- Архитектура: MVVM + сервисы (Clean-ish, без overengineering)
- Хранение: GRDB/SQLite или CoreData (рекоменд. GRDB для контроля схемы)
- Секреты/ключи: Keychain
- Сеть: URLSession (HTTP), XMPP библиотека (см. ниже)
- Логи: OSLog

### Модули
- `App` — entry, навигация, DI.
- `CoreModels` — Message/Chat/User/Attachment/MediaPayload.
- `XMPPClient` — подключение, auth, presence, MAM, MUC, отправка/приём.
- `Crypto/OMEMO` — OMEMO ключи/сессии/шифрование.
- `MediaService` — encrypt/upload/download/decrypt, cache.
- `Storage` — БД, миграции, DAO.
- `Features` — Auth, Chats, Chat, Profile, Settings, Backup.
- `Push` — APNs регистрация/обработка.

## 3) Совместимость протоколов (обязательно)

Перед кодом зафиксировать спецификацию совместимости с Android:

### XMPP
- Сервер/домен/порт (сейчас XMPP domain `localhost`, host/IP серверный; вынести в конфиг).
- Авторизация (JID/пароль).
- Ресурс устройства (уникальный per-install).
- MAM: формат запросов, пагинация, dedupe по stanza-id/origin-id.
- MUC: join/leave, роли, история, subject/config.
- Presence/receipts/typing (если используется).

### Сообщения
- Формат текстового сообщения.
- Формат медиа: `HGMEDIA1:<json>`.
- Поля: `v, kind, url, key, mime, name, dur, wave, caption`.
- Совместимость с Android `MediaStore`.

### Медиа
- Upload: POST ciphertext bytes на `/upload` (тот же endpoint/контракт).
- Download: GET `/files/<id>`.
- Шифрование: AES-GCM, ключ per-file, key в base64 в сообщении.
- MIME/имена файлов/лимиты.

### OMEMO
- Версия OMEMO (совместимая с ejabberd/Smack на сервере).
- Хранение identity/prekeys/sessions.
- Trust model (сейчас demo trust-all на Android — для iOS зафиксировать такое же поведение MVP или улучшить).
- Обработка устройств/ключей, decryption failure UX.

## 4) MVP (первый релиз iOS)

### MVP-1: Каркас + Auth
- Проект Xcode, SwiftUI, конфиги (dev/prod).
- Экран входа (JID/логин + пароль + сервер).
- Сохранение сессии в Keychain.
- Подключение к XMPP, reconnect.
- Базовый лог/диагностика.

**Готово когда:** пользователь логинится и держит соединение.

### MVP-2: Чаты и сообщения (текст)
- Список чатов (локальная БД).
- Экран чата, отправка/получение текста.
- MAM sync (история при входе/открытии).
- Дедупликация сообщений.
- Статусы доставки/ошибки (минимум локальные).

**Готово когда:** два клиента (Android+iOS) обмениваются текстом, история подгружается.

### MVP-3: OMEMO
- Генерация/хранение OMEMO identity.
- Шифрование/дешифрование 1:1.
- Совместимость с Android (критичный тест).
- Обработка ошибок "не удалось расшифровать" с понятным UI.

**Готово когда:** Android <-> iOS E2EE работает в обе стороны.

### MVP-4: Медиа
- Picker фото/видео/файл.
- Сжатие изображений (как Android).
- Encrypt + upload + отправка `HGMEDIA1`.
- Download + decrypt + cache + preview.
- Прогресс загрузки/скачивания.

**Готово когда:** фото/файл/голос проходят Android <-> iOS.

### MVP-5: Профиль/настройки/бэкап
- Профиль пользователя.
- Настройки.
- Резервная копия (iCloud Drive / Files): зашифрованный `.hgbak` совместимый по смыслу с Android (ключи OMEMO + локальная БД + prefs/профиль).
- Restore flow.

**Готово когда:** перенос на новый iPhone восстанавливает историю/ключи.

## 5) Пуш-уведомления (iOS-специфика)

Это отдельный обязательный трек (на iOS фоновые сокеты ограничены).

### Варианты
- **APNs через push-сервис** (рекомендуемо): сервер/ejabberd модуль отправляет push-токен события в APNs.
- Fallback: только foreground уведомления (не для прод).

### Что нужно
- Apple Developer аккаунт, App ID, Push capability.
- APNs key/cert (в секретах, не в репо).
- XMPP push integration (XEP-0357 / модуль ejabberd push) или свой push-gateway.
- Токен устройства регистрируется на сервере.
- Обработка silent/payload push -> локальное уведомление (без раскрытия E2EE текста на сервере; показывать "Новое сообщение" или расшифровывать локально по возможности).

## 6) Backup/iCloud (детально)

- Формат: зашифрованный контейнер (`.hgbak`/v2), пароль пользователя, KDF + AES-GCM.
- Содержимое: OMEMO store, локальная БД, настройки/избранное, профиль.
- Хранение: iCloud Drive (Files) + локальный экспорт.
- Шифрование до загрузки в iCloud.
- Совместимость с Android форматом — определить версионированную спецификацию:
  - v1 Android (текущий планируемый) / v2 cross-platform.
  - Мигратор/импортер версий.

## 7) Безопасность

- Keychain для паролей/токенов/ключевого материала.
- ATS/TLS: HTTPS для media/admin; WSS/TLS для XMPP (по возможности).
- Не логировать plaintext сообщений/ключей/паролей.
- Очистка чувствительных данных из памяти где возможно.
- Сертификаты/пиннинг (опционально, после MVP).
- Защита от утечки backup-пароля (KDF сильный, rate-limit UI).

## 8) CI/CD и релиз

### CI
- GitHub Actions/Xcode Cloud:
  - build + unit tests
  - SwiftLint/format (опционально)
  - TestFlight upload по тегу

### Секреты
- Apple signing cert/profile, APNs key, API keys — только в CI secrets.
- Не коммитить provisioning/certs/keys.

### Релиз
- TestFlight внутренняя группа
- TestFlight внешняя
- App Store

## 9) Тест-план

### Автотесты
- Unit: MediaPayload parse/serialize, crypto container, DB migrations.
- Integration: XMPP mock server, MAM dedupe, media encrypt/decrypt.

### Ручные сценарии (обязательно)
- Android -> iOS: текст, фото, файл, голос.
- iOS -> Android: то же.
- История/MAM после переустановки.
- Неверный пароль backup restore (данные не повреждаются).
- Restore backup на новом iPhone.
- Плохая сеть/обрыв/реконнект.
- Push в фоне/убитое приложение.

## 10) Риски и решения

- **OMEMO совместимость iOS/Android/Smack** — высокий риск. Сперва прототип совместимости (MVP-3).
- **APNs для XMPP** — требует серверной доработки (push gateway/XEP-0357).
- **Фоновые ограничения iOS** — нельзя держать постоянный сокет как Android service.
- **Разный формат backup Android/iOS** — ввести versioned cross-platform spec.
- **Медиа endpoint сейчас HTTP/IP** — для iOS/ATS лучше HTTPS-домен.

## 11) Команда/порядок работ (практично)

1. Архитектор/lead: зафиксировать протокол совместимости (1-2 дня).
2. iOS dev: каркас + Auth + Chats.
3. iOS+backend: OMEMO совместимость прототип.
4. iOS: Media + профиль.
5. Backend: push gateway/APNs.
6. QA: матрица Android/iOS.
7. TestFlight.

## 12) Definition of Done (iOS MVP)

- Логин/релогин стабилен.
- Текст Android<->iOS работает.
- OMEMO Android<->iOS работает.
- Фото/файл Android<->iOS работает.
- MAM история корректна без дублей.
- Backup restore на новом iPhone работает.
- Push уведомления приходят (минимум "Новое сообщение").
- Краши/утечки ключей в логах отсутствуют.

## 13) Ближайшие задачи (первый спринт)

- [ ] Создать `ios/` проект (SwiftUI, SPM).
- [ ] Описать конфиг окружения (host/domain/media URL).
- [ ] Поднять XMPP connect/login.
- [ ] Сделать локальную БД сообщений.
- [ ] Реализовать отправку/приём текста.
- [ ] Проверить совместимость с Android аккаунтом.
- [ ] Зафиксировать прототип OMEMO совместимости.
