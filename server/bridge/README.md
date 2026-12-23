# Hydra Bridge (skeleton)

MVP-скелет моста внешних мессенджеров для Hydra.

## Что есть сейчас

- `bridge_db.py` — SQLite-схема и базовые операции (`bridge_*` таблицы).
- `bridge_crypto.py` — AES-256-GCM для шифрования сессий (ключ из `HG_BRIDGE_KEY`).
- `bridgebot.py` — XMPP control-plane бот (`/start /help /connect telegram /status /disconnect /cancel`).
- `bridge_service.py` — локальный HTTP skeleton (`/health`, `/status`, `/link/start`, `/link/cancel`, `/disconnect`).

Это **не** реальная Telegram-синхронизация. MTProto login/data-plane подключается на следующем этапе.

## Где живёт мост (прод)

- Отдельный сервис на том же VPS, где ejabberd/server-admin (`msc`).
- Код: `/opt/hydra-bridge/` (копия из `server/bridge/`).
- systemd: `hydra-bridge.service` (HTTP skeleton) и `hydra-bridgebot.service` (XMPP бот).
- БД: `/var/lib/hydra-bridge/bridge.db`.
- Секреты: `/etc/hydra-bridge/bridge.env` (права 600, не в git).

## Переменные окружения

- `HG_BRIDGE_DB` (default `/var/lib/hydra-bridge/bridge.db`)
- `HG_BRIDGE_KEY` — ключ шифрования сессий (base64/hex/passphrase; используется SHA-256 derivation для passphrase)
- `HG_BRIDGE_BIND` (default `127.0.0.1`)
- `HG_BRIDGE_PORT` (default `8790`)
- `HG_BRIDGE_DIR` (default `/opt/hydra-bridge`)
- `HG_XMPP_HOST` / `HG_XMPP_PORT` / `HG_XMPP_DOMAIN`
- `HG_BRIDGE_BOT_JID` (default `bridgebot@localhost`)
- `BRIDGE_ALLOWED_JIDS` — allowlist JID через запятую (пусто = все локальные)

## Быстрый локальный smoke (без XMPP)

```bash
python3 -m py_compile server/bridge/bridge_db.py server/bridge/bridge_crypto.py server/bridge/bridge_service.py server/bridge/bridgebot.py
HG_BRIDGE_DB=/tmp/bridge-test.db python3 server/bridge/bridge_service.py
curl http://127.0.0.1:8790/health
curl 'http://127.0.0.1:8790/status?owner_jid=alice@localhost'
```

## Деплой skeleton (осторожно)

1. Скопировать `server/bridge/` на сервер в `/opt/hydra-bridge/`.
2. Создать `/var/lib/hydra-bridge` и `/etc/hydra-bridge/bridge.env` (600).
3. Создать XMPP аккаунт `bridgebot@localhost` в ejabberd.
4. Установить systemd units и запустить сервисы.
5. Проверить `/health` и `/status`.

Реальный Telegram MTProto (phone+code+2FA, sync, send/receive) — следующий этап.
