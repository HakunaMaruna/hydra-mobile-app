# BRIDGE_ADAPTATION_REPORT — Адаптация mautrix/telegram под Hydra

**Источник:** https://github.com/mautrix/telegram (код прочитан напрямую)  
**Язык репозитория:** Go (фреймворк `go.mau.fi/mautrix/bridgev2`)  
**Язык реализации Hydra:** сервер — Python, клиент — Java (Android)  
**Статус:** отчет с чек-листом реализации

> Дополнение (2026-12-23): исследование «нужен ли мост» и bot-based план внедрения (control plane = XMPP-бот BridgeBot) — см. `docs/BRIDGE_BOT_RESEARCH_AND_PLAN.md`.

---

## 0. Важное архитектурное различие

mautrix-telegram — мост **Matrix ↔ Telegram**. Hydra использует **ejabberd/XMPP**, не Matrix.  
**Прямое копирование кода невозможно.** Нужно адаптировать паттерны, структуры данных и логику потоков, а не код напрямую.

| Компонент | mautrix-telegram | Hydra |
|-----------|-----------------|-------|
| Сетевой протокол | Matrix (C2S + S2S) | ejabberd XMPP + MUC |
| Идентификатор пользователя | `@user:server` (Matrix ID) | `user@localhost` (XMPP JID) |
| Комната | Matrix Portal / Room | MUC-комната `hydra-tg-*@conference.localhost` |
| Медиа URL | MXC (`mxc://...`) | `/uploads/<name>` (Hydra файловое хранилище) |
| Язык моста | Go | Python |
| БД моста | PostgreSQL/SQLite (dbutil) | SQLite (`spaces.db`) |

---

## 1. Что можно взять напрямую (паттерны и структуры)

### 1.1. Четыре способа входа (Login Flows)

Из файлов: `pkg/connector/login.go`, `loginphone.go`, `loginqr.go`, `loginbot.go`

```go
LoginFlowIDPhone    = "phone"    // номер + SMS + 2FA
LoginFlowIDQR       = "qr"       // QR-код сканирование
LoginFlowIDBotToken = "bot"      // bot token (для ботов)
LoginFlowIDManual   = "manual"   // ручной вход
```

**Для Hydra:** Брать как есть — эти же 4 способа входа для Telegram аккаунта на экране «Настройки → Подключить Telegram».

Чек-лист:
- [ ] 1.1.1. Реализовать вход по номеру телефона (SMS-код + 2FA пароль)
- [ ] 1.1.2. Реализовать вход через QR-код (`tg.UpdateLoginToken` analogous)
- [ ] 1.1.3. Реализовать вход через Bot Token (@BotFather)
- [ ] 1.1.4. Реализовать ручной вход (manual, для продвинутых пользователей)

### 1.2. Пошаговый процесс входа через телефон

Из `pkg/connector/loginphone.go` — состояния логина:

```
LoginStepIDPhoneNumber → ввод номера телефона
LoginStepIDCode        → ввод SMS кода
LoginStepIDPassword    → ввод пароля 2FA (если включён)
```

**Для Hydra:** Этот же пошаговый процесс на экране подключения.

Чек-лист:
- [ ] 1.2.1. Экран ввода номера телефона (+7 _ _ _ _ _ _ _ _ _ _)
- [ ] 1.2.2. Отправка запроса кода через мост (Telethon `auth.sendCode`)
- [ ] 1.2.3. Экран ввода SMS-кода
- [ ] 1.2.4. Экран ввода пароля 2FA (если Telegram требует)
- [ ] 1.2.5. Сохранение сессии после успешного входа

### 1.3. QR-код вход

Из `pkg/connector/loginqr.go` — использует `tg.UpdateLoginToken` от Telegram, показывает QR токен, ждёт сканирования.

**Для Hydra:** Альтернативный способ привязки (сканировать QR в приложении Hydra).

Чек-лист:
- [ ] 1.3.1. Генерация QR-кода для входа в Telegram
- [ ] 1.3.2. Ожидание сканирования QR пользователем
- [ ] 1.3.3. Завершение входа после сканирования

### 1.4. Bot token вход

Из `pkg/connector/loginbot.go` — ввод bot token от @BotFather, проверка через Bot API, флаг `IsBot = true`.

**Для Hydra:** Для подключения бота-мастера `@HydraBridgeBot`.

