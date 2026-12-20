# Отчёт: план исправлений, раздел 3 (Тестирование)

Дата: 2026-12-20

## Что сделано

### 3.1 Unit-тесты
- `app/src/test/java/com/haligali/messenger/util/BotPreviewLoaderTest.java`
  - кэш по паре `userId:botName`;
  - TTL кэша 24 часа (границы);
  - rate limit 10 секунд (границы);
  - обработка кода 200 / 404 / 500;
  - лимит тела ответа 1 МБ (границы);
  - значения connect-timeout 5 с и read-timeout 15 с.
  Для этого в `BotPreviewLoader` добавлены чистые helper-методы
  (`cacheKey`, `isCacheFresh`, `isThrottled`, `isSuccessResponse`,
  `isWithinBodyLimit`); сам загрузчик использует их же.
- `app/src/test/java/com/haligali/messenger/data/ChatStoreTest.java`
  - стабильный ключ удалённого сообщения (`deletedContentKey`);
  - совпадение tombstone по id и по сигнатуре содержимого;
  - фильтрация списка чатов: комнаты комментариев скрыты;
  - тип комнаты по умолчанию и после `setType`.
  В `ChatStore` выделены чистые helper-методы `tombstoneMatches` и
  `isHiddenConversationPeer`; `isDeleted()` и `conversations()` используют их.
- `EntityLinksTest` и `SpaceLinkPreviewTest` уже были — проходят в общем прогоне.

### 3.4 Покрытие и CI
- В `app/build.gradle` включён `testCoverageEnabled true` для debug (Jacoco).
- В `app/build.gradle` включён `unitTests.returnDefaultValues = true`.
- В `.github/workflows/build-apk.yml` добавлен шаг `Run unit tests`
  (`./gradlew :app:testAliceDebugUnitTest`) перед сборкой APK.

## Что не сделано и почему

- **3.1.2** `markBanned` / `isBanned` / `updateRoomMeta` / `unmarkDeleted`:
  таких методов в `ChatStore` сейчас нет (бан хранится в `XmppManager`,
  откат удаления — через `DeletedChatsStore.forget`). Тесты на них добавить
  нельзя, пока методы не появятся (связано с разделом 4).
- **3.1.5** `MucManager`, `BotManager`, `RoomCatalogManager` ещё не выделены
  из `XmppManager` (раздел 2.1). Тестировать нечего.
- **3.2** Интеграционные тесты требуют живого сервера и события от комнат.
  В CI нет ejabberd, поэтому не запускаются.
- **3.3** Espresso-тесты требуют эмулятор/устройство. В CI эмулятора нет.

## Проверка
- Прогон unit-тестов выполняется в GitHub Actions на каждый пуш.
- Локально JDK/Android SDK нет, поэтому тесты запускаются только в CI.
