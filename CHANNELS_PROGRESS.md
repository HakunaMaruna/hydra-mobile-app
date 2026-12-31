# Voice Redesign Progress

## Stage 1
- Tap-to-record flow, preview, cleanup.
- Patch for ChatKitChatActivity and MessageAdapter uploaded.
- Workflow applies patch before build.

## Stage 2
- Fixed missing `ic_stop` drawable and AAPT dimension units.
- GitHub Actions build #538 completed successfully.
- APK (alice): https://github.com/HakunaMaruna/haligali/releases/download/apk-latest/app-alice-debug.apk
- APK (bob): https://github.com/HakunaMaruna/haligali/releases/download/apk-latest/app-bob-debug.apk

## 2026-12-09 — Визуальный редактор форматирования (Rich text)

- Старые кнопки вставки HTML-тегов удалены (`insertFormatTag`, `wireCaptionFormat`, `bindFormatBar`, панели `formatBar` в трёх layout).
- Добавлены `ui/RichText.java`, `ui/RichEditText.java`, `ui/RichTextPanel.java` и общая панель `composer_format_panel.xml`.
- Поле ввода заменино на `RichEditText`; отправка, подпись и описание канала сериализуются в безопасный HTML (`RichText.toHtml`), черновики хранят HTML.
- `MessageAdapter` показывает спойлер и раскрывает его по нажатию; превью чатов и ответов используют `RichText.toPlain`.
- Локальная сборка `./gradlew :app:assembleDebug` — BUILD SUCCESSFUL.

## 2026-12-09 — Меню выделения и память выделения

- `RichEditText` теперь хранит последнее непустое выделение (`savedStart`/`savedEnd`).
- В системное меню выделения добавлены пункты стилей: Ж, К, Ч, З, моно, код, спойлер, цитата, ссылка, сброс.
- Пункт меню и кнопка панели применяют стиль к сохранённому диапазону, даже если фокус ушёл из поля.
- `RichText.toggle`, `applyLink`, `clearFormatting` принимают диапазон явно.
- Пункты меню выделения подписаны словами: «Жирный», «Курсив», «Подчёркнутый», «Зачёркнутый», «Моно», «Код», «Спойлер», «Цитата», «Ссылка», «Сброс».

## 2026-12-09 — Кнопки панели без фокуса

- Все кнопки `composer_format_panel.xml` (`formatToggle`, `fmtBold`…`fmtPlain`) получили `android:focusable="false"`.
- Нажатие на стиль больше не забирает фокус у поля ввода: выделение остаётся видимым, стиль применяется к нему.

## 2026-12-09 — Вид блока «Цитата»

- `RichText.Quote` теперь рисует серую скруглённую подложку внутри пузыря и разноцветную полосу слева (мятный → синий → фиолетовый) вместо синей полосы Android.
- Подложка полупрозрачная, поэтому читается и в светлой, и в тёмной теме, и в своих, и в чужих пузырях.
- `MessageAdapter.formatBody` заменяет стандартный `QuoteSpan` на `RichText.Quote`, поэтому все цитаты в сообщениях выглядят одинаково.
- Описание канала в шапке чата показывает цитаты через `RichText.fromHtml`, тем же видом.

## 2026-12-09 — Полосы под ссылкой внутри цитаты

- Соседние строки цитаты больше не перекрываются: подложка рисуется по одной строке встык, скругляются только внешние углы.
- Полупрозрачная подложка больше не даёт тёмных полос на стыках строк (было видно как «слои» под ссылкой).
- Цветная полоса слева рисуется тем же путём и остаётся непрерывной.

## 2026-12-09 — Пульс вместо синего выделения

- Синяя обводка играющего голосового пузыря (`bg_active_stroke`) удалена, файл drawable удалён.
- Играющий голосовой пузырь теперь пульсирует: масштаб 1 → 1.015 и прозрачность 1 → 0.7, цикл 700 мс.
- Выбранные сообщения (одиночный и множественный выбор) тоже пульсируют; синяя заливка строки `0x226C5CE7` убрана.
- Пульс отменяется при переиспользовании строки, чтобы анимация не оставалась на чужих сообщениях.

## 2026-12-09 — Долгий тап и форматирование в превью ответа

- Долгий тап по тексту сообщения снова открывает меню: обработчик повешен не только на пузырь, но и на текст, строку времени, подпись, блок ответа, голосовую и файловую строку (раньше эти вложенные view съедали касание).
- Превью ответа (цитата) парсит HTML и показывает только стили текста: теги `<blockquote>`, `<b>` и другие больше не видны как код.
- `fullReplyPreview` берёт текст оригинала без разметки (`RichText.toPlain`).

## 2026-12-09 — Загрузка сообщений и очистка для обоих

- Порядок: серверные `<delay/>` имеют точность до секунды, поэтому у многих сообщений была одна метка времени и порядок решал случайный id. Теперь записи страницы MAM получают строго возрастающие метки в порядке архива — один и тот же синк всегда даёт один и тот же чат.
- Метки «из будущего» больше не схлопываются в «сейчас»: они считаются неизвестными и расставляются по таймлайну архива.
- Синхронизация MAM теперь ограничена курсором (`start = mam_since − 2 мин`) и всегда берёт последнюю страницу диапазона. Раньше каждое подключение заново скачивало весь хвост архива — это и выглядело как бесконечная «загрузка».
- Во время пакетной вставки MAM события UI не рассылаются на каждое сообщение: список обновляется один раз в конце пакета, поэтому чат больше не перестраивается десятки раз за синк.
- «Очистить чат» теперь вызывает `XmppManager.clearChatHistory`: локально чистит, отправляет контроль `HGCLEAR1:<ts>` собеседнику и серверный хук `mod_hg_clear` вычищает MAM и offline-очередь для обоих. Раньше сообщение не отправлялось и у собеседника чат оставался.
- При получении контроля берётся время не раньше метки в теле: для живого сообщения — текущее время устройства, для архивного — метка `<delay/>`. Часы отправителя больше не оставляют часть старых сообщений у получателя.

## 2026-12-09 — Единое меню «три точки» для чата и канала

