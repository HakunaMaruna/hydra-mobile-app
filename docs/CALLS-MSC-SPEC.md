# Спецификация звонков 1:1 (Hydra / msc)

Документ для агента, который будет реализовывать звонки в приложении.

## Контекст / текущее состояние

- **XMPP (сигналинг) уже работает**: ejabberd поднят на `msc` (`213.171.30.186`).
- **TURN/STUN (coturn) на `msc` поднят и работает** (`coturn` active/running, enabled).
- **DNS записи созданы**: `turn.hydrachat.online` и `stun.hydrachat.online` → `213.171.30.186`.
- **TLS сертификат для TURN** выпущен (Let's Encrypt) для `turn.hydrachat.online`.
- Старый `hydra-server` выведен из роли XMPP/Xray; ejabberd перенесён на `msc`.

## Ссылки (для агента)

- Спецификация (этот документ): https://github.com/HakunaMaruna/hydra-mobile-app/blob/main/docs/CALLS-MSC-SPEC.md
- Репозиторий приложения: https://github.com/HakunaMaruna/hydra-mobile-app
- XMPP сервер (сигналинг): `xmpp.hydrachat.online` / `213.171.30.186` (ejabberd, domain `localhost`, C2S `5222`)
- TURN/STUN:
  - `stun:turn.hydrachat.online:3478`
  - `turn:turn.hydrachat.online:3478?transport=udp`
  - `turn:turn.hydrachat.online:3478?transport=tcp`
  - `turns:turn.hydrachat.online:5349?transport=tcp`
- Jingle (XEP-0166): https://xmpp.org/extensions/xep-0166.html
- Jingle ICE-UDP transport (XEP-0176): https://xmpp.org/extensions/xep-0176.html
- XMPP external services discovery (XEP-0215, опционально): https://xmpp.org/extensions/xep-0215.html
- coturn: https://github.com/coturn/coturn

---

## 1) Архитектура звонков

Стек: **XMPP (сигналинг) + Jingle (протокол звонка в приложении) + ICE/STUN/TURN (медиа)**.

### Роли серверов

- **`msc` (213.171.30.186)** — XMPP сервер ejabberd (сигналинг)
  - XMPP domain (в конфиге ejabberd): `localhost`
  - MUC service: `conference.localhost`
  - C2S: `5222` (STARTTLS, cert `xmpp.hydrachat.online.pem`)
  - S2S: `5269`
  - HTTP (BOSH/WebSocket/Admin/Upload): `5280`
  - Upload URL (текущий): `http://213.171.30.186:5280/upload`

- **`msc` (213.171.30.186)** — планируемый TURN/STUN сервер (coturn) для медиа
  - Домен (после DNS): `turn.hydrachat.online` (опц. `stun.hydrachat.online`)
  - STUN/TURN: `3478/udp`, `3478/tcp`
  - TURN TLS: `5349/tcp`
  - Relay UDP диапазон: `50000-55000/udp` (рекомендуемый)

### Как проходит звонок 1:1

1. **Инициация (сигналинг через ejabberd)**
   - Клиент A нажимает «Позвонить».
   - Приложение создаёт WebRTC/ICE сессию, собирает ICE-кандидаты.
   - Клиент A отправляет XMPP stanza `Jingle session-initiate` (offer/SDP, codecs, ICE transport info) на JID клиента B.
   - ejabberd на `msc` доставляет IQ/stanza клиенту B.

2. **Ответ**
   - Клиент B получает offer, показывает входящий звонок.
   - После «Принять» отправляет `Jingle session-accept` (answer) обратно через ejabberd.
   - В процессе оба клиента обмениваются `transport-info` (ICE candidates) через XMPP.

3. **Установка медиа (ICE)**
   - Клиенты сначала пробуют прямой P2P (host candidates).
   - Если есть NAT, используют **STUN** для получения server-reflexive candidate.
   - Если прямой путь невозможен (симметричный NAT/CGNAT/файрвол), медиа идёт через **TURN relay**.
   - Сигналинг остаётся в XMPP, аудио/видео идёт по ICE (P2P или через TURN).

4. **Завершение**
   - Любая сторона отправляет `Jingle session-terminate`.
   - Клиенты закрывают PeerConnection/ICE-сессию.

---

## 2) Что реализовать в приложении (Jingle + WebRTC)

### Сигналинг (XMPP / Jingle)
Реализовать минимум для 1:1 звонка:
- `session-initiate` (offer)
- `session-accept` (answer)
- `transport-info` (обмен ICE candidates; trickle ICE желательно)
- `session-terminate` (завершение/отказ/ошибка)

Опционально (желательно):
- `session-info` (ringing, mute/hold)
- ICE restart / renegotiation
- таймауты (ringing/connect)
- обработка busy/offline/decline

### Медиа
- WebRTC PeerConnection (минимум аудио 1:1)
- ICE + DTLS-SRTP
- Кодек аудио: **Opus** (обязательно)
- Видео (опционально): VP8/H264
- Состояния UI: `calling / ringing / connecting / connected / reconnecting / ended / failed`

### Разрешения / платформа
- Android/iOS: микрофон (и камера если видео)
- Корректная работа с сетью (смена Wi‑Fi/LTE), обработка потери соединения

---

## 3) ICE servers (параметры для приложения)

### После регистрации DNS (основной вариант)
```json
{
  "iceServers": [
    { "urls": ["stun:turn.hydrachat.online:3478"] },
    {
      "urls": [
        "turn:turn.hydrachat.online:3478?transport=udp",
        "turn:turn.hydrachat.online:3478?transport=tcp",
        "turns:turn.hydrachat.online:5349?transport=tcp"
      ],
      "username": "<TURN_USERNAME>",
      "credential": "<TURN_PASSWORD>"
    }
  ]
}
```

### Временный вариант до DNS (для теста)
```json
{
  "iceServers": [
    { "urls": ["stun:213.171.30.186:3478"] },
    {
      "urls": [
        "turn:213.171.30.186:3478?transport=udp",
        "turn:213.171.30.186:3478?transport=tcp"
      ],
      "username": "<TURN_USERNAME>",
      "credential": "<TURN_PASSWORD>"
    }
  ]
}
```

---

## 4) DNS (создать владельцу домена)

Нужно создать A-записи (DNS у Spaceweb):
- `turn.hydrachat.online` -> `213.171.30.186`
- `stun.hydrachat.online` -> `213.171.30.186` (опционально, удобно)

Проверка после создания:
- `dig +short A turn.hydrachat.online`
- `dig +short A stun.hydrachat.online`

---

## 5) coturn на msc (настроено)

### Порты (UFW на msc) — открыты
- `3478/udp` (STUN/TURN UDP)
- `3478/tcp` (TURN TCP)
- `5349/tcp` (TURN TLS, turns)
- `50000:55000/udp` (relay ports)
- `80/tcp` используется Caddy (и использовался для certbot во время выпуска; настроены renewal hooks)

### TLS (для turns:5349) — настроено
- Let's Encrypt сертификат выпущен для `turn.hydrachat.online`
- Cert: `/etc/letsencrypt/live/turn.hydrachat.online/fullchain.pem`
- Key: `/etc/letsencrypt/live/turn.hydrachat.online/privkey.pem`
- Примечание: renewal hooks настроены в `/etc/letsencrypt/renewal-hooks/pre/stop-caddy.sh` и `/etc/letsencrypt/renewal-hooks/post/start-caddy.sh` (перезапускает coturn после обновления).

### Рекомендуемый режим авторизации
Использовать **`use-auth-secret`** (shared secret) и выдавать временные TURN credentials.
Это лучше, чем хранить статичный логин/пароль в приложении.

### Шаблон `/etc/turnserver.conf`
```conf
listening-port=3478
tls-listening-port=5349
listening-ip=0.0.0.0
relay-ip=213.171.30.186
external-ip=213.171.30.186

realm=turn.hydrachat.online
server-name=turn.hydrachat.online

fingerprint
use-auth-secret
static-auth-secret=<TURN_SHARED_SECRET_СГЕНЕРИРОВАТЬ>

cert=/etc/letsencrypt/live/turn.hydrachat.online/fullchain.pem
pkey=/etc/letsencrypt/live/turn.hydrachat.online/privkey.pem

min-port=50000
max-port=55000

no-multicast-peers
no-cli
log-file=/var/log/turnserver/turnserver.log
simple-log

# базовые лимиты (настроить по нагрузке)
total-quota=100
stale-nonce=600
```

**Важно:** `static-auth-secret` сгенерирован и хранится на сервере `msc`:
- `/root/turn-secret.env` (права 600)
- `/etc/turnserver.conf` (поле `static-auth-secret`)
Секрет **не коммитить** в репозиторий и не публиковать.

---

## 6) Временные TURN credentials (shared secret)

Если включён `use-auth-secret`, приложение/бекенд генерирует временные креды:

- `username = <unix_timestamp_expiry>:<user_id>`
- `password = base64(hmac_sha1(static_auth_secret, username))`

Параметры, которые нужны разработчику:
- `TURN_SHARED_SECRET` (секрет coturn)
- TTL (например 600–3600 секунд)
- место генерации кредов (клиент или бекенд; лучше бекенд/безопасный сервис)

Альтернатива (проще, но менее безопасно): статический `lt-cred-mech` пользователь/пароль в coturn.

---

## 7) Чеклист реализации для агента

- [x] Поднять coturn на `msc` и открыть порты
- [x] Создать DNS `turn.hydrachat.online` (и `stun.hydrachat.online` опц.)
- [x] Выпустить TLS cert для `turn.hydrachat.online`
- [x] Настроить `turnserver.conf` (realm, secret, certs, relay ports)
- [x] В приложении добавить ICE servers (STUN/TURN/TURNS)
- [x] Реализовать сигнализацию поверх XMPP-клиента (HGCALL1)
- [x] Реализовать WebRTC PeerConnection (audio 1:1)
- [x] Поддержать incoming/outgoing call UI и состояния звонка
- [x] Обработать terminate/reject/timeout/network errors
- [x] Добавить логи ICE/сигнализации для отладки
- [ ] Протестировать сценарии: Wi‑Fi↔Wi‑Fi, Wi‑Fi↔LTE, строгий NAT

---

## 8) Тестирование (после настройки coturn)

Базовые проверки:
- `turnutils_stunclient turn.hydrachat.online`
- `turnutils_uclient -T -u <user> -w <pass> turn.hydrachat.online` (для статических кредов) / тест с временными кредами

Проверки в приложении:
- звонок в одной сети (возможен direct P2P)
- звонок через мобильный интернет
- звонок при симметричном NAT (должен работать через TURN relay)
- проверка, что `turns:5349` работает в сетях, где UDP/TCP 3478 ограничены

---

## 9) Примечания

- ejabberd уже на `msc` и может доставлять Jingle-сигналинг (отдельный "модуль звонков" в ejabberd для этого не нужен).
- Для стабильных звонков в реальных сетях TURN обязателен практически всегда.
- coturn/DNS/TLS уже подняты; осталось реализовать звонки в приложении (Jingle + WebRTC ICE config).
