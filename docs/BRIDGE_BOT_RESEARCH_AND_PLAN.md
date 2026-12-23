# BRIDGE_BOT_RESEARCH_AND_PLAN — нужен ли мост и как внедрять через бота

**Дата:** 2026-12-23  
**Статус:** исследование + план (без реализации)  
**Основа:** код `mautrix/telegram` (`/tmp/mautrix-telegram`, Go, bridgev2) + текущая архитектура Hydra (XMPP/ejabberd, spaces, BotFather/Bot API)

---

## 1. Короткий ответ: нужен ли мост вообще

**Рекомендация: мост нужен как опциональный модуль (opt-in), но не как обязательная базовая функция Hydra.**

### Когда мост даёт реальную пользу
- [ ] Снижает барьер перехода в Hydra: пользователь может подключить существующий Telegram/Matrix/WhatsApp и видеть чаты в привычном интерфейсе Hydra.
- [ ] Даёт единый inbox для power-user/админа без постоянного переключения клиентов.
- [ ] Использует уже существующую модель Hydra: приватное пространство = контейнер аккаунта, MUC-комната = внешний чат, BotFather-подобный UX уже знаком.
- [ ] Полезен для миграции/параллельной работы: сначала читать/отвечать через мост, потом постепенно переносить общение нативно в Hydra.

### Когда мост не нужен / вреден
- [ ] Для обычного пользователя Hydra уже полноценна без внешних аккаунтов; мост не должен блокировать развитие нативных функций.
- [ ] Стоимость поддержки высокая: протоколы меняются, нужны 24/7 воркеры, мониторинг, миграции БД, ротация сессий.
- [ ] Telegram personal-bridge через MTProto несёт риски ToS/бана номера (нужны предупреждения и opt-in).
- [ ] E2EE сквозным не будет: мост читает/пересылает сообщения, комнаты моста работают без Omemo.
- [ ] WhatsApp личный доступ официально ограничен; безопасный путь — только Business Cloud API (бизнес-сценарий), не «подключи мой личный WA».
- [ ] Конфиденциальность: сессии/токены — чувствительные данные; утечка = компрометация внешнего аккаунта.

### Решение (Go/No-Go по фазам)
- [ ] **GO (MVP, ограниченно):** Telegram personal bridge через bot-based управление + MTProto-сессия, только для владельца аккаунта, приватное пространство, feature flag, явные предупреждения.
- [ ] **GO (вторым):** Matrix bridge (login/token, C2S) — технически чище, но тоже без сквозного E2EE.
- [ ] **LIMITED GO:** WhatsApp только Business Cloud API (вебхуки/шаблоны) для бизнес-аккаунтов; личный WhatsApp через неофициальные клиенты в прод не включать.
- [ ] **NO-GO сейчас:** «универсальный мост для всего сразу», автоматическое подключение без предупреждений, хранение токенов на клиенте, обещание E2EE.

### Критерий успеха MVP
- [ ] Пользователь подключает Telegram через бота в Hydra за < 2 минут.
- [ ] Создаётся приватное пространство и комнаты для выбранных/последних чатов.
- [ ] Входящие/исходящие текстовые сообщения доходят стабильно.
- [ ] Отключение аккаунта удаляет сессию/токен и останавливает синхронизацию.
- [ ] Понятно показано: «комната моста не E2EE».

---

## 2. Почему «через бота», а не нативно в клиенте

«Нативно» (клиент сам говорит с Telegram/Matrix/WA API) плохо для Hydra:
- клиенту пришлось бы хранить токены/MTProto-сессию, знать чужие протоколы, держать фоновые воркеры;
- сложнее обновлять логику/безопасность (нужно выпускать APK);
- труднее обеспечить 24/7 приём сообщений.

**Bot-based схема** использует уже существующий паттерн Hydra:
- пользователь общается с XMPP-ботом `bridgebot@localhost` (как с BotFather);
- бот — только control plane (команды/кнопки/статус/мастер подключения);
- тяжёлая работа (MTProto sync, Matrix sync, webhooks, маппинг, ретраи) — в отдельном серверном процессе `hydra-bridge`;
- клиент Hydra остаётся обычным XMPP-клиентом (MUC + личные сообщения боту), без SDK Telegram/Matrix/WA.

