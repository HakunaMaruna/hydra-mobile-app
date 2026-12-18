# Handoff: контекстное меню сообщений (long press) — Hydra

## Цель
Переделать контекстное меню долгого тапа (сообщения в личном чате / группе / канале; также актуально для комментариев/постов где используется тот же паттерн) под эталон Telegram.

Пользователь **не видит код**, проверяет по APK из GitHub Actions (Alice). Локальные APK-сборки запрещены.

## Эталон (Telegram, текстовое описание от пользователя)
1. Компактная тёмная полупрозрачная карточка с закруглением ~16–20px, отступ от краёв экрана, лёгкая тень. Не полноэкранная модалка.
2. Верхняя строка: горизонтальный ряд эмодзи-реакций (❤️ 👍 👎 🔥 🥰 👏 😁) + кнопка раскрытия (шеврон/стрелка) для полного набора. Выбранная реакция подсвечена **зелёной скруглённой плашкой (pill)**, не квадратом.
3. Список действий вертикально (иконка слева, текст справа), порядок:
   - Ответить
   - Копировать
   - Переслать
   - Закрепить
   - В избранное
   - Выбрать
   - Перейти к первому сообщению
4. Меню позиционируется как popover рядом с нажатым сообщением (не по центру экрана), не перекрывает поле ввода.
5. Режим мультивыбора (после «Выбрать»): слева у сообщений круглый чекбокс; выбранный — зелёный круг с белой галочкой. В шапке: «Выбрано N», иконки копировать/переслать/удалить, крестик.
6. Должно работать для: сообщение в чате, статья/пост в канале, медиа (фото/видео/документ). Визуальный стиль единый.

## Что уже сделано (в `main`)

### Коммиты (актуальная ветка `main`, репо `/tmp/opencode/hydra-design`)
- `94abbe94` — `fix(context-menu): compact Telegram-style message menu layout`
  - Переписан `app/src/main/res/layout/msg_context_menu.xml`: убраны старые `menuStatusLine` (пустой круг/статус) и `menuQuickCard` (нижний ряд быстрых действий). Оставлена одна карточка (`menuMainCard`, 300dp) с `reactionBar` сверху, `menuClose`, `reactionGridPage` (скрыт), разделителем и списком действий.
  - Порядок действий приведён к эталону (Reply/Copy/Forward/Pin/Favorite/Select/JumpFirst + служебные Edit/Save/Report/Delete).
  - Сборка #1360 упала из-за оставшихся ссылок на удалённые ID.
- `e3359a52` — `fix(context-menu): position popover near message, add selection copy/close`
  - `ChatKitChatActivity.showMessageActions(...)` получил перегрузку с `anchor` и позиционирование поповера рядом с сообщением (fallback в центр).
  - В `chatkit_activity_chat.xml` в `selectionActions` добавлены `selCopy` и `selClose`.
  - В `ChatKitChatActivity.java` добавлены обработчики копирования/закрытия выбора.
  - Удалены ссылки на `menuStatusLine/menuQuickCard` из `ChannelCommentsActivity.java` и `WallActivity.java` (фикс компиляции).
  - Build #1361 success.
- `f4490507` — `fix(context-menu): use copy icon for copy action`
  - В `msg_context_menu.xml` иконка Copy заменена с `@drawable/ic_attach` на `@drawable/ic_copy`.
  - Build #1362 success.
- `dd5744cc` — `fix(selection): use copy icon and forward picker for selected message`
  - В панели выделения (`chatkit_activity_chat.xml`) `selCopy` тоже переведён на `ic_copy`.
  - `exportSelectedMessages()` для 1 выбранного сообщения теперь открывает `ForwardPickerActivity` (внутриприкладной выбор чата), для нескольких — fallback в системный share.
  - Build #1363 success.
