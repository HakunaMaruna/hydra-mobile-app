# Unified Modals / Message Context Menu (Variant A)

## Goal
Привести контекстное меню сообщения и остальные модальные окна/меню/bottom sheet к единому Telegram-like стилю (тёмная/светлая тема), сохранив фирменные цвета, обводки и иконки Hydra. Без новых фич реакций/плагинов.

## Constraints / Decisions
- Вариант A: только существующие функции. Реакции и плагины не добавляем.
- В меню сообщения добавить статус прочтения/времени (по данным `Msg`): для исходящих — `Прочитано в HH:mm` / `Доставлено в HH:mm` / `Отправлено в HH:mm` (по `status` + `timestamp`); для входящих — `Получено в HH:mm` (или время сообщения). Отдельного `readAt` в модели нет, поэтому используется доступное время сообщения/статус.
- Blur подложки: fallback-friendly. Реализуем scrim + полупрозрачность карточки; системный blur не обязателен (использовать только если доступен без риска). 
- Скриншоты до/после в этой среде не делаются; проверка через GitHub Actions APK + чек-лист ручной проверки.
- Фирменные токены/иконки не меняем (`hg_*`/`island_bg`/существующие drawable). Меняем форму/структуру/поведение.

## Visual Tokens (single source)
Добавить/централизовать в ресурсах:
- `@dimen/hg_menu_radius` (16dp, в рамках 16–20dp), `@dimen/hg_menu_stroke` (1dp), `@dimen/hg_menu_row_h` (52dp), `@dimen/hg_menu_icon` (24dp), `@dimen/hg_menu_pad_h` (16dp), `@dimen/hg_menu_icon_gap` (12dp), `@dimen/hg_menu_width_max` (280dp) / ширина 60–65% экрана для контекстного меню.
- `@drawable/bg_app_modal` (на базе `island_bg`: `@color/hg_surface`, stroke `@color/hg_outline` 1dp, radius token) + вариант для bottom sheet top-rounded.
- `@style/AppPopupAnimation` (scale 0.92->1 + fade in 180ms, fade/scale out 140ms), origin у anchor.
- Scrim цвет `#66000000` (~40%) через единый helper.

## Shared UI Helpers
- `ui/modal/ModalUi.java` (или `PopupKit` расширение): общие функции `dp()`, `menuWidthPercent()`, `applyCardStyle()`, `showPopupAtAnchor(...)`, `dimBehindPopup(...)`, `bindRow(...)`, haptic on tap.
- `ui/modal/MessageActionSheet.java`: сборка Telegram-style контекстного меню сообщения (инфо-заголовок + список действий + нижняя карточка быстрых действий).
- Переиспользуемый row layout `menu_row.xml` / `menu_section.xml` (привести к токенам) вместо дублирования в каждом меню.

## Message Context Menu (main)
Структура:
1. Инфо-заголовок (не кликабельный, вторичный цвет): иконка статуса + текст `Прочитано/Доставлено/Отправлено/Получено в HH:mm`; под ним тонкий divider.
2. Основная карточка действий (вертикально): Ответить, Скопировать, Переслать, Сохранить (если есть медиа и разрешено), Закрепить/Открепить, Выбрать, Перейти к первому сообщению, Удалить (danger). Только существующие действия; пункты с подменю не добавляем.
3. Нижняя отдельная карточка быстрых действий (иконки в ряд): Ответить, Копировать, Удалить, (Редактировать только если действие реально есть; иначе не показывать). Удалить — danger.

Поведение:
- Появление рядом с сообщением (anchor = bubble/view), не по центру; если снизу мало места — выше.
- Сообщение-источник остаётся видимым; фон затемняется scrim 40–50%.
- Закрытие по тапу вне, Back, свайп вниз (для bottom-sheet варианта не используется здесь; popup dismiss outside/back).
- Haptic + ripple на пунктах.
- Анимация scale+fade 150–200ms.

## Migration (all modals/menus)
- `ChatKitChatActivity`: message actions, delete confirm, forward picker, attach menu, send-photo menu, caption dialog (оставить как dialog но в общем стиле), retry AlertDialog -> unified confirm/dialog style.
- `ChatsActivity`: chat context/new chat/folder/list menus + AlertDialogs.
- `ChannelSettingsActivity`: list menu + AlertDialogs.
- `SettingsActivity` / `PetSettingsActivity` / `ShareActivity`: AlertDialogs -> unified `AppDialog` builder/helper (тот же island_bg, радиус, кнопки, типографика).
- `PetCardDialog`: BottomSheetDialog styling aligned (top-rounded card, handle, same stroke/bg/tokens).
- `dialog_*.xml` и menu layouts: привести padding/radius/row heights/icon sizes/typography к токенам; убрать локальные расхождения.

## Risk Control
- Не трогать бизнес-логику отправки/шифрования/XMPP/хранилища; только UI слой.
- Сохранить IDs ключевых view (`actionReply`, `actionDelete` и т.д.), чтобы существующие обработчики не ломались.
- Проверка: source-contract tests + compile/CI build-apk workflow.

## Acceptance / Manual Checklist
- Долгий тап по сообщению: меню рядом с сообщением, scrim, анимация, info-строка времени/статуса.
- Пункты работают как раньше (reply/copy/forward/save/pin/select/jump/delete).
- Delete подтверждение/forward picker/attach/send-photo/caption в едином стиле.
- AlertDialog и bottom sheet визуально согласованы.
- Тёмная/светлая тема, малый/большой экран, сообщение у верха/низа.