Это соответствует текущей инфраструктуре: `server/botfather/botfather.py` (диалоговый бот), `server/botapi/botapi.py` (HTTP gateway/XMPP runtime), `hg_panel/spaces.py` (пространства), ejabberd MUC.

---

## 3. Что берём из mautrix/telegram (реальный код)

Репозиторий: https://github.com/mautrix/telegram (Go, bridgev2). Копировать код нельзя (Go/Matrix ≠ Python/XMPP), но адаптируем паттерны.

| Что в mautrix | Файл(ы) | Что берём в Hydra |
|---|---|---|
| 4 login-flow: phone / QR / bot-token / manual | `pkg/connector/login.go`, `loginphone.go`, `loginqr.go`, `loginbot.go` | Мастер подключения в боте: для Telegram personal = phone+code+2FA (MTProto), опционально QR; bot-token только для служебных сценариев, не для чтения личных чатов пользователя |
| Пошаговый login state (`phone/hash/codeSubmitted`) | `loginphone.go` | Состояние диалога BridgeBot в БД (`bridge_login_state`): шаг, provider, owner_jid, temp_data, expires_at |
| Хранение сессии/метаданных логина | `store/` (`ScopedStore`, user state/pts/qts/date/seq), `metadata.go` (`UserLoginMetadata`) | Таблицы `bridge_accounts`, `bridge_sessions` (зашифрованный blob), `bridge_sync_state` (pts/qts/date/seq) |
| Маппинг ID peer/chat/msg | `ids/ids.go` (`MakeUserLoginID`, `MakeMessageID`, `MakePortalKey`-аналоги) | Детерминированные room JID: `hydra-tg-u<id>`, `hydra-tg-c<id>`, `hydra-tg-ch<id>` (+ topic) |
| Входящие TG события | `handletelegram.go` (`onUpdateNewMessage`, edit/delete/reactions/read/typing`) | Воркер приёма обновлений → `send_groupchat` в MUC от имени bridge-бота/puppet-аккаунта |
| Исходящие Matrix→TG действия | `handlematrix.go` (message/edit/reaction/read/typing/media) | Обработчик MUC stanza от владельца → вызов Telegram API (send/edit/delete/react) |
| Команды управления | `commands.go` (`sync-chats`, `join`) | Команды BridgeBot: `/connect`, `/status`, `/sync`, `/disconnect`, `/list`, `/help` |
| Конфиг/лимиты/фичи | `example-config.yaml`, `capabilities.go` | Лимиты sync/backfill, rate-limit, feature flags, max members/media size |
| Ограничения | `ROADMAP.md` | Не обещать секретные чаты/звонки/E2EE/полный parity |

### Важное ограничение, подтверждённое кодом mautrix
- `loginbot.go` логинит **бота** (`Auth().Bot(...)`) — это не даёт доступ к личным чатам обычного пользователя.
- Для личного аккаунта mautrix использует `loginphone.go` / `loginqr.go` (MTProto user auth). Значит наш BridgeBot в Hydra тоже должен запускать **user-MTProto login flow**, а не Bot API.

---

## 4. Целевая bot-based архитектура для Hydra

```text
Пользователь Hydra
   │  личный чат XMPP (HGKEY1/HGENC1 как у BotFather)
   ▼
BridgeBot (@bridgebot@localhost)  ── control plane (диалог/кнопки/команды)
   │
   ├─ HTTP/локальный RPC
   ▼
hydra-bridge (отдельный Python systemd-сервис)
   ├─ Telegram worker (MTProto, Telethon/Pyrogram-подобный слой)  [MVP]
   ├─ Matrix worker (C2S sync)                                    [фаза 2]
   ├─ WhatsApp worker (Business Cloud webhooks)                   [фаза 3]
   ├─ SQLite: bridge_accounts / bridge_sessions(enc) / bridge_room_map / bridge_sync_state
   └─ XMPP component/client: постинг в MUC, чтение MUC-сообщений владельца
          │
          ▼
      ejabberd (MUC комнаты hydra-tg-* / hydra-mx-* / hydra-wa-*)
          │
          ▼
      Hydra Android client (обычный XMPP, экран «Подключённые мессенджеры» открывает чат с BridgeBot)
```

### Принципы
- [ ] Клиент не знает протоколов TG/Matrix/WA.
- [ ] Секреты (MTProto session, WA token, Matrix token) только на сервере, AES-256-GCM, ключ в env/файле с правами 600.
- [ ] Один внешний аккаунт = одно приватное пространство Hydra (`tg_<short>_space` / ...), владелец = подключивший пользователь.
- [ ] Один внешний чат = одна MUC-комната (`hydra-tg-<peer>`), deterministic ID (по аналогии с `ids.go`).
- [ ] Комнаты моста без Omemo; в теме/первом сообщении — предупреждение.
- [ ] Идемпотентность: повторный апдейт не создаёт дубликаты (`external_msg_id` уникален).

### 4.1. Где будет жить мост (размещение)

- [ ] **Отдельный серверный процесс** `hydra-bridge` (Python), **не** внутри Android-клиента и не внутри ejabberd.
- [ ] Хостинг: **тот же VPS/прод-сервер, где живёт ejabberd и server-admin API** (рядом с `hg-server-admin-api`), но отдельным systemd-сервисом: `hydra-bridge.service`.
- [ ] Код/деплой (план): `server/bridge/` в репозитории; на сервере — `/opt/hydra-bridge/` + venv; конфиг/секреты — отдельный файл окружения с правами 600 (не в git).
- [ ] Данные: SQLite БД моста (таблицы `bridge_*`). Для MVP безопаснее отдельный `bridge.db` + ссылка на owner/space (не ломая существующую `spaces.db`).
- [ ] Сетевые доступы: локальный доступ к ejabberd (XMPP, 127.0.0.1) и к spaces/admin DB/API по внутреннему интерфейсу; наружу — только Telegram/Matrix/WA API.
- [ ] XMPP-аккаунт управления: `bridgebot@localhost` (отдельный бот-аккаунт).
- [ ] Секреты: `HG_BRIDGE_KEY` (AES-256-GCM для сессий) только в env/секретном файле, не в git, не в логах.
- [ ] Наблюдаемость: journald (`journalctl -u hydra-bridge`), healthcheck, метрики ошибок/ретраев (минимум лог + счётчики).

**Почему так:** мосту нужен 24/7 приём обновлений (MTProto updates/polling, webhooks), безопасное хранение сессий и доступ к ejabberd; это серверная ответственность, а не клиента/mini app.

---

## 5. Bot-based UX (поток)

### 5.1. Точка входа
- [ ] **Основной (рекомендуемый): мини-приложение “Мосты / Подключённые аккаунты” внутри Hydra.** Пользователь запускает мини-приложение и подключает аккаунт там (список чатов, чекбоксы, статусы, кнопки sync/disconnect).
- [ ] **Альтернатива/резерв:** чат с `bridgebot@localhost` (как BotFather) — команды/кнопки, уведомления о переавторизации/ошибках.
- [ ] **Опционально:** пункт в настройках Hydra открывает то же мини-приложение (не нативный экран подключения).

#### Почему мини-приложение подходит
- [ ] Удобный UI для выбора чатов/каналов (поиск, чекбоксы, пагинация), лучше чем чат-команды.
- [ ] Мини-приложение = только UI; оно вызывает backend API моста под текущим Hydra-пользователем (initData/подписанная сессия).
- [ ] Секреты Telegram (MTProto session, код/2FA после обработки) не сохраняются в mini app; код/2FA передаются только на backend по HTTPS и не логируются.
- [ ] BridgeBot остаётся каналом уведомлений и fallback-управления.

#### Требование к оформлению мини-приложения (когда дойдём до этапа UI)
- [ ] Оформить мини-приложение «Мосты» полноценно: название, описание, иконка, скриншоты, категория.
- [ ] Визуал: использовать иконки Telegram (узнаваемый бренд-акцент) вместе с иконками/стилем Hydra (не копировать Telegram UI целиком).
- [ ] Показать понятные состояния: не подключено / подключение / выбор чатов / синхронизация / ошибка / нужна переавторизация.
- [ ] Добавить предупреждение: «комнаты моста без сквозного E2EE; сессия хранится на сервере».
- [ ] Подготовить assets: иконка приложения (SVG/PNG), иконка Telegram, скриншоты экранов, короткое и длинное описание для каталога.

### 5.2. Telegram (MVP) — диалог с ботом
1. [ ] Пользователь: `/connect telegram` (или кнопка).
2. [ ] BridgeBot: предупреждение (неофициальный клиент, риск ограничений TG, комнаты без E2EE, данные сессии на сервере) + кнопки «Продолжить / Отмена».
3. [ ] BridgeBot: «Введите номер телефона в международном формате».
4. [ ] Пользователь вводит номер.
5. [ ] `hydra-bridge` вызывает MTProto `auth.SendCode` (аналог `loginphone.go: submitNumber -> phoneCodeStep`).
6. [ ] BridgeBot: «Введите код из Telegram/SMS» (по типу кода, как в `phoneCodeStep`: app/SMS/call/email/fragment).
7. [ ] Пользователь вводит код.
8. [ ] Если нужен 2FA пароль (`SessionPasswordNeeded`) — бот просит пароль (аналог `submitPassword`).
9. [ ] Успех: bridge сохраняет сессию (зашифрованно), создаёт `bridge_account`, создаёт приватное пространство `tg_<id>_space`, добавляет владельца.
10. [ ] BridgeBot: «Подключено. Синхронизирую последние чаты…» + прогресс/итог (`N чатов создано`).
11. [ ] Команды после подключения: `/status`, `/list`, `/sync`, `/disconnect`, `/help`.

### 5.3. QR-вариант (фаза 1.1, опционально)
- [ ] По аналогии с `loginqr.go`: бот присылает QR/ссылку `tg://login?token=...`, мост ждёт авторизацию, обновляет QR при истечении.
- [ ] Удобно для desktop, но в мобильном чате сложнее; phone-flow — основной.

### 5.4. Matrix (фаза 2)
- [ ] `/connect matrix` → бот просит homeserver + login/token (или пароль) → проверка → sync joined rooms → пространство + MUC-комнаты.

### 5.5. WhatsApp Business (фаза 3, ограниченно)
- [ ] `/connect whatsapp` → бот просит токен/phone_id/business_id (или ведёт по инструкции) → проверка API → webhooks.
- [ ] Только Business Cloud API. Личный WA не подключаем.

---

## 6. Маппинг данных (адаптация mautrix ids/store под Hydra)

### 6.1. Идентификаторы
- [ ] Telegram user peer: `hydra-tg-u<tg_user_id>@conference.<domain>` (личный чат).
- [ ] Telegram chat/channel: `hydra-tg-c<chat_id>` / `hydra-tg-ch<channel_id>`.
- [ ] Topic/forum: `hydra-tg-ch<channel_id>-t<topic_id>`.
- [ ] Message ID: хранить оригинальный `peer+msg_id` (как `MakeMessageID` в `ids.go`) в `bridge_messages(room_jid, external_msg_id, xmpp_stanza_id, direction, ts)`.

### 6.2. Таблицы (SQLite, рядом/внутри spaces.db по решению этапа 0)
- [ ] `bridge_accounts(id, owner_jid, provider, external_user_id, external_name, space_slug, status, created_at, updated_at)`
- [ ] `bridge_sessions(account_id, enc_blob, nonce, algo, updated_at)` — только зашифрованная MTProto/Matrix/WA сессия.
- [ ] `bridge_room_map(id, account_id, external_chat_id, external_chat_type, room_jid, space_slug, title, avatar_url, last_sync_ts)`
- [ ] `bridge_messages(account_id, external_chat_id, external_msg_id, xmpp_id, sender_external, direction, ts)` (UNIQUE для дедупа)
- [ ] `bridge_sync_state(account_id, pts, qts, date, seq, updated_at)` (по мотивам `store/scoped_store.go`)
- [ ] `bridge_login_state(owner_jid, provider, step, temp_json_enc, expires_at)` (TTL 10 мин)

### 6.3. Правила безопасности
- [ ] Токены/сессии не логировать, не отдавать в API, не писать в git.
- [ ] `enc_blob = AES-256-GCM(session_json, key)`; ключ — env `HG_BRIDGE_KEY`.
- [ ] API управления аккаунтом доступен только владельцу (`owner_jid == auth user`).
- [ ] Rate-limit на login/code attempts.
- [ ] При `/disconnect` — logout/ревокация где возможно + удаление сессии + остановка воркера.

---

## 7. Потоки сообщений

### 7.1. Входящее (Telegram → Hydra)
- [ ] MTProto update (аналог `onUpdateNewMessage`) получает сообщение.
- [ ] По `peer+msg_id` определить/создать room (аналог portal resolution) и записать в `bridge_room_map`.
- [ ] Скачать медиа при необходимости → загрузить в Hydra uploads → получить URL.
- [ ] Отправить в MUC как groupchat от bridge-аккаунта: префикс автора `[Имя TG] ...` (пока нет puppeting).
- [ ] Сохранить mapping `external_msg_id <-> xmpp stanza` для reply/edit/delete.

### 7.2. Исходящее (Hydra → Telegram)
- [ ] Bridge слушает MUC stanza в комнатах `hydra-tg-*` (или получает событие через модуль/хуки).
- [ ] Игнорировать собственные сообщения/дубли/системные.
- [ ] Только владелец связанного аккаунта может отправлять наружу (иначе reject).
- [ ] Текст/медиа → Telegram sendMessage/sendMedia (аналог `HandleMatrixMessage`).
- [ ] Сохранить mapping.

### 7.3. Редакт/удаление/реакции (фаза 1.2)
- [ ] Edit/delete: по `external_msg_id` (как в mautrix handle edit/delete).
- [ ] Реакции: ограниченно (Telegram reactions != XMPP reactions 1:1).

---

## 8. План внедрения (чеклист)

### Этап 0 — С чего начинаем (первый пункт)

**Начинаем с Этапа 0 (решение + инфраструктурный каркас), без подключения реальных пользовательских чатов на первом шаге.**

Порядок старта:
1. [ ] **Зафиксировать рамки MVP:** только Telegram personal bridge, opt-in, feature flag, без E2EE, без WhatsApp personal.
2. [ ] **Подготовить размещение:** каталог `server/bridge/`, systemd unit `hydra-bridge.service`, отдельный конфиг с правами 600, секрет `HG_BRIDGE_KEY`.
3. [ ] **Создать BridgeBot:** XMPP-аккаунт `bridgebot@localhost` (как бот), минимальный диалог `/start /connect /status /disconnect`.
4. [ ] **Сделать SQLite-схему:** `bridge_accounts`, `bridge_sessions(enc)`, `bridge_room_map`, `bridge_messages`, `bridge_sync_state`, `bridge_login_state` (+ миграции).
5. [ ] **Сделать control-plane API/контракт:** как мини-приложение и BridgeBot вызывают мост (локальный HTTP/RPC), проверка владельца.
6. [ ] **Только после этого** — Этап 1/2: Telegram MTProto login (phone→code→2FA), создание приватного пространства и первых MUC-комнат.

Первый технический deliverable: работающий `bridgebot` + пустой `hydra-bridge` сервис + БД/миграции + `/status` (без реального Telegram sync).

### Этап 0.1 — Подготовка инфраструктуры
- [ ] Зафиксировать решение: MVP = Telegram personal bridge, opt-in, feature flag `bridge_telegram_enabled`.
- [ ] Подготовить угрозмодель (сессии, логи, PII, бэкапы, доступ к БД).
- [ ] Зарегистрировать XMPP-аккаунт бота `bridgebot@localhost` (через BotFather/ejabberdctl) и systemd unit `hydra-bridge`.
- [ ] Добавить env-секрет `HG_BRIDGE_KEY` (AES-256-GCM), права 600.
- [ ] Создать SQLite-схему (`bridge_*` таблицы) + миграции.

### Этап 1 — Control plane (BridgeBot в Hydra)
- [ ] Реализовать XMPP-бота `bridgebot` на базе паттерна `server/botfather/botfather.py` (HGKEY1/HGENC1, команды, кнопки, state machine).
- [ ] Команды: `/start`, `/connect telegram`, `/cancel`, `/status`, `/list`, `/sync`, `/disconnect`.
- [ ] Хранить login state с TTL (аналог шагов `loginphone.go`).
- [ ] Ограничить доступ: только локальные пользователи/allowlist на время MVP.

### Этап 2 — Telegram MTProto data plane
- [ ] Выбрать Python MTProto библиотеку (Telethon/td-под обвязка) и зафиксировать версию.
- [ ] Реализовать login flow phone→code→2FA (паттерн `loginphone.go`), хранить сессию зашифрованно.
- [ ] Реализовать sync недавних диалогов (лимит из конфига, аналог `sync.create_limit`).
- [ ] Создавать приватное пространство через `spaces.py` и MUC-комнаты в ejabberd.
- [ ] Входящие текстовые сообщения TG → MUC.
- [ ] Исходящие сообщения владельца из MUC → TG.
- [ ] `/disconnect`: logout + wipe session + stop worker.

### Этап 3 — Надёжность и безопасность
- [ ] Дедуп по `external_msg_id`.
- [ ] Ретраи/backoff на flood-wait/rate-limit.
- [ ] Рестарт воркера по systemd, восстановление сессии/pts.
- [ ] Маскирование секретов в логах, ротация ключа (процедура).
- [ ] Тесты: маппинг ID, дедуп, права (только owner), login-state TTL, encrypt/decrypt.

### Этап 4 — Клиент Hydra (минимум)
- [ ] Пункт «Подключённые мессенджеры» в настройках (Java): кнопка открывает чат с `bridgebot@localhost`.
- [ ] Отображение bridge-комнат как обычных MUC (уже есть).
- [ ] Индикатор «мост / не E2EE» в UI комнаты (по префиксу JID/метаданным).

### Этап 5 — Matrix / WhatsApp (после MVP)
- [ ] Matrix: login + sync joined rooms + messages (без E2EE).
- [ ] WhatsApp Business Cloud API: webhook verify + inbound/outbound templates/window.
- [ ] Единый интерфейс провайдера (`connect/send/receive/disconnect/status`).

---

## 9. Риски и как смягчать

| Риск | Уровень | Смягчение |
|---|---|---|
| Бан/ограничение TG аккаунта за MTProto | Высокий | Opt-in, предупреждение, rate limits, не спамить, MVP только для своих аккаунтов |
| Утечка сессии/токена | Высокий | AES-256-GCM, env key 600, без логов секретов, `/disconnect` wipe, backup policy |
| Нет E2EE в мостовых комнатах | Высокий | Явная метка в UI/теме комнаты, не включать Omemo |
| Дубли/потеря сообщений | Средний | `bridge_messages` UNIQUE, pts/state, идемпотентная обработка |
| Сложность поддержки 3 протоколов | Высокий | Поэтапно: только Telegram MVP, потом Matrix, потом WA Business |
| Нагрузка на сервер | Средний | лимиты sync/backfill, один воркер на аккаунт, очереди, мониторинг |
| Личный WA неофициально | Высокий | не делать в прод; только Business Cloud API |

---

## 10. Что НЕ делать

- [ ] Не встраивать Telegram/WA SDK в Android-клиент.
- [ ] Не копировать код mautrix/telegram в репозиторий (несовместимые лицензия/язык/архитектура) — только адаптация паттернов.
- [ ] Не хранить токены/сессии в plaintext или на клиенте.
- [ ] Не обещать секретные чаты Telegram, звонки, сквозное E2EE.
- [ ] Не включать личный WhatsApp через неофициальные методы.

---

## 11. Конкретные референсы из mautrix/telegram (для реализации)

- Login/state machine: `pkg/connector/login.go`, `loginphone.go`, `loginqr.go`, `loginbot.go`.
- ID mapping: `pkg/connector/ids/ids.go`.
- Store/sync state: `pkg/connector/store/scoped_store.go`, `store/container.go`.
- TG inbound: `pkg/connector/handletelegram.go`.
- TG outbound: `pkg/connector/handlematrix.go`.
- Commands/capabilities: `pkg/connector/commands.go`, `capabilities.go`.
- Config knobs: `pkg/connector/example-config.yaml`.

Эти файлы использовать как «источник поведения», а реализацию писать в Hydra-стеке (Python bot/service + ejabberd + spaces.py + XMPP).
