# Исследование производительности Hydra (статический анализ)

Дата: 2026-12-19
Ветка: `fix/group-channel-types` (локально), база `origin/main` (778530a)
Методика: чтение кода + поиск горячих путей. **Профилировщик не запускался** (нет настроенного JDK/Android-набора в окружении; APK локально собирать запрещено правилами проекта). Это гипотезы по коду, требующие подтверждения профилем (Perfetto/Android Studio Profiler) на реальном устройстве.

---

## 1. Как устроен старт и основные горячие пути

- `App.onCreate()` (app/src/main/java/com/haligali/messenger/App.java): DiagLog, Notifier, ThemePrefs, Smack-инициализация, Base64-энкодеры, `ResendWorker.enqueue`, `UpdateManager.schedule`. Большинство — фоновые/быстрые, но выполняются на старте процесса.
- Вход в приложение: `ChatsActivity.onCreate()` → `ChatStore.init(this)` (синхронный) → `setContentView` → фоновый `XmppForegroundService`.
- Открытие чата: `ChatKitChatActivity.onCreate()` → `ChatStore.init(this)` (синхронный, если ещё не загружено) → `applyChannelPermissions()` (сетевые проверки в фоновом потоке) → `onResume` → `setActivePeer`, `markRead`.
- Загрузка списка чатов: `ChatsActivity.refresh()` на каждом store tick (presence/typing/MAM).

---

## 2. Найденные узлы (по приоритету)

### 2.1 `ChatStore.load()` — полный загруз из Room в главном потоке
Файл: `app/src/main/java/com/haligali/messenger/data/ChatStore.java` (`load()`, ~1537)
- `db.messages().all()` — **без LIMIT**, читает ВСЕ сообщения в память.
- Для каждой записи: `DeletedChatsStore.isDeleted`, `ClearedStore.isCleared`, парсинг `HGEDIT1`/`HGDEL1`, дубликаты (`HistoryDedupe`), сортировка `MsgOrder.sort`.
- `init()` синхронный (`synchronized`), вызывается из `onCreate` почти всех Activity (`ChatsActivity`, `ChatKitChatActivity`, и др.).
- **Проблема:** на больших базах (сотни тысяч сообщений) первый показ списка/чата подвисает. Загрузка выполняется один раз (`loaded` флаг), но блокирует UI.

### 2.2 `ChatStore.persistAll()` + `saveLegacyJsonBackup()` — тяжёлая запись
Файл: `ChatStore.java` (`persistAll()` ~1492, `saveLegacyJsonBackup()` ~1514)
- `persistAll()` проходит по **всем** `threads` и делает `upsertConversationFor()` (Room `conversations().upsert`) для каждого чата, затем `saveLegacyJsonBackup()`.
- `saveLegacyJsonBackup()` сериализует **все** сообщения во все чаты в JSON-строку и пишет в SharedPreferences (`apply`).
- Вызовы:
  - **синхронно на UI потоке** из `setActivePeer()` (ChatStore.java ~370), который вызывается из `ChatKitChatActivity.onResume`.
  - из `persistExecutor` с debounce 400ms из `notifyChanged()` (фон, ок).
- **Проблема:** `setActivePeer` на UI потоке при возврате в чат → полный persist всех чатов + JSON бэкап. На больших базах это заметный лаг при возврате/переоткрытии чата. Плюс двойная запись (Room + JSON) — JSON-бэкап избыточен и очень дорог по объёму.

### 2.3 `ChatsActivity.refresh()` — полный пересчёт на каждом store tick
Файл: `app/src/main/java/com/haligali/messenger/ui/ChatsActivity.java` (`refresh()` ~784, `ConversationAdapter.getView()` ~1208)
- Вызывается на UI потоке при каждом `onStoreChanged` (presence, typing, MAM sync и др.).
- Для каждого чата считает сигнатуру с десятками вызовов SharedPreferences/файлов: `ChatVisibility.isPublic`, `unreadCount`, `isTyping`, `MuteStore.isMuted`, `ChatPins.isPinned`, `AvatarStore.lastModified`, `DraftStore.get`, `ChannelSettings.tags` (для conference).
- Если сигнатура изменилась → `adapter.clear(); adapter.addAll(); notifyDataSetChanged()` — полная перерисовка (без DiffUtil).
- `ConversationAdapter.getView()` при каждом `getView` тоже вызывает `MuteStore.isMuted`, `ChatPins.isPinned`, `AvatarStore.load`, `AvatarStore.systemBotAvatarRes` — prefs/файлы в главном потоке.
- `ensureMemberCounts()` (фон) — ок, но при частых тиках `renderedSignature = null` + `refresh()` повторно.
- **Проблема:** частые тики (presence/typing) → многократный полный пересчёт и полная перерисовка списка; «мигание»/задержка при большом списке чатов.

