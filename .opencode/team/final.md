# Hydra: смена/сброс пароля и 2FA (TOTP) — финализация

Дата: 2026-12-30 (UTC). Репозиторий: `/tmp/opencode/hydra-check`, ветка `main`.
Статус: backend задеплоен на прод (`msc`), live-интеграция 34/34 OK; Android скомпилирован (без сборки APK); открытый внешний блокер — SMTP-учётные данные.

## 1. Архитектура

- **Хранение учёток**: пароль/аутентификация остаются в `ejabberd` (`haligali-ejabberd`), проверка/смена — через `ejabberdctl check_password` / `change_password` (секрет передаётся через stdin, не в argv). При сбросе/смене пароля с опцией «завершить другие сессии» активные сессии сбрасываются через `core.kick_user`.
- **Модуль безопасности приложения**: `server-admin/hg_panel/account_security.py`
  - SQLite `/var/lib/hg-server-admin/account-security/account_security.db` (root:root, 0700/0600, WAL): `users`, `email_codes`, `backup_codes`, `rate_limits`, `audit_log`.
  - Секреты TOTP шифруются Fernet-ключом `/etc/hg-server-admin/security.key` (root, 0600, автосоздание 32 байта).
  - Коды подтверждения email (6 цифр, 15 мин, 5 попыток, одноразовые), backup-коды (10 шт. `XXXX-XXXX`, одноразовые), хеши — PBKDF2-SHA256 120k с индивидуальной солью.
  - TOTP: RFC 6238, SHA1, 30 с, 6 цифр, окно ±1, защита от replay через `totp_last_counter`.
  - Пароль: 8–256 символов, минимум буква + цифра; управляющие символы запрещены.
- **API** (`server-admin/api.py`, публичные маршруты добавлены в allowlist и Caddy `@auth`):
  - Публичные: `POST /api/auth/login/check`, `/api/auth/login/verify`, `/api/auth/password/forgot`, `/api/auth/password/reset`.
  - С Basic-auth (`/api/me/security*`, panel.hydrachat.online): `GET /api/me/security`; `POST /password/change`, `/email/send`, `/email/verify`, `/totp/setup`, `/totp/enable`, `/totp/disable`, `/backup-codes/regenerate`.
  - Ответы forgot/reset/login не раскрывают существование аккаунта; forgot отправляет письмо в фоновом daemon-thread (без тайминг-разницы и блокировки HTTP).
- **Email**: `SMTP_*` из env/systemd EnvironmentFile (`SMTP_HOST`, `PORT`, `USER`, `PASSWORD`, `FROM`, `STARTTLS/SSL`, `TIMEOUT`), пример — `server-admin/account-security.env.example`. Без конфигурации email/send возвращает `503 email_unavailable`, forgot остаётся generic `200`.
- **Android**:
  - `AccountSecurityApi` — HTTPS-клиент (panel.hydrachat.online для `/api/me/security*` с Basic-auth текущего аккаунта; hydrachat.online для публичных auth-эндпоинтов). Строгий парсинг JSON/`ok` (fail-closed).
  - `LoginActivity` — «Забыли пароль?», 2FA-шаг после проверки пароля (TOTP или backup code), fail-closed при network/5xx/429, авто-вход не выжигает rate-limit (15 с/≤8 попыток проверки, кэш успешной проверки).
  - `SettingsActivity` → раздел **«Приватность и безопасность»**: блоки «Пароль» (смена с обновлением сохранённого пароля и предупреждением о других сессиях), «Почта для восстановления» (привязка/подтверждение, состояния «не привязана/подтверждена»), «Двухфакторная аутентификация (2FA)» (QR + ручной секрет, ввод 6-значного кода, одноразовый показ backup-кодов с копированием, перегенерация, отключение с подтверждением паролем/кодом), плюс существующий блок «Заблокированные». При ошибке статуса — заметка и «Повторить», строки отключаются.
  - Строки RU/EN (`values/strings.xml`, `values-en/strings.xml`), стили/иконки Hydra, `AppDialogs`/`ModalUi`, без запрещённых слов в пользовательских текстах.

## 2. Изменения (файлы)

