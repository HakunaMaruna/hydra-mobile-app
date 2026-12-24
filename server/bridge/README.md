# Hydra Bridge (MVP backend)

MVP-скелет/бэкенд моста внешних мессенджеров для Hydra.

## Что есть сейчас

- `bridge_db.py` — SQLite-схема и операции (`bridge_*` таблицы): аккаунты, зашифрованные сессии, login state, dialog cache, room mapping, message dedup.
- `bridge_crypto.py` — AES-256-GCM для шифрования сессий/временных login-данных (ключ из `HG_BRIDGE_KEY`).
- `tg_client.py` — обёртка над Telethon (если установлен) + mock-режим (`BRIDGE_TG_MOCK=1`) для тестов без SMS/сети.
- `bridgebot.py` — XMPP control-plane бот (`/start /help /connect telegram /status /disconnect /cancel`).
- `bridge_service.py` — локальный HTTP API (127.0.0.1) для control-plane.
- `bridge_worker.py` — долгоживущий relay-воркер: держит Telethon-сессию владельца и XMPP-бота, зеркалит сообщения и медиа между выбранными чатами Telegram и MUC-комнатами Hydra в обе стороны, бэкфиллит последние сообщения, синхронизирует названия и фото комнат.
- `bridge_xmpp.py` — утилиты создания MUC-комнат/прав/метаданных через ejabberdctl.

Пространство `Telegram` (приватное) и комнаты создаются при синхронизации выбранных чатов (`/sync`). Комнаты без E2EE: сообщения передаются открытым текстом (шифруются только транспортные соединения), медиа — в формате Hydra `HGMEDIA1:` с AES-GCM-блобом на медиасервере Hydra; ключ передаётся в самом сообщении.

## HTTP API (bridge_service.py)

- `GET /health`
- `GET /status?owner_jid=<jid>&provider=telegram`
- `POST /link/start` `{owner_jid, provider:"telegram", phone}`
- `POST /link/code` `{owner_jid, provider:"telegram", code_hash, code}`
- `POST /link/password` `{owner_jid, provider:"telegram", code_hash, password}`
- `POST /link/cancel` `{owner_jid, provider:"telegram"}`
- `GET /dialogs?owner_jid=<jid>&provider=telegram&refresh=1&limit=50`
- `POST /dialogs/select` `{owner_jid, provider:"telegram", chat_ids:[...], enabled:true|false}`
- `POST /sync` `{owner_jid, provider:"telegram", limit:50}` — MVP: refresh dialogs + deterministic room mappings
- `POST /disconnect` `{owner_jid, provider:"telegram"}`

Все операции привязаны к `owner_jid + provider=telegram`. Секреты/сессии и временные login-данные шифруются через `bridge_crypto`.

## Mapping / dedup

- Детерминированный room JID: `hydra-tg-<kind><id>@conference.localhost`
  - `u` user/dm, `c` chat/group, `s` supergroup, `ch` channel
- Таблица `bridge_room_map` хранит связь `account + external_chat_id -> room_jid`.
- Таблица `bridge_messages` хранит уникальный mapping/dedup (`account + chat + external_msg_id + direction`).

## Mock mode (для тестов)

```bash
export BRIDGE_TG_MOCK=1
export HG_BRIDGE_KEY=test-secret-key
export HG_BRIDGE_DB=/tmp/bridge-test.db
python3 server/bridge/bridge_service.py
```

Mock login: любой телефон -> `/link/start` вернёт `code_hash`; код `12345` (любой, кроме спец.) подтверждает вход; код `000000` требует пароль; `999999` = неверный код.

## Real mode (Telethon)

Требуется установленный `telethon` и env:
- `TG_API_ID`
- `TG_API_HASH`
- `HG_BRIDGE_KEY`

Ограничение MVP: HTTP-сервис stateless; для реального MTProto flow pre-auth session сохраняется в зашифрованном login_state, но production-надёжность (reconnect/worker/фоновая синхронизация) требует следующего этапа (`bridge_worker`/долгоживущий клиент).

## Где живёт мост (прод)

- Отдельный сервис на том же VPS, где ejabberd/server-admin (`msc`).
- Код: `/opt/hydra-bridge/` (копия из `server/bridge/`).
- systemd: `hydra-bridge.service` (HTTP API), `hydra-bridge-worker.service` (relay Telegram<->XMPP) и `hydra-bridgebot.service` (XMPP бот).
- Прокси для Telegram: SOCKS5 на `127.0.0.1:1080` (`rknfuck-socks.service`, SSH-туннель до rknfuck) — задаётся `TG_PROXY=socks5://127.0.0.1:1080` в env моста.
- БД: `/var/lib/hydra-bridge/bridge.db`.
- Секреты: `/etc/hydra-bridge/` (файл env, права 600, не в git).

## Переменные окружения

- `HG_BRIDGE_DB` (default `/var/lib/hydra-bridge/bridge.db`)
- `HG_BRIDGE_KEY` — ключ шифрования сессий (base64/hex/passphrase; используется SHA-256 derivation для passphrase)
- `HG_BRIDGE_BIND` (default `127.0.0.1`)
- `HG_BRIDGE_PORT` (default `8790`)
- `HG_MUC_DOMAIN` (default `conference.localhost`)
- `BRIDGE_TG_MOCK=1` — mock Telegram без Telethon/сети
- `TG_API_ID` / `TG_API_HASH` — для real Telethon
- `HG_XMPP_HOST` / `HG_XMPP_PORT` / `HG_XMPP_DOMAIN`
- `HG_BRIDGE_BOT_JID` (default `bridgebot@localhost`)
- `BRIDGE_ALLOWED_JIDS` — allowlist JID через запятую (пусто = все локальные)

## Быстрый smoke

```bash
python3 -m py_compile server/bridge/*.py
python3 -m unittest discover -s server/bridge -p 'test_*.py' -v

# mock service
BRIDGE_TG_MOCK=1 HG_BRIDGE_KEY=test-secret-key HG_BRIDGE_DB=/tmp/bridge-test.db python3 server/bridge/bridge_service.py
curl http://127.0.0.1:8790/health
curl 'http://127.0.0.1:8790/status?owner_jid=alice@localhost'
```
