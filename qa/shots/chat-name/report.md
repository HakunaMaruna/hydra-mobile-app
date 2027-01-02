# Chat list names: Telegram-style layout fix

## 1. Telegram reference layout
- Screenshot: `/tmp/opencode/shots/telegram_ref.png` (clean Telegram Android chat list from translations.telegram.org, upscaled 2x).
- Reference measurements from Telegram Android `DialogCell.java`:
  - Avatar: 54dp circle at 11dp from left; text column starts at 77dp (12dp gap).
  - Right margin: 11dp.
  - Title line: chat name single line, ellipsize END, width = screen width - 77dp - 14dp - timeWidth; time right-aligned, wrapContent, 14sp gray; mute/pin/check icons compact near title/time and subtracted from name width.
  - Preview line: single line, left 77dp; unread counter at far right (count pill ~18dp+, 13sp white, countLeft = width - countWidth - 16dp); preview width subtracts unread counter width.
  - Title row has no competing weighted spacer; name gets all remaining width; time and counter are wrapContent.
- Telegram screenshots confirm: round avatar + online dot; bold name on top, time on far right; preview below, unread pill on far right; mute icon compact after title; no extra indentation eating title width.

## 2. Hydra root cause and before state
- File: `app/src/main/res/layout/item_chat.xml` (used by ChatsActivity and other chat-row consumers).
- Before:
  - Row horizontal padding: 18dp start/end; avatar 48dp; text column marginStart 12dp; text started at 78dp, right edge 462dp => text column 384dp.
  - Title row: `title` width=0dp weight=1, then `unreadBadge`, then `<Space layout_width=0dp layout_height=1dp layout_weight=1/>`, then mute/pin/mention icons, then time wrapContent.
  - Because both title and Space had weight=1, title only received ~half of the remaining width. Measured in emulator: title TextView width = 179dp (with time 26dp, no badge). With unread badge or icons visible it was even narrower.
  - Unread badge lived in the title row, competing with title/time, instead of preview row like Telegram.
  - Preview TextView was match_parent with no unread badge sibling.
- Before screenshot with long group name: `/tmp/opencode/shots/before_long_group.png` (crop `/tmp/opencode/shots/before_long_group_crop.png`) shows `Alexandria Montgomery...` truncated after ~20 chars.

## 3. Fix / new layout
- File: `app/src/main/res/layout/item_chat.xml`, commit `f05c4ba0` (`fix(chats): give chat names full row width like Telegram`), built by GitHub Actions run `53304134822` / release build 2250; installed/tested build 2252 also contains it.
- Row paddingStart/End: 18dp -> 12dp; top/bottom 8dp unchanged; minHeight 72dp.
- Avatar 48dp unchanged; text column marginStart 12dp unchanged -> text starts at 72dp (12 + 48 + 12), right edge 468dp => text column 396dp.
- Title row: removed competing `Space`; removed `unreadBadge` and `mentionBadge` from title row. Now: title width=0dp weight=1, singleLine=true, maxLines=1, ellipsize=end; muteIcon 14dp (margin 4dp, gone by default); pinIcon 14dp (margin 4dp, gone by default); time wrap_content singleLine maxLines=1; hidden placeholder views kept.
  - Title available width = 396dp - timeWidth (and any visible mute/pin icons). Measured emulator (480dp width): title bounds x=72..442 => 370dp with time x=442..468 (26dp); before title width was 179dp (x=78..257), so +191dp / ~2.07x wider.
- Preview row: new horizontal LinearLayout (match_parent, marginTop=2dp, center_vertical): preview TextView width=0dp weight=1 maxLines=1 ellipsize=end; mentionBadge wrap_content marginStart=6dp gone; unreadBadge wrap_content height=18dp minWidth=18dp marginStart=6dp padding 5dp, 10sp inter_semibold, bg_unread_badge, gone (rightmost).
  - Unread counter no longer reduces title width; it only reduces preview width by its own width + 6dp, exactly like Telegram's preview-line counter.
- Binding code unchanged (IDs preserved): `unreadBadge`, `mentionBadge`, `muteIcon`, `pinIcon`, `time`, `title`, `preview` are bound by id in ChatsActivity / CommunityUi / ShareActivity.

