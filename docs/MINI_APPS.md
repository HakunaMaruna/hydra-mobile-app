# Mini-apps in Hydra — исследование и предложение

## Как это делают эталоны

### Telegram Mini Apps
- Mini App — обычная веб-страница (HTML/CSS/JS), которая открывается в WebView
  внутри клиента.
- Запуск: бот отправляет кнопку или deep link; клиент вызывает
  `messages.requestAppWebView` и получает URL.
- В WebView внедряется объект `window.Telegram.WebApp` (JS-мост): initData,
  themeParams, viewport, main button, haptic, location, phone и т.д.
- Приложение может быть bottom sheet (по умолчанию) или fullscreen
  (`requestFullscreen`).
- Тема передаётся через `tgWebAppThemeParams`, чтобы mini app совпадал с клиентом.
- WebView живёт, пока пользователь не закрыл приложение; иначе сессия
  продлевается через `prolongWebView`.

### WeChat Mini Programs
- Отдельная экосистема: свой рантайм, WXML/WXSS, локальные пакеты,
  строгий review, нет произвольного WebView.
- Слишком тяжёлая модель для нашего этапа.

### Вывод для Hydra
- Все мини-приложения — **веб (WebMiniApp)**: HTML/JS по URL в WebView
  внутри `MiniAppHost`. Нативных mini-apps нет.
- JS-мост `window.Hydra` даёт доступ к пользователю, разрешениям и виджету.
- Mini App не должен открываться отдельным системным окном: он живёт внутри
  чата/экрана Hydra и может быть свёрнут обратно к чату.

## Предлагаемая архитектура

```
app/src/main/java/com/haligali/messenger/miniapp/
  MiniApp.kt          // контракт: id, title, open(), createView(), createWidget()
  MiniAppRegistry.kt  // список доступных mini apps (веб создаются по манифесту)
  WebMiniApp.kt       // веб-мини-приложение (WebView + JS-мост)
  MiniAppCatalog.kt   // каталог и кэш
```

- `MiniApp.open(context, chatPeer)` открывает mini app в host-контейнере
  внутри текущего чата (Fragment в ChatActivity) или в отдельной Activity
  для первых версий. Для «в чате» используем bottom sheet / overlay в
  ChatActivity, а не новый task.
- `MiniApp.widget(context)` возвращает View для главной (ChatsActivity):
  маленький тёмный полупрозрачный прямоугольник в стиле приложения.
- Mini apps показываются в меню «Боты» как отдельная секция
  «Мини-приложения» и открываются по клику.

## Виджеты на главной

- Под строкой поиска в `ChatsActivity` добавляется `HorizontalScrollView`.
- Внутри — ряд виджетов (по умолчанию 2 видимых на экране).
- Каждый виджет: тёмный полупрозрачный прямоугольник со скруглением,
  ширина ≈ (ширина экрана − отступы) / 2.
- Если виджетов больше двух, список прокручивается влево/вправо.
- Обновление данных виджета — через SharedPreferences/кэш mini app.

## Публикация в общем каталоге

- Каталог мини-приложений хранится в `landing/miniapps/catalog.json` и
  отдаётся по `https://hydrachat.online/miniapps/catalog.json`.
- Встроенный список (`MiniAppCatalog.fallback()`) используется при офлайне.
- Чтобы опубликовать мини-приложение, добавьте запись в оба места:
  `id`, `title`, `subtitle`, `version`, `permissions`, `featured`.
- Все файлы, на которые ссылается карточка (`url`, `photo`, `preview`,
  `screenshots` с доменом `hydrachat.online`), должны лежать в репозитории
  в `landing/...`. Это проверяет `python3 scripts/validate_miniapps.py`
  в `pr-gate` и `server-admin`.
- Прод не редактируем вручную: источник правды — `catalog.json` и ассеты
  в репозитории; перед выкладкой делаем бэкап прод-каталога.
- Удаление редакционного приложения из runtime-стора должно быть явным:
  добавьте его `id` в `removed_ids` в `landing/miniapps/catalog.json`.
  Если запись случайно пропала из seed (например, после перезаписи файла),
  `catalog.py` больше не удаляет её из `catalog_items.json` молча.
- Погода (`weather_app`) уже опубликована и отмечена `featured: true`.

## Кнопка «Добавить к себе»