- `a3c5f65e` — чужой коммит в main (`fix(muc): не вступать и не считать участником при просмотре комнаты`), build #1364.
- `07d16ce1` — `fix(context-menu): compact wrap-content sizing and anchor position`
  - Убрано принудительное измерение меню EXACTLY в `maxW` (~340dp), сделано `AT_MOST` + `WRAP_CONTENT`.
  - Позиционирование использует `menu.getMeasuredWidth()/Height()`.
  - Подключен `menuClose`.
  - Build #1365 success.

### Сборки Actions (важно)
- #1360 (94abbe94) — failure (сломанные ID, исправлено в e3359a52)
- #1361 (e3359a52) — success https://github.com/HakunaMaruna/hydra-mobile-app/actions/runs/50296732132
- #1362 (f4490507) — success https://github.com/HakunaMaruna/hydra-mobile-app/actions/runs/50299694267
- #1363 (dd5744cc) — success https://github.com/HakunaMaruna/hydra-mobile-app/actions/runs/50300152768
- #1364 (a3c5f65e) — success (чужой коммит)
- #1365 (07d16ce1) — success https://github.com/HakunaMaruna/hydra-mobile-app/actions/runs/50301987815

`latest.json` в `apk-latest` указывает на build-1361 (на момент проверки ранее) — нужно проверить актуальное состояние канала обновлений; пользователь ставил Alice APK из сборок.

## Что пользователь сообщает (факты)
1. После #1361: «меню старое во всех типах чатов». Потом уточнил: при долгом тапе и выборе «Выбрать» появляется то, что похоже на новое; также отметил странную панель действий с «скрепкой» при выделении — это оказалась **верхняя панель режима выделения** (`selectionActions`), не контекстное меню. Её иконку/forward частично поправили.
2. На #1362: «изменения отсутствуют» (но нужный фикс панели выделения был в #1363, не в #1362).
3. На #1363: «Увы ничего не поменяло, проверил личный чат , группу , и канал при долгом тапе на сообщение открывается старое меню в модалке».
4. После уточнения: «Как раз таки круга серого и нет, зато есть модалка большего размера, потом ещё модалка в которой расположено меню "ответить""копировать" и т.д». Это означает, что старый `menuStatusLine` (серый круг) уже не показывается (новый layout частично применяется), но визуально результат плохой: большая модалка + ещё одна модалка со списком действий. Пользователь ожидает одну компактную карточку-поповер как в Telegram.
5. На вопрос про #1365: «Нет никаких изменений» (нужно перепроверить, что реально установлена 1365, а не 1362/1363).

## Где смотреть в коде

### Основной путь (личные/групповые/канальные чаты через ChatKit)
- `app/src/main/res/layout/msg_context_menu.xml` — layout меню (уже переписан).
- `app/src/main/java/com/haligali/messenger/ui/ChatKitChatActivity.java`
  - `showMessageActions(Msg msg)` / `showMessageActions(Msg msg, View anchor)` (около строки 1220) — инфлейт меню, привязка ReactionPanel, позиционирование PopupWindow.
  - Коллбек адаптера: `onMessageAction` -> `showMessageActions(msg, anchor)` (около строки 323).
  - Selection UI: `updateSelectionUi(...)` (около 3605), обработчики `selCopy/selForward/selDelete/selClose` (около 287+).
- `app/src/main/java/com/haligali/messenger/ui/MessageAdapter.java`
  - Долгий тап по bubble/body/media вызывает `actionListener.onMessageAction(m, v)` (около 1525-1565). Для article есть особая логика (`trackArticlePress`).
- `app/src/main/java/com/haligali/messenger/ui/ReactionPanel.java` — заполняет `reactionBar` и `reactionGrid` внутри popup; раскрытие grid переключает `reactionGridPage` visibility и вызывает `popup.update()`.