Чек-лист:
- [ ] 1.4.1. Создание бота `@HydraBridgeBot` через @BotFather
- [ ] 1.4.2. Экран ввода bot token
- [ ] 1.4.3. Проверка токена через `getMe` метода Bot API

---

### 2. Структура хранения данных (BД схемы)

Из `pkg/connector/store/scoped_store.go` — таблицы, которые можно адаптировать под нашу `spaces.db`:

| Таблица в mautrix | Колонки | Назначение | Аналог для Hydra |
|-------------------|---------|-----------|-----------------|
| `telegram_user_state` | user_id, pts, qts, date, seq | Состояние синхронизации пользователя | `bridge_user_state` — отслеживание последнего обработанного обновления |
| `telegram_channel_state` | user_id, channel_id, pts | Состояние по каналам | `bridge_channel_state` — отслеживание pts по чатам |
| `telegram_access_hash` | user_id, entity_type, entity_id, access_hash | Хэши доступа к сущностям Telegram | `bridge_access_hash` — кэширование access_hash чатов |
| `telegram_phone_number` | phone_number, entity_id | Привязка номера к пользователю | `bridge_phone_number` — привязка номера к аккаунту Hydra |
| `telegram_username` | username, entity_type, entity_id | Привязка username | `bridge_username` — привязка username к аккаунту |
| `telegram_file` | id, mxc, mime_type, size, width, height, timestamp | Файлы | `bridge_file` — привязка внешнего file_id к URL файла Hydra |

Чек-лист:
- [ ] 2.1.1. Создать таблицу `bridge_accounts` (id, owner, provider, external_user_id, encrypted_blob, blob_nonce, created_at, updated_at, is_active)
- [ ] 2.1.2. Создать таблицу `bridge_room_map` (account_id, external_id, room_jid, space_slug, provider, name_hint, created_at)
- [ ] 2.1.3. Создать таблицу `bridge_user_state` (user_id, pts, qts, date, seq)
- [ ] 2.1.4. Создать таблицу `bridge_channel_state` (user_id, channel_id, pts)
- [ ] 2.1.5. Создать таблицу `bridge_access_hash` (user_id, entity_type, entity_id, access_hash)
- [ ] 2.1.6. Создать таблицу `bridge_phone_number` (phone_number, entity_id)
- [ ] 2.1.7. Создать таблицу `bridge_username` (username, entity_type, entity_id)
- [ ] 2.1.8. Создать таблицу `bridge_file` (id, url, mime_type, size, width, height, timestamp)
- [ ] 2.1.9. Добавить индексы для всех таблиц (owner, provider, external_id, room_jid, space_slug)
- [ ] 2.1.10. Добавить миграцию БД в `_init_db` (аналог `store.Container.Upgrade`)

---

### 3. Маппинг ID (из `pkg/connector/ids.go`)

```go
// Создание ключа портала (комнаты) из Telegram peer
func MakePortalKey(peerType PeerType, chatID int64, topicID int, loginID) networkid.PortalKey
// Разбор ключа портала обратно
func ParsePortalID(portalID string) (PeerType, int64, int, error)
```

**Для Hydra:** Аналогичные функции для генерации JID комнаты:

| Провайдер | Формат JID | Пример |
|-----------|-----------|--------|
| Telegram | `hydra-tg-<chat_id>@conference.localhost` | `hydra-tg--1001234567890@conference.localhost` |
| Matrix | `hydra-mx-<base32(room_id)>@conference.localhost` | `hydra-mx-abcdefghij@conference.localhost` |
| WhatsApp | `hydra-wa-<digits>@conference.localhost` | `hydra-wa-5511999999999@conference.localhost` |

Чек-лист:
- [ ] 3.1.1. Реализовать функцию генерации JID комнаты для Telegram (`hydra-tg-<chat_id>`)
- [ ] 3.1.2. Реализовать функцию генерации JID комнаты для Matrix (`hydra-mx-<base32>`)
- [ ] 3.1.3. Реализовать функцию генерации JID комнаты для WhatsApp (`hydra-wa-<digits>`)
- [ ] 3.1.4. Реализовать функцию обратного разбора JID → external_id (для определения источника сообщения)
- [ ] 3.1.5. Обработка супергрупп с темами (topicID) — формат `hydra-tg-<chat_id>-<topic_id>`

---

### 4. Поток сообщений в обе стороны

#### 4.1. Telegram → Hydra

Из `pkg/connector/handletelegram.go`:

```
Telegram Update (NewMessage, UpdateChannel, etc.)
   → TelegramClient.onUpdate*
   → bridgev2.QueueRemoteEvent (событие в Matrix)
   → Клиент Matrix получает сообщение
```

**Для Hydra:**

```
Telegram Update (MTProto getUpdates / long polling)
   → hydra-bridge обрабатывает update
   → Нормализация: текст, автор, timestamp, вложение
   → XMPP groupchat в комнату hydra-tg-<id>@conference.localhost
   → ejabberd рассылает клиентам Hydra
   → Клиент Hydra отображает в чате
```

Чек-лист:
- [ ] 4.1.1. Реализовать получение обновлений через Telethon (`getUpdates` / long polling)
- [ ] 4.1.2. Нормализация входящего сообщения Telegram → внутренний формат моста
- [ ] 4.1.3. Отправка XMPP groupchat в комнату Hydra
- [ ] 4.1.4. Обработка сообщений из каналов (supergroups, channels)
- [ ] 4.1.5. Обработка сообщений из личных чатов (direct messages)

#### 4.2. Hydra → Telegram

Из `pkg/connector/handlematrix.go`:

```
Matrix SendMessage event
   → TelegramClient.HandleMatrixSendText/SendFile etc.
   → Telegram API sendMessage/sendFile
```

**Для Hydra:**

```
XMPP groupchat из комнаты Hydra
   → hydra-bridge принимает (состоит в комнате)
   → Определяет external_id по room_jid (обратный маппинг)
   → Telegram API sendMessage
   → Статус доставки возвращается обратно
```

Чек-лист:
- [ ] 4.2.1. Подключение моста как XMPP-клиента `bridge@localhost` к ejabberd
- [ ] 4.2.2. Подписка моста на комнаты `hydra-tg-*`, `hydra-mx-*`, `hydra-wa-*`
- [ ] 4.2.3. Определение external_id по room_jid через bridge_room_map
- [ ] 4.2.4. Отправка текстового сообщения через Telegram API `sendMessage`
- [ ] 4.2.5. Отправка медиа через Telegram API `sendFile` / `sendPhoto` / `sendVideo`
- [ ] 4.2.6. Отправка статуса доставки обратно в комнату Hydra (headline событие)

---

### 5. Обработка типов контента

Из `pkg/connector/telegramfmt/` и `pkg/connector/matrixfmt/` — конвертация rich text, HTML, стикеров, медиа.

| Тип | mautrix-telegram | Для Hydra |
|-----|-----------------|-----------|
| Текст с форматированием | telegramfmt.convert (Telegram rich text → внутренний) | Конвертация Telegram entities → обычный текст / HTML |
| Медиа (фото, видео, документ) | media.UploadFile → download → MXC | Скачивание файла → загрузка в `/uploads/` Hydra → ссылка в XMPP |
| Стикер | Отправка как стикер или изображение | Вложение-изображение с маркером `is_sticker` |
| Реакция | m.reaction в Matrix | XMPP реакция на сообщение |
| Редактирование | m.edit в Matrix | Повторная отправка с тем же `external_msg_id` |
| Удаление | m.redaction в Matrix | Tombstone / удаление сообщения |

Чек-лист:
- [ ] 5.1.1. Конвертация Telegram rich text (bold, italic, code, link) → обычный текст
- [ ] 5.1.2. Скачивание медиа файла из Telegram (`getFile` + download)
- [ ] 5.1.3. Загрузка медиа в хранилище файлов Hydra
- [ ] 5.1.4. Отправка ссылки на файл в XMPP-сообщении
- [ ] 5.1.5. Обработка стикеров как вложений с маркером is_sticker
- [ ] 5.1.6. Обработка реакций (👍 и т.д.) — системное событие в комнате
- [ ] 5.1.7. Обработка редактирования сообщений — повторная отправка с тем же external_msg_id
- [ ] 5.1.8. Обработка удаления — tombstone / замена на placeholder

---

### 6. Синхронизация состояния (Takeout / PTS)

Из `pkg/connector/store/scoped_store.go` и `pkg/connector/config.go`:

- `pts` / `qts` / `date` / `seq` — состояние обновлений пользователя (как в Telegram API)
- `takeout.dialog_sync` — использование Telegram Data Export для полной синхронизации чат-листа при входе
- `sync.update_limit` / `sync.create_limit` — лимиты на количество диалогов для синхронизации при старте

**Для Hydra:** При первом входе после подключения аккаунта нужно синхронизировать список чатов (Telethon `GetDialogs`), отслеживать `pts` для прироста обновлений.

