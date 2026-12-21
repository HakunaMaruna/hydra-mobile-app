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
- Мы нативное Android-приложение на Java/Kotlin, без веб-клиента.
- Поэтому первый шаг — **нативные mini-apps**: каждый mini app — модуль
  (Fragment/Activity) с общим контрактом `MiniApp`.
- Веб-mini-apps (WebView + JS-мост) можно добавить позже как отдельный
  `WebMiniApp`, который открывает URL в том же host-контейнере.
- Mini App не должен открываться отдельным системным окном: он живёт внутри
  чата/экрана Hydra и может быть свёрнут обратно к чату.

## Предлагаемая архитектура

```
app/src/main/java/com/haligali/messenger/miniapp/
  MiniApp.kt          // контракт: id, title, icon, open(), widget()
  MiniAppRegistry.kt  // список доступных mini apps
  WeatherMiniApp.kt   // тестовое приложение «Погода»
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

## Тестовый mini app «Погода»

- Поля: город, температура, описание, время обновления.
- Пользователь вводит город и сохраняет его (SharedPreferences).
- Данные погоды берутся из открытого API без ключа (Open-Meteo).
- Дизайн: тёмная карточка, крупная температура, иконка состояния,
  поле ввода города и кнопка «Сохранить».
- Виджет на главной показывает город и текущую температуру.
