# ChatKitChatActivity — карта ответственностей (P2-C1)

> Статус: doc-only анализ (без изменений кода).  
> Файл-источник: `app/src/main/java/com/haligali/messenger/ui/ChatKitChatActivity.java`  
> Размер на момент анализа: **6296 строк**, 1 публичный Activity-класс + внутренние классы/адаптеры.

## 1) Снимок структуры

- Класс: `ChatKitChatActivity extends AppCompatActivity implements XmppManager.XmppListener`.
- Внутренние типы:
  - `MentionCandidate` (модель автодополнения @mention).
  - `PickerState`, `PickerEntry`, `PickerHeader` (состояние emoji/sticker picker).
  - `PickerGridAdapter` (+ `Holder`), `PickerRailAdapter` (+ `Holder`) — UI picker.
  - `ThemedDialog` — обёртка для диалогов.
- Ключевые коллаборации (уже вынесены): `MessageSender`, `ReactionManager`, `ThreadManager`, `MessageAdapter`, `RichTextPanel`, `ChatStore`, `XmppManager`, `MediaStore`, `StickerStore`, `PollStore`, `ChannelSettings`, `MuteStore`, `DraftStore`, `Notifier`.
- Activity всё ещё остаётся God-class: сочетает UI-bind, orchestration, бизнес-решения, сетевые/сторовые побочные эффекты, permission/launcher flow, OMEMO/room state.

## 2) Карта зон ответственности (методы/поля)

