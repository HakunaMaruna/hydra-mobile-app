# Hydra Web (PWA) — прототип

Веб-версия Hydra для iOS/Android/desktop в виде PWA. Дизайн повторяет Android-клиент:
токены цветов, пузыри-градиенты, glass-пилюли, плавающий остров навигации.

## Файлы

- `index.html` — экраны приложения (вход, чаты, каталог, настройки, чат).
- `styles.css` — токены из `app/src/main/res/values{,-night}/colors.xml`.
- `app.js` — демо-данные и логика: навигация, фильтры, тема, отправка сообщений,
  iOS-баннер установки, service worker.
- `manifest.webmanifest` — метаданные PWA (standalone, иконки).
- `sw.js` — кэш оболочки для офлайн-режима.
- `icons/` — иконки из Android-ресурсов (180/192/512).

## Запуск

```bash
cd web
python3 -m http.server 8080
```

Открыть `http://localhost:8080`.

## Как проверить iOS-баннер

На iPhone (Safari) или в DevTools с эмуляцией iPhone (User-Agent Safari iOS) при первом входе
появляется bottom-sheet «Установить веб-версию для iOS» с шагами:
«Поделиться» → «На экран „Домой“» → «Добавить».

- В standalone-режиме (уже установлено) баннер не показывается.
- В не-Safari браузерах iOS показывается просьба открыть сайт в Safari.
- «Позже» скрывает баннер на 3 дня (`localStorage: hydra-install-snooze`).
- На Android/desktop с `beforeinstallprompt` кнопка установки в настройках вызывает системный prompt.

## Деплой

HTTPS обязателен (service worker, Web Push, камера/микрофон). Пример Caddy:

```caddy
app.hydrachat.online {
    root * /srv/web
    file_server
    encode zstd gzip
    header /sw.js Cache-Control "no-cache"
}
```

Дальнейшая интеграция с XMPP/API — см. `docs/WEB-PWA-PLAN.md`.
