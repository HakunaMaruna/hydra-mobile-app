# MessageAdapter — карта ответственностей (P2-M1)

Дата: 2026-12-21  
Статус: анализ (без правок кода)

## 1) Точка входа и размер

- Файл: `app/src/main/java/com/haligali/messenger/ui/MessageAdapter.java` (~5523 строк, 1 класс).
- Роль: монолитный `RecyclerView.Adapter<MessageAdapter.H>` для ленты сообщений (чат/комната/канальная стена/комментарии/тред).
- View type один: `getItemViewType` не переопределён; используется один layout `R.layout.item_message` (см. `onCreateViewHolder`, ~L388).
- Payloads не используются: есть только `onBindViewHolder(@NonNull H, int)` (~L579), перегрузки `onBindViewHolder(..., payloads)` нет.

## 2) Публичный контракт (API адаптера → Activity/фрагмент)

Интерфейсы/колбэки (верх файла, ~L48-L110):
- `ActionListener`: retry, message action/menu, reply jump, like, quick reply/forward, comment, bot button, poll vote, post seen, thread open, decrypt retry (default-методы для необязательных действий).
- `SelectionListener`: изменение счётчика выделения.
- `StickerPackListener` + `setStickerPackListener`.
- `OpenListener` (тап по посту в wall feed) + `setOpenListener`.
- Режимы/контекст: `setWallMode`, `setCommentsMode`, `setGroupMode`, `setThreadPostId`, `setPollVoterKey`.
- Состояние/команды: `setActionListener`, `setSelectionListener`, `isSelectionMode`, `getSelected`, `clearSelection`, `startSelection`, `toggleSelection`, `pulse`, `setItems`, `refreshLike`, `indexOfId/getItem`.
- Статический deep-link меню: `requestMenuOnReturn(peer,msgId)`, `clearPendingMenu` (+ `pendingMenuPeer/Id/At`, TTL 8s).

## 3) Внутреннее состояние (поля)

Данные/идентичность (~L109-L170, L231-L366):
- `items` + `contentSnapshots` (снимки полей Msg для DiffUtil, т.к. ChatStore мутирует Msg in-place).
- `footerState` (comment footer для каналов), `pollState` (сигнатура голосов/счётчиков), `progressState` (uploading/progress) — внешние к Msg состояния, форсируют `notifyItemChanged`.
- `selectedIds`, `selectionMode`, `pulseId`, `expandedLongTextIds`.
- Форматтеры времени/дня, `MENTION_RE`.

Медиа/кэш/inline video (~L151-L165, L1817-L1915, L2961-L2975):
- `IMG_CACHE` (LRU bitmap, фото/постеры), `ROUND_CACHE` (зарезервирован/кэш округления), `EMOJI_BMP_CACHE` + `EMOJI_LOADING`, `AUDIO_TITLE_CACHE`.
- `boundHolders` (живые holders для inline video), `lastScrollDy`, inline player state в `H`.

Жесты/меню (~L169-L210, L1842-L1986, L1925-L2045): `createdAtMs` (защита от спурного long-press), `suppressSpuriousLongPress()`, `isListScrolling()`, ручной article long-press (`trackArticlePress/cancelArticlePress/showArticleMenu`).

## 4) ViewHolder (один, «бог-Holder») — ~L5075+

`static class H extends RecyclerView.ViewHolder` содержит ссылки на все подвиды контента:
- База: `bubble`, `body`, `meta/metaRow`, `dateSeparator`, `replyBlock/author/preview`, `signature`, `selectCheck`, lock icons.
- Медиа: `imageWrap/image/imageMetaBar/imageAction/progressWrap/progressText/videoBadge/inlineVideo`.
- Аудио/voice: `voiceRow/voicePlay/voiceWave/voiceDuration/voiceSpeed/voiceTitle/voiceShare/btnRow`.
- Файл/альбом/опрос/кнопки: `fileRow/fileName/fileAction`, `albumContainer`, `pollContainer`, `buttonsContainer`.
- Превью/сущности: `linkPreview*` (`LinkPreviewViewHolder`), `botPreviewHolder`, `spacePreviewHolder`, `entityRow/*`, space private preview.
- Статья: `articleCard/*`, `articleButtons`, `articleReactionsRow`, `articleLikeHeart`, `articleImage`.
- Реакции/комменты/forward: `reactionsRow/mediaReactionsRow`, `commentActionRow/*`, `articleCommentActionRow/*`, meta forward buttons.
- Жест/анимация: `pulseAnim`, touch listeners, article press state (`articlePressRunnable/token/active/coords`).

Риск: любая новая фича сообщения требует правки H + bind + reset; высокая связность.

## 5) Жизненный цикл адаптера

