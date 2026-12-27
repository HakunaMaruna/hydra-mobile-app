<div align="center">

# Hydra

### Свободное общение без цензуры · Приватность по умолчанию

Приватный мессенджер со сквозным шифрованием.<br>
Создан в России — для своих и для всех, кому близка свобода слова и живого разговора без чужих фильтров.

<p>
  <a href="https://hydrachat.online"><img alt="Website" src="https://img.shields.io/badge/Website-hydrachat.online-111827?style=for-the-badge"></a>
  <a href="https://github.com/HakunaMaruna/hydra-mobile-app/releases/tag/apk-latest"><img alt="Android APK" src="https://img.shields.io/badge/Android-APK-3DDC84?style=for-the-badge&logo=android&logoColor=111827"></a>
  <img alt="E2EE OMEMO" src="https://img.shields.io/badge/E2EE-OMEMO_XEP--0384-2563eb?style=for-the-badge">
  <img alt="AES-256-GCM" src="https://img.shields.io/badge/Encryption-AES--256--GCM-111827?style=for-the-badge">
</p>

[Сайт](https://hydrachat.online) · [Скачать APK](https://github.com/HakunaMaruna/hydra-mobile-app/releases/tag/apk-latest) · [Поддержать проект](https://hydrachat.online/donate.html) · [Релизы](https://github.com/HakunaMaruna/hydra-mobile-app/releases)

</div>

> ⚠️ **Статус: проект в стадии Бета тестирования.**
> Некоторые функции могут не работать правильно, могут быть ошибки и баги.
> Первый стабильный релиз — 2027 году.

---

## О проекте

Hydra — мессенджер для тех, кто хочет говорить прямо и спокойно.

Он появился в России из простой потребности: общаться открыто, не подстраиваясь под чужие правила и «удобные» фильтры. При этом Hydra открыт каждому, кто разделяет ту же идею — разговор принадлежит тем, кто его ведёт, а не тем, кто стоит сбоку и слушает.

Здесь нечего редактировать задним числом и некому разрешать вам говорить. Ваши сообщения — это ваши сообщения.

## Скриншоты

<div align="center">
<table>
  <tr>
    <td align="center">
      <img src="docs/screenshots/ui-mockup.png" width="300" alt="Интерфейс приложения Hydra"><br>
      <sub>Интерфейс приложения</sub>
    </td>
    <td align="center">
      <img src="docs/screenshots/landing.png" width="540" alt="Сайт Hydra — hydrachat.online"><br>
      <sub>Сайт — <a href="https://hydrachat.online">hydrachat.online</a></sub>
    </td>
  </tr>
</table>
</div>

## Возможности

- **Сквозное шифрование (E2EE)** — содержимое переписки доступно только её участникам.
- **Приватность в основе** — минимум лишних следов, ключи находятся на устройствах пользователей.
- **Никакой цензуры** — Hydra не навязывает повестку, не режет темы и не ставит разговор на паузу по чужой указке.
- **Лёгкий мобильный интерфейс** — знакомый, быстрый и без лишнего шума на экране.
- **Открытая разработка** — код и релизы публикуются здесь, на GitHub.

## Шифрование

Hydra защищает сообщения сквозным шифрованием:

| Режим | Технология |
|---|---|
| Основной | **OMEMO (XEP-0384, протокол Signal)** — ключи формируются на устройствах участников, современная модель E2EE, включая прямую секретность (forward secrecy) |
| Резервный | **ECDH (P-256) → AES-256-GCM** — обмен ключами на эллиптических кривых и аутентифицированное шифрование для совместимости |

Ключи шифрования остаются у пользователей, а посторонние видят только зашифрованный текст.

## Скачать

Актуальная Android-сборка: [GitHub Releases — apk-latest](https://github.com/HakunaMaruna/hydra-mobile-app/releases/tag/apk-latest)

Сайт проекта: [https://hydrachat.online](https://hydrachat.online)

## Поддержать проект

Hydra развивается без рекламы, подписок и слежки: серверы, домены и разработка оплачиваются из своего кармана. Если хотите помочь проекту финансово — вот реквизиты. Подробности, QR-коды и копирование адресов: [hydrachat.online/donate.html](https://hydrachat.online/donate.html).

| Сеть | Монета | Адрес |
|---|---|---|
| Tron (TRC-20) | USDT | `TD1ymUXzjEU6F2qx3zTLDUNkvxyAFvpid1` |
| TON | USDT | `UQAzi5FEt52VSG5FhaxWWC0Q5u9-n3agJnOQMLKJ7S7M60gJ` |
| Ethereum (ERC-20) | USDT | `0x76EbF1d788a98Fd99337Dc61a28064480E6ca8A9` |
| Bitcoin | BTC | `bc1qcz6ng2rwz839y7k4a00sgvg479ydswl9h24yzg` |

> Отправляйте монеты только в указанной сети — переводы в криптовалюте необратимы. Пожертвования добровольны и не подлежат возврату.

## Философия

Hydra — не про громкие лозунги. Это обычный, человеческий инструмент для нормального разговора: без страха, без навязанной цензуры и без чужих рук в вашей переписке.

Сделано русскими для русских — и для каждого, кто выбирает свободу общения.

---

## English

<div align="center">

### Free conversation. No censorship. Privacy by default

A private messenger with end-to-end encryption, built in Russia for people who value honest, open communication — and welcome to anyone who shares that belief.

</div>

A conversation belongs to the people in it, not to outside watchers. Hydra does not impose filters, agendas or “convenient” points of view. Your messages are yours.

> ⚠️ **Status: Beta testing.** Some features may not work correctly, and errors may occur. The first stable release is in 2027.

| Mode | Technology |
|---|---|
| Primary | **OMEMO (XEP-0384, Signal protocol)** — device-side keys, modern E2EE properties including forward secrecy |
| Fallback | **ECDH (P-256) → AES-256-GCM** — elliptic-curve key exchange with authenticated encryption for compatibility |

[Website](https://hydrachat.online) · [Download APK](https://github.com/HakunaMaruna/hydra-mobile-app/releases/tag/apk-latest) · [Donate](https://hydrachat.online/donate.html)

## Support the project

Hydra is built without ads, subscriptions or tracking. Servers, domains and development are funded by the community. Donations in USDT (TRC-20, TON, ERC-20) and Bitcoin are welcome — addresses and QR codes are on [hydrachat.online/donate.html](https://hydrachat.online/donate.html).

