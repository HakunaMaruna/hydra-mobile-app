# ChatsActivity — карта ответственностей (P2-L1)

Дата: 2026-12-21  
Статус: анализ (без правок кода)  
Scope: `app/src/main/java/com/haligali/messenger/ui/ChatsActivity.java` (1702 строки)

## 1. Роль класса (as-is)

`ChatsActivity` — главный экран списка чатов. Один класс совмещает:
- lifecycle/bootstrap экрана и foreground-service;
- подписку на XMPP события и на изменения `ChatStore`;
- построение списка чатов (фильтр/поиск/сортировка/секции);
- отображение pending-инвайтов (каналы/друзья) и действия по ним;
- создание/открытие чатов/групп/каналов/пространств;
- контекстные действия чата (pin/archive/delete/leave);
- deep-link роутинг (`hydra://`, `https://hydrachat.online/...`);
- вспомогательные UI-потоки (downloads, favorites, меню, popup/dialog).

Фактически это UI-координатор + часть list-state маппинга + часть доменных действий.

## 2. Карта ответственностей (по зонам)

### A. Lifecycle / bootstrap / системные wiring
**Методы/поля:** `onCreate`, `onResume`, `onPause`, `onDestroy`, `onNewIntent`, `closeStoreObserver`, `storeObserver`, `ui`.

- Инициализация `ChatStore.init`, `setContentView`, top bar, foreground service (`XmppForegroundService`).
- Подготовка `ListView`/adapter/empty state/клик-лисенеров.
- Подключение bottom island (`BottomIsland.attach/updateBadges`).
- В `onResume`: `ensureConnected()`, подписка на `XmppManager` listener + `ChatStoreFlows.observe`, сброс `renderedSignature`, ретрай `memberCounts` (нули), `refresh()`, async refresh avatar/roles, refresh notification summary.
- В `onPause`: отписка от XmppManager и store observer.
- В `onNewIntent`: обработка deep link + scroll reset.

**Риск зоны:** lifecycle знает слишком много о побочных эффектах (сеть, стор, аватары, роли, уведомления).

### B. UI-шапка / insets / навигация из шапки
**Методы:** `setupChatsTopBar`, `dp`.

- Красит status/navigation bar в цвет canvas.
- Кнопки: профиль (`BottomIsland.openProfile`), избранное (`FavoritesActivity`), загрузки (`openDownloads`).
- Ручной расчёт padding для `ListView` относительно bottom island/top overlay.

**Риск:** ручная раскладка/insets размазана в Activity; скрытая связь с `R.id.*` overlay/island.

### C. Список чатов: фильтр / поиск / сортировка / секции
**Поля/методы:** `searchQuery`, `typeFilter`, `renderedSignature`, `renderTypeFilters`, `matchesTypeFilter`, `refresh`, `ConversationAdapter`.

- Type-filter chips (`all/direct/group/channel/archive`) создаются лениво в `renderTypeFilters()`.
- `refresh()`:
  - рендерит чипы и инвайты;
  - читает `ChatStore.conversations()`;
  - исключает `FAVORITES`;
  - применяет archive/type/search фильтры;
  - считает search score через `SearchTokens.score`;
  - запускает `ensureMemberCounts(filtered)`;
  - сортирует: pinned сверху, затем по search score (если есть), затем `lastTimestamp desc`;
  - строит строковую signature для дедупа перерисовки;
  - обновляет adapter только при изменении signature/размера.
- `ConversationAdapter`:
  - хранит плоские rows (`String` header / `Conversation`);
  - строит секции `Pinned` / `All`;
  - биндинг строки чата (аватар/monogram/photo, presence dot, title/preview/time/tag/badges/draft/typing/mute/pin/unread/mention/a11y).

**Риск:** смешаны data-mapping, бизнес-правила видимости и UI-рендер в одном методе/классе; signature вручную синхронизируется с UI-полями.

### D. Member counts (аудитория каналов/групп)
**Поля/методы:** `memberCounts`, `memberCountsFetching`, `ensureMemberCounts`.

- Для `CHANNEL/GROUP` подтягивает размер аудитории (members+admins/owners, без pending invites).
- Сначала использует live count из `RoomStatusStore.memberCount`.
- Фоновый `Thread` (`chat-member-counts`): `publicRoomSubscriberCount` -> fallback на members/admins/owners + вычитание pending invites + fallback на occupants.
- По завершении постит `refresh()` с `renderedSignature = null`.

**Риск:** ручной lifecycle фоновой задачи (без отмены/дедупа по поколениям), возможны устаревшие результаты; сетевые/SMACK вызовы из Activity.

