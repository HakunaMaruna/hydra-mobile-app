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
## Запрещённые упоминания в пользовательских текстах (скилл проекта)

В текстах, которые видит пользователь (интерфейс приложения, ответы ботов,
документация на сайте, лендинг, уведомления, сообщения об ошибках),
**запрещено упоминать**: XMPP, ejabberd, Jabber, JID (и производные).

- Пишем нейтрально: «сервер Hydra», «адрес бота @имя», «пароль бота»,
  «защищённый чат» — без названия протокола и серверного софта.
- Исключение: только буквальные функциональные адреса (URL/домены),
  без которых текст не работает, — и то без пояснений про протокол вокруг.
- Внутренний код, комментарии и логи это правило не затрагивают
  (идентификаторы, константы и протокол `urn:haligali:*` не переименовываем).


## Builds: GitHub workflow only

All APK builds come from the GitHub Actions workflow `build-apk.yml`
(push to `main` → `build-<run>` release with alice/bob/hydra-beta).
Never assemble or deploy APKs locally, and never invent manual
version numbers. See `.opencode/skills/github-workflow-builds/SKILL.md`.
