# Deep links

Все диплинки мессенджера Hydra используют схему `hydra://`.
Старая схема `haligali://` поддерживается для совместимости.

## Сущности (внутренние диплинки)

| Тип | Диплинк | Web | @хэндл |
|-----|---------|-----|--------|
| Канал | `hydra://@<name>_channel` | `https://hydrachat.online/<name>_channel` | `@<name>_channel` |
| Группа | `hydra://@<name>_group` | `https://hydrachat.online/<name>_group` | `@<name>_group` |
| Пользователь | `hydra://@<name>` | `https://hydrachat.online/<name>` | `@<name>` |
| Бот | `hydra://@<name>_bot` | `https://hydrachat.online/<name>_bot` | `@<name>_bot` |
| Mini App | `hydra://@<id>_app` | `https://hydrachat.online/<id>_app` | `@<id>_app` |
| Пространство | `hydra://@<name>_space` | `https://hydrachat.online/<name>_space` | `@<name>_space` |
| Приглашение | `hydra://@<name>_channel?t=<token>` | `https://hydrachat.online/<name>_channel?t=<token>` | — |

Старые пути (`/c/`, `/join/`, `/chat/`, `/u/`, `/b/`, `/my_space/`, `hydra://c/...`) и субдомены остаются для совместимости. Внешняя ссылка в браузере открывает переходник `link.html` с превью сущности и кнопками «Открыть в приложении» / «Установить приложение».

### Пространства

- Название `auto` получает канонический alias `auto_space`, по аналогии с `_bot`.
- Старые ссылки вида `hydra://my_space/auto` тоже приводятся к `auto_space`.
- Открытая ссылка: `https://hydrachat.online/auto_space` (диплинк `hydra://@auto_space`).
- Приватная ссылка: `https://hydrachat.online/auto_space?t=<invite-token>` (диплинк `hydra://@auto_space?t=<invite-token>`); токен можно отозвать выпуском нового.
- Пространства синхронизируются через сервер. В сообщении URL сокращается до `@<slug>`.
- Открытая ссылка показывает только публичные каналы/группы; личные чаты и закрытые комнаты не публикуются.
- Приватное пространство показывает полный список участников только по ссылке-приглашению; сообщения и права доступа к отдельным чатам не передаются. Вступление в пространство требует подтверждения.

## Стикеры

- Формат: `hydra://stickerpack?d=<base64-json>`
- `d` — base64 (URL-safe, без переносов) JSON-манифеста набора
- При открытии ссылки приложение показывает превью набора и кнопку «Установить».

- По имени пака: `hydra://sticker/<pack_name>` → `@sticker_<pack_name>`
- Превью карточка пака отображается в чате при отправке `@sticker_<pack_name>`

## Mini Apps

- Формат: `hydra://app/<app_id>` → `@app_<app_id>`
- Превью карточка Mini App отображается в чате

## Эмодзи-паки

- Формат: `hydra://emoji/<pack_name>` → `@emoji_<pack_name>`
- Превью карточка эмодзи-пака отображается в чате

## @Упоминания в чате

При вводе `@` появляется автокомплит с группировкой:
- 👤 Друзья (прямые контакты)
- 📢 Каналы (где я участник)
- 👥 Группы (где я участник)
- 🤖 Боты (из диалогов/каталога)

В тексте сообщения @упоминания отображаются с иконками типа:
- `@alice 👤` — пользователь
- `@my_bot 🤖` — бот
- `@my_channel 📢` — канал
- `@my_group 👥` — группа
- `@sticker_cats 📦` — стикер-пак
- `@app_calculator 📱` — Mini App
- `@emoji_fun 😀` — эмодзи-пак

Тап по @упоминанию открывает чат/карточку сущности.

## Добавление новых диплинков

1. Добавьте константу в `app/src/main/java/com/haligali/messenger/util/DeepLinks.java`.
2. Опишите формат здесь, в `DEEPLINKS.md`.
3. Обновите `EntityLinks.java` (patterns, sections).
4. Добавьте генерацию диплинка в `ChannelAddress.java`.
5. Обновите `mentionEntity()` в `MessageAdapter.java` для @префиксов.
6. Добавьте превью карточку в `bindLinkPreview()` / `bindEntityPreview()`.
