# План усиления безопасности XMPP (Hydra / ejabberd)

Дата: 2026-04-16  
Статус: draft (план/бэклог)  
Основание: аудит конфига `msc` (ejabberd host-network, Caddy, PowerDNS) + проверка клиентского кода (`ConnectionManager`, OMEMO).

## Цель
Снизить риск перехвата/компрометации трафика и метаданных XMPP без ломки прод-сервисов (ejabberd/звонки/медиа).

## Текущее состояние (факт)

### Уже есть
- [x] C2S TLS обязателен: `ejabberd.yml` `starttls_required: true` (5222).
- [x] Клиент требует TLS: `SecurityMode.required` + проверка hostname сертификата (`ConnectionManager.java`).
- [x] OMEMO (XEP-0384, Signal/Smack) реализован в клиенте; есть UI fingerprint/устройств.
- [x] Базовые лимиты ejabberd: `max_stanza_size`, shaper, лимит сессий/offline.
- [x] Свой authoritative DNS: PowerDNS Auth на `msc` (`213.171.30.186:53`) для доменных записей.

### Риски / пробелы
- [x] S2S TLS сделан обязательным на `msc`: `s2s_use_starttls: required` (backup + reload_config, ejabberd 26.9.0 остался `started`).
- [x] Erlang/EPMD закрыты явно на `msc` (UFW deny на `enp3s0` для `4369/tcp` и `4370:4379/tcp`, IPv4+IPv6). Порты всё ещё слушают на host-network, но внешний доступ заблокирован правилом (defense in depth).
- [~] SCRAM не включён принудительно (риск локаута). Факт: ejabberd 26.9.0, SQL backend `pgsql`, таблица `users` имеет поля SCRAM, но текущие пароли хранятся как plain (проверено по типу/длине, без вывода секретов). Нужна миграция/окно: включать `auth_password_format: scram` только после плана конвертации и тестового аккаунта.
- [x] Права ужесточены на `msc`: `/opt/haligali/ejabberd/ejabberd-pgsql.yml` и `/opt/ejabberd/ejabberd-conf/ejabberd.yml` -> `640 root:9000`; PEM -> `640 root:root`. Секреты остаются в конфиге (требование ejabberd), но доступ ограничен.
- [x] DNS privacy контур подготовлен: `msc` оставлен как authoritative PowerDNS; `rknfuck` (`94.249.180.207`, `rknfuck.h2onetwork.pro`) используется как DoH/DoT resolver (dnsproxy + Caddy + LE cert). DoH `200`, DoT TLS OK.
- [ ] Защита метаданных не внедрена (Tor/hidden service/metadata reduction) — пока исключено из ближайшего scope.
- [ ] `loglevel: info` нормален сейчас, но повышение до debug/5 опасно (утечка содержимого/секретов в логи).

## Приоритеты

### P0 — безопасные быстрые шаги (прод, без изменения UX)
- [x] **P0.1 Бэкап перед изменениями**
  - Бэкап сделан: `/root/hg-sec-backup-20261222-184653` на `msc` (ejabberd.yml, Caddyfile, ufw, ss, docker inspect).
  - Бэкап сделан: `/root/hg-sec-backup-20261222-155157` на `rknfuck` (Caddyfile, dnsproxy unit, ufw/iptables/ss).

- [x] **P0.2 Закрыть Erlang/EPMD снаружи (явно)**
  - Цель: `4369` и `4370-4379` недоступны извне; доступны только localhost/внутренний контур.
  - Варианты (выбрать минимально рискованный): UFW deny/reject на public iface для 4369/4370-4379; либо bind на 127.0.0.1 через конфиг/запуск ejabberd; либо firewall на docker/host-network уровне.
  - Проверка: снаружи порты закрыты; локально ejabberd работает; логин/сообщения/звонки OK.
  - Риск: неправильное правило может сломать кластер/внутренние связи (у нас single-node — низкий риск).

- [x] **P0.3 Сделать S2S TLS обязательным**
  - Изменить `s2s_use_starttls: optional` -> `required` (не `required_trusted`, если нет готового доверия к CA-пирам).
  - Проверка: локальные C2S не затронуты; S2S с TLS работает; нет неожиданных ошибок federation (если federation не критична — принять риск).
  - Откат: вернуть `optional` + рестарт ejabberd.

- [~] **P0.4 Зафиксировать безопасное хранение паролей (SCRAM)**
  - Проверить текущий формат в БД/конфиге для ejabberd 26.x.
  - Настроить SCRAM (`scram_sha256`/`scram_sha512` или совместимый параметр версии) + план миграции существующих пользователей.
  - Проверка: существующие пользователи логинятся; новые пароли пишутся в SCRAM; бэкап БД до изменения.
  - Риск: неверный формат/миграция может сломать логин. Делать только после бэкапа и проверки на тестовом аккаунте.

