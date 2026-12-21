# MAM / Archive — карта ответственностей (P2-X5, срез)

Дата: 2026-12-21

## Где сейчас
- Основная логика: `app/src/main/java/com/haligali/messenger/XmppManager.java`
  - `resyncArchiveFromScratch()` — сброс курсора/состояния и запуск sync.
  - `syncArchiveForPeer(...)` — per-peer MAM heal (таймауты, paging, dedupe, сохранение в ChatStore).
  - `syncMam(...)` / open-sync throttle в `ConnectionManager` (`MAM_OPEN_SYNC_INTERVAL_MS`).
  - `mamStanzaKey(...)` — дедуп ключ MAM result (stanza-id -> archive id fallback).

## Риски (behavior-sensitive)
- Порядок/дедуп MAM страниц (повторные stanza-id, resend storm).
- Таймауты Smack (`replyTimeout`) и retry на `NoResponseException`.
- Курсоры (`mam_since`, gap state) и троттлинг.
- Побочные эффекты: запись в ChatStore, emit событий, реакции/медиа.

## Безопасный первый seam (сделано)
- `app/src/main/java/com/haligali/messenger/util/MamArchiveHelper.kt`
  - `stanzaKey(...)` — pure/null-safe дедуп ключ (логика перенесена 1:1).
- `XmppManager.mamStanzaKey(...)` теперь делегирует в helper.

## Следующие шаги (не в этом коммите)
- Вынести pure правила выбора курсора/gap/dedupe без Smack network calls.
- Добавить characterization tests на paging/dedupe с fake MamResultExtension (если получится без тяжёлых зависимостей).
- Только потом выделять `MamArchiveSync`/use-case слой.