- Новый общий компонент `ui/ChatMenu.java` + `chat_menu.xml` + `chat_menu_row.xml`: один вид меню для личного чата и для канала.
- Внешний вид: скруглённая тёмная поверхность `#26242E` (радиус 16dp, тонкая рамка, тень), строка 50dp, иконка 22dp с тонкой обводкой, отступ 16dp, текст 15sp в одну строку с обрезкой по краю, ripple без рамок, группы разделены пустым промежутком.
- Анимация: появление 180 мс (прозрачность + масштаб 0.96 → 1), скрытие 120 мс; одинаково для обоих экранов.
- Меню больше не содержит заголовка и кнопки «X», как в референсе.
- Порядок пунктов единый: поиск → уведомления → действия типа чата → опасное действие.
- Различия задаются декларативно по типу и роли: в личном чате — к первому сообщению, история, очистка, удаление; в канале — настройки и приглашение для владельца/админа, жалоба для участника, «Покинуть» для всех.
- Роль канала кешируется в `applyChannelPermissions`; неизвестная роль считается менеджерской, как и право писать.
- Уведомления теперь один пункт с текущим состоянием (вкл/выкл) вместо вложенного меню; обработчик `toggleMute` и состояние `MuteStore` сохранены.
- Ширина меню — не больше 300dp и не больше ширины экрана минус 32dp; прижато к правому краю иконки.

## 2026-12-09 — Меню уже

- Ширина меню уменьшена с 300dp до 232dp, отступ от краёв экрана — 56dp на сторону. Меню больше не занимает почти весь экран.

## 2026-12-09 — Фото и видео: предпросмотр, подпись и «Не сжимать»

- Причина, почему подпись не показывалась при выборе из галереи: галерея открывалась мультивыбором (`GetMultipleContents`) и сразу вызывала `sendPickedMedia(..., "", false)` — шаг предпросмотра и подписи пропускался, фото всегда сжималось. Камера и одиночный выбор шли через `onMediaPicked` → `dialog_send_photo` → `dialog_caption`.
- Теперь любой выбор (галерея, мультивыбор, камера, видео) открывает один экран `dialog_media_preview.xml`: превью фото или первый кадр видео, многострочная подпись с панелью форматирования, переключатель «Не сжимать» (только фото), «Отправить как файл», «Отмена» и «Отправить». Окно поднимается над клавиатурой (`SOFT_INPUT_ADJUST_RESIZE`).
- Мультивыбор: подпись уходит с первым файлом, остальные — без подписи; лимит 10 сохранён.
- «Не сжимать»: флаг идёт из экрана в `sendPickedMedia` → `XmppManager.sendMedia(..., noCompress)` → `Msg.original` и поле `orig` в `HGMEDIA1`-дескрипторе. При включённом флаге `MediaStore.compressImage` не вызывается, загружаются исходные байты. Видео не сжимается никогда.
- Отображение: фото и видео с подписью — один бабл без зазоров: медиа вплотную к верхнему и боковым краям (padding бабла 0), ниже плашка подписи (12dp по бокам), время и галочки в правом нижнем углу плашки. Фото без подписи — как раньше, время поверх снимка.
- Видео с локальным файлом теперь показывает кадр на всю ширину бабла (220dp, centerCrop) с кнопкой Play; если файла ещё нет — прежняя строка файла с длительностью и Play.

## Предпросмотр медиа: клавиатура и ширина (2026-12-09)

- Экран предпросмотра фото/видео теперь прокручивается и сжимается под клавиатуру: подпись, «Не сжимать» и кнопки остаются доступны.
- Ширина карточки уменьшена: не больше 340dp, по 24dp отступа от краёв.
- Карточка компактнее: скругление 20dp, меньше отступы, кнопка «Отправить» — акцентная пилюля.
- Кнопка «Отправить» больше не обрезается: «Отправить как файл» вынесена отдельной строкой, «Отмена» и «Отправить» — в нижнем ряду.

## 2026-12-09 — Обои чатов и каналов
- Добавлено `WallpaperStore`: глобальные и индивидуальные обои, 6 встроенных пресетов, загрузка своего фото во внутреннее хранилище, приоритет индивидуальные -> глобальные -> по умолчанию.
- Добавлен `WallpaperSettingsActivity` и строка в глобальных настройках; пункт «Изменить обои» в меню чата открывает настройку для текущего чата/канала.
- Фон ленты сообщений применяется в `ChatKitChatActivity` и обновляется при возврате из настроек.

## 2026-12-09 — Fix photo+caption bubble width collapse
- `MessageAdapter.bindImage`: captioned photos now fill the card width instead of shrinking to the rendered photo width; caption stretches to card width.
- Removed `fitPhotoCaptionBubbleToImage` width override for captioned photos.
- Build: 48324717171 (success), commit 2af0fe1.

## 2026-12-09 — Chat bottom UI, edge-to-edge wallpaper and default wallpaper image

- Downloaded https://basepic.com/6zuVLEmH full-resolution image into app/src/main/res/drawable/wallpaper_default.jpg and made it the default preset.
- WallpaperStore.applySpec now shows the default image through the chat wallpaper ImageView with center crop; WallpaperSettingsActivity shows it as "По умолчанию".
- Chat screen uses edge-to-edge: status/navigation bar insets are applied to the header and floating composer; wallpaper/content frame reaches the bottom of the screen.
- Composer is now a semi-transparent floating island over the wallpaper; opaque strip under Aa removed; jump-bottom button uses the same island surface.
- Message list scrolls under the composer with bottom padding updated from composer height and insets (clipToPadding=false).

## 2026-12-09 — Replace download text buttons with download icons globally
- Photo bubble download action (`imageAction`) is now an `ImageView` using `ic_download` instead of a text "Скачать" chip.
- File bubble download action already uses `ic_download`/`ic_play` icons; both now share the same icon style and touch target.

## 2026-12-09 — Adaptive photo album grid in message bubble
- Replaced text album listing with an adaptive media grid in MessageAdapter.bindAlbum.
- Supports 1/2/3/4/5+ photos: 1x1, two columns, 1 large + 2 small, 2x2, and +N overlay for overflow.
- Added placeholder/error icons and tap-to-open for each cell.

## 2026-12-09 — Отправка нескольких фото одним альбомом

- При выборе 2+ фото в галерее теперь отправляется одно сообщение-альбом с сеткой (через `XmppManager.sendAlbum`), а не набор отдельных сообщений.
- Дескриптор `HGMEDIA1` расширен полем `items` (массив url/key/mime/name); приём разбирает альбом в `Msg.albumMediaUrls`/`albumMediaKeys`.
- Добавлены колонки `albumUrls`/`albumKeys` в `messages` (миграция v3→v4) и сериализация в `ChatStore`.
- Существующая сетка `MessageAdapter.bindAlbum` теперь получает реальные данные при отправке и приёме.

## 2026-12-09 — Возврат меню «Создать» и удаление чатов