### E. Pending invites (каналы/группы/дружба)
**Методы/поля:** `renderedInvites`, `renderInvites`, `bindInviteAvatar`, `channelInviteCard`, `friendRequestCard`, `showChannelInvitePreview`, `acceptChannelInvite`, `declineChannelInvite`.

- Рендерит strip инвайтов над списком; signature по room/jid+avatar lastModified.
- Channel invite: accept/decline + preview dialog (диско/occupants, описание, inviter, public/private, encrypted).
- Friend request: accept/decline, fetch avatar при отсутствии.
- Accept channel invite: фоновой поток, `XmppManager.acceptChannelInvite`, toast/refresh, открытие чата.

**Риск:** бизнес-действия и сетевые вызовы встроены в UI; preview делает сетевой fetch в `Thread` с прямым UI post.

### F. Контекстное меню чата / действия со списком
**Методы:** `showChatMenu`, `confirmDeleteChat`, `showFolderPicker` (не используется в текущем меню), `promptCreateFolder`.

- Long-press меню: pin/unpin, archive/unarchive, delete.
- Delete: optimistic `ChatStore.markDeleted` -> фоновой `leaveChannel` (для conference) -> rollback/unmark при ошибке -> локальное удаление/очистка папок/refresh.
- Folder picker/create folder присутствуют как вспомогательные действия (сейчас не подключены к long-press меню).

**Риск:** delete/leave сочетает optimistic UI, XMPP, локальное хранилище и folder-state в одном месте.

### G. Создание/поиск/открытие чатов и комнат
**Методы:** `showNewChatMenu`, `showNewChatDialog` (есть), `showNewChannelDialog`, `showChannelCatalog`, `openFavoritesChat`, `openDemoShop`, `chatActivityClass`.

- FAB-меню: new chat/group/channel/spaces/scan QR/browse channels.
- New chat dialog: нормализация JID, проверка self-chat, async `userExists`, создание thread, навигация в чат.
- New group/channel dialog: slug suggestion, проверка username validity/taken, `createGroup/createChannel`, invite picked members (group), ensure thread/set type, навигация.
- Catalog/favorites/demo shop открываются отдельными Activity.

**Риск:** валидация, сетевые проверки и навигация смешаны; `showNewChatDialog` выглядит неиспользуемым из текущего меню (потенциальный мёртвый путь, но это вне scope удаления).

### H. Downloads / файловые интенты
**Методы:** `openDownloads`, `openDownloadsFallback`, `openDownloadedFile`.

- Диалог загрузок: открыть внутреннюю папку, системные downloads, галерею, recent list.
- Открытие файла через `FileProvider`.

**Риск:** побочная утилитарная зона внутри экрана чатов; intent/fallback ветки усложняют Activity.

### I. Deep links / внешняя навигация
**Методы:** `handleDeepLink`, `confirmDeeplinkJoin`, `openSpaceDeepLink`, `onNewIntent`.

- Поддержка: `my_space`/space preview+join, stickerpack, download landing, channel invite/join (`/c/`, `/join`), direct chat (`/chat|/u|/b`), share-text в clipboard, short sticker link `/s/`.
- Для join по ссылке: подтверждение перед join (`confirmDeeplinkJoin`).
- Space preview/join: async API (`SpaceCloudSync`) + merge local store + навигация.

**Риск:** роутинг, сетевые side-effects, парсинг URI и UI-подтверждения в одном методе; высокий blast radius при изменениях.

### J. Реакция на XMPP/Store события
**Методы:** `onConnected`, `onDisconnected`, `onMessage`, `onKeyUpdate`, `onError`, `onSocialChanged`, `onStoreChanged`.

- Почти все события сводятся к `ui.post(this::refresh)`.
- `onConnected` обновляет `me` (сейчас `me == null`).
- `onError` показывает toast.

**Риск:** широкая инвалидизация списка по любому событию; refresh защищён signature, но всё равно проходит через общий путь.

### K. Форматирование/адаптер представления
**Методы:** `formatListTime`, inner `ConversationAdapter` (+ `applyTag`).

- Формат времени (сегодня/вчера/день/дата).
- Рендер строки: monogram/photo/system bot avatar, presence, title/username override, preview (poll/plain/newline normalize), typing/draft, audience count, tags, visibility/mute/pin/unread/mention, contentDescription.

**Риск:** adapter внутри Activity; маппинг доменных данных в UI-строки трудно тестировать изолированно.

## 3. Внешние зависимости (фактические)