Backend:
- `server-admin/hg_panel/account_security.py` (новый, ~1006 строк)
- `server-admin/api.py` (маршруты/allowlist/аудит; в прод задеплоены только security-блоки поверх текущего прод-api)
- `server-admin/Caddyfile` (публичные auth-маршруты на hydrachat.online / hydra.h2onetwork.pro / app.hydrachat.online)
- `server-admin/tools/test_account_security.py` (25 тестов)
- `server-admin/account-security.env.example`

Android:
- `app/src/main/java/com/haligali/messenger/util/AccountSecurityApi.java` (новый)
- `app/src/main/java/com/haligali/messenger/XmppManager.java` (`setSavedPassword`)
- `app/src/main/java/com/haligali/messenger/ui/LoginActivity.java`
- `app/src/main/java/com/haligali/messenger/ui/SettingsActivity.java`
- `app/src/main/res/layout/activity_login.xml`
- `app/src/main/res/layout/activity_settings_detail.xml`
- `app/src/main/res/values/strings.xml`, `app/src/main/res/values-en/strings.xml`

Прод (`msc`):
- Backup: `/root/backup-account-security-v2-20261230-173640/` (api.py, hg-ejabberd-admin-api.py, account_security.py, Caddyfile, старые DB/key).
- Обновлены `/opt/haligali-server-admin/api.py` и `/usr/local/bin/hg-ejabberd-admin-api.py` (идентичны), `/opt/haligali-server-admin/hg_panel/account_security.py`.
- Создан root-only каталог `/var/lib/hg-server-admin/account-security/` (0700), БД 0600, ключ `/etc/hg-server-admin/security.key` 0600. Старая пустая БД перемещена в backup.
- Сервис `hg-server-admin-api.service` перезапущен, active; Caddy уже содержит auth-маршруты (обновлён ранее), `panel_noauth=401`, `forgot=200`.

## 3. Как проверено

- Backend unit tests: `PYTHONPATH=server-admin python3 -m unittest discover -s server-admin/tools -p 'test_account_security.py' -v` → **25 OK**; `py_compile` OK. Финальная версия `account_security.py` (доп. guard пустого email и выравнивание тайминга forgot_password через dummy PBKDF2) передеплоена, сервис active.
- Android compile: `./gradlew compileHydraDebugJavaWithJavac --offline` → **BUILD SUCCESSFUL** (APK не собирался, `assemble`/`build` не запускались).
- Статические проверки: XML well-formed; все `R.string`/ID найдены; 99 новых ключей (`security_*` + privacy) есть в RU и EN; запрещённых слов (XMPP/ejabberd/Jabber/JID) в новых строках нет.
- **Live-интеграция на проде** временным XMPP-пользователем (создан и удалён после теста; вывод без паролей/секретов): **34/34 PASS**, в т.ч.:
  - статус без auth 401, с auth 200; login/check без 2FA;
  - смена пароля: неверный текущий 403, слабый 400, успех 200, старый пароль 401, новый 200; повторная смена с `logoutOther`;
  - email/send: неверный формат 400, при отсутствии SMTP 503 `email_unavailable`; email/verify неверный код 400;
  - 2FA: setup (secret + otpauth), enable с неверным кодом 400, enable с TOTP 200 + 10 backup-кодов; login/check требует 2FA; неверный код 401; вход по TOTP 200; replay того же кода 401; backup code 200 и одноразовость; regenerate (неверный пароль 403, успех 200, новый код работает); disable с неверным подтверждением 403, с TOTP 200, статус 2FA выключена;
  - forgot для неизвестного/существующего — одинаково 200 `{ok:true}`; reset неверный код/слабый пароль — 400.
- Аудит в БД: события смены пароля, email, TOTP setup/enable/disable/failed, backup-code used/regenerated, login_2fa ok/failed пишутся без секретов (проверено, тестовые строки удалены).
- Регрессия обычного входа без 2FA: live login/check для пользователя без 2FA → `totpRequired=false`; Android-поток при `totpRequired=false` идёт в обычный XMPP-вход.

## 4. Меры безопасности

