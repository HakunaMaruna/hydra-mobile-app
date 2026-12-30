package com.haligali.messenger.data;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.haligali.messenger.db.AppDatabase;
import com.haligali.messenger.db.ConversationEntity;
import com.haligali.messenger.db.MessageEntity;
import com.haligali.messenger.model.ChatType;
import com.haligali.messenger.model.Conversation;
import com.haligali.messenger.model.Msg;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/** Conversation store backed by Room (with one-time import from legacy SharedPreferences JSON). */
public final class ChatStore {

    /** @deprecated use {@link ChatStoreFlows#observe(Runnable)} (2.2.3). */
    @Deprecated
    public interface StoreListener { void onStoreChanged(); }

    private static final Map<String, List<Msg>> threads = new HashMap<>();
    private static final Map<String, String> titles = new HashMap<>();
    private static final Map<String, com.haligali.messenger.model.ChatType> types = new HashMap<>();
    private static final Map<String, Integer> unread = new HashMap<>();
    private static final Map<String, Integer> mentions = new HashMap<>();
    private static final Map<String, Long> typingUntil = new HashMap<>();
    /** Message ids whose server timestamp was already adopted (stop flip-flopping). */
    private static final java.util.Set<String> reconciledIds = new java.util.HashSet<>();
    private static final List<StoreListener> listeners = new ArrayList<>();
    private static String activePeer = null;
    private static String ownLocal = null; // for @mention detection
    public static final String STATUS_ONLINE = "online";
    public static final String STATUS_OFFLINE = "offline";
    public static final String STATUS_AWAY = "away";
    private static final Map<String, String> statuses = new HashMap<>();
    /** User-authored XMPP presence status text (e.g. «на связи»), per bare JID. */
    private static final Map<String, String> customStatuses = new HashMap<>();
    private static Context appCtx = null;
    private static boolean loaded = false;
    /** True while the first read from Room runs on its own thread. */
    private static boolean loading = false;
    private static int loadAttempts = 0;
    /** Listener calls are posted here when a background thread changed the store. */
    private static final android.os.Handler mainHandler =
            new android.os.Handler(android.os.Looper.getMainLooper());
    private static final String PREF = "chat_store";
    private static final String KEY = "data_v1";

    // MAM backfill inserts many messages at once. While a batch is open, sorting
    // and Room writes are deferred so the sync does one sort and one transaction
    // per thread instead of one per message.
    private static int batchDepth = 0;
    private static boolean batchNotify = false;
    private static final java.util.Set<String> batchSortPeers = new java.util.HashSet<>();
    private static final List<MessageEntity> batchInserts = new ArrayList<>();

    private ChatStore() {}

    public static synchronized void init(@Nullable Context ctx) {
        if (ctx != null) appCtx = ctx.getApplicationContext();
        if (!loaded && !loading && appCtx != null) startLoad();
    }

    /** @deprecated use {@link ChatStoreFlows#observe(Runnable)} (2.2.3). */
    @Deprecated
    public static synchronized void add(@NonNull StoreListener l) { if (!listeners.contains(l)) listeners.add(l); }
    /** @deprecated use the AutoCloseable returned by {@link ChatStoreFlows#observe(Runnable)} (2.2.3). */
    @Deprecated
    public static synchronized void remove(@Nullable StoreListener l) { listeners.remove(l); }

    /** Open a batch so many {@link #addMessage(Msg)} calls sort and notify only once. */
    public static synchronized void beginBatch() {
        batchDepth++;
    }

    /** True while a backfill batch is open: per-message UI events must be held back. */
    public static synchronized boolean isBatching() { return batchDepth > 0; }

    /** Close a batch: sort touched threads, flush Room inserts, notify the UI once. */
    public static synchronized void endBatch() {
        if (batchDepth <= 0) return;
        batchDepth--;
        if (batchDepth > 0) return;
        boolean changed = batchNotify || !batchSortPeers.isEmpty() || !batchInserts.isEmpty();
        for (String peer : batchSortPeers) {
            List<Msg> list = threads.get(peer);
            if (list != null) MsgOrder.sort(list);
            upsertConversationFor(peer);
        }
        batchSortPeers.clear();
        if (!batchInserts.isEmpty()) {
            List<MessageEntity> batch = new ArrayList<>(batchInserts);
            batchInserts.clear();
            if (appCtx != null) {
                final Context ctx = appCtx;
                dbExecute("batch insert", () -> {
                    try {
                        AppDatabase.get(ctx).messages().insertAll(batch);
                    } catch (Throwable t) {
                        com.haligali.messenger.util.DiagLog.w("STORE", "batch insertAll failed, falling back to singles: " + t);
                        // Fall back to single inserts rather than losing the batch.
                        for (MessageEntity e : batch) {
                            try { AppDatabase.get(ctx).messages().insert(e); } catch (Throwable ex) { persistFailed("batch insert", e == null ? null : e.id, ex); }
                        }
                    }
                });
            }
        }
        if (changed) {
            batchNotify = false;
            notifyChanged();
        }
    }

