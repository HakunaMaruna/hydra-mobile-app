# DI strategy (P1-05) — переход без big-bang

Дата: 2026-12-21

## Текущее состояние
- `XmppManager` — singleton (`XmppManager.get(ctx)`), создаёт внутри `MucManager/BotManager/RoomCatalogManager/MessageProcessor/ConnectionManager`.
- UI (Activities) получает зависимости напрямую через singleton/статические вызовы.
- Hilt не подключён.

## Цель
Постепенно перейти к DI через конструктор, не ломая поведение и не переписывая все экраны сразу.

## Стратегия (по шагам)

### Шаг 1 (сделано в P1-03): seam-интерфейс
- `XmppClient` — узкий интерфейс.
- `XmppManagerClientAdapter` — адаптер поверх существующего `XmppManager`.
- Новый Kotlin-код зависит от `XmppClient`, а не от singleton.

### Шаг 2: ручной composition root (без Hilt)
- Добавить `AppContainer`/`ServiceLocator` с ленивой инициализацией (только для новых компонентов).
- Не переносить старые Activity массово.

### Шаг 3: Hilt (только после подтверждения)
- Подключить Hilt plugin/deps в отдельном PR.
- Модуль `XmppModule`: предоставляет `XmppManager`/`XmppClient` как `@Singleton`.
- Мигрировать по одному экрану/фиче (не все сразу).

### Шаг 4: ViewModel/UseCase
- Новый код экранов получает use-case через DI.
- Smack/XMPP типы не выходят за data/xmpp слой.

## Правила
- Не менять поведение XMPP/reconnect/listener order при внедрении DI.
- Один PR = один шаг (интерфейс/адаптер/модуль/экран).
- Перед Hilt-масштабированием — отдельное подтверждение (см. REFACTORING_PLAN).
