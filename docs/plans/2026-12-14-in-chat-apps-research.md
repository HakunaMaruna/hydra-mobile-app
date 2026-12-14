# Deep Research: Приложения внутри чата — окно эталонов vs «прямо в чате»

Тема: пользователь хочет, чтобы приложение (например кошелёк) жило **внутри
экрана чата** — заходишь в чат `@myapp_app`, писать туда нельзя, ленты
сообщений и скролла нет, на весь чат полноценное приложение. Исследование:
как это сделано у эталонов, есть ли прецедент именно такого паттерна и что
нужно для реализации у нас (Android + XMPP/ejabberd, WebView-редактор уже
есть, диплинки `hydra://`, кнопки в статьях с 918 уже ведут по диплинкам).

## Executive Summary

Ни один крупный мессенджер не встраивает приложение **в ленту сообщений**
вместо неё. Универсальный паттерн индустрии: точка входа живёт в треде
(карточка, CTA-кнопка, клавиатурная кнопка), а само приложение открывается
**поверх** чата — отдельным окном/WebView-шитом на весь экран (Telegram
Mini Apps, WeChat Mini Programs, LINE LIFF), полноэкранными нативными
формами (WhatsApp Flows), iframe в отдельной сцене (Discord Activities),
табом/стейджем рядом с перепиской (Slack Canvas, Teams Stageview).

Причины выбора «окна» системные: две конкурирующие иерархии скролла в одной
области, борьба за нижний инсет/клавиатуру, тройная навигация «назад»
(хост / приложение / ОС), новые сообщения и unread-состояние под
приложением, фокус и доступность. У Telegram это доведено до предела:
 Bot API 8.0 (17.11.2024) добавил настоящий `requestFullscreen()` —
приложение занимает весь экран, но всё равно как **отдельный WebView**,
открываемый из чата, а не как содержимое ленты.

Для нас «прямо в чате» технически проще, чем звучит: мы контролируем экран
чата целиком (нет MTProto-ограничений Telegram). Если каждому app-пиру
сопоставить тип «приложение», экран чата просто не строит ленту и поле
ввода, а хостит WebView на весь экран. Основные риски — не рендер, а
жесты/скролл, безопасный JS-мост, подписанная идентичность (аналог
`initData`) и нативное подтверждение платежей.

## Key Findings

1. **Telegram: 7 способов запуска, всегда отдельное окно.** Main Mini App
   (кнопка в профиле бота, Bot API 7.8), клавиатурная кнопка, inline-кнопка
   под сообщением, кнопка меню бота (6.0), inline-режим, прямая ссылка
   `t.me/bot?startapp=…`, меню вложений. Клиент всегда делает
   `requestWebView…` и показывает WebView поверх чата: полвысоты →
   `expand()` → с 8.0 `requestFullscreen()`. Режима «контент внутри ленты
   сообщений» в API нет. https://core.telegram.org/bots/webapps ,
   https://core.telegram.org/api/bots/webapps
2. **Telegram fullscreen — новейший тренд к «на весь экран», но окном.**
   `requestFullscreen()/exitFullscreen()`, `isFullscreen`, события
   `fullscreenChanged/Failed`, safe-area инсеты (`safeAreaInset`,
   `contentSafeAreaInset`). С 7.6 прямые ссылки по умолчанию открываются
   на всю высоту (`mode=compact` возвращает полвысоты).
   https://telegram.org/blog/fullscreen-miniapps-and-more
3. **Авторизация Telegram = валидация `initData` на сервере.** HMAC-SHA256
   (`secret = HMAC(bot_token, "WebAppData")`), проверка `hash` и свежести
   `auth_date`; `initDataUnsafe` не доверять. С 8.0 третьи лица могут
   проверять Ed25519-подпись `signature` по публичному ключу Telegram.
   https://core.telegram.org/bots/webapps
