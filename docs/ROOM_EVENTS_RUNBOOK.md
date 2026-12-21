# Runbook: проверка room events на живом сервере (Hydra)

Цель: быстро проверить, что `mod_hg_room_events` доставляет события комнат (`destroy/member_joined/member_left/settings/role_changed/ban`) клиентам после деплоя/изменений.

## 1. Предусловия

- Доступ к серверу `msc` (SSH) и к ejabberd-контейнеру/ноде.
- Рабочий `hg-server-admin-api` и модуль `mod_hg_room_events` (beam в ebin/bind-mount).
- Тестовые аккаунты XMPP (владелец + участник) и тестовая комната.
- Клиент Hydra с включённым диагностическим логом (`DiagLog`) или интеграционные тесты 3.2.x.

## 2. Быстрая проверка после деплоя

```bash
# На msc: контейнер ejabberd поднят
docker ps | grep ejabberd

# Модуль загружен (имя может отличаться по сборке)
docker exec -it ejabberd ls /opt/ejabberd/.ejabberd-modules/*/ebin 2>/dev/null || true
docker exec -it ejabberd ls /home/ejabberd/conf/modules 2>/dev/null || true

# Логи ejabberd (события room events)
docker logs --since=10m ejabberd | grep -i "hg_room_events\|room_destroyed\|member_"
```

Ожидание: нет crash/stacktrace по `mod_hg_room_events`; при событиях есть info-лог с op/room/recipients/ts.

## 3. Smoke на живой комнате

1. Создать тестовую комнату (через API/клиент).
2. Подключить 2 клиентов к комнате.
3. Выполнить действия и проверить получение headline JSON:

| Действие | Ожидаемый `op` | Ключевые поля |
|---|---|---|
| join пользователя | `member_joined` | `jid`, `by`, `count`, `ts` |
| leave пользователя | `member_left` | `jid`, `by`, `count`, `ts` |
| смена title/description | `settings` | `jid`, `fields.title/description`, `ts` |
| смена роли/affiliation | `role_changed` | `jid`, `user`, `affiliation`, `role`, `by`, `ts` |
| бан (outcast) | `role_changed` + `ban` (жертве) | `jid`, `user`, `affiliation=outcast`, `ts` |
| destroy комнаты | `destroy` | `jid`, `ts` |

Проверка на клиенте: в `DiagLog`/логах XMPP listener видно `op=...` для нужной комнаты; UI обновляет состояние (счётчик/настройки/удаление/бан).

## 4. Проверка batch/dedup

- Массовая операция (несколько join/leave или банов) должна приходить как `{"op":"batch","events":[...]}` либо как серия событий с дедупом на клиенте.
- Повтор одного и того же события с тем же `ts` не должен применять состояние повторно (`RoomEventRules.isNewer`).
- Одиночное событие может приходить в legacy flat-формате (без batch) — это нормально.

## 5. Интеграционные тесты (3.2.x)

Тесты пропускаются без живого сервера. Для реального прогона:

```bash
export HG_IT_XMPP_HOST=msc.example
export HG_IT_XMPP_PORT=5222
export HG_IT_XMPP_USER=...
export HG_IT_XMPP_PASS=...
export HG_IT_VICTIM_USER=...
export HG_IT_VICTIM_PASS=...
export HG_IT_API_BASE=https://msc.example:8787
./gradlew :app:testAliceDebugUnitTest --tests '*RoomDeleteCycleTest' --tests '*RoomBanTest' --tests '*RoomLeaveTest'
```

> Локальная APK-сборка запрещена политикой проекта; unit/integration JVM тесты запускать только когда это уместно и не нарушает ограничение на APK build. В CI/на стенде — через согласованный pipeline.

## 6. Rollback

Если после деплоя события не доходят/ломают клиентов:

1. **Остановить blast radius:** не выполнять массовые destroy/ban операции.
2. **Вернуть предыдущий beam/конфиг:**
   - если деплой через bind-mount: заменить `mod_hg_room_events.beam` (и `hg_room_events_json.beam`) на предыдущие из бэкапа, перезапустить ejabberd контейнер;
   - если через image: откатить тег/образ на предыдущий.
3. **Проверить здоровье:** `docker logs`, подключение клиентов, join/leave в тестовой комнате.
4. **Убедиться, что клиенты деградируют безопасно:** без событий клиент всё ещё должен синхронизироваться через каталог/refresh (TTL/pagination/version sync), только с задержкой.
5. **Зафиксировать инцидент:** op/room/ts, стек, версия beam, версия ejabberd.

## 7. Что считать успехом

- События доставляются только аффилированным участникам комнаты.
- `destroy/ban/settings/role_changed/member_joined/member_left` наблюдаются на живой комнате.
- Нет crash-loop ejabberd.
- Клиент применяет события идемпотентно (повтор ts не ломает состояние).
- После rollback базовый чат/каталог работают.