## 4. Emulator tests
- Device: `hydra-light-1`, emulator-5554, 480x800 mdpi, Android API 30, swiftshader; later override sizes 360x640 and 800x480 landscape.
- Build tested: installed `com.haligali.messenger.bob` version 2252 (contains commit f05c4ba0); build 2250 published by our GitHub Actions run. On the isolated second AVD (`hydra-light-2`, emulator-5556) build 2250 (`app-bob-2250.apk`) installed successfully; main test evidence is on emulator-5554.
- Scenarios and results:
  1. Default list at 480x800: title starts at 72dp, ends at 442dp when time is shown (width 370dp) or at 468dp when the chat has no messages/time (width 396dp); preview starts at 72dp; time stays at right edge 442..468. Screenshot: `after_list.png`.
  2. Long group name: `Alexandria Montgomery-Wellington International Project Group` — before shows `Alexandria Montgomery...` (title width 179dp); after shows `Alexandria Montgomery-Wellington International Pro...` at 480dp (full name still slightly too long for 396dp, ellipsis only at end) and fits fully in landscape 800dp. Screenshots: `before_long_group_crop.png`, `after_long_group_crop.png`, `after_channel_list.png`, `after_landscape.png`. Row title bounds 72..468 (no time; timestamp 0 for new chat) => 396dp; in landscape 72..788 => 716dp with time rows at 746..788.
  3. Long channel name: created via UI as `The Extraordinary International Journal Of Advanced Hydra Messaging Resear` (UI max length 70 chars) — displayed in list with end ellipsis `The Extraordinary International Journal Of Advance...` at 480dp (title bounds 72..468, 396dp); at 360dp shows `The Extraordinary International Journal Of ...` (bounds 72..348, 276dp). Screenshots: `after_channel_list.png`, `after_360x640_scrolled.png`. В ландшафтном скриншоте `after_landscape_channel.png` (после дополнительной прокрутки) видны и длинная группа, и канал: обе строки помещаются полностью (bounds 72..788, 716dp).
  4. Long direct chat name: temporarily changed Alice display name to `Alexandria Montgomery-Wellington International Project` (restored to `alice` after test). Direct row at 480dp shows `Alexandria Montgomery-Wellington International...` with time `13:18` at right; title bounds 72..442 (370dp), time 442..468; ellipsis only at end. Screenshot: `after_direct_long.png`.
  5. Unread badge placement: on Alice account list (before/after test data), unread badge rendered on preview line at far right (bounds x=450..468 while title x=72..442, preview x=72..444), not next to title; title width unchanged by unread count. Evidence: `after_alice_unread.png` and UI hierarchy dump.
  6. Alternate sizes: 360x640 portrait (same 480x800 AVD via `wm size 360x640`): long group/channel truncate at end with ellipsis, time still right-aligned; screenshots `after_360x640.png`, `after_360x640_scrolled.png`. 800x480 landscape (`wm size 800x480`): long group fits fully, title uses 716dp; screenshot `after_landscape.png`. Reset with `wm size reset` back to 480x800.
- Notes: emulator shared with concurrent agents; one OOM kill at 13:46; restarted with fresh swap; some ANR/blank frames under load. UI hierarchy measurements confirm layout bounds independent of screenshot timing.

## 5. Дополнительные проверки (после основного отчёта)
- **Вторичные экраны на `item_chat.xml`**:
  - `ShareActivity` (запуск через ACTION_SEND text/plain): строки без времени/превью, название использует всю ширину x=72..468; скриншот `share_activity.png`.
  - `CommunitiesActivity` (нижний док «Пространства»): строка `Matrix` — название x=80..434, время x=434..460; скриншот `communities.png`.
  - `CommunityActivity` (открыт `Matrix`): строка `Test Room` — название x=80..434, превью x=80..460, время x=434..460; скриншот `community.png`.
  - Визуальных наложений/обрезки названия из-за старых весов не обнаружено.
- **Mention + unread одновременно (живой сценарий)**: из Alice в группе `Alexandria Montgomery-Wellington International Project Group` отправлено `@prada hello`; в списке Bob строка показывает title x=72..442 (370dp), превью x=72..415, `mentionBadge @1` x=421..444, `unreadBadge 1` x=450..468. Оба бейджа на строке превью справа, не перекрываются, превью сжимается на их ширину. Скриншот: `mention_unread_bob.png`. После открытия чата unread/mention сбрасываются (проверено).
- **Крупный шрифт**: `font_scale=1.3` — заголовки/превью увеличиваются, время остаётся справа, наложений и обрезания времени нет; превью обрезается с `...`. Скриншот: `font_scale_130.png`. Шрифт 1.5 не проверялся.
- **RTL**: в манифесте `android:supportsRtl="true"`, но `settings put global debug.force_rtl 1` с перезапуском процесса не изменил направление раскладки в этой сборке (bounds остались LTR). Арабская локаль/реальный RTL не проверены.
- **Имя Alice после теста**: в профиле Alice восстановлено `alice` (проверено); в списке Bob после перезахода в чат длинное тестовое имя исчезло (показывается `Алиса в стране` — закэшированное/старое название беседы, не тестовое). Длинное тестовое имя в списке Bob больше не отображается.
- **Ландшафт**: дополнительный скриншот `after_landscape_channel.png` — длинные группа и канал помещаются полностью.

## 6. Остаточные риски
- Однострочный заголовок с `ellipsize=end` — как в Telegram; на узких экранах длинные названия всё равно обрезаются (ожидаемо).
- Вторичные экраны (`ShareActivity`, `CommunitiesActivity`, `CommunityActivity`) проверены скриншотами на 480x800; на других размерах/шрифтах их строки не проверялись.
- Комбинация `mentionBadge` + `unreadBadge` проверена живым сценарием; при очень длинном превью оно сжимается сильнее (ожидаемо) — на 360dp с двумя бейджами не проверялось.
- Крупный шрифт проверен на 1.3; 1.5+ не проверялся.
- RTL/арабская локаль не проверены: `debug.force_rtl` не подействовал в тестовой сборке.
- В списке Bob прямое имя Alice после теста отображается как `Алиса в стране` (не тестовое длинное имя); в профиле Alice — `alice`. Возможна задержка обновления display name в кэше беседы до следующей синхронизации.
- Тестовая сборка 2252 включает параллельные коммиты других агентов (settings/profile/messages/folders); наш дифф изолирован в `item_chat.xml` (f05c4ba0).