- FAB «+» снова открывает меню «Создать»; пункт «Новый чат» открывает `NewChatActivity`.
- Пункт «Создать канал» возвращён в меню.
- Добавлен `DeletedChatsStore`: удалённый чат не восстанавливается из сообщений, MAM-синхронизации или БД; явный «Начать чат»/создание канала снимает метку.
- Коммиты запушены в `voice-redesign`.

## 2026-12-10 — Замок шифрования в чате, возврат канала в публичный, шапка чата

- `XmppManager.setChannelPrivate` теперь отправляет только два ответа формы (`muc#roomconfig_membersonly`, `muc#roomconfig_publicroom`) в существующую форму комнаты и снимает пароль при возврате в публичный режим. Раньше форма собиралась с нуля, сервер отклонял её, и переключатель откатывался обратно в «закрытый».
- При переходе канала в публичный режим OMEMO выключается автоматически: групповое шифрование работает только в закрытой комнате, и пользователь видит пояснение.
- В шапке личного чата добавлена кнопка-замок: включает и выключает E2E шифрование. Состояние хранится в `ChannelSettings.chatEncryption` (по умолчанию включено) и передаётся собеседнику управляющим сообщением `HGENC1:on|off`.
- Когда собеседник выключает шифрование, под шапкой появляется предупреждение «Собеседник выключил шифрование. Чат не зашифрован.» с крестиком. Повторное включение скрывает его.
- При выключенном замке сообщения, фото и альбомы уходят обычным текстом, без OMEMO и без обмена ключами.
- Шапка чата перестроена: статус, замок и звук уведомлений стоят во второй строке, поэтому больше не уезжают к меню «три точки».
- `assembleAliceDebug` — успешная сборка.

## 2026-12-10 — Высота шапки чата

- Шапка чата стала свободной по высоте (`wrap_content`) с минимумом 64 dp (`hg_chat_header_height`) и отступами 4 dp сверху и снизу. Раньше высота была жёстко 56 dp, и вторая строка (статус, замок, звук) обрезалась.

## 2026-12-10 — Статья в канале (редактор и карточка в ленте)

- В меню скрепки канала добавлен пункт «Статья» (иконка `ic_compose`, существующая, тонируется как остальные пункты). В личных чатах и группах пункт скрыт.
- Новый экран `ArticleEditorActivity`: «Название», «Ваш текст…», отмена и возврат действий (стек снимков), заголовки H1/H2, маркированный и нумерованный списки, цитата, блок кода, ссылки и остальное форматирование из общей панели `composer_format_panel`.
- Черновик статьи хранится в `DraftStore` по ключу `<peer>#article`; при закрытии с текстом показывается тост «Статья сохранена в черновиках». Пустую статью отправить нельзя.
- Транспорт: статья уходит одним сообщением канала с заголовком `HGART1\n<название>\n<html тела>` (`util/Article`). Схема БД не менялась; старые клиенты показывают тело как текст.
- В ленте статья рисуется отдельной карточкой на всю ширину (`bg_card`): источник, крупный заголовок, тело с абзацами, цитатами и кодом; длинный текст сворачивается до 16 строк с кнопкой «Читать полностью».
- `RichText` получил `Heading` (H1/H2, сериализация в `<h1>`/`<h2>`); превью чата, ответы и уведомления показывают название статьи вместо служебного заголовка.
- `assembleAliceDebug` — успешная сборка. Визуально на устройстве не проверено.

## 2026-12-10 — Стена: единая лента каналов

- `WallActivity` переписан с демо-`ListView` на `RecyclerView` + общий `MessageAdapter`, поэтому пост на стене выглядит так же, как в канале: текст, фото, альбомы, опросы и статья.
- Лента собирается из `ChatStore.messagesFor` по всем каналам из `ChatStore.conversations()`, сортируется по времени (по умолчанию сначала новые), ограничена 300 постами. Композера нет — это экран чтения.
- Нижний островок остался в разметке под лентой (`BottomIsland.attach(TAB_WALL)`), поэтому виден при скролле и переходе.
- Шестерёнка (`ic_settings`) в шапке открывает настройки стены: «Только статьи», «Сначала новые» и переключатели каналов. Настройки хранятся в `WallPrefs`.
- Тап по посту открывает канал и прокручивает к этому посту: `ChatKitChatActivity.EXTRA_FOCUS_ID` + существующий `jumpToMessage`.
- `MessageAdapter` получил `setWallMode(true)` (ширина карточки до 95% вместо 75%) и `setOpenListener` для тапа по строке; в обычном чате поведение не изменилось.
- Новые посты появляются на стене сразу: экран слушает `XmppListener.onMessage` только для каналов.
- `assembleAliceDebug` — успешная сборка. Визуально на устройстве не проверено.

## 2026-12-10 — Каталог каналов: свои каналы всегда в списке

- `XmppManager.listChannelCatalog()` теперь объединяет ответ сервера со списком каналов на устройстве (`ChatStore.conversations()`).
- Приватный или скрытый канал, а также недоступный MUC-сервис больше не делают каталог пустым: локальный канал виден в списке и открывается.
- Если соединения нет, каталог показывает каналы устройства вместо пустого экрана (`withLocalChannels`).

## 2026-12-10 — Новый редактор статей: Quill в WebView

- Самодельная панель стилей заменена на визуальный редактор документа: `app/src/main/assets/article_editor/` (`index.html`, `quill.js`, `quill.snow.css`; Quill 2.0.3, MIT).
- Trix не подошёл: в нём нет заголовков H1/H2, а карточка статьи строится на них; кроме того, он отдаёт `<div>`-блоки и не даёт менять разметку. Взят редактор с заголовками, списками, цитатой и ссылкой.
- Панель: H1, H2, Ж, К, Ч, З, маркированный и нумерованный списки, цитата, ссылка, отмена, возврат, сброс. Активный стиль подсвечивается синим.
- Заголовок статьи остался нативным полем над документом; счётчик слов и символов обновляется из страницы через `AndroidEditor.onChange`.
- Цвета страницы приходят из ресурсов (`--bg`, `--fg`, `--accent`), поэтому редактор совпадает со светлой и тёмной темой.
- Черновик хранится как раньше: `название \u001F HTML` в `DraftStore`; отправка берёт HTML из `window.__html()`.
- Нумерованные списки уходят в ленту строками «1. текст»: рендер сообщений знает только маркеры.
- `RichText.fromHtml` склеивает `<p>` в абзац и сохраняет `BulletSpan`, поэтому текст статьи в карточке читается без двойных пустых строк.
- Локальная сборка `./gradlew assembleAliceDebug` — BUILD SUCCESSFUL.