### 2.4 `App.onCreate()` — инициализация на старте процесса
Файл: `App.java`
- `AndroidSmackInitializer.initialize`, два Base64-энкодера, `ResendWorker.enqueue`, `UpdateManager.schedule` — все на главном потоке при старте процесса.
- **Проблема:** суммарный джиттер первого запуска; `UpdateManager.schedule` может тянуть сеть/файлы. Подавляющее большинство можно перенести в фон (не на UI-поток главной Activity).

### 2.5 `ChatKitChatActivity.onResume` — `setActivePeer` → синхронный persist
- `onResume` (~4150) вызывает `ChatStore.setActivePeer(peer)` → `persistAll()` (синхронно, на UI) → все чаты в Room + JSON бэкап.
- **Проблема:** возврат в чат может подтормаживать на больших базах.

---

## 3. Что НЕ является проблемой (уже хорошо)

- `applyChannelPermissions()` — сетевые проверки в фоновом потоке (`new Thread`), UI обновляется через `ui.post`.
- `MessageAdapter` — использует `DiffUtil` для части обновлений (с пограничными случаями с `notifyDataSetChanged`).
- `ensureMemberCounts` в ChatsActivity — в фоновом потоке.
- `migrateRoomMembership`, `onRoomJoined` — фоновые потоки.

---

## 4. Предложения (по приоритету)

### P0 — влияет на «задержка/фризы» при старте и возврате в чат
1. **Ленивая загрузка `ChatStore.load()`**
   - Вынести `load()` в фоновый поток; пока загружено — показывать список с заглушкой/пустым состоянием, а затем доставлять чаты через `notifyChanged`.
   - Либо делать `init()` неблокирующим, а `load()` асинхронным с колбэком.
2. **Убрать/ленить `saveLegacyJsonBackup()`**
   - Он дублирует Room и очень дорог. Либо убрать совсем, либо писать только при явном событии (например, при удалении/очистке), либо в фон с редкой периодичностью.
3. **Убрать `persistAll()` из `setActivePeer`**
   - `setActivePeer` должен только менять `activePeer` и unread/mentions; upsert текущего чата — точечно. Полный `persistAll` — только из debounced фонового планировщика.

### P1 — поведение списка чатов
4. **Кэшировать prefs/файлы значения для строк**
   - В `refresh()` и `ConversationAdapter.getView` заменить многократные `SharedPreferences`-вызовы на кэш (например, `LruCache` или чтение батчем). `ChatPins.isPinned`, `MuteStore.isMuted`, `AvatarStore.lastModified`, `DraftStore.get` — вынести в кэш с инвалидацией по событиям.
5. **DiffUtil в `ConversationAdapter`**
   - Вместо `clear()+addAll()+notifyDataSetChanged()` — `DiffUtil.calculateDiff` для полного списка, чтобы перерисовывались только изменённые строки.
6. **Ограничить частоту `refresh()`**
   - Throttle/debounce `refresh()` на UI (например, не чаще 100–150 мс) и сбрасывать `renderedSignature` только при реальных изменениях.

### P2 — старт процесса
7. **Перенести инициализацию `App.onCreate` в фон/лениво**
   - `UpdateManager.schedule` и `ResendWorker.enqueue` — в фоновый поток; `AndroidSmackInitializer`/Base64 — при первом подключении (они нужны до подключения, но могут быть отложены до входа в аккаунт).
   - Добавить счётчик времени инициализации для настройки.

### P3 — дальнейшее
8. **Индексы Room** для частых запросов (по `peer`, `timestamp`) и пагинация истории (`Paging 3` или `LIMIT/OFFSET` при подгрузке).
9. **Ограничить размер `threads` в памяти** / не держать всю историю в памяти (пока это не нужно UI).
10. **Профилировать** на устройстве (Perfetto) и подтвердить узлы перед реализацией.

---

## 5. Рекомендуемый порядок работ

1. P0.1–3 (ленивая загрузка, убрать JSON-бэкап, убрать persist из setActivePeer) — быстрый большой эффект на старте/возврате.
2. P1.4–6 (кэш prefs, DiffUtil, throttle) — список чатов.
3. P2.7 (фоновая инициализация) — первый запуск.
4. Профилировать + P3 по результатам.

---

## 6. Ограничения
- Профилировщик не запускался; оценки — статические.
- Не измерено влияние размера базы/количества чатов; нужен замер на реальных данных.
- Локальная сборка/тесты не запускались (нет JDK/SDK, сборка APK запрещена).

## 7. Проверка гипотез (2026-12-19)

Проверено по коду (без запуска сборки/профилировщика):

**Подтверждено:**
- `ChatStore.load()` (`ChatStore.java:1544`): `db.messages().all()` без LIMIT, читает все
  сообщения в память. `init()` синхронный и вызывается из `onCreate` Activity
  (`ChatsActivity:57`, `ChatKitChatActivity:248`, и др.) → первый показ списка/чата
  блокирует UI на больших базах.
