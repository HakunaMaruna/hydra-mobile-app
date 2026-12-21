# Threat model (краткий обзор) — 11.5.1

Дата: 2026-12-21  
Область: приватные боты/spaces/room events, метаданные и логи.

## Активы

- Сообщения 1:1 и групп (E2E OMEMO где применимо).
- OMEMO ключи/identity/device state (локально на устройстве).
- Метаданные комнат: JID, название, описание, аватар, участники/роли, deleted/banned статус.
- Метаданные приватных ботов/spaces: owner, members, invite/access state, теги, описание.
- Токены/сессии: admin session (`hg-server-admin-api`), будущие device/service tokens.
- Логи диагностики (`DiagLog`), серверные логи ejabberd/API.

## Доверенные границы

- Клиент Android ↔ ejabberd (XMPP/TLS).
- Клиент Android ↔ `hg-server-admin-api` (HTTPS API).
- ejabberd ↔ `mod_hg_room_events` ↔ участники комнаты (XMPP headline).
- Admin browser ↔ panel/API (admin cookie/session).
- CI/GitHub Actions ↔ secrets (keystore/Firebase/deploy keys) — не в git.

## Основные угрозы и меры

| Угроза | Риск | Текущая мера | Остаток / действие |
|---|---|---|---|
| Утечка метаданных чужой комнаты через room events | Высокий | `mod_hg_room_events` шлёт события только аффилированным/онлайн-участникам; не broadcast всем | Следить при изменении хуков; contract/integration tests |
| Приватный бот/space раскрывает описание/аватар/членство | Высокий | Fail-closed в BotPreviewLoader/API, owner/member checks, rate-limit, 1MB/timeout | Добавить contract tests на private/public границы |
| Replay старого room event (удаление/бан откатывает состояние) | Средний | `ts` дедуп (`RoomEventRules.isNewer`), локальное состояние в store | Интеграционные тесты 3.2.x + мониторинг |
| Компрометация admin session | Средний | Random token, TTL 12h, HttpOnly/SameSite/Secure, in-memory | 11.5.2: rate-limit на metrics; рассмотреть MFA/rotation policy |
| Утечка PII через метрики | Средний | KPI ingest schema=1 allow-list, reject unknown keys, без JID/body/keys | Device token режим перед включением репортера |
| Логи содержат чувствительные данные | Средний | DiagLog используется для ошибок/диагностики; не логировать токены/пароли/ключи | Провести grep-аудит логов на секреты/PII |
| Проглоченные исключения скрывают security failure | Средний | Часть 1.2 закрыта; есть ratchet на ignored Throwable | 11.1.2/11.1.3 по критическим путям |
| Offline клиент пропускает ban/destroy | Средний (availability/integrity UX) | mod_offline + catalog sync/version check | 4.3.2-4.3.4 FCM |

## PII / metadata правила

- **Не логировать:** пароли, токены, cookie, OMEMO private keys, содержимое сообщений, полные payload с PII.
- **Можно логировать (минимум):** op, room JID (при необходимости отладки — ограничить), ts, counts, error class/stacktrace без секретов.
- **Метрики клиента:** только агрегаты (счётчики/avg), случайный install ID (не JID), версия приложения.
- **Room events:** содержат только служебные поля, нужные для синхронизации; получатели ограничены.

## Проверки перед изменениями

- Любой новый endpoint: auth + rate-limit + input validation + no secrets in logs.
- Любой новый room event field: не добавлять PII/контент сообщений; обновить `API_ROOM_EVENTS.md` и contract tests.
- Любое изменение BotPreview/Spaces: fail-closed по умолчанию.