## 2026-12-10 — Редактор в стиле приложения, замочек в пузыре, тестовая статья

- Поле текста статьи стало полем ввода приложения: серый фон `hg_surface_2`, рамка и радиус 16dp. Поле названия — тот же стиль (`bg_field`, 56dp). Страница берёт цвет поля из ресурсов (`--field`).
- Кнопки форматирования перенесены вниз страницы: одна белая панель с тенью под текстом, 13 кнопок в две строки, активный стиль подсвечен синим.
- В пузыре появился маленький замочек рядом со временем: `ic_lock` зелёный (`hg_success`), если сообщение пришло зашифрованным, `ic_lock_off` красный (`hg_danger`), если открытым текстом. Флаг берётся из `Msg.encrypted`, поэтому замочек не врёт, когда шифрование не сработало.
- В шапке редактора кнопка «Пример»: вставляет готовую тестовую статью (H1/H2, фото, ссылки, цитата, списки, форма заявки чекбоксами) — её можно сразу отправить в канал.
- Карточка статьи показывает первое `<img>` из тела как фото 180dp, тег из текста вырезается. Картинка грузится через `LinkPreviewFetcher.loadImage`.
- Проверка страницы редактора в браузере (390×844): панель внизу (742–844), поле-карточка сверху, 13 кнопок, фото отображается, экспорт даёт `<h1>`, `<h2>`, `<p>`, `<ul>`, `<a>`, `<blockquote>`, `1.` для нумерованного, без горизонтальной прокрутки.
- `assembleAliceDebug` и `assembleBobDebug` — BUILD SUCCESSFUL. На устройстве не проверено.

## 2026-12-10 — Приглашения подписчиков: экран, уведомление, предпросмотр

- Чаты зашифрованы по умолчанию (`ChannelSettings.chatEncryption` = true). Выключение замка теперь идёт через диалог «Отключить шифрование?» с кнопками «Отмена» и «Отключить»; отмена оставляет шифрование включённым.
- Модалка «Пригласить друзей» удалена. Кнопка «Пригласить подписчиков» открывает отдельный экран `ChannelInviteActivity`: шапка с назад, поле «Поиск пользователя», список людей с кружком выбора, «Приглашён» для уже отправленных, нижняя панель «Отмена» / «Пригласить (N)».
- Поиск идёт по друзьям и (с двух букв) по каталогу пользователей сервера (`XmppManager.searchUsers`). Люди, уже состоящие в канале, в списке не показываются. Возврат назад очищает поиск и выбор: экран просто закрывается.
- Отправленные приглашения запоминаются в `ChannelInviteStore.sent/addSent/removeSent`, поэтому в списке подписчиков приглашённый виден с пометкой «Приглашён» и не входит в счётчик, пока не примет приглашение.
- Получателю приходит отдельное уведомление «Приглашение в канал» (`Notifier.showChannelInvite`), а не уведомление о новом посте. Тап открывает список чатов.
- В списке чатов карточка приглашения по-прежнему с кнопками «Принять» и «Отклонить». Тап по самой карточке открывает тёмную модалку предпросмотра с неоновой обводкой: аватар и название, бейдж «Публичный/Закрытый», OMEMO, число подписчиков, описание, «Пригласил: …», кнопки «Принять приглашение» и «Отклонить», закрытие по «×» или тапу вне окна.
- «Принять» в карточке и в модалке вступает в канал и сразу открывает его как обычный чат; «Отклонить» удаляет приглашение и карточку.
- Формулировки «Добавить подписчиков» заменены на «Пригласить подписчиков» / «Пригласить друзей»; прямого добавления людей в канал в интерфейсе нет.
- `assembleAliceDebug` и `assembleBobDebug` — BUILD SUCCESSFUL. На устройстве не проверено.

## 2026-12-10 — Замочек на каждом сообщении, новая панель редактора, посты канала

- Найдена причина «статья не отправляется»: в `XmppManager.sendChannelMessage` сообщение собиралось без тела (`MessageBuilder` без `setBody`), сервер его отбрасывал. Теперь ставится тип `groupchat` и `mb.setBody(text)`. Это касается любого поста канала, не только статьи.
- Замочек теперь стоит на каждом пузыре, в том числе в группе сообщений, где строка времени скрыта. Для сообщений без времени замочек получает свой отступ снизу. Карточка статьи тоже получила замочек (`articleLock`).
- Панель форматирования переделана: без белых линий и разделителей, фон в тон полю ввода (`--field`), радиус 12dp как у полей, кнопки 36×34 вместо 40×38, иконки приглушённые, активная кнопка — синяя. Ширина панели равна ширине поля (12dp от краёв), две строки, горизонтальной прокрутки нет.
- Проверка страницы в браузере 390px: панель 366px = поле 366px, 13 кнопок, 2 строки, без разделителей, `scrollWidth == clientWidth`. Проверены светлая и тёмная палитры (скриншоты в чате).
- `assembleAliceDebug` и `assembleBobDebug` — BUILD SUCCESSFUL. На устройстве не проверено.

## 2026-12-10 — Статья, стена, список каналов

## Обновление 2026-12-08 — исправление повторной загрузки истории чата

- Причина: `AppDatabase` использовал `fallbackToDestructiveMigration()` при неполной цепочке миграций (была только `MIGRATION_2_3`), поэтому при обновлении с v1/v2 Room уничтожал БД — история терялась и MAM грузил её заново.
- Решение: добавлены `MIGRATION_1_2` (медиа-колонки) и зарегистрированы обе миграции `MIGRATION_1_2`, `MIGRATION_2_3`; `fallbackToDestructiveMigration()` сохранён как запасной вариант.
- Исправлены импорты `androidx.room.*` в `AppDatabase.java` (были искалечены при пуше).
- Сборка APK успешна: GitHub Actions run 421 (status success).
- Прямые ссылки APK (run 421):
  - Alice: https://github.com/HakunaMaruna/haligali/releases/download/apk-latest/app-alice-421.apk
  - Bob: https://github.com/HakunaMaruna/haligali/releases/download/apk-latest/app-bob-421.apk

## Обновление 2026-12-08 — исправление повторной загрузки истории чата

