# Hydra — правила проекта для агентов и разработчиков

## Модальные окна (скилл проекта)

При создании любого модального окна / диалога / popup-карточки:

1. **Дизайн сразу в теме приложения**, а не дефолтный Android-материал:
   - фон карточки — `ModalUi.styleCard(root)` (`@drawable/bg_app_modal`: поверхность `hg_surface`, обводка `hg_outline`, радиус `hg_menu_radius`), elevation 10dp;
   - цвета текста/иконок — только `hg_*` / `text_primary` / `text_secondary` из `colors.xml`, без хардкода чужих палитр;
   - показывание — `ModalUi.showCentered(...)` / `showAnchored(...)` (анимация и dim 0.45 уже внутри).
2. **По умолчанию всегда крестик закрытия в верхнем правом углу** шапки окна:
   `ModalUi.addCloseButton(headerRow, popup::dismiss)` — иконка `ic_close`,
   тач-таргет 40dp, цвет `text_secondary`. Исключение допустимо только для
   транзиентных anchored-меню, которые закрываются по тапу снаружи.

Существующие helper-ы: `app/src/main/java/com/haligali/messenger/ui/modal/ModalUi.java`,
`AppDialogs.java`. Новые модалки не рисовать с нуля — собирать из них.