- Rate limit на всех чувствительных endpoint’ах (DB-backed, IP/аккаунт): login check 60/5 мин, login verify 8/15 мин на пользователя + IP-лимит, forgot 5/ч IP, reset 15/ч, change 20/ч, email/send 10/ч, TOTP/backup операции с лимитами; очистка старых записей rate_limits (>1 сут) и audit_log (retention 180 сут).
- Одноразовые коды email (TTL 15 мин, 5 попыток, инвалидация при новом запросе и после использования), смена email не сбрасывает старый подтверждённый адрес до подтверждения нового.
- TOTP/backup-коды одноразовые, защита от replay по counter; секреты TOTP шифруются Fernet; PBKDF2 для кодов/backup; SQL параметризован; пароли/коды/секреты не логируются и не возвращаются в ошибках; аудит без секретов.
- Пароли в ejabberdctl передаются через stdin; управляющие символы и слишком слабые пароли отклоняются.
- Android: секреты не логируются, сохранённый пароль обновляется через SecretBox, backup-коды копируются с `EXTRA_IS_SENSITIVE` (API 33+), 2FA fail-closed.

## 5. Ограничения и следующие шаги

1. **SMTP на проде не настроен** (нет учётных данных; на сервере нет MTA/ключей, MX домена — SpaceWeb). Пока письма с кодами не отправляются (`email/send` → 503, forgot отвечает generic 200). Нужно от владельца: SMTP-доступ (рекомендуется `smtp.spaceweb.ru`, ящик вида `no-reply@hydrachat.online`) → прописать `SMTP_*` в root-only `/etc/hg-server-admin/account-security.env` (chmod 600) и подключить через systemd drop-in `EnvironmentFile=`, перезапустить `hg-server-admin-api.service`, проверить письмо. Код и тесты SMTP уже готовы.
2. **Runtime UI-проверка на устройстве/эмуляторе не выполнялась**: локальная сборка APK запрещена правилами; нужна beta-сборка через GitHub Actions после коммита/пуша (сейчас в рабочем дереве есть и чужие незакоммиченные изменения — коммитить/пушить без явного запроса не стал).
3. Rate-limit/аудит на проде проверены функционально; нагрузочные/брутфорс-тесты не запускались (щадящий режим прода).
4. M5 из cross-review (дублирование modal-хелперов, размер SettingsActivity ~1400 строк) осознанно не рефакторился, чтобы не рисковать стабильностью; мелкие accessibility-ниты (46dp кнопки, дубль contentDescription, QR/Keystore в UI-потоке) не блокируют релиз.

## Почтовый сервер и Webmail (2026-12-30)

- На проде `msc` подняты Postfix 3.6.4 + Dovecot 2.3.16 (виртуальные ящики `/var/vmail`, LMTP-доставка) и веб-почта Roundcube 1.5.0 («Hydra Почта»).
- Webmail доступен по адресу: `https://panel.hydrachat.online/webmail/` (Apache только на `172.17.0.1:8088`, проксируется Caddy). В панели добавлен раздел «Почта»: статус сервисов, создание/смена пароля/удаление ящиков, ссылка на веб-почту.
- Приложение отправляет письма через локальный Postfix (`SMTP_HOST=127.0.0.1`, порт 25, без TLS/авторизации) через root-only `/etc/hg-server-admin/account-security-mail.conf` и systemd drop-in; сервис `hg-server-admin-api.service` перезапущен. В `send_mail` добавлены `Date` и `Message-ID`.
- Проверено: локальная доставка с чтением кода из Maildir, полный цикл verify email / forgot / reset, внешняя доставка на GuerrillaMail (status=sent, письмо получено), вход в Roundcube, API панели (создание/смена пароля/удаление ящика), веб-почта и панель отвечают 200, API без авторизации — 401. Тестовые ящики и данные удалены, очередь пуста, сервисы active.
- Ограничение: публичный DNS домена `hydrachat.online` остаётся на SpaceWeb (MX `mx1/mx2.spaceweb.ru`, SPF `include:_spf.spaceweb.ru`, нет `mail.hydrachat.online`, PTR, DMARC), доступа к DNS нет. Исходящая почта работает, но строгие провайдеры могут класть её в спам; внешняя входящая почта на `@hydrachat.online` идёт на MX SpaceWeb, а не на наш сервер. Для полного владения доменной почтой нужно поменять MX/SPF/PTR/DKIM в DNS (SpaceWeb/Cloud.ru).
- Бэкапы: `/root/backup-webmail-20261230-180532/`, `/root/backup-caddy-webmail-*`, `/root/backup-panel-mail-20261230-180306/`, `/root/backup-mail-final-20261230-180908/`, `/root/backup-mail-deploy-20261230-145702/`.