- `onCreateViewHolder` (~L388-L578): inflate `item_message`; создаёт `photoGesture`/`articlePhotoGesture`, общий `tapTracker` (double-tap like, дедуп по downTime, guard по msg id/links/voice), wiring long-press/selection/retry/menu; навешивает touch listeners на большинство child-view; настраивает `body` links/spoiler click.
- `onBindViewHolder` (~L579-L586): регистрирует holder в `boundHolders`, вызывает `bind(...)`.
- `onViewAttachedToWindow` (~L1891-L1902): попытка старта inline video для video-kind.
- `onViewDetachedFromWindow` (~L1903-L1910): cancel article press + stop inline video.
- `onViewRecycled` (~L1911-L1916): stop inline video, удалить из `boundHolders`, cancel article press.

## 6) Diff/обновление списка (`setItems`, ~L231-L366)

Ответственность:
- Считает `DiffUtil` на старом списке + новых данных.
- `areItemsTheSame`: стабильный id; fallback для legacy null/empty id по `sameFallbackIdentity` (timestamp/outgoing/peer/text/media).
- `areContentsTheSame`: сравнение со **снимком** `contentSnapshots` (`sameContent`/`snapshotOf`, 14 полей: time/status/liked/uploading/progress/text/mediaLocal/mediaUrl/imageUri/edited/deleted/reactionUsers/myReaction/repostUsers) + сравнение `groupedWith` соседей (группировка влияет на bind).
- После `dispatchUpdatesTo` подменяет `items` и пересобирает snapshots.
- Доп. форс-ребинды (т.к. источник вне Msg/DiffUtil): upload progress (`progressState`), channel comment footer (`footerState` + `ChatStore`/`ChannelSettings`), poll votes/counts (`pollState` + `PollStore`/`pollSignature`).

Риски: неполный snapshot => пропущенный rebind; лишние notify => скачки/мигание; зависимость от мутабельного Msg.

## 7) Основной bind-пайплайн (`bind`, ~L1073-L1710+)

Порядок (важен для поведения):
1. Side effects: claim post-seen для channel (`ViewStore.claimSeen` → `actionListener.onPostSeen`).
2. Базовая инициализация: `currentMsg/tag/translation/alpha`, max widths, bubble layout/gravity/bg/elevation/software layer.
3. Date separator (`sameDay/formatDay`).
4. Grouping (`groupedPrev/groupedWith`) → padding.
5. Selection/pulse визуал (`selectedIds/pulseId`, `bg_message_selected`, анимация scale/alpha).
6. Сброс состояния view (media/voice/file/album/poll/buttons/article/reply/body/meta paddings/maxLines/listeners) — защита от переиспользования.
7. Author header (`bindAuthorHeader`).
8. Ветка article: `Article.isArticle` → `bindArticle()` + `return`.
9. Reply/quote block (`showsQuote/quoteTargetId`, поиск оригинала в `ChatStore.getMessage`, author/preview fallback, клик → `onReplyJump`).
10. Tombstone (`deletedForAll`): плоский «Сообщение удалено», без meta/media.
11. Kind dispatch (не tombstone):
   - voice/audio → `bindVoice`
   - image (без album) → `bindImage`
   - video → `bindVideo`
   - file → `bindFile`
   - album (тех. подпись фото скрывается) → `bindAlbum`
   - text/default: `formatBody` + `applyEmojiTokens`, collapse длинных текстов (>700 chars, expand по тапу, `expandedLongTextIds`), bot buttons (`HGBTN1:` JSON), sticker-pack deep link/card text cleanup.
12. Post-normalization quote geometry (после kind-биндеров): выравнивание padding/width для quote+body+media/voice (учёт bubble tail 8dp, tail side 16dp).
13. Link/entity/preview ветки (ниже по bind, за пределами прочитанного фрагмента): `bindLinkPreview`, entity/app/sticker-pack previews.
14. Click/long-click wiring: open on tap (wall/non-selection), decrypt retry tap, long-click actions/selection/pulse/retry/menu; article menu исключается из framework long-click.
15. `attachMessageGestures`, `applyLock`.

## 8) Ответственности по доменам

### A. Текст/форматирование
- `formatBody`/`prepareBodyHtml`/`shortenEntityLinks`/`shortenEntitySpans`/`normalizeExternalUrl`/`entityShortLabel`.
- Спаны/ссылки: `ExternalUrlSpan`, `InternalEntitySpan`, `MentionSpan`, `CopySpan`, mention/entity regex (`MENTION_RE`, `ENTITY_*`, `STICKERPACK_TEXT_RE`).
- Emoji tokens: `applyEmojiTokens`, `scheduleEmojiLoad` (async + cache + notify by position/msg id guard).
- Spoilers: `revealSpoilers`.