- `setActivePeer()` — одна строка вызывает `persistAll()`; вызывается из
  `ChatKitChatActivity.onResume` (~4340) → полный persist на UI при возврате в чат.
- `clearMessages()` (~1249) синхронно вызывал `saveLegacyJsonBackup()` → при
  «Очистить сообщения» сериализовались ВСЕ сообщения во все чаты в JSON и писался
  SharedPreferences на UI.
- `totalUnread()` при наличии фантомных unread вызывал `persistAll()`; вызывается
  `BottomIsland.updateBadges` (UI) и `Notifier` → синхронный persist при обновлении
  бейджа.
- `notifyChanged()` уже дебаунсит persist в фоне (400 мс, `chatstore-persist`) —
  обычные сообщения UI не блокировали. Проблемы были у трёх точечных синхронных
  вызовов (открытие чата, очистка чата, бейдж).
- `ChatsActivity.refresh()`: сигнатура на каждого чата включает ~14 значений, среди
  них prefs (`ChatVisibility.isPublic` → `ChannelSettings.inviteOnly`, `MuteStore`,
  `ChatPins`, `DraftStore`, `ChannelSettings.tags` для conference, `AvatarStore.lastModified`
  = stat файла). Плюс `ChatStore.conversations()` сам читает prefs на каждого peer
  (`DeletedChatsStore.isDeleted`, `ChannelSettings.isDiscussionJid`). При изменении
  сигнатуры — `adapter.clear()+addAll()+notifyDataSetChanged()` (ArrayAdapter, без
  DiffUtil, полная перерисовка).
- `ConversationAdapter.getView()` на каждую привязку: `AvatarStore.load()` →
  `BitmapFactory.decodeFile` (декодирует весь bitmap); для групп/каналов дополнительно
  `roomPhotoNeedsSync()` → снова `AvatarStore.load()` (второй декод) и при необходимости
  `fetchRoomAvatar()` (асинхронный). Т.е. полная перерисовка декодирует аватары всех
  строк заново.
- JSON backup: писатель `saveLegacyJsonBackup()` (`data_v1` в prefs); читает только
  `importLegacyJson()` при `totalMsgs == 0`; других читателей в проекте нет. Room
  пишется на каждое сообщение (`addMessage` → `dbInsert`, ~строка 259). Удаление
  писателя не теряет данные; импорт старых установок сохранён.

**Уточнения:**
- «persistAll на UI» не всегда: штатный путь уведомлений уже фоновый; синхронными
  были именно открытие чата, очистка чата и природа бейджа.
- Полная ленивая загрузка `load()` — архитектурное изменение: `conversations()`
  отдаёт snapshot из памяти, потребители не ждут. Требует дизайна (состояние
  загрузки/placeholders), поэтому не входил в первый набор правок.
- Кэш аватаров внесён (`b31de94`), но это кэш полноразмерных bitmap; sampled
  decode под размер списка и точечные обновления (DiffUtil/RecyclerView) остаются.
  Без профиля выигрыш от sampled decode неизвестен.

**Внесено (локальные коммиты, не пушены):**
- `0861877` — `setActivePeer()` → `persistSoon()` (debounce 400 мс в фоне).
- `e3a4366` — `totalUnread()` причина prune → `persistSoon()`.
- `f7dccc9` — удалён писатель JSON backup, оставлен `importLegacyJson()` для
  легаси-установок; `persistAll()` теперь только upsert conversations в Room.
- `b31de94` — `AvatarStore.load()` кэширует декодированный bitmap в LruCache
  (8 МБ по байтам, ключ включает mtime/размер файла); повторные bind/перерисовки
  списка не декодируют JPEG заново.
- `3c034bf` — поправка комментария к `setActivePeer()` после удаления JSON-бэкапа.

## 8. Остаток после внесённого (по приоритету)
1. ~~Ленивая/фоновая загрузка `ChatStore.load()`~~ — сделано: `init()` запускает
   поток `chatstore-load`, `readAllFromRoom()` читает Room вне главного потока,
   слушатели вызываются через главный поток после слияния данных.
2. Sampled decode аватаров под размер `item_chat.avatarPhoto` (сейчас кэшируется
   полноразмерный bitmap) и замена `ArrayAdapter` на RecyclerView+DiffUtil для
   точечных обновлений.
3. Throttle/debounce `refresh()` (коалесинг тиков store) — 80–150 мс.
4. Индексы Room (`peer`, `timestamp`) и пагинация истории; ограничение истории в
   памяти.
5. Профилировать (Perfetto/Android Studio) на устройстве с большой базой и подтвердить
   узлы перед следующими правками.
