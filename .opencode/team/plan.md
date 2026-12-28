# План (boss + workers): Hydra к эталонам Telegram/Discord — функционал, дизайн, баги, безопасность

## Цель
Довести Hydra Mobile до максимально близкого к Telegram/Discord состояния в рамках текущей итерации:
- закрыть подтверждённые баги и UX-неточности из QA-отчётов и security review;
- усилить безопасность (JS-мост, криптография, приватность);
- добавить недостающий сценарий создания группы без друзей (приглашение по @username/адресу);
- проверить результат на эмуляторе и через CI-сборку.

## Definition of Done
1. Код исправлений в `main`, без локальной сборки APK.
2. Юнит-тесты/проверки проходят (JVM unit tests; серверные — при необходимости).
3. CI GitHub Actions `build-apk` зелёный для нового коммита; выпущен `build-<run>` с `app-hydra-beta-<run>.apk`.
4. APK установлен на `hydra-light-1`, выполнен smoke-прогон, баги проверены по возможности.
5. Cross-review воркеров и финальный отчёт `.opencode/team/final.md` + ответ пользователю на русском.

## Ограничения
- APK не собирать локально (`assemble*`/`build` APK запрещены); только push в `main` → GitHub Actions.
- Не трогать прод-сервисы без необходимости; на `msc` не заходить без задачи.
- Пользовательские тексты без XMPP/ejabberd/Jabber/JID.
- Модалки — только `ModalUi`/`AppDialogs`, цвета `hg_*`.
- Не добавлять новые `catch(Throwable)`.
- Воркеры работают строго в своих файлах, без общих правок.

## Разбивка (непересекающиеся scope)
- **W1 / T1 — Security hardening** (`general`)
  - `miniapp/WebMiniApp.kt`, `miniapp/WebWidgetView.kt`: `isTrustedOrigin()` во ВСЕХ `@JavascriptInterface` методах; запрет не-https/недоверенных URL виджетов; защита `pushInitData`.
  - `util/Crypto.java`: явная проверка точки P-256 в `parsePublicKey` (координаты в поле, на кривой, не infinity, параметры кривой); тест `app/src/test/java/.../CryptoPointValidationTest.java`.
  - Не менять build.gradle/keystore/манифест.
  - Отчёт: `reports/W1.md`.
- **W2 / T2 — Группы и поиск** (`general`)
  - `ui/GroupMembersActivity.java`, `res/layout/activity_group_members.xml`, `ui/NewGroupActivity.java`, `res/layout/activity_new_group.xml`, `ui/NewChatActivity.java`, `ui/GlobalSearchActivity.java`, `res/values/strings.xml`.
  - Добавить ручное приглашение участника по @username/полному адресу в `GroupMembersActivity` (Telegram-паттерн: ввод в поиске → строка «Добавить @…»/IME → выбранный участник; работает без друзей).
  - Убрать авто-подстановку username из названия группы в `NewGroupActivity`; обеспечить доступность кнопки «Создать» при клавиатуре (`adjustResize`) и корректный back/close.
  - Убрать показ `@localhost` в глобальном поиске (боты/пользователи), корректный contentDescription кнопки очистки; не ломать open-chat по адресу.
  - Отчёт: `reports/W2.md`.
- **W3 / T3 — Нижний остров и экраны настроек/каталога/чатов** (`general`)
  - `ui/BottomIsland.java`, `ui/ChatsActivity.java`, `ui/SettingsActivity.java`, `ui/ProfileSettingsActivity.java`, `ui/BotsActivity.java`, `res/layout/activity_settings.xml`, `res/layout/activity_profile_settings.xml`, `res/layout/activity_bots.xml`, `res/layout/activity_chats.xml`, при необходимости `res/layout/island.xml`.
  - Динамические нижние отступы контента под остров + системную навигацию (не хардкод 112dp): последние строки настроек/профиля/ботов и список чатов не перекрываются.
  - Убрать `textAllCaps` у русских заголовков, заменить текстовые `›` на `ic_chevron` в затронутых экранах; не ломать существующую вёрстку.
  - Отчёт: `reports/W3.md`.
- **W4 / T4 — QA/эталоны (read-only)** (`explore`)
  - Без правок production-файлов.
  - Исследовать эталонные паттерны Telegram/Discord (открытые источники/доки/собственные знания + `agent-reach` при наличии) применительно к Hydra: чаты, группы, каналы, пространства, мини-аппы, боты, звонки; выделить 10–15 конкретных разрывов с приоритетами.
  - Baseline-прогон установленного APK `com.haligali.messenger.hydrabeta` на `emulator-5554`: UI-дампы/скриншоты/логи, проверка доступных экранов (вход/регистрация — можно создать тестовый аккаунт, если открыто; иначе зафиксировать ограничение). Проверить, какие баги из QA ещё воспроизводимы.
  - Отчёт: `reports/W4.md`.