- В Telegram Mini Apps: метод `addToHomeScreen()` (Bot API 8.0+) создаёт
  ярлык на домашнем экране устройства.
- В Hydra: кнопка «Добавить к себе» в каждом мини-приложении вызывает
  `MiniAppWidgets.addWidget(...)`, который сохраняет виджет на главном
  экране (ChatsActivity) и добавляет его в список видимых.
  Долгий тап по виджету включает режим редактирования (тряска + красный
  крестик для удаления).

## Управление мини-приложениями и токены (эталон Telegram)

### Как это делает Telegram

1. Разработчик создаёт бота через @BotFather командой `/newbot` и получает
   **токен бота** (Bot API token). Токен хранится только на сервере
   разработчика и никогда не попадает в клиент.
2. Мини-приложение создаётся командой `/newapp` (или через меню-кнопку
   `/setmenubutton`): задаётся HTTPS-URL, название, описание, иконка.
   Приложение открывается по ссылке `t.me/<bot>/<app>`.
3. При запуске Telegram передаёт `initData` с подписью (HMAC-SHA256 от
   токена бота). Сервер разработчика проверяет подпись и `auth_date`.
4. Управление: `/setname`, `/setdescription`, `/setabouttext`, `/settags`,
   `/public` (публичность в каталоге), `/token` (новый токен), `/revoke`.
5. Публикация в каталоге (Apps tab): включить Main Mini App в BotFather,
   принимать Telegram Stars, пройти модерацию через @app_moderation_bot.
6. «Добавить к себе»: `WebApp.addToHomeScreen()` создаёт ярлык на
   домашнем экране.

### JS-мост Hydra (аналог Telegram.WebApp)

Доступен в JS как `window.Hydra`. Методы:
- `getUserId()`, `getChatId()` — идентификаторы.
- `hasPermission(permission)` — проверка разрешения.
- `initData()` / `initDataUnsafe()` — подписанные данные пользователя.
- `themeParams()` / `colorScheme()` — цвета приложения.
- `setWidgetData(json)` / `getWidgetData()` — данные виджета.
- `cloudStorageGet/Set/Remove(key, value)` — облачное хранилище.
- `hapticImpact/Selection/Notification()` — вибрация.
- `mainButtonSetText/Show/Hide()`, `backButtonShow/Hide()` — кнопки.
- `openLink(url)` — открытие ссылок.
- `close()` — закрыть приложение.
- `log(message)` — лог.

### Оценки и комментарии

- Локально: `MiniAppRatingStore` (SharedPreferences) — оценка 1..5 и список отзывов.
- Сервер: агрегированный рейтинг и отзывы (в планах).
- UI: модалка оценки (звёзды) + поле комментария в стиле приложения (AppDialogs).

### Как это работает в Hydra

- Мини-приложения — веб (WebMiniApp): HTML/JS по URL.
  Регистрация: запись в `landing/miniapps/catalog.json` и
  `MiniAppCatalog.fallback()` с `type: "web"` и `url`.
- Метаданные: запись в `landing/miniapps/catalog.json` и
  `MiniAppCatalog.fallback()`.
- Токены: у нативных мини-приложений своих токенов нет. Если мини-приложению
  нужен backend или бот, разработчик создаёт бота через Hydra BotFather
  (`@botfather` в приложении) и получает **токен бота** (пароль бота).
  Токен используется для подключения к серверу Hydra:
  адрес сервера, логин — адрес бота, пароль — токен.
- Управление ботом/токенами: команды BotFather (`/show`, `/token`,
  `/setname`, `/setdescription`, `/settags`, `/public`, `/revoke`).
- Публикация мини-приложения в каталоге: добавить запись в catalog.json
  и fallback, установить `featured: true` для показа в каталоге.
- «Добавить к себе»: кнопка в мини-приложении вызывает
  `MiniAppWidgets.addWidget(...)` — виджет появляется на главном экране.

## Тестовый mini app «Погода»

- Поля: город, температура, описание, время обновления.
- Пользователь вводит город и сохраняет его (SharedPreferences).
- Данные погоды берутся из открытого API без ключа (Open-Meteo).
- Дизайн: тёмная карточка, крупная температура, иконка состояния,
  поле ввода города и кнопка «Сохранить».
- Виджет на главной показывает город и текущую температуру.