- [x] **P0.5 Права на конфиги/секреты**
  - Ограничить доступ к `ejabberd.yml`, PEM, backup-файлам (`640/600`, owner/group по сервису).
  - Проверить, что секреты не копируются в лишние backup/логи.
  - Не печатать секреты в отчётах.

### P1 — усиление XMPP/операционки
- [x] **P1.1 Явная политика SASL/TLS**
  - В `ejabberd.yml` добавлен `disable_sasl_mechanisms: [DIGEST-MD5, X-OAUTH2]` (SCRAM/PLAIN-over-TLS остаются). Reload OK.
  - Логи подтверждают SCRAM-SHA-1 auth для клиентов.

- [x] **P1.2 Политика логов и приватности**
  - `loglevel: info` подтверждён; debug не включался. (Ротация — штатная конфигурация контейнера/хоста, отдельного изменения не требовалось.)

- [ ] **P1.3 Anti-abuse/шэйперы/лимиты**
  - Проверить shaper/rate-limit на auth/register/message flood, mod_block_strangers/антиспам при необходимости.
  - Сверить с panel API rate limits (уже усилены) — без дублирующего ложного чувства защиты.

- [x] **P1.4 TURN hardening**
  - Бэкап `/etc/turnserver.conf.bak.*`. Добавлены `no-loopback-peers` и `denied-peer-ip` для loopback/private/reserved диапазонов (anti-SSRF relay). `coturn` перезапущен, active, порты 3478/5349 слушают.

- [x] **P1.5 Мониторинг/алерты (базовый)**
  - На `msc` установлен `/usr/local/bin/hg-healthcheck.sh` + cron `*/5 * * * *` (лог `/var/log/hg-healthcheck.log`). Проверяет ejabberd, panel API health, caddy container, coturn, powerdns, disk>=90%.

### P2 — клиент/E2EE (после серверного P0)
- [ ] **P2.1 OMEMO trust UX аудит**
  - Подтвердить fail-closed при смене fingerprint (код заявляет это).
  - Добавить явный UX для changed/new fingerprint в критичных чатах.

- [x] **P2.2 No-silent-plaintext (код-аудит + фикс логов)**
  - Аудит 1:1/MUC путей: отправка fail-closed при отсутствии ключа/OMEMO (`not sending plaintext`, `text not sent`, `media not sent`).
  - Исправлены вводящие в заблуждение логи `falls back to plaintext` -> `fail closed` в MUC ветках (`XmppManager.java`). CI проверит сборку.

- [ ] **P2.3 Верификация контактов**
  - Улучшить видимость QR/fingerprint verification (SAS-like ceremony).

- [ ] **P2.4 Device hygiene**
  - Проверить удаление/ревокацию старых OMEMO устройств, поведение после reinstall.

## DNS план (кандидаты: `rknfuck` / польский VPN-сервер)

### Факты
- На `msc` стоит **PowerDNS Authoritative** (роль: обслуживать DNS-зоны/записи домена). Это корректно.
- Текущий PowerDNS **не решает** приватность DNS клиентов: это не DoT/DoH resolver.
- `rknfuck` в текущем окружении недоступен по SSH (alias не настроен) — доступ/роль нужно подтвердить.
- Польский сервер для VPN назван пользователем как кандидат; SSH-алиас/параметры доступа в текущем окружении не найдены (допущение: доступ есть у владельца).

### Рекомендация
- [ ] **DNS-A: оставить authoritative DNS на `msc`** (или явно задокументировать текущую схему primary/secondary).
- [ ] **DNS-B: не переносить authoritative-зону на VPN/DNS-кандидат вслепую**. Сначала определить роль (authoritative secondary / private resolver / DoT endpoint).
- [x] **DNS-C (рекомендуемый вариант): `rknfuck` (польский VPN/infra сервер) используется как отдельный private resolver + DoT/DoH endpoint** для клиентов/инфры, а authoritative оставлен на `msc`.
  - Почему подходит: уже используется как VPN-инфра, логично размещать там resolver для privacy/censorship-resilient контура.
  - ПО: `Unbound` (предпочтительно как рекурсор) или `PowerDNS Recursor`; фронт DoT/DoH (nginx/caddy/dnsdist) при необходимости.
  - Ограничения: слушать только нужные интерфейсы; firewall/ACL (не open resolver), rate-limit, минимальные логи, мониторинг.