## Статусы
| ID | Тема | Воркер | Статус |
|----|------|--------|--------|
| T1 | Security hardening | W1 | done |
| T2 | Группы и поиск | W2 | done |
| T3 | Остров/инсеты/настройки | W3 | done |
| T4 | QA/эталоны baseline | W4 | done (reports/W4.md) |
| R1–R3 | Cross-review | W1→W1, W2→W2, W3→W3 (self-review diff) | done (находки исправлены) |
| Final | Сборка CI, APK, smoke, отчёт | boss | done (run 2041 success, build-2041, smoke на эмуляторе, final.md) |

## Итерация 2 (после «Продолжай»)
| ID | Тема | Воркер | Статус |
|----|------|--------|--------|
| T5 | EN-локализация (`values-en/strings.xml`) | W5 | done (1813 строк, 0 пропусков) |
| T6 | MainButton/BackButton мини-аппов | W6 | done (+ R6-фиксы) |
| T7 | Контрастная шапка чата над обоями | W7 | done (+ R7-усиление scrim) |
| R5–R7 | Cross-review | воркеры | done (находки исправлены) |
| Final2 | CI, APK, smoke, отчёт | boss | done (run 2048 success, build-2048, smoke: MainButton/BackButton/minimize/restore/close) |

Ограничения итерации 2: файлы воркеров не пересекаются; `strings.xml` (default) не трогать; APK только CI; не трогать чужие изменения параллельной сессии.

## Итерация 3 (после «Доделывай»)
| ID | Тема | Статус |
|----|------|--------|
| T8 | Фильтр «Непрочитанные» в списке чатов | done (чип + пустое состояние + EN/RU) |
| T9 | Swipe-действия в списке чатов | done в итерации 4 (без переноса ListView → RecyclerView) |
| T10 | Бейдж непрочитанных на кнопке «Вниз» в чате | done (FrameLayout + TextView, pendingUnread) |
| Final3 | CI, APK, smoke, отчёт | done (run 2051 success, build-2051, smoke) |

Примечание: pinned-панель (`pinnedBar`, `PinnedStore`, `showPinnedList`) уже реализована в коде до итерации 3 — повторно не делалась.

## Итерация 4 (после «Доделывай»)
| ID | Тема | Статус |
|----|------|--------|
| T9 | Swipe-действия в списке чатов | done (`ca7dcc1` + `30e9d89`), без переноса на RecyclerView |
| Final4 | CI, APK, smoke, отчёт | done (run 2054 success, build-2054, smoke: swipe archive/mute, tap, long-press) |

## Итерация 5 (после «Приступаем»)
| ID | Тема | Статус |
|----|------|--------|
| T11 | Меню команд BotFather в чате | done (`ad0e09d`: чипы корневых команд, prefill композера) |
| Final5 | CI, APK, smoke, отчёт | done (build-2061 success, smoke: 6 чипов, /newbot в input, скрыты в обычном чате) |

Примечание: дубль `botfather` (APP) в серверном каталоге уже устранён параллельной сессией — в `/api/v1/catalog` теперь `botfather_bot` (bot) и `botfather_app` (miniapp); клиентская дедупликация не потребовалась.

## Итерация 6 (после «Продолжай» + «Доделай»)
| ID | Тема | Статус |
|----|------|--------|
| T12 | Папки чатов в UI: полоса папок, фильтр, счётчик непрочитанных | done (`e56608c`) |
| T13 | Пункт «В папку» в контекстном меню чата | done (`df890ef`) |
| Final6 | CI, APK, smoke, отчёт | done (run 2064/2065 success, build-2065, smoke: создание папки Work, фильтр по папке, возврат All chats, «+ New folder») |

Примечание: `showFolderPicker` существовал, но не был доступен из UI; T13 подключил его через пункт «Move to folder» в `chat_context_menu.xml`.

## Итерация 7 (после «Потом посмотри почему в github just пропали все посты»)
| ID | Тема | Статус |
|----|------|--------|
| T14 | Веб-клиент: полная MAM-история комнат (канал «GitHub Just») | done (`9e0d03e`, задеплоено на прод app.hydrachat.online) |
| Final7 | Проверка на проде, отчёт | done (чистый профиль: 47 постов с 26.12, после reload и переоткрытия без дублей, JS-ошибок нет) |
