# TECH_DEBT: catch (Throwable ignored) inventory

Срез: 2026-12-21. Цель: инвентаризация для REMEDIATION_PLAN 11.1.1.

- Всего `catch (Throwable ignored)` в `app/src/main/java`: **728**
- Файлов с вхождениями: **105**

## Топ файлов по количеству

| Файл | Кол-во | Приоритет |
|---|---:|---|
| `app/src/main/java/com/haligali/messenger/XmppManager.java` | 132 | P0/P1 |
| `app/src/main/java/com/haligali/messenger/ui/ChatKitChatActivity.java` | 92 | P2 |
| `app/src/main/java/com/haligali/messenger/ui/MessageAdapter.java` | 74 | P2 |
| `app/src/main/java/com/haligali/messenger/ui/ChannelSettingsActivity.java` | 27 | P2 |
| `app/src/main/java/com/haligali/messenger/ui/ChannelCommentsActivity.java` | 25 | P2 |
| `app/src/main/java/com/haligali/messenger/ui/ChatsActivity.java` | 25 | P2 |
| `app/src/main/java/com/haligali/messenger/util/StickerStore.java` | 17 | P2 |
| `app/src/main/java/com/haligali/messenger/ui/WallActivity.java` | 13 | P2 |
| `app/src/main/java/com/haligali/messenger/util/ChannelInviteStore.java` | 12 | P2 |
| `app/src/main/java/com/haligali/messenger/util/ChannelRoles.java` | 12 | P2 |
| `app/src/main/java/com/haligali/messenger/ConnectionManager.java` | 11 | P0/P1 |
| `app/src/main/java/com/haligali/messenger/util/ChatFolders.java` | 10 | P2 |
| `app/src/main/java/com/haligali/messenger/MessageProcessor.java` | 9 | P2 |
| `app/src/main/java/com/haligali/messenger/call/CallManager.java` | 9 | P2 |
| `app/src/main/java/com/haligali/messenger/ui/RichText.java` | 9 | P2 |
| `app/src/main/java/com/haligali/messenger/ui/RoomMembersActivity.java` | 9 | P2 |
| `app/src/main/java/com/haligali/messenger/util/DiagLog.java` | 9 | P2 |
| `app/src/main/java/com/haligali/messenger/ui/CommunityActivity.java` | 8 | P2 |
| `app/src/main/java/com/haligali/messenger/ui/BotProfileActivity.java` | 7 | P0/P1 |
| `app/src/main/java/com/haligali/messenger/ui/BotsActivity.java` | 7 | P2 |

## Критические пути (первичная очередь 11.1.2/11.1.3)

Критерий: crypto/OMEMO, XMPP connect/send/sync, Room/Store, MUC/боты/каталог, файл/аватар/сеть.