- XMPP/сеть/сервис: `XmppManager`, `XmppForegroundService`.
- Локальные данные: `ChatStore`, `ChatStoreFlows`, `RoomStatusStore`, `DeletedChatsStore`.
- Prefs/stores: `ChatPins`, `ChatFolders`, `MuteStore`, `DraftStore`, `ChannelSettings`, `ChannelInviteStore`, `FriendsStore`, `AvatarStore`, `ChatVisibility`, `Usernames`, `RoleStore`, `SpaceCloudSync`, `CommunityStore`.
- UI/навигация: `BottomIsland`, `ChatKitChatActivity`, `NewChatActivity`, `GroupMembersActivity`, `ChannelCatalogActivity`, `CommunitiesActivity`, `CommunityActivity`, `QrScanActivity`, `FavoritesActivity`, `ModalUi`, `PopupKit`, `RichText`, `StickerPreview`, `UiHaptics`.
- Утилиты/системные: `Notifier`, `DiagLog`, `DownloadStore`, `FileProvider`, `ClipboardManager`.

## 4. Наблюдения для P2-L1 (важно для L2)

- **Уже есть полезный паттерн дедупа:** `renderedSignature` / `renderedInvites` уменьшают лишние перерисовки.
- **Список уже частично «реактивный»:** `ChatStoreFlows.observe` + listener XmppManager.
- **Но источник истины UI размазан:** часть состояния в полях Activity (`typeFilter`, `searchQuery`, кэши), часть в singleton stores, часть вычисляется на лету.
- **Есть скрытые/неосновные пути:** `showNewChatDialog()`, `openDemoShop()`, folder picker/create-folder не связаны с основным long-press меню.
- **Фоновые задачи не унифицированы:** raw `Thread` в нескольких местах (member counts, invite preview, accept invite, create channel, deep link join/space preview).

## 5. Риски (при будущей декомпозиции)

1. **Регресс порядка/состава списка** (pinned/search/archive/type/favorites exclusion) — легко сломать при выносе сортировки/фильтра.
2. **Регресс инкрементального обновления** — signature сейчас «ручная»; при выносе можно получить либо лишние мигания, либо пропуск обновлений.
3. **Lifecycle/утечки** — observer закрывается, но raw threads не отменяются; при переносе важно не ухудшить.
4. **XMPP side-effects в UI** — leave/join/create/userExists/avatar fetch завязаны на UI-потоки/тосты; при выносе нужен явный контракт результата.
5. **Deep-link поведение** — confirm/join/request-pending ветки и токены (`t`) легко повредить.
6. **Delete flow** — optimistic mark + rollback + локальная очистка должны остаться атомарными по UX.
7. **Скрытая связность с singleton** (`XmppManager.get`, `ChatStore`, prefs stores) осложняет тестирование без seam-ов.

## 6. Seam-ы для P2-L2 (предлагаемые, без смены поведения)

### L2-A (основной, безопасный): выделить pure list-state mapping
Вынести из `refresh()`/adapter-соседних вычислений в отдельный Kotlin helper/class (без Android lifecycle):
- вход: `List<Conversation>`, `typeFilter`, `searchQuery`, `archiveOnly`, `pinnedPredicate`, `searchScoreProvider`, `memberCountProvider`;
- выход: `List<ChatListRow>` (header/chat row) + signature.
- Это покрыть JVM-тестами на сортировку/фильтры/секции/signature.

### L2-B: выделить ChatListActions (UI orchestration boundary)
Интерфейс/класс действий, вызываемый Activity:
- pin/archive/delete/open/fetch counts.
- Activity остаётся shell для dialogs/toasts/navigation.

### L2-C: вынести `ConversationAdapter` в отдельный файл
Без изменения биндинга; уменьшит размер `ChatsActivity` и локализует UI-рендер.

### L2-D: вынести MemberCountResolver
Отдельный компонент с явным input/output и guard от параллельных запусков; Activity только применяет результат.

### L2-E (позже): DeepLinkRouter / InviteController
Большие, но отдельные зоны. Для L2 не обязательны; лучше после стабилизации list-state mapping.

## 7. Рекомендуемый порядок для P2-L2

1. Characterization tests на текущий mapping (filter/sort/section/signature) через извлечённый pure helper.
2. Вынести pure mapping (без изменения UI и без изменения XMPP/store источников).
3. Вынести adapter в отдельный файл (механический перенос).
4. Только после этого трогать actions/member counts.

## 8. Границы (что не делалось в P2-L1)

- Код не менялся.
- Общие docs (`REFACTORING_PLAN.md`, `AGENT_CODEMAP.md`, `REFACTORING_AUDIT_PHASE0.md`) не менялись.
- Это карта/анализ для подготовки P2-L2.