4. **Кошелек у Telegram — не часть WebApp API.** TON Connect (шифрованный
   протокол dApp↔кошелёк, ключи не покидают кошелёк); платежи — `openInvoice`
   + провайдеры (карты) или Stars для цифрового. Идентичность Telegram и
   идентичность кошелька — две отдельные авторизации.
   https://docs.ton.org/applications/ton-connect/overview ,
   https://core.telegram.org/bots/payments
5. **WeChat: карточка в чате → полноэкранные страницы мини-программы.**
   Навигация — собственный стек страниц (`navigateTo/navigateBack`),
   оплата — нативный `wx.requestPayment` внутри программы.
   https://developers.weixin.qq.com/miniprogram/en/dev/framework/app-service/route.html
6. **LINE LIFF: браузер LIFF поверх чата.** WebView внутри LINE, размеры
   Full/Tall/Compact, доступ к данным без логина внутри, закрытие —
   `liff.closeWindow()`. Известная цена: кеш WebView нельзя явно очистить.
   https://developers.line.biz/en/docs/liff/overview/
7. **Discord Activities: iframe, но не в DM-треде.** Приложение живёт в
   голосовой сцене/стейдже, текстовая переписка — отдельный вид; мост —
   postMessage через Embedded App SDK, авторизация OAuth2.
   https://docs.discord.com/developers/activities/how-activities-work
8. **WhatsApp Flows — ближайший аналог «внутри чата», и тот модальный.**
   CTA-кнопка на сообщении открывает нативные экраны форм поверх чата;
   результат `complete` возвращается в тред сообщением через webhook.
   Вход и результат — в чате, форма — нет.
   https://developers.facebook.com/documentation/business-messaging/whatsapp/flows/overview/
9. **Slack/Teams: таб или стейдж рядом с перепиской.** Slack Canvas —
   таб в шапке разговора (сообщения возвращаются вкладкой Messages);
   Teams Stageview прямо формулирует консенсус: приложение и переписка —
   параллельные поверхности («app + side-panel conversation»), никогда
   одна и та же.
   https://slack.com/help/articles/203950418-Use-a-canvas-in-Slack ,
   https://learn.microsoft.com/en-us/microsoftteams/platform/tabs/open-content-in-stageview
10. **Ближе всего к «в чате» — Telegram reply-клавиатура.** Кастомные кнопки
    занимают место системной клавиатуры; `web_app`-кнопка возвращает данные
    боту `sendData()` как служебное сообщение. Но лента сообщений над ней
    остаётся живой и скроллится — приложение ленту не заменяет.
    https://core.telegram.org/bots/webapps
11. **Android: встройка в тред требует in-process WebView, не Custom Tabs.**
    Custom Tab — браузерное окно со своим состоянием; заменить им ленту и
    поле ввода нельзя. WebView при этом: все вызовы на UI-потоке, `@JavascriptInterface`
    колбэки — с бэкграунд-потока, жестовая навигация и вложенный скролл
    конфликтуют и должны обрабатываться вручную.
    https://developer.android.com/develop/ui/views/layout/webapps/webview ,
    https://developer.chrome.com/docs/android/custom-tabs/
12. **Безопасность моста: `addJavascriptInterface` виден всем фреймам.**
    Android прямо предупреждает: механизма проверки origin вызывающего
    фрейма нет. OWASP рекомендует origin-scoped обмен
    (`addWebMessageListener`/`postWebMessage`) и минимум поверхности.
    https://developer.android.com/privacy-and-security/risks/insecure-webview-native-bridges ,
    https://mas.owasp.org/MASTG/best-practices/MASTG-BEST-0035/
13. **Платежи подтверждаются нативно.** Паттерн: веб показывает сумму →
    нативный шит перерисовывает её дословно → `BiometricPrompt`
    (BIOMETRIC_STRONG или креденшел устройства) с `CryptoObject` привязывает
    успех к подписи серверного nonce. Флаг `confirmed:true` из JS сам по
    себе платёж не авторизует.
    https://developer.android.com/training/sign-in/biometric-auth