- Причина: `AppDatabase` использовал `fallbackToDestructiveMigration()` при неполной цепочке миграций (была только `MIGRATION_2_3`), поэтому при обновлении с v1/v2 Room уничтожал БД — история терялась и MAM грузил её заново.
- Решение: добавлены `MIGRATION_1_2` (медиа-колонки) и зарегистрированы обе миграции `MIGRATION_1_2`, `MIGRATION_2_3`; `fallbackToDestructiveMigration()` сохранён как запасной вариант.
- Исправлены импорты `androidx.room.*` в `AppDatabase.java` (были искалечены при пуше).
- Сборка APK успешна: GitHub Actions run 421 (status success).
- Прямые ссылки APK (run 421):
  - Alice: https://github.com/HakunaMaruna/haligali/releases/download/apk-latest/app-alice-421.apk
  - Bob: https://github.com/HakunaMaruna/haligali/releases/download/apk-latest/app-bob-421.apk

## Обновление 2026-12-08 — исправление повторной загрузки истории чата

- Причина: `AppDatabase` использовал `fallbackToDestructiveMigration()` при неполной цепочке миграций (была только `MIGRATION_2_3`), поэтому при обновлении с v1/v2 Room уничтожал БД — история терялась и MAM грузил её заново.
- Решение: добавлены `MIGRATION_1_2` (медиа-колонки) и зарегистрированы обе миграции `MIGRATION_1_2`, `MIGRATION_2_3`; `fallbackToDestructiveMigration()` сохранён как запасной вариант.
- Исправлены импорты `androidx.room.*` в `AppDatabase.java` (были искалечены при пуше).
- Сборка APK успешна: GitHub Actions run 421 (status success).
- Прямые ссылки APK (run 421):
  - Alice: https://github.com/HakunaMaruna/haligali/releases/download/apk-latest/app-alice-421.apk
  - Bob: https://github.com/HakunaMaruna/haligali/releases/download/apk-latest/app-bob-421.apk

## Обновление 2026-12-08 — исправление повторной загрузки истории чата

- Причина: `AppDatabase` использовал `fallbackToDestructiveMigration()` при неполной цепочке миграций (была только `MIGRATION_2_3`), поэтому при обновлении с v1/v2 Room уничтожал БД — история терялась и MAM грузил её заново.
- Решение: добавлены `MIGRATION_1_2` (медиа-колонки) и зарегистрированы обе миграции `MIGRATION_1_2`, `MIGRATION_2_3`; `fallbackToDestructiveMigration()` сохранён как запасной вариант.
- Исправлены импорты `androidx.room.*` в `AppDatabase.java` (были искалечены при пуше).
- Сборка APK успешна: GitHub Actions run 421 (status success).
- Прямые ссылки APK (run 421):
  - Alice: https://github.com/HakunaMaruna/haligali/releases/download/apk-latest/app-alice-421.apk
  - Bob: https://github.com/HakunaMaruna/haligali/releases/download/apk-latest/app-bob-421.apk

## Обновление 2026-12-08 — исправление повторной загрузки истории чата

- Причина: `AppDatabase` использовал `fallbackToDestructiveMigration()` при неполной цепочке миграций (была только `MIGRATION_2_3`), поэтому при обновлении с v1/v2 Room уничтожал БД — история терялась и MAM грузил её заново.
- Решение: добавлены `MIGRATION_1_2` (медиа-колонки) и зарегистрированы обе миграции `MIGRATION_1_2`, `MIGRATION_2_3`; `fallbackToDestructiveMigration()` сохранён как запасной вариант.
- Исправлены импорты `androidx.room.*` в `AppDatabase.java` (были искалечены при пуше).
- Сборка APK успешна: GitHub Actions run 421 (status success).
- Прямые ссылки APK (run 421):
  - Alice: https://github.com/HakunaMaruna/haligali/releases/download/apk-latest/app-alice-421.apk
  - Bob: https://github.com/HakunaMaruna/haligali/releases/download/apk-latest/app-bob-421.apk

## Обновление 2026-12-08 — исправление повторной загрузки истории чата

- Причина: `AppDatabase` использовал `fallbackToDestructiveMigration()` при неполной цепочке миграций (была только `MIGRATION_2_3`), поэтому при обновлении с v1/v2 Room уничтожал БД — история терялась и MAM грузил её заново.
- Решение: добавлены `MIGRATION_1_2` (медиа-колонки) и зарегистрированы обе миграции `MIGRATION_1_2`, `MIGRATION_2_3`; `fallbackToDestructiveMigration()` сохранён как запасной вариант.
- Исправлены импорты `androidx.room.*` в `AppDatabase.java` (были искалечены при пуше).
- Сборка APK успешна: GitHub Actions run 421 (status success).
- Прямые ссылки APK (run 421):
  - Alice: https://github.com/HakunaMaruna/haligali/releases/download/apk-latest/app-alice-421.apk
  - Bob: https://github.com/HakunaMaruna/haligali/releases/download/apk-latest/app-bob-421.apk

## Обновление 2026-12-08 — исправление повторной загрузки истории чата

- Причина: `AppDatabase` использовал `fallbackToDestructiveMigration()` при неполной цепочке миграций (была только `MIGRATION_2_3`), поэтому при обновлении с v1/v2 Room уничтожал БД — история терялась и MAM грузил её заново.
- Решение: добавлены `MIGRATION_1_2` (медиа-колонки) и зарегистрированы обе миграции `MIGRATION_1_2`, `MIGRATION_2_3`; `fallbackToDestructiveMigration()` сохранён как запасной вариант.
- Исправлены импорты `androidx.room.*` в `AppDatabase.java` (были искалечены при пуше).
- Сборка APK успешна: GitHub Actions run 421 (status success).
- Прямые ссылки APK (run 421):
  - Alice: https://github.com/HakunaMaruna/haligali/releases/download/apk-latest/app-alice-421.apk
  - Bob: https://github.com/HakunaMaruna/haligali/releases/download/apk-latest/app-bob-421.apk

## Обновление 2026-12-08 — исправление повторной загрузки истории чата

- Причина: `AppDatabase` использовал `fallbackToDestructiveMigration()` при неполной цепочке миграций (была только `MIGRATION_2_3`), поэтому при обновлении с v1/v2 Room уничтожал БД — история терялась и MAM грузил её заново.
- Решение: добавлены `MIGRATION_1_2` (медиа-колонки) и зарегистрированы обе миграции `MIGRATION_1_2`, `MIGRATION_2_3`; `fallbackToDestructiveMigration()` сохранён как запасной вариант.
- Исправлены импорты `androidx.room.*` в `AppDatabase.java` (были искалечены при пуше).
- Сборка APK успешна: GitHub Actions run 421 (status success).
- Прямые ссылки APK (run 421):
  - Alice: https://github.com/HakunaMaruna/haligali/releases/download/apk-latest/app-alice-421.apk
  - Bob: https://github.com/HakunaMaruna/haligali/releases/download/apk-latest/app-bob-421.apk