    private static final java.util.concurrent.ScheduledExecutorService persistExecutor =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "chatstore-persist");
                t.setDaemon(true);
                return t;
            });
    private static final java.util.concurrent.atomic.AtomicLong persistAt = new java.util.concurrent.atomic.AtomicLong(0);
    /** Bumped on account reset so queued Room work from the previous user is ignored. */
    private static final java.util.concurrent.atomic.AtomicLong generation =
            new java.util.concurrent.atomic.AtomicLong(0);

    /**
     * Room is synchronous by contract, and this app deliberately keeps the
     * in-memory store available to the UI immediately. Every Room write/query
     * therefore runs either on the dedicated single-thread DB executor (when
     * called from the main thread) or inline on an already-background caller.
     * This is the 2.4.1 invariant that lets AppDatabase reject main-thread
     * queries instead of silently blocking the UI.
     */
    private static boolean isMainThread() {
        android.os.Looper main = android.os.Looper.getMainLooper();
        return main != null && android.os.Looper.myLooper() == main;
    }

    private static void dbExecute(@NonNull String op, @NonNull Runnable task) {
        final long gen = generation.get();
        Runnable guarded = () -> {
            if (generation.get() != gen) return;
            try {
                task.run();
            } catch (Throwable t) {
                persistFailed(op, null, t);
            }
        };
        if (!isMainThread()) {
            guarded.run();
            return;
        }
        try {
            persistExecutor.execute(guarded);
        } catch (Throwable t) {
            // Executor rejected the task (shutdown/saturation). Never fall back
            // to running Room on the main thread.
            com.haligali.messenger.util.DiagLog.w("STORE", "db task rejected op=" + op + ": " + t);
        }
    }

    /** Redraw after poll votes change (votes live in PollStore, not in messages). */
    public static synchronized void notifyPollChanged() { notifyChanged(); }

    /** Notify all StoreListeners that the store changed (used by XMPP room events). */
    public static synchronized void notifyListeners() { notifyChanged(); }

    private static void notifyChanged() {
        // Reactive StateFlow consumers (2.2.3): refresh the chat-list snapshot
        // and bump the change version before notifying legacy listeners.
        try {
            ChatStoreFlows.setConversations(ConversationCache.build(appCtx, threads, titles, types, ownLocal));
            ChatStoreFlows.onChanged();
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("STORE", "flow publish failed: " + t);
        }
        // UI listeners first (immediate), persistence debounced in background.
        // The first load runs off the main thread, so a listener call from
        // there is posted to the main thread instead of touching views from
        // the loader.
        List<StoreListener> copy;
        synchronized (ChatStore.class) { copy = new ArrayList<>(listeners); }
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            for (StoreListener l : copy) l.onStoreChanged();
        } else if (!copy.isEmpty()) {
            mainHandler.post(() -> {
                for (StoreListener l : copy) l.onStoreChanged();
            });
        }
        persistSoon();
    }

    /** Schedule the full background persist, coalescing bursts of changes. */
    private static void persistSoon() {
        long at = System.currentTimeMillis();
        final long gen = generation.get();
        persistAt.set(at);
        try {
            persistExecutor.schedule(() -> {
                if (generation.get() == gen && persistAt.get() == at) persistAll();
            }, 400, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (Throwable t) {
            // The executor is shut down or saturated; use a one-off background
            // thread so a change is never dropped and Room is never touched
            // from the main thread.
            com.haligali.messenger.util.DiagLog.w("STORE", "persist scheduling failed, persisting in fallback thread: " + t);
            Thread fallback = new Thread(() -> {
                if (generation.get() == gen) persistAll();
            }, "chatstore-persist-fallback");
            fallback.setDaemon(true);
            fallback.start();
        }
    }

    /** @return true if the message was new, false if it was already stored (duplicate). */
    public static synchronized boolean addMessage(@Nullable Msg m) {
        init(appCtx);
        if (isDeleted(m)) {
            com.haligali.messenger.util.DiagLog.i("STORE", "skip deleted msg id=" + (m == null ? null : m.id));
            return false;
        }
        if (m == null) return false;
        // Серверные lifecycle-события комнат (events@host) — не сообщения чата:
        // не даём им попасть в память/ленту/превью даже при live-доставке.
        if (m.peer != null && isEventsPeer(m.peer)) {
            com.haligali.messenger.util.DiagLog.i("STORE", "skip events-peer msg id=" + m.id);
            return false;
        }
        if (m.peer != null && appCtx != null
                && com.haligali.messenger.util.DeletedChatsStore.isDeleted(appCtx, m.peer)) {
            // Live incoming messages resurrect the chat in handleIncoming
            // before reaching here; anything still filtered here is an
            // archive replay for a deleted chat. Log it (ids only) so a
            // silent drop is diagnosable from the exported log.
            com.haligali.messenger.util.DiagLog.i("STORE", "skip deleted-peer msg peer=" + m.peer + " id=" + m.id);
            return false;
        }
        // Keep clear-history barrier for replay/history, but never hide a freshly sent
        // outgoing message (clock skew / future marker would otherwise swallow it).
        boolean freshOutgoing = m.outgoing && !m.archived;
        if (!freshOutgoing && m.peer != null && appCtx != null
                && com.haligali.messenger.util.ClearedStore.isCleared(appCtx, m.peer, m.timestamp)) {
            com.haligali.messenger.util.DiagLog.i("STORE", "skip pre-clear msg id=" + m.id + " peer=" + m.peer);
            return false;
        }
        List<Msg> list = threads.get(m.peer);
        if (list == null) { list = new ArrayList<>(); threads.put(m.peer, list); }
        if (m.id != null) {
            for (Msg e : list) {
                if (m.id.equals(e.id)) {
                    boolean ePlaceholder = e.text != null && (e.text.startsWith("\u26a0\ufe0f") || e.text.contains("conversations.im/omemo"));
                    boolean mPlaceholder = m.text != null && (m.text.startsWith("\u26a0\ufe0f") || m.text.contains("conversations.im/omemo"));
                    if (ePlaceholder && !mPlaceholder) {
                        // Stored earlier as "no key yet"/decrypt-failed placeholder:
                        // replace it with the real text now that decryption worked.
                        com.haligali.messenger.util.DiagLog.i("STORE", "replace placeholder id=" + m.id + " peer=" + m.peer);
                        e.text = m.text;
                        e.encrypted = m.encrypted;
                        adoptServerTimestamp(list, e, m);
                        if (appCtx != null) {
                            final Context ctx = appCtx;
                            final MessageEntity entity = toEntity(e);
                            dbExecute("placeholder upsert", () -> {
                                try { AppDatabase.get(ctx).messages().upsert(entity); } catch (Throwable t) { persistFailed("placeholder upsert", entity.id, t); }
                            });
                        }
                        upsertConversationFor(m.peer);
                        notifyChanged();
                        return true;
                    }
                    com.haligali.messenger.util.DiagLog.i("STORE", "skip duplicate id=" + m.id + " peer=" + m.peer);
                    adoptServerTimestamp(list, e, m);
                    return false;
                }
            }
        }
        // Fingerprint dedupe across live/MAM/carbon copies that lost their
        // stanza id. Two messages carrying DIFFERENT stable ids are always
        // distinct sends, even with identical text in the same 2s bucket:
        // collapsing those silently ate real repeated messages ("ok", "da")
        // and showed up as "message never arrived".
        String fp = MessageKey.fingerprint(m);
        for (Msg e : list) {
            if (m.id != null && !m.id.isEmpty() && e.id != null && !e.id.isEmpty()
                    && !m.id.equals(e.id)) continue;
            if (fp.equals(MessageKey.fingerprint(e))) {
                com.haligali.messenger.util.DiagLog.i("STORE", "skip duplicate fp peer=" + m.peer + " id=" + m.id);
                return false;
            }
        }
        // Extra guard for archived/live copies that carry no stable stanza id,
        // or when live delivery and MAM use different IDs/timestamps for the same message.
        for (Msg e : list) {
            if (e.outgoing != m.outgoing) continue;
            long dt = Math.abs(e.timestamp - m.timestamp);
            boolean sameText = (m.text != null && !m.text.isEmpty() && m.text.equals(e.text));
            boolean sameMedia = (m.mediaUrl != null && !m.mediaUrl.isEmpty() && m.mediaUrl.equals(e.mediaUrl));
            boolean differentReply = m.replyToId != null && e.replyToId != null
                    && !m.replyToId.equals(e.replyToId);
            // Media messages must never be deduped by their label: every uncaptioned
            // photo is "📷 Фото" (and every voice note "🎤 Голосовое сообщение"), so a
            // text match would silently drop every new attachment for 24 hours.
            // Media duplicates are caught by stanza id above or by the URL below.
            boolean mediaMessage = m.hasMedia() || e.hasMedia();
            // MAM archive stamp and live receive stamp can differ (clock skew / delayed sync).
            // Keep the window tight so real repeated messages ("ok", "да", etc.) are not dropped.
            // The text fallback NEVER applies when both copies carry different
            // stable stanza ids: those are two separate sends by definition.
            boolean idsDiffer = m.id != null && !m.id.isEmpty()
                    && e.id != null && !e.id.isEmpty() && !m.id.equals(e.id);
            if (!mediaMessage && !idsDiffer && sameText && !differentReply && dt < 5 * 60 * 1000L) {
                com.haligali.messenger.util.DiagLog.i("STORE", "skip duplicate text peer=" + m.peer
                        + " outgoing=" + m.outgoing + " dt=" + dt);
                // Keep the richer/non-archived copy's metadata.
                if (e.archived && !m.archived) e.archived = false;
                if ((e.id == null || e.id.isEmpty()) && m.id != null) e.id = m.id;
                adoptServerTimestamp(list, e, m);
                return false;
            }
            // Media: the same uploaded URL is a duplicate only while at least one
            // copy has no stanza id. Two different ids mean two separate sends
            // (a forward/repost of the same file), and collapsing them ate real
            // history: users saw an old photo disappear after re-sending it.
            if (sameMedia && !differentReply && !idsDiffer) {
                com.haligali.messenger.util.DiagLog.i("STORE", "skip duplicate media peer=" + m.peer
                        + " outgoing=" + m.outgoing);
                if (e.archived && !m.archived) e.archived = false;
                if ((e.id == null || e.id.isEmpty()) && m.id != null) e.id = m.id;
                adoptServerTimestamp(list, e, m);
                return false;
            }
        }
        com.haligali.messenger.util.DiagLog.i("STORE", "add peer=" + m.peer + " outgoing=" + m.outgoing
                + " ts=" + m.timestamp + " id=" + m.id + " len=" + (m.text == null ? 0 : m.text.length()));
        if (!m.outgoing && !m.archived && (activePeer == null || !activePeer.equals(m.peer))) {
            unread.put(m.peer, unreadCount(m.peer) + 1);
            if (isMention(m.text)) mentions.put(m.peer, mentionCount(m.peer) + 1);
        }
        if (batchDepth > 0) {
            // Batched import: keep arrival order for now; endBatch() sorts once.
            list.add(m);
            batchSortPeers.add(m.peer);
            batchNotify = true;
            if (appCtx != null) batchInserts.add(toEntity(m));
        } else {
            // Live messages and MAM backfill arrive in arbitrary order: keep the
            // thread strictly chronological so a freshly sent message never appears
            // before older history that is loaded a moment later.
            MsgOrder.insertSorted(list, m);
            upsertConversationFor(m.peer);
            dbInsert(m);
            notifyChanged();
        }
        return true;
    }

    /**
     * The live/local copy of a message is stamped with the device clock, which may
     * differ from the server clock. When a MAM/offline copy with an authoritative
     * server timestamp arrives for an already stored message, adopt it so the thread
     * does not show old messages next to new ones.
     */
    private static void adoptServerTimestamp(List<Msg> list, Msg existing, Msg incoming) {
        if (existing == null || incoming == null) return;
        if (!incoming.authoritativeTimestamp || incoming.timestamp <= 0L) return;
        if (Math.abs(existing.timestamp - incoming.timestamp) < 2000L) return;
        // The archive can hold several copies of one message with slightly
        // different stamps. Adopting them on every sync flipped the timestamp
        // back and forth and re-sorted the thread endlessly, so correct each
        // message only once per session.
        if (!reconciledIds.add(existing.id)) return;
        com.haligali.messenger.util.DiagLog.i("STORE", "timestamp fix id=" + existing.id
                + " peer=" + existing.peer + " " + existing.timestamp + " -> " + incoming.timestamp);
        existing.timestamp = incoming.timestamp;
        // Same comparator as every other insert path: a bare timestamp sort has no
        // deterministic tie-breaker, so equal stamps reshuffled the thread on each sync.
        MsgOrder.sort(list);
        if (appCtx != null) {
            final Context ctx = appCtx;
            final MessageEntity entity = toEntity(existing);
            dbExecute("timestamp upsert", () -> {
                try { AppDatabase.get(ctx).messages().upsert(entity); } catch (Throwable t) { persistFailed("timestamp upsert", entity.id, t); }
            });
        }
        upsertConversationFor(existing.peer);
        notifyChanged();
    }

    /**
     * Adopt an authoritative server timestamp for an already stored message.
     * Used when MAM re-reads the archive tail and hits a message that was stored
     * earlier from live delivery or a local send.
     *
     * @return true when the stored timestamp was corrected.
     */
    public static synchronized boolean reconcileTimestamp(@Nullable String peer, @Nullable String msgId, long ts) {
        if (peer == null || msgId == null || ts <= 0L) return false;
        if (!reconciledIds.add(msgId)) return false; // already corrected this session
        List<Msg> list = threads.get(peer);
        if (list == null) { reconciledIds.remove(msgId); return false; }
        for (Msg m : list) {
            if (!msgId.equals(m.id)) continue;
            if (Math.abs(m.timestamp - ts) < 2000L) { reconciledIds.remove(msgId); return false; }
            com.haligali.messenger.util.DiagLog.i("STORE", "timestamp fix id=" + msgId
                    + " peer=" + peer + " " + m.timestamp + " -> " + ts);
            m.timestamp = ts;
            MsgOrder.sort(list);
            if (appCtx != null) {
                final Context ctx = appCtx;
                final MessageEntity entity = toEntity(m);
                dbExecute("timestamp upsert", () -> {
                    try { AppDatabase.get(ctx).messages().upsert(entity); } catch (Throwable t) { persistFailed("timestamp upsert", entity.id, t); }
                });
            }
            upsertConversationFor(peer);
            notifyChanged();
            return true;
        }
        reconciledIds.remove(msgId); // not loaded yet: allow a later attempt
        return false;
    }

    public static synchronized void setOwnLocal(@Nullable String local) {
        ownLocal = local == null ? null : local.toLowerCase();
        // Purge any accidental "chat with myself" thread left from older builds.
        if (ownLocal != null && !ownLocal.isEmpty()) {
            java.util.ArrayList<String> toRemove = new java.util.ArrayList<>();
            for (String peer : threads.keySet()) {
                if (peer == null) continue;
                // MUC channels (room JIDs on the conference service) share the
                // localpart with the user but must not be purged as self-chat.
                if (peer.toLowerCase().contains("conference")) continue;
                String p = peer.toLowerCase();
                int at = p.indexOf('@');
                String pl = at >= 0 ? p.substring(0, at) : p;
                if (ownLocal.equals(pl)) toRemove.add(peer);
            }
            for (String peer : toRemove) {
                threads.remove(peer); titles.remove(peer); types.remove(peer);
                unread.remove(peer); mentions.remove(peer); statuses.remove(peer);
                if (appCtx != null) {
                    final Context ctx = appCtx;
                    final String p = peer;
                    dbExecute("purge-self", () -> {
                        try { AppDatabase.get(ctx).messages().deleteByPeer(p); } catch (Throwable t) { persistFailed("purge-self messages", p, t); }
                        try { AppDatabase.get(ctx).conversations().deleteByPeer(p); } catch (Throwable t) { persistFailed("purge-self conversation", p, t); }
                    });
                }
            }
            if (!toRemove.isEmpty()) notifyChanged();
        }
    }

    private static boolean isMention(String text) {
        if (text == null || ownLocal == null || ownLocal.isEmpty()) return false;
        // Word-boundary match: "@alice" inside "@alice2" or an email must not count.
        String t = text.toLowerCase(java.util.Locale.ROOT);
        String needle = "@" + ownLocal.toLowerCase(java.util.Locale.ROOT);
        int i = t.indexOf(needle);
        while (i >= 0) {
            int after = i + needle.length();
            boolean badBefore = i > 0 && isUsernameChar(t.charAt(i - 1));
            boolean badAfter = after < t.length() && isUsernameChar(t.charAt(after));
            if (!badBefore && !badAfter) return true;
            i = t.indexOf(needle, i + 1);
        }
        return false;
    }

    private static boolean isUsernameChar(char c) {
        return (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_';
    }

    // Opening a chat must not block the UI: persistAll() walks every thread
    // and upserts every conversation row, which was noticeable on large
    // databases. The debounced background persist still runs 400 ms later.
    public static synchronized void setActivePeer(@Nullable String peer) { activePeer = peer; if (peer != null) { unread.put(peer, 0); mentions.put(peer, 0); upsertConversationFor(peer); persistSoon(); } }
    public static synchronized void clearActivePeer(@Nullable String peer) { if (peer != null && peer.equals(activePeer)) activePeer = null; }
    @Nullable public static synchronized String getActivePeer() { return activePeer; }

    @Nullable public static synchronized String lastIncomingMessageId(@NonNull String peer) {
        init(appCtx);
        List<Msg> list = threads.get(peer);
        if (list == null) return null;
        for (int i = list.size() - 1; i >= 0; i--) {
            Msg m = list.get(i);
            if (m != null && !m.outgoing && m.id != null && !m.id.isEmpty()) return m.id;
        }
        return null;
    }

    @NonNull public static synchronized List<Msg> failedOutgoingTextMessages() {
        init(appCtx);
        List<Msg> out = new ArrayList<>();
        for (List<Msg> list : threads.values()) {
            for (Msg m : list) {
                if (m != null && m.outgoing && m.status < 0 && m.status != Msg.STATUS_QUEUED
                        && (m.mediaKind == null || m.mediaKind.isEmpty())
                        && m.text != null && !m.text.isEmpty() && !m.text.startsWith("HGMEDIA1:")) {
                    out.add(m);
                }
            }
        }
        return out;
    }

    @NonNull public static synchronized List<Msg> pendingOutgoingTextMessages() {
        init(appCtx);
        List<Msg> out = new ArrayList<>();
        long cutoff = System.currentTimeMillis() - 30_000L;
        for (List<Msg> list : threads.values()) {
            for (Msg m : list) {
                // Queued messages (never sent) are retried at once; a plain
                // status 0 may already be on the server, so it waits for the cutoff.
                if (m != null && m.outgoing && (m.status == 0 || m.status == Msg.STATUS_QUEUED)
                        && (m.mediaKind == null || m.mediaKind.isEmpty())
                        && m.text != null && !m.text.isEmpty()
                        && !m.text.startsWith("HGMEDIA1:")
                        && (m.status == Msg.STATUS_QUEUED || m.timestamp < cutoff)) {
                    out.add(m);
                }
            }
        }
        return out;
    }

    /** Queued (never sent) text messages for groups and channels. */
    @NonNull public static synchronized List<Msg> pendingOutgoingRoomTextMessages() {
        init(appCtx);
        List<Msg> out = new ArrayList<>();
        for (List<Msg> list : threads.values()) {
            for (Msg m : list) {
                if (m == null || !m.outgoing || m.status != Msg.STATUS_QUEUED) continue;
                if (m.peer == null || m.text == null || m.text.isEmpty()) continue;
                if (m.text.startsWith("HGMEDIA1:")) continue;
                if (m.mediaKind != null && !m.mediaKind.isEmpty()) continue;
                if (isChannel(m.peer) || typeOf(m.peer) == com.haligali.messenger.model.ChatType.GROUP) {
                    out.add(m);
                }
            }
        }
        return out;
    }

    @NonNull public static synchronized List<Msg> pendingOutgoingMediaMessages() {
        init(appCtx);
        List<Msg> out = new ArrayList<>();
        long cutoff = System.currentTimeMillis() - 20_000L;
        for (List<Msg> list : threads.values()) {
            for (Msg m : list) {
                if (m != null && m.outgoing && m.status <= 0 && m.mediaKind != null && !m.mediaKind.isEmpty()
                        && m.mediaUrl != null && !m.mediaUrl.isEmpty()
                        && m.mediaKey != null && !m.mediaKey.isEmpty()
                        && m.timestamp < cutoff) {
                    out.add(m);
                }
            }
        }
        return out;
    }
    /** Typing indicator lifetime before it hides itself when no stop stanza arrives. */
    private static final long TYPING_TTL_MS = 8000L;

    public static void setTyping(@Nullable String peer, boolean composing) {
        if (peer == null) return;
        boolean was = isTyping(peer);
        synchronized (ChatStore.class) {
            if (composing) typingUntil.put(peer, System.currentTimeMillis() + TYPING_TTL_MS);
            else typingUntil.remove(peer);
        }
        if (was == composing) return;
        notifyTypingChanged();
        if (composing) {
            // Hide "typing…" at TTL end even if the peer's app never sends
            // "active"/"paused" (closed app, dropped network).
            final String key = peer;
            mainHandler.postDelayed(() -> {
                boolean expired;
                synchronized (ChatStore.class) {
                    Long until = typingUntil.get(key);
                    expired = until != null && until <= System.currentTimeMillis();
                    if (expired) typingUntil.remove(key);
                }
                if (expired) notifyTypingChanged();
            }, TYPING_TTL_MS + 120);
        }
    }

    /**
     * Light listener ping for chat-state only: the header and the chat-list
     * preview need to re-read isTyping(), but nothing in the store changed,
     * so skip the flow snapshot and the background persist that notifyChanged()
     * does on every message.
     */
    private static void notifyTypingChanged() {
        List<StoreListener> copy;
        synchronized (ChatStore.class) { copy = new ArrayList<>(listeners); }
        if (copy.isEmpty()) return;
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            for (StoreListener l : copy) l.onStoreChanged();
        } else {
            mainHandler.post(() -> {
                List<StoreListener> c2;
                synchronized (ChatStore.class) { c2 = new ArrayList<>(listeners); }
                for (StoreListener l : c2) l.onStoreChanged();
            });
        }
    }
    public static synchronized boolean isTyping(@NonNull String peer) {
        Long until = typingUntil.get(peer);
        return until != null && until > System.currentTimeMillis();
    }
    public static synchronized void markRead(@NonNull String peer) { unread.put(peer, 0); mentions.put(peer, 0); upsertConversationFor(peer); notifyChanged(); }
    public static synchronized void markDelivered(@Nullable String id) {
        if (id == null || id.isEmpty()) return;
        boolean changed = false;
        for (List<Msg> list : threads.values()) {
            for (Msg m : list) {
                if (id.equals(m.id) && m.outgoing && m.status < 1) {
                    m.status = 1;
                    changed = true;
                    com.haligali.messenger.util.Metrics.messageDelivered(m.timestamp);
                    // Room's INSERT ... IGNORE silently dropped this update: the row
                    // already existed, so after a restart the message reverted to
                    // "pending" and was re-sent again. Update the column instead.
                    if (appCtx != null) {
                        final Context ctx = appCtx;
                        final String mid = m.id;
                        dbExecute("markDelivered", () -> {
                            try { AppDatabase.get(ctx).messages().updateStatus(mid, 1); } catch (Throwable t) { com.haligali.messenger.util.DiagLog.w("STORE", "markDelivered persist failed id=" + mid + ": " + t); }
                        });
                    }
                }
            }
        }
        if (changed) notifyChanged();
    }

    /**
     * Mark an outgoing message failed when the server rejects its stanza.
     * Errors may arrive from the peer or from the server, so the thread is
     * found by message id rather than by the error stanza's from field.
     */
    public static synchronized boolean markFailedById(@Nullable String id) {
        if (id == null || id.isEmpty()) return false;
        boolean changed = false;
        for (List<Msg> list : threads.values()) {
            for (Msg m : list) {
                if (m != null && id.equals(m.id) && m.outgoing && m.status <= 0) {
                    m.status = -1;
                    changed = true;
                    if (appCtx != null) {
                        final Context ctx = appCtx;
                        final String mid = m.id;
                        dbExecute("markFailed", () -> {
                            try { AppDatabase.get(ctx).messages().updateStatus(mid, -1); } catch (Throwable t) { com.haligali.messenger.util.DiagLog.w("STORE", "markFailed persist failed id=" + mid + ": " + t); }
                        });
                    }
                }
            }
        }
        if (changed) notifyChanged();
        return changed;
    }

    public static synchronized void markReadById(@Nullable String id) {
        if (id == null || id.isEmpty()) return;
        boolean changed = false;
        for (List<Msg> list : threads.values()) {
            boolean found = false;
            for (Msg m : list) {
                if (id.equals(m.id)) found = true;
            }
            if (!found) continue;
            for (Msg m : list) {
                if (m.outgoing && m.status < 2) {
                    m.status = 2;
                    changed = true;
                    if (appCtx != null) {
                        final Context ctx = appCtx;
                        final String mid = m.id;
                        dbExecute("markRead", () -> {
                            try { AppDatabase.get(ctx).messages().updateStatus(mid, 2); } catch (Throwable t) { com.haligali.messenger.util.DiagLog.w("STORE", "markRead persist failed id=" + mid + ": " + t); }
                        });
                    }
                    if (id.equals(m.id)) break;
                } else if (id.equals(m.id)) break;
            }
        }
        if (changed) notifyChanged();
    }
    /** True when a thread exists for this peer (mention resolution, badges). */
    public static synchronized boolean hasConversation(@Nullable String peer) {
        return peer != null && threads.containsKey(peer);
    }

    /** Stored display title for a peer, or null when unknown. */
    @Nullable public static synchronized String titleFor(@Nullable String peer) {
        if (peer == null) return null;
        String t = titles.get(peer);
        return t == null || t.isEmpty() ? null : t;
    }

    public static synchronized int unreadCount(@NonNull String peer) { Integer v = unread.get(peer); return v == null ? 0 : v; }
    public static synchronized boolean hasMention(@NonNull String peer) { return mentionCount(peer) > 0; }
    public static synchronized int mentionCount(@NonNull String peer) { Integer v = mentions.get(peer); return v == null ? 0 : v; }
    public static synchronized int totalUnread() {
        // Only visible conversations count. The raw map can hold phantom
        // keys — peers whose thread is gone (deleted/self/market purges,
        // legacy prefs keys) or deleted chats — which kept the island badge
        // stuck at e.g. "1" after everything was read, since no row ever
        // renders them. Count threads-backed peers only (discussion rooms
        // excluded: they are comment storage, not chats), and prune the
        // phantoms so they cannot resurrect on the next load.
        int n = 0;
        if (!loaded) {
            for (Integer v : unread.values()) if (v != null) n += v;
            return n;
        }
        int pruned = 0;
        java.util.Iterator<Map.Entry<String, Integer>> it = unread.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Integer> e = it.next();
            String peer = e.getKey();
            Integer v = e.getValue();
            boolean hasThread = peer != null && threads.containsKey(peer);
            boolean deleted = peer != null && appCtx != null
                    && com.haligali.messenger.util.DeletedChatsStore.isDeleted(appCtx, peer);
            if (!hasThread || deleted) {
                it.remove();
                if (peer != null) mentions.remove(peer);
                pruned++;
                com.haligali.messenger.util.DiagLog.i("STORE",
                        "pruned stale unread peer=" + peer + " was=" + v);
                continue;
            }
            if (isEventsPeer(peer)) continue;
            if (com.haligali.messenger.util.ChannelSettings.isDiscussionJid(peer)) continue;
            // Favorites and archived chats are not main-list rows (the list
            // filter skips them), so their unread must not stick on the
            // island badge either. Entries stay in the map: unarchiving or
            // opening Favorites brings the count back correctly.
            if (isFavoritesPeer(peer)) continue;
            try {
                if (appCtx != null
                        && com.haligali.messenger.util.ChatFolders.isArchived(appCtx, peer)) continue;
            } catch (Throwable t) {
                // Badge computation runs on the UI thread for every peer; a
                // failed prefs read must not break the count, and logging it
                // per peer would flood the log on a broken prefs store.
            }
            if (v != null) n += v;
        }
        if (pruned > 0) {
            // Badge updates run on the UI thread; a full persist here would
            // block it. The debounced background persist still writes the
            // pruned unread state within ~400 ms.
            persistSoon();
        }
        return n;
    }

    /**
     * Diagnostic breakdown of the raw unread map ("peer=count" per line,
     * with a marker for peers the island total excludes: favorites, archived,
     * discussion rooms, thread-less phantoms). Shown by long-pressing the
     * island badge so a stuck count can be identified from a screenshot.
     */
    @NonNull public static synchronized String unreadBreakdown() {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, Integer> e : unread.entrySet()) {
            Integer v = e.getValue();
            if (v == null || v <= 0) continue;
            String peer = e.getKey();
            if (sb.length() > 0) sb.append('\n');
            sb.append(peer).append('=').append(v.intValue());
            try {
                if (peer != null && isFavoritesPeer(peer)) sb.append(" [избранное]");
                else if (peer != null && com.haligali.messenger.util.ChannelSettings.isDiscussionJid(peer)) sb.append(" [комментарии]");
                else if (peer != null && appCtx != null
                        && com.haligali.messenger.util.ChatFolders.isArchived(appCtx, peer)) sb.append(" [архив]");
                else if (peer == null || !threads.containsKey(peer)) sb.append(" [нет треда]");
            } catch (Throwable t) {
                // Diagnostics-only decoration: a missing marker is acceptable,
                // the peer=count line is still printed.
            }
        }
        return sb.toString();
    }

    public static synchronized void setStatus(@Nullable String peer, @Nullable String status) { if (peer != null && status != null) { statuses.put(peer, status); notifyChanged(); } }

    /**
     * Stale-presence guard: on disconnect and on a fresh login every peer is
     * treated as offline until the server sends fresh presence. Without this,
     * a peer that went offline while we were disconnected stayed "online"
     * forever (green dot on bob/alice). Own mirrored status is kept.
     */
    public static synchronized void resetPeerPresence() {
        boolean changed = false;
        String self = (ownLocal == null || ownLocal.isEmpty()) ? null
                : ownLocal + "@" + com.haligali.messenger.XmppDefaults.XMPP_DOMAIN;
        for (Map.Entry<String, String> e : statuses.entrySet()) {
            if (self != null && e.getKey() != null && e.getKey().equalsIgnoreCase(self)) continue;
            if (!STATUS_OFFLINE.equals(e.getValue())) { e.setValue(STATUS_OFFLINE); changed = true; }
        }
        if (changed) notifyChanged();
    }

    @Nullable public static synchronized String getStatus(@NonNull String peer) {
        String s = statuses.get(peer);
        if (s != null) return s;
        return STATUS_OFFLINE;
    }

    public static synchronized void setCustomStatus(@Nullable String peer, @Nullable String text) {
        if (peer == null) return;
        String v = text == null ? "" : text.trim();
        if (v.length() > 60) v = v.substring(0, 60).trim();
        if (v.isEmpty()) customStatuses.remove(peer);
        else customStatuses.put(peer, v);
        notifyChanged();
    }

    @NonNull public static synchronized String getCustomStatus(@NonNull String peer) {
        String s = customStatuses.get(peer);
        return s == null ? "" : s;
    }

    @NonNull public static synchronized List<Msg> messagesFor(@NonNull String peer) {
        init(appCtx);
        List<Msg> list = threads.get(peer);
        if (list == null) return new ArrayList<Msg>();
        List<Msg> out = new ArrayList<>(list);
        // Always hand the UI a sorted copy: any path that inserted while a batch was
        // open (or a timestamp was corrected late) can otherwise expose raw order.
        MsgOrder.sort(out);
        return out;
    }

    /** How many loaded messages reply to this one (a message thread). */
    public static synchronized int replyCount(@Nullable String peer, @Nullable String rootId) {
        init(appCtx);
        if (peer == null || rootId == null || rootId.isEmpty()) return 0;
        List<Msg> list = threads.get(peer);
        if (list == null) return 0;
        int n = 0;
        for (Msg m : list) {
            if (m != null && !m.deletedForAll && rootId.equals(m.replyToId)) n++;
        }
        return n;
    }

    /** Copies of messages with a future auto-delete deadline, for rescheduling after restart. */
    @NonNull public static synchronized List<Msg> expiringMessages() {
        init(appCtx);
        long now = System.currentTimeMillis();
        List<Msg> out = new ArrayList<>();
        for (List<Msg> list : threads.values()) {
            if (list == null) continue;
            for (Msg m : list) {
                if (m != null && !m.deletedForAll && m.id != null
                        && m.expiresAt > now) out.add(m);
            }
        }
        return out;
    }

    /** Oldest still-shown timestamp of a thread, or 0 when it has no usable stamp. */
    public static synchronized long oldestTimestamp(@NonNull String peer) {
        init(appCtx);
        List<Msg> list = threads.get(peer);
        if (list == null || list.isEmpty()) return 0L;
        long oldest = Long.MAX_VALUE;
        for (Msg m : list) {
            if (m != null && m.timestamp > 0L && m.timestamp < oldest) oldest = m.timestamp;
        }
        return oldest == Long.MAX_VALUE ? 0L : oldest;
    }

    /** Messages in {@code peer} that reply to {@code replyToId} (channel comments). */
    @NonNull public static synchronized List<Msg> messagesForReply(@NonNull String peer, @Nullable String replyToId) {
        List<Msg> out = new ArrayList<>();
        if (replyToId == null || replyToId.isEmpty()) return out;
        for (Msg m : messagesFor(peer)) {
            if (m != null && !m.deletedForAll && replyToId.equals(m.replyToId)) out.add(m);
        }
        return out;
    }

    /** Cheap reply/comment count without copying the whole thread. */
    public static synchronized int countReplies(@Nullable String peer, @Nullable String replyToId) {
        if (peer == null || replyToId == null || replyToId.isEmpty()) return 0;
        List<Msg> list = threads.get(peer);
        if (list == null) return 0;
        int count = 0;
        for (Msg m : list) {
            if (m != null && !m.deletedForAll && replyToId.equals(m.replyToId)) count++;
        }
        return count;
    }

    /** Comments under a channel post, stored in the channel's discussion room. */
    public static synchronized int commentCount(@NonNull String channelPeer, @NonNull String postId) {
        String discussion = com.haligali.messenger.util.ChannelSettings.discussionJid(channelPeer);
        return countReplies(discussion, postId);
    }

    public static synchronized boolean hasThread(@Nullable String peer) {
        return peer != null && threads.containsKey(peer);
    }

    /** Number of in-memory threads; used by chat-open diagnostics. */
    public static synchronized int threadCount() {
        init(appCtx);
        return threads.size();
    }

    /** Toggle an Instagram-style "like" on a message; returns the new state. */
    public static synchronized boolean toggleLike(@Nullable String peer, @Nullable String msgId) {
        if (peer == null || msgId == null) return false;
        List<Msg> list = threads.get(peer);
        if (list == null) return false;
        for (Msg m : list) {
            if (msgId.equals(m.id)) {
                m.liked = !m.liked;
                notifyChanged();
                return m.liked;
            }
        }
        return false;
    }

    // ---- synced emoji reactions (HGREACT1) / repost counters (HGREPOST1) ----

    private static final String RX_SEP = "\u0001";

    /** Per-emoji reaction counts for a message, most popular first. */
    @NonNull public static java.util.LinkedHashMap<String, Integer> reactionCountsOf(@Nullable Msg m) {
        java.util.LinkedHashMap<String, Integer> counts = new java.util.LinkedHashMap<>();
        if (m == null || m.reactionUsers == null || m.reactionUsers.isEmpty()) return counts;
        // Dedupe by normalized user first: legacy stored rows may contain the
        // same person twice (bare JID vs full JID), which used to render as
        // two likes from one person.
        java.util.LinkedHashMap<String, String> byUser = new java.util.LinkedHashMap<>();
        for (String entry : m.reactionUsers.split(";")) {
            int i = entry.indexOf(RX_SEP);
            if (i < 0) continue;
            String user = entry.substring(0, i);
            String emoji = entry.substring(i + 1);
            if (emoji.isEmpty()) continue;
            String norm = user.toLowerCase(java.util.Locale.ROOT).contains("@conference.")
                    ? user.toLowerCase(java.util.Locale.ROOT)
                    : user.split("/")[0].trim().toLowerCase(java.util.Locale.ROOT);
            byUser.put(norm, emoji);
        }
        for (String emoji : byUser.values()) counts.merge(emoji, 1, Integer::sum);
        java.util.List<java.util.Map.Entry<String, Integer>> list = new ArrayList<>(counts.entrySet());
        list.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));
        java.util.LinkedHashMap<String, Integer> sorted = new java.util.LinkedHashMap<>();
        for (java.util.Map.Entry<String, Integer> e : list) sorted.put(e.getKey(), e.getValue());
        return sorted;
    }

    /** Number of recorded reposts of a message. */
    public static int repostCountOf(@Nullable Msg m) {
        if (m == null || m.repostUsers == null || m.repostUsers.isEmpty()) return 0;
        int n = 0;
        for (String k : m.repostUsers.split(";")) if (!k.isEmpty()) n++;
        return n;
    }

    /**
     * Set senderKey's reaction on a message (empty emoji clears it).
     * Idempotent under MAM replay. Returns true when state changed.
     */
    public static synchronized boolean applyReaction(@Nullable String peer, @Nullable String msgId, @Nullable String senderKey,
                                                     @Nullable String emoji, @NonNull String myKey) {
        if (peer == null || msgId == null || senderKey == null) return false;
        // Normalize 1-1 sender identity to the bare JID so live, MAM-replayed
        // and carbon copies of one reaction dedupe to a single entry. Room
        // occupant keys (peer/nick) intentionally keep their resource part.
        if (!peer.toLowerCase(java.util.Locale.ROOT).contains("@conference.")) {
            senderKey = senderKey.split("/")[0].trim().toLowerCase(java.util.Locale.ROOT);
            if (senderKey.isEmpty()) return false;
        }
        List<Msg> list = threads.get(peer);
        if (list == null) return false;
        String clean = emoji == null ? "" : emoji.trim();
        for (Msg m : list) {
            if (!msgId.equals(m.id)) continue;
            if (m.deletedForAll) return false;
            java.util.LinkedHashMap<String, String> byUser = new java.util.LinkedHashMap<>();
            if (m.reactionUsers != null && !m.reactionUsers.isEmpty()) {
                for (String entry : m.reactionUsers.split(";")) {
                    int i = entry.indexOf(RX_SEP);
                    if (i > 0) byUser.put(entry.substring(0, i), entry.substring(i + 1));
                }
            }
            String prev = byUser.get(senderKey);
            if (clean.isEmpty()) byUser.remove(senderKey); else byUser.put(senderKey, clean);
            if (java.util.Objects.equals(prev, clean.isEmpty() ? null : clean)
                    && !(senderKey.equals(myKey) && !clean.equals(m.myReaction == null ? "" : m.myReaction))) {
                return false;
            }
            StringBuilder sb = new StringBuilder();
            for (java.util.Map.Entry<String, String> e : byUser.entrySet()) {
                if (sb.length() > 0) sb.append(';');
                sb.append(e.getKey()).append(RX_SEP).append(e.getValue());
            }
            m.reactionUsers = sb.length() == 0 ? null : sb.toString();
            if (senderKey.equals(myKey)) {
                m.myReaction = clean;
                m.liked = "\u2764\uFE0F".equals(clean);
            }
            notifyChanged();
            return true;
        }
        return false;
    }

    /** Record one repost (dedupe key) on a message. Returns true when new. */
    public static synchronized boolean applyRepost(@Nullable String peer, @Nullable String msgId, @Nullable String dedupeKey) {
        if (peer == null || msgId == null || dedupeKey == null || dedupeKey.isEmpty()) return false;
        List<Msg> list = threads.get(peer);
        if (list == null) return false;
        for (Msg m : list) {
            if (!msgId.equals(m.id)) continue;
            if (m.deletedForAll) return false;
            java.util.Set<String> keys = new java.util.LinkedHashSet<>();
            if (m.repostUsers != null && !m.repostUsers.isEmpty()) {
                for (String k : m.repostUsers.split(";")) if (!k.isEmpty()) keys.add(k);
            }
            if (!keys.add(dedupeKey)) return false;
            m.repostUsers = String.join(";", keys);
            notifyChanged();
            return true;
        }
        return false;
    }

    /** Newest timestamp among all stored messages (used to seed the MAM cursor). */
    public static synchronized long maxMessageTimestamp() {
        init(appCtx);
        long max = 0L;
        for (List<Msg> l : threads.values()) {
            for (Msg m : l) if (m.timestamp > max) max = m.timestamp;
        }
        return max;
    }

    /** Total number of stored messages across all conversations (used to count MAM additions). */
    public static synchronized int totalCount() {
        init(appCtx);
        int n = 0;
        for (List<Msg> l : threads.values()) n += l.size();
        return n;
    }

    public static synchronized void setTitle(@NonNull String peer, @NonNull String title) {
        if (isFavoritesPeer(peer)) return; // fixed title
        titles.put(peer, title);
        upsertConversationFor(peer);
        notifyChanged();
    }

    /** Called by XMPP room-event listener when the server destroys a room. */
    @Deprecated
    public static synchronized void markDeleted(@NonNull String peer, long ts) {
        RoomStatusStore.init(appCtx);
        RoomStatusStore.markDeleted(peer, ts);
        notifyChanged();
    }

    /** Called by XMPP room-event listener when the server bans a room. */
    @Deprecated
    public static synchronized void markBanned(@NonNull String peer, long ts) {
        RoomStatusStore.init(appCtx);
        RoomStatusStore.markBanned(peer, ts);
        notifyChanged();
    }

    @Deprecated
    public static synchronized boolean isDeleted(@Nullable String peer) {
        RoomStatusStore.init(appCtx);
        return RoomStatusStore.isDeleted(peer);
    }

    @Deprecated
    public static synchronized void unmarkDeleted(@Nullable String peer) {
        RoomStatusStore.init(appCtx);
        RoomStatusStore.unmarkDeleted(peer);
        notifyChanged();
    }

    @Deprecated
    public static synchronized boolean isBanned(@Nullable String peer) {
        RoomStatusStore.init(appCtx);
        return RoomStatusStore.isBanned(peer);
    }

    /** Apply server-sent room settings (title, description, tags, …) from a room event. */
    @Deprecated
    public static synchronized void updateRoomMeta(@Nullable String peer, @Nullable org.json.JSONObject fields) {
        RoomStatusStore.init(appCtx);
        RoomStatusStore.updateRoomMeta(peer, fields);
        notifyChanged();
    }

    public static synchronized @NonNull List<Conversation> conversations() {
        init(appCtx);
        return ChatStoreFlows.setConversations(
                ConversationCache.build(appCtx, threads, titles, types, ownLocal));
    }

    public static synchronized void ensureThread(@Nullable String peer, @Nullable String title) {
        init(appCtx);
        // "Hydra Market" chat is disabled: never recreate its thread.
        if (isMarketPeer(peer)) return;
        // A chat the user explicitly deleted must not be recreated automatically.
        if (peer != null && appCtx != null && com.haligali.messenger.util.DeletedChatsStore.isDeleted(appCtx, peer)) return;
        // Never create a "chat with myself" — it happens when normalizeJid() resolves
        // our own localpart (e.g. "alice" -> alice@localhost) or a carbon copy arrives.
        // Self-chat guard must not swallow MUC channels: a channel room JID
        // (alice@conference.localhost) has the same localpart as the user, but it
        // is a real conversation and must be stored.
        boolean isChannelPeer = peer != null && peer.toLowerCase().contains("conference");
        if (!isChannelPeer && peer != null && ownLocal != null && !ownLocal.isEmpty()) {
            String p = peer.toLowerCase();
            int at = p.indexOf('@');
            String local = at >= 0 ? p.substring(0, at) : p;
            if (local.equals(ownLocal)) return;
        }
        if (!threads.containsKey(peer)) threads.put(peer, new ArrayList<Msg>());
        if (title != null) titles.put(peer, title);
        // Room kind is deliberately NOT guessed here: defaulting every
        // conference peer to CHANNEL poisoned groups. The type is set
        // explicitly via ensureThread(peer,title,type)/setType or
        // detectRoomType on join/invite.
        upsertConversationFor(peer);
        notifyChanged();
    }

    public static synchronized void ensureThread(@NonNull String peer, @NonNull String title, @Nullable com.haligali.messenger.model.ChatType type) {
        ensureThread(peer, title);
        if (type != null) {
            // Bridge rooms are ordinary groups, even if an old caller passes CHANNEL.
            com.haligali.messenger.model.ChatType effective =
                    isBridgePeer(peer) ? com.haligali.messenger.model.ChatType.GROUP : type;
            types.put(peer, effective); upsertConversationFor(peer); notifyChanged();
        }
    }

    /**
     * Imported Telegram chats (hydra-tg-*@conference.*) are ordinary MUC groups:
     * they are never broadcast channels, so they must not be read-only or show
     * comment threads. Coerce every write so stale callers cannot poison them.
     */
    public static boolean isBridgePeer(@Nullable String peer) {
        if (peer == null) return false;
        String bare = peer.trim();
        int slash = bare.indexOf('/');
        if (slash >= 0) bare = bare.substring(0, slash);
        int at = bare.indexOf('@');
        if (at <= 0 || at >= bare.length() - 1) return false;
        String local = bare.substring(0, at).toLowerCase(java.util.Locale.ROOT);
        String domain = bare.substring(at + 1).toLowerCase(java.util.Locale.ROOT);
        return local.startsWith("hydra-tg-") && domain.startsWith("conference.");
    }

    public static synchronized void setType(@NonNull String peer, @NonNull com.haligali.messenger.model.ChatType type) {
        com.haligali.messenger.model.ChatType effective =
                isBridgePeer(peer) ? com.haligali.messenger.model.ChatType.GROUP : type;
        types.put(peer, effective); upsertConversationFor(peer); notifyChanged();
    }

    public static synchronized boolean isChannel(@Nullable String peer) {
        if (peer == null || isBridgePeer(peer)) return false;
        com.haligali.messenger.model.ChatType t = types.get(peer);
        return t == com.haligali.messenger.model.ChatType.CHANNEL;
    }

    @NonNull public static synchronized com.haligali.messenger.model.ChatType typeOf(@Nullable String peer) {
        if (peer == null) return com.haligali.messenger.model.ChatType.DIRECT;
        if (isBridgePeer(peer)) return com.haligali.messenger.model.ChatType.GROUP;
        com.haligali.messenger.model.ChatType t = types.get(peer);
        return t != null ? t : com.haligali.messenger.model.ChatType.DIRECT;
    }

    /** Synthetic per-account "saved messages" thread. */
    @NonNull public static synchronized String favoritesPeer() {
        String local = ownLocal;
        if (local == null || local.trim().isEmpty()) local = "me";
        return "favorites." + local + "@" + com.haligali.messenger.XmppDefaults.XMPP_DOMAIN;
    }

    public static synchronized boolean isFavoritesPeer(@Nullable String peer) {
        return peer != null && peer.equalsIgnoreCase(favoritesPeer());
    }

    @NonNull public static synchronized java.util.List<String> channelPeers() {
        java.util.List<String> out = new java.util.ArrayList<>();
        for (java.util.Map.Entry<String, com.haligali.messenger.model.ChatType> e : types.entrySet()) {
            if (e.getValue() == com.haligali.messenger.model.ChatType.CHANNEL) out.add(e.getKey());
        }
        return out;
    }

    /** All MUC rooms (channels + groups) that this device should stay joined to. */
    @NonNull public static synchronized java.util.List<String> roomPeers() {
        java.util.List<String> out = new java.util.ArrayList<>();
        for (java.util.Map.Entry<String, com.haligali.messenger.model.ChatType> e : types.entrySet()) {
            if (e.getValue() == com.haligali.messenger.model.ChatType.CHANNEL
                    || e.getValue() == com.haligali.messenger.model.ChatType.GROUP) out.add(e.getKey());
        }
        // Threads created by the receive path may have no stored type yet;
        // a conference peer must still be rejoined at every login.
        for (String peer : threads.keySet()) {
            if (peer != null && peer.toLowerCase(java.util.Locale.ROOT).contains("conference")
                    && !out.contains(peer)) out.add(peer);
        }
        return out;
    }

    // ---- edit/delete/status (Stage 1 groundwork) ----
    public static synchronized void updateMessageStatus(@NonNull String peer, @Nullable String msgId, int status) {
        List<Msg> list = threads.get(peer);
        if (list == null) return;
        for (Msg m : list) {
            if (msgId != null && msgId.equals(m.id)) {
                m.status = status;
                if (appCtx != null) {
                    final Context ctx = appCtx;
                    final String mid = m.id;
                    final int st = status;
                    dbExecute("updateMessageStatus", () -> {
                        try { AppDatabase.get(ctx).messages().updateStatus(mid, st); } catch (Throwable t) { com.haligali.messenger.util.DiagLog.w("STORE", "updateMessageStatus persist failed id=" + mid + ": " + t); }
                    });
                }
                notifyChanged();
                return;
            }
        }
    }

    public static synchronized void editMessage(@NonNull String peer, @Nullable String msgId, @NonNull String newText) {
        List<Msg> list = threads.get(peer);
        if (list == null) return;
        for (Msg m : list) {
            if (msgId != null && msgId.equals(m.id)) {
                m.text = newText;
                m.edited = true;
                if (appCtx != null) {
                    final Context ctx = appCtx;
                    final String mid = m.id;
                    dbExecute("edit", () -> {
                        try { AppDatabase.get(ctx).messages().edit(mid, newText); } catch (Throwable t) { persistFailed("edit", mid, t); }
                    });
                }
                notifyChanged();
                return;
            }
        }
    }

    /**
     * Replace the text of an already-stored placeholder/fallback copy with
     * the real plaintext (healing after a late successful decrypt). Unlike
     * {@link #editMessage} this does not flag the message as edited.
     * If the decrypted body is a media payload (HGMEDIA1:...), parse it and
     * persist all media fields so the message renders as media, not raw JSON.
     */
    public static synchronized boolean healMessageText(@Nullable String peer, @Nullable String msgId, @Nullable String newText) {
        if (peer == null || msgId == null || newText == null) return false;
        List<Msg> list = threads.get(peer);
        if (list == null) return false;
        for (Msg m : list) {
            if (msgId.equals(m.id)) {
                if (com.haligali.messenger.util.MediaStore.isMediaBody(newText)) {
                    com.haligali.messenger.util.MediaStore.applyMediaBody(m, newText);
                    if (m.text == null || m.text.isEmpty()) {
                        m.text = com.haligali.messenger.util.MediaStore.displayLabel(m);
                    }
                } else {
                    m.text = newText;
                }
                m.encrypted = true;
                if (appCtx != null) {
                    final Context ctx = appCtx;
                    final MessageEntity entity = toEntity(m);
                    dbExecute("heal upsert", () -> {
                        try { AppDatabase.get(ctx).messages().upsert(entity); } catch (Throwable t) { persistFailed("heal upsert", entity.id, t); }
                    });
                }
                notifyChanged();
                return true;
            }
        }
        return false;
    }

    public static synchronized void deleteMessageLocal(@NonNull String peer, @Nullable String msgId) {
        markDeleted(peer, msgId);
        List<Msg> list = threads.get(peer);
        if (list == null) return;
        for (int i=0;i<list.size();i++) {
            Msg m = list.get(i);
            if (msgId != null && msgId.equals(m.id)) {
                list.remove(i);
                if (appCtx != null) {
                    final Context ctx = appCtx;
                    final String mid = msgId;
                    dbExecute("deleteLocal", () -> {
                        try { AppDatabase.get(ctx).messages().deleteLocal(mid); } catch (Throwable t) { persistFailed("deleteLocal", mid, t); }
                    });
                }
                notifyChanged();
                return;
            }
        }
    }

    /** Remove leaked key/encryption control messages accidentally stored in a chat. */
    public static synchronized int purgeLeakedControlMessages(@Nullable String peer) {
        if (peer == null) return 0;
        List<Msg> list = threads.get(peer);
        if (list == null) return 0;
        int removed = 0;
        java.util.Iterator<Msg> it = list.iterator();
        while (it.hasNext()) {
            Msg m = it.next();
            if (m == null || m.text == null) continue;
            String t = m.text.trim();
            boolean leak = t.startsWith("HGKEY1:")
                    || "HGENC1:on".equalsIgnoreCase(t)
                    || "HGENC1:off".equalsIgnoreCase(t)
                    || (t.matches("^HG[A-Z0-9]{2,}(?::|\\n)[\\s\\S]*$")
                        && !com.haligali.messenger.util.MediaStore.isMediaBody(t));
            if (!leak) continue;
            it.remove();
            removed++;
            if (m.id != null && !m.id.isEmpty() && appCtx != null) {
                final Context ctx = appCtx;
                final String mid = m.id;
                dbExecute("leak purge", () -> {
                    try { AppDatabase.get(ctx).messages().deleteLocal(mid); } catch (Throwable ex) { persistFailed("leak purge", mid, ex); }
                });
            }
        }
        if (removed > 0) notifyChanged();
        return removed;
    }

    public static synchronized void deleteMessageForAll(@NonNull String peer, @Nullable String msgId) {
        markDeleted(peer, msgId);
        List<Msg> list = threads.get(peer);
        if (list == null) return;
        for (Msg m : list) {
            if (msgId != null && msgId.equals(m.id)) {
                m.text = "Сообщение удалено";
                m.imageUri = null;
                m.mediaUrl = null; m.mediaLocalPath = null; m.mediaKind = null;
                m.deletedForAll = true;
                m.reactionUsers = null; m.myReaction = null; m.repostUsers = null; m.liked = false;
                markTombstone(msgId);
                if (appCtx != null) {
                    final Context ctx = appCtx;
                    final String mid = msgId;
                    dbExecute("deleteForAll", () -> {
                        try { AppDatabase.get(ctx).messages().deleteForAll(mid); } catch (Throwable t) { persistFailed("deleteForAll", mid, t); }
                    });
                }
                notifyChanged();
                return;
            }
        }
    }

    private static void markTombstone(String msgId) {
        if (appCtx == null || msgId == null) return;
        try {
            android.content.SharedPreferences sp = appCtx.getSharedPreferences("tombstones", android.content.Context.MODE_PRIVATE);
            sp.edit().putLong(msgId, System.currentTimeMillis()).apply();
        } catch (Throwable t) {
            // Tombstones only delay the removal of a deleted message from the
            // list; losing one shows a brief empty row, never a data leak.
            com.haligali.messenger.util.DiagLog.w("STORE", "tombstone write failed id=" + msgId + ": " + t);
        }
    }

    // ---- Persistent blocklist of deleted messages (prevents MAM/live re-import) ----
    private static final String DELETED_PREF = "deleted_msgs";
    private static android.content.SharedPreferences deletedSp() {
        return appCtx.getSharedPreferences(DELETED_PREF, android.content.Context.MODE_PRIVATE);
    }

    static String deletedContentKey(Msg m) {
        if (m == null) return "";
        String text = m.text == null ? "" : m.text;
        String kind = m.mediaKind == null ? "" : m.mediaKind;
        String media = m.mediaUrl != null ? m.mediaUrl : (m.mediaLocalPath != null ? m.mediaLocalPath : "");
        return (m.peer == null ? "" : m.peer) + "|" + m.outgoing + "|" + kind + "|" + media + "|" + text;
    }

    /** Record a message as deleted so MAM/live delivery cannot re-add it. */
    public static synchronized void markDeleted(@NonNull String peer, @Nullable String msgId) {
        if (appCtx == null) return;
        Msg target = null;
        List<Msg> list = threads.get(peer);
        if (list != null && msgId != null) {
            for (Msg m : list) if (msgId.equals(m.id)) { target = m; break; }
        }
        try {
            android.content.SharedPreferences sp = deletedSp();
            if (msgId != null && !msgId.isEmpty()) {
                java.util.Set<String> ids = new java.util.HashSet<>(sp.getStringSet("ids", new java.util.HashSet<>()));
                ids.add(msgId);
                sp.edit().putStringSet("ids", ids).apply();
            }
            if (target != null && (target.id == null || target.id.isEmpty())) {
                java.util.Set<String> sigs = new java.util.HashSet<>(sp.getStringSet("sigs", new java.util.HashSet<>()));
                sigs.add(deletedContentKey(target));
                sp.edit().putStringSet("sigs", sigs).apply();
            }
            if (target != null && target.deletedForAll) {
                // already tombstoned; keep id either way
                if (target.id != null && !target.id.isEmpty()) {
                    java.util.Set<String> ids = new java.util.HashSet<>(sp.getStringSet("ids", new java.util.HashSet<>()));
                    ids.add(target.id);
                    sp.edit().putStringSet("ids", ids).apply();
                }
            }
        } catch (Throwable t) {
            // Losing this marker lets a deleted message reappear from MAM,
            // so the cause has to be recorded even though the delete itself
            // already happened in memory.
            com.haligali.messenger.util.DiagLog.w("STORE", "deleted-id marker failed id="
                    + (target == null ? null : target.id) + ": " + t);
        }
        if (target != null) markDeletedMsg(target);
    }

    private static void markDeletedMsg(Msg m) {
        if (appCtx == null || m == null) return;
        try {
            android.content.SharedPreferences sp = deletedSp();
            if (m.id != null && !m.id.isEmpty()) {
                java.util.Set<String> ids = new java.util.HashSet<>(sp.getStringSet("ids", new java.util.HashSet<>()));
                ids.add(m.id);
                sp.edit().putStringSet("ids", ids).apply();
            } else {
                java.util.Set<String> sigs = new java.util.HashSet<>(sp.getStringSet("sigs", new java.util.HashSet<>()));
                sigs.add(deletedContentKey(m));
                sp.edit().putStringSet("sigs", sigs).apply();
            }
        } catch (Throwable t) {
            // Same as above: a lost marker resurrects the message on the next
            // archive sync, which is exactly the bug the marker exists for.
            com.haligali.messenger.util.DiagLog.w("STORE", "deleted-content marker failed id="
                    + m.id + ": " + t);
        }
    }

    public static synchronized boolean isDeletedId(@Nullable String id) {
        if (appCtx == null || id == null || id.isEmpty()) return false;
        try {
            java.util.Set<String> ids = deletedSp().getStringSet("ids", null);
            return ids != null && ids.contains(id);
        } catch (Throwable t) {
            // Fail open: a broken blocklist must not hide every incoming
            // message, and the in-memory dedupe still prevents duplicates.
            com.haligali.messenger.util.DiagLog.w("STORE", "deleted-id read failed id=" + id + ": " + t);
            return false;
        }
    }

    public static synchronized boolean isDeleted(@Nullable Msg m) {
        if (appCtx == null || m == null) return false;
        try {
            java.util.Set<String> ids = deletedSp().getStringSet("ids", null);
            java.util.Set<String> sigs = deletedSp().getStringSet("sigs", null);
            return tombstoneMatches(ids, sigs, m);
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("STORE", "deleted-marker read failed id="
                    + m.id + ": " + t);
        }
        return false;
    }

    /** Pure tombstone check: a stable id wins; id-less copies match by content signature. */
    static boolean tombstoneMatches(java.util.Set<String> ids, java.util.Set<String> sigs, Msg m) {
        if (m == null) return false;
        if (m.id != null && !m.id.isEmpty()) {
            return ids != null && ids.contains(m.id);
        }
        return sigs != null && sigs.contains(deletedContentKey(m));
    }

    /** Comment/discussion rooms are storage for a channel and never a chat-list row. */
    static boolean isHiddenConversationPeer(String peer) {
        return peer != null && com.haligali.messenger.util.ChannelSettings.isDiscussionJid(peer);
    }

    /** Migrate legacy tombstones on load so already-deleted messages stay gone. */
    private static synchronized void migrateDeletedOnLoad() {
        if (appCtx == null) return;
        try {
            // tombstones prefs: id -> timestamp
            android.content.SharedPreferences tsp = appCtx.getSharedPreferences("tombstones", android.content.Context.MODE_PRIVATE);
            java.util.Map<String,?> all = tsp.getAll();
            for (String id : all.keySet()) {
                if (id == null || id.isEmpty()) continue;
                java.util.Set<String> ids = new java.util.HashSet<>(deletedSp().getStringSet("ids", new java.util.HashSet<>()));
                ids.add(id);
                deletedSp().edit().putStringSet("ids", ids).apply();
            }
        } catch (Throwable t) {
            // Legacy migration: the old tombstones stay in place, so a later
            // start retries the same migration instead of losing the records.
            com.haligali.messenger.util.DiagLog.w("STORE", "tombstone migration failed: " + t);
        }
        // deletedForAll rows still in DB
        for (List<Msg> list : new java.util.ArrayList<>(threads.values())) {
            if (list == null) continue;
            for (Msg m : list) {
                if (m != null && m.deletedForAll) markDeletedMsg(m);
            }
        }
    }

    /** Remove deleted-for-all tombstones after grace period (2 min) or if orphaned from old session. */
    public static synchronized void purgeTombstones(@Nullable String peer) {
        if (peer == null) return;
        List<Msg> list = threads.get(peer);
        if (list == null) return;
        long now = System.currentTimeMillis();
        android.content.SharedPreferences sp = appCtx != null ? appCtx.getSharedPreferences("tombstones", android.content.Context.MODE_PRIVATE) : null;
        java.util.ArrayList<Msg> keep = new java.util.ArrayList<>();
        boolean changed = false;
        for (Msg m : list) {
            if (m.deletedForAll) {
                long t = sp != null ? sp.getLong(m.id, 0L) : 0L;
                // no record => old tombstone from previous session: remove now
                // has record => remove after 2 minutes
                if (t == 0L || (now - t) > 2 * 60 * 1000L) {
                    if (appCtx != null && m.id != null) {
                        final Context ctx = appCtx;
                        final String mid = m.id;
                        dbExecute("tombstone purge", () -> {
                            try { AppDatabase.get(ctx).messages().deleteLocal(mid); } catch (Throwable x) { persistFailed("tombstone purge", mid, x); }
                        });
                    }
                    if (sp != null && m.id != null) sp.edit().remove(m.id).apply();
                    changed = true;
                    continue;
                }
            }
            keep.add(m);
        }
        if (changed) {
            threads.put(peer, keep);
            notifyChanged();
        }
    }

    /** Remove posts whose auto-delete timer has expired (stage 3, C26). */
    public static synchronized void purgeExpired(@Nullable String peer) {
        if (peer == null) return;
        List<Msg> list = threads.get(peer);
        if (list == null) return;
        long now = System.currentTimeMillis();
        java.util.ArrayList<Msg> keep = new java.util.ArrayList<>();
        boolean changed = false;
        for (Msg m : list) {
            if (m.expiresAt > 0L && m.expiresAt <= now) {
                if (appCtx != null && m.id != null) {
                    final Context ctx = appCtx;
                    final String mid = m.id;
                    dbExecute("expired purge", () -> {
                        try { AppDatabase.get(ctx).messages().deleteLocal(mid); } catch (Throwable t) { persistFailed("expired purge", mid, t); }
                    });
                }
                changed = true;
                continue;
            }
            keep.add(m);
        }
        if (changed) {
            threads.put(peer, keep);
            notifyChanged();
        }
    }

    /** True for the disabled "Hydra Market" chat peer (shop@domain). */
    public static boolean isMarketPeer(@Nullable String peer) {
        if (peer == null) return false;
        String p = peer.trim().toLowerCase(java.util.Locale.ROOT);
        if (p.equals(ShopSampleData.DEMO_SHOP_JID.toLowerCase(java.util.Locale.ROOT))) return true;
        int at = p.indexOf('@');
        String local = at >= 0 ? p.substring(0, at) : p;
        return "shop".equals(local);
    }

    private static boolean isMarketTitle(String title) {
        return title != null && title.trim().equals(ShopSampleData.DEMO_SHOP_NAME);
    }

    /** True for the server service peer that emits room-lifecycle headlines. */
    public static boolean isEventsPeer(@Nullable String peer) {
        return peer != null && "events".equals(com.haligali.messenger.util.Usernames.localpart(peer));
    }

    /** Remove every leftover service "events" conversation (memory + Room). */
    public static synchronized void purgeEventsThreads() {
        init(appCtx);
        java.util.List<String> toRemove = new java.util.ArrayList<>();
        for (String peer : new java.util.ArrayList<>(threads.keySet())) {
            if (isEventsPeer(peer)) toRemove.add(peer);
        }
        if (appCtx != null) {
            final Context ctx = appCtx;
            dbExecute("events purge query", () -> {
                try {
                    for (ConversationEntity c : AppDatabase.get(ctx).conversations().all()) {
                        if (c != null && c.peer != null && isEventsPeer(c.peer)) {
                            deleteConversation(c.peer);
                        }
                    }
                } catch (Throwable t) {
                    persistFailed("events purge query", null, t);
                }
            });
        }
        for (String peer : toRemove) {
            try { deleteConversation(peer); } catch (Throwable t) { persistFailed("events purge", peer, t); }
        }
    }

    /** Remove every leftover "Hydra Market" conversation (memory + Room). */
    public static synchronized void purgeMarketThreads() {
        init(appCtx);
        java.util.List<String> toRemove = new java.util.ArrayList<>();
        for (String peer : new java.util.ArrayList<>(threads.keySet())) {
            if (isMarketPeer(peer) || isMarketTitle(titles.get(peer))) toRemove.add(peer);
        }
        if (appCtx != null) {
            final Context ctx = appCtx;
            dbExecute("market purge query", () -> {
                try {
                    for (ConversationEntity c : AppDatabase.get(ctx).conversations().all()) {
                        if (c == null || c.peer == null) continue;
                        if (isMarketPeer(c.peer) || isMarketTitle(c.title)) {
                            deleteConversation(c.peer);
                        }
                    }
                } catch (Throwable t) {
                    persistFailed("market purge query", null, t);
                }
            });
        }
        for (String peer : toRemove) {
            try { deleteConversation(peer); } catch (Throwable t) { persistFailed("market purge", peer, t); }
        }
    }
    /** Delete a whole conversation locally (messages + thread metadata). */
    public static synchronized void deleteConversation(@NonNull String peer) {
        if (peer == null) return;
        init(appCtx);
        threads.remove(peer);
        titles.remove(peer);
        types.remove(peer);
        unread.remove(peer);
        mentions.remove(peer);
        statuses.remove(peer);
        typingUntil.remove(peer);
        if (appCtx != null) {
            final Context ctx = appCtx;
            final String p = peer;
            dbExecute("deleteConversation", () -> {
                AppDatabase db = AppDatabase.get(ctx);
                db.runInTransaction(() -> {
                    try { db.messages().deleteByPeer(p); } catch (Throwable t) { com.haligali.messenger.util.DiagLog.w("STORE", "deleteConversation messages failed peer=" + p + ": " + t); }
                    try { db.conversations().deleteByPeer(p); } catch (Throwable t) { com.haligali.messenger.util.DiagLog.w("STORE", "deleteConversation row failed peer=" + p + ": " + t); }
                });
            });
            try { com.haligali.messenger.util.DeletedChatsStore.markDeleted(appCtx, peer); } catch (Throwable t) { com.haligali.messenger.util.DiagLog.w("STORE", "markDeleted failed peer=" + peer + ": " + t); }
            // Also stop old history from being re-imported by the next MAM sync:
            // a live message clears the "deleted" marker (a new chat may start),
            // and without a clear timestamp the archive replay recreated the
            // entire deleted thread right after that first new message.
            try { com.haligali.messenger.util.ClearedStore.markCleared(appCtx, peer); } catch (Throwable t) { com.haligali.messenger.util.DiagLog.w("STORE", "markCleared failed peer=" + peer + ": " + t); }
        }
        notifyChanged();
    }

    /** Remove every message of a chat but keep the conversation itself in the list. */
    public static synchronized void clearMessages(@Nullable String peer) {
        if (peer == null) return;
        List<Msg> list = threads.get(peer);
        if (list != null) {
            // Belt-and-braces with ClearedStore: known ids can never be re-imported
            // from live/MAM delivery, even if server timestamps are missing.
            for (Msg m : list) {
                if (m == null || m.id == null || m.id.isEmpty()) continue;
                try { markDeleted(peer, m.id); } catch (Throwable t) { persistFailed("clear markDeleted", m.id, t); }
            }
            list.clear();
        }
        if (appCtx != null) {
            final Context ctx = appCtx;
            final String p = peer;
            dbExecute("clear messages", () -> {
                try { AppDatabase.get(ctx).messages().deleteByPeer(p); } catch (Throwable t) { persistFailed("clear messages", p, t); }
            });
        }
        unread.put(peer, 0);
        mentions.put(peer, 0);
        upsertConversationFor(peer);
        notifyChanged();
    }

    /** True once the initial Room read has merged the stored messages into memory. */
    public static synchronized boolean isLoaded() { return loaded; }

    @Nullable public static synchronized Msg getMessage(@NonNull String peer, @Nullable String msgId) {
        List<Msg> list = threads.get(peer);
        if (list == null || msgId == null) return null;
        for (Msg m : list) if (msgId.equals(m.id)) return m;
        return null;
    }

    public static synchronized boolean hasMessage(@NonNull String peer, @NonNull String msgId) {
        return getMessage(peer, msgId) != null;
    }

    @Nullable public static synchronized Msg findByMediaUrl(@Nullable String peer, @Nullable String mediaUrl) {
        if (peer == null || mediaUrl == null) return null;
        List<Msg> list = threads.get(peer);
        if (list == null) return null;
        for (int i = list.size() - 1; i >= 0; i--) {
            Msg m = list.get(i);
            if (m != null && mediaUrl.equals(m.mediaUrl)) return m;
        }
        return null;
    }

    public static synchronized void updateMediaLocal(@Nullable String msgId, @NonNull String localPath, @Nullable String imageUri) {
        if (msgId == null) return;
        boolean changed = false;
        for (List<Msg> list : threads.values()) {
            for (Msg m : list) {
                if (msgId.equals(m.id)) {
                    m.mediaLocalPath = localPath;
                    if (imageUri != null) m.imageUri = imageUri;
                    dbInsert(m); // upsert-like via REPLACE semantics would be nicer, but insert ignores conflicts; update directly
                    if (appCtx != null) {
                        final Context ctx = appCtx;
                        final com.haligali.messenger.db.MessageEntity e = toEntity(m);
                        dbExecute("media upsert", () -> {
                            try { AppDatabase.get(ctx).messages().upsert(e); } catch (Throwable t) { persistFailed("media upsert", e.id, t); }
                        });
                    }
                    changed = true;
                }
            }
        }
        if (changed) notifyChanged();
    }

    public static synchronized void updateAlbumMedia(@Nullable String msgId, @Nullable java.util.List<String> urls, @Nullable java.util.List<String> keys) {
        updateAlbumMedia(msgId, urls, keys, null);
    }

    public static synchronized void updateAlbumMedia(@Nullable String msgId, @Nullable java.util.List<String> urls, @Nullable java.util.List<String> keys,
                                                     @Nullable java.util.List<String> locals) {
        if (msgId == null) return;
        boolean changed = false;
        for (java.util.List<Msg> list : threads.values()) {
            for (Msg m : list) {
                if (msgId.equals(m.id)) {
                    m.albumMediaUrls = urls;
                    m.albumMediaKeys = keys;
                    if (locals != null) m.albumMediaLocals = locals;
                    if (urls != null && !urls.isEmpty()) {
                        m.mediaUrl = urls.get(0);
                        if (keys != null && !keys.isEmpty()) m.mediaKey = keys.get(0);
                    }
                    List<String> locs = m.albumMediaLocals;
                    if (locs != null && !locs.isEmpty() && locs.get(0) != null && !locs.get(0).isEmpty()) {
                        m.mediaLocalPath = locs.get(0);
                        m.imageUri = locs.get(0).startsWith("file://") ? locs.get(0)
                                : java.io.File.separatorChar == '/' ? "file://" + locs.get(0) : locs.get(0);
                    }
                    persistMedia(m);
                    changed = true;
                }
            }
        }
        if (changed) notifyChanged();
    }

    /** Store cached local files for every album item (same order as urls). */
    public static synchronized void updateAlbumLocals(@Nullable String msgId, @Nullable java.util.List<String> locals) {
        if (msgId == null || locals == null || locals.isEmpty()) return;
        boolean changed = false;
        for (java.util.List<Msg> list : threads.values()) {
            for (Msg m : list) {
                if (msgId.equals(m.id)) {
                    m.albumMediaLocals = new java.util.ArrayList<>(locals);
                    String first = null;
                    for (String p : locals) if (p != null && !p.isEmpty()) { first = p; break; }
                    if (first != null) {
                        m.mediaLocalPath = first;
                        m.imageUri = first.startsWith("file://") || first.startsWith("content://")
                                ? first : "file://" + first;
                    }
                    persistMedia(m);
                    changed = true;
                }
            }
        }
        if (changed) notifyChanged();
    }

    /** Store one cached album file without dropping the others. */
    public static synchronized void updateAlbumLocal(@Nullable String msgId, int index, @NonNull String localPath) {
        if (msgId == null || index < 0) return;
        boolean changed = false;
        for (java.util.List<Msg> list : threads.values()) {
            for (Msg m : list) {
                if (msgId.equals(m.id)) {
                    int count = m.albumMediaUrls == null ? 0 : m.albumMediaUrls.size();
                    if (m.albumMediaLocals == null) m.albumMediaLocals = new java.util.ArrayList<>();
                    int need = Math.max(index + 1, count);
                    if (m.albumMediaLocals == null) m.albumMediaLocals = new java.util.ArrayList<>();
                    while (m.albumMediaLocals.size() < need) m.albumMediaLocals.add("");
                    m.albumMediaLocals.set(index, localPath);
                    if (index == 0) {
                        m.mediaLocalPath = localPath;
                        m.imageUri = localPath.startsWith("file://") || localPath.startsWith("content://")
                                ? localPath : "file://" + localPath;
                    }
                    persistMedia(m);
                    changed = true;
                }
            }
        }
        if (changed) notifyChanged();
    }

    private static void persistMedia(@NonNull Msg m) {
        if (appCtx == null) return;
        final Context ctx = appCtx;
        final com.haligali.messenger.db.MessageEntity e = toEntity(m);
        dbExecute("media upsert", () -> {
            try { AppDatabase.get(ctx).messages().upsert(e); } catch (Throwable t) { persistFailed("media upsert", e.id, t); }
        });
    }

    public static synchronized void updateUploadProgress(@Nullable String msgId, int percent, boolean uploading) {
        if (msgId == null) return;
        boolean changed = false;
        for (List<Msg> list : threads.values()) {
            for (Msg m : list) {
                if (msgId.equals(m.id)) {
                    m.uploadProgress = percent;
                    m.uploading = uploading;
                    changed = true;
                }
            }
        }
        if (changed) notifyChanged();
    }

    // ---- persistence ----
    private static void upsertConversationFor(String peer) {
        if (appCtx == null || peer == null) return;
        if (com.haligali.messenger.util.DeletedChatsStore.isDeleted(appCtx, peer)) return;
        try {
            ConversationEntity c = new ConversationEntity();
            c.peer = peer;
            c.title = titles.getOrDefault(peer, peer);
            ChatType t = types.get(peer);
            if (t == null) t = (peer.toLowerCase().startsWith("shop") || peer.contains("shop")) ? ChatType.SHOP : ChatType.DIRECT;
            c.type = t.name();
            List<Msg> list = threads.get(peer);
            Msg last = (list == null || list.isEmpty()) ? null : list.get(list.size()-1);
            c.lastMessage = last != null ? last.text : "";
            c.lastTimestamp = last != null ? last.timestamp : 0;
            c.encrypted = last != null && last.encrypted;
            c.isShop = (t == ChatType.SHOP) || peer.toLowerCase().contains("shop");
            c.unread = unreadCount(peer);
            c.mention = hasMention(peer);
            c.mentionCount = mentionCount(peer);
            final Context ctx = appCtx;
            final ConversationEntity entity = c;
            dbExecute("upsertConversation", () -> {
                try {
                    AppDatabase.get(ctx).conversations().upsert(entity);
                } catch (Throwable ex) {
                    com.haligali.messenger.util.DiagLog.w("STORE", "upsertConversation failed peer=" + entity.peer + ": " + ex);
                }
            });
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("STORE", "upsertConversation failed peer=" + peer + ": " + t);
        }
    }

    /**
     * Report a failed Room write.
     *
     * <p>Every one of these paths used to end in {@code catch (Throwable
     * ignored)}, so a broken schema, a killed process or a full disk produced a
     * chat that silently forgot messages after a restart — invisible in the
     * field log and impossible to diagnose from a user report. The in-memory
     * copy still renders, so the failure must at least be recorded.</p>
     */
    private static void persistFailed(String op, String id, Throwable t) {
        com.haligali.messenger.util.DiagLog.w("STORE", op + " failed id=" + id + ": " + t);
    }

    private static void dbInsert(Msg m) {
        if (appCtx == null || m == null) return;
        final Context ctx = appCtx;
        final MessageEntity entity = toEntity(m);
        dbExecute("dbInsert", () -> {
            try {
                AppDatabase.get(ctx).messages().insert(entity);
            } catch (android.database.sqlite.SQLiteConstraintException e) {
                // A constraint rejection is not transient: the row breaks the
                // schema (NOT NULL, foreign key, duplicate id on a path that does
                // not use REPLACE). Retrying would fail the same way, and the
                // in-memory copy keeps the message visible, so this is recorded
                // once as a schema bug rather than retried.
                com.haligali.messenger.util.DiagLog.e("STORE", "insert rejected by constraint id=" + entity.id
                        + " peer=" + entity.peer + ": " + e);
            } catch (Throwable t) {
                com.haligali.messenger.util.DiagLog.w("STORE", "dbInsert failed id=" + entity.id + ": " + t);
            }
        });
    }

    private static MessageEntity toEntity(Msg m) {
        MessageEntity e = new MessageEntity();
        e.id = m.id;
        e.peer = m.peer;
        e.outgoing = m.outgoing;
        e.text = m.text;
        e.encrypted = m.encrypted;
        e.timestamp = m.timestamp;
        e.imageUri = m.imageUri;
        e.status = m.status;
        e.edited = m.edited;
        e.deletedForAll = m.deletedForAll;
        e.replyToId = m.replyToId;
        e.replyPreview = m.replyPreview;
        e.quoteToId = m.quoteToId;
        e.quotePreview = m.quotePreview;
        e.forwardedFrom = m.forwardedFrom;
        e.mediaUrl = m.mediaUrl;
        e.mediaKey = m.mediaKey;
        e.mime = m.mime;
        e.fileName = m.fileName;
        e.durationMs = m.durationMs;
        e.mediaWidth = m.mediaWidth;
        e.mediaHeight = m.mediaHeight;
        e.waveform = m.waveform;
        e.mediaLocalPath = m.mediaLocalPath;
        e.mediaKind = m.mediaKind;
        // persist album lists as JSON arrays
        if (m.albumMediaUrls != null) {
            try {
                org.json.JSONArray arr = new org.json.JSONArray();
                for (String u : m.albumMediaUrls) arr.put(u);
                e.albumUrls = arr.toString();
            } catch (Throwable t) {
                // Only a value JSON cannot represent lands here (a non-string
                // element), which would corrupt the whole row if forced.
                e.albumUrls = null;
                com.haligali.messenger.util.DiagLog.w("STORE", "album urls not serializable id="
                        + m.id + ": " + t);
            }
        } else e.albumUrls = null;
        if (m.albumMediaKeys != null) {
            try {
                org.json.JSONArray arr = new org.json.JSONArray();
                for (String k : m.albumMediaKeys) arr.put(k);
                e.albumKeys = arr.toString();
            } catch (Throwable t) {
                e.albumKeys = null;
                com.haligali.messenger.util.DiagLog.w("STORE", "album keys not serializable id="
                        + m.id + ": " + t);
            }
        } else e.albumKeys = null;
        if (m.albumMediaLocals != null) {
            try {
                org.json.JSONArray arr = new org.json.JSONArray();
                for (String l : m.albumMediaLocals) arr.put(l == null ? "" : l);
                e.albumLocals = arr.toString();
            } catch (Throwable t) {
                e.albumLocals = null;
                com.haligali.messenger.util.DiagLog.w("STORE", "album locals not serializable id="
                        + m.id + ": " + t);
            }
        } else e.albumLocals = null;
        e.reactionUsers = m.reactionUsers;
        e.repostUsers = m.repostUsers;
        e.myReaction = m.myReaction;
        e.author = m.author;
        e.silent = m.silent;
        e.expiresAt = m.expiresAt;
        return e;
    }

    /**
     * Older builds stored the decryption placeholder with the protocol name
     * ("OMEMO decryption failed …"), which must not reach the user. Map such
     * stored texts to the current neutral string when a message is read, so
     * history renders exactly like fresh messages without a database rewrite.
     */
    private static String localizePlaceholder(String text) {
        if (text == null || !text.startsWith("\u26a0\ufe0f [")) return text;
        int res;
        if (text.contains("OMEMO decryption failed") || text.contains("не удалось расшифровать OMEMO")) {
            res = com.haligali.messenger.R.string.msg_omemo_decode_failed;
        } else if (text.contains("waiting for encryption key")
                || text.contains("ожидание ключа")) {
            res = com.haligali.messenger.R.string.msg_waiting_key;
        } else if (text.contains("could not be decrypted")) {
            res = com.haligali.messenger.R.string.msg_encrypted_undecodable;
        } else if (text.contains("could not decrypt")
                || text.contains("не удалось расшифровать")) {
            res = com.haligali.messenger.R.string.msg_omemo_decode_failed;
        } else if (text.contains("decryption failed")) {
            res = com.haligali.messenger.R.string.msg_decode_retry_tap;
        } else {
            return text;
        }
        String localized = com.haligali.messenger.util.Str.get(res);
        return localized == null || localized.isEmpty() ? text : localized;
    }

    private static Msg fromEntity(MessageEntity e) {
        Msg m = new Msg();
        m.id = e.id;
        m.peer = e.peer;
        m.outgoing = e.outgoing;
        m.text = localizePlaceholder(e.text);
        m.encrypted = e.encrypted;
        m.timestamp = e.timestamp;
        m.imageUri = e.imageUri;
        m.status = e.status;
        m.edited = e.edited;
        m.deletedForAll = e.deletedForAll;
        m.replyToId = e.replyToId;
                m.replyPreview = e.replyPreview;
        m.quoteToId = e.quoteToId;
        m.quotePreview = e.quotePreview;

        m.forwardedFrom = e.forwardedFrom;
        m.reactionUsers = e.reactionUsers;
        m.repostUsers = e.repostUsers;
        m.myReaction = e.myReaction == null ? "" : e.myReaction;
        m.liked = "\u2764\uFE0F".equals(m.myReaction);
        m.author = e.author;
        m.silent = e.silent;
        m.expiresAt = e.expiresAt;
        m.mediaUrl = e.mediaUrl;
        m.mediaKey = e.mediaKey;
        m.mime = e.mime;
        m.fileName = e.fileName;
        m.durationMs = e.durationMs;
        m.mediaWidth = e.mediaWidth;
        m.mediaHeight = e.mediaHeight;
        m.waveform = e.waveform;
        m.mediaLocalPath = e.mediaLocalPath;
        m.mediaKind = e.mediaKind;
        // restore album lists
        try {
            if (e.albumUrls != null && !e.albumUrls.isEmpty()) {
                org.json.JSONArray arr = new org.json.JSONArray(e.albumUrls);
                java.util.ArrayList<String> urls = new java.util.ArrayList<>();
                for (int i = 0; i < arr.length(); i++) urls.add(arr.optString(i));
                m.albumMediaUrls = urls;
            }
        } catch (Throwable t) {
            // A row written by a build that stored the wrong column type: the
            // message still renders, only its album list is lost.
            com.haligali.messenger.util.DiagLog.w("STORE", "bad album urls id=" + e.id + ": " + t);
        }
        try {
            if (e.albumKeys != null && !e.albumKeys.isEmpty()) {
                org.json.JSONArray arr = new org.json.JSONArray(e.albumKeys);
                java.util.ArrayList<String> keys = new java.util.ArrayList<>();
                for (int i = 0; i < arr.length(); i++) keys.add(arr.optString(i));
                m.albumMediaKeys = keys;
            }
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("STORE", "bad album keys id=" + e.id + ": " + t);
        }
        try {
            if (e.albumLocals != null && !e.albumLocals.isEmpty()) {
                org.json.JSONArray arr = new org.json.JSONArray(e.albumLocals);
                java.util.ArrayList<String> locals = new java.util.ArrayList<>();
                for (int i = 0; i < arr.length(); i++) locals.add(arr.optString(i));
                m.albumMediaLocals = locals;
            }
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("STORE", "bad album locals id=" + e.id + ": " + t);
        }
        return m;
    }

    private static synchronized void persistAll() {
        // Room is the source of truth and is written per message (addMessage ->
        // dbInsert). The legacy JSON blob is only an import fallback for
        // upgrades from old builds (see importLegacyJson); rewriting it on
        // every persist duplicated the whole database for no benefit.
        if (appCtx == null) return;
        try {
            // upsert conversations
            for (String peer : new ArrayList<>(threads.keySet())) upsertConversationFor(peer);
        } catch (Throwable t) {
            persistFailed("persist conversations", null, t);
        }
    }

    /** Start the first read from Room on a background thread. */
    private static synchronized void startLoad() {
        if (appCtx == null || loaded || loading) return;
        loading = true;
        final long gen = generation.get();
        Thread t = new Thread(() -> readAllFromRoom(gen), "chatstore-load");
        t.setDaemon(true);
        t.start();
    }

    /** Current store generation. Background account work captures this and aborts after a reset. */
    public static long currentGeneration() {
        return generation.get();
    }

    /** Read every stored message off the main thread, then merge it into memory. */
    private static void readAllFromRoom(long gen) {
        List<MessageEntity> all;
        try {
            all = AppDatabase.get(appCtx).messages().all();
        } catch (Throwable t) {
            synchronized (ChatStore.class) { if (generation.get() == gen) loading = false; }
            com.haligali.messenger.util.DiagLog.e("STORE", "load read failed attempt="
                    + loadAttempts + ": " + t);
            return;
        }
        boolean ok;
        synchronized (ChatStore.class) {
            // Account reset while Room was being read: discard the old user's rows.
            if (generation.get() != gen) return;
            ok = applyLoaded(all);
            loaded = ok;
            loading = false;
        }
        if (ok) notifyChanged();
    }

    /**
     * Wipe in-memory state and ignore already queued persistence work from the
     * previous account. Room is closed by {@link AccountDataReset}.
     */
    public static void reset() {
        synchronized (ChatStore.class) {
            threads.clear();
            titles.clear();
            types.clear();
            unread.clear();
            mentions.clear();
            typingUntil.clear();
            reconciledIds.clear();
            listeners.clear();
            activePeer = null;
            ownLocal = null;
            statuses.clear();
            customStatuses.clear();
            loaded = false;
            loading = false;
            loadAttempts = 0;
            batchDepth = 0;
            batchNotify = false;
            batchSortPeers.clear();
            batchInserts.clear();
            persistAt.set(0);
            generation.incrementAndGet();
        }
        // Drain tasks queued for the old generation; they self-skip, but the
        // barrier guarantees Room is not closed while one is still running.
        try {
            java.util.concurrent.Future<?> barrier = persistExecutor.submit(() -> { });
            barrier.get(2, java.util.concurrent.TimeUnit.SECONDS);
        } catch (Throwable ignored) {}
        try {
            ChatStoreFlows.setConversations(java.util.Collections.<Conversation>emptyList());
            ChatStoreFlows.onChanged();
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("STORE", "flow reset failed: " + t);
        }
    }

    /** Merge stored messages and conversations into the in-memory store. */
    private static synchronized boolean applyLoaded(List<MessageEntity> all) {
        if (appCtx == null) return false;
        loadAttempts++;
        boolean ok = true;
        // 1) load from Room
        try {
            AppDatabase db = AppDatabase.get(appCtx);
            // Edit/delete payloads leaked as plain messages by older builds
            // (OMEMO path stored decrypted HGEDIT1 verbatim). Collected in
            // the loop below, healed after every thread is loaded.
            java.util.List<String[]> pendingEdits = new java.util.ArrayList<>();
            java.util.List<String[]> pendingDels = new java.util.ArrayList<>();
            // HashSet instead of a linear scan per message: the old O(n^2)
            // duplicate check held the ChatStore lock for minutes on a large
            // history, freezing the UI and blocking XMPP/login/share calls.
            java.util.Set<String> seenIds = new java.util.HashSet<>();
            for (Map.Entry<String, List<Msg>> pre : threads.entrySet()) {
                String peerKey = pre.getKey() == null ? "" : pre.getKey();
                List<Msg> preList = pre.getValue();
                if (preList == null) continue;
                for (Msg x : preList) {
                    if (x != null && x.id != null) seenIds.add(peerKey + "\u0000" + x.id);
                }
            }
            for (int i = all.size()-1; i >= 0; i--) { // all() is DESC, we want ASC per thread
                Msg m = fromEntity(all.get(i));
                // Server room-lifecycle notices (events@host) are not chat messages.
                if (m.peer != null && isEventsPeer(m.peer)) {
                    if (m.id != null) { try { db.messages().deleteLocal(m.id); } catch (Throwable t) { persistFailed("load events purge", m.id, t); } }
                    continue;
                }
                // Never restore messages for a chat the user deleted.
                if (m.peer != null && com.haligali.messenger.util.DeletedChatsStore.isDeleted(appCtx, m.peer)) {
                    if (m.id != null) { try { db.messages().deleteLocal(m.id); } catch (Throwable t) { persistFailed("load deleted-chat purge", m.id, t); } }
                    continue;
                }
                // Never restore raw control stanzas accidentally stored as messages
                // by older builds (reaction/repost leak of 2026-12-11, build 685;
                // HGEDIT1 leak via the OMEMO receive path, healed below).
                if (m.text != null && (m.text.startsWith("HGREACT1:")
                        || m.text.startsWith("HGREPOST1:")
                        || m.text.startsWith("HGDEL1:")
                        || m.text.startsWith("HGCHANCFG1:")
                        || com.haligali.messenger.XmppManager.isClearControlBody(m.text)
                        || m.text.startsWith("HGEDIT1:"))) {
                    try {
                        if (m.text.startsWith("HGEDIT1:")) {
                            org.json.JSONObject p = new org.json.JSONObject(m.text.substring("HGEDIT1:".length()).trim());
                            String tid = p.optString("id", "");
                            String nt = p.optString("text", "");
                            if (!tid.isEmpty() && !nt.trim().isEmpty() && m.peer != null) {
                                pendingEdits.add(new String[]{m.peer, tid, nt});
                            }
                        } else if (m.text.startsWith("HGDEL1:")) {
                            String tid = m.text.substring("HGDEL1:".length()).trim();
                            if (!tid.isEmpty() && m.peer != null) pendingDels.add(new String[]{m.peer, tid});
                        }
                    } catch (Throwable t) {
                        // A malformed HGEDIT1/HGDEL1 payload from an older build:
                        // the row is dropped either way, the payload is only a hint.
                        com.haligali.messenger.util.DiagLog.w("STORE", "bad legacy control payload id="
                                + m.id + ": " + t);
                    }
                    if (m.id != null) { try { db.messages().deleteLocal(m.id); } catch (Throwable t) { persistFailed("load control purge", m.id, t); } }
                    continue;
                }
                // Never restore messages at/before a persistent per-chat clearing marker.
                // Outgoing messages are never hidden by the clear marker: a freshly
                // sent message must survive reload/re-render even with clock skew.
                if (!m.outgoing && m.peer != null
                        && com.haligali.messenger.util.ClearedStore.isCleared(appCtx, m.peer, m.timestamp)) {
                    if (m.id != null) { try { db.messages().deleteLocal(m.id); } catch (Throwable t) { persistFailed("load cleared purge", m.id, t); } }
                    continue;
                }
                List<Msg> list = threads.get(m.peer);
                if (list == null) { list = new ArrayList<>(); threads.put(m.peer, list); }
                // avoid dup: O(1) lookup via the per-peer id set instead of
                // scanning the growing thread list for every stored row.
                boolean dup = false;
                if (m.id != null) {
                    String key = (m.peer == null ? "" : m.peer) + "\u0000" + m.id;
                    dup = !seenIds.add(key);
                }
                if (!dup) list.add(m);
            }
            // sort each thread and purge duplicates left by older buggy builds
            for (Map.Entry<String, List<Msg>> e : new java.util.ArrayList<>(threads.entrySet())) {
                List<Msg> list = e.getValue();
                MsgOrder.sort(list);
                List<Msg> dups = HistoryDedupe.duplicates(list);
                if (!dups.isEmpty()) {
                    java.util.Set<Msg> drop = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
                    drop.addAll(dups);
                    java.util.ArrayList<Msg> clean = new java.util.ArrayList<>(list.size() - dups.size());
                    for (Msg m : list) if (!drop.contains(m)) clean.add(m);
                    if (appCtx != null) {
                        for (Msg m : dups) {
                            if (m.id != null) {
                                try { AppDatabase.get(appCtx).messages().deleteLocal(m.id); } catch (Throwable t) { persistFailed("load duplicate purge", m.id, t); }
                            }
                        }
                    }
                    threads.put(e.getKey(), clean);
                }
            }
            // Apply healed edit/delete payloads collected above. Runs before
            // the conversation preview recompute below so previews match.
            try {
                for (String[] ed : pendingEdits) {
                    Msg tgt = getMessage(ed[0], ed[1]);
                    if (tgt != null && !tgt.deletedForAll) editMessage(ed[0], ed[1], ed[2]);
                }
                for (String[] del : pendingDels) deleteMessageForAll(del[0], del[1]);
                if (!pendingEdits.isEmpty() || !pendingDels.isEmpty()) {
                    com.haligali.messenger.util.DiagLog.i("STORE", "healed leaked controls edits=" + pendingEdits.size() + " dels=" + pendingDels.size());
                }
            } catch (Throwable t) {
                persistFailed("legacy control heal", null, t);
            }
            // purge accidental self-chat threads
            if (ownLocal != null && !ownLocal.isEmpty()) {
                java.util.ArrayList<String> rm = new java.util.ArrayList<>();
                for (String peer : threads.keySet()) {
                    if (peer == null) continue;
                    // MUC channels share the localpart with the user but must not
                    // be purged as accidental self-chat threads.
                    if (peer.toLowerCase().contains("conference")) continue;
                    String p = peer.toLowerCase(); int at = p.indexOf('@');
                    String pl = at >= 0 ? p.substring(0, at) : p;
                    if (ownLocal.equals(pl)) rm.add(peer);
                }
                for (String peer : rm) { threads.remove(peer); titles.remove(peer); types.remove(peer); unread.remove(peer); mentions.remove(peer); statuses.remove(peer); }
            }
            List<ConversationEntity> convs = db.conversations().all();
            for (ConversationEntity c : convs) {
                if (c.peer == null || c.peer.isEmpty()) continue;
                if (com.haligali.messenger.util.DeletedChatsStore.isDeleted(appCtx, c.peer)) {
                    try { db.conversations().deleteByPeer(c.peer); } catch (Throwable t) { persistFailed("deleted conversation purge", c.peer, t); }
                    continue;
                }
                // Empty chats/channels persisted in conversations still need a thread
                // after restart; otherwise conversations() drops them until a message arrives.
                // Skip accidental self-chat threads, which are purged above.
                boolean self = false;
                if (ownLocal != null && !ownLocal.isEmpty() && !c.peer.toLowerCase().contains("conference")) {
                    String p = c.peer.toLowerCase();
                    int at = p.indexOf('@');
                    String pl = at >= 0 ? p.substring(0, at) : p;
                    if (ownLocal.equals(pl)) self = true;
                }
                if (!self && !threads.containsKey(c.peer)) threads.put(c.peer, new ArrayList<Msg>());
                // Preview/thread divergence guard: load-time purges (cleared or
                // deleted history) can empty a thread while the persisted
                // conversation preview still shows the old last message — the
                // chat list then promises messages the opened chat cannot show
                // (seen with @botfather). Recompute the preview from the
                // surviving thread; empty thread means empty preview.
                try {
                    List<Msg> th = threads.get(c.peer);
                    String alive = (th == null || th.isEmpty()) ? "" : th.get(th.size() - 1).text;
                    if (alive == null) alive = "";
                    if (!alive.equals(c.lastMessage == null ? "" : c.lastMessage)) {
                        c.lastMessage = alive;
                        c.lastTimestamp = (th == null || th.isEmpty()) ? 0 : th.get(th.size() - 1).timestamp;
                        try { db.conversations().upsert(c); } catch (Throwable t) { persistFailed("conversation repair", c.peer, t); }
                    }
                } catch (Throwable t) {
                    persistFailed("conversation repair loop", c == null ? null : c.peer, t);
                }
                if (c.title != null) titles.put(c.peer, c.title);
                try {
                    if (c.type != null) {
                        ChatType storedType = ChatType.valueOf(c.type);
                        // Heal old installs where imported Telegram chats were
                        // persisted as CHANNEL (read-only + comments row).
                        if (isBridgePeer(c.peer) && storedType != ChatType.GROUP) {
                            storedType = ChatType.GROUP;
                            c.type = ChatType.GROUP.name();
                            try { db.conversations().upsert(c); } catch (Throwable t) { persistFailed("bridge type repair", c.peer, t); }
                        }
                        types.put(c.peer, storedType);
                    }
                } catch (Throwable t) {
                    // A stored type this build does not know (downgrade): the
                    // chat is treated as a normal direct chat instead.
                    com.haligali.messenger.util.DiagLog.w("STORE", "unknown chat type " + c.type
                            + " peer=" + c.peer + ": " + t);
                }
                if (c.unread > 0) unread.put(c.peer, c.unread);
                int mc = c.mentionCount > 0 ? c.mentionCount : (c.mention ? 1 : 0);
                if (mc > 0) mentions.put(c.peer, mc);
            }
                    } catch (Throwable t) {
                        com.haligali.messenger.util.DiagLog.e("STORE", "load failed attempt=" + loadAttempts + ": " + t);
                        // Never leave the process thinking the cache is loaded after a
                        // failed read: that made messagesFor() return empty forever,
                        // which looked like the whole local history had vanished.
                        // The old "< 3 attempts" cap made the third failure
                        // permanent for the process lifetime: always allow the
                        // next init() to retry the read.
                        ok = false;
                    }
        try { purgeMarketThreads(); } catch (Throwable t) { persistFailed("market purge on load", null, t); }
        try { purgeEventsThreads(); } catch (Throwable t) { persistFailed("events purge on load", null, t); }
        try { migrateDeletedOnLoad(); } catch (Throwable t) { persistFailed("tombstone migration", null, t); }

        int totalMsgs = 0;
        for (List<Msg> l : threads.values()) if (l != null) totalMsgs += l.size();
        // 2) if Room has no messages at all, import the legacy JSON backup once.
        // Conversations still create empty thread entries, so the old
        // threads.isEmpty() check skipped this restore exactly when the message
        // table failed to load.
        if (totalMsgs == 0) {
            importLegacyJson();
            // persist imported into Room
            try {
                for (Map.Entry<String,List<Msg>> e : threads.entrySet()) {
                    for (Msg m : e.getValue()) dbInsert(m);
                    upsertConversationFor(e.getKey());
                }
            } catch (Throwable t) {
                // The import itself already succeeded in memory; a write
                // failure here means the next start re-imports the same blob.
                persistFailed("legacy import persist", null, t);
            }
        }
        try {
            int total = 0;
            for (List<Msg> l : threads.values()) total += l.size();
            com.haligali.messenger.util.DiagLog.i("STORE", "loaded threads=" + threads.size() + " messages=" + total);
        } catch (Throwable t) {
            // Only the counters can fail here; the load itself already ran.
            com.haligali.messenger.util.DiagLog.w("STORE", "load summary failed: " + t);
        }
        return ok;
    }

    private static synchronized void importLegacyJson() {
        if (appCtx == null) return;
        try {
            SharedPreferences sp = appCtx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
            String raw = sp.getString(KEY, null);
            if (raw == null || raw.isEmpty()) return;
            JSONObject root = new JSONObject(raw);
            JSONObject th = root.optJSONObject("threads");
            if (th != null) {
                Iterator<String> keys = th.keys();
                while (keys.hasNext()) {
                    String peer = keys.next();
                    JSONArray arr = th.optJSONArray(peer);
                    List<Msg> list = new ArrayList<>();
                    if (arr != null) {
                        for (int i = 0; i < arr.length(); i++) {
                            JSONObject o = arr.optJSONObject(i);
                            if (o == null) continue;
                            Msg m = new Msg();
                            m.id = o.optString("id", null);
                            m.peer = o.optString("peer", peer);
                            m.outgoing = o.optBoolean("out", false);
                            m.text = o.optString("text", "");
                            m.encrypted = o.optBoolean("enc", false);
                            m.timestamp = o.optLong("ts", 0L);
                            m.imageUri = o.optString("img", null);
                            if (m.imageUri != null && m.imageUri.isEmpty()) m.imageUri = null;
                            m.status = o.optInt("st", m.outgoing ? 1 : 0);
                            if (m.peer == null || m.outgoing
                                    || !com.haligali.messenger.util.ClearedStore.isCleared(appCtx, m.peer, m.timestamp)) {
                                list.add(m);
                            }
                        }
                    }
                    threads.put(peer, list);
                }
            }
            JSONObject ti = root.optJSONObject("titles");
            if (ti != null) {
                Iterator<String> keys = ti.keys();
                while (keys.hasNext()) { String k = keys.next(); titles.put(k, ti.optString(k, k)); }
            }
            JSONObject ty = root.optJSONObject("types");
            if (ty != null) {
                Iterator<String> keys = ty.keys();
                while (keys.hasNext()) { String k = keys.next(); try { types.put(k, ChatType.valueOf(ty.optString(k))); } catch (Throwable t) {
                    com.haligali.messenger.util.DiagLog.w("STORE", "legacy unknown chat type " + ty.optString(k) + " peer=" + k + ": " + t);
                } }
            }
            JSONObject un = root.optJSONObject("unread");
            if (un != null) {
                Iterator<String> keys = un.keys();
                while (keys.hasNext()) { String k = keys.next(); unread.put(k, un.optInt(k, 0)); }
            }
            JSONObject me = root.optJSONObject("mentions");
            if (me != null) {
                Iterator<String> keys = me.keys();
                while (keys.hasNext()) { String k = keys.next(); int v = me.optInt(k, me.optBoolean(k, false) ? 1 : 0); mentions.put(k, v); }
            }
        } catch (Throwable t) {
            // Legacy blob from an old build is best-effort; Room already holds
            // the authoritative copy, so a broken blob only skips the upgrade.
            com.haligali.messenger.util.DiagLog.w("STORE", "legacy json import failed: " + t);
        }
    }
}