| Файл | Строка | Фрагмент |
|---|---:|---|
| `app/src/main/java/com/haligali/messenger/BotManager.java` | 95 | `} catch (Throwable ignored) {}` |
| `app/src/main/java/com/haligali/messenger/ConnectionManager.java` | 195 | `} catch (Throwable ignored) {}` |
| `app/src/main/java/com/haligali/messenger/ConnectionManager.java` | 340 | `} catch (Throwable ignored) {}` |
| `app/src/main/java/com/haligali/messenger/ConnectionManager.java` | 344 | `} catch (Throwable ignored) {}` |
| `app/src/main/java/com/haligali/messenger/ConnectionManager.java` | 426 | `} catch (Throwable ignored) {}` |
| `app/src/main/java/com/haligali/messenger/ConnectionManager.java` | 520 | `} catch (Throwable ignored) {}` |
| `app/src/main/java/com/haligali/messenger/ConnectionManager.java` | 532 | `try { old.disconnect(); } catch (Throwable ignored) {}` |
| `app/src/main/java/com/haligali/messenger/ConnectionManager.java` | 557 | `try { old.disconnect(); } catch (Throwable ignored) {}` |
| `app/src/main/java/com/haligali/messenger/ConnectionManager.java` | 580 | `} catch (Throwable ignored) {}` |
| `app/src/main/java/com/haligali/messenger/ConnectionManager.java` | 631 | `try { t.disconnect(); } catch (Throwable ignored) {}` |
| `app/src/main/java/com/haligali/messenger/ConnectionManager.java` | 732 | `try { t.disconnect(); } catch (Throwable ignored) {}` |
| `app/src/main/java/com/haligali/messenger/ConnectionManager.java` | 882 | `} catch (Throwable ignored) {}` |
| `app/src/main/java/com/haligali/messenger/MucManager.java` | 122 | `} catch (Throwable ignored) {` |
| `app/src/main/java/com/haligali/messenger/MucManager.java` | 130 | `} catch (Throwable ignored) {` |
| `app/src/main/java/com/haligali/messenger/MucManager.java` | 623 | `} catch (Throwable ignored) {` |
| `app/src/main/java/com/haligali/messenger/MucManager.java` | 642 | `} catch (Throwable ignored) {` |
| `app/src/main/java/com/haligali/messenger/MucManager.java` | 658 | `} catch (Throwable ignored) {` |
| `app/src/main/java/com/haligali/messenger/MucManager.java` | 673 | `} catch (Throwable ignored) {` |
| `app/src/main/java/com/haligali/messenger/XmppManager.java` | 178 | `void safe(Run r) { try { r.run(); } catch (Throwable ignored) {} }` |
| `app/src/main/java/com/haligali/messenger/XmppManager.java` | 374 | `try { invitedKind = ctx == null ? "" : com.haligali.messenger.util.ChannelInviteStore.kind(ctx, room); } catch (Throwable ignored) {}` |
| `app/src/main/java/com/haligali/messenger/XmppManager.java` | 466 | `} catch (Throwable ignored) {` |
| `app/src/main/java/com/haligali/messenger/XmppManager.java` | 509 | `try { name = com.haligali.messenger.data.ChatStore.titleFor(roomJid); } catch (Throwable ignored) {}` |
| `app/src/main/java/com/haligali/messenger/XmppManager.java` | 607 | `try { joinChannel(room); } catch (Throwable ignored) {}` |
| `app/src/main/java/com/haligali/messenger/XmppManager.java` | 627 | `} catch (Throwable ignored) {}` |
| `app/src/main/java/com/haligali/messenger/XmppManager.java` | 670 | `} catch (Throwable ignored) {}` |
| `app/src/main/java/com/haligali/messenger/XmppManager.java` | 726 | `try { setChannelCommentsEnabled(roomJid, true); } catch (Throwable ignored) {}` |
| `app/src/main/java/com/haligali/messenger/XmppManager.java` | 748 | `} catch (Throwable ignored) {}` |
| `app/src/main/java/com/haligali/messenger/XmppManager.java` | 803 | `} catch (Throwable ignored) {}` |
| `app/src/main/java/com/haligali/messenger/XmppManager.java` | 815 | `} catch (Throwable ignored) {}` |
| `app/src/main/java/com/haligali/messenger/XmppManager.java` | 816 | `try { if (isRoomMember(ch.jid)) ch.subscribed = true; } catch (Throwable ignored) {}` |
| `app/src/main/java/com/haligali/messenger/XmppManager.java` | 818 | `} catch (Throwable ignored) {}` |
| `app/src/main/java/com/haligali/messenger/XmppManager.java` | 862 | `try { ch.subscribed = isRoomMember(c.peer); } catch (Throwable ignored) { ch.subscribed = false; }` |
| `app/src/main/java/com/haligali/messenger/XmppManager.java` | 868 | `} catch (Throwable ignored) {}` |
| `app/src/main/java/com/haligali/messenger/XmppManager.java` | 886 | `try { ch.subscribed = isRoomMember(newsJid); } catch (Throwable ignored) { ch.subscribed = false; }` |
| `app/src/main/java/com/haligali/messenger/XmppManager.java` | 891 | `} catch (Throwable ignored) {}` |
| `app/src/main/java/com/haligali/messenger/XmppManager.java` | 1018 | `try { mb.addExtension(new org.jivesoftware.smack.packet.StandardExtensionElement("silent", "urn:haligali:channel:0")); } catch (Throwable ig` |
| `app/src/main/java/com/haligali/messenger/XmppManager.java` | 1119 | `} catch (Throwable ignored) {}` |
| `app/src/main/java/com/haligali/messenger/XmppManager.java` | 1130 | `} catch (Throwable ignored) {}` |
| `app/src/main/java/com/haligali/messenger/XmppManager.java` | 1138 | `try { deleteMessageForAll(roomJid, msgId); } catch (Throwable ignored) {}` |
| `app/src/main/java/com/haligali/messenger/XmppManager.java` | 1182 | `} catch (Throwable ignored) {}` |
| `app/src/main/java/com/haligali/messenger/XmppManager.java` | 1210 | `} catch (Throwable ignored) {}` |
| `app/src/main/java/com/haligali/messenger/XmppManager.java` | 1228 | `} catch (Throwable ignored) {}` |
| `app/src/main/java/com/haligali/messenger/XmppManager.java` | 1269 | `} catch (Throwable ignored) {}` |
| `app/src/main/java/com/haligali/messenger/XmppManager.java` | 1282 | `try { out.occupants = Integer.parseInt(o.trim()); } catch (Throwable ignored) {}` |
| `app/src/main/java/com/haligali/messenger/XmppManager.java` | 1285 | `} catch (Throwable ignored) {}` |
| `app/src/main/java/com/haligali/messenger/XmppManager.java` | 1299 | `} catch (Throwable ignored) { return null; }` |
| `app/src/main/java/com/haligali/messenger/XmppManager.java` | 1318 | `} catch (Throwable ignored) {}` |
| `app/src/main/java/com/haligali/messenger/XmppManager.java` | 1367 | `try { com.haligali.messenger.util.ChannelSettings.setMember(ctx, room, false); } catch (Throwable ignored) {}` |
| `app/src/main/java/com/haligali/messenger/XmppManager.java` | 1622 | `} catch (Throwable ignored) {}` |
| `app/src/main/java/com/haligali/messenger/XmppManager.java` | 1630 | `} catch (Throwable ignored) {}` |
| `app/src/main/java/com/haligali/messenger/XmppManager.java` | 1715 | `} catch (Throwable ignored) {}` |
| `app/src/main/java/com/haligali/messenger/XmppManager.java` | 1809 | `} catch (Throwable ignored) {` |
| `app/src/main/java/com/haligali/messenger/XmppManager.java` | 1831 | `} catch (Throwable ignored) {}` |
| `app/src/main/java/com/haligali/messenger/XmppManager.java` | 1879 | `} catch (Throwable ignored) {}` |
| `app/src/main/java/com/haligali/messenger/XmppManager.java` | 1882 | `} catch (Throwable ignored) {}` |
| `app/src/main/java/com/haligali/messenger/XmppManager.java` | 1905 | `} catch (Throwable ignored) {}` |
| `app/src/main/java/com/haligali/messenger/XmppManager.java` | 1914 | `try { return joinChannel(discussionJid); } catch (Throwable ignored) { return false; }` |
| `app/src/main/java/com/haligali/messenger/XmppManager.java` | 1943 | `try { ChatStore.setType(roomJid, ChatStore.typeOf(roomJid)); } catch (Throwable ignored) {}` |
| `app/src/main/java/com/haligali/messenger/XmppManager.java` | 1983 | `} catch (Throwable ignored) {}` |
| `app/src/main/java/com/haligali/messenger/XmppManager.java` | 2076 | `} catch (Throwable ignored) {}` |
| `app/src/main/java/com/haligali/messenger/XmppManager.java` | 2086 | `} catch (Throwable ignored) {}` |
| `app/src/main/java/com/haligali/messenger/XmppManager.java` | 2101 | `} catch (Throwable ignored) {}` |
| `app/src/main/java/com/haligali/messenger/XmppManager.java` | 2141 | `try { conn.setReplyTimeout(Math.max(oldTimeout, 20000L)); } catch (Throwable ignored) {}` |
| `app/src/main/java/com/haligali/messenger/XmppManager.java` | 2147 | `try { conn.setReplyTimeout(oldTimeout); } catch (Throwable ignored) {}` |
| `app/src/main/java/com/haligali/messenger/XmppManager.java` | 2264 | `try { sid = r.getId(); } catch (Throwable ignored) {}` |
| `app/src/main/java/com/haligali/messenger/XmppManager.java` | 2288 | `} catch (Throwable ignored) {` |
| `app/src/main/java/com/haligali/messenger/XmppManager.java` | 2303 | `try { handleIncoming(msg, ids.get(idx), ts, archived, tsKnown[idx], newestKnown > 0L, true); } catch (Throwable ignored) {}` |
| `app/src/main/java/com/haligali/messenger/XmppManager.java` | 2377 | `try { c.setReplyTimeout(Math.max(oldTimeout, 20000L)); } catch (Throwable ignored) {}` |
| `app/src/main/java/com/haligali/messenger/XmppManager.java` | 2383 | `try { c.setReplyTimeout(oldTimeout); } catch (Throwable ignored) {}` |
| `app/src/main/java/com/haligali/messenger/XmppManager.java` | 2496 | `} catch (Throwable ignored) {}` |
| `app/src/main/java/com/haligali/messenger/XmppManager.java` | 2753 | `try { invitedKind = com.haligali.messenger.util.ChannelInviteStore.kind(appCtx, c.peer); } catch (Throwable ignored) {}` |
| `app/src/main/java/com/haligali/messenger/XmppManager.java` | 2794 | `try { invitedKind = com.haligali.messenger.util.ChannelInviteStore.kind(appCtx, c.peer); } catch (Throwable ignored) {}` |
| `app/src/main/java/com/haligali/messenger/XmppManager.java` | 2897 | `try { if (isPublicModeratedRoom(roomJid)) reclassify = true; } catch (Throwable ignored) {}` |
| `app/src/main/java/com/haligali/messenger/XmppManager.java` | 2911 | `} catch (Throwable ignored) {}` |
| `app/src/main/java/com/haligali/messenger/XmppManager.java` | 2919 | `} catch (Throwable ignored) {}` |
| `app/src/main/java/com/haligali/messenger/XmppManager.java` | 2925 | `} catch (Throwable ignored) {}` |
| `app/src/main/java/com/haligali/messenger/XmppManager.java` | 2933 | `} catch (Throwable ignored) {}` |
| `app/src/main/java/com/haligali/messenger/XmppManager.java` | 2948 | `try { if (isPublicModeratedRoom(roomJid)) moderated = Boolean.TRUE; } catch (Throwable ignored) {}` |
| `app/src/main/java/com/haligali/messenger/XmppManager.java` | 2994 | `} catch (Throwable ignored) {}` |
| `app/src/main/java/com/haligali/messenger/XmppManager.java` | 3021 | `} catch (Throwable ignored) {}` |

## План обработки

- [ ] P0: `XmppManager`, `XmppConnectionManager`, OMEMO/crypto, send/sync/reconnect пути — заменить на типизированные исключения + `DiagLog` + `Metrics`.
- [ ] P0: `ChatStore`/`MessageDb`/Room stores — `SQLiteException`/`IllegalStateException`, не глушить запись.
- [ ] P1: `MucManager`, `BotManager`, `RoomCatalogManager`, file/avatar/upload/download — типизированные ошибки, user-safe fallback.
- [ ] P2: UI/адаптеры/вспомогательные экраны — постепенная очистка, после стабилизации критических путей.
- [x] P0 gate: CI ratchet на новые ignored Throwable (`scripts/check_ignored_throwables.py`).