- [ ] **DNS-D: клиентская сторона**
  - Android: Private DNS (DoT hostname) в настройках системы / продуктовая инструкция.
  - Не хардкодить обходные DNS в APK без продуктового решения.
- [x] **DNS-E: разделение ролей**
  - Authoritative (зоны домена, `msc`) и Recursive/Privacy resolver (DoH/DoT, `rknfuck`) разделены.
  - На `rknfuck` 8053 закрыт снаружи iptables-правилом + добавлен `dnsproxy-firewall.service` (persist). Публично только 80/443/853.

### Решение по кандидатам (предварительное)
- **Польский VPN-сервер — лучший кандидат для resolver/DoT** (роль privacy/DNS), при условии контроля доступа и firewall.
- **`rknfuck`** — запасной кандидат, если он более доступен/стабилен под эту роль.
- **`msc`** — оставить authoritative DNS зоны.
- Нельзя: делать open resolver, смешивать роли без ACL, или переносить зону без проверки NS/TTL/secondary.

## Порядок внедрения (рекомендуемый)
1. P0.1 бэкап.
2. P0.2 закрыть 4369/4370-4379.
3. P0.3 S2S required.
4. P0.5 права на конфиги.
5. P0.4 SCRAM (после теста на staging/тест-аккаунте).
6. P1 проверки (логи/TURN/лимиты).
7. DNS-C/D отдельным этапом (после подтверждения доступа к `rknfuck`).

## Проверки после каждого изменения
- `systemctl`/docker status сервисов.
- `ss -ltnp` (порты).
- Логин XMPP (c2s), отправка/получение 1:1, MUC, OMEMO.
- Медиа upload/download, звонки (TURN).
- `ejabberdctl status` / логи ejabberd/coturn/caddy.
- Нет деградации HTTPS/panel.

## Не делать без отдельного окна/бэкапа
- Не менять auth/SCRAM без backup БД и тестового аккаунта.
- Не блокировать DNS/53 глобально.
- Не включать debug-логи на проде надолго.
- Не переносить authoritative DNS без проверки зоны/NS/TTL.


## Выполнено (2026-04-16)

### msc (ejabberd)
- Бэкап: `/root/hg-sec-backup-20261222-184653`.
- `s2s_use_starttls` переключён `optional -> required` в `/opt/haligali/ejabberd/ejabberd-pgsql.yml` (фактический source bind-mount для контейнера), выполнен `ejabberdctl reload_config`, статус `started`.
- Обнаружена и исправлена рассинхронизация конфига: `/opt/ejabberd/ejabberd-conf/ejabberd.yml` был 0-byte, а контейнер использовал file-mount `/opt/haligali/ejabberd/ejabberd-pgsql.yml`; конфиги синхронизированы.
- UFW: добавлены явные deny на `enp3s0` для `4369/tcp` и `4370:4379/tcp` (IPv4+IPv6).
- Права: `ejabberd-pgsql.yml`/conf `640 root:9000`, PEM `640 root:root`.
- Проверки после изменений: `ejabberdctl status` started, `hg-server-admin-api /api/health` 200.
- SCRAM: **не включался** (пароли в БД plain; принудительное включение без миграции рискованно).

### rknfuck (DNS DoH/DoT)
- Бэкап: `/root/hg-sec-backup-20261222-155157`.
- Проверено: `dnsproxy/caddy/xray/dnsproxy-restart.timer` active; DoH 200; DoT TLS OK.
- Hardening: закрыт внешний доступ к backend `8053/tcp` (iptables DROP для не-localhost, IPv4+IPv6); добавлен `dnsproxy-firewall.service` (enabled) для persistence. DoH через Caddy работает.
- Роль подтверждена: resolver DoH/DoT (не authoritative, не open resolver на :53).

### Осталось (требует продуктового окна/клиентского релиза)
- [~] SCRAM миграция хранения паролей (P0.4) — в SQL сейчас plain, но SASL SCRAM-SHA-1 работает; принудительная конвертация без тестового окна рискованна.
- [x] P1.1/P1.2/P1.4/P1.5 закрыты (SASL weak disabled, loglevel info, TURN anti-SSRF, healthcheck cron). P1.3 базово покрыт существующими shaper/limit/register deny.
- [x] P2.2 код-аудит: 1:1/MUC fail-closed; misleading logs исправлены.
- [~] P2.1/P2.3/P2.4 (OMEMO changed-fingerprint UX/верификация/device hygiene) — требует продуктового UX решения и релиза APK через GitHub Actions.
- [x] S2S `required` включён и наблюдается.
- [~] Erlang dist bind localhost не менялся на уровне erl args; внешний доступ закрыт firewall deny.