## Обновление 2026-12-08 — исправление повторной загрузки истории чата

- Причина: `AppDatabase` использовал `fallbackToDestructiveMigration()` при неполной цепочке миграций (была только `MIGRATION_2_3`), поэтому при обновлении с v1/v2 Room уничтожал БД — история терялась и MAM грузил её заново.
- Решение: добавлены `MIGRATION_1_2` (медиа-колонки) и зарегистрированы обе миграции `MIGRATION_1_2`, `MIGRATION_2_3`; `fallbackToDestructiveMigration()` сохранён как запасной вариант.
- Исправлены импорты `androidx.room.*` в `AppDatabase.java` (были искалечены при пуше).
- Сборка APK успешна: GitHub Actions run 421 (status success).
- Прямые ссылки APK (run 421):
  - Alice: https://github.com/HakunaMaruna/haligali/releases/download/apk-latest/app-alice-421.apk
  - Bob: https://github.com/HakunaMaruna/haligali/releases/download/apk-latest/app-bob-421.apk

## Обновление 2026-12-08 — исправление повторной загрузки истории чата

- Причина: `AppDatabase` использовал `fallbackToDestructiveMigration()` при неполной цепочке миграций (была только `MIGRATION_2_3`), поэтому при обновлении с v1/v2 Room уничтожал БД — история терялась и MAM грузил её заново.
- Решение: добавлены `MIGRATION_1_2` (медиа-колонки) и зарегистрированы обе миграции `MIGRATION_1_2`, `MIGRATION_2_3`; `fallbackToDestructiveMigration()` сохранён как запасной вариант.
- Исправлены импорты `androidx.room.*` в `AppDatabase.java` (были искалечены при пуше).
- Сборка APK успешна: GitHub Actions run 421 (status success).
- Прямые ссылки APK (run 421):
  - Alice: https://github.com/HakunaMaruna/haligali/releases/download/apk-latest/app-alice-421.apk
  - Bob: https://github.com/HakunaMaruna/haligali/releases/download/apk-latest/app-bob-421.apk

## Обновление 2026-12-08 — исправление повторной загрузки истории чата

- Причина: `AppDatabase` использовал `fallbackToDestructiveMigration()` при неполной цепочке миграций (была только `MIGRATION_2_3`), поэтому при обновлении с v1/v2 Room уничтожал БД — история терялась и MAM грузил её заново.
- Решение: добавлены `MIGRATION_1_2` (медиа-колонки) и зарегистрированы обе миграции `MIGRATION_1_2`, `MIGRATION_2_3`; `fallbackToDestructiveMigration()` сохранён как запасной вариант.
- Исправлены импорты `androidx.room.*` в `AppDatabase.java` (были искалечены при пуше).
- Сборка APK успешна: GitHub Actions run 421 (status success).
- Прямые ссылки APK (run 421):
  - Alice: https://github.com/HakunaMaruna/haligali/releases/download/apk-latest/app-alice-421.apk
  - Bob: https://github.com/HakunaMaruna/haligali/releases/download/apk-latest/app-bob-421.apk

## Обновление 2026-12-08 — исправление повторной загрузки истории чата

- Причина: `AppDatabase` использовал `fallbackToDestructiveMigration()` при неполной цепочке миграций (была только `MIGRATION_2_3`), поэтому при обновлении с v1/v2 Room уничтожал БД — история терялась и MAM грузил её заново.
- Решение: добавлены `MIGRATION_1_2` (медиа-колонки) и зарегистрированы обе миграции `MIGRATION_1_2`, `MIGRATION_2_3`; `fallbackToDestructiveMigration()` сохранён как запасной вариант.
- Исправлены импорты `androidx.room.*` в `AppDatabase.java` (были искалечены при пуше).
- Сборка APK успешна: GitHub Actions run 421 (status success).
- Прямые ссылки APK (run 421):
  - Alice: https://github.com/HakunaMaruna/haligali/releases/download/apk-latest/app-alice-421.apk
  - Bob: https://github.com/HakunaMaruna/haligali/releases/download/apk-latest/app-bob-421.apk

## Обновление 2026-12-08 — исправление повторной загрузки истории чата

- Причина: `AppDatabase` использовал `fallbackToDestructiveMigration()` при неполной цепочке миграций (была только `MIGRATION_2_3`), поэтому при обновлении с v1/v2 Room уничтожал БД — история терялась и MAM грузил её заново.
- Решение: добавлены `MIGRATION_1_2` (медиа-колонки) и зарегистрированы обе миграции `MIGRATION_1_2`, `MIGRATION_2_3`; `fallbackToDestructiveMigration()` сохранён как запасной вариант.
- Исправлены импорты `androidx.room.*` в `AppDatabase.java` (были искалечены при пуше).
- Сборка APK успешна: GitHub Actions run 421 (status success).
- Прямые ссылки APK (run 421):
  - Alice: https://github.com/HakunaMaruna/haligali/releases/download/apk-latest/app-alice-421.apk
  - Bob: https://github.com/HakunaMaruna/haligali/releases/download/apk-latest/app-bob-421.apk

## Обновление 2026-12-08 — исправление повторной загрузки истории чата

- Причина: `AppDatabase` использовал `fallbackToDestructiveMigration()` при неполной цепочке миграций (была только `MIGRATION_2_3`), поэтому при обновлении с v1/v2 Room уничтожал БД — история терялась и MAM грузил её заново.
- Решение: добавлены `MIGRATION_1_2` (медиа-колонки) и зарегистрированы обе миграции `MIGRATION_1_2`, `MIGRATION_2_3`; `fallbackToDestructiveMigration()` сохранён как запасной вариант.
- Исправлены импорты `androidx.room.*` в `AppDatabase.java` (были искалечены при пуше).
- Сборка APK успешна: GitHub Actions run 421 (status success).
- Прямые ссылки APK (run 421):
  - Alice: https://github.com/HakunaMaruna/haligali/releases/download/apk-latest/app-alice-421.apk
  - Bob: https://github.com/HakunaMaruna/haligali/releases/download/apk-latest/app-bob-421.apk

## Обновление 2026-12-08 — исправление повторной загрузки истории чата