| Зона | Назначение | Ключевые поля/состояние | Ключевые методы (примеры) |
|---|---|---|---|
| **Lifecycle / wiring** | Создание экрана, восстановление/пауза, подписки, cleanup | `peer`, `titleBase`, `xmpp/sender/reactionManager/threadManager`, `storeObserver`, `menuBlockUntilUptime`, `archiveResyncTried` | `onCreate`, `onNewIntent`, `onResume`, `onPause`, `onDestroy`, `closeStoreObserver`, `scheduleRefresh`, `onStoreChanged` |
| **UI bind / header / chrome** | Привязка view, заголовок, меню, баннеры, bottom bars | `list/input/sendBtn/muteButton/jumpBottom/encBanner/keyChangeBanner/botStartBar/recordingBar`, `activeMenu`, `roomAudience*` | `bindHeaderStatus`, `setupPinnedBar`/`refreshPinnedBar`, `setupBotStartBar`/`updateBotStartBar`, `updateMuteIcon`, `updateEncryptionIcon`, `updateTypingTitle`, `showChatMenu`, `addDirectChatItems`/`addChannelItems`, `menuRow`/`menuSection`, `showInfoDialog`/`themedDialog*` |
| **Message list render / scroll / pagination-anchor** | Рендер треда, дифф по сигнатуре, сохранение позиции, jump-to-bottom/unread | `adapter`, `lastRenderedSignature`, `lastRenderedLastId`, `pendingUnread`, `refreshPending/refreshRunnable` | `refresh()`, `isNearBottom()`, `isAtBottom()`, `scrollToBottom()`, `firstUnreadIndex()`, `updateUnreadJump()`, `jumpToFirstUnread()`, `keepBottomAfterBar()`, `dispatchTouchEvent()` (swipe-down picker gesture тоже здесь) |
| **Send / compose / mentions** | Отправка текста, composing, reply/edit state, mention autocomplete | `input`, `richPanel`, `lastComposingSent`, `mentionCandidates`, `reply/edit` (через UI/state) | `sendText()`, `maybeSendComposing()`, `updateSendIcon()`, `wireCaptionFormat()`, `insertFormatTag()`, `loadMentionCandidates()`, `updateMentionBar()`, `addMentionSection()`, `setReply()/clearReply()`, `startEdit()/clearEditing()`, `captureReplyForSend()`, `msgPreview()/replyAuthor()` |
| **Media pick / camera / preview / upload-send** | Выбор медиа, camera flow, preview/caption, отправка вложений, retry decrypt/save | `pickImage/Video/Audio/File/Images`, `takePhoto`, `pendingCameraUri/File`, launchers | `showAttachMenu()`, `kindForMime()`, `launchCamera()`, `newCameraCacheFile()`, `onMediaPicked()`, `showMediaPreview()`, `keepPreviewAboveKeyboard()`, `loadPreviewFrame()`, `sendPickedMedia()`, `mediaSendCallback()`, `retryDecrypt()`, `showRetryDialog()`, `saveMessageMedia()` (+ `onActivityResult`/`onRequestPermissionsResult`) |
| **Voice recording** | Запись/пауза/превью/отправка голосового, waveform/таймер | `recorder/recordFile/recording/recordPaused/recordAmps/recordWave/...`, `recordTick` | `startRecording()`, `togglePauseRecording()`, `stopRecording()`, `sendRecording()`, `cancelRecording()`, `cleanupRecorder()`, `resetRecordUi()`, `buildWaveform()`, `formatDur()`, `dp()` |
| **Emoji / sticker picker** | Панель эмодзи/стикеров, поиск, пакеты, rail/grid, drag-dismiss | `picker*` поля, `Picker*` классы, `pendingZipUri/packZipNameView` | `setupEmojiPicker()`, `showEmojiPicker()/hideEmojiPicker()`, `pickerPanelHeightPx()`, `renderPickerInto()`, `syncPickerRailToGrid()`, `buildFrequentEmojiItems()`, `resolveRecentStickers()/resolveFavoriteStickers()`, `sendSticker()`, `installPackFromDialog()`, `promptAddPackLink()/promptCreatePack()`, `showStickerPackDialog()`, `pickVideoForSticker()`, `deleteCharBeforeCursor()` |
| **Message actions / selection / context ops** | Контекстное меню, мультивыбор, forward/share/export/delete/reply/report | `adapter` selection mode, `activeMenu` | `showMessageActions()`, `handleMessageMenuAction()`, `updateSelectionUi()`, `showSelectionMoreMenu()`, `deleteSelectedMessages()`, `confirmDeleteSelected()`, `exportSelectedMessages()`, `downloadSelectedMessages()`, `shareSelectedMessages()`, `replyToSelectedMessage()`, `confirmDeleteMessage()`, `showForwardPicker()/forwardMessageTo()`, `showReportDialog()/sendChannelReport()` |
| **Reactions / polls / threads / comments** | Быстрые реакции, голосование, треды/комменты, bot callbacks | `reactionManager`, `threadManager` | `onQuickLike()`, `showHeartBurst()`, adapter callbacks (`onLike/onQuickReply/onQuickForward/onComment/onBotButton/onPollVote/onThreadOpen`), `castPollVote()`, `openComments()`, `openArticleEditor()` |
| **Channel/group permissions & room membership** | Роль/права канала, join bar, mute/report/leave, room audience | `channelRole`, `joinBarShown`, `roomAudience*`, `inviteLink`, `lastPermsRetryMs` | `applyChannelPermissions()`, `ensureRoomAudience()`, `setupBotStartBar()/updateBotStartBar()`, `updateChannelMuteButton()`, `showChannelReport()`, `confirmLeaveChannel()`, `openChannelSettings()`, `maybeDiscoverComments()` |
| **OMEMO / encryption / trust UI** | Состояние шифрования, баннеры, quick-toggle, верификация ключа | `encBanner`, `keyChangeBanner`, `roomOmemoBusy` | `bindEncryptionUi()`, `toggleChatEncryption()`, `applyChatEncryption()`, `updateEncryptionIcon()`, `showEncryptionBanner()/hideEncryptionBanner()`, `isRoomChat()`, `updateRoomSecurityBanner()/updateRoomSecurityBannerInner()`, `showWarningOverlay()/hideWarningOverlay()`, `onRoomOmemoQuickToggle()`, `openKeyVerification()`, `updateKeyChangeBanner()` (+ `onEncryptionChanged` listener) |
| **Search / scheduled / misc chat ops** | Поиск по чату, отложенные, очистка/удаление чата, wallpaper/auto-delete | `search*` UI state (локально в методах), scheduled bar | `showSearchInChat()`, `matchesSearchDate()/matchesSearchFilter()`, `refreshScheduledBar()`, `fmtScheduled()`, `showRemindMenu()`, `showScheduleMenu()`, `tomorrowNine()`, `clearHistoryLocal()/confirmClearHistory()`, `confirmDeleteChat()`, `openWallpaperSettings()`, `showAutoDeleteDialog()`, `toggleMute()` |
| **Store/XMPP event handling** | Реакция на store ticks и XMMP события, маршрутизация в refresh | `storeObserver`, `refreshPending` | `onStoreChanged()`, `onConnected()`, `onDisconnected()`, `onMessage()`, `onKeyUpdate()`, `onEncryptionChanged()`, `onError()`, `scheduleRefresh()` |

## 3) Потоки данных / жизненный цикл (важно для seam-ов)

1. **onCreate**: inflate + edge-to-edge + парсинг Intent (`peer/title/share/invite`) + создание `MessageSender/ReactionManager/ThreadManager` + bind RecyclerView/adapter callbacks + bind input/buttons/menus/pickers/recording.
2. **onResume**: блокировка случайного меню (`menuBlockUntilUptime`), применение wallpaper/permissions/room security/key banner, `ensureConnected()`, `ChatStore.setActivePeer/markRead`, подписка на `ChatStoreFlows` + `XmppManager.addListener`, условный `syncArchiveForChat` (self-heal пустого/отставшего треда), `joinChannel` в фоне для member room, `refresh()`, `maybeDiscoverComments()`, pending menu из видео.
3. **onPause**: снимает trust/listener/store observer, сохраняет draft, очищает active peer, снимает XmppListener, отменяет запись. **onDestroy**: `cleanupRecorder()`.
4. **Refresh-петля**: store/XMPP события -> `scheduleRefresh()` (debounce 120ms, atomic guard) -> `refresh()` строит fingerprint сообщений (id/status/timestamp/like/upload/media/reactions/repost/comments/text/edit/delete/album/poll votes) и пропускает тяжёлый rebind при неизменности; при изменении сохраняет anchor/near-bottom и восстанавливает позицию после layout.