Чек-лист:
- [ ] 6.1.1. Первичная синхронизация списка чатов (Telethon `GetDialogs`)
- [ ] 6.1.2. Отслеживание состояния pts/qts для прироста обновлений
- [ ] 6.1.3. Использование takeout/data export для полной синхронизации при первом входе
- [ ] 6.1.4. Лимиты синхронизации (update_limit, create_limit) — защита от rate limits
- [ ] 6.1.5. Синхронизация при каждом запуске моста (проверка новых сообщений)

---

### 7. Команды бота-мастера

Из `pkg/connector/commands.go`:

| Команда | Назначение |
|---------|-----------|
| `sync-chats` | Синхронизировать список чатов для логина |
| `upgrade` | Апгрейд minigroup до supergroup |
| `join` | Присоединиться к группе по инвайт-ссылке |

**Для Hydra:** Аналогичные команды для `@HydraBridgeBot`.

Чек-лист:
- [ ] 7.1.1. Команда `/start` — приветствие и инструкция
- [ ] 7.1.2. Команда `/link` — генерация кода привязки (6 цифр)
- [ ] 7.1.3. Команда `/sync` — повторная синхронизация списка чатов
- [ ] 7.1.4. Команда `/status` — статус подключения аккаунта
- [ ] 7.1.5. Команда `/unlink` — отключение аккаунта

---

### 8. Конфигурация моста (из `example-config.yaml`)

```yaml
api_id: 12345                    # от my.telegram.org
api_hash: ...                    # от my.telegram.org
device_info:                     # информация об устройстве для Telegram
  device_model: mautrix-telegram
  app_version: auto
sync:
  update_limit: 100              # сколько диалогов проверять при старте
  create_limit: 15               # сколько порталов создать при старте
  direct_chats: true             # синхронизировать личные чаты
takeout:
  dialog_sync: false             # использовать data export для полной синхронизации
```

**Для Hydra:** Аналогичная конфигурация для `hydra-bridge` — `api_id`, `api_hash`, лимиты синхронизации, прокси, ключ шифрования.

Чек-лист:
- [ ] 8.1.1. Конфигурация `api_id` / `api_hash` (от my.telegram.org)
- [ ] 8.1.2. Конфигурация `device_info` (device_model, app_version)
- [ ] 8.1.3. Конфигурация лимитов синхронизации (update_limit, create_limit)
- [ ] 8.1.4. Конфигурация прокси (тип, адрес, логин, пароль)
- [ ] 8.1.5. Конфигурация ключа шифрования токенов (из переменной окружения)
- [ ] 8.1.6. Конфигурация ejabberd (host, port, domain, muc_service)

---

### 9. Ограничения (из ROADMAP.md)

Что mautrix-telegram **НЕ делает** (и мы тоже не должны планировать без осторожности):

- ❌ **Секретные чаты (Secret Chats)** — end-to-end, недоступны даже для клиентского протокола
- ❌ **Звонки (Calls)** — не bridged
- ❌ **Пинги сообщений (Pinning)** — не поддерживается
- ⚠️ **E2EE** — мост не обеспечивает сквозное шифрование между Matrix и Telegram (комнаты работают в обычном режиме, без шифрования моста)

Чек-лист:
- [ ] 9.1.1. Документировать отсутствие поддержки секретных чатов
- [ ] 9.1.2. Документировать отсутствие поддержки звонков
- [ ] 9.1.3. Предупреждение пользователя при подключении: «Сообщения не защищены сквозным шифрованием Hydra»
- [ ] 9.1.4. Предупреждение о риске бана аккаунта при использовании MTProto (противоречит ToS Telegram)

---

### 10. Функции, которые мы можем взять (конкретный список с файлами)