14. **Состояние WebView не надёжно хранить в кеше по умолчанию.** DOM storage
    opt-in, режимы кеша настраиваются (`setCacheMode`), service workers в
    Android WebView поддерживаются частично и зависят от версии — опираться
    на SW-офлайн без теста на min-SDK нельзя. Версионирование — как у
    Telegram `WebApp.version`: handshake протокола мост↔страница + очистка
    WebStorage/cookies при смене аккаунта и логауте.
    https://developer.android.com/reference/android/webkit/WebSettings ,
    https://caniwebview.com/features/web-feature-service-workers/

## Detailed Analysis

### Почему эталоны выбрали «окно», а не ленту

- **Скролл.** Лента чата — reverse-scrolling виртуализированная поверхность
  с якорем внизу, разделителем непрочитанного и кнопкой «вниз». Приложению
  нужен собственный вертикальный скролл, pull-to-refresh и панорама под
  клавиатуру. Две иерархии в одной области — первая проблема, которую
  «окно поверх» снимает автоматически.
- **Поле ввода и клавиатура.** Оверлей прячет мессенджер-клавиатуру и инпут;
  встроенное приложение спорит за нижний инсет, фокус, Enter (отправка vs
  хоткей приложения), стикеры/голос/reply-контекст. Компромисс Telegram —
  заменять только полосу клавиатуры, ленту не трогать.
- **Навигация «назад» ×3.** Хост (к списку чатов), приложение (свой стек
  страниц, WeChat `navigateBack`, Telegram `BackButton`, у нас —
  `webview.canGoBack()`), ОС (edge-swipe/predictive back). Платформы решают
  это отдельной страницей приложения с собственным back и явным close
  (`closeWindow()`, `complete`, dismiss модалки).
- **Сообщения, пока приложение открыто.** Под оверлеем тред продолжает
  жить: новые сообщения приходят, unread не теряется, а результат работы
  приложения возвращается **новым сообщением** (`sendData`, Flow
  `complete`, LINE `sendMessages`). Замена ленты это ломает.
- **Жизненный цикл и фокус.** Кеш/стейт WebView (цена LINE), трап фокуса
  модалок Slack, порядок доступности — всё предполагает дискретный
  контейнер с явными open/close. Отсюда универсальные `closeWindow`,
  `complete`, popout-стейджи.

### Что даёт наш вариант «прямо в чате»

- **Нет «шага наружу».** Пользователь уже в чате с ботом — приложение
  просто **есть** этим чатом. Не нужно объяснять, что открылось окно и как
  вернуться: Back из приложения = Back в список чатов, как обычно.
- **Нельзя написать — и незачем.** Для `@myapp_app` ввод сообщений не нужен
  по смыслу: кошелёк не переписывается, он работает. Отключённый инпут —
  честный сигнал, а не ограничение.
- **История = история приложения.** Вместо ленты сообщений — стейт самого
  приложения (баланс, операции). Скролл ленты не нужен, потому что ленты нет.
- **Диплинк уже работает.** Кнопки в статьях (918) и `hydra://` — готовый
  вход; домен `@myapp_app` перенесён к нам. Открытие приложения = переход в
  его чат, адресная модель та же, что у контактов и каналов.

### Как это ложится на наш код (Android + ejabberd)

- **Тип пира.** В `ChatStore` — флаг/тип «app» для пиров вида `@*_app`
  (или явный манифест у бота). Экран чата для такого пира: вместо
  RecyclerView-ленты и input bar — переиспользуемый хост с WebView
  `match_parent` **вне** скроллящихся родителей; `SwipeRefresh` и
  pull-to-close для этого типа отключены.
- **Манифест приложения** (как стикерпаки в диплинке): URL страницы
  (`https://…`), название, иконка, `minClientVersion`, версия моста.
  Клиент показывает нативный загрузочный экран до первой отрисовки,
  кэширует манифест, обновляет по `version`.
