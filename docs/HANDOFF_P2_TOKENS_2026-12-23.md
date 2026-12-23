# Handoff — P2-1 (гигиена токенов) + остаток P1-1

Дата: 23.12.2026 · Статус: **слито в `main`** (`f9d6d0ad`, merge `origin/main`→ветка→FF `main`)
APK проверки: GitHub Actions `build-apk` → артефакт `hydra-apks-1813`
(ветка: CI run `51385857121`; main: CI run `51389321800` — оба зелёные)

Перед слиянием ветка была синхронизирована с `main` (в него за время работы вошёл
`3702fd13 feat(botfather): P3`, PR #6); конфликтов нет, после merge повторно проверено:
0 висячих ссылок на удалённые `@drawable/`/`@color/`/`R.drawable.`/`R.color.`.

## Что сделано

1. **Остаток P1-1 (типошкала).** Скриптом `/tmp/opencode/migrate_type_scale.py` переведены
   off-scale `android:textSize` → `TextAppearance.HG.*` по паре (size, style), 83 элемента в
   48 layout'ах. Декоративные глифы (шевроны/буллеты/эмодзи-фильтры/инициалы/микробейджи
   9–10sp/hero-цифры 34–96sp) оставлены литералами. Итог: 0 конфликтов «textSize + HG-шкала».
2. **Сохранена правка автора `7ed40156`.** Имя чата (было `17sp` литералом поверх
   `TextAppearance.HG.Title`=16sp) → новая ступень `TextAppearance.HG.TitleLarge` (17sp bold),
   применена в `item_chat.xml` и шапке `chatkit_activity_chat.xml`.
3. **Мёртвые color-токены** удалены из `values/colors.xml` и `values-night/colors.xml`
   (24 подтверждённых + добранные фикспойнтом: `hg_shop`, `hg_status_offline`, `hg_progress_*`,
   `hg_tag_channel/group`, `tag_*`, `chats_device_active`, `hg_voice_out_circle`).
4. **Мёртвые drawable** — удалено 47 файлов (`bg_*`, `ic_*`, `tag_*`, `shape_*`, `halo_bg`,
   `progress_circle`). Защищены динамические по имени: `ic_{wall,chats,shop,profile,settings,back}*`
   (IconPack/getIdentifier), `sticker_01..82` (StickerStore).

## Как проверять

- **Мёртвость ресурса** — по всем source-наборам `app/src/**` (main+test+alt) для `@color/`,
  `R.color.`, `@drawable/`, `R.drawable.` и по имени-строке (динамика). Учитывать суффиксные
  совпадения: `bg_link_preview` (мёртв) ≠ `bg_link_preview_in/out` (живы).
- **Сборка/ресурсы** — только CI (`build-apk.yml`, `workflow_dispatch`). Локально APK не собирать.
- **Визуально** — эмулятор `hydra-light-1`; для логина обязателен `-dns-server 8.8.8.8,1.1.1.1`
  (штатный `/usr/local/bin/hydra-emu.sh` его не ставит — поднимать эмулятор с этим флагом).
  Аккаунт `emu_smoke_1713`, host `xmpp.hydrachat.online:5222`.

## Открытые решения / заметки

- `item_chat.xml`: `visibilityBadge`/`memberCount`/`tag` — **не удалять**, это null-safe
  плейсхолдеры (код биндит с null-check).
- Ступень `TitleLarge` (17sp) использована только под имя чата; при желании — переименовать/
  обобщить.
- `font_scale` по умолчанию = `1.0` (правка `7ed40156`), шкала `{0.9,1.0,1.15,1.3}`.

## Остаётся в P2

- **P2-2.** `contentDescription` у иконок, 255 русских строк из Java в `strings.xml`, `values-en`.
- **P2-3.** Пресеты темы «Тёмная/Светлая/Системная».
- **P2-4.** Per-chat цвета/обои и AMOLED.
- **P1-2 (ADR).** Навигация-хост — `docs/adr/0001-navigation-host.md`.
