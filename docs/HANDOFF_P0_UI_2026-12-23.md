# Handoff — P0 UI (пузыри, светлая тема, контраст, масштаб шрифта) — 2026-12-23

## Цель
Закрыть P0 из UX/UI-аудита (`docs/ui-visual-audit.md`): плоские пузыри по бренду,
корректная светлая тема, контраст по AA, рабочая настройка «Размер шрифта».

## Текущее состояние (origin/main)
- HEAD: `ff29dd20` (docs), до него merge `e3f5dbe8`, реализация `94c9c0d7`, `a037bc75`.
- Ветка `design/p0-bubbles-contrast-typography` слита в `main` (`--no-ff`), конфликтов не было
  (пересечение по файлам с `main` отсутствовало).
- CI `build-apk` на `main`: `51371081689` (merge) — success, `51372454584` (docs) — success.
- APK для проверки: `hydra-apks-1799` (versionCode 1799, `1.0.25`).

## Что сделано и как проверено
- **Пузыри.** `bubble_incoming` / `bubble_out` / `bubble_outcoming` → `solid` (градиенты убраны).
  Пиксельный замер на `hydra-light-1`: light входящий `#FFFFFF`, исходящий `#E3F3EA`
  (exact, 10285 px), текст `#0E2B1D`, мета `#3F6B58`; noir входящий `#1B1B1E`,
  исходящий `#1C2A22`, текст `#BDEFD0`, мета `#8FC7A8`. Градиента нет.
- **Контраст.** Light `hg_text_2 #5F6064`, `hg_text_3 #6E6F73`; разделены токены
  «на исходящем пузыре» и «на тёмном скриме» (`hg_on_media_*`, `hg_wave_*` только в `values/`).
  `hg_tick_read #34D399` не менялся.
- **Масштаб шрифта.** Корень старого провала: AppCompat пересобирает конфигурацию активности
  из системной, поэтому `Application.getResources().updateConfiguration` не влияет на UI.
  Решение: `ThemePrefs.wrapForFontScale(Context)` + `ui/BaseActivity` (override
  `attachBaseContext`); на него переведены все 47 активностей (43 Java + 4 Kotlin).
  Из `MessageAdapter` убран ручной `* getFontScale` (иначе двойное масштабирование).
  Дефолт `font_scale = 1.15`, шкала `{0.9, 1.0, 1.15, 1.3}`.
  Замеры light: заголовок «Чаты» 79→89→101 px, строки чатов 57→66→74 px,
  превью 46→54→60 px на 1.0/1.15/1.3; перекрытий строк нет. В «Настройках» строки
  `wrap_content`, клиппинга нет; «INVERTED» в дампе — перекрытие нижним островком навигации
  (существует и в `main`).
- Подпись настройки уточнена на «Размер текста интерфейса» (`settings_font_size_hint`).

## Не завершено / известные ограничения
- **Отправка сообщений из UI** падает (`CalledFromWrongThreadException` в
  `MessageSender → ChatKitChatActivity$9.onError`, `input.setText` из фонового потока) —
  **pre-existing**, вне P0. Исходящий пузырь для проверки получен вставкой строки в Room-БД
  эмулятора (`databases/haligali.db`, `messages`, `outgoing=1`, peer `events@localhost`).
- OMEMO выключить нельзя (`ChannelSettings.chatEncryption` всегда `true`).
- Дефолт шрифта оставлен **1.15**; при жалобах на плотность — снизить до 1.0 одной строкой
  (`ThemePrefs.getFontScale`).

## Следующие шаги (P1 из аудита)
Типошкала, навигация-хост, каталог, пустые состояния, шрифты/движение — детали в
`docs/ui-visual-audit.md` (§0 статус, далее P1/P2).

## Полезное окружение
- Эмулятор: `hydra-light-1` (API 30 x86_64), запуск `/usr/local/bin/hydra-emu.sh start hydra-light-1 5554`,
  `-dns-server 8.8.8.8,1.1.1.1`; APK локально **не** собирать (только GitHub Actions).
- Пакет: `com.haligali.messenger.hydrabeta`; prefs `shared_prefs/haligali_theme.xml` (`font_scale`, `noir`),
  правятся через `run-as` + base64.
- Запуск CI вручную: `gh workflow run build-apk.yml --ref <branch>`; артефакт `hydra-apks-<versionCode>`.