### B. Превью/вложения/сущности
- Link preview: `bindLinkPreview` (+ `LinkPreviewViewHolder`, static listener с `openInternalLink/normalizeExternalUrl`).
- Space preview: `SpacePreviewViewHolder` + `SPACE_PREVIEW_LISTENER`.
- Entity/app/sticker-pack: `bindEntityPreview`, `bindAppPreviewCard`, `bindEmojiPackPreviewCard`, `bindStickerPackCard/showPackPlaceholder/loadPackThumb/applyPackThumb`.
- Bot preview/buttons: `BotPreviewViewHolder`, `renderBotButtons`, `bindButtons`.

### C. Медиа
- Image/photo: `bindImage`, `applyPhotoSize`, `loadAlbumImage/openAlbumItem/openImageFileExternally/openArticlePhoto`, `IMG_CACHE/ROUND_CACHE`.
- Video: `bindVideo`, `loadVideoFrame`, inline video lifecycle (`tryStartInline/stopInlineVideo/releaseInlinePlayer/pauseInline/reevaluateInlineVideos` через bound holders).
- File: `bindFile`, `bindFileAction/open/openNow`.
- Voice/audio: `bindVoice`, waveform/progress/speed/title/cover (`applyAudioCover`, `AUDIO_TITLE_CACHE`), `setVoiceTime`.

### D. Спец-типы сообщений
- Article: `bindArticle/bindArticlePhoto/bindArticleButtons`, article gestures/menu.
- Poll: `bindPoll`, `pollSignature`, `setPollVoterKey`, `PollStore`.
- Album: `bindAlbum`.

### E. Реакции/комменты/статус/мета
- Reactions: `bindReactions` (+ media/article rows).
- Comment action/footer: `bindCommentAction` + footer state в `setItems`.
- Meta/status/lock: `setMeta`, `applyLock`, read/forward indicators, upload progress (`bindProgress`).
- Author header: `bindAuthorHeader/openAuthorProfile`.

### F. Меню/жесты/selection
- Selection API + визуал.
- Tap/double-tap/long-press (общий и article-specific), swipe/gesture attach (`attachMessageGestures`).
- Context action dispatch через `ActionListener`.

## 9) Риски (для P2-M2..M4)

1. **Монолит bind/reset**: один метод управляет всеми типами; легко забыть reset → визуальные артефакты при recycle.
2. **Смешение слоёв**: UI + парсинг (`Article/Poll/EntityLinks/StickerStore`) + хранение (`ChatStore/PollStore/ViewStore`) + I/O/декодинг/MediaMetadataRetriever + навигация (`Intent/openInternalLink`).
3. **Состояние вне Msg**: footer/poll/progress/expanded/selection/pulse/caches/inline players — источник рассинхрона и скрытых rebind-правил.
4. **Жесты и long-press**: сложная матрица (selection, links, voice, article manual timer, suppressSpuriousLongPress, scroll guard, RecyclerView touch target switching) — высокий регрессионный риск.
5. **Inline video**: держит player/texture state в holder + глобальный `boundHolders`; утечки/краши при lifecycle гонках.
6. **Производительность**: decode/thumbnail/emoji load в background threads с post-на-главный; кэши LRU ограничены, но bind всё равно тяжёлый.
7. **Нет view types/payloads**: любой чих → полный bind; сложнее точечно оптимизировать.

## 10) Безопасные seam-ы для M2-M4 (behavior-preserving)

Кандидаты (малые, без смены поведения):
- **M2 (renderers/view-holders):** вынести `bindArticle*`, `bindPoll`, `bindAlbum`, `bindLinkPreview/entity/sticker pack`, `bindVoice`, `bindImage/Video/File` в отдельные renderer-классы с явным входом `(H, Msg, ctx, callbacks/state)`. `H` пока оставить общим.
- **M2a:** выделить `MessageGestureBinder` (tapTracker/photo/article/manual long-press wiring) — чисто механический перенос.
- **M3 (mappers):** выделить pure mappers: `MessageMetaFormatter` (time/day/status/lock text), `ReplyPreviewResolver` (quote target/preview/author), `MessageKindResolver` (kind/article/album/sticker/decrypt-placeholder), `PollUiStateResolver`.
- **M4 (diff/bind cleanup):** выделить `MessageDiffCallback`/snapshot builder + state-signature calculators (`progress/footer/poll`) в отдельный класс; позже рассмотреть payloads для progress/poll/footer/meta.
- **Подготовка:** ввести интерфейс `MessageActionCallbacks` вместо прямого `ActionListener` в глубине bind-веток (адаптер остаётся).
- **Тесты перед выносом:** JVM characterization на pure части (`sameContent/snapshotOf/groupedWith/pollSignature/format* /resolveMentionPeer/shortenEntityLinks/quoteTargetId/showsQuote`) и snapshot-based diff cases.

Не трогать в первой итерации: inline video lifecycle, gesture тайминги, порядок reset/bind, формат ссылок/спанов (риск визуальных/поведенческих регрессий).
