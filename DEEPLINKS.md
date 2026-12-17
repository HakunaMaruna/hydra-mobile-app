# Deep links

Все диплинки мессенджера Hydra используют схему `hydra://`.
Старая схема `haligali://` поддерживается для совместимости.

## Сущности (внутренние диплинки)

| Тип | Схема | Web | Subdomain | @префикс |
|-----|-------|-----|-----------|----------|
| Канал/Группа | `hydra://c/<name>` | `/c/<name>` | `<name>.channel.hydrachat.online` | — |
| Пользователь | `hydra://u/<name>` / `hydra://chat/<name>` | `/chat/<name>` | `<name>.member.hydrachat.online` | — |
| Бот | `hydra://b/<name>` | `/b/<name>` | `<name>.bot.hydrachat.online` | — |
| Приглашение | `hydra://join/<name>?t=<token>` | `/join/<name>?t=<token>` | — | — |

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