| Что взять | Из файла mautrix | Для чего в Hydra |
|-----------|-----------------|-----------------|
| 4 способа логина | `login.go`, `loginphone.go`, `loginqr.go`, `loginbot.go` | Экран подключения Telegram в настройках |
| Пошаговый ввод номера → код → 2FA | `loginphone.go` | Последовательность экранов на клиенте |
| QR-код вход через `UpdateLoginToken` | `loginqr.go` | Альтернативный способ привязки |
| Bot token проверка через Bot API | `loginbot.go` | Подключение `@HydraBridgeBot` |
| Хранение access_hash по сущностям | `scoped_store.go` (`telegram_access_hash`) | Кэширование хэшей чатов в `spaces.db` |
| Хранение состояния синхронизации (pts/qts) | `scoped_store.go` (`telegram_user_state`) | Отслеживание последнего обработанного обновления |
| Привязка phone → user_id | `store/phonenumber.go` | Поиск аккаунта по номеру телефона |
| Привязка username → entity_id | `store/username.go` | Поиск по username |
| Хранение файлов (location_id → MXC) | `store/telegramfile.go` | Привязка внешнего file_id к файлу Hydra |
| Маппинг chat_id → ключ комнаты | `ids.go` | Генерация `hydra-tg-<id>@conference.localhost` |
| Команды бота (sync-chats, join, upgrade) | `commands.go` | Команды `@HydraBridgeBot` |
| Takeout / Data Export для полной синхронизации | `config.go` (`takeout.dialog_sync`) | Первичная синхронизация всех чатов при входе |
| Обработка réaction, редактирования, удаления | `handlematrix.go`, `handletelegram.go` | Двусторонняя синхронизация этих событий |
| Прокси и DC выбор | `config.go` (`proxy`, `proxy_dcs`) | Поддержка прокси для подключения к Telegram |

---

### 11. Что нужно адаптировать (не взять как есть)

| Что | Почему нельзя взять как есть | Что сделать |
|-----|------------------------------|-------------|
| Весь код на Go | Наш сервер на Python | Переписать логику на Python (slixmpp/aioxmpp + Telethon) |
| Matrix bridgev2 фреймворк | Мы используем ejabberd/XMPP, не Matrix | Заменить Matrix-события на XMPP groupchat + `mod_hg_room_events` |
| Matrix user ID (`@user:server`) | Наши пользователи — `user@localhost` (ejabberd) | Использовать XMPP JID вместо Matrix ID |
| MXC URL для медиа | Наше хранилище файлов — `/uploads/` | Заменить MXC на URL Hydra `/uploads/<name>` |
| Portals (комнаты Matrix) | Наши комнаты — MUC ejabberd | Создавать MUC-комнаты вместо порталов |
| PostgreSQL через dbutil | Наша БД — SQLite (`spaces.db`) | Адаптировать SQL-запросы под SQLite |

---

### 12. Предложенный план адаптации (на основе реального кода mautrix)

Вместо выдумывания новой логики, предлагаю адаптировать проверенные паттерны из mautrix-telegram:

1. **Вход через бота + MTProto сессия** (как в mautrix: `loginbot.go` + `loginphone.go`)
2. **Хранение сессий в зашифрованном BLOB** (como `ScopedStore`, но в нашей SQLite)
3. **Маппинг chat_id → room_jid** (como `ids.MakePortalKey`)
4. **Отслеживание состояния синхронизации pts/qts** (como `telegram_user_state`)
5. **Команды бота-мастера** (`/sync`, `/join`, `/status`)
6. **Двусторонняя трансформация сообщений** (телеграм форматирование → обычный текст, медиа → файлы Hydra)
7. **Обработка reacción, редактирования, удаления** через системные события в комнате

Чек-лист:
- [ ] 12.1. Реализовать вход через бота `@HydraBridgeBot` (код привязки 6 цифр)
- [ ] 12.2. Реализовать MTProto вход через Telethon (номер → SMS → 2FA)
- [ ] 12.3. Хранить зашифрованную сессию Telethon в `bridge_accounts.encrypted_blob`
- [ ] 12.4. Маппинг `chat_id → room_jid` в таблице `bridge_room_map`
- [ ] 12.5. Отслеживание `pts`/`qts` в таблице `bridge_user_state`
- [ ] 12.6. Команды бота-мастера `/sync`, `/join`, `/status`, `/unlink`
- [ ] 12.7. Конвертация Telegram форматирования → обычный текст
- [ ] 12.8. Проксирование медиа через хранилище файлов Hydra
- [ ] 12.9. Системные события для réaction, редактирования, удаления

---

### 13. Чек-лист реализации (итоговый)

#### Этап 0 — Подготовка инфраструктуры
- [ ] 0.1. Создать папку `server-admin/hydra_bridge/` для отдельного процесса моста
- [ ] 0.2. Создать системный сервис `hydra-bridge` (systemd unit, health-check)
- [ ] 0.3. Добавить таблицы `bridge_accounts`, `bridge_room_map`, `bridge_user_state`, `bridge_channel_state`, `bridge_access_hash`, `bridge_phone_number`, `bridge_username`, `bridge_file` в `spaces.db`
- [ ] 0.4. Зарегистрировать бота `@HydraBridgeBot` через @BotFather
- [ ] 0.5. Получить `api_id` / `api_hash` от my.telegram.org
- [ ] 0.6. Настроить ключ шифрования токенов в переменной окружения