- Причина: `AppDatabase` использовал `fallbackToDestructiveMigration()` при неполной цепочке миграций (была только `MIGRATION_2_3`), поэтому при обновлении с v1/v2 Room уничтожал БД — история терялась и MAM грузил её заново.
- Решение: добавлены `MIGRATION_1_2` (медиа-колонки) и зарегистрированы обе миграции `MIGRATION_1_2`, `MIGRATION_2_3`; `fallbackToDestructiveMigration()` сохранён как запасной вариант.
- Исправлены импорты `androidx.room.*` в `AppDatabase.java` (были искалечены при пуше).
- Сборка APK успешна: GitHub Actions run 421 (status success).
- Прямые ссылки APK (run 421):
  - Alice: https://github.com/HakunaMaruna/haligali/releases/download/apk-latest/app-alice-421.apk
  - Bob: https://github.com/HakunaMaruna/haligali/releases/download/apk-latest/app-bob-421.apk

## Обновление 2026-12-08 — исправление повторной загрузки истории чата

- Причина: `AppDatabase` использовал `fallbackToDestructiveMigration()` при неполной цепочке миграций (была только `MIGRATION_2_3`), поэтому при обновлении с v1/v2 Room уничтожал БД — история терялась и MAM грузил её заново.
- Решение: добавлены `MIGRATION_1_2` (медиа-колонки) и зарегистрированы обе миграции `MIGRATION_1_2`, `MIGRATION_2_3`; `fallbackToDestructiveMigration()` сохранён как запасной вариант.
- Исправлены импорты `androidx.room.*` в `AppDatabase.java` (были искалечены при пуше).
- Сборка APK успешна: GitHub Actions run 421 (status success).
- Прямые ссылки APK (run 421):
  - Alice: https://github.com/HakunaMaruna/haligali/releases/download/apk-latest/app-alice-421.apk
  - Bob: https://github.com/HakunaMaruna/haligali/releases/download/apk-latest/app-bob-421.apk

## Обновление 2026-12-08 — исправление повторной загрузки истории чата

- Причина: `AppDatabase` использовал `fallbackToDestructiveMigration()` при неполной цепочке миграций (была только `MIGRATION_2_3`), поэтому при обновлении с v1/v2 Room уничтожал БД — история терялась и MAM грузил её заново.
- Решение: добавлены `MIGRATION_1_2` (медиа-колонки) и зарегистрированы обе миграции `MIGRATION_1_2`, `MIGRATION_2_3`; `fallbackToDestructiveMigration()` сохранён как запасной вариант.
- Исправлены импорты `androidx.room.*` в `AppDatabase.java` (были искалечены при пуше).
- Сборка APK успешна: GitHub Actions run 421 (status success).
- Прямые ссылки APK (run 421):
  - Alice: https://github.com/HakunaMaruna/haligali/releases/download/apk-latest/app-alice-421.apk
  - Bob: https://github.com/HakunaMaruna/haligali/releases/download/apk-latest/app-bob-421.apk

## Обновление 2026-12-08 — исправление повторной загрузки истории чата

- Причина: `AppDatabase` использовал `fallbackToDestructiveMigration()` при неполной цепочке миграций (была только `MIGRATION_2_3`), поэтому при обновлении с v1/v2 Room уничтожал БД — история терялась и MAM грузил её заново.
- Решение: добавлены `MIGRATION_1_2` (медиа-колонки) и зарегистрированы обе миграции `MIGRATION_1_2`, `MIGRATION_2_3`; `fallbackToDestructiveMigration()` сохранён как запасной вариант.
- Исправлены импорты `androidx.room.*` в `AppDatabase.java` (были искалечены при пуше).
- Сборка APK успешна: GitHub Actions run 421 (status success).
- Прямые ссылки APK (run 421):
  - Alice: https://github.com/HakunaMaruna/haligali/releases/download/apk-latest/app-alice-421.apk
  - Bob: https://github.com/HakunaMaruna/haligali/releases/download/apk-latest/app-bob-421.apk

## Обновление 2026-12-08 — исправление повторной загрузки истории чата

- Причина: `AppDatabase` использовал `fallbackToDestructiveMigration()` при неполной цепочке миграций (была только `MIGRATION_2_3`), поэтому при обновлении с v1/v2 Room уничтожал БД — история терялась и MAM грузил её заново.
- Решение: добавлены `MIGRATION_1_2` (медиа-колонки) и зарегистрированы обе миграции `MIGRATION_1_2`, `MIGRATION_2_3`; `fallbackToDestructiveMigration()` сохранён как запасной вариант.
- Исправлены импорты `androidx.room.*` в `AppDatabase.java` (были искалечены при пуше).
- Сборка APK успешна: GitHub Actions run 421 (status success).
- Прямые ссылки APK (run 421):
  - Alice: https://github.com/HakunaMaruna/haligali/releases/download/apk-latest/app-alice-421.apk
  - Bob: https://github.com/HakunaMaruna/haligali/releases/download/apk-latest/app-bob-421.apk

## Обновление 2026-12-08 — исправление повторной загрузки истории чата

- Причина: `AppDatabase` использовал `fallbackToDestructiveMigration()` при неполной цепочке миграций (была только `MIGRATION_2_3`), поэтому при обновлении с v1/v2 Room уничтожал БД — история терялась и MAM грузил её заново.
- Решение: добавлены `MIGRATION_1_2` (медиа-колонки) и зарегистрированы обе миграции `MIGRATION_1_2`, `MIGRATION_2_3`; `fallbackToDestructiveMigration()` сохранён как запасной вариант.
- Исправлены импорты `androidx.room.*` в `AppDatabase.java` (были искалечены при пуше).
- Сборка APK успешна: GitHub Actions run 421 (status success).
- Прямые ссылки APK (run 421):
  - Alice: https://github.com/HakunaMaruna/haligali/releases/download/apk-latest/app-alice-421.apk
  - Bob: https://github.com/HakunaMaruna/haligali/releases/download/apk-latest/app-bob-421.apk

## Обновление 2026-12-08 — исправление повторной загрузки истории чата

- Причина: `AppDatabase` использовал `fallbackToDestructiveMigration()` при неполной цепочке миграций (была только `MIGRATION_2_3`), поэтому при обновлении с v1/v2 Room уничтожал БД — история терялась и MAM грузил её заново.
- Решение: добавлены `MIGRATION_1_2` (медиа-колонки) и зарегистрированы обе миграции `MIGRATION_1_2`, `MIGRATION_2_3`; `fallbackToDestructiveMigration()` сохранён как запасной вариант.
- Исправлены импорты `androidx.room.*` в `AppDatabase.java` (были искалечены при пуше).
- Сборка APK успешна: GitHub Actions run 421 (status success).
- Прямые ссылки APK (run 421):
  - Alice: https://github.com/HakunaMaruna/haligali/releases/download/apk-latest/app-alice-421.apk
  - Bob: https://github.com/HakunaMaruna/haligali/releases/download/apk-latest/app-bob-421.apk