- **Мост (минимум):** `getProfile` (JID, имя, тема светлая/тёмная —
  как `themeJson()` редактора), `getSafeAreaInsets`, `openDeepLink`,
  `close` (назад в список чатов), `sendToBot(payload)` (XMPP-сообщение
  служебному боту приложения, например платёж), `confirmPayment` —
  только через нативный шит + `BiometricPrompt(CryptoObject)`.
  Реализация — origin-scoped `addWebMessageListener`, не голый
  `addJavascriptInterface` (он уже используется редактором под локальный
  `file://` ассет; для сетевых приложений требования выше).
- **Идентичность (аналог `initData`).** Сервер/бот выдаёт короткоживущий
  подписанный токен: `iss` = сервер/бот, `sub` = JID пользователя,
  `aud` = origin приложения + JID бота, `iat/exp`, `jti`, `start` параметр
  диплинка. Приложение обменивает его у бэкенда бота на сессию и **проверяет
  свежесть и подпись на сервере**. JID из URL или из JS-моста сам по себе
  не доверяется никогда.
- **Жесты и Back.** Делегирование: `canGoBack() → goBack()`, иначе выход из
  чата. Edge-swipe-back хоста для app-чатов либо отключается, либо страница
  может заявить `disableSwipeBack`. Вертикальные свайпы страницы хост не
  перехватывает (аналог `disableVerticalSwipes()` Telegram, который не
  отменяет свайп по шапке — у нас шапка чата остаётся нативной).
- **Клавиатура.** Экран чата-app пробрасывает IME-insets странице
  (`visualViewport`/resize), чтобы инпуты приложения не уезжали под
  клавиатуру; Enter мессенджера не существует, так что конфликтов нет.
- **Офлайн/обновления.** Явный `setCacheMode` с версионными ассетами
  (не `LOAD_CACHE_ELSE_NETWORK` вслепую), дом-storage включён для
  приложения, при смене аккаунта/логауте — чистка WebStorage и cookies.
  Service workers не закладывать как обязательный механизм до теста на
  наших версиях WebView.
- **Шапка чата остаётся нативной** (имя приложения, аватар, индикатор
  загрузки, кнопка «закрыть» = BackButton-аналог). Это и есть то, чем наш
  вариант отличается от «окна»: приложение не «открылось», оно **является**
  чатом, а служебная обвязка чата сохраняется.

## Contrarian Views And Risks

- **«Все так не делают» — это аргумент, а не запрет.** Отказ эталонов от
  встройки в ленту объясняется именно конфликтами скролла/сообщений;
  у app-пиров этих конфликтов нет по построению (сообщений нет вовсе).
  Риск концентрируется в жестах/скролле и в безопасности моста, а не в
  концепции.
- **Потеря unread/истории.** Если приложение-чат когда-нибудь начнёт
  получать настоящие сообщения (уведомления бота), ленту придётся показать
  — нужен дизайн «сообщения приложения» поверх/вместо WebView (бейдж на
  шапке, отдельный экран истории), иначе уведомления потеряются.
- **Мост = поверхность атаки.** `addJavascriptInterface` виден всем
  фреймам, включая чужие iframe; XSS в странице приложения = доступ к мосту.
  Митигация: origin-allowlist, origin-scoped listener, минимальные методы,
  серверная проверка подписанного токена, нативное подтверждение денег.
- **Кеш и стейт WebView.** Устаревший UI после деплоя, потеря сессии при
  убийстве процесса, частичная поддержка service workers — всё это уже
  испытано эталонами (LINE прямо предупреждает про неочищаемый кеш).
- **Версионный дрейф.** Старый клиент + новое приложение: нужен жёсткий
  handshake версий и экран «обновить приложение» вместо битого UI.
- **Политика платформ.** Если приложения когда-нибудь выйдут в публичный
  каталог, понадобятся модерация URL, список разрешённых мостовых методов
  и отзыв приложения — закладывать манифест так, чтобы это было возможно.

## Open Questions