### Другие экраны, использующие тот же layout
- `app/src/main/java/com/haligali/messenger/ui/ChannelCommentsActivity.java` — `showCommentActions(...)` (около 1848). Инфлейтит тот же `msg_context_menu`, но свой код позиционирования/показа (старый стиль, центрирование). Частично починен только удалением ссылок на старые ID.
- `app/src/main/java/com/haligali/messenger/ui/WallActivity.java` — аналогично свой показ меню.

### Selection bar layout
- `app/src/main/res/layout/chatkit_activity_chat.xml` — `selectionActions` (содержит `selCopy`, `selForward`, `selDelete`, `selClose`).
- `app/src/main/res/layout/item_message.xml` — `selectCheck` (круглый чекбокс слева), уже есть.

## Гипотезы / что проверить (приоритет)

1. **Подтвердить установленную сборку**: пользователь мог проверять 1362/1363. Нужно именно 1365 (или новее). В «О приложении» должен быть build 1365.
2. **«Две модалки»** — разобраться, что именно пользователь видит:
   - Возможный вариант A: системный dim от focusable PopupWindow воспринимается как «большая модалка», а карточка — как вторая. Это вопрос визуала/ожидания; можно уменьшить ощущение, сделав меню компактнее и корректно позиционированным.
   - Возможный вариант B: реально показываются два окна (например PopupWindow + ещё какой-то Dialog/BottomSheet). Проверить, нет ли второго показа меню/диалога по тому же long press.
   - Возможный вариант C: внутри одного popup визуально выглядят как два блока из-за отступов/фона/ScrollView. Проверить layout (`msg_context_menu.xml`) на лишние вложенности/фон/отступы.
3. **ReactionPanel + sizing**: при раскрытии emoji-grid (`reactionGridPage` становится VISIBLE) вызывается `popup.update()` без пересчёта размера. После перехода на WRAP_CONTENT/измерение это может давать странный размер/обрезание. Нужно проверить поведение expand/collapse.
4. **Позиционирование**: на маленьких экранах/когда клавиатура была открыта меню может уезжать. Код скрывает клавиатуру перед показом, но позиция считается по `anchor.getLocationOnScreen()`; проверить граничные случаи.
5. **Единый стиль для ChannelCommentsActivity/WallActivity**: они используют тот же layout, но старый код показа (центрирование, нет anchor-позиционирования, нет close wiring). Если пользователь проверяет комменты канала/стену — увидит несогласованное поведение.
6. **Мультивыбор под эталон Telegram**: чекбокс (`selectCheck`) уже есть в `item_message.xml`, но визуал/анимация/поведение нужно сверить с эталоном (зелёный круг с белой галочкой, расположение). `updateSelectionUi` показывает count в title — но формат «Выбрано N» и иконки в шапке нужно сверить.
7. **Реакция выбранного emoji**: сейчас выбранная подсвечивается `bg_reaction_chip_on` (цвет `hg_primary`). Эталон просит зеленоватую pill — проверить цвет/радиус drawable.

## Ограничения
- Не запускать локальные APK-сборки (`./gradlew assemble*` запрещён).
- Проверка только компиляцией ресурсов/Java (`:app:processHydraDebugResources`, `:app:compileHydraDebugJavaWithJavac`) и через GitHub Actions.
- Не создавать релизные теги/релизы без явного запроса.
- Рабочая директория: `/tmp/opencode/hydra-design`, ветка `main`.

## Рекомендуемый следующий шаг
1. Установить/подтвердить **Alice build #1365**.
2. Воспроизвести long-press в личном чате и описать, сколько окон реально появляется (1 popup или 2).
3. Если 2 окна: добавить временный лог/проверку стека вызовов вокруг `showMessageActions` и проверить нет ли второго слушателя.
4. Сначала довести **ChatKitChatActivity** (основной экран чатов): одна компактная карточка, реакции сверху, корректный anchor-позиционирование, корректный expand/collapse.
5. Затем синхронизировать поведение в `ChannelCommentsActivity` и `WallActivity`.
6. После каждого фикса — только push в `main` и проверка GitHub Actions build.
