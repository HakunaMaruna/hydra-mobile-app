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

Есть два пути:

1. **Пользовательские приложения — через BotFather.** Разработчик создаёт
   бота и публикует мини-приложение во вкладке «Публикация» мини-приложения
   `botfather_app` (`POST /api/v1/botfather/apps`): создаётся черновик и
   заявка на модерацию. Статус виден в «Моих публикациях»
   (`GET /api/v1/miniapps/mine`). После одобрения элемент получает статус
   `published` и попадает в `/api/v1/catalog`. Отклонённую/скрытую заявку
   можно исправить и отправить снова или подать апелляцию.
2. **Редакционные приложения Hydra** («Погода», «Курс валют», «Мосты», MAX,
   Xytor VPS и т.п.) ведутся командой в репозитории:
   - запись в `landing/miniapps/catalog.json` и, при необходимости,
     `MiniAppCatalog.fallback()`;
   - все файлы, на которые ссылается карточка (`url`, `photo`, `preview`,
     `screenshots` с доменом `hydrachat.online`), лежат в `landing/...`;
   - проверка: `python3 scripts/validate_miniapps.py` (запускается в
     `pr-gate` и `server-admin`), обязательные id:
     `weather_app`, `currency_app`, `xytor_vps`, `botfather_app`, `bridge`,
     `max_web`;
   - прод не редактируем вручную: источник правды — `catalog.json` и ассеты
     в репозитории; перед выкладкой делаем бэкап прод-каталога;
   - удаление редакционного приложения из runtime-стора должно быть явным:
     добавьте его `id` в `removed_ids` в `landing/miniapps/catalog.json`.
     Если запись случайно пропала из seed (например, после перезаписи файла),
     `catalog.py` больше не удаляет её из `catalog_items.json` молча.

### Модерация в админ-панели

Раздел «Модерация приложений» (`server-admin/app.js`, admin-only +
session/CSRF):

- **Очередь** — заявки, отзывы и апелляции; фильтры по типу/статусу/поиску;
  «Подробнее» показывает URL, описание, теги, скриншоты, владельца и историю
  ревью. Одобрение публикует элемент, отклонение требует причину и уведомляет
  автора.
- **Элементы** — все статусы (`draft`, `pending`, `published`, `rejected`,
  `moderation`, `hidden`), смена статуса, флаги `featured`/`recommended`.
- **Апелляции** — принятие возвращает элемент в `pending`, отклонение
  закрывает апелляцию с комментарием.
- **Метрики** и **Журнал** — сводка и история действий модераторов.
- API: `GET /api/v1/catalog/admin/{queue,queue/<id>,items,appeals,metrics,log}`;
  POST `queue/<id>/{approve,reject}`, `items/<id>/{status,feature}`,
  `appeals/<id>/resolve`.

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

- Мини-приложения — веб (WebMiniApp): HTML/JS по URL. Редакционные
  приложения регистрируются в `landing/miniapps/catalog.json` и
  `MiniAppCatalog.fallback()` с `type: "web"` и `url`; пользовательские
  публикуются через BotFather и модерацию.
- Метаданные: `title`, `subtitle`, `description`, `url`, `short_name`,
  `category`, `tags`, `icon`, `photo`, `screenshots`; для заявок хранятся в
  `catalog_items.json` и `catalog_submissions.json`.
- Токены: у нативных мини-приложений своих токенов нет. Если мини-приложению
  нужен backend или бот, разработчик создаёт бота через Hydra BotFather
  (`botfather_app`) и получает **токен бота** (пароль XMPP-аккаунта бота).
  Токен используется для подключения к серверу Hydra: адрес сервера, логин —
  адрес бота, пароль — токен.
- Управление ботом/токенами: вкладка «Боты» в BotFather и API
  `/api/v1/botfather/bots` (создание, список, перевыпуск токена).
- Публикация мини-приложения: вкладка «Публикация» в BotFather
  (`POST /api/v1/botfather/apps`) → пре-модерация в разделе «Модерация
  приложений» админ-панели → статус `published` → каталог.
- Аутентификация запросов из мини-приложения: подписанный `initData` с
  `hash=` (дождаться `window.__HYDRA_INIT_DATA` / `Hydra.initData()` до 8 с).
  Владельческие роуты `/api/v1/botfather/*` и `/api/v1/miniapps/*` не требуют
  Basic-пароля; админские `/api/v1/catalog/admin/*` требуют сессию панели.
- «Добавить к себе»: кнопка в мини-приложении вызывает
  `MiniAppWidgets.addWidget(...)` — виджет появляется на главном экране.

## Тестовый mini app «Погода»

- Поля: город, температура, описание, время обновления.
- Пользователь вводит город и сохраняет его (SharedPreferences).
- Данные погоды берутся из открытого API без ключа (Open-Meteo).
- Дизайн: тёмная карточка, крупная температура, иконка состояния,
  поле ввода города и кнопка «Сохранить».
- Виджет на главной показывает город и текущую температуру.