- Кто может публиковать приложения: только наши боты (`@myapp_app`) или
  любой по URL из манифеста? (Рекомендация: сначала только свои.)
- Где живёт стейт: localStorage WebView, сервер бота, или и то и другое с
  синхронизацией? Для кошелька — сервер бота обязателен.
- Нужен ли офлайн-режим первого запуска (бандл ассетов через
  `WebViewAssetLoader`)?
- Как показывать «сообщения» приложения (чеки, уведомления) — страницей
  приложения или нативными карточками в шапке?
- Лимит мостовых методов v1: профиль/тема/диплинки/`sendToBot` или сразу
  платежи с биометрией?

## Sources

- Telegram WebApp API (Bot API): https://core.telegram.org/bots/webapps — запуск, fullscreen 8.0, `initData`, `sendData`, кнопки, темы.
- Telegram MTProto WebView: https://core.telegram.org/api/bots/webapps — `requestWebView*`, поведение клиентов.
- Telegram fullscreen blog: https://telegram.org/blog/fullscreen-miniapps-and-more — Bot API 8.0.
- Telegram платежи/Stars: https://core.telegram.org/bots/payments , https://core.telegram.org/bots/payments-stars
- Telegram blockchain guidelines: https://core.telegram.org/bots/blockchain-guidelines — TON-only для крипто-приложений.
- TON Connect: https://docs.ton.org/applications/ton-connect/overview — кошельки вне WebApp API.
- WeChat Mini Programs routing: https://developers.weixin.qq.com/miniprogram/en/dev/framework/app-service/route.html — стек страниц.
- WeChat Pay: https://developers.weixin.qq.com/miniprogram/en/dev/api/payment/wx.requestPayment.html
- LINE LIFF overview: https://developers.line.biz/en/docs/liff/overview/ — браузер LIFF, кеш, closeWindow.
- Discord Activities: https://docs.discord.com/developers/activities/how-activities-work — iframe/стейдж, не тред.
- Discord Embedded App SDK: https://docs.discord.com/developers/developer-tools/embedded-app-sdk
- WhatsApp Flows overview: https://developers.facebook.com/documentation/business-messaging/whatsapp/flows/overview/ — CTA в треде, формы оверлеем.
- WhatsApp Flows 101: https://whatsappbusiness.com/blog/whatsapp-flows-101/
- Slack Canvas help: https://slack.com/help/articles/203950418-Use-a-canvas-in-Slack — таб в разговоре.
- Slack modals: https://api.slack.com/surfaces/modals/using
- Teams Stageview: https://learn.microsoft.com/en-us/microsoftteams/platform/tabs/open-content-in-stageview — «app + side-panel conversation».
- Android WebView guide: https://developer.android.com/develop/ui/views/layout/webapps/webview — UI-поток, shouldOverrideUrlLoading, кастомные схемы.
- Android insecure bridges: https://developer.android.com/privacy-and-security/risks/insecure-webview-native-bridges — addJavascriptInterface без проверки origin.
- OWASP MASTG-BEST-0035: https://mas.owasp.org/MASTG/best-practices/MASTG-BEST-0035/ — origin-scoped messaging.
- Android BiometricPrompt: https://developer.android.com/training/sign-in/biometric-auth — CryptoObject.
- Chrome Custom Tabs: https://developer.chrome.com/docs/android/custom-tabs/ — почему не Custom Tabs.
- WebViewAssetLoader: https://developer.android.com/reference/androidx/webkit/WebViewAssetLoader
- CanIWebView service workers: https://caniwebview.com/features/web-feature-service-workers/

## Rerun Inputs

workflow: firecrawl-deep-research
topic: Приложения внутри чата (mini-apps): окно эталонов (Telegram Mini Apps/WeChat/LINE/Discord/WhatsApp Flows) vs встройка прямо в ленту чата без сообщений и инпута; Android/XMPP реализация, мост, идентичность, платежи
depth: thorough
output: markdown (этот файл) + короткий пересказ пользователю