#### Этап 1 — Сервер: API подключения аккаунтов
- [ ] 1.1. `POST /api/me/bridge/accounts` — подключение аккаунта
- [ ] 1.2. `GET /api/me/bridge/accounts` — список подключённых аккаунтов (без токенов)
- [ ] 1.3. `GET /api/me/bridge/accounts/{id}` — детали аккаунта
- [ ] 1.4. `POST /api/me/bridge/accounts/{id}/verify` — подтверждение link_code
- [ ] 1.5. `POST /api/me/bridge/accounts/{id}/refresh` — обновление сессии
- [ ] 1.6. `DELETE /api/me/bridge/accounts/{id}` — отключение аккаунта
- [ ] 1.7. `GET /api/me/bridge/accounts/{id}/chats` — список внешних чатов

#### Этап 2 — Сервер: мост Telegram (на основе mautrix паттернов)
- [ ] 2.1. Библиотека Telethon для MTProto (аналог gotd/telegram)
- [ ] 2.2. Вход по номеру телефона → SMS-код → 2FA (аналог loginphone.go)
- [ ] 2.3. Вход через QR-код (аналог loginqr.go)
- [ ] 2.4. Вход через Bot Token (аналог loginbot.go)
- [ ] 2.5. Получение списка чатов (Telethon `GetDialogs`)
- [ ] 2.6. Получение новых сообщений (long polling / getUpdates)
- [ ] 2.7. Отправка сообщений (Telegram API `sendMessage`)
- [ ] 2.8. Маппинг `chat_id → hydra-tg-<id>@conference.localhost`
- [ ] 2.9. Обработка réaction, редактирования, удаления
- [ ] 2.10. Проксирование медиа файлов

#### Этап 3 — Клиент Android: экран подключения (Java)
- [ ] 3.1. Экран «Настройки → Подключённые мессенджеры»
- [ ] 3.2. Экран ввода номера телефона
- [ ] 3.3. Экран ввода SMS-кода
- [ ] 3.4. Экран ввода пароля 2FA
- [ ] 3.5. Хранение временных данных в `EncryptedSharedPreferences`
- [ ] 3.6. Отображение списка подключённых аккаунтов
- [ ] 3.7. Кнопка «Отключить аккаунт»

#### Этап 4 — Клиент Android: отображение комнат моста
- [ ] 4.1. Комнаты моста в пространстве как обычные чаты
- [ ] 4.2. Маркер «мостовая комната, без Omemo»
- [ ] 4.3. Предупреждение при открытии комнаты моста

#### Этап 5 — Клиент Android: отправка/приём сообщений
- [ ] 5.1. Отправка текстового сообщения из комнаты моста
- [ ] 5.2. Приём сообщения из внешнего мессенджера
- [ ] 5.3. Статусы доставки
- [ ] 5.4. Вложения (фото, видео, документ)

#### Этап 6 — Тестирование
- [ ] 6.1. E2E: Telegram → Hydra и обратно
- [ ] 6.2. Проверка прав: не-владелец не видит токены
- [ ] 6.3. Тест отключения аккаунта

---

### 14. Риски и ограничения

| Риск | Описание | Смягчение |
|------|----------|-----------|
| MTProto / сторонние клиенты | Telegram может забанить номер за использование неофициальной клиентской библиотеки | MVP можно начать с Bot API; MTProto — опционально, с предупреждением |
| Нет Omemo в комнатах моста | Мост читает сообщения, сквозное шифрование невозможно | Предупреждение пользователя при подключении |
| Rate limits | Telegram: ~30 msg/сек общий, ~1 msg/сек в чат | Мост дросселирует, обрабатывает 429 с экспоненциальной задержкой |
| Безопасность токенов | Критические секреты | Зашифрованное хранение, доступ только владельцу пространства |

---

*Отчет основан на прямом чтении кода https://github.com/mautrix/telegram (пакеты `pkg/connector/`, `pkg/connector/store/`, `pkg/connector/ids/`, `pkg/connector/commands.go`, `ROADMAP.md`, `example-config.yaml`).  
Готов к использованию как чек-лист реализации. Каждый пункт можно закрывать коммитом по мере выполнения.*
