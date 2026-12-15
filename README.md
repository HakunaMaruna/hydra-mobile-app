# Hydra

**Свободное общение без цензуры. Приватность по умолчанию.**

[Сайт](https://hydrachat.online) · [Скачать APK](https://github.com/HakunaMaruna/hydra-mobile-app/releases/tag/apk-latest)

---

## О проекте

Hydra — приватный мессенджер для тех, кто хочет говорить прямо и спокойно.

Он создан в России — людьми, которым важно живое, свободное общение между своими. Но Hydra открыт всем, кто разделяет простую идею: разговор принадлежит тем, кто его ведёт, а не тем, кто за ним наблюдает.

Здесь нет цензуры и «удобных» фильтров под чужой вкус. Ваши сообщения — это ваши сообщения.

## Что внутри

- **Сквозное шифрование (E2EE)** — содержимое переписки доступно только участникам диалога.
- **Приватность в основе** — акцент на минимуме лишних следов и максимальном контроле пользователя над своими данными.
- **Понятный мобильный интерфейс** — лёгкий, быстрый, без лишнего шума.
- **Открытая разработка** — код и релизы публикуются здесь.

## Скриншоты

| Интерфейс | Сайт |
|---|---|
| ![Интерфейс Hydra](docs/screenshots/ui-mockup.png) | ![Сайт Hydra](docs/screenshots/landing.png) |

## Технология шифрования

Hydra использует сквозное шифрование сообщений:

- **OMEMO (XEP-0384, протокол Signal)** — основной режим защиты личных сообщений: ключи формируются на устройствах участников, обеспечивается современная модель E2EE (включая свойства прямой секретности / forward secrecy).
- **Резервный режим E2EE** — для совместимости используется обмен ключами на эллиптических кривых **ECDH (P-256)** с шифрованием **AES-256-GCM** (аутентифицированное шифрование).

Ключи шифрования находятся на стороне пользователей; содержимое сообщений недоступно посторонним.

## Философия

Hydra — не про громкие лозунги. Это просто инструмент для нормального человеческого разговора: без страха, без навязанной цензуры и без чужих рук в вашей переписке.

Сделано русскими для русских — и для каждого, кто выбирает свободу общения.

---

## English

**Free conversation. No censorship. Privacy by default.**

[Website](https://hydrachat.online) · [Download APK](https://github.com/HakunaMaruna/hydra-mobile-app/releases/tag/apk-latest)

Hydra is a private messenger for people who want to speak openly and calmly.

Built in Russia by people who care about honest, free communication among their own — and open to anyone who believes a conversation belongs to the people in it, not to outside watchers.

There is no censorship here and no “convenient” filters shaped by someone else’s taste. Your messages are yours.

### Encryption

Hydra uses end-to-end encryption:

- **OMEMO (XEP-0384, Signal protocol)** as the primary protection layer for private messages, with device-side keys and modern E2EE properties (including forward secrecy).
- A **fallback E2EE mode** using **ECDH (P-256)** key exchange and **AES-256-GCM** authenticated encryption for compatibility.

Encryption keys stay with users; message contents are not accessible to outsiders.