## Обновление 2026-12-08 — исправление повторной загрузки истории чата

- Причина: `AppDatabase` использовал `fallbackToDestructiveMigration()` при неполной цепочке миграций (была только `MIGRATION_2_3`), поэтому при обновлении с v1/v2 Room уничтожал БД — история терялась и MAM грузил её заново.
- Решение: добавлены `MIGRATION_1_2` (медиа-колонки) и зарегистрированы обе миграции `MIGRATION_1_2`, `MIGRATION_2_3`; `fallbackToDestructiveMigration()` сохранён как запасной вариант.
- Исправлены импорты `androidx.room.*` в `AppDatabase.java` (были искалечены при пуше).
- Сборка APK успешна: GitHub Actions run 421 (status success).
- Прямые ссылки APK (run 421):
  - Alice: https://github.com/HakunaMaruna/haligali/releases/download/apk-latest/app-alice-421.apk
  - Bob: https://github.com/HakunaMaruna/haligali/releases/download/apk-latest/app-bob-421.apk

## Обновление 2026-12-08 — исправление повторной загрузки истории чата

- Причина: `AppDatabase` использовал `fallbackToDestructiveMigration()` при неполной цепочке миграций (была только `MIGRATION_2_3`), поэтому при обновлении с v1/v2 Room уничтожал БД — история терялась и MAM грузил её заново.
- Решение: добавлены `MIGRATION_1_2` (медиа-колонки) и зарегистрированы обе миграции `MIGRATION_1_2`, `MIGRATION_2_3`; `fallbackToDestructiveMigration()` сохранён как запасной вариант.
- Исправлены импорты `androidx.room.*` в `AppDatabase.java` (были искалечены при пуше).
- Сборка APK успешна: GitHub Actions run 421 (status success).
- Прямые ссылки APK (run 421):
  - Alice: https://github.com/HakunaMaruna/haligali/releases/download/apk-latest/app-alice-421.apk
  - Bob: https://github.com/HakunaMaruna/haligali/releases/download/apk-latest/app-bob-421.apk

## Обновление 2026-12-08 — исправление повторной загрузки истории чата

- Причина: `AppDatabase` использовал `fallbackToDestructiveMigration()` при неполной цепочке миграций (была только `MIGRATION_2_3`), поэтому при обновлении с v1/v2 Room уничтожал БД — история терялась и MAM грузил её заново.
- Решение: добавлены `MIGRATION_1_2` (медиа-колонки) и зарегистрированы обе миграции `MIGRATION_1_2`, `MIGRATION_2_3`; `fallbackToDestructiveMigration()` сохранён как запасной вариант.
- Исправлены импорты `androidx.room.*` в `AppDatabase.java` (были искалечены при пуше).
- Сборка APK успешна: GitHub Actions run 421 (status success).
- Прямые ссылки APK (run 421):
  - Alice: https://github.com/HakunaMaruna/haligali/releases/download/apk-latest/app-alice-421.apk
  - Bob: https://github.com/HakunaMaruna/haligali/releases/download/apk-latest/app-bob-421.apk
- Отправка статьи: `sendChannelMessage` теперь проверяет соединение, входит в канал с проверкой `isJoined()` и возвращает текст ошибки (новый параметр `errorOut`). `ArticleEditorActivity` показывает причину в тосте. Локальные каналы и каналы с «conference» в JID принудительно помечаются как `CHANNEL`, чтобы не теряться.
- Стена: ссылка «Открыть каталог каналов» добавлена в верхнюю часть экрана (всегда видна, не только в пустом состоянии).
- Каталог: `withLocalChannels` теперь включает каналы, у которых тип не загрузился, и выставляет им тип `CHANNEL`.

## Обновление 2026-12-31 — Telegram-уровень для каналов и групп

### Профиль канала/группы (RoomProfileActivity)
- Тап по заголовку чата теперь открывает профиль комнаты (как в Telegram), а не экран настроек.
- Профиль: аватар, название, тип (публичный/приватный канал или группа) и число подписчиков/участников, описание, публичная ссылка с копированием, строка уведомлений (с выбором длительности mute), участники, кнопка настроек для владельца/админа.
- Общие материалы с вкладками: Медиа, Файлы, Ссылки, Музыка, Голосовые, GIF. Сетка миниатюр для медиа/GIF, списки для файлов, ссылок, аудио и голосовых.
- В меню чата добавлен пункт «Информация о канале/группе»; «Участники» в группе открывают список участников.

### Настройки группы
- «Медленный режим» (10 с / 30 с / 1 мин / 5 мин / 15 мин / 1 час): блокирует частые сообщения обычных участников, админы/модераторы не ограничены.
- «Права участников» (GroupPermissionsActivity): отправка сообщений, фото/видео, голосовые, документы, стикеры и GIF, опросы, ссылки, добавление участников, закрепление сообщений, изменение информации о группе.
- «Удалённые пользователи» (RemovedUsersActivity): список забаненных с разбаном.
- Права и медленный режим применяются при отправке текста и вложений в чате.

### Уведомления
- MuteStore поддерживает временной mute (1 ч, 8 ч, 1 день, 1 неделя, 1 месяц, навсегда); истёкший mute снимается автоматически. Диалог выбора — MuteDialog (меню чата и профиль комнаты).
- Скриншоты (эмулятор, аккаунт alice, ru-RU): `docs/screenshots/telegram-rooms/` — профиль группы, профиль канала, карточки настроек группы (медленный режим, права, удалённые), права участников, удалённые пользователи, диалог медленного режима, диалог mute, профиль с mute.
- Переводы новых строк добавлены в `values-en/strings.xml`.

## Обновление 2026-12-31 — переключение языка интерфейса

- В «Настройки → Язык» добавлен выбор языка интерфейса: Русский / English.
- Используется AppCompat per-app locales (`LanguagePrefs`, `AppCompatDelegate.setApplicationLocales`), выбор сохраняется между запусками (`autoStoreLocales`) и применяется ко всем экранам без перезапуска приложения.
- В главном списке настроек у пункта «Язык» показывается текущий язык; в разделе — строка выбора с диалогом.