## 4) Риски (почему P2-C1 критичен)

- **God-class / высокий blast radius**: ~6.3k строк, смешаны UI, доменные решения, сеть, стор, permissions. Любое изменение рискает задеть несвязанные сценарии (регрессии в send/media/OMEMO/scroll).
- **Скрытая связность через shared mutable state**: десятки полей состояния (`record*`, `picker*`, `roomAudience*`, `pendingUnread`, `lastRendered*`, `reply/edit/menu`), часть volatile/atomic — легко нарушить инварианты при выносе.
- **Дублирование/пересечение ответственностей**: refresh знает и про рендер, и про permissions retry, и про polls/comments fingerprint; onResume смешивает trust/UI/MAM/join/notifications.
- **Сложные lifecycle-гонки**: debounce refresh + async MUC join + store observer + XmppListener + pending menu + camera/permission launchers. Риск утечек/дублирующих подписок/обращений к уничтоженной Activity.
- **Тяжёлый UI-thread путь**: `refresh()` строит строковый fingerprint по всем сообщениям и дергает store/poll подсчёты; на больших чатах это CPU/GC нагрузка.
- **Тестируемость ~нулевая**: логика зашита в Activity; без characterization tests безопасный вынос невозможен (прямо связано с P2-C2).
- **Хрупкие UX-инварианты**: сохранение позиции скролла, автоскролл только при append/firstLoad, блокировка случайного меню после resume, draft/record cleanup — легко сломать при рефакторинге.

## 5) Предлагаемые seam-ы для C2–C5

### P2-C2 (characterization / UI smoke) — сначала
Зафиксировать поведение до выноса (минимум smoke, лучше instrumentation/robolectric где возможно):
- Открытие чата (direct/group/channel), пустой peer -> finish, reopen/resume не дублирует историю.
- Scroll: автоскролл вниз только при firstLoad/append; сохранение anchor при входящих сверху; `jumpToFirstUnread`/`scrollToBottom`.
- Send: текст, reply, edit, mention insert, composing.
- Media: pick image/video/file/audio, camera, preview+caption, upload progress/fail/retry, save media.
- Voice: record/pause/cancel/send, блок back во время записи.
- Reactions/poll/thread: quick like, reaction toggle, vote, open thread/comments.
- OMEMO/permissions: banner/key-changed, toggle encryption (direct), room security quick toggle, channel role/join/read-only.
- Selection/actions: multi-select, delete/forward/share/export/download.

### P2-C3 (вынос send/media orchestration)
- Вынести в `ChatSendController` / use-case: `sendText`, reply/edit/mention send-path, `captureReplyForSend`, composing debounce.
- Вынести в `ChatMediaController`: pick/camera/preview/upload (`onMediaPicked`, `showMediaPreview`, `sendPickedMedia`, `mediaSendCallback`, `saveMessageMedia`, camera permission/result).
- Вынести в `VoiceRecordController`: весь `record*` state + timer/waveform + lifecycle cleanup.
- Seam-интерфейс: controller получает узкий контракт (`ChatUiState`, `MessageSender`, `MediaStore`, `lifecycleOwner`, callbacks/toasts) вместо ссылки на Activity.

### P2-C4 (вынос OMEMO UI/retry состояния)
- Вынести в `ChatEncryptionUiController` (или presenter): `bindEncryptionUi`, `toggle/applyChatEncryption`, `update*Banner/Icon`, `updateRoomSecurityBanner*`, `onRoomOmemoQuickToggle`, `openKeyVerification`, `updateKeyChangeBanner`, обработка `onEncryptionChanged/onKeyUpdate`.
- Чётко разделить: *решение/действие* (XmppManager/TrustStore) vs *рендер состояния* (видимость баннеров/иконок/overlay).
- Зафиксировать инварианты: encryption по умолчанию on; ignore "turned off" для direct; room quick-toggle busy guard.

### P2-C5 (уменьшение Activity до координации UI)
- Оставить в Activity только wiring/навигацию/lifecycle glue: bind views, создание контроллеров, делегирование событий, подписки.
- `refresh()` разбить: `MessageListViewModel/Presenter` (fingerprint+anchor policy) + `MessageListRenderer` (apply to adapter/scroll).
- Picker/emoji/sticker вынести в отдельный компонент (`EmojiStickerPickerController`) — это уже изолируемый блок с собственным состоянием.
- Channel/room permissions/audience — отдельный `RoomAccessController`.

## 6) Зависимости/границы (не трогать в C1)

- Код не менялся; документ основан только на чтении текущего `ChatKitChatActivity.java`.
- Общие плановые docs (`REFACTORING_PLAN.md`, `AGENT_CODEMAP.md`, `REFACTORING_AUDIT_PHASE0.md`) не изменялись.
