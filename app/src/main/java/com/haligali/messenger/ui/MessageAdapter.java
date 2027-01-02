package com.haligali.messenger.ui;

import androidx.annotation.Nullable;

import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.text.Spannable;
import android.text.SpannableString;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextPaint;
import android.text.Html;
import android.text.method.LinkMovementMethod;
import android.text.style.ClickableSpan;
import android.text.style.ForegroundColorSpan;
import android.text.style.URLSpan;
import android.text.util.Linkify;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.RelativeLayout;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;
import androidx.recyclerview.widget.RecyclerView;

import com.haligali.messenger.R;
import com.haligali.messenger.model.Msg;
import com.haligali.messenger.util.ReplyQuote;
import com.haligali.messenger.util.Usernames;
import com.haligali.messenger.util.VoicePlayer;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

public class MessageAdapter extends RecyclerView.Adapter<MessageAdapter.H> {
    public interface ActionListener {
        void onRetry(Msg msg);
        void onMessageAction(Msg msg, android.view.View anchor);
        void onReplyJump(String replyToId);
        void onLike(Msg msg, View anchor);
        default void onQuickReply(Msg msg) { onMessageAction(msg, null); }
        default void onQuickForward(Msg msg) { onMessageAction(msg, null); }
        default void onComment(Msg msg) {}
        default void onBotButton(Msg msg, String data) {}
        default void onPollVote(Msg msg, int optionIndex) {}
        default void onPostSeen(Msg msg) {}
        default void onThreadOpen(Msg msg) {}
        /** Tap on an undecryptable message placeholder (request key refresh / retry). */
        default void onDecryptRetry(Msg msg) {}
        /** Placeholder scrolled into view: retry silently (throttled by the host). */
        default void onDecryptRetryAuto(Msg msg) {}
    }
    public interface SelectionListener { void onSelectionChanged(int count); }
    public interface StickerPackListener { void onStickerPack(String link); }
    private StickerPackListener stickerPackListener;
    public void setStickerPackListener(@NonNull StickerPackListener l) { this.stickerPackListener = l; }
    /** Row tap in a reading feed (the wall): open the channel post. */
    public interface OpenListener { void onOpen(Msg msg); }
    private OpenListener openListener;
    public void setOpenListener(@NonNull OpenListener l) { this.openListener = l; }
    // The wall shows posts as wider cards than a one-to-one chat bubble.
    private boolean wallMode;
    public void setWallMode(boolean on) { this.wallMode = on; }
    // Comments screen: hide reply-quote blocks and the comment action itself.
    private boolean commentsMode;
    public void setCommentsMode(boolean on) { this.commentsMode = on; }
    // Group chat (MUC room): show the sender's name above incoming messages,
    // like the comments screen — in a group a bare bubble does not say who
    // wrote it. Channels keep their signature row instead.
    private boolean groupMode;
    public void setGroupMode(boolean on) { this.groupMode = on; }
    // Author name colors by room role (Discord-style): owner gold, admin
    // green, moderator blue; plain members keep the regular text color.
    private final java.util.Map<String, String> authorRoles = new java.util.HashMap<>();
    public void setAuthorRoles(@androidx.annotation.Nullable java.util.Map<String, String> roles) {
        authorRoles.clear();
        if (roles == null) return;
        for (java.util.Map.Entry<String, String> e : roles.entrySet()) {
            if (e.getKey() != null && e.getValue() != null) {
                authorRoles.put(e.getKey().toLowerCase(java.util.Locale.ROOT), e.getValue());
            }
        }
    }

    /** Handles taps on a web link-preview card (delegated to LinkPreviewViewHolder). */
    private static final LinkPreviewViewHolder.Listener LINK_PREVIEW_LISTENER =
            (anchor, url) -> {
                try {
                    if (openInternalLink(anchor.getContext(), url)) return;
                    String safe = normalizeExternalUrl(url);
                    if (safe == null) return;
                    Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(safe));
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    anchor.getContext().startActivity(i);
                } catch (Throwable ignored) {}
            };
    private static final SpacePreviewViewHolder.Listener SPACE_PREVIEW_LISTENER =
            (anchor, link) -> {
                try {
                    if (openInternalLink(anchor.getContext(), link)) return;
                    String safe = normalizeExternalUrl(link);
                    if (safe == null) return;
                    Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(safe));
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    anchor.getContext().startActivity(i);
                } catch (Throwable ignored) {}
            };
    // In comments mode top-level comments reply to the post (shown pinned at
    // the top of the screen, not as a quote); only a quote of another comment
    // renders as a quote block.
    private String threadPostId;
    public void setThreadPostId(@NonNull String postId) { this.threadPostId = postId; }

    /** Whether the quote block above this message should be drawn. */
    private boolean showsQuote(Msg m) {
        if (m == null) return false;
        if (m.quoteToId != null && !m.quoteToId.isEmpty()) return true;
        boolean has = (m.replyToId != null && !m.replyToId.isEmpty())
                || (m.replyPreview != null && !m.replyPreview.isEmpty());
        if (!has) return false;
        if (!commentsMode) return true;
        return m.replyToId != null && !m.replyToId.isEmpty()
                && (threadPostId == null || !m.replyToId.equals(threadPostId));
    }

    private static String quoteTargetId(Msg m) {
        return (m != null && m.quoteToId != null && !m.quoteToId.isEmpty())
                ? m.quoteToId : (m != null ? m.replyToId : null);
    }
    private android.content.Context hostContext;
    private final java.util.HashMap<String, Integer> footerState = new java.util.HashMap<>();
    // Poll votes live in PollStore, not on Msg: DiffUtil cannot see a vote
    // change, so keep the last rendered poll state and rebind changed rows.
    private final java.util.HashMap<String, String> pollState = new java.util.HashMap<>();
    // Reply quotes render data from the referenced message (media kind, caption,
    // deleted state), which DiffUtil cannot see on the quoting row. Keep a
    // signature of the target's rendered state and rebind when it changes.
    private final java.util.HashMap<String, String> quoteState = new java.util.HashMap<>();
    private final List<Msg> items = new ArrayList<>();
    // id -> (uploading ? 100000 : 0) + pct, as of the last setItems() call.
    private final java.util.HashMap<String, Integer> progressState = new java.util.HashMap<>();
    // Author headers ask vCard-temp for a missing sender photo at most once
    // per adapter instance (comments/groups can bind the same JID many times).
    private final java.util.Set<String> avatarFetchRequested = new java.util.HashSet<>();
    // Field snapshots taken at the previous setItems(). ChatStore mutates Msg
    // in place, so the old/new lists handed to DiffUtil share references that
    // already carry the new values — comparing snapshots is the only way
    // DiffUtil can see an edit/delete/status change and rebind the row.
    private final List<Object[]> contentSnapshots = new ArrayList<>();
    private final SimpleDateFormat fmt = new SimpleDateFormat("HH:mm", Locale.getDefault());
    private final SimpleDateFormat dayFmt = new SimpleDateFormat("d MMMM", Locale.getDefault());
    private static final java.util.regex.Pattern MENTION_RE =
            java.util.regex.Pattern.compile("(?<![A-Za-z0-9_])@([A-Za-z0-9_]{3,32})");
    private ActionListener actionListener;
    private SelectionListener selectionListener;
    private final java.util.LinkedHashSet<String> selectedIds = new java.util.LinkedHashSet<>();
    private final java.util.Set<String> expandedLongTextIds = new java.util.HashSet<>();
    // Decoded photos are cached: decoding the same file on every rebind made
    // scrolling stutter and the list look like it kept reloading.
    private static final android.util.LruCache<String, android.graphics.Bitmap> IMG_CACHE =
            new android.util.LruCache<String, android.graphics.Bitmap>(24) {
                @Override protected int sizeOf(String key, android.graphics.Bitmap value) { return 1; }
            };
    // Tiny 160px previews for the 40dp square inside reply quote cards.
    private static final android.util.LruCache<String, android.graphics.Bitmap> REPLY_IMG_CACHE =
            new android.util.LruCache<String, android.graphics.Bitmap>(16) {
                @Override protected int sizeOf(String key, android.graphics.Bitmap value) { return 1; }
            };
    /** Corner radius of a chat photo, in dp. */
    private static final int PHOTO_RADIUS_DP = 10;
    // Photos with the corner radius baked into their pixels. Clipping a child
    // view is ignored inside the software-layered bubble, so the corners are
    // cut in the bitmap itself and stay round on every device.
    private static final android.util.LruCache<String, android.graphics.Bitmap> ROUND_CACHE =
            new android.util.LruCache<String, android.graphics.Bitmap>(4) {
                @Override protected int sizeOf(String key, android.graphics.Bitmap value) { return 1; }
            };
    private boolean selectionMode = false;
    private String pulseId = null;
    /** First message that was unread when the chat opened (draws the unread divider). */
    private String firstUnreadId = null;

    public void setFirstUnreadId(@Nullable String id) {
        firstUnreadId = (id == null || id.isEmpty()) ? null : id;
    }
    // Adapter creation time: a touch stream that opened this screen can leak
    // into the new window with its original downTime, firing a spurious
    // long-press right after entering a chat. Ignore long-presses briefly.
    private final long createdAtMs = android.os.SystemClock.uptimeMillis();

    private boolean suppressSpuriousLongPress() {
        return android.os.SystemClock.uptimeMillis() - createdAtMs < 800;
    }

    /** True while the RecyclerView hosting this row is scrolling/settling.
     *  A long-press that somehow survived a scroll start (target switching,
     *  recycled holders, a fling) must never open a menu over a moving list. */
    private boolean isListScrolling(android.view.View v) {
        android.view.ViewParent p = v != null ? v.getParent() : null;
        while (p instanceof android.view.View) {
            if (p instanceof RecyclerView) {
                return ((RecyclerView) p).getScrollState() != RecyclerView.SCROLL_STATE_IDLE;
            }
            p = ((android.view.View) p).getParent();
        }
        return false;
    }
    private String playingId = null;
    public void setActionListener(@NonNull ActionListener l) { this.actionListener = l; }
    public void setSelectionListener(@NonNull SelectionListener l) { this.selectionListener = l; }

    public boolean isSelectionMode() { return selectionMode; }
    @Nullable public java.util.List<Msg> getSelected() {
        java.util.ArrayList<Msg> out = new java.util.ArrayList<>();
        for (Msg m : items) if (m.id != null && selectedIds.contains(m.id)) out.add(m);
        return out;
    }
    public void clearSelection() {
        selectionMode = false;
        selectedIds.clear();
        pulseId = null;
        notifyDataSetChanged();
        if (selectionListener != null) selectionListener.onSelectionChanged(0);
    }
    public void startSelection(@Nullable Msg m) {
        selectionMode = true;
        selectedIds.clear();
        if (m != null && m.id != null) { selectedIds.add(m.id); pulseId = m.id; }
        notifyDataSetChanged();
        if (selectionListener != null) selectionListener.onSelectionChanged(selectedIds.size());
    }
    public void toggleSelection(@Nullable Msg m) {
        if (m == null || m.id == null) return;
        if (selectedIds.contains(m.id)) selectedIds.remove(m.id);
        else selectedIds.add(m.id);
        if (selectedIds.isEmpty()) { selectionMode = false; pulseId = null; }
        notifyDataSetChanged();
        if (selectionListener != null) selectionListener.onSelectionChanged(selectedIds.size());
    }
    public void pulse(@Nullable Msg m) {
        // Rebind only the rows involved: notifyDataSetChanged() made the whole list
        // re-measure and could visibly jump while it settled.
        String previous = pulseId;
        pulseId = (m == null ? null : m.id);
        int was = indexOfId(previous);
        if (was >= 0) notifyItemChanged(was);
        int now = indexOfId(pulseId);
        if (now >= 0 && now != was) notifyItemChanged(now);
    }

    public void setItems(@Nullable List<Msg> msgs) {
        final java.util.List<Msg> old = new java.util.ArrayList<>(items);
        final java.util.List<Object[]> oldSnap = new java.util.ArrayList<>(contentSnapshots);
        final java.util.List<Msg> next = msgs != null ? new java.util.ArrayList<>(msgs) : new java.util.ArrayList<Msg>();
        // Diff instead of full rebuild to avoid scroll jumps / history reload flicker.
        // NOTE: items must stay the OLD list until dispatch (below).
        androidx.recyclerview.widget.DiffUtil.DiffResult diff = androidx.recyclerview.widget.DiffUtil.calculateDiff(new androidx.recyclerview.widget.DiffUtil.Callback() {
            @Override public int getOldListSize() { return old.size(); }
            @Override public int getNewListSize() { return next.size(); }
            @Override public boolean areItemsTheSame(int o, int n) {
                Msg a = old.get(o), b = next.get(n);
                if (a == null || b == null) return false;
                if (isStableId(a.id) && isStableId(b.id)) return a.id.equals(b.id);
                // Legacy-imported messages can carry a null/empty id. Comparing them by
                // id alone made every such row "the same item", so DiffUtil reported
                // bogus moves and rebounded the whole history.
                return sameFallbackIdentity(a, b);
            }
            @Override public boolean areContentsTheSame(int o, int n) {
                // Old side is a field snapshot from the previous setItems():
                // the live Msg objects were already mutated in place by the
                // store, so comparing them directly always says "same".
                if (o < 0 || o >= oldSnap.size() || !sameContent(oldSnap.get(o), next.get(n))) return false;
                // Grouping (spacing + hidden timestamp) depends on the neighbours, so a
                // message must rebind when its position inside a burst changes.
                return groupedWith(old, o, 1) == groupedWith(next, n, 1)
                        && groupedWith(old, o, -1) == groupedWith(next, n, -1);
            }
        });
        // Swap only now: the adapter data must still be the old list while
        // DiffUtil ops dispatch, otherwise RecyclerView applies old->new ops
        // to an already-new list and crashes during layout.
        diff.dispatchUpdatesTo(this);
        // Now swap to the new list after dispatch completes.
        items.clear();
        items.addAll(next);
        // Refresh snapshots so the NEXT diff compares against these values.
        contentSnapshots.clear();
        for (Msg nm : next) contentSnapshots.add(snapshotOf(nm));
        // Upload progress mutates the stored Msg in place, and DiffUtil compares
        // the very same instances (a == b), so a progress change alone never
        // rebinds the row: the overlay froze at its last bound value (99%) and
        // stayed after completion. Force-rebind rows whose state changed.
        java.util.HashMap<String, Integer> nowState = new java.util.HashMap<>();
        for (int i = 0; i < next.size(); i++) {
            Msg nm = next.get(i);
            if (nm == null || !isStableId(nm.id)) continue;
            int st = (nm.uploading ? 100000 : 0) + Math.max(0, nm.uploadProgress);
            nowState.put(nm.id, st);
            Integer was = progressState.get(nm.id);
            if (was != null && was.intValue() != st) notifyItemChanged(i);
        }
        progressState.clear();
        progressState.putAll(nowState);
        // Comment footers are derived from the discussion thread, not from the
        // post Msg itself, so DiffUtil cannot see count/visibility changes.
        java.util.HashMap<String, Integer> nowFooter = new java.util.HashMap<>();
        for (int i = 0; i < next.size(); i++) {
            Msg nm = next.get(i);
            if (nm == null || !isStableId(nm.id)
                    || !com.haligali.messenger.data.ChatStore.isChannel(nm.peer)) continue;
            boolean enabled = hostContext != null
                    && com.haligali.messenger.util.ChannelSettings.commentsMayShow(hostContext, nm.peer);
            int st = (enabled ? 1000000 : 0)
                    + (enabled ? com.haligali.messenger.data.ChatStore.commentCount(nm.peer, nm.id) : 0);
            nowFooter.put(nm.id, st);
            Integer was = footerState.get(nm.id);
            if (was != null && was.intValue() != st) notifyItemChanged(i);
        }
        footerState.clear();
        footerState.putAll(nowFooter);
        // Poll counts and this user's choice are stored outside Msg, so
        // DiffUtil reports the row unchanged after a vote and it would keep
        // showing the pre-vote state. Force-rebind rows whose poll changed.
        java.util.HashMap<String, String> nowPoll = new java.util.HashMap<>();
        for (int i = 0; i < next.size(); i++) {
            Msg nm = next.get(i);
            if (nm == null || !isStableId(nm.id)
                    || !com.haligali.messenger.util.Poll.isPoll(nm.text)) continue;
            String sig = pollSignature(nm);
            nowPoll.put(nm.id, sig);
            String was = pollState.get(nm.id);
            if (was != null && !was.equals(sig)) notifyItemChanged(i);
        }
        pollState.clear();
        pollState.putAll(nowPoll);
        // A reply quote's content lives on the referenced message, so editing
        // or deleting the original must rebind rows that quote it.
        java.util.HashMap<String, String> nowQuote = new java.util.HashMap<>();
        for (int i = 0; i < next.size(); i++) {
            Msg nm = next.get(i);
            if (nm == null || !isStableId(nm.id) || quoteTargetId(nm) == null) continue;
            String sig = quoteSignature(nm);
            if (sig.isEmpty()) continue;
            nowQuote.put(nm.id, sig);
            String was = quoteState.get(nm.id);
            if (was != null && !was.equals(sig)) notifyItemChanged(i);
        }
        quoteState.clear();
        quoteState.putAll(nowQuote);
    }

    private String quoteSignature(Msg m) {
        String qid = quoteTargetId(m);
        if (qid == null || qid.isEmpty()) return "";
        if (m.peer == null) return qid;
        Msg ref = com.haligali.messenger.data.ChatStore.getMessage(m.peer, qid);
        boolean deleted = ref != null ? ref.deletedForAll
                : com.haligali.messenger.data.ChatStore.isDeletedId(qid);
        if (ref == null) return qid + "|" + (deleted ? "1" : "0");
        return qid + "|" + (deleted ? "1" : "0") + "|" + ref.mediaKind
                + "|" + ref.fileName + "|" + ref.durationMs + "|" + ref.mediaLocalPath
                + "|" + ref.imageUri + "|" + ref.mediaUrl + "|" + ref.author + "|" + ref.text;
    }

    private String pollSignature(Msg m) {
        if (m == null) return "";
        int n = m.pollOptions != null ? m.pollOptions.size() : 0;
        if (n == 0) {
            com.haligali.messenger.util.Poll.Data d = com.haligali.messenger.util.Poll.parse(m.text);
            n = d == null ? 0 : d.options.size();
        }
        int[] counts = com.haligali.messenger.util.PollStore.counts(m.id, n);
        java.util.Set<Integer> mine = com.haligali.messenger.util.PollStore.votesOf(m.id, pollVoterKey);
        return java.util.Arrays.toString(counts) + "|"
                + com.haligali.messenger.util.PollStore.voters(m.id) + "|" + mine;
    }

    private static boolean isStableId(String id) { return id != null && !id.isEmpty(); }

    private static boolean sameFallbackIdentity(Msg a, Msg b) {
        return a.timestamp == b.timestamp && a.outgoing == b.outgoing
                && eq(a.peer, b.peer) && eq(a.text, b.text)
                && eq(a.mediaUrl, b.mediaUrl) && eq(a.mediaLocalPath, b.mediaLocalPath);
    }

    private static boolean sameMsg(Msg a, Msg b) {
        if (a == null || b == null) return false;
        return a.timestamp == b.timestamp && a.status == b.status && a.liked == b.liked && a.uploading == b.uploading
                && a.uploadProgress == b.uploadProgress && eq(a.text, b.text) && eq(a.mediaLocalPath, b.mediaLocalPath)
                && eq(a.mediaUrl, b.mediaUrl) && eq(a.imageUri, b.imageUri) && a.edited == b.edited && a.deletedForAll == b.deletedForAll
                && eq(a.reactionUsers, b.reactionUsers) && eq(a.myReaction, b.myReaction) && eq(a.repostUsers, b.repostUsers);
    }

    /** Snapshot of every field sameMsg() compares, taken before the store mutates the Msg. */
    private static Object[] snapshotOf(Msg m) {
        if (m == null) return null;
        return new Object[]{
                m.timestamp, m.status, m.liked, m.uploading, m.uploadProgress,
                m.text, m.mediaLocalPath, m.mediaUrl, m.imageUri,
                m.edited, m.deletedForAll, m.reactionUsers, m.myReaction, m.repostUsers};
    }

    private static boolean sameContent(Object[] snap, Msg m) {
        if (snap == null || m == null || snap.length != 14) return false;
        return eq(snap[0], m.timestamp) && eq(snap[1], m.status) && eq(snap[2], m.liked)
                && eq(snap[3], m.uploading) && eq(snap[4], m.uploadProgress)
                && eq(snap[5], m.text) && eq(snap[6], m.mediaLocalPath) && eq(snap[7], m.mediaUrl)
                && eq(snap[8], m.imageUri) && eq(snap[9], m.edited) && eq(snap[10], m.deletedForAll)
                && eq(snap[11], m.reactionUsers) && eq(snap[12], m.myReaction) && eq(snap[13], m.repostUsers);
    }

    private static boolean eq(Object a, Object b) { return a == null ? b == null : a.equals(b); }

    /** Rebind one row after a like toggled on its stored message. */
    public void refreshLike(@Nullable Msg m) {
        int pos = indexOfId(m == null ? null : m.id);
        if (pos >= 0) notifyItemChanged(pos);
    }

    public int indexOfId(@Nullable String id) {
        if (id == null) return -1;
        for (int i = 0; i < items.size(); i++) {
            Msg m = items.get(i);
            if (m != null && id.equals(m.id)) return i;
        }
        return -1;
    }

    @Nullable public Msg getItem(int pos) {
        if (pos < 0 || pos >= items.size()) return null;
        return items.get(pos);
    }

    @NonNull @Override public H onCreateViewHolder(@NonNull ViewGroup p, int vt) {
        View v = LayoutInflater.from(p.getContext()).inflate(R.layout.item_message, p, false);
        H h = new H(v);
        hostContext = p.getContext().getApplicationContext();
        // Instagram-style double-tap to like. Tracked manually on ACTION_DOWN:
        // the framework GestureDetector fed through a return-false bubble
        // listener missed second taps whenever a clickable/link child owned
        // the touch stream, so the heart never appeared. Raw coordinates make
        // taps on different children of the same bubble comparable.
        final long[] lastTapDownMs = {0L};
        final long[] lastSeenDownMs = {-1L};
        final float[] lastTapRaw = {0f, 0f};
        final String[] lastTapMsgId = {null};
        final java.util.function.Consumer<android.view.MotionEvent> tapTracker = event -> {
            if (event.getActionMasked() != android.view.MotionEvent.ACTION_DOWN) return;
            // One physical tap is delivered to every listening ancestor
            // (body -> card -> bubble). Without dedupe the SAME event was
            // counted twice and a single tap registered as a double-tap
            // like, mostly near the end of articles where several nested
            // listeners sit. Identical downTime = same physical tap.
            if (event.getDownTime() == lastSeenDownMs[0]) return;
            lastSeenDownMs[0] = event.getDownTime();
            // Never like across a recycle: taps must belong to one message.
            if (h.currentMsg == null || lastTapMsgId[0] == null
                    || !lastTapMsgId[0].equals(h.currentMsg.id)) {
                lastTapDownMs[0] = 0L;
                lastTapMsgId[0] = h.currentMsg == null ? null : h.currentMsg.id;
            }
            // Taps on actual links must not count toward a like.
            if (isTapOnLink(h, event)) {
                lastTapDownMs[0] = 0L;
                return;
            }
            // Tapping play/pause on a voice note must never count as a
            // double-tap like: quick play taps used to add a phantom heart.
            if (h.currentMsg != null && h.currentMsg.mediaKind != null
                    && ("voice".equals(h.currentMsg.mediaKind) || "audio".equals(h.currentMsg.mediaKind))) {
                lastTapDownMs[0] = 0L;
                return;
            }
            long now = event.getDownTime();
            float x = event.getRawX();
            float y = event.getRawY();
            boolean dbl = lastTapDownMs[0] != 0L
                    && now - lastTapDownMs[0] <= 400L
                    && Math.hypot(x - lastTapRaw[0], y - lastTapRaw[1]) <= 140f;
            lastTapDownMs[0] = dbl ? 0L : now;
            lastTapRaw[0] = x;
            lastTapRaw[1] = y;
            if (dbl && actionListener != null && h.currentMsg != null) {
                android.view.View anchor = (h.articleCard != null && h.articleCard.getVisibility() == android.view.View.VISIBLE)
                        ? h.articleCard : h.bubble;
                com.haligali.messenger.util.DiagLog.i("LIKE",
                        "double tap id=" + h.currentMsg.id + " peer=" + h.currentMsg.peer);
                actionListener.onLike(h.currentMsg, anchor);
            }
        };
        // A photo opened its viewer on the very first tap, so the second tap of a
        // fast double tap never reached the like gesture. On photos the detector now
        // owns every tap: single tap opens, double tap likes, long press shows menu.
        final android.view.GestureDetector photoGesture = new android.view.GestureDetector(v.getContext(),
                new android.view.GestureDetector.SimpleOnGestureListener() {
                    @Override public boolean onDoubleTap(android.view.MotionEvent e) {
                        if (selectionMode && h.currentMsg != null) { toggleSelection(h.currentMsg); return true; }
                        if (actionListener != null && h.currentMsg != null) actionListener.onLike(h.currentMsg, h.bubble);
                        return true;
                    }
                    @Override public boolean onSingleTapConfirmed(android.view.MotionEvent e) {
                        if (selectionMode && h.currentMsg != null) { toggleSelection(h.currentMsg); return true; }
                        if (h.currentMsg != null) open(h, h.currentMsg);
                        return true;
                    }
                    @Override public void onLongPress(android.view.MotionEvent e) {
                        // Same action a long press on the bubble performs.
                        // Articles keep their menu on the manual timer only.
                        if (h.currentMsg != null && com.haligali.messenger.util.Article.isArticle(h.currentMsg.text)) return;
                        if (suppressSpuriousLongPress()) return;
                        if (isListScrolling(v)) return;
                        Msg msg = h.currentMsg;
                        if (msg == null || actionListener == null) return;
                        com.haligali.messenger.util.UiHaptics.longPress(h.bubble);
                        if (selectionMode) { toggleSelection(msg); return; }
                        pulseId = msg.id;
                        int ap = h.getBindingAdapterPosition();
                        if (ap != RecyclerView.NO_POSITION) notifyItemChanged(ap);
                        if (msg.outgoing && msg.status < 0 && msg.status != Msg.STATUS_QUEUED) actionListener.onRetry(msg);
                        else actionListener.onMessageAction(msg, v);
                    }
                });
        android.view.View.OnTouchListener likeTouch = (view, event) -> { tapTracker.accept(event); return false; };
        android.view.View.OnTouchListener photoTouch = (view, event) -> { photoGesture.onTouchEvent(event); return true; };

        // Article long-press is timed manually in trackArticlePress()
        // (menu only after a deliberate ~600ms hold). The framework
        // long-press timeout raced quick taps into opening the menu:
        // GestureDetector and View long-click both use the device hold
        // delay, which can be far shorter than a normal tap.
        android.view.View.OnTouchListener articleTouch = (view, event) -> {
            tapTracker.accept(event);
            trackArticlePress(h, event);
            return false;
        };
        // Article cover photo: like a regular photo it owns every tap —
        // single tap opens it full-size in Android's image viewer, double
        // tap likes the article, long press shows the message menu.
        final android.view.GestureDetector articlePhotoGesture = new android.view.GestureDetector(v.getContext(),
                new android.view.GestureDetector.SimpleOnGestureListener() {
                    @Override public boolean onDoubleTap(android.view.MotionEvent e) {
                        if (selectionMode && h.currentMsg != null) { toggleSelection(h.currentMsg); return true; }
                        if (actionListener != null && h.currentMsg != null) {
                            android.view.View anchor = (h.articleCard != null && h.articleCard.getVisibility() == android.view.View.VISIBLE)
                                    ? h.articleCard : h.bubble;
                            actionListener.onLike(h.currentMsg, anchor);
                        }
                        return true;
                    }
                    @Override public boolean onSingleTapConfirmed(android.view.MotionEvent e) {
                        if (selectionMode && h.currentMsg != null) { toggleSelection(h.currentMsg); return true; }
                        Object tag = h.articleImage != null ? h.articleImage.getTag() : null;
                        if (tag instanceof String && !((String) tag).isEmpty()) {
                            openArticlePhoto(h.articleImage, (String) tag);
                        }
                        return true;
                    }
                    // Long-press menu: manual timer in trackArticlePress().
                });
        android.view.View.OnTouchListener articlePhotoTouch = (view, event) -> {
            articlePhotoGesture.onTouchEvent(event);
            trackArticlePress(h, event);
            return true;
        };
        h.likeTouchListener = likeTouch;
        h.articleTouchListener = articleTouch;
        h.photoTouchListener = photoTouch;
        h.articlePhotoTouchListener = articlePhotoTouch;
        // The item root itself must track the article press too. When the
        // touch starts on a gap/buttons area where only the root is clickable
        // (wall mode), the root becomes the touch target and MOVE/UP/CANCEL
        // never reach the child listeners — the 600ms timer then fired the
        // menu mid-scroll or after the finger was already gone. Tracking on
        // the root (articles only; other rows keep the framework long-press)
        // guarantees the UP/CANCEL that cancels the timer always lands.
        h.itemView.setOnTouchListener((view, event) -> {
            if (h.currentMsg != null && com.haligali.messenger.util.Article.isArticle(h.currentMsg.text)) {
                tapTracker.accept(event);
                trackArticlePress(h, event);
            }
            return false;
        });
        // Double tap anywhere on the bubble body, photo, file or voice row likes it.
        h.bubble.setOnTouchListener(likeTouch);
        // The card itself must track the press too: non-clickable children
        // report ACTION_DOWN to their listener but never see ACTION_UP (the
        // clickable card becomes the touch target), so a timer started on a
        // child would never be cancelled and the menu popped after any tap.
        if (h.articleCard != null) h.articleCard.setOnTouchListener(articleTouch);
        if (h.articleBody != null) h.articleBody.setOnTouchListener(articleTouch);
        if (h.articleTitle != null) h.articleTitle.setOnTouchListener(articleTouch);
        if (h.articleSource != null) h.articleSource.setOnTouchListener(articleTouch);
        if (h.articleSourceAvatar != null) h.articleSourceAvatar.setOnTouchListener(articleTouch);
        if (h.signature != null) h.signature.setOnTouchListener(likeTouch);
        if (h.articleMeta != null) h.articleMeta.setOnTouchListener(articleTouch);
        if (h.articleImage != null) h.articleImage.setOnTouchListener(articlePhotoTouch);
        if (h.articleMore != null) h.articleMore.setOnTouchListener(articleTouch);
        if (h.articleLock != null) h.articleLock.setOnTouchListener(articleTouch);
        if (h.articleCommentActionRow != null) h.articleCommentActionRow.setOnTouchListener(articleTouch);
        if (h.commentActionRow != null) h.commentActionRow.setOnTouchListener(likeTouch);
        if (h.image != null) h.image.setOnTouchListener(photoTouch);
        if (h.fileRow != null) h.fileRow.setOnTouchListener(photoTouch);
        if (h.voiceRow != null) h.voiceRow.setOnTouchListener(likeTouch);
        h.body.setAutoLinkMask(0);
        h.body.setLinksClickable(true);
        h.body.setMovementMethod(LinkMovementMethod.getInstance());
        // Tapping a message reveals hidden (spoiler) text; no extra menu.
        if (!h.body.hasOnClickListeners()) {
            h.body.setOnClickListener(view -> revealSpoilers(h.body));
        }
        return h;
    }

    private static void revealSpoilers(android.widget.TextView body) {
        if (body == null) return;
        CharSequence text = body.getText();
        if (!(text instanceof android.text.Spannable)) return;
        RichText.Spoiler[] spans = ((android.text.Spannable) text)
                .getSpans(0, text.length(), RichText.Spoiler.class);
        if (spans == null || spans.length == 0) return;
        for (RichText.Spoiler span : spans) span.reveal();
        body.invalidate();
    }

    @Override public void onBindViewHolder(@NonNull H h, int pos) {
        if (!boundHolders.contains(h)) boundHolders.add(h);
        try {
            bind(h, items.get(pos), pos);
        } catch (Throwable t) {
            // Не даём одному битому бот-сообщению уронить весь чат/приложение.
            try {
                com.haligali.messenger.util.DiagLog.e("CHAT",
                        "bind failed pos=" + pos + " id=" + (items.get(pos) != null ? items.get(pos).id : "null"), t);
            } catch (Throwable logErr) {
                android.util.Log.w("MessageAdapter", "bind fallback log failed", logErr);
            }
            try {
                if (h.body != null) {
                    h.body.setVisibility(View.VISIBLE);
                    h.body.setText(R.string.msg_render_failed);
                }
                if (h.bubble != null) h.bubble.setVisibility(View.VISIBLE);
            } catch (Throwable uiErr) {
                android.util.Log.w("MessageAdapter", "bind fallback ui failed", uiErr);
            }
        }
    }

    @Override public int getItemCount() { return items.size(); }


    private void renderBotButtons(H h, Msg m, org.json.JSONArray rows) {
        if (h.btnRow == null || rows == null) return;
        h.btnRow.removeAllViews();
        boolean any = false;
        try {
            float density = h.body.getContext().getResources().getDisplayMetrics().density;
            for (int r = 0; r < rows.length(); r++) {
                org.json.JSONArray rowArr = rows.optJSONArray(r);
                if (rowArr == null || rowArr.length() == 0) continue;
                android.widget.LinearLayout rowView = new android.widget.LinearLayout(h.body.getContext());
                rowView.setOrientation(android.widget.LinearLayout.HORIZONTAL);
                android.widget.LinearLayout.LayoutParams rowLp = new android.widget.LinearLayout.LayoutParams(
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
                rowLp.topMargin = (int) (8 * density);
                rowView.setLayoutParams(rowLp);
                for (int c = 0; c < rowArr.length(); c++) {
                    org.json.JSONObject b = rowArr.optJSONObject(c);
                    if (b == null) continue;
                    final String data = b.optString("data", "");
                    android.widget.TextView tv = new android.widget.TextView(h.body.getContext());
                    tv.setText(b.optString("text", data));
                    tv.setTextColor(android.graphics.Color.WHITE);
                    tv.setTextSize(14f);
                    tv.setGravity(android.view.Gravity.CENTER);
                    tv.setPadding((int) (12 * density), (int) (11 * density), (int) (12 * density), (int) (11 * density));
                    tv.setBackgroundResource(R.drawable.bg_voice_chip);
                    android.widget.LinearLayout.LayoutParams lp = new android.widget.LinearLayout.LayoutParams(
                            0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                    lp.setMarginStart((int) (3 * density));
                    lp.setMarginEnd((int) (3 * density));
                    tv.setLayoutParams(lp);
                    tv.setOnClickListener(v -> { if (actionListener != null) actionListener.onBotButton(m, data); });
                    rowView.addView(tv);
                    any = true;
                }
                if (rowView.getChildCount() > 0) h.btnRow.addView(rowView);
            }
        } catch (Throwable ignored) {}
        h.btnRow.setVisibility(any ? View.VISIBLE : View.GONE);
    }

    /**
     * Bot texts: plain multi-line text has no tags, and Html.fromHtml turns a
     * bare newline into a space, so line breaks become {@code <br>} first.
     * {@code <code>} is not in Android's HTML subset; it maps to {@code <tt>}
     * (monospace), which formatBody then makes tap-to-copy.
     */
    private static String prepareBodyHtml(String text) {
        if (text.indexOf('<') < 0) {
            return text.indexOf('\n') < 0 ? text : text.replace("\r\n", "\n").replace("\n", "<br>");
        }
        return text.replaceAll("(?i)<(/?)code\\b", "<$1tt");
    }

    /**
     * Tap on monospace text (tokens, commands, addresses) copies it, like in
     * Telegram. The clip is flagged sensitive so Android 13+ hides the
     * clipboard preview: bot tokens are passwords.
     */
    private static final class CopySpan extends android.text.style.ClickableSpan {
        private final String value;

        CopySpan(String value) { this.value = value == null ? "" : value; }

        @Override public void onClick(View widget) {
            if (value.isEmpty() || widget == null || widget.getContext() == null) return;
            try {
                android.content.Context ctx = widget.getContext();
                android.content.ClipboardManager cm = (android.content.ClipboardManager)
                        ctx.getSystemService(android.content.Context.CLIPBOARD_SERVICE);
                if (cm == null) return;
                android.content.ClipData clip = android.content.ClipData.newPlainText("hydra", value);
                if (android.os.Build.VERSION.SDK_INT >= 33) {
                    android.os.PersistableBundle extras = new android.os.PersistableBundle();
                    extras.putBoolean("android.content.extra.IS_SENSITIVE", true);
                    clip.getDescription().setExtras(extras);
                }
                cm.setPrimaryClip(clip);
                android.widget.Toast.makeText(ctx, R.string.copied, android.widget.Toast.LENGTH_SHORT).show();
            } catch (RuntimeException ignored) {
                // Clipboard unavailable: never crash the chat over a copy.
            }
        }

        @Override public void updateDrawState(android.text.TextPaint ds) {
            // Keep the bubble's text colour; a soft grey chip reads on light and dark bubbles.
            ds.setUnderlineText(false);
            ds.bgColor = 0x2E7F7F7F;
        }
    }

    private static final int LINK_COLOR_IN = 0xFF168ACD;
    private static final int LINK_COLOR_OUT = 0xFFA9E4FF;

    private static int linkColor(boolean outgoing) {
        return outgoing ? LINK_COLOR_OUT : LINK_COLOR_IN;
    }

    private CharSequence formatBody(String text) {
        return formatBody(text, false);
    }

    private CharSequence formatBody(String text, boolean outgoing) {
        if (text == null || text.isEmpty()) return "";
        text = prepareBodyHtml(text);
        final CharSequence rendered;
        try {
            rendered = Html.fromHtml(text, Html.FROM_HTML_MODE_LEGACY);
        } catch (Throwable t) {
            return text;
        }

        try {
            SpannableStringBuilder spanned = new SpannableStringBuilder(rendered);
            // Quotes use the app plate and multicolour bar, not Android's blue bar.
            android.text.style.QuoteSpan[] quoteSpans =
                    spanned.getSpans(0, spanned.length(), android.text.style.QuoteSpan.class);
            if (quoteSpans != null) {
                for (android.text.style.QuoteSpan span : quoteSpans) {
                    int qs = spanned.getSpanStart(span);
                    int qe = spanned.getSpanEnd(span);
                    int qf = spanned.getSpanFlags(span);
                    spanned.removeSpan(span);
                    if (qs >= 0 && qe > qs) spanned.setSpan(new RichText.Quote(false), qs, qe, qf);
                }
                // Html folds separator newlines into the quote span; trim them
                // and keep neighbouring quotes apart (see RichText).
                RichText.normalizeQuoteSpans(spanned);
            }
            java.util.Set<URLSpan> existingSpans = new java.util.HashSet<>();
            URLSpan[] before = spanned.getSpans(0, spanned.length(), URLSpan.class);
            if (before != null) {
                for (URLSpan span : before) existingSpans.add(span);
            }

            Linkify.addLinks(spanned, Linkify.WEB_URLS);

            URLSpan[] spans = spanned.getSpans(0, spanned.length(), URLSpan.class);
            if (spans != null) {
                for (URLSpan span : spans) {
                    int start = spanned.getSpanStart(span);
                    int end = spanned.getSpanEnd(span);
                    int flags = spanned.getSpanFlags(span);
                    if (start < 0 || end <= start || end > spanned.length()) continue;

                    String originalUrl = span.getURL();
                    if (originalUrl == null || originalUrl.trim().isEmpty()) continue;

                    String normalizeSource = originalUrl;
                    String shownMatch = spanned.subSequence(start, end).toString().trim();
                    boolean shownHasScheme = shownMatch.toLowerCase(Locale.ROOT).startsWith("http://")
                            || shownMatch.toLowerCase(Locale.ROOT).startsWith("https://");
                    boolean shownProtocollessWebMatch = shownMatch.indexOf('.') > 0
                            && !shownMatch.contains(" ") && !shownMatch.contains("\n")
                            && !shownMatch.toLowerCase(Locale.ROOT).startsWith("www.");
                    if (!existingSpans.contains(span)
                            && !shownHasScheme
                            && shownProtocollessWebMatch
                            && normalizeSource.toLowerCase(Locale.ROOT).startsWith("http://")) {
                        // Android's Linkify adds http:// itself. If the sent match has no
                        // protocol, normalize it to https:// instead of keeping the default.
                        normalizeSource = shownMatch;
                    }

                    String normalizedUrl = normalizeExternalUrl(normalizeSource);
                    if (normalizedUrl == null || normalizedUrl.isEmpty()) continue;

                    spanned.removeSpan(span);
                    spanned.setSpan(new ExternalUrlSpan(normalizedUrl, outgoing), start, end, flags);
                }
            }
            // Internal entity links (own channels/users/bots) render inside
            // the app as compact @name deep links that open the chat or
            // channel directly; the long URL form is only for sharing or
            // opening from the internet.
            try { shortenEntitySpans(spanned, outgoing); } catch (Throwable ignored) {}
            // Hidden text: the editor marks spoilers with a sentinel colour.
            ForegroundColorSpan[] colors = spanned.getSpans(0, spanned.length(), ForegroundColorSpan.class);
            if (colors != null) {
                for (ForegroundColorSpan color : colors) {
                    if (color.getForegroundColor() != RichText.SPOILER_COLOR) continue;
                    int cs = spanned.getSpanStart(color);
                    int ce = spanned.getSpanEnd(color);
                    int cf = spanned.getSpanFlags(color);
                    spanned.removeSpan(color);
                    if (cs >= 0 && ce > cs) spanned.setSpan(new RichText.Spoiler(), cs, ce, cf);
                }
            }
            // @username mentions: accent-bold highlight (word-boundary aware),
            // tappable when the user/channel is known locally.
            try {
                java.util.regex.Matcher mm = Usernames.MENTION_RE.matcher(spanned);
                // Collect mentions first (type, position) to process in reverse order
                java.util.List<MentionInfo> mentions = new java.util.ArrayList<>();
                while (mm.find()) {
                    int s = mm.start(), e = mm.end();
                    if (s >= 0 && e > s && e <= spanned.length()) {
                        String mentionText = mm.group();
                        String peer = resolveMentionPeer(mentionText);
                        String typeIcon = "";
                        if (peer != null) {
                            if (com.haligali.messenger.util.Usernames.isBot(peer)) typeIcon = " 🤖";
                            else {
                                com.haligali.messenger.model.ChatType t = com.haligali.messenger.data.ChatStore.typeOf(peer);
                                if (t == com.haligali.messenger.model.ChatType.CHANNEL) typeIcon = " 📢";
                                else if (t == com.haligali.messenger.model.ChatType.GROUP) typeIcon = " 👥";
                                else typeIcon = " 👤";
                            }
                        }
                        mentions.add(new MentionInfo(s, e, typeIcon));
                    }
                }
                // Process in reverse order to insert type icons without shifting indices
                for (int i = mentions.size() - 1; i >= 0; i--) {
                    MentionInfo mi = mentions.get(i);
                    if (!mi.typeIcon.isEmpty()) {
                        spanned.insert(mi.end, mi.typeIcon);
                    }
                }
                // Re-run matcher on modified spanned for actual span application
                java.util.regex.Matcher mm2 = Usernames.MENTION_RE.matcher(spanned);
                while (mm2.find()) {
                    int s = mm2.start(), e = mm2.end();
                    if (s >= 0 && e > s && e <= spanned.length()) {
                        spanned.setSpan(new ForegroundColorSpan(linkColor(outgoing)), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                        spanned.setSpan(new android.text.style.StyleSpan(android.graphics.Typeface.BOLD), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                        boolean hasLink = spanned.getSpans(s, e, URLSpan.class).length > 0;
                        if (!hasLink) {
                            String peer = resolveMentionPeer(mm2.group());
                            if (peer != null) {
                                spanned.setSpan(new MentionSpan(peer, outgoing), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {}

            // Monospace runs (<code>/<tt>) copy themselves on tap. A link or
            // mention span inside would win the tap, so those are dropped there.
            try {
                android.text.style.TypefaceSpan[] mono =
                        spanned.getSpans(0, spanned.length(), android.text.style.TypefaceSpan.class);
                if (mono != null) {
                    for (android.text.style.TypefaceSpan span : mono) {
                        if (!"monospace".equals(span.getFamily())) continue;
                        int ms = spanned.getSpanStart(span);
                        int me = spanned.getSpanEnd(span);
                        if (ms < 0 || me <= ms || me > spanned.length()) continue;
                        String value = spanned.subSequence(ms, me).toString().trim();
                        if (value.isEmpty()) continue;
                        android.text.style.ClickableSpan[] clash =
                                spanned.getSpans(ms, me, android.text.style.ClickableSpan.class);
                        if (clash != null) {
                            for (android.text.style.ClickableSpan c : clash) spanned.removeSpan(c);
                        }
                        spanned.setSpan(new CopySpan(value), ms, me, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    }
                }
            } catch (Throwable ignored) {}
            return spanned;
        } catch (Throwable t) {
            // Keep the old rendered text if linkification is unavailable; the
            // message itself must never disappear because a link is malformed.
            return rendered;
        }
    }

    /** Normalize web links for Android's external ACTION_VIEW handler. */
    private static String normalizeExternalUrl(String value) {
        return com.haligali.messenger.util.SafeUrl.normalizeExternal(value);
    }

    /** Web links leave Hydra and open in an external browser. */
    private static final class ExternalUrlSpan extends URLSpan {
        private final boolean outgoing;
        ExternalUrlSpan(String url, boolean outgoing) { super(url); this.outgoing = outgoing; }

        @Override public void updateDrawState(TextPaint ds) {
            super.updateDrawState(ds);
            ds.setColor(linkColor(outgoing));
            ds.setUnderlineText(false);
        }

        @Override public void onClick(View widget) {
            String target = normalizeExternalUrl(getURL());
            if (target == null || target.isEmpty() || widget == null || widget.getContext() == null) return;
            try {
                Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(target));
                intent.addCategory(Intent.CATEGORY_BROWSABLE);
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                widget.getContext().startActivity(intent);
            } catch (android.content.ActivityNotFoundException ignored) {
                // No installed handler; never crash the chat.
            } catch (SecurityException ignored) {
                // A protected external handler is not a reason to lose the message.
            } catch (RuntimeException ignored) {
                // Malformed external links should remain readable.
            }
        }
    }

    // Own entity URLs: https://hydrachat.online/(c|join|chat|u|b|s)/<name> (old
    // hydra/xmpp.h2onetwork.pro links still recognised), external subdomain
    // links (<name>.member/.channel/.bot/.app.hydrachat.online) and hydra://
    // forms. Inside the app every one of them reads as @name; the deep link
    // underneath stays exactly as designed.
    private static final java.util.regex.Pattern ENTITY_URL_RE = java.util.regex.Pattern.compile(
            "^(?:https?://)?(?:hydrachat\\.online|panel\\.hydrachat\\.online|(?:hydra|xmpp)\\.h2onetwork\\.pro)/(c|join|chat|u|b|s|my_space)/([a-z0-9._-]+)"
                    + "|^hydra://(c|join|chat|u|b|s|my_space)/([a-z0-9._-]+)",
            java.util.regex.Pattern.CASE_INSENSITIVE);

    private static final java.util.regex.Pattern ENTITY_TEXT_RE = java.util.regex.Pattern.compile(
            "(?:https?://)?(?:hydrachat\\.online|panel\\.hydrachat\\.online|(?:hydra|xmpp)\\.h2onetwork\\.pro)/(?:c|join|chat|u|b|s|my_space)/([a-z0-9._-]+)"
                    + "|hydra://(?:c|join|chat|u|b|s|my_space)/([a-z0-9._-]+)",
            java.util.regex.Pattern.CASE_INSENSITIVE);

    private static final java.util.regex.Pattern ENTITY_SUBDOMAIN_URL_RE = java.util.regex.Pattern.compile(
            "^(?:https?://)?([a-z0-9][a-z0-9._-]*[a-z0-9])\\.(member|channel|bot|app)\\.hydrachat\\.online(?:/[^\\s]*)?$",
            java.util.regex.Pattern.CASE_INSENSITIVE);

    private static final java.util.regex.Pattern ENTITY_SUBDOMAIN_TEXT_RE = java.util.regex.Pattern.compile(
            "(?:https?://)?([a-z0-9][a-z0-9._-]*[a-z0-9])\\.(member|channel|bot|app)\\.hydrachat\\.online(?![a-z0-9.-])",
            java.util.regex.Pattern.CASE_INSENSITIVE);

    private static final java.util.regex.Pattern STICKERPACK_TEXT_RE = java.util.regex.Pattern.compile(
            "(?:hydra|hydra)://stickerpack\\?[^\\s]*",
            java.util.regex.Pattern.CASE_INSENSITIVE);

    /** "@name" label for a sticker-pack deep link (inline packs name themselves). */
    private static String stickerPackLabel(String url) {
        try {
            com.haligali.messenger.util.StickerStore.Pack pack =
                    com.haligali.messenger.util.StickerStore.fromDeepLinkInline(url);
            if (pack != null && pack.name != null) {
                String slug = pack.name.trim().toLowerCase(Locale.ROOT)
                        .replaceAll("[^a-z0-9_]+", "_").replaceAll("^_+|_+$", "");
                if (!slug.isEmpty()) return "@" + slug;
            }
        } catch (Throwable ignored) {}
        return "@stickerpack";
    }

    /** "@name" label for an own entity URL, or null for external links. */
    private static String entityShortLabel(String url) {
        if (url == null) return null;
        String trimmed = url.trim();
        java.util.regex.Matcher sm = ENTITY_SUBDOMAIN_URL_RE.matcher(trimmed);
        if (sm.find() && sm.group(1) != null && !sm.group(1).isEmpty()) {
            return "@" + sm.group(1).toLowerCase(Locale.ROOT);
        }
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.startsWith("hydra://stickerpack") || lower.startsWith("haligali://stickerpack")) {
            return stickerPackLabel(trimmed);
        }
        java.util.regex.Matcher m = ENTITY_URL_RE.matcher(trimmed);
        if (!m.find()) return null;
        String name = m.group(2) != null ? m.group(2) : m.group(4);
        if (name == null || name.isEmpty()) return null;
        return "@" + name.toLowerCase(Locale.ROOT);
    }

    /**
     * Replace own entity URL spans with compact @name internal deep links.
     * Back-to-front so replacements do not shift earlier offsets.
     */
    private static void shortenEntitySpans(SpannableStringBuilder spanned) {
        shortenEntitySpans(spanned, false);
    }

    private static void shortenEntitySpans(SpannableStringBuilder spanned, boolean outgoing) {
        if (spanned == null) return;
        URLSpan[] all = spanned.getSpans(0, spanned.length(), URLSpan.class);
        if (all == null) return;
        for (int idx = all.length - 1; idx >= 0; idx--) {
            URLSpan span = all[idx];
            String label = entityShortLabel(span.getURL());
            if (label == null) continue;
            int s = spanned.getSpanStart(span);
            int e = spanned.getSpanEnd(span);
            int f = spanned.getSpanFlags(span);
            if (s < 0 || e <= s || e > spanned.length()) continue;
            spanned.removeSpan(span);
            spanned.replace(s, e, label);
            spanned.setSpan(new InternalEntitySpan(span.getURL(), outgoing), s, s + label.length(), f);
        }
    }

    /** Plain-text form of entity shortening (quote previews). */
    static String shortenEntityLinks(String text) {
        if (text == null || text.isEmpty()) return text;
        // Sticker-pack deep links first: their ?d= payload must not be
        // mistaken for a subdomain or path entity by the later passes.
        try {
            java.util.regex.Matcher sm = STICKERPACK_TEXT_RE.matcher(text);
            StringBuffer ssb = null;
            while (sm.find()) {
                if (ssb == null) ssb = new StringBuffer();
                sm.appendReplacement(ssb, java.util.regex.Matcher.quoteReplacement(stickerPackLabel(sm.group())));
            }
            if (ssb != null) {
                sm.appendTail(ssb);
                text = ssb.toString();
            }
        } catch (Throwable ignored) {}
        text = shortenEntityText(text, ENTITY_TEXT_RE, true);
        text = shortenEntityText(text, ENTITY_SUBDOMAIN_TEXT_RE, false);
        return text;
    }

    private static String shortenEntityText(String text, java.util.regex.Pattern pattern, boolean twoGroups) {
        java.util.regex.Matcher m = pattern.matcher(text);
        StringBuffer sb = null;
        while (m.find()) {
            String name = twoGroups
                    ? (m.group(1) != null ? m.group(1) : m.group(2))
                    : m.group(1);
            if (name == null || name.isEmpty()) continue;
            if (sb == null) sb = new StringBuffer();
            m.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(
                    "@" + name.toLowerCase(Locale.ROOT)));
        }
        if (sb == null) return text;
        m.appendTail(sb);
        return sb.toString();
    }

    /** Own entity (@channel/@user) link: opens inside the app, never the browser. */
    private static final class InternalEntitySpan extends URLSpan {
        private final boolean outgoing;
        InternalEntitySpan(String url, boolean outgoing) { super(url); this.outgoing = outgoing; }

        @Override public void onClick(View widget) {
            try {
                if (widget != null && widget.getContext() != null
                        && openInternalLink(widget.getContext(), getURL())) return;
            } catch (Throwable ignored) {}
            // Internal target unavailable: fall back to the browser landing.
            try {
                String safe = normalizeExternalUrl(getURL());
                if (safe == null) return;
                Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(safe));
                intent.addCategory(Intent.CATEGORY_BROWSABLE);
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                widget.getContext().startActivity(intent);
            } catch (Throwable ignored) {}
        }

        @Override public void updateDrawState(TextPaint ds) {
            super.updateDrawState(ds);
            ds.setColor(linkColor(outgoing));
            ds.setUnderlineText(false);
        }
    }

    /** Resolve an "@name" mention to a local peer JID, or null when unknown. */
    private static String resolveMentionPeer(String mention) {
        try {
            if (mention == null || mention.length() < 2) return null;
            String name = mention.substring(1).trim().toLowerCase(Locale.ROOT);
            if (name.isEmpty()) return null;
            String room = name + "@conference.localhost";
            String user = name + "@localhost";
            boolean roomKnown = com.haligali.messenger.data.ChatStore.hasConversation(room);
            boolean userKnown = com.haligali.messenger.data.ChatStore.hasConversation(user);
            if (roomKnown && userKnown) {
                com.haligali.messenger.model.ChatType t =
                        com.haligali.messenger.data.ChatStore.typeOf(room);
                return (t == com.haligali.messenger.model.ChatType.CHANNEL
                        || t == com.haligali.messenger.model.ChatType.GROUP) ? room : user;
            }
            if (roomKnown) return room;
            if (userKnown) return user;
            if (Usernames.isBot(user)) return user;
        } catch (Throwable ignored) {}
        return null;
    }

    /** @mention of a known user/channel: opens that chat. */
    private static final class MentionSpan extends ClickableSpan {
        private final String peer;
        private final boolean outgoing;
        MentionSpan(String peer, boolean outgoing) { this.peer = peer; this.outgoing = outgoing; }

        @Override public void onClick(View widget) {
            try {
                Context ctx = widget.getContext();
                String title = com.haligali.messenger.data.ChatStore.titleFor(peer);
                if (title == null || title.isEmpty()) {
                    title = com.haligali.messenger.XmppManager.displayName(peer);
                }
                Intent i = new Intent(ctx, ChatKitChatActivity.class);
                i.putExtra(ChatActivity.EXTRA_PEER, peer);
                i.putExtra(ChatActivity.EXTRA_TITLE, title);
                ctx.startActivity(i);
            } catch (Throwable ignored) {}
        }

        @Override public void updateDrawState(TextPaint ds) {
            ds.setColor(linkColor(outgoing));
            ds.setUnderlineText(false);
        }
    }

    /** Helper class for mention type icon insertion. */
    private static class MentionInfo {
        final int start, end;
        final String typeIcon;
        MentionInfo(int s, int e, String icon) { start = s; end = e; typeIcon = icon; }
    }

    private void bind(H h, Msg m, int pos) {
        // Channel posts report one view per device on first render.
        try {
            if (m != null && !m.outgoing && m.id != null
                    && com.haligali.messenger.data.ChatStore.isChannel(m.peer)
                    && com.haligali.messenger.util.ViewStore.claimSeen(h.itemView.getContext(), m.id)) {
                if (actionListener != null) actionListener.onPostSeen(m);
            }
        } catch (Throwable ignored) {}
        h.currentMsg = m;
        h.itemView.setTag(m);
        // ItemTouchHelper swipe-to-reply must never leave a recycled row parked
        // off-screen on the right edge.
        h.itemView.setTranslationX(0f);
        h.itemView.setAlpha(1f);
        h.itemView.clearAnimation();
        Context ctx = h.itemView.getContext();
        int maxBubbleW = (int) (h.itemView.getResources().getDisplayMetrics().widthPixels
                * (wallMode ? 0.84f : 0.74f));
        h.body.setMaxWidth(maxBubbleW);
        if (h.replyPreview != null) h.replyPreview.setMaxWidth(maxBubbleW);
        if (h.fileName != null) h.fileName.setMaxWidth(maxBubbleW);
        LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) h.bubble.getLayoutParams();
        boolean out = m.outgoing;
        lp.gravity = out ? Gravity.END : Gravity.START;
        // Wrap to content; max width is enforced by body/media constraints.
        lp.width = LinearLayout.LayoutParams.WRAP_CONTENT;
        // A recycled row must not keep a height from an earlier message.
        lp.height = LinearLayout.LayoutParams.WRAP_CONTENT;
        h.bubble.setLayoutParams(lp);
        // A quote no longer forces a minimum bubble width: the compact card and
        // the reply text decide the bubble width together.
        h.bubble.setMinimumWidth(0);
        h.bubble.setBackground(new BubbleDrawable(ctx, out,
                ContextCompat.getColor(ctx, out ? R.color.hg_bubble_out : R.color.hg_bubble_in),
                ContextCompat.getColor(ctx, out ? R.color.hg_bubble_out_end : R.color.hg_bubble_in_end)));
        h.bubble.setClipToOutline(true);
        h.bubble.setElevation(dp(h, 2));
        h.bubble.setLayerType(View.LAYER_TYPE_SOFTWARE, null);
        // align content (esp. narrow/vertical photos) to sender side
        int contentGravity = out ? Gravity.END : Gravity.START;
        if (h.imageWrap != null) {
            android.view.ViewGroup.LayoutParams ip = h.imageWrap.getLayoutParams();
            if (ip instanceof android.widget.LinearLayout.LayoutParams) {
                ((android.widget.LinearLayout.LayoutParams) ip).gravity = contentGravity;
                h.imageWrap.setLayoutParams(ip);
            }
        }
        if (h.image != null) {
            h.image.setScaleType(android.widget.ImageView.ScaleType.FIT_CENTER);
            android.view.ViewGroup.LayoutParams iv = h.image.getLayoutParams();
            if (iv instanceof android.widget.FrameLayout.LayoutParams) {
                ((android.widget.FrameLayout.LayoutParams) iv).gravity = contentGravity;
                h.image.setLayoutParams(iv);
            }
        }
        if (m.deletedForAll) {
            h.bubble.setBackground(new BubbleDrawable(ctx, out,
                    ContextCompat.getColor(ctx, R.color.hg_surface_2),
                    ContextCompat.getColor(ctx, R.color.hg_surface_2)));
            h.bubble.setClipToOutline(true);
            h.bubble.setElevation(dp(h, 2));
            h.bubble.setLayerType(View.LAYER_TYPE_SOFTWARE, null);
        }
        h.bubble.setHapticFeedbackEnabled(true);
        h.itemView.setHapticFeedbackEnabled(true);

        // Date separator (XEP-0313/MAM context: group by day)
        boolean showDate = false;
        if (m.timestamp > 0) {
            if (pos == 0) showDate = true;
            else {
                Msg prev = items.get(pos - 1);
                showDate = !sameDay(prev.timestamp, m.timestamp);
            }
        }
        if (showDate) {
            h.dateSeparator.setVisibility(View.VISIBLE);
            h.dateSeparator.setText(formatDay(h.itemView.getContext(), m.timestamp));
        } else {
            h.dateSeparator.setVisibility(View.GONE);
        }
        // "Unread messages" divider above the first message that was unread
        // when the chat opened (Telegram/Discord style start-of-unread marker).
        if (h.unreadSeparator != null) {
            boolean showUnread = m.id != null && !m.id.isEmpty() && m.id.equals(firstUnreadId);
            h.unreadSeparator.setVisibility(showUnread ? View.VISIBLE : View.GONE);
        }

        // Group consecutive messages from the same sender: tighter gaps and a single
        // timestamp under the last bubble instead of one under every message.
        boolean groupedPrev = groupedWith(items, pos, -1);
        h.itemView.setPadding(0, dp(h, groupedPrev ? 1 : 3), 0, dp(h, 3));

        // Selection mode visuals
        boolean selected = m.id != null && selectedIds.contains(m.id);
        boolean pulsed = m.id != null && m.id.equals(pulseId);
        if (h.selectCheck != null) {
            h.selectCheck.setVisibility(selectionMode ? View.VISIBLE : View.GONE);
            h.selectCheck.setImageResource(selected ? R.drawable.ic_check_circle_on : R.drawable.ic_check_circle_off);
        }
        // Multi-select: translucent blue highlight behind the whole message row.
        if (selectionMode && selected) {
            h.itemView.setBackgroundResource(R.drawable.bg_message_selected);
        } else {
            h.itemView.setBackgroundColor(0x00000000);
        }
        stopPulse(h);
        h.bubble.setAlpha(1f);
        h.bubble.setScaleX(1f);
        h.bubble.setScaleY(1f);
        if (pulsed && !selected) {
            h.bubble.animate().cancel();
            h.bubble.setScaleX(0.96f);
            h.bubble.setScaleY(0.96f);
            h.bubble.setAlpha(0.7f);
            h.bubble.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(260).start();
        }

        // Text and controls follow the bubble role instead of being hard-coded.
        int bubbleText = ContextCompat.getColor(ctx, out ? R.color.hg_bubble_out_text : R.color.hg_text);
        h.body.setTextColor(bubbleText);
        // The user font scale is applied app-wide through ThemePrefs.applyFontScale
        // (Configuration.fontScale), so the base message size is fixed here to avoid
        // scaling the message text twice.
        h.body.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15f);
        h.fileName.setTextColor(bubbleText);
        h.voiceDuration.setTextColor(bubbleText);
        h.voiceSpeed.setTextColor(Color.WHITE);
        h.meta.setTextColor(ContextCompat.getColor(ctx,
                out ? R.color.hg_meta_on_primary : R.color.hg_text_2));
        h.voicePlay.setBackgroundResource(R.drawable.bg_voice_btn);

        // reset
        h.imageWrap.setVisibility(View.GONE);
        stopInlineVideo(h);
        if (h.videoBadge != null) h.videoBadge.setVisibility(View.GONE);
        // A photo sets these again; a recycled video row must not keep a fixed card.
        android.view.ViewGroup.LayoutParams wrapLp = h.imageWrap.getLayoutParams();
        if (wrapLp instanceof LinearLayout.LayoutParams) {
            ((LinearLayout.LayoutParams) wrapLp).width = ViewGroup.LayoutParams.WRAP_CONTENT;
            h.imageWrap.setLayoutParams(wrapLp);
        }
        android.view.ViewGroup.LayoutParams imgLp = h.image.getLayoutParams();
        if (imgLp instanceof FrameLayout.LayoutParams) {
            ((FrameLayout.LayoutParams) imgLp).width = ViewGroup.LayoutParams.WRAP_CONTENT;
            ((FrameLayout.LayoutParams) imgLp).height = ViewGroup.LayoutParams.WRAP_CONTENT;
            h.image.setLayoutParams(imgLp);
        }
        h.image.setAdjustViewBounds(true);
        h.image.setPadding(0, 0, 0, 0);
        h.voiceRow.setVisibility(View.GONE);
        if (h.btnRow != null) { h.btnRow.setVisibility(View.GONE); h.btnRow.removeAllViews(); }
        if (h.commentActionRow != null) h.commentActionRow.setVisibility(View.GONE);
        if (h.commentDivider != null) h.commentDivider.setVisibility(View.GONE);
        if (h.articleCommentActionRow != null) h.articleCommentActionRow.setVisibility(View.GONE);
        if (h.articleCommentDivider != null) h.articleCommentDivider.setVisibility(View.GONE);
        h.voiceSpeed.setVisibility(View.GONE);
        h.fileRow.setVisibility(View.GONE);
        h.imageAction.setVisibility(View.GONE);
        h.fileAction.setVisibility(View.GONE);
        if (h.albumContainer != null) { h.albumContainer.setVisibility(View.GONE); h.albumContainer.removeAllViews(); }
        if (h.pollContainer != null) { h.pollContainer.setVisibility(View.GONE); h.pollContainer.removeAllViews(); }
        if (h.buttonsContainer != null) { h.buttonsContainer.setVisibility(View.GONE); h.buttonsContainer.removeAllViews(); }
        h.bubble.setVisibility(View.VISIBLE);
        if (h.articleCard != null) h.articleCard.setVisibility(View.GONE);
        if (h.articleButtons != null) h.articleButtons.setVisibility(View.GONE);
        h.body.setVisibility(View.GONE);
        h.meta.setVisibility(View.VISIBLE);
        if (h.metaRow != null) h.metaRow.setVisibility(View.VISIBLE);
        if (h.imageMetaBar != null) h.imageMetaBar.setVisibility(View.GONE);
        resetWallStyle(h);
        h.body.setPadding(dp(h, 12), dp(h, 8), dp(h, 12), 0);
        h.body.setMaxWidth(wallMode ? maxBubbleW : dp(h, 300));
        h.body.setMaxLines(Integer.MAX_VALUE);
        h.body.setEllipsize(null);
        h.body.setOnClickListener(null);
        android.view.ViewGroup.LayoutParams bodyLp = h.body.getLayoutParams();
        if (bodyLp != null) {
            bodyLp.width = android.view.ViewGroup.LayoutParams.WRAP_CONTENT;
            h.body.setLayoutParams(bodyLp);
        }
        h.meta.setPadding(dp(h, 12), dp(h, 2), dp(h, 12), dp(h, 5));
        if (h.metaRow != null && h.metaRow.getLayoutParams() instanceof ViewGroup.MarginLayoutParams) {
            ((ViewGroup.MarginLayoutParams) h.metaRow.getLayoutParams()).setMargins(0, 0, 0, 0);
        }
        // Timestamp on every message (713): meta stays visible even inside a
        // burst; grouping only tightens the spacing between bubbles.
        // Symmetric inner frame: the bubble keeps the same gutter on both
        // sides, so every content block (text, quote, player, photo) sits at
        // the same distance from the edges. Previously only the tail side got
        // the extra gutter, which made quote blocks and photos look shifted.
        h.bubble.setPadding(dp(h, 8), 0, dp(h, 8), 0);
        if (h.replyBlock != null) h.replyBlock.setVisibility(View.GONE);
        if (h.authorRow != null) h.authorRow.setVisibility(View.GONE);
        cancelArticlePress(h);
        if (h.authorTelegramBadge != null) h.authorTelegramBadge.setVisibility(View.GONE);
        if (wallMode && !commentsMode && m != null && !m.deletedForAll
                && isWallSourcePeer(m.peer)) {
            bindWallSourceHeader(h, m);
        } else {
            bindAuthorHeader(h, m, pos);
        }

        // Article: a full-width card instead of a narrow bubble. Rendered in
        // every thread (forwarded copies in Favorites/DMs keep HGART1 markup
        // and must look exactly like the original post).
        if (h.articleCard != null && com.haligali.messenger.util.Article.isArticle(m.text)) {
            bindArticle(h, m);
            return;
        }

        // Reply preview (XEP-0461-style local quote)
        if (showsQuote(m) && h.replyBlock != null) {
            bindReplyBlock(h, m, maxBubbleW, out);
        }

        String kind = m.mediaKind;
        boolean tombstone = m.deletedForAll;
        if (tombstone) {
            // A deleted message is a plain muted line, not a ghost bubble:
            // no plate, no shadow/elevation, no layered alpha, no meta row.
            h.bubble.setBackground(null);
            h.bubble.setElevation(0f);
            h.bubble.setAlpha(1f);
            if (h.metaRow != null) h.metaRow.setVisibility(View.GONE);
            h.body.setVisibility(View.VISIBLE);
            h.body.setText(R.string.msg_deleted);
            h.body.setAlpha(1f);
            com.haligali.messenger.util.FontPrefs.applyStyle(h.body, android.graphics.Typeface.ITALIC);
            android.view.ViewGroup.LayoutParams blp = h.body.getLayoutParams();
            if (blp instanceof LinearLayout.LayoutParams) {
                LinearLayout.LayoutParams llp = (LinearLayout.LayoutParams) blp;
                llp.gravity = android.view.Gravity.CENTER_HORIZONTAL;
                llp.width = ViewGroup.LayoutParams.WRAP_CONTENT;
                h.body.setLayoutParams(llp);
            }
            LinearLayout.LayoutParams bubbleLpReset = (LinearLayout.LayoutParams) h.bubble.getLayoutParams();
            if (bubbleLpReset.width != ViewGroup.LayoutParams.WRAP_CONTENT) {
                bubbleLpReset.width = ViewGroup.LayoutParams.WRAP_CONTENT;
                h.bubble.setLayoutParams(bubbleLpReset);
            }
        } else {
            h.body.setAlpha(1f);
            com.haligali.messenger.util.FontPrefs.applyStyle(h.body, android.graphics.Typeface.NORMAL);
        }
        if (!tombstone) {
            // Reset bubble/body sizing that media binders may override.
            LinearLayout.LayoutParams bubbleLpReset = (LinearLayout.LayoutParams) h.bubble.getLayoutParams();
            if (bubbleLpReset.width != ViewGroup.LayoutParams.WRAP_CONTENT) {
                bubbleLpReset.width = ViewGroup.LayoutParams.WRAP_CONTENT;
                h.bubble.setLayoutParams(bubbleLpReset);
            }
            android.view.ViewGroup.LayoutParams bodyLpReset = h.body.getLayoutParams();
            if (bodyLpReset != null && bodyLpReset.width != ViewGroup.LayoutParams.WRAP_CONTENT) {
                bodyLpReset.width = ViewGroup.LayoutParams.WRAP_CONTENT;
                h.body.setLayoutParams(bodyLpReset);
            }
            h.body.setMaxWidth((int) (h.itemView.getResources().getDisplayMetrics().widthPixels * (wallMode ? 0.84f : 0.74f)));

            if ("voice".equals(kind) || "audio".equals(kind)) {
                bindVoice(h, m);
            } else if (("image".equals(kind) || (m.imageUri != null && kind == null))
                    && (m.albumMediaUrls == null || m.albumMediaUrls.isEmpty())) {
                bindImage(h, m);
            } else if ("video".equals(kind)) {
                bindVideo(h, m);
            } else if ("file".equals(kind)) {
                bindFile(h, m);
            } else if (m.albumMediaUrls != null && !m.albumMediaUrls.isEmpty()
                    && (m.text == null || m.text.trim().isEmpty()
                        || m.text.trim().equals(com.haligali.messenger.util.MediaStore.displayLabel(m))
                        || m.text.trim().startsWith("📷"))) {
                // Album messages carry a technical "📷 Фото" label; hide it so only
                // the photo grid (and a real caption, if any) is shown.
                h.body.setVisibility(View.GONE);
            } else {
                h.body.setVisibility(View.VISIBLE);
                CharSequence __rendered = applyEmojiTokens(formatBody(m.text, out), m, pos, h.body.getTextSize());
                h.body.setText(__rendered);
                // Very long bot/system texts (e.g. BotFather HELP, 1172 chars)
                // made 3000px+ bubbles that filled the viewport and pushed
                // following messages below the fold ("lost" /start). Collapse
                // to ~15 lines; tap expands. Measured on the rendered text, so
                // HTML tags do not count towards the limit.
                if (m.text != null && __rendered.length() > 700 && m.id != null
                        && !expandedLongTextIds.contains(m.id)) {
                    h.body.setMaxLines(15);
                    h.body.setEllipsize(android.text.TextUtils.TruncateAt.END);
                    h.body.setOnClickListener(v -> {
                        expandedLongTextIds.add(m.id);
                        int p2 = h.getBindingAdapterPosition();
                        if (p2 != RecyclerView.NO_POSITION) notifyItemChanged(p2);
                    });
                }
                if (m.text != null && m.text.trim().startsWith("HGBTN1:")) {
                    try {
                        org.json.JSONObject __bj = new org.json.JSONObject(m.text.trim().substring(7));
                        h.body.setText(formatBody(__bj.optString("text", ""), out));
                        renderBotButtons(h, m, __bj.optJSONArray("buttons"));
                    } catch (Throwable ignored) {}
                }
                String __sp = com.haligali.messenger.util.StickerStore.findDeepLink(m.text);
                if (__sp != null && __sp.contains("?d=")) {
                    // Pack card (bindLinkPreview) replaces the raw link text.
                    String clean = m.text.replace(__sp, "").trim();
                    if (clean.isEmpty()) h.body.setVisibility(View.GONE);
                    else h.body.setText(formatBody(clean, out));
                } else if (__sp != null && stickerPackListener != null) {
                    CharSequence __cur = h.body.getText();
                    android.text.SpannableStringBuilder __ssb = new android.text.SpannableStringBuilder(__cur);
                    if (__ssb.length() > 0) __ssb.append("\n");
                    int __s = __ssb.length();
                    __ssb.append(com.haligali.messenger.util.Str.get(R.string.msg_install_sticker_pack));
                    int __e = __ssb.length();
                    final String __link = __sp;
                    __ssb.setSpan(new android.text.style.ClickableSpan() {
                        @Override public void onClick(android.view.View widget) {
                            if (stickerPackListener != null) stickerPackListener.onStickerPack(__link);
                        }
                        @Override public void updateDrawState(android.text.TextPaint ds) {
                            ds.setUnderlineText(true);
                            ds.setColor(androidx.core.content.ContextCompat.getColor(h.itemView.getContext(), R.color.hg_primary_text));
                        }
                    }, __s, __e, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    h.body.setText(__ssb);
                    h.body.setMovementMethod(android.text.method.LinkMovementMethod.getInstance());
                }
            }
        } else {
            // keep media hidden for tombstones
            h.body.setVisibility(View.VISIBLE);
            h.body.setText(R.string.msg_deleted);
        }

        // Final quote-column normalization, after the kind binder ran (the
        // voice/photo binders reset bubble padding and child margins in
        // their own ways). One geometry for every quoted bubble, incoming
        // and outgoing alike:
        //
        // The bubble tail (BubbleDrawable) eats 8dp of the bubble bounds on
        // the sender side (left edge incoming, right edge outgoing). With
        // symmetric 8dp bubble padding the quote card sat flush against the
        // *visible* filled edge on the tail side — its accent stripe touched
        // (and on the top corner, crossed) the bubble contour — while the
        // other side kept a real 8dp gutter. Incoming replies therefore
        // looked different from outgoing ones. The tail side now gets 16dp
        // of bubble padding (8dp tail + 8dp gutter), so the card and the
        // player sit a true 8dp inside the visible contour on BOTH sides,
        // and the card's 6dp top corners are concentric with the bubble's
        // 14dp corners. Text/meta columns shift with the padding, so quote
        // text, body text and timestamps stay on the same 20dp line measured
        // from the visible edge.
        //
        // Widths are MATCH_PARENT inside the bubble's content box (no
        // explicit pixel widths derived from LayoutParams): the card and
        // the player are children of the same column with the same padding
        // and zero side margins, so their edges coincide by construction on
        // text, photo and voice messages alike.
        if (!tombstone && showsQuote(m) && h.replyBlock != null
                && h.replyBlock.getVisibility() == View.VISIBLE) {
            boolean voiceKind = "voice".equals(m.mediaKind) || "audio".equals(m.mediaKind);
            boolean imageKind = "image".equals(m.mediaKind)
                    || (m.imageUri != null && m.mediaKind == null);
            boolean mediaKind = imageKind || "video".equals(m.mediaKind);
            boolean sticker = imageKind
                    && com.haligali.messenger.util.MediaStore.isSticker(m);
            boolean hasCaption = m.text != null && !m.text.trim().isEmpty()
                    && !m.text.trim().startsWith("📷")
                    && !m.text.trim().startsWith("🎬")
                    && !m.text.trim().equals(
                            com.haligali.messenger.util.MediaStore.displayLabel(m));
            if (sticker) hasCaption = false;
            boolean mediaOnly = mediaKind && !hasCaption;
            int side8 = dp(h, 8);
            int tail16 = dp(h, 16);
            int padL = out ? side8 : tail16;
            int padR = out ? tail16 : side8;
            int padTop = h.bubble.getPaddingTop();
            int padBottom = h.bubble.getPaddingBottom();
            int oldPadTotal = h.bubble.getPaddingLeft() + h.bubble.getPaddingRight();
            h.bubble.setPadding(padL, padTop, padR, padBottom);
            if (imageKind || "video".equals(m.mediaKind)) {
                // applyPhotoSize/bindVideo pinned the bubble width to the
                // media plus the old padding; grow it by the padding delta
                // so the media keeps its size and the card still spans the
                // media's edges.
                android.view.ViewGroup.LayoutParams blp2 = h.bubble.getLayoutParams();
                if (blp2 != null && blp2.width > 0) {
                    blp2.width += (padL + padR) - oldPadTotal;
                    h.bubble.setLayoutParams(blp2);
                }
            }
            // 8dp below the card in every model: the voice player's top
            // margin, the body/caption top padding, or — for media without
            // a caption — the card's own bottom margin above the frame.
            int gapBelowQuote = mediaOnly ? 8 : 0;
            setChildMarginsDp(h, h.replyBlock, 0, 8, 0, gapBelowQuote);
            setCardWrapContent(h.replyBlock);
            if (voiceKind && h.voiceRow != null
                    && h.voiceRow.getVisibility() == View.VISIBLE) {
                setChildMarginsDp(h, h.voiceRow, 0, 8, 0, 2);
                setCardMatchParent(h.voiceRow);
                if (h.meta != null) {
                    h.meta.setPadding(dp(h, 12), 0, dp(h, 12), dp(h, 8));
                }
            } else if (!mediaOnly && h.meta != null
                    && h.meta.getVisibility() == View.VISIBLE) {
                // Bottom inset matches the top/side gutters of the column.
                h.meta.setPadding(dp(h, 12), h.meta.getPaddingTop(), dp(h, 12), dp(h, 8));
            }
        }

        String time = fmt.format(new Date(m.timestamp));
        setMeta(h, h.meta, time, m);
        // Channel author signature (stage 3, A7).
        if (h.signature != null) {
            boolean showSig = false;
            String sigText = null;
            // Подпись автора показываем только у чужих постов: на своих сообщениях
            // она дублирует и так очевидного отправителя и выглядит как "@логин" в пузыре.
            if (!m.outgoing && m.author != null && !m.author.trim().isEmpty()
                    && com.haligali.messenger.data.ChatStore.isChannel(m.peer)
                    && com.haligali.messenger.util.ChannelSettings.signatureEnabled(h.itemView.getContext(), m.peer)) {
                showSig = true;
                sigText = "— " + m.author;
            }
            h.signature.setVisibility(showSig ? View.VISIBLE : View.GONE);
            if (showSig) h.signature.setText(sigText);
        }
        bindLinkPreview(h, m);
        // A link preview inside a captioned photo bubbles calls applyBubbleLayout()
        // (fixed 0.74 screen width), which left the pinned photo narrower than
        // the bubble and created a one-sided gap. Restore the photo-pinned width.
        if (h.linkPreview != null && h.linkPreview.getVisibility() == View.VISIBLE
                && h.imageWrap != null && h.imageWrap.getVisibility() == View.VISIBLE
                && h.body != null && h.body.getVisibility() == View.VISIBLE
                && h.bubble != null && h.bubble.getLayoutParams() != null) {
            android.view.ViewGroup.LayoutParams wlp = h.imageWrap.getLayoutParams();
            int pinnedW = wlp != null ? wlp.width : 0;
            if (pinnedW > 0) {
                android.view.ViewGroup.LayoutParams blp = h.bubble.getLayoutParams();
                blp.width = pinnedW + h.bubble.getPaddingLeft() + h.bubble.getPaddingRight();
                h.bubble.setLayoutParams(blp);
                h.body.setMaxWidth(pinnedW);
            }
        }
        bindAlbum(h, m);
        bindPoll(h, m);
        bindButtons(h, m);
        // Reactions overlay the photo only when the photo is the whole message.
        // A photo with a caption is a normal post: its chips belong under the
        // text, not on top of the picture.
        boolean photoOnly = h.body.getVisibility() != View.VISIBLE;
        boolean mediaKindRow = photoOnly
                && ("video".equals(kind) || "image".equals(kind)
                || (m.imageUri != null && m.mediaKind == null))
                && (m.albumMediaUrls == null || m.albumMediaUrls.isEmpty());
        if (mediaKindRow && h.mediaReactionsRow != null) {
            bindReactions(h, m, h.mediaReactionsRow);
            if (h.reactionsRow != null) h.reactionsRow.setVisibility(View.GONE);
        } else {
            bindReactions(h, m, h.reactionsRow);
            if (h.mediaReactionsRow != null) h.mediaReactionsRow.setVisibility(View.GONE);
        }
        bindCommentAction(h, m, h.commentActionRow, h.commentActionText, h.commentDivider);
        if (wallMode && !m.deletedForAll) styleWallPost(h, m);
        // Telegram-style large emoji: a message of 1-3 emoji renders bigger.
        if (h.body.getVisibility() == View.VISIBLE && m.text != null && !m.deletedForAll) {
            int emojiN = com.haligali.messenger.util.EmojiText.emojiOnlyCount(
                    com.haligali.messenger.ui.RichText.toPlain(m.text));
            if (emojiN > 0 && com.haligali.messenger.util.ReactionPrefs.isLargeEmoji(h.itemView.getContext())) {
                float sp = emojiN == 1 ? 32f : (emojiN == 2 ? 26f : 21f);
                h.body.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, sp);
            }
        }
        // Only the playing voice bubble breathes. Selected rows stay still and
        // use the translucent blue highlight instead (Telegram multi-select).
        boolean voicePlaying = m.id != null && m.id.equals(playingId)
                && VoicePlayer.get().isPlaying(m.id);
        if (voicePlaying) startPulse(h);
        if (h.likeHeart != null) {
            h.likeHeart.animate().cancel();
            // Heart reaction chip (685) replaces the legacy like heart:
            // show it only for legacy likes that carry no reaction data.
            boolean showHeart = m.liked && (m.reactionUsers == null || m.reactionUsers.isEmpty());
            h.likeHeart.setVisibility(showHeart ? View.VISIBLE : View.GONE);
            if (showHeart) {
                h.likeHeart.setScaleX(0.5f);
                h.likeHeart.setScaleY(0.5f);
                h.likeHeart.setAlpha(0f);
                h.likeHeart.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(200)
                        .setInterpolator(new android.view.animation.OvershootInterpolator()).start();
            }
        }
        View.OnClickListener click = v -> {
            if (selectionMode) { toggleSelection(m); return; }
        };
        h.itemView.setOnClickListener(selectionMode ? click : null);
        h.bubble.setOnClickListener(selectionMode ? click : null);
        if (openListener != null && !selectionMode) {
            View.OnClickListener open = v -> openListener.onOpen(m);
            h.itemView.setOnClickListener(open);
            h.bubble.setOnClickListener(open);
            h.body.setOnClickListener(open);
            if (h.articleCard != null) h.articleCard.setOnClickListener(open);
        } else if (!selectionMode && actionListener != null && m.text != null
                && isDecryptPlaceholderText(m.text) && !m.deletedForAll) {
            // 10.2.1/10.2.2: undecryptable message is visible, tap asks for key refresh/retry.
            View.OnClickListener retryDecrypt = v -> actionListener.onDecryptRetry(m);
            h.bubble.setOnClickListener(retryDecrypt);
            h.body.setOnClickListener(retryDecrypt);
        }

        // Placeholders retried silently when they scroll into view: the user
        // should not have to tap each old message to refresh the key.
        if (!selectionMode && actionListener != null && m.id != null && !m.deletedForAll
                && m.text != null && isDecryptPlaceholderText(m.text)) {
            if (autoDecryptTried.size() > 500) autoDecryptTried.clear();
            if (autoDecryptTried.add(m.id)) {
                actionListener.onDecryptRetryAuto(m);
            }
        }

        // 10.2.2: явная кнопка "Повторить" для неудачной отправки или расшифровки.
        if (h.retryAction != null) {
            boolean decryptFail = !selectionMode && actionListener != null && m.text != null
                    && isDecryptPlaceholderText(m.text) && !m.deletedForAll;
            boolean sendFail = !selectionMode && actionListener != null && m.outgoing
                && m.status < 0 && m.status != Msg.STATUS_QUEUED && !m.deletedForAll;
            boolean showRetry = decryptFail || sendFail;
            h.retryAction.setVisibility(showRetry ? View.VISIBLE : View.GONE);
            if (decryptFail) {
                h.retryAction.setOnClickListener(v -> actionListener.onDecryptRetry(m));
            } else if (sendFail) {
                h.retryAction.setOnClickListener(v -> actionListener.onRetry(m));
            } else {
                h.retryAction.setOnClickListener(null);
                h.retryAction.setClickable(false);
            }
        }

        if (actionListener != null) {
            View.OnLongClickListener actions = v -> {
                // Articles: the menu comes only from the manual 600ms press in
                // trackArticlePress(). Swallow the framework long-press here so
                // the device touch-&-hold setting can never pop it on a tap.
                if (com.haligali.messenger.util.Article.isArticle(m.text)) return true;
                if (suppressSpuriousLongPress()) return true;
                if (isListScrolling(v)) return true;
                com.haligali.messenger.util.UiHaptics.longPress(v);
                if (selectionMode) { toggleSelection(m); return true; }
                pulseId = m.id;
                int ap = h.getBindingAdapterPosition();
                if (ap != RecyclerView.NO_POSITION) notifyItemChanged(ap);
                if (m.outgoing && m.status < 0 && m.status != Msg.STATUS_QUEUED) actionListener.onRetry(m);
                else actionListener.onMessageAction(m, v);
                return true;
            };
            // The body, meta line and reply card are clickable, so they swallow
            // the touch and the bubble never sees a long press on real text.
            // Give every part of the bubble the same menu.
            h.bubble.setOnLongClickListener(actions);
            h.body.setOnLongClickListener(actions);
            h.meta.setOnLongClickListener(actions);
            if (h.signature != null) h.signature.setOnLongClickListener(actions);
            if (h.replyBlock != null) h.replyBlock.setOnLongClickListener(actions);
            if (h.voiceRow != null) h.voiceRow.setOnLongClickListener(actions);
            if (h.fileRow != null) h.fileRow.setOnLongClickListener(actions);
            // Article surfaces (card, its comment row, its reactions) get no
            // View long-click: their menu comes from the timed manual press
            // in trackArticlePress(), so quick taps can never trigger it.
            if (h.articleCard != null) h.articleCard.setOnLongClickListener(null);
            if (h.commentActionRow != null) h.commentActionRow.setOnLongClickListener(actions);
            if (h.articleCommentActionRow != null) h.articleCommentActionRow.setOnLongClickListener(null);
            if (h.metaRow != null) h.metaRow.setOnLongClickListener(actions);
            if (h.linkPreview != null) h.linkPreview.setOnLongClickListener(actions);
            if (h.albumContainer != null) h.albumContainer.setOnLongClickListener(actions);
            if (h.pollContainer != null) h.pollContainer.setOnLongClickListener(actions);
            if (h.buttonsContainer != null) h.buttonsContainer.setOnLongClickListener(actions);
            if (h.reactionsRow != null) h.reactionsRow.setOnLongClickListener(actions);
            if (h.articleReactionsRow != null) h.articleReactionsRow.setOnLongClickListener(null);
            // Interactive children of an audio bubble (play, waveform, speed)
            // would otherwise swallow the press and never open the menu.
            if (h.voicePlay != null) h.voicePlay.setOnLongClickListener(actions);
            if (h.voiceSpeed != null) h.voiceSpeed.setOnLongClickListener(actions);
            if (h.voiceWave != null) h.voiceWave.setOnLongPressListener(() -> actions.onLongClick(h.voiceWave));
            if (h.metaForward != null) h.metaForward.setOnLongClickListener(actions);
            if (h.imageMetaForward != null) h.imageMetaForward.setOnLongClickListener(actions);
            if (h.imageAction != null) h.imageAction.setOnLongClickListener(actions);
            if (h.fileAction != null) h.fileAction.setOnLongClickListener(actions);
            // A long press on the row itself opens the same action sheet as a
            // press on the bubble. Multi-select starts only via "Выбрать".
            h.itemView.setOnLongClickListener(v -> {
                if (com.haligali.messenger.util.Article.isArticle(m.text)) return false;
                if (suppressSpuriousLongPress()) return true;
                if (isListScrolling(v)) return true;
                com.haligali.messenger.util.UiHaptics.longPress(v);
                if (selectionMode) { toggleSelection(m); return true; }
                pulseId = m.id;
                int ap = h.getBindingAdapterPosition();
                if (ap != RecyclerView.NO_POSITION) notifyItemChanged(ap);
                if (m.outgoing && m.status < 0 && m.status != Msg.STATUS_QUEUED) actionListener.onRetry(m);
                else actionListener.onMessageAction(m, h.bubble);
                return true;
            });
        } else {
            h.bubble.setOnLongClickListener(null);
            h.body.setOnLongClickListener(null);
            h.meta.setOnLongClickListener(null);
            if (h.signature != null) h.signature.setOnLongClickListener(null);
            if (h.replyBlock != null) h.replyBlock.setOnLongClickListener(null);
            if (h.voiceRow != null) h.voiceRow.setOnLongClickListener(null);
            if (h.fileRow != null) h.fileRow.setOnLongClickListener(null);
            if (h.articleCard != null) h.articleCard.setOnLongClickListener(null);
            if (h.commentActionRow != null) h.commentActionRow.setOnLongClickListener(null);
            if (h.articleCommentActionRow != null) h.articleCommentActionRow.setOnLongClickListener(null);
            if (h.metaRow != null) h.metaRow.setOnLongClickListener(null);
            if (h.linkPreview != null) h.linkPreview.setOnLongClickListener(null);
            if (h.albumContainer != null) h.albumContainer.setOnLongClickListener(null);
            if (h.pollContainer != null) h.pollContainer.setOnLongClickListener(null);
            if (h.buttonsContainer != null) h.buttonsContainer.setOnLongClickListener(null);
            if (h.reactionsRow != null) h.reactionsRow.setOnLongClickListener(null);
            if (h.articleReactionsRow != null) h.articleReactionsRow.setOnLongClickListener(null);
            if (h.voicePlay != null) h.voicePlay.setOnLongClickListener(null);
            if (h.voiceSpeed != null) h.voiceSpeed.setOnLongClickListener(null);
            if (h.voiceWave != null) h.voiceWave.setOnLongPressListener(null);
            if (h.metaForward != null) h.metaForward.setOnLongClickListener(null);
            if (h.imageMetaForward != null) h.imageMetaForward.setOnLongClickListener(null);
            if (h.imageAction != null) h.imageAction.setOnLongClickListener(null);
            if (h.fileAction != null) h.fileAction.setOnLongClickListener(null);
            h.itemView.setOnLongClickListener(null);
        }
        attachMessageGestures(h.itemView, h, false);
        applyLock(h, m);
    }

    /** Width available to a full-width bridge/channel post card. */
    private int wallPostWidth(H h) {
        if (h == null || h.itemView == null) return 0;
        int row = h.itemView.getWidth();
        if (row <= 0) row = h.itemView.getResources().getDisplayMetrics().widthPixels - dp(h, 24);
        return Math.max(dp(h, 240), row);
    }

    /** Restore per-message styles that a recycled wall post may have changed. */
    private void resetWallStyle(H h) {
        if (h == null) return;
        if (h.linkPreview != null && h.linkPreview.getLayoutParams() instanceof ViewGroup.MarginLayoutParams) {
            ViewGroup.MarginLayoutParams lp = (ViewGroup.MarginLayoutParams) h.linkPreview.getLayoutParams();
            int mh = dp(h, 12), mv = dp(h, 8);
            lp.setMargins(mh, mv, mh, mv);
            h.linkPreview.setLayoutParams(lp);
        }
        if (h.linkImage != null) {
            h.linkImage.setMaxHeight(dp(h, 160));
            h.linkImage.setAdjustViewBounds(true);
            android.view.ViewGroup.LayoutParams ilp = h.linkImage.getLayoutParams();
            if (ilp != null && ilp.height != ViewGroup.LayoutParams.WRAP_CONTENT) {
                ilp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
                h.linkImage.setLayoutParams(ilp);
            }
        }
        if (h.linkTextBlock != null) {
            int p = dp(h, 10), pv = dp(h, 8);
            h.linkTextBlock.setPadding(p, pv, p, pv);
        }
        if (h.linkTitle != null) {
            h.linkTitle.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f);
            h.linkTitle.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        }
        if (h.linkDesc != null) h.linkDesc.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f);
        if (h.linkDomain != null) h.linkDomain.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 11f);
        if (h.fileRow != null) {
            h.fileRow.setBackground(null);
            h.fileRow.setPadding(dp(h, 12), dp(h, 8), dp(h, 12), dp(h, 4));
            ViewGroup.LayoutParams flp = h.fileRow.getLayoutParams();
            if (flp instanceof ViewGroup.MarginLayoutParams) {
                ((ViewGroup.MarginLayoutParams) flp).setMargins(0, 0, 0, 0);
            }
        }
        if (h.fileName != null) h.fileName.setMaxWidth(dp(h, 252));
        if (h.reactionsRow != null) {
            if (h.reactionsRow.getLayoutParams() instanceof LinearLayout.LayoutParams) {
                LinearLayout.LayoutParams rlp = (LinearLayout.LayoutParams) h.reactionsRow.getLayoutParams();
                rlp.gravity = Gravity.END;
                rlp.setMargins(0, dp(h, 4), 0, dp(h, 2));
                h.reactionsRow.setLayoutParams(rlp);
            }
        }
        if (h.commentDivider != null) {
            ViewGroup.LayoutParams dlp = h.commentDivider.getLayoutParams();
            if (dlp instanceof ViewGroup.MarginLayoutParams) {
                int m = dp(h, 12);
                ((ViewGroup.MarginLayoutParams) dlp).setMargins(m, dp(h, 4), m, 0);
            }
        }
        if (h.commentActionRow != null) {
            h.commentActionRow.setPadding(dp(h, 12), dp(h, 8), dp(h, 12), dp(h, 10));
        }
    }

    /**
     * Telegram-channel style card for bridge imports and other wall feeds:
     * wide white card, comfortable body typography, full-width media and a
     * rounded link preview. Kept separate from normal chat bubbles so the
     * direct/group conversation layout is untouched.
     */
    private void styleWallPost(H h, Msg m) {
        if (h == null || h.bubble == null || h.itemView == null) return;
        Context ctx = h.itemView.getContext();
        int wallW = wallPostWidth(h);
        int pad = dp(h, 14);
        LinearLayout.LayoutParams blp = (LinearLayout.LayoutParams) h.bubble.getLayoutParams();
        blp.width = ViewGroup.LayoutParams.MATCH_PARENT;
        blp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
        blp.gravity = Gravity.START;
        blp.setMargins(0, 0, 0, 0);
        h.bubble.setLayoutParams(blp);
        h.bubble.setMinimumWidth(0);
        h.bubble.setPadding(0, 0, 0, 0);
        h.bubble.setBackgroundResource(R.drawable.bg_post_card);
        h.bubble.setClipToOutline(true);
        h.bubble.setOutlineProvider(android.view.ViewOutlineProvider.BACKGROUND);
        h.bubble.setElevation(dp(h, 1));
        h.bubble.setLayerType(View.LAYER_TYPE_NONE, null);
        h.bubble.setAlpha(1f);

        int text = ContextCompat.getColor(ctx, R.color.hg_text);
        int text2 = ContextCompat.getColor(ctx, R.color.hg_text_2);
        h.body.setTextColor(text);
        if (h.authorRow != null) {
            // Extra bottom spacing prevents source/name row from visually colliding with media/body.
            h.authorRow.setPadding(pad, dp(h, 12), pad, dp(h, 8));
        }
        if (h.replyBlock != null) {
            setChildMarginsDp(h, h.replyBlock, 12, 10, 12, 4);
            setCardWrapContent(h.replyBlock);
        }

        boolean voice = "voice".equals(m.mediaKind) || "audio".equals(m.mediaKind);
        boolean video = "video".equals(m.mediaKind);
        boolean file = "file".equals(m.mediaKind);
        boolean image = ("image".equals(m.mediaKind)
                || (m.imageUri != null && m.mediaKind == null))
                && (m.albumMediaUrls == null || m.albumMediaUrls.isEmpty());
        boolean album = h.albumContainer != null && h.albumContainer.getVisibility() == View.VISIBLE;
        boolean sticker = image && com.haligali.messenger.util.MediaStore.isSticker(m);

        if (image && !sticker && h.imageWrap != null && h.imageWrap.getVisibility() == View.VISIBLE) {
            // applyPhotoSize() already gave the photo its aspect-true full-card
            // size (bounded by the viewport height); centre it inside the card.
            android.view.ViewGroup.LayoutParams wlp = h.imageWrap.getLayoutParams();
            if (wlp instanceof LinearLayout.LayoutParams) {
                LinearLayout.LayoutParams llp = (LinearLayout.LayoutParams) wlp;
                llp.gravity = Gravity.CENTER_HORIZONTAL;
                h.imageWrap.setLayoutParams(llp);
                int width = llp.width > 0 ? llp.width : wallW;
                int radius = width >= wallW - dp(h, 2) ? 0 : 10;
                h.imageWrap.setBackgroundResource(R.drawable.bg_photo_rounded);
                roundFrame(h.imageWrap, radius);
                if (h.image instanceof RoundImageView) {
                    ((RoundImageView) h.image).setCornerRadiusPx(dp(h, radius));
                }
            }
            if (h.imageMetaBar != null && h.imageMetaBar.getVisibility() == View.VISIBLE) {
                h.imageMetaBar.setPadding(dp(h, 12), dp(h, 6), dp(h, 12), dp(h, 10));
            }
        } else if (video && h.imageWrap != null && h.imageWrap.getVisibility() == View.VISIBLE) {
            int vh = wallVideoHeight(h, m, wallW);
            android.view.ViewGroup.LayoutParams wlp = h.imageWrap.getLayoutParams();
            if (wlp instanceof LinearLayout.LayoutParams) {
                LinearLayout.LayoutParams llp = (LinearLayout.LayoutParams) wlp;
                llp.width = wallW;
                llp.height = vh;
                llp.gravity = Gravity.START;
                h.imageWrap.setLayoutParams(llp);
            }
            android.view.ViewGroup.LayoutParams ilp = h.image.getLayoutParams();
            if (ilp instanceof FrameLayout.LayoutParams) {
                FrameLayout.LayoutParams flp = (FrameLayout.LayoutParams) ilp;
                flp.width = ViewGroup.LayoutParams.MATCH_PARENT;
                flp.height = ViewGroup.LayoutParams.MATCH_PARENT;
                flp.gravity = Gravity.NO_GRAVITY;
                h.image.setLayoutParams(flp);
            }
            h.image.setScaleType(ImageView.ScaleType.CENTER_CROP);
            h.imageWrap.setBackgroundResource(R.drawable.bg_photo_rounded);
            roundFrame(h.imageWrap, 4);
            if (h.image instanceof RoundImageView) {
                ((RoundImageView) h.image).setCornerRadiusPx(dp(h, 4));
            }
            if (h.inlineVideo != null) roundFrame(h.inlineVideo, 4);
        }

        if (h.body.getVisibility() == View.VISIBLE) {
            android.view.ViewGroup.LayoutParams bodyLp = h.body.getLayoutParams();
            if (bodyLp != null) {
                bodyLp.width = ViewGroup.LayoutParams.MATCH_PARENT;
                h.body.setLayoutParams(bodyLp);
            }
            h.body.setMaxWidth(Integer.MAX_VALUE);
            boolean mediaCaption = image || video || file || voice || album;
            int top = mediaCaption ? dp(h, 10) : dp(h, 12);
            int bottom = dp(h, 4);
            h.body.setPadding(pad, top, pad, bottom);
            h.body.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 16f);
            h.body.setLineSpacing(dp(h, 3), 1f);
            h.body.setTextColor(text);
        }
        if (h.voiceRow != null && h.voiceRow.getVisibility() == View.VISIBLE) {
            setChildMarginsDp(h, h.voiceRow, 12, 12, 12, 4);
            setCardMatchParent(h.voiceRow);
        }
        if (h.fileRow != null && h.fileRow.getVisibility() == View.VISIBLE) {
            h.fileRow.setBackgroundResource(R.drawable.bg_post_tile);
            h.fileRow.setPadding(pad, dp(h, 12), pad, dp(h, 12));
            ViewGroup.LayoutParams flp = h.fileRow.getLayoutParams();
            if (flp instanceof LinearLayout.LayoutParams) {
                LinearLayout.LayoutParams llp = (LinearLayout.LayoutParams) flp;
                llp.width = ViewGroup.LayoutParams.MATCH_PARENT;
                int m12 = dp(h, 12);
                llp.setMargins(m12, dp(h, 12), m12, dp(h, 6));
                h.fileRow.setLayoutParams(llp);
            }
            if (h.fileName != null) h.fileName.setMaxWidth(Math.max(dp(h, 120), wallW - dp(h, 108)));
        }
        if (h.pollContainer != null && h.pollContainer.getVisibility() == View.VISIBLE) {
            h.pollContainer.setPadding(dp(h, 12), dp(h, 8), dp(h, 12), dp(h, 8));
        }
        if (h.buttonsContainer != null && h.buttonsContainer.getVisibility() == View.VISIBLE) {
            h.buttonsContainer.setPadding(dp(h, 12), dp(h, 4), dp(h, 12), dp(h, 8));
        }
        if (h.linkPreview != null && h.linkPreview.getVisibility() == View.VISIBLE) {
            ViewGroup.LayoutParams lp0 = h.linkPreview.getLayoutParams();
            if (lp0 instanceof LinearLayout.LayoutParams) {
                LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) lp0;
                int m12 = dp(h, 12);
                lp.width = ViewGroup.LayoutParams.MATCH_PARENT;
                lp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
                lp.setMargins(m12, dp(h, 10), m12, dp(h, 10));
                h.linkPreview.setLayoutParams(lp);
            }
            h.linkPreview.setBackgroundResource(m.outgoing
                    ? R.drawable.bg_link_preview_out : R.drawable.bg_link_preview_in);
            if (h.linkTextBlock != null) {
                h.linkTextBlock.setPadding(dp(h, 12), dp(h, 10), dp(h, 12), dp(h, 10));
            }
            if (h.linkTitle != null) {
                h.linkTitle.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15f);
                h.linkTitle.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
                h.linkTitle.setTextColor(text);
            }
            if (h.linkDesc != null) {
                h.linkDesc.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f);
                h.linkDesc.setTextColor(text2);
            }
            if (h.linkDomain != null) {
                h.linkDomain.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 11f);
            }
            if (h.linkImage != null) h.linkImage.setMaxHeight(dp(h, 220));
        }
        if (h.metaRow != null && h.metaRow.getVisibility() == View.VISIBLE) {
            if (h.commentActionRow != null) {
                // keep meta above comment footer
            }
            if (h.meta != null) {
                int bottom = h.commentActionRow != null
                        && h.commentActionRow.getVisibility() == View.VISIBLE
                        ? dp(h, 10) : dp(h, 12);
                h.meta.setPadding(pad, dp(h, 2), pad, bottom);
                h.meta.setTextColor(text2);
            }
            ViewGroup.LayoutParams mlp = h.metaRow.getLayoutParams();
            if (mlp instanceof LinearLayout.LayoutParams) {
                ((LinearLayout.LayoutParams) mlp).width = ViewGroup.LayoutParams.MATCH_PARENT;
            }
        }
        if (h.signature != null && h.signature.getVisibility() == View.VISIBLE) {
            h.signature.setPadding(pad, dp(h, 2), pad, dp(h, 6));
        }
        if (h.reactionsRow != null && h.reactionsRow.getVisibility() == View.VISIBLE) {
            ViewGroup.LayoutParams rl = h.reactionsRow.getLayoutParams();
            if (rl instanceof LinearLayout.LayoutParams) {
                LinearLayout.LayoutParams rlp = (LinearLayout.LayoutParams) rl;
                rlp.gravity = Gravity.START;
                rlp.setMargins(pad, dp(h, 4), pad, dp(h, 2));
                h.reactionsRow.setLayoutParams(rlp);
            }
        }
        if (h.commentDivider != null && h.commentDivider.getVisibility() == View.VISIBLE) {
            ViewGroup.LayoutParams dlp = h.commentDivider.getLayoutParams();
            if (dlp instanceof ViewGroup.MarginLayoutParams) {
                int cm = dp(h, 12);
                ((ViewGroup.MarginLayoutParams) dlp).setMargins(cm, dp(h, 6), cm, 0);
            }
        }
        if (h.commentActionRow != null && h.commentActionRow.getVisibility() == View.VISIBLE) {
            h.commentActionRow.setPadding(pad, dp(h, 10), pad, dp(h, 12));
            ViewGroup.LayoutParams clp = h.commentActionRow.getLayoutParams();
            if (clp instanceof LinearLayout.LayoutParams) {
                ((LinearLayout.LayoutParams) clp).width = ViewGroup.LayoutParams.MATCH_PARENT;
            }
        }
        if (h.retryAction != null && h.retryAction.getVisibility() == View.VISIBLE) {
            ViewGroup.LayoutParams rlp = h.retryAction.getLayoutParams();
            if (rlp instanceof ViewGroup.MarginLayoutParams) {
                ((ViewGroup.MarginLayoutParams) rlp).setMargins(0, 0, pad, dp(h, 4));
            }
        }
    }

    private int wallVideoHeight(H h, Msg m, int wallW) {
        int fallback = dp(h, 220);
        android.util.DisplayMetrics dm = h.itemView.getResources().getDisplayMetrics();
        int maxH = Math.max(dp(h, 180), (int) (dm.heightPixels * 0.58f));
        if (m == null || m.mediaWidth <= 0 || m.mediaHeight <= 0) return fallback;
        int px = Math.round(wallW * ((float) m.mediaHeight / (float) m.mediaWidth));
        return Math.max(dp(h, 180), Math.min(maxH, px));
    }

    /**
     * Small lock under the message: green when the text came encrypted, red when
     * it travelled as plain text. Hidden where the row has no time line.
     */
    private void applyLock(H h, Msg m) {
        if (h.lockIcon == null) return;
        h.lockIcon.setVisibility(View.GONE);
    }

    /** First image address of an article body, or null. */
    private static String firstImageSrc(String html) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("<img[^>]*\\ssrc\\s*=\\s*[\"']([^\"']+)[\"']",
                        java.util.regex.Pattern.CASE_INSENSITIVE)
                .matcher(html == null ? "" : html);
        return m.find() ? m.group(1) : null;
    }

    /** Long channel article: source, title, photo, formatted body, read-more and time. */
    private void bindArticle(H h, Msg m) {
        Context ctx = h.itemView.getContext();
        h.bubble.setVisibility(View.GONE);
        if (h.lockIcon != null) h.lockIcon.setVisibility(View.GONE);
        h.articleCard.setVisibility(View.VISIBLE);
        // Source line only makes sense on the original channel/bridge post; forwarded
        // copies (Favorites/DMs) have no source channel in their local peer.
        boolean showSource = isWallSourcePeer(m.peer);
        String name = showSource ? resolveWallSourceName(ctx, m.peer) : com.haligali.messenger.XmppManager.displayName(m.peer);
        String label = showSource ? wallSourceLabel(ctx, m.peer, name) : name;
        boolean bridge = showSource && com.haligali.messenger.data.ChatStore.isBridgePeer(m.peer);
        h.articleSource.setVisibility(showSource ? View.VISIBLE : View.GONE);
        h.articleSource.setText(showSource ? (label == null ? "" : label) : "");
        if (h.articleSourceAvatar != null) {
            View srcRow = (View) h.articleSource.getParent();
            if (srcRow != null) srcRow.setVisibility(showSource ? View.VISIBLE : View.GONE);
            if (showSource) {
                try {
                    bindWallSourceAvatar(h.articleSourceAvatar, ctx, m.peer, name);
                    h.articleSourceAvatar.setVisibility(View.VISIBLE);
                } catch (Throwable ignored) {
                    h.articleSourceAvatar.setVisibility(View.GONE);
                }
            } else {
                h.articleSourceAvatar.setVisibility(View.GONE);
            }
        }
        if (h.articleSourceTelegramBadge != null) {
            h.articleSourceTelegramBadge.setVisibility((showSource && bridge) ? View.VISIBLE : View.GONE);
        }
        h.articleTitle.setText(com.haligali.messenger.util.Article.title(m.text));
        String articleHtml = com.haligali.messenger.util.HtmlSanitizer.sanitize(
                com.haligali.messenger.util.Article.body(m.text));
        final String photo = firstImageSrc(articleHtml);
        if (photo != null) articleHtml = articleHtml.replaceAll("(?i)<img[^>]*>", "");
        bindArticlePhoto(h, photo);
        // Buttons live directly under the card, not inside the article bubble.
        RichText.ExtractedButtons exBtns = RichText.extractButtons(articleHtml);
        articleHtml = exBtns.html;
        bindArticleButtons(h, exBtns.groups);
        CharSequence bodyText = RichText.fromHtml(articleHtml);
        if (bodyText instanceof Spannable) {
            SpannableStringBuilder ssb = new SpannableStringBuilder(bodyText);
            try { shortenEntitySpans(ssb); } catch (Throwable ignored) {}
            bodyText = ssb;
        }
        h.articleBody.setText(bodyText);
        h.articleBody.setMovementMethod(LinkMovementMethod.getInstance());
        h.articleBody.setTextColor(ContextCompat.getColor(ctx, R.color.hg_text));
        boolean collapsible = bodyText != null && bodyText.length() > 600;
        h.articleBody.setMaxLines(collapsible ? 16 : Integer.MAX_VALUE);
        h.articleBody.setEllipsize(collapsible
                ? android.text.TextUtils.TruncateAt.END : null);
        if (h.articleMore != null) {
            h.articleMore.setVisibility(collapsible ? View.VISIBLE : View.GONE);
            h.articleMore.setOnClickListener(v -> {
                h.articleBody.setMaxLines(Integer.MAX_VALUE);
                h.articleBody.setEllipsize(null);
                h.articleMore.setVisibility(View.GONE);
            });
        }
        if (h.likeHeart != null) h.likeHeart.setVisibility(View.GONE);
        if (h.articleLikeHeart != null) {
            h.articleLikeHeart.animate().cancel();
            boolean showArticleHeart = m.liked && (m.reactionUsers == null || m.reactionUsers.isEmpty());
            h.articleLikeHeart.setVisibility(showArticleHeart ? View.VISIBLE : View.GONE);
            if (showArticleHeart) {
                h.articleLikeHeart.setScaleX(0.5f);
                h.articleLikeHeart.setScaleY(0.5f);
                h.articleLikeHeart.setAlpha(0f);
                h.articleLikeHeart.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(200)
                        .setInterpolator(new android.view.animation.OvershootInterpolator()).start();
            }
        }
        bindReactions(h, m, h.articleReactionsRow);
        setMeta(h, h.articleMeta, fmt.format(new Date(m.timestamp)), m);
        bindCommentAction(h, m, h.articleCommentActionRow, h.articleCommentActionText, h.articleCommentDivider);
        if (h.articleLock != null) {
            h.articleLock.setVisibility(View.GONE);
            h.articleLock.setImageResource(m.encrypted ? R.drawable.ic_lock : R.drawable.ic_lock_off);
            h.articleLock.setImageTintList(android.content.res.ColorStateList.valueOf(
                    ContextCompat.getColor(ctx, m.encrypted ? R.color.hg_success : R.color.hg_danger)));
            h.articleLock.setContentDescription(ctx.getString(m.encrypted
                    ? R.string.msg_encrypted_on : R.string.msg_encrypted_off));
            android.view.ViewGroup.LayoutParams alp = h.articleLock.getLayoutParams();
            if (alp != null) {
                int sz = dp(h, 14);
                alp.width = sz; alp.height = sz;
                h.articleLock.setLayoutParams(alp);
            }
            h.articleLock.setScaleType(android.widget.ImageView.ScaleType.CENTER_INSIDE);
        }
        attachMessageGestures(h.itemView, h, false);
    }

    /** Holders currently on screen (for scroll-driven video autoplay). */
    private final java.util.List<H> boundHolders = new java.util.ArrayList<>();
    /** Placeholder ids already auto-retried while scrolling, so recycling never loops. */
    private final java.util.HashSet<String> autoDecryptTried = new java.util.HashSet<>();
    private int lastScrollDy = 0;

    /** Stop and hide the inline muted video player (recycled rows, any rebind). */
    private void stopInlineVideo(H h) {
        if (h == null || h.inlineVideo == null) return;
        Object tag = h.inlineVideo.getTag();
        if (tag instanceof String) ACTIVE_INLINE_VIDEOS.remove((String) tag);
        releaseInlinePlayer(h);
        h.pendingVideoUri = null;
        h.inlineVideo.setTag(null);
        h.inlineVideo.setAlpha(0f);
        h.inlineVideo.setVisibility(View.GONE);
    }

    private void releaseInlinePlayer(H h) {
        h.inlinePrepared = false;
        if (h.inlinePlayer != null) {
            try { h.inlinePlayer.stop(); } catch (Throwable ignored) {}
            try { h.inlinePlayer.release(); } catch (Throwable ignored) {}
            h.inlinePlayer = null;
        }
    }

    /** Pause a started inline video but keep it prepared (fast resume). */
    private void pauseInline(H h) {
        Object tag = h.inlineVideo != null ? h.inlineVideo.getTag() : null;
        if (tag instanceof String) ACTIVE_INLINE_VIDEOS.remove((String) tag);
        try { if (h.inlinePlayer != null) h.inlinePlayer.pause(); } catch (Throwable ignored) {}
        // Stay VISIBLE at alpha 0: the SurfaceTexture must survive for a
        // fast resume; switching to GONE would destroy it (the original
        // autoplay deadlock).
        if (h.inlineVideo != null) h.inlineVideo.setAlpha(0f);
        if (h.videoBadge != null) h.videoBadge.setVisibility(View.VISIBLE);
        try { com.haligali.messenger.util.DiagLog.i("VIDEO", "paused id=" + tag); } catch (Throwable ignored) {}
    }

    // Fullscreen video viewer long-press: the host chat shows the message
    // menu when it resumes (the viewer cannot reuse the chat's menu code).
    private static volatile String pendingMenuPeer;
    private static volatile String pendingMenuId;
    private static volatile long pendingMenuAt;
    private static final long PENDING_MENU_TTL_MS = 8000L;

    public static void requestMenuOnReturn(@NonNull String peer, @NonNull String msgId) {
        pendingMenuPeer = peer;
        pendingMenuId = msgId;
        pendingMenuAt = android.os.SystemClock.uptimeMillis();
    }

    /** Drop a queued "menu on return" request (leaving the chat, new screen). */
    public static void clearPendingMenu() {
        pendingMenuPeer = null;
        pendingMenuId = null;
        pendingMenuAt = 0;
    }

    /** Returns {peer,msgId} once and clears it, or null. Requests older than a
     *  few seconds are ignored: a stale request must never open a menu when the
     *  user later enters the chat from somewhere else. */
    @Nullable public static String[] consumePendingMenu() {
        String peer = pendingMenuPeer;
        String id = pendingMenuId;
        long at = pendingMenuAt;
        clearPendingMenu();
        if (peer == null || id == null) return null;
        if (at <= 0 || android.os.SystemClock.uptimeMillis() - at > PENDING_MENU_TTL_MS) {
            com.haligali.messenger.util.DiagLog.i("MENU", "stale pending menu dropped id=" + id);
            return null;
        }
        return new String[]{peer, id};
    }

    
    @Override public void onViewAttachedToWindow(@NonNull H h) {
        super.onViewAttachedToWindow(h);
        try {
            Msg m = h.currentMsg;
            if (m != null && "video".equals(m.mediaKind) && h.inlineVideo != null) {
                Uri uri = resolveVideoUri(h.itemView.getContext(), m);
                if (uri != null) tryStartInline(h, m, uri);
                h.itemView.post(() -> reevaluateInlineVideos());
            }
        } catch (Throwable ignored) {}
    }

    @Override public void onViewDetachedFromWindow(@NonNull H h) {
        super.onViewDetachedFromWindow(h);
        // A row scrolled off/detached mid-press must cancel its pending
        // long-press timer; onViewRecycled alone misses detach-without-recycle.
        cancelArticlePress(h);
        stopInlineVideo(h);
    }

@Override public void onViewRecycled(@NonNull H h) {
        super.onViewRecycled(h);
        stopInlineVideo(h);
        boundHolders.remove(h);
        cancelArticlePress(h);
    }

    /**
     * Manual article long-press: the menu opens only after a deliberate
     * ~600ms hold without moving. Quick taps (including double-tap like
     * attempts) cancel the timer on UP, so they can never open the menu —
     * unlike the framework detectors/View long-click, whose delay is the
     * device "touch & hold" setting and can be shorter than a tap.
     */
    private void trackArticlePress(H h, android.view.MotionEvent e) {
        switch (e.getActionMasked()) {
            case android.view.MotionEvent.ACTION_DOWN: {
                cancelArticlePress(h);
                h.articlePressActive = true;
                // Raw (screen) coordinates: the same physical event is seen by
                // several nested listeners in different local spaces, and the
                // touch target can switch mid-stream (child -> card -> root).
                // Local getX/Y comparisons then measured phantom distances and
                // missed real ones, so a scroll could fail to cancel the timer.
                h.articlePressX = e.getRawX();
                h.articlePressY = e.getRawY();
                h.articleDownAt = e.getEventTime();
                h.articleLastAction = e.getActionMasked();
                final long token = ++h.articlePressToken;
                final String downMsgId = h.currentMsg == null ? null : h.currentMsg.id;
                Runnable r = () -> {
                    if (h.articlePressActive && h.articlePressToken == token) {
                        h.articlePressActive = false;
                        // The holder may have been recycled for another post
                        // while the timer was pending; never open a menu for
                        // a message other than the one that was pressed.
                        String nowId = h.currentMsg == null ? null : h.currentMsg.id;
                        if (downMsgId == null || !downMsgId.equals(nowId)) return;
                        showArticleMenu(h);
                    }
                };
                h.articlePressRunnable = r;
                h.itemView.postDelayed(r, 600);
                break;
            }
            case android.view.MotionEvent.ACTION_MOVE: {
                h.articleLastAction = e.getActionMasked();
                if (h.articlePressActive) {
                    float dx = e.getRawX() - h.articlePressX;
                    float dy = e.getRawY() - h.articlePressY;
                    int slop = android.view.ViewConfiguration.get(h.itemView.getContext())
                            .getScaledTouchSlop();
                    if (dx * dx + dy * dy > (float) slop * slop) cancelArticlePress(h);
                }
                break;
            }
            case android.view.MotionEvent.ACTION_UP:
            case android.view.MotionEvent.ACTION_CANCEL:
                h.articleLastAction = e.getActionMasked();
                cancelArticlePress(h);
                break;
            default:
                break;
        }
    }

    private void cancelArticlePress(H h) {
        h.articlePressActive = false;
        h.articlePressToken++;
        if (h.articlePressRunnable != null) {
            h.itemView.removeCallbacks(h.articlePressRunnable);
            h.articlePressRunnable = null;
        }
    }

    private void showArticleMenu(H h) {
        com.haligali.messenger.util.DiagLog.i("MENU",
                "article manual fire id=" + (h.currentMsg != null ? h.currentMsg.id : null)
                        + " elapsed=" + (android.os.SystemClock.uptimeMillis() - h.articleDownAt)
                        + " lastAction=" + h.articleLastAction);
        if (suppressSpuriousLongPress()) return;
        // Belt and braces against the scroll false-fire: a detached/recycled
        // row or a still-moving list must not pop a menu.
        if (!h.itemView.isAttachedToWindow() || isListScrolling(h.itemView)) return;
        Msg msg = h.currentMsg;
        if (msg == null || actionListener == null) return;
        View anchor = (h.articleCard != null && h.articleCard.getVisibility() == View.VISIBLE)
                ? h.articleCard : h.bubble;
        com.haligali.messenger.util.UiHaptics.longPress(anchor);
        if (selectionMode) { toggleSelection(msg); return; }
        pulseId = msg.id;
        int ap = h.getBindingAdapterPosition();
        if (ap != RecyclerView.NO_POSITION) notifyItemChanged(ap);
        if (msg.outgoing && msg.status < 0 && msg.status != Msg.STATUS_QUEUED) actionListener.onRetry(msg);
        else actionListener.onMessageAction(msg, anchor);
    }

    /**
     * Attach the like/article gesture detectors to every child view, so
     * double-tap-to-like and long-press work anywhere on the message (text,
     * meta, album, poll, buttons, link preview), not only on zones whose
     * clickable children let the touch bubble up to the bubble itself.
     * Photo/file surfaces keep their own photo gesture (single tap opens),
     * as does the article cover photo (single tap opens it full-size).
     */
    /** True when the raw tap lands on a link span inside body/article text. */
    private boolean isTapOnLink(H h, android.view.MotionEvent event) {
        try {
            android.widget.TextView[] texts = {h.body, h.articleBody};
            int[] loc = new int[2];
            for (android.widget.TextView tv : texts) {
                if (tv == null || tv.getVisibility() != View.VISIBLE || tv.getLayout() == null) continue;
                tv.getLocationOnScreen(loc);
                float x = event.getRawX() - loc[0];
                float y = event.getRawY() - loc[1];
                if (x < tv.getPaddingLeft() || y < tv.getPaddingTop()
                        || x >= tv.getWidth() - tv.getPaddingRight()
                        || y >= tv.getHeight() - tv.getPaddingBottom()) continue;
                android.text.Layout layout = tv.getLayout();
                int line = layout.getLineForVertical((int) (y - tv.getPaddingTop()));
                int off = layout.getOffsetForHorizontal(line, x - tv.getPaddingLeft());
                CharSequence text = tv.getText();
                if (text == null || off < 0 || off > text.length()) continue;
                if (!(text instanceof android.text.Spanned)) continue;
                android.text.Spanned sp = (android.text.Spanned) text;
                int probe = Math.min(off, Math.max(0, text.length() - 1));
                if (sp.getSpans(probe, probe + 1, android.text.style.URLSpan.class).length > 0) return true;
                if (sp.getSpans(probe, probe + 1, android.text.style.ClickableSpan.class).length > 0) return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private void attachMessageGestures(View parent, H h, boolean inArticle) {
        if (parent == null || !(parent instanceof ViewGroup)) return;
        // For an article message EVERY descendant tracks the manual press:
        // whichever view ends up as the touch target (clickable card, bubble,
        // chip, meta row...) then receives the matching ACTION_UP and cancels
        // the timer. Tracking only inside the card left taps on its background
        // or the bubble with a dangling timer that fired the menu on any tap.
        boolean articleMsg = h.currentMsg != null
                && com.haligali.messenger.util.Article.isArticle(h.currentMsg.text);
        ViewGroup group = (ViewGroup) parent;
        for (int i = 0; i < group.getChildCount(); i++) {
            View child = group.getChildAt(i);
            if (child == h.image || child == h.fileRow || child == h.articleImage
                    || child == h.inlineVideo) continue;
            boolean art = inArticle || articleMsg || child == h.articleCard;
            View.OnTouchListener listener = art ? h.articleTouchListener : h.likeTouchListener;
            if (listener != null) child.setOnTouchListener(listener);
            if (child instanceof ViewGroup) attachMessageGestures(child, h, art);
        }
    }

    /** Cover photo of an article: the first {@code <img>} in the body. */
    /** Render article buttons as native pills directly under the article card. */
    private void bindArticleButtons(H h, java.util.List<java.util.List<RichText.ArticleButton>> groups) {
        if (h.articleButtons == null) return;
        h.articleButtons.removeAllViews();
        if (groups == null || groups.isEmpty()) {
            h.articleButtons.setVisibility(View.GONE);
            return;
        }
        h.articleButtons.setVisibility(View.VISIBLE);
        Context ctx = h.itemView.getContext();
        boolean firstRow = true;
        for (java.util.List<RichText.ArticleButton> group : groups) {
            if (group == null || group.isEmpty()) continue;
            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rowLp.topMargin = firstRow ? 0 : dp(h, 6);
            row.setLayoutParams(rowLp);
            firstRow = false;
            boolean single = group.size() == 1;
            for (int i = 0; i < group.size(); i++) {
                final RichText.ArticleButton btn = group.get(i);
                TextView tv = new TextView(ctx);
                tv.setText(btn.label);
                tv.setGravity(Gravity.CENTER);
                tv.setTextSize(15f);
                com.haligali.messenger.util.FontPrefs.applyStyle(tv, android.graphics.Typeface.BOLD);
                tv.setMaxLines(2);
                tv.setEllipsize(android.text.TextUtils.TruncateAt.END);
                // Project redesign: dark capsule with a subtle outline instead of
                // the bright article-supplied fill colour.
                tv.setTextColor(ContextCompat.getColor(ctx, R.color.chats_text_primary));
                tv.setBackgroundResource(R.drawable.bg_chats_action_pill);
                tv.setElevation(dp(h, 2));
                tv.setPadding(dp(h, 16), dp(h, 11), dp(h, 16), dp(h, 11));
                tv.setClickable(true);
                tv.setFocusable(true);
                LinearLayout.LayoutParams lp;
                if (single) {
                    lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                } else {
                    lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                    if (i > 0) lp.setMarginStart(dp(h, 6));
                }
                tv.setLayoutParams(lp);
                tv.setOnClickListener(v -> {
                    final String safeUrl = normalizeExternalUrl(btn.url);
                    if (safeUrl == null) {
                        android.widget.Toast.makeText(ctx, R.string.msg_link_open_failed, android.widget.Toast.LENGTH_SHORT).show();
                        return;
                    }
                    try {
                        Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(safeUrl));
                        ctx.startActivity(intent);
                    } catch (Throwable t) {
                        android.widget.Toast.makeText(ctx, R.string.msg_link_open_failed, android.widget.Toast.LENGTH_SHORT).show();
                    }
                });
                row.addView(tv);
            }
            h.articleButtons.addView(row);
        }
        if (h.articleButtons.getChildCount() == 0) h.articleButtons.setVisibility(View.GONE);
    }

    private void bindArticlePhoto(H h, String photo) {
        if (h.articleImage == null) return;
        if (photo == null || photo.isEmpty()) {
            h.articleImage.setTag(null);
            h.articleImage.setImageDrawable(null);
            h.articleImage.setVisibility(View.GONE);
            return;
        }
        h.articleImage.setTag(photo);
        h.articleImage.setImageDrawable(null);
        // Scale the whole picture down to the article width; never crop it
        // (fixed-height centerCrop cut wide covers like the release banner).
        h.articleImage.setAdjustViewBounds(true);
        h.articleImage.setScaleType(android.widget.ImageView.ScaleType.FIT_CENTER);
        // Single tap opens the cover full-size in the system image viewer;
        // attachMessageGestures deliberately skips this view.
        if (h.articlePhotoTouchListener != null) {
            h.articleImage.setOnTouchListener(h.articlePhotoTouchListener);
        }
        h.articleImage.setVisibility(View.VISIBLE);
        com.haligali.messenger.util.LinkPreviewFetcher.loadImage(photo, 1200, bmp -> {
            if (bmp == null) return;
            h.itemView.post(() -> {
                if (photo.equals(h.articleImage.getTag())) h.articleImage.setImageBitmap(bmp);
            });
        });
    }

    /** Seamless Telegram-style mosaic: one clipped block, no gaps, rounded outer corners. */
    private void bindAlbum(H h, Msg m) {
        if (h.albumContainer == null) return;
        java.util.List<String> urls = m.albumMediaUrls;
        if (urls == null || urls.size() < 2) { h.albumContainer.setVisibility(View.GONE); return; }
        h.albumContainer.setVisibility(View.VISIBLE);
        h.albumContainer.removeAllViews();
        h.albumContainer.setOrientation(android.widget.LinearLayout.VERTICAL);
        h.albumContainer.setClipToPadding(false);
        if (h.albumContainer instanceof RoundedLinearLayout) {
            ((RoundedLinearLayout) h.albumContainer).setClipRadiusPx(dp(h, 10));
        }
        // BubbleDrawable reserves 8dp for the tail on the sender side. Without
        // that extra inset the album edge sits on the contour and looks cut off
        // (right on outgoing, left on incoming). Keep an even 4dp gutter from
        // the visible bubble edge on both sides and from the top.
        if (wallMode) {
            h.bubble.setPadding(0, 0, 0, 0);
        } else if (!showsQuote(m)) {
            int gutter = dp(h, 4);
            int tailInset = dp(h, 8);
            int padL = gutter + (m.outgoing ? 0 : tailInset);
            int padR = gutter + (m.outgoing ? tailInset : 0);
            h.bubble.setPadding(padL, gutter, padR, 0);
        }
        Context ctx = h.itemView.getContext();
        // Respect the real row width (list padding + bubble padding), otherwise
        // the right edge of the mosaic is clipped on outgoing and the left on incoming.
        int containerW = wallMode
                ? Math.max(dp(h, 160), wallPostWidth(h) - dp(h, 24))
                : Math.min(dp(h, 300), mediaMaxWidth(h, wallMode ? 0.95f : 0.75f));
        if (containerW < dp(h, 120)) containerW = dp(h, 120);
        int n = urls.size();
        int show = Math.min(n, com.haligali.messenger.util.MediaStore.MAX_ALBUM_PHOTOS);
        // Kick off decryption for remote AES blobs; ChatStore notifies when each
        // cached file lands and the row rebinds with local thumbnails.
        boolean needDl = false;
        for (int i = 0; i < show; i++) {
            if (com.haligali.messenger.util.MediaStore.albumLocalSource(ctx, m, i) == null
                    && m.albumMediaKeys != null
                    && i < m.albumMediaKeys.size() && m.albumMediaKeys.get(i) != null
                    && !m.albumMediaKeys.get(i).isEmpty()
                    && urls.get(i) != null && !urls.get(i).startsWith("content://")) {
                needDl = true;
                break;
            }
        }
        if (needDl) com.haligali.messenger.util.MediaStore.downloadAlbumAsync(ctx, m);

        int halfW = containerW / 2;
        int thirdW = containerW / 3;
        int containerH;
        if (show == 2) containerH = halfW;
        else if (show == 3) containerH = containerW;
        else if (show == 4) containerH = containerW;
        else if (show == 5) containerH = halfW + thirdW;
        else containerH = containerW;
        android.widget.LinearLayout.LayoutParams cLp = (android.widget.LinearLayout.LayoutParams) h.albumContainer.getLayoutParams();
        if (cLp != null) {
            cLp.width = containerW;
            cLp.height = containerH;
            cLp.gravity = Gravity.START;
            if (wallMode) {
                int m12 = dp(h, 12);
                cLp.setMargins(m12, dp(h, 10), m12, dp(h, 6));
            } else {
                cLp.setMargins(0, 0, 0, 0);
            }
            h.albumContainer.setLayoutParams(cLp);
        }
        h.albumContainer.setPadding(0, 0, 0, 0);

        int remaining = n - show;
        boolean overlayLast = remaining > 0;
        if (show == 1) {
            h.albumContainer.addView(makeAlbumCell(ctx, h, m, 0, containerW, containerH, false, 0));
            return;
        }
        if (show == 2) {
            android.widget.LinearLayout row = albumRow(ctx, containerW, containerH);
            row.addView(makeAlbumCell(ctx, h, m, 0, halfW, containerH, false, 0));
            row.addView(makeAlbumCell(ctx, h, m, 1, containerW - halfW, containerH, false, 0));
            h.albumContainer.addView(row);
            return;
        }
        if (show == 3) {
            int topH = halfW;
            int botH = containerH - topH;
            h.albumContainer.addView(makeAlbumCell(ctx, h, m, 0, containerW, topH, false, 0));
            android.widget.LinearLayout row = albumRow(ctx, containerW, botH);
            row.addView(makeAlbumCell(ctx, h, m, 1, halfW, botH, false, 0));
            row.addView(makeAlbumCell(ctx, h, m, 2, containerW - halfW, botH, false, 0));
            h.albumContainer.addView(row);
            return;
        }
        if (show == 4) {
            int rowH = containerH / 2;
            android.widget.LinearLayout top = albumRow(ctx, containerW, rowH);
            top.addView(makeAlbumCell(ctx, h, m, 0, halfW, rowH, false, 0));
            top.addView(makeAlbumCell(ctx, h, m, 1, containerW - halfW, rowH, false, 0));
            h.albumContainer.addView(top);
            int botH = containerH - rowH;
            android.widget.LinearLayout bot = albumRow(ctx, containerW, botH);
            bot.addView(makeAlbumCell(ctx, h, m, 2, halfW, botH, false, 0));
            bot.addView(makeAlbumCell(ctx, h, m, 3, containerW - halfW, botH, overlayLast, remaining));
            h.albumContainer.addView(bot);
            return;
        }
        // Five (or more): two large cells on top, three compact below, no seams.
        int topH = halfW;
        int botH = containerH - topH;
        android.widget.LinearLayout top = albumRow(ctx, containerW, topH);
        top.addView(makeAlbumCell(ctx, h, m, 0, halfW, topH, false, 0));
        top.addView(makeAlbumCell(ctx, h, m, 1, containerW - halfW, topH, false, 0));
        h.albumContainer.addView(top);
        android.widget.LinearLayout bot = albumRow(ctx, containerW, botH);
        bot.addView(makeAlbumCell(ctx, h, m, 2, thirdW, botH, false, 0));
        bot.addView(makeAlbumCell(ctx, h, m, 3, thirdW, botH, false, 0));
        bot.addView(makeAlbumCell(ctx, h, m, 4, containerW - 2 * thirdW, botH, overlayLast, remaining));
        h.albumContainer.addView(bot);
    }

    private android.widget.LinearLayout albumRow(Context ctx, int w, int hh) {
        android.widget.LinearLayout row = new android.widget.LinearLayout(ctx);
        row.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        row.setLayoutParams(new android.widget.LinearLayout.LayoutParams(w, hh));
        row.setClipChildren(true);
        row.setClipToPadding(true);
        return row;
    }

    /** Voter identity used to show this user's own choice. */
    private String pollVoterKey;
    public void setPollVoterKey(@NonNull String key) { this.pollVoterKey = key; }

    private void bindPoll(H h, Msg m) {
        if (h.pollContainer == null) return;
        String q = m.pollQuestion;
        java.util.List<String> opts = m.pollOptions;
        boolean multi = false;
        if (q == null || q.trim().isEmpty()) {
            com.haligali.messenger.util.Poll.Data d = com.haligali.messenger.util.Poll.parse(m.text);
            if (d == null) { h.pollContainer.setVisibility(View.GONE); return; }
            q = d.question;
            opts = d.options;
            multi = d.multi;
        }
        h.pollContainer.setVisibility(View.VISIBLE);
        h.pollContainer.removeAllViews();
        // The raw HGPOLL1 payload must never show as message text.
        h.body.setVisibility(View.GONE);
        // Poll has MATCH_PARENT children; keep bubble at a readable max width.
        LinearLayout.LayoutParams bubbleLpPoll = (LinearLayout.LayoutParams) h.bubble.getLayoutParams();
        bubbleLpPoll.width = (int) (h.itemView.getResources().getDisplayMetrics().widthPixels * (wallMode ? 0.84f : 0.74f));
        h.bubble.setLayoutParams(bubbleLpPoll);
        Context ctx = h.itemView.getContext();
        int mainColor = ContextCompat.getColor(ctx,
                m.outgoing ? R.color.hg_bubble_out_text : R.color.hg_text);
        int secondColor = ContextCompat.getColor(ctx,
                m.outgoing ? R.color.hg_meta_on_primary : R.color.hg_text_2);
        int accent = ContextCompat.getColor(ctx, R.color.hg_primary);
        int dividerColor = ContextCompat.getColor(ctx, R.color.hg_tick_on_primary_dim);
        // Readable green for poll text/links on the bubble surface: the brand accent
        // itself is too light on the pale outgoing bubble and on the white incoming one.
        int linkColor = ContextCompat.getColor(ctx,
                m.outgoing ? R.color.hg_bubble_out_text : R.color.hg_primary_text);

        TextView qv = new TextView(ctx);
        qv.setText(q);
        qv.setTextSize(16f);
        com.haligali.messenger.util.FontPrefs.applyStyle(qv, android.graphics.Typeface.BOLD);
        qv.setTextColor(mainColor);
        qv.setLineSpacing(dp(h, 2), 1f);
        qv.setPadding(0, dp(h, 2), 0, dp(h, 2));
        h.pollContainer.addView(qv);

        TextView subtitle = new TextView(ctx);
        subtitle.setText(R.string.attach_poll);
        subtitle.setTextSize(12f);
        subtitle.setTextColor(secondColor);
        subtitle.setPadding(0, 0, 0, dp(h, 8));
        h.pollContainer.addView(subtitle);

        java.util.List<String> options = opts == null ? new java.util.ArrayList<String>() : opts;
        int[] counts = com.haligali.messenger.util.PollStore.counts(m.id, options.size());
        int total = com.haligali.messenger.util.PollStore.voters(m.id);
        java.util.Set<Integer> mine = com.haligali.messenger.util.PollStore.votesOf(m.id, pollVoterKey);
        boolean hasVoted = !mine.isEmpty();

        for (int i = 0; i < options.size(); i++) {
            String o = options.get(i);
            if (o == null) continue;
            final int index = i;
            boolean chosen = mine.contains(i);
            int pct = total > 0 ? Math.round(counts[i] * 100f / total) : 0;

            android.widget.LinearLayout row = new android.widget.LinearLayout(ctx);
            row.setOrientation(android.widget.LinearLayout.VERTICAL);
            row.setPadding(dp(h, 10), dp(h, 8), dp(h, 10), dp(h, 8));
            row.setMinimumHeight(dp(h, 44));

            android.graphics.drawable.GradientDrawable rowBg = new android.graphics.drawable.GradientDrawable();
            rowBg.setCornerRadius(dp(h, 10));
            rowBg.setColor(chosen ? ContextCompat.getColor(ctx, R.color.hg_poll_row_selected) : Color.TRANSPARENT);
            row.setBackground(rowBg);

            android.widget.LinearLayout top = new android.widget.LinearLayout(ctx);
            top.setOrientation(android.widget.LinearLayout.HORIZONTAL);
            top.setGravity(android.view.Gravity.TOP);

            // Checkbox indicator.
            TextView check = new TextView(ctx);
            check.setText(chosen ? "✓" : "");
            check.setTextSize(11f);
            com.haligali.messenger.util.FontPrefs.applyStyle(check, android.graphics.Typeface.BOLD);
            check.setGravity(android.view.Gravity.CENTER);
            check.setTextColor(ContextCompat.getColor(ctx, R.color.hg_on_primary));
            android.graphics.drawable.GradientDrawable box = new android.graphics.drawable.GradientDrawable();
            box.setCornerRadius(dp(h, 6));
            box.setStroke(Math.max(1, dp(h, 1)), chosen ? accent : dividerColor);
            box.setColor(chosen ? accent : Color.TRANSPARENT);
            check.setBackground(box);
            android.widget.LinearLayout.LayoutParams checkLp = new android.widget.LinearLayout.LayoutParams(dp(h, 20), dp(h, 20));
            checkLp.topMargin = dp(h, 1);
            checkLp.setMarginEnd(dp(h, 10));
            top.addView(check, checkLp);

            TextView label = new TextView(ctx);
            label.setText(o);
            label.setTextSize(14f);
            label.setTextColor(mainColor);
            label.setLineSpacing(dp(h, 1), 1f);
            if (chosen) com.haligali.messenger.util.FontPrefs.applyStyle(label, android.graphics.Typeface.BOLD);
            android.widget.LinearLayout.LayoutParams labelLp = new android.widget.LinearLayout.LayoutParams(
                    0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            labelLp.setMarginEnd(dp(h, 8));
            top.addView(label, labelLp);

            TextView tally = new TextView(ctx);
            tally.setText(hasVoted || total > 0 ? (pct + "%") : "");
            tally.setTextSize(12f);
            com.haligali.messenger.util.FontPrefs.applyStyle(tally, android.graphics.Typeface.BOLD);
            tally.setTextColor(chosen ? linkColor : secondColor);
            tally.setGravity(android.view.Gravity.END);
            top.addView(tally, new android.widget.LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT));

            row.addView(top);

            // Progress / count line.
            android.widget.LinearLayout meta = new android.widget.LinearLayout(ctx);
            meta.setOrientation(android.widget.LinearLayout.HORIZONTAL);
            meta.setGravity(android.view.Gravity.CENTER_VERTICAL);
            meta.setPadding(dp(h, 30), dp(h, 4), 0, 0);

            android.widget.ProgressBar bar = new android.widget.ProgressBar(ctx, null, android.R.attr.progressBarStyleHorizontal);
            bar.setMax(100);
            bar.setProgress(Math.max(0, Math.min(100, pct)));
            bar.setIndeterminate(false);
            android.graphics.drawable.Drawable prog = bar.getProgressDrawable() != null ? bar.getProgressDrawable().mutate() : null;
            if (prog instanceof android.graphics.drawable.LayerDrawable) {
                android.graphics.drawable.LayerDrawable ld = (android.graphics.drawable.LayerDrawable) prog;
                android.graphics.drawable.Drawable bg = ld.findDrawableByLayerId(android.R.id.background);
                android.graphics.drawable.Drawable pr = ld.findDrawableByLayerId(android.R.id.progress);
                if (bg != null) bg.setTint((secondColor & 0x00FFFFFF) | 0x33000000);
                if (pr != null) pr.setTint(chosen ? linkColor : dividerColor);
            }
            android.widget.LinearLayout.LayoutParams barLp = new android.widget.LinearLayout.LayoutParams(
                    0, dp(h, 4), 1f);
            barLp.setMarginEnd(dp(h, 8));
            meta.addView(bar, barLp);

            TextView count = new TextView(ctx);
            count.setText(String.valueOf(counts[i]));
            count.setTextSize(12f);
            count.setTextColor(secondColor);
            meta.addView(count);

            row.addView(meta);

            if (m.id != null && !m.id.isEmpty() && !m.deletedForAll) {
                row.setClickable(true);
                row.setFocusable(true);
                row.setOnClickListener(v -> {
                    if (actionListener != null) actionListener.onPollVote(m, index);
                });
            }
            android.widget.LinearLayout.LayoutParams rowLp = new android.widget.LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
            rowLp.bottomMargin = dp(h, 6);
            h.pollContainer.addView(row, rowLp);
        }

        View divider = new View(ctx);
        divider.setBackgroundColor(dividerColor);
        android.widget.LinearLayout.LayoutParams divLp = new android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT, dp(h, 1));
        divLp.topMargin = dp(h, 2);
        divLp.bottomMargin = dp(h, 8);
        h.pollContainer.addView(divider, divLp);

        android.widget.LinearLayout footerRow = new android.widget.LinearLayout(ctx);
        footerRow.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        footerRow.setGravity(android.view.Gravity.CENTER_VERTICAL);

        TextView footer = new TextView(ctx);
        String foot = ctx.getString(R.string.poll_votes, total);
        if (multi) foot += " · " + ctx.getString(R.string.poll_multi_hint);
        footer.setText(foot);
        footer.setTextSize(12f);
        footer.setTextColor(secondColor);
        footerRow.addView(footer, new android.widget.LinearLayout.LayoutParams(
                0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView action = new TextView(ctx);
        action.setText(hasVoted ? R.string.poll_votes : R.string.poll_vote_action);
        if (hasVoted) {
            action.setText(ctx.getString(R.string.poll_votes, total));
            footer.setText(multi ? ctx.getString(R.string.poll_multi_hint) : ctx.getString(R.string.attach_poll));
        } else {
            action.setText(R.string.poll_vote_action);
        }
        action.setTextSize(13f);
        com.haligali.messenger.util.FontPrefs.applyStyle(action, android.graphics.Typeface.BOLD);
        action.setTextColor(linkColor);
        action.setPadding(dp(h, 10), dp(h, 6), dp(h, 10), dp(h, 6));
        action.setBackgroundResource(R.drawable.tab_ripple);
        final boolean multiChoice = multi;
        if (!hasVoted && m.id != null && !m.id.isEmpty() && !m.deletedForAll) {
            action.setOnClickListener(v -> android.widget.Toast.makeText(ctx, multiChoice ? R.string.poll_multi_hint : R.string.poll_vote_action, android.widget.Toast.LENGTH_SHORT).show());
        }
        footerRow.addView(action);
        h.pollContainer.addView(footerRow);
    }

    private void bindButtons(H h, Msg m) {
        if (h.buttonsContainer == null) return;
        // Важно: контейнер переиспользуется RecyclerView — чистим старые кнопки,
        // иначе при каждом rebind они накапливаются (бот-чаты -> лаги/OOM/краш).
        h.buttonsContainer.removeAllViews();
        java.util.List<String> labels = m.buttonLabels;
        java.util.List<String> urls = m.buttonUrls;
        if (labels == null || labels.isEmpty()) { h.buttonsContainer.setVisibility(View.GONE); return; }
        h.buttonsContainer.setVisibility(View.VISIBLE);
        Context ctx = h.itemView.getContext();
        for (int i = 0; i < labels.size(); i++) {
            String label = labels.get(i);
            if (label == null || label.isEmpty()) continue;
            final String url = (urls != null && i < urls.size()) ? urls.get(i) : null;
            TextView btn = new TextView(ctx);
            btn.setText(label);
            btn.setTextSize(13f);
            com.haligali.messenger.util.FontPrefs.applyStyle(btn, android.graphics.Typeface.BOLD);
            btn.setTextColor(ContextCompat.getColor(ctx,
                    m.outgoing ? R.color.hg_bubble_out_text : R.color.hg_text));
            btn.setPadding(dp(h, 12), dp(h, 6), dp(h, 12), dp(h, 6));
            btn.setBackgroundResource(R.drawable.bg_chip_stroke);
            btn.setOnClickListener(v -> {
                final String safeUrl = normalizeExternalUrl(url);
                if (safeUrl == null) return;
                try {
                    Intent i2 = new Intent(Intent.ACTION_VIEW, Uri.parse(safeUrl));
                    i2.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    v.getContext().startActivity(i2);
                } catch (Throwable ignored) {}
            });
            h.buttonsContainer.addView(btn);
        }
    }

    /**
     * A pasted @channelname / @botname resolves to our public https link, so the
     * normal OG preview pipeline renders name, description and photo for it.
     * Plain user mentions intentionally get no preview card.
     */
    private static String internalMentionLink(String text) {
        if (text == null) return null;
        try {
            String plain = RichText.toPlain(text);
            java.util.regex.Matcher mt = MENTION_RE.matcher(plain);
            while (mt.find()) {
                String name = mt.group(1).toLowerCase(Locale.ROOT);
                String room = name + "@conference.localhost";
                if (com.haligali.messenger.data.ChatStore.hasThread(room)) {
                    return com.haligali.messenger.util.ChannelAddress.publicLink(room);
                }
                if (com.haligali.messenger.util.Usernames.isBot(name + "@localhost")) {
                    return com.haligali.messenger.util.ChannelAddress.botLink(name);
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    /** Open own entity links (web hosts and hydra:// deep links) inside the app. */
    private static boolean openInternalLink(Context ctx, String link) {
        try {
            Uri u = Uri.parse(link);
            String scheme = u.getScheme();
            String host = u.getHost();
            String path = u.getPath() == null ? "" : u.getPath();
            String section;
            String arg;
            if (scheme != null && (scheme.equalsIgnoreCase("hydra") || scheme.equalsIgnoreCase("haligali"))) {
                // hydra://c/<name>, hydra://u/<user>, hydra://b/<bot> ...
                section = host == null ? "" : host.toLowerCase(Locale.ROOT);
                String[] hseg = path.split("/");
                arg = hseg.length > 1 ? hseg[1].split("@")[0].toLowerCase(Locale.ROOT) : "";
                if ("stickerpack".equals(section)) {
                    String id = u.getQueryParameter("id");
                    // Inline packs carry no id: the preview needs the full link.
                    if (id == null || id.isEmpty()) {
                        if (ctx instanceof android.app.Activity) {
                            StickerPreview.showLink((android.app.Activity) ctx, link, null);
                            return true;
                        }
                        return false;
                    }
                    section = "s";
                    arg = id.toLowerCase(Locale.ROOT);
                }
            } else if (host != null && host.toLowerCase(Locale.ROOT).endsWith(".hydrachat.online")
                    && !(host.equalsIgnoreCase("hydrachat.online")
                         || host.equalsIgnoreCase("panel.hydrachat.online"))) {
                // External subdomain links: <name>.member/.channel/.bot/.app…
                String hl = host.toLowerCase(Locale.ROOT);
                String suffix = ".member.hydrachat.online";
                if (hl.endsWith(suffix)) {
                    section = "u";
                    arg = hl.substring(0, hl.length() - suffix.length());
                } else if (hl.endsWith(".channel.hydrachat.online")) {
                    section = "c";
                    arg = hl.substring(0, hl.length() - ".channel.hydrachat.online".length());
                } else if (hl.endsWith(".bot.hydrachat.online")) {
                    section = "b";
                    arg = hl.substring(0, hl.length() - ".bot.hydrachat.online".length());
                } else {
                    // <app>.app.hydrachat.online: let the browser/redirector
                    // deliver the download; there is no in-app destination.
                    return false;
                }
            } else {
                if (host == null || !(host.equalsIgnoreCase("hydrachat.online")
                        || host.equalsIgnoreCase("panel.hydrachat.online")
                        || host.equalsIgnoreCase("hydra.h2onetwork.pro")
                        || host.equalsIgnoreCase("xmpp.h2onetwork.pro"))) return false;
                String[] seg = path.split("/");
                if (seg.length < 3) {
                    // Short root link: https://hydrachat.online/<handle>.
                    com.haligali.messenger.util.EntityLinks.Entity e =
                            com.haligali.messenger.util.EntityLinks.fromLink(link);
                    if (e == null) return false;
                    section = e.section;
                    arg = e.name;
                    // Короткий /<id> без суффикса может быть id мини-приложения.
                    if ("u".equals(section)
                            && com.haligali.messenger.miniapp.MiniAppRegistry.INSTANCE.byId(arg) != null) {
                        section = "app";
                    }
                } else {
                    section = seg[1];
                    arg = seg[2].split("@")[0].toLowerCase(Locale.ROOT);
                }
            }
            if (arg.isEmpty()) return false;
            if ("s".equals(section) || "sticker".equals(section)
                    || "e".equals(section) || "emoji".equals(section)) {
                // Sticker/emoji pack: hydra://sticker/<name>, /emoji/<name>, /s/<id>.
                if (ctx instanceof android.app.Activity) {
                    android.app.Activity act = (android.app.Activity) ctx;
                    com.haligali.messenger.util.StickerStore.Pack local =
                            com.haligali.messenger.util.StickerStore.findPackByName(ctx, arg);
                    if (local != null) {
                        StickerPreview.present(act, local, null);
                    } else {
                        StickerPreview.showLink(act, "hydra://stickerpack?id=" + arg, null);
                    }
                    return true;
                }
                return false;
            }
            if ("my_space".equals(section)) {
                Intent i = new Intent(ctx, ChatsActivity.class);
                i.setAction(Intent.ACTION_VIEW);
                i.setData(Uri.parse(link));
                if (!(ctx instanceof android.app.Activity)) i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(i);
                return true;
            }
            if ("c".equals(section) || "join".equals(section)) {
                final String room = arg + "@conference.localhost";
                final String inviteToken = u.getQueryParameter("t");
                new Thread(() -> {
                    try {
                        // Invite links admit via the token first (redeem
                        // grants membership server-side), then join.
                        if (inviteToken != null && !inviteToken.isEmpty()) {
                            com.haligali.messenger.XmppManager.get(ctx).redeemServerInvite(room, inviteToken);
                        }
                        com.haligali.messenger.XmppManager.get(ctx).acceptChannelInvite(room);
                    } catch (Throwable t) {
                        // The chat still opens; it just may show an empty room
                        // the account never actually joined.
                        com.haligali.messenger.util.DiagLog.w("JOIN",
                                "link join failed room=" + room + ": " + t);
                    }
                }, "preview-join").start();
                Intent i = new Intent(ctx, ChatKitChatActivity.class);
                i.putExtra(ChatActivity.EXTRA_PEER, room);
                i.putExtra(ChatActivity.EXTRA_TITLE, arg);
                if (!(ctx instanceof android.app.Activity)) i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(i);
                return true;
            }
            if ("a".equals(section) || "app".equals(section)) {
                com.haligali.messenger.miniapp.MiniApp app =
                        com.haligali.messenger.miniapp.MiniAppRegistry.INSTANCE.byId(arg);
                if (app != null) {
                    com.haligali.messenger.miniapp.MiniAppRegistry.INSTANCE.open(ctx, arg);
                    return true;
                }
            }
            if ("b".equals(section) || "u".equals(section) || "chat".equals(section)) {
                String user = arg + "@localhost";
                Intent i = new Intent(ctx, ChatKitChatActivity.class);
                i.putExtra(ChatActivity.EXTRA_PEER, user);
                i.putExtra(ChatActivity.EXTRA_TITLE, com.haligali.messenger.XmppManager.displayName(user));
                if (!(ctx instanceof android.app.Activity)) i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(i);
                return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    /** Replace HGEMO1 custom-emoji tokens with alt chars or loaded images. */
    private CharSequence applyEmojiTokens(CharSequence src, Msg m, int pos, float textSizePx) {
        if (src == null || src.toString().indexOf("HGEMO1:") < 0) return src;
        SpannableStringBuilder sb = new SpannableStringBuilder(src);
        // Collect first (offsets shift on replace), then apply back-to-front.
        java.util.List<int[]> spans = new java.util.ArrayList<>();
        java.util.List<String[]> groups = new java.util.ArrayList<>();
        java.util.regex.Matcher m2 = EMOJI_TOKEN_RE.matcher(sb);
        while (m2.find()) {
            spans.add(new int[]{m2.start(), m2.end()});
            groups.add(new String[]{m2.group(1), m2.group(2), m2.group(3)});
        }
        Context ctx = hostContext;
        for (int i = spans.size() - 1; i >= 0; i--) {
            String ref = groups.get(i)[0];
            int idx;
            try { idx = Integer.parseInt(groups.get(i)[1]); } catch (Throwable t) { continue; }
            String alt = groups.get(i)[2];
            int start = spans.get(i)[0];
            int end = spans.get(i)[1];
            String cacheKey = ref + "#" + idx;
            android.graphics.Bitmap bmp = EMOJI_BMP_CACHE.get(cacheKey);
            if (bmp == null) {
                bmp = tryLoadCachedEmojiBitmap(ctx, ref, idx);
                if (bmp != null) EMOJI_BMP_CACHE.put(cacheKey, bmp);
            }
            if (bmp != null) {
                sb.replace(start, end, "\uFFFC");
                int sizePx = (int) (textSizePx > 0 ? textSizePx * 1.2f : dp2(ctx, 20));
                if (sizePx < dp2(ctx, 16)) sizePx = dp2(ctx, 16);
                android.graphics.drawable.BitmapDrawable dr =
                        new android.graphics.drawable.BitmapDrawable(ctx.getResources(), bmp);
                dr.setBounds(0, 0, sizePx, sizePx);
                sb.setSpan(new android.text.style.ImageSpan(dr, android.text.style.ImageSpan.ALIGN_BASELINE),
                        start, start + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            } else if (EMOJI_FAILED.contains(cacheKey)) {
                sb.replace(start, end, alt);
            } else {
                sb.replace(start, end, alt);
                scheduleEmojiLoad(ctx, ref, idx, cacheKey, m);
            }
        }
        return sb;
    }

    /** Try to decode an already-cached emoji bitmap from disk without network (main thread safe-ish). */
    private android.graphics.Bitmap tryLoadCachedEmojiBitmap(Context ctx, String ref, int idx) {
        try {
            com.haligali.messenger.util.StickerStore.Sticker st =
                    com.haligali.messenger.util.StickerStore.resolveEmojiItem(ctx, ref, idx);
            if (st == null || st.url == null || st.key == null || st.key.isEmpty()) return null;
            String safe = "emoji".replaceAll("[^a-zA-Z0-9._-]", "_");
            java.io.File out = new java.io.File(new java.io.File(ctx.getCacheDir(), "media"),
                    Math.abs(st.url.hashCode()) + "_" + safe);
            if (!out.exists() || out.length() <= 0) return null;
            android.graphics.BitmapFactory.Options opts = new android.graphics.BitmapFactory.Options();
            opts.inJustDecodeBounds = true;
            android.graphics.BitmapFactory.decodeFile(out.getAbsolutePath(), opts);
            int target = 100;
            int sample = 1;
            while (opts.outWidth / sample > target * 2 || opts.outHeight / sample > target * 2) sample *= 2;
            opts.inSampleSize = sample;
            opts.inJustDecodeBounds = false;
            android.graphics.Bitmap bmp = android.graphics.BitmapFactory.decodeFile(out.getAbsolutePath(), opts);
            if (bmp != null && (bmp.getWidth() != target || bmp.getHeight() != target)) {
                bmp = android.graphics.Bitmap.createScaledBitmap(bmp, target, target, true);
            }
            return bmp;
        } catch (Throwable t) {
            return null;
        }
    }

    private void scheduleEmojiLoad(Context ctx, String ref, int idx, String cacheKey, Msg msg) {
        if (ctx == null || EMOJI_FAILED.contains(cacheKey) || !EMOJI_LOADING.add(cacheKey)) return;
        new Thread(() -> {
            try {
                com.haligali.messenger.util.StickerStore.Sticker st =
                        com.haligali.messenger.util.StickerStore.resolveEmojiItem(ctx, ref, idx);
                if (st == null) {
                    com.haligali.messenger.util.StickerStore.Pack fetched =
                            com.haligali.messenger.util.StickerStore.fetchPack(ref);
                    if (fetched != null && idx >= 0 && idx < fetched.items.size()) st = fetched.items.get(idx);
                }
                android.graphics.Bitmap bmp = null;
                if (st != null && st.url != null && st.key != null && !st.key.isEmpty()) {
                    java.io.File f = com.haligali.messenger.util.MediaStore.downloadDecrypted(ctx, st.url, st.key, "emoji");
                    if (f != null) {
                        android.graphics.BitmapFactory.Options opts = new android.graphics.BitmapFactory.Options();
                        opts.inJustDecodeBounds = true;
                        android.graphics.BitmapFactory.decodeFile(f.getAbsolutePath(), opts);
                        int target = 100;
                        int sample = 1;
                        while (opts.outWidth / sample > target * 2 || opts.outHeight / sample > target * 2) sample *= 2;
                        opts.inSampleSize = sample;
                        opts.inJustDecodeBounds = false;
                        bmp = android.graphics.BitmapFactory.decodeFile(f.getAbsolutePath(), opts);
                        if (bmp != null && (bmp.getWidth() != target || bmp.getHeight() != target)) {
                            bmp = android.graphics.Bitmap.createScaledBitmap(bmp, target, target, true);
                        }
                    }
                }
                if (bmp != null) {
                    EMOJI_BMP_CACHE.put(cacheKey, bmp);
                    new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
                        int p2 = indexOfId(msg.id);
                        if (p2 >= 0) notifyItemChanged(p2);
                    });
                } else {
                    EMOJI_FAILED.add(cacheKey);
                }
            } catch (Throwable ignored) {
                EMOJI_FAILED.add(cacheKey);
            } finally {
                EMOJI_LOADING.remove(cacheKey);
            }
        }, "emoji-load").start();
    }

    private static int dp2(Context ctx, int v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }

    /** First @mention resolved to an entity: rooms with a local thread and
     *  bots win; otherwise the first mentioned user gets a card too.
     *  Special prefixes: @sticker_<name> → sticker pack, @app_<name> → Mini App,
     *  @emoji_<name> → emoji pack. */
    private static com.haligali.messenger.util.EntityLinks.Entity mentionEntity(Context context, String text) {
        if (text == null) return null;
        try {
            String plain = RichText.toPlain(text);
            java.util.regex.Matcher mt = MENTION_RE.matcher(plain);
            String firstUser = null;
            while (mt.find()) {
                String name = mt.group(1).toLowerCase(Locale.ROOT);
                if (context != null && name.endsWith("_space")) {
                    com.haligali.messenger.util.CommunityStore.Community space =
                            com.haligali.messenger.util.CommunityStore.bySlug(context, name);
                    if (space != null) {
                        String token = "private".equals(space.visibility) ? space.inviteToken : null;
                        return new com.haligali.messenger.util.EntityLinks.Entity(
                                "space", name,
                                com.haligali.messenger.util.SpaceCloudSync.deeplink(name, token), "");
                    }
                }
                // Special @sticker_<name> → sticker pack entity
                if (name.startsWith("sticker_")) {
                    String packName = name.substring("sticker_".length());
                    if (!packName.isEmpty()) {
                        return new com.haligali.messenger.util.EntityLinks.Entity(
                                "s", packName, com.haligali.messenger.util.ChannelAddress.stickerDeeplink(packName), "");
                    }
                }
                // Special @app_<name> → Mini App entity
                if (name.startsWith("app_")) {
                    String appId = name.substring("app_".length());
                    if (!appId.isEmpty()) {
                        return new com.haligali.messenger.util.EntityLinks.Entity(
                                "a", appId, com.haligali.messenger.util.ChannelAddress.appDeeplink(appId), "");
                    }
                }
                // Special @emoji_<name> → emoji pack entity
                if (name.startsWith("emoji_")) {
                    String packName = name.substring("emoji_".length());
                    if (!packName.isEmpty()) {
                        return new com.haligali.messenger.util.EntityLinks.Entity(
                                "e", packName, com.haligali.messenger.util.ChannelAddress.emojiDeeplink(packName), "");
                    }
                }
                String room = name + "@conference.localhost";
                if (com.haligali.messenger.data.ChatStore.hasThread(room)) {
                    return new com.haligali.messenger.util.EntityLinks.Entity(
                            "c", name, com.haligali.messenger.util.ChannelAddress.publicLink(room), "");
                }
                if (com.haligali.messenger.util.Usernames.isBot(name + "@localhost")) {
                    return new com.haligali.messenger.util.EntityLinks.Entity(
                            "b", name, com.haligali.messenger.util.ChannelAddress.botLink(name), "");
                }
                if (firstUser == null) firstUser = name;
            }
            if (firstUser != null) {
                return new com.haligali.messenger.util.EntityLinks.Entity(
                        "u", firstUser, com.haligali.messenger.util.EntityLinks.mentionLink("u", firstUser), "");
            }
        } catch (Throwable ignored) {}
        return null;
    }

    /** Entity preview card for internal deep links: avatar + name + type line.
     *  Resolved from local caches; missing avatars are fetched in the
     *  background and appear on the next bind (store-change refresh). */
    private void bindEntityPreview(H h, Msg m, com.haligali.messenger.util.EntityLinks.Entity ent) {
        if (h.entityRow == null) return;
        Context ctx = h.itemView.getContext();
        h.linkPreview.setVisibility(View.VISIBLE);
        LinearLayout.LayoutParams bubbleLpLink = (LinearLayout.LayoutParams) h.bubble.getLayoutParams();
        bubbleLpLink.width = (int) (h.itemView.getResources().getDisplayMetrics().widthPixels * (wallMode ? 0.84f : 0.74f));
        h.bubble.setLayoutParams(bubbleLpLink);
        h.linkPreview.setBackgroundResource(m.outgoing
                ? R.drawable.bg_link_preview_out : R.drawable.bg_link_preview_in);
        if (h.linkImage != null) { h.linkImage.setVisibility(View.GONE); h.linkImage.setImageDrawable(null); }
        if (h.linkTitle != null) h.linkTitle.setVisibility(View.GONE);
        if (h.linkDesc != null) h.linkDesc.setVisibility(View.GONE);
        if (h.linkDomain != null) h.linkDomain.setVisibility(View.GONE);
        h.entityRow.setVisibility(View.VISIBLE);

        String stored = null;
        try { stored = com.haligali.messenger.data.ChatStore.titleFor(ent.jid); } catch (Throwable ignored) {}
        String title = stored != null && !stored.trim().isEmpty() ? stored
                : ("@" + ent.name);
        int typeRes;
        if ("join".equals(ent.section)) {
            typeRes = R.string.entity_invite;
        } else if (ent.isRoom()) {
            com.haligali.messenger.model.ChatType t = com.haligali.messenger.data.ChatStore.typeOf(ent.jid);
            typeRes = t == com.haligali.messenger.model.ChatType.GROUP ? R.string.entity_group
                    : t == com.haligali.messenger.model.ChatType.CHANNEL ? R.string.entity_channel
                    : R.string.entity_community;
        } else if ("b".equals(ent.section) || com.haligali.messenger.util.Usernames.isBot(ent.jid)) {
            typeRes = R.string.entity_bot;
        } else if ("s".equals(ent.section) || "sticker".equals(ent.section)) {
            typeRes = R.string.entity_sticker;
        } else if ("a".equals(ent.section) || "app".equals(ent.section)) {
            typeRes = R.string.entity_app;
        } else if ("e".equals(ent.section) || "emoji".equals(ent.section)) {
            typeRes = R.string.entity_emoji;
        } else if ("space".equals(ent.section)) {
            typeRes = R.string.entity_space;
        } else {
            typeRes = R.string.entity_user;
        }
        String desc = "@" + ent.name + " · " + ctx.getString(typeRes);
        if (ent.isRoom()) {
            try {
                String rd = com.haligali.messenger.util.ChannelSettings.description(ctx, ent.jid);
                if (rd != null && !rd.trim().isEmpty()) {
                    desc = desc + "\n" + RichText.toPlain(rd).trim();
                }
            } catch (Throwable ignored) {}
        }
        if (h.entityTitle != null) {
            h.entityTitle.setText(title);
            h.entityTitle.setTextColor(ContextCompat.getColor(ctx,
                    m.outgoing ? R.color.hg_bubble_out_text : R.color.text_primary));
        }
        if (h.entityDesc != null) {
            h.entityDesc.setText(desc);
            h.entityDesc.setTextColor(ContextCompat.getColor(ctx,
                    m.outgoing ? R.color.hg_meta_on_primary : R.color.text_secondary));
        }
        boolean hasPhoto = false;
        if (h.entityPhoto instanceof RoundImageView) {
            // Round clip in the canvas: the bubble is software-layered and
            // clipToOutline is ignored there, which left the photo square.
            ((RoundImageView) h.entityPhoto).setCornerRadiusPx(dp(h, 22));
        }
        if (h.entityPhoto != null) {
            try { hasPhoto = com.haligali.messenger.util.AvatarStore.setImage(h.entityPhoto, ctx, ent.jid); } catch (Exception ignored) {}
        }
        int sysRes = hasPhoto ? 0 : com.haligali.messenger.util.AvatarStore.systemBotAvatarRes(ent.jid);
        if (h.entityAvatar != null) {
            String initial = ent.name.isEmpty() ? "?"
                    : ent.name.substring(0, 1).toUpperCase(Locale.ROOT);
            int color = AUTHOR_AVATAR_PALETTE[
                    (ent.jid.toLowerCase(Locale.ROOT).hashCode() & Integer.MAX_VALUE)
                            % AUTHOR_AVATAR_PALETTE.length];
            android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
            bg.setShape(android.graphics.drawable.GradientDrawable.OVAL);
            bg.setColor(color);
            h.entityAvatar.setBackground(bg);
            h.entityAvatar.setText(initial);
            h.entityAvatar.setTextColor(Color.WHITE);
            h.entityAvatar.setVisibility(hasPhoto || sysRes != 0 ? View.GONE : View.VISIBLE);
        }
        if (h.entityPhoto != null) {
            if (hasPhoto) {
                h.entityPhoto.setVisibility(View.VISIBLE);
            } else if (sysRes != 0) {
                h.entityPhoto.setImageResource(sysRes);
                h.entityPhoto.setVisibility(View.VISIBLE);
            } else {
                h.entityPhoto.setVisibility(View.GONE);
                h.entityPhoto.setImageDrawable(null);
                try {
                    if (ent.isRoom()) com.haligali.messenger.XmppManager.get(ctx).fetchRoomAvatar(ent.jid);
                    else if (!"space".equals(ent.section)) com.haligali.messenger.XmppManager.get(ctx).fetchAvatar(ent.jid);
                } catch (Throwable ignored) {}
            }
        }
        h.linkPreview.setOnClickListener(v -> {
            try {
                if (openInternalLink(v.getContext(), ent.link)) return;
                String safe = normalizeExternalUrl(ent.link);
                if (safe == null) return;
                Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(safe));
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                v.getContext().startActivity(i);
            } catch (Throwable ignored) {}
        });

            // Bot preview metadata: fetch description/commands/tags from the public API.
            boolean botMetaStarted = h.botPreviewHolder.bindBotMetadata(ctx, m, ent, h.getBindingAdapterPosition());
            if (botMetaStarted) {
                // 10.1.1: минимальный placeholder загрузки на первом показе превью бота.
                // Holder перезапишет entityDesc при успехе; fallback вернёт базовый текст,
                // если загрузка не дала результата (нет доступа/ошибка/таймаут).
                final String baseDesc = desc;
                final int bindPos = h.getBindingAdapterPosition();
                if (h.entityDesc != null) {
                    h.entityDesc.setText(baseDesc + "\n" + ctx.getString(R.string.bot_preview_loading));
                    h.entityDesc.setVisibility(View.VISIBLE);
                }
                h.itemView.postDelayed(() -> {
                    if (h.getBindingAdapterPosition() != bindPos) return;
                    if (h.entityDesc == null) return;
                    CharSequence cur = h.entityDesc.getText();
                    if (cur != null && cur.toString().endsWith(ctx.getString(R.string.bot_preview_loading))) {
                        h.entityDesc.setText(baseDesc);
                    }
                }, 6000);
            }
    }

    /** Shared space link preview: regular card when public, blurred lock card when private. */
    private void bindLinkPreview(H h, Msg m) {
        if (h.linkPreview == null) return;
        h.linkPreview.setVisibility(View.GONE);
        if (h.entityRow != null) h.entityRow.setVisibility(View.GONE);
        if (h.linkTextBlock != null) h.linkTextBlock.setVisibility(View.VISIBLE);
        if (h.spacePrivatePreview != null) h.spacePrivatePreview.setVisibility(View.GONE);
        if (h.spacePrivateImage != null) {
            h.spacePrivateImage.setImageDrawable(null);
            h.spacePrivateImage.setTag(null);
        }
        if (h.linkImage != null) {
            h.linkImage.setVisibility(View.GONE);
            h.linkImage.setImageDrawable(null);
            h.linkImage.setTag(null);
        }
        if (m.deletedForAll) return;
        // Sticker-pack deep link: beautiful pack card instead of a web preview.
        String packLink = com.haligali.messenger.util.StickerStore.findDeepLink(m.text);
        if (packLink != null) {
            if (packLink.contains("?d=")) {
                com.haligali.messenger.util.StickerStore.Pack pack =
                        com.haligali.messenger.util.StickerStore.fromDeepLink(packLink);
                if (pack != null) {
                    bindStickerPackCard(h, m, pack, packLink);
                    return;
                }
            } else {
                // Published pack: resolve the manifest on the server, never on
                // the UI thread, and cache it for later scroll passes.
                com.haligali.messenger.util.StickerStore.Pack cached = packCache.get(packLink);
                if (cached != null) {
                    bindStickerPackCard(h, m, cached, packLink);
                    return;
                }
                showPackPlaceholder(h, m, packLink);
                return;
            }
        }
        // Internal entity deep links (rooms/users/bots, web or hydra:// or
        // a bare @mention) render as entity cards, locally resolved —
        // the landing routes are app links, not OG pages, so the web
        // preview pipeline could only ever show the raw URL.
        com.haligali.messenger.util.EntityLinks.Entity ent =
                com.haligali.messenger.util.EntityLinks.find(m.text);
        if (ent == null) {
            String anyLink = com.haligali.messenger.util.LinkPreviewFetcher.firstLink(m.text);
            if (anyLink != null) ent = com.haligali.messenger.util.EntityLinks.fromLink(anyLink);
        }
        if (ent == null) ent = mentionEntity(h.itemView.getContext(), m.text);
        if (ent != null) {
            // Shared space link: public links get a normal preview card,
            // private links get a blurred card with a lock instead.
            if ("space".equals(ent.section)) {
                if (h.spacePreviewHolder.bindSpace(h.itemView.getContext(), m, wallMode, ent,
                        h.getBindingAdapterPosition())) return;
            }
            // Sticker pack entity (@sticker_<name>): show sticker pack card
            if ("s".equals(ent.section) || "sticker".equals(ent.section)) {
                com.haligali.messenger.util.StickerStore.Pack pack =
                        com.haligali.messenger.util.StickerStore.findPackByName(h.itemView.getContext(), ent.name);
                if (pack != null) {
                    bindStickerPackCard(h, m, pack, ent.link);
                    return;
                }
            }
            // Mini App entity (@app_<name>): show app card (placeholder for now)
            if ("a".equals(ent.section) || "app".equals(ent.section)) {
                bindAppPreviewCard(h, m, ent);
                return;
            }
            // Emoji pack entity (@emoji_<name>): show emoji pack card (placeholder)
            if ("e".equals(ent.section) || "emoji".equals(ent.section)) {
                bindEmojiPackPreviewCard(h, m, ent);
                return;
            }
            bindEntityPreview(h, m, ent);
            return;
        }
        // Web link preview: delegated to LinkPreviewViewHolder (remediation 2.1.2.a).
        String link = com.haligali.messenger.util.LinkPreviewFetcher.firstLink(m.text);
        if (link == null) link = internalMentionLink(m.text);
        if (link == null) return;
        if (h.linkPreviewHolder.bind(h.itemView.getContext(), m, wallMode,
                h.getBindingAdapterPosition(), link)) return;
    }

    private static final java.util.concurrent.ConcurrentHashMap<String,
            com.haligali.messenger.util.StickerStore.Pack> packCache =
            new java.util.concurrent.ConcurrentHashMap<>();

    // Custom-emoji bitmaps by token key (ref#index), loaded async like pack thumbs.
    // LRU-bounded so long chats don't OOM; max ~4 MB of bitmaps.
    private static final int EMOJI_CACHE_MAX_BYTES = 4 * 1024 * 1024;
    private static final android.util.LruCache<String, android.graphics.Bitmap> EMOJI_BMP_CACHE =
            new android.util.LruCache<String, android.graphics.Bitmap>(EMOJI_CACHE_MAX_BYTES) {
                @Override protected int sizeOf(String key, android.graphics.Bitmap bmp) {
                    return bmp == null ? 0 : bmp.getByteCount();
                }
            };
    private static final java.util.Set<String> EMOJI_LOADING =
            java.util.concurrent.ConcurrentHashMap.newKeySet();
    private static final java.util.Set<String> EMOJI_FAILED =
            java.util.concurrent.ConcurrentHashMap.newKeySet();
    // Audio-file metadata (title/artist/cover) by message id; voice notes never touch these.
    private static final java.util.concurrent.ConcurrentHashMap<String, String> AUDIO_TITLE_CACHE =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, android.graphics.Bitmap> AUDIO_COVER_CACHE =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.Set<String> AUDIO_META_LOADING =
            java.util.concurrent.ConcurrentHashMap.newKeySet();
    private static final java.util.regex.Pattern EMOJI_TOKEN_RE =
            java.util.regex.Pattern.compile("HGEMO1:([^:\\\\s]+):(\\d+):([^:\\\\s]+?)(?=HGEMO1:|\\s|$)");

    /** Published pack: show the finished card while the manifest loads. */
    private void showPackPlaceholder(final H h, final Msg m, final String link) {
        final Context ctx = h.itemView.getContext();
        h.linkPreview.setVisibility(View.VISIBLE);
        LinearLayout.LayoutParams bubbleLpLink = (LinearLayout.LayoutParams) h.bubble.getLayoutParams();
        bubbleLpLink.width = (int) (h.itemView.getResources().getDisplayMetrics().widthPixels * (wallMode ? 0.84f : 0.74f));
        h.bubble.setLayoutParams(bubbleLpLink);
        h.linkPreview.setBackgroundResource(m.outgoing
                ? R.drawable.bg_link_preview_out : R.drawable.bg_link_preview_in);
        if (h.linkTitle != null) {
            h.linkTitle.setTextColor(ContextCompat.getColor(ctx,
                    m.outgoing ? R.color.hg_bubble_out_text : R.color.text_primary));
            h.linkTitle.setText(R.string.sticker_pack_label);
        }
        if (h.linkDesc != null) {
            h.linkDesc.setTextColor(ContextCompat.getColor(ctx,
                    m.outgoing ? R.color.hg_meta_on_primary : R.color.text_secondary));
            h.linkDesc.setVisibility(View.VISIBLE);
            h.linkDesc.setText(R.string.sticker_pack_loading);
        }
        if (h.linkDomain != null) {
            h.linkDomain.setTextColor(ContextCompat.getColor(ctx,
                    m.outgoing ? R.color.hg_tick_on_primary_dim : R.color.hg_primary_text));
            h.linkDomain.setText("hydra://stickerpack");
        }
        if (h.linkImage != null) {
            h.linkImage.setImageDrawable(null);
            h.linkImage.setVisibility(View.GONE);
        }
        final String posKey = link + "#" + m.id;
        h.linkPreview.setOnClickListener(v -> {
            if (selectionMode) { toggleSelection(m); return; }
            if (stickerPackListener != null) stickerPackListener.onStickerPack(link);
        });
        new Thread(() -> {
            final com.haligali.messenger.util.StickerStore.Pack pack =
                    com.haligali.messenger.util.StickerStore.fromDeepLink(link);
            if (pack == null) {
                h.itemView.post(() -> {
                    if (!(h.itemView.getTag() instanceof Msg)) return;
                    Msg current = (Msg) h.itemView.getTag();
                    if (current == null || !m.id.equals(current.id)) return;
                    if (h.linkDesc != null) {
                        h.linkDesc.setVisibility(View.VISIBLE);
                        h.linkDesc.setText(R.string.pack_failed);
                    }
                });
                return;
            }
            packCache.put(link, pack);
            h.itemView.post(() -> {
                if (!(h.itemView.getTag() instanceof Msg)) return;
                Msg current = (Msg) h.itemView.getTag();
                if (current == null || !m.id.equals(current.id)) return;
                bindStickerPackCard(h, m, pack, link);
            });
        }, "pack-card").start();
    }

    /** Sticker-pack card inside a message: name, count, first sticker thumb. */
    private void bindStickerPackCard(final H h, final Msg m,
                                     final com.haligali.messenger.util.StickerStore.Pack pack,
                                     final String link) {
        Context ctx = h.itemView.getContext();
        h.linkPreview.setVisibility(View.VISIBLE);
        LinearLayout.LayoutParams bubbleLpLink = (LinearLayout.LayoutParams) h.bubble.getLayoutParams();
        bubbleLpLink.width = (int) (h.itemView.getResources().getDisplayMetrics().widthPixels * (wallMode ? 0.84f : 0.74f));
        h.bubble.setLayoutParams(bubbleLpLink);
        h.linkPreview.setBackgroundResource(m.outgoing
                ? R.drawable.bg_link_preview_out : R.drawable.bg_link_preview_in);
        if (h.linkTitle != null) h.linkTitle.setTextColor(ContextCompat.getColor(ctx,
                m.outgoing ? R.color.hg_bubble_out_text : R.color.text_primary));
        if (h.linkDesc != null) h.linkDesc.setTextColor(ContextCompat.getColor(ctx,
                m.outgoing ? R.color.hg_meta_on_primary : R.color.text_secondary));
        if (h.linkDomain != null) h.linkDomain.setTextColor(ContextCompat.getColor(ctx,
                m.outgoing ? R.color.hg_tick_on_primary_dim : R.color.hg_primary_text));
        boolean installed = false;
        try {
            for (com.haligali.messenger.util.StickerStore.Pack p :
                    com.haligali.messenger.util.StickerStore.packs(ctx)) {
                if (p.name != null && p.name.equals(pack.name)) { installed = true; break; }
            }
        } catch (Throwable ignored) {}
        if (h.linkTitle != null) h.linkTitle.setText(pack.name);
        if (h.linkDesc != null) {
            h.linkDesc.setVisibility(View.VISIBLE);
            StringBuilder sb = new StringBuilder();
            if (pack.description != null && !pack.description.trim().isEmpty()) {
                sb.append(pack.description.trim());
            } else {
                sb.append(ctx.getString(R.string.sticker_pack_subtitle, pack.items.size()));
            }
            if (pack.installs > 0) {
                sb.append(" · ").append(ctx.getString(R.string.sticker_pack_installs, pack.installs));
            }
            if (pack.author != null && !pack.author.trim().isEmpty()) {
                String at = com.haligali.messenger.util.Usernames.atName(pack.author);
                sb.append(" · ").append(ctx.getString(R.string.sticker_pack_author,
                        at.isEmpty() ? pack.author : at));
            }
            sb.append(" · ").append(ctx.getString(installed
                    ? R.string.sticker_pack_installed_short
                    : R.string.sticker_pack_tap_install));
            h.linkDesc.setText(sb.toString());
        }
        if (h.linkDomain != null) h.linkDomain.setText("hydra://stickerpack");
        if (h.linkImage != null) {
            h.linkImage.setImageDrawable(null);
            h.linkImage.setVisibility(View.GONE);
            h.linkImage.setTag("pack:" + m.id);
        }
        com.haligali.messenger.util.StickerStore.Sticker first = null;
        for (com.haligali.messenger.util.StickerStore.Sticker s : pack.items) {
            if (s != null && !"emoji".equals(s.type) && !"video".equals(s.type)) { first = s; break; }
        }
        if (first != null) loadPackThumb(h, first);
        h.linkPreview.setOnClickListener(v -> {
            if (selectionMode) { toggleSelection(m); return; }
            if (stickerPackListener != null) stickerPackListener.onStickerPack(link);
            else installPackDirect(v, link);
        });
    }

    private void loadPackThumb(final H h, final com.haligali.messenger.util.StickerStore.Sticker st) {
        final Context ctx = h.itemView.getContext();
        if (st.url == null && st.value != null) {
            int rid = ctx.getResources().getIdentifier(st.value, "drawable", ctx.getPackageName());
            if (rid != 0 && h.linkImage != null) {
                h.linkImage.setImageResource(rid);
                h.linkImage.setVisibility(View.VISIBLE);
            }
            return;
        }
        if (st.url == null) return;
        final int pos = h.getBindingAdapterPosition();
        new Thread(() -> {
            android.graphics.Bitmap bmp = null;
            try {
                if (st.url.startsWith("file://")) {
                    bmp = android.graphics.BitmapFactory.decodeFile(Uri.parse(st.url).getPath());
                } else if (st.key != null && !st.key.isEmpty()) {
                    java.io.File f = com.haligali.messenger.util.MediaStore.downloadDecrypted(
                            ctx, st.url, st.key, "sticker");
                    if (f != null) bmp = android.graphics.BitmapFactory.decodeFile(f.getAbsolutePath());
                } else {
                    com.haligali.messenger.util.LinkPreviewFetcher.loadImage(st.url, 640,
                            b -> h.itemView.post(() -> applyPackThumb(h, pos, b)));
                    return;
                }
            } catch (Throwable ignored) {}
            final android.graphics.Bitmap result = bmp;
            h.itemView.post(() -> applyPackThumb(h, pos, result));
        }, "pack-thumb").start();
    }

    private void applyPackThumb(H h, int pos, android.graphics.Bitmap bmp) {
        if (bmp == null || h.linkImage == null) return;
        if (h.getBindingAdapterPosition() != pos) return;
        h.linkImage.setImageBitmap(bmp);
        h.linkImage.setVisibility(View.VISIBLE);
    }

    /** Mini App preview card (@app_<name> / /miniapps/<folder>/...): rich site-like card. */
    private void bindAppPreviewCard(H h, Msg m, com.haligali.messenger.util.EntityLinks.Entity ent) {
        Context ctx = h.itemView.getContext();
        final int bindPos = h.getBindingAdapterPosition();
        String key = ent.name == null ? "" : ent.name.toLowerCase(Locale.ROOT);
        java.util.List<com.haligali.messenger.miniapp.MiniAppManifest> cached =
                com.haligali.messenger.miniapp.MiniAppCatalog.INSTANCE.loadCached(ctx, true);
        com.haligali.messenger.miniapp.MiniAppManifest manifest = findMiniAppManifest(cached, key, ent.link);
        if (manifest != null) {
            bindAppPreviewCardResolved(h, m, ent, manifest, bindPos);
            return;
        }
        bindAppPreviewCardResolved(h, m, ent, null, bindPos);
        new Thread(() -> {
            try {
                java.util.List<com.haligali.messenger.miniapp.MiniAppManifest> fetched =
                        com.haligali.messenger.miniapp.MiniAppCatalog.INSTANCE.fetch(ctx);
                com.haligali.messenger.miniapp.MiniAppManifest found = findMiniAppManifest(fetched, key, ent.link);
                if (found == null) return;
                h.itemView.post(() -> {
                    if (h.getBindingAdapterPosition() != bindPos) return;
                    bindAppPreviewCardResolved(h, m, ent, found, bindPos);
                });
            } catch (Throwable t) {
                com.haligali.messenger.util.DiagLog.w("MINIAPP", "preview fetch failed: " + t);
            }
        }).start();
    }

    private static String miniAppFolder(String url) {
        if (url == null) return "";
        String u = url.toLowerCase(Locale.ROOT);
        int idx = u.indexOf("/miniapps/");
        if (idx < 0) return "";
        String rest = u.substring(idx + "/miniapps/".length());
        int slash = rest.indexOf('/');
        if (slash >= 0) rest = rest.substring(0, slash);
        int q = rest.indexOf('?');
        if (q >= 0) rest = rest.substring(0, q);
        return rest;
    }

    private static String normalizeMiniAppKey(String key) {
        if (key == null) return "";
        switch (key.toLowerCase(Locale.ROOT)) {
            case "weather": return "weather_app";
            case "currency": return "currency_app";
            case "vps": return "xytor_vps";
            case "max": return "max_web";
            case "botfather": return "botfather_app";
            default: return key.toLowerCase(Locale.ROOT);
        }
    }

    private static com.haligali.messenger.miniapp.MiniAppManifest findMiniAppManifest(
            java.util.List<com.haligali.messenger.miniapp.MiniAppManifest> list, String key, String link) {
        if (list == null) return null;
        String norm = normalizeMiniAppKey(key);
        String l = link == null ? "" : link.toLowerCase(Locale.ROOT);
        for (com.haligali.messenger.miniapp.MiniAppManifest item : list) {
            if (item == null) continue;
            String id = item.getId() == null ? "" : item.getId().toLowerCase(Locale.ROOT);
            if (id.equals(norm) || id.equals(key)) return item;
            String folder = miniAppFolder(item.getUrl());
            if (!folder.isEmpty() && folder.equals(key)) return item;
            String url = item.getUrl() == null ? "" : item.getUrl().toLowerCase(Locale.ROOT);
            if (!url.isEmpty() && (url.equals(l) || (!l.isEmpty() && l.contains("/miniapps/" + folder)))) return item;
        }
        return null;
    }

    private static String pluralRu(int n, String one, String few, String many) {
        int mod10 = Math.abs(n) % 10;
        int mod100 = Math.abs(n) % 100;
        if (mod10 == 1 && mod100 != 11) return one;
        if (mod10 >= 2 && mod10 <= 4 && (mod100 < 12 || mod100 > 14)) return few;
        return many;
    }

    private static String miniAppStatsLine(com.haligali.messenger.miniapp.MiniAppManifest mf) {
        if (mf == null) return "";
        java.util.ArrayList<String> parts = new java.util.ArrayList<>();
        if (mf.getRatingAvg() > 0) {
            String r = String.format(Locale.US, "★ %.1f", mf.getRatingAvg());
            if (mf.getRatingCount() > 0) r += " (" + mf.getRatingCount() + ")";
            parts.add(r);
        }
        parts.add(mf.getInstalls() + " " + pluralRu(mf.getInstalls(), "установка", "установки", "установок"));
        parts.add(mf.getCommentsCount() + " " + pluralRu(mf.getCommentsCount(), "комментарий", "комментария", "комментариев"));
        return android.text.TextUtils.join(" · ", parts);
    }

    private void bindAppPreviewCardResolved(H h, Msg m, com.haligali.messenger.util.EntityLinks.Entity ent,
            com.haligali.messenger.miniapp.MiniAppManifest manifest, int bindPos) {
        Context ctx = h.itemView.getContext();
        h.linkPreview.setVisibility(View.VISIBLE);
        LinearLayout.LayoutParams bubbleLpLink = (LinearLayout.LayoutParams) h.bubble.getLayoutParams();
        bubbleLpLink.width = (int) (h.itemView.getResources().getDisplayMetrics().widthPixels * (wallMode ? 0.84f : 0.74f));
        h.bubble.setLayoutParams(bubbleLpLink);
        h.linkPreview.setBackgroundResource(m.outgoing
                ? R.drawable.bg_link_preview_out : R.drawable.bg_link_preview_in);
        if (h.entityRow != null) h.entityRow.setVisibility(View.GONE);
        if (h.linkTextBlock != null) h.linkTextBlock.setVisibility(View.VISIBLE);
        String title = manifest != null && manifest.getTitle() != null && !manifest.getTitle().trim().isEmpty()
                ? manifest.getTitle().trim() : ("@" + ent.name);
        if (h.linkTitle != null) {
            h.linkTitle.setVisibility(View.VISIBLE);
            h.linkTitle.setText(title);
            h.linkTitle.setTextColor(ContextCompat.getColor(ctx,
                    m.outgoing ? R.color.hg_bubble_out_text : R.color.text_primary));
        }
        String desc = "";
        if (manifest != null) {
            String d = manifest.getDescription() == null ? "" : manifest.getDescription().trim();
            if (d.isEmpty() && manifest.getSubtitle() != null) d = manifest.getSubtitle().trim();
            String stats = miniAppStatsLine(manifest);
            if (!d.isEmpty() && !stats.isEmpty()) desc = d + "\n" + stats;
            else if (!d.isEmpty()) desc = d;
            else desc = stats;
        } else {
            desc = ctx.getString(R.string.entity_app);
        }
        if (h.linkDesc != null) {
            h.linkDesc.setVisibility(View.VISIBLE);
            h.linkDesc.setMaxLines(3);
            h.linkDesc.setText(desc);
            h.linkDesc.setTextColor(ContextCompat.getColor(ctx,
                    m.outgoing ? R.color.hg_meta_on_primary : R.color.text_secondary));
        }
        if (h.linkDomain != null) {
            h.linkDomain.setVisibility(View.VISIBLE);
            String domain = "Мини-приложение";
            if (manifest != null && manifest.getUrl() != null && !manifest.getUrl().trim().isEmpty()) {
                try {
                    String host = Uri.parse(manifest.getUrl()).getHost();
                    if (host != null && !host.isEmpty()) domain = "Мини-приложение · " + host;
                } catch (Throwable t) {
                    com.haligali.messenger.util.DiagLog.w("MINIAPP", "preview url parse failed: " + t);
                }
            }
            h.linkDomain.setText(domain);
            h.linkDomain.setTextColor(ContextCompat.getColor(ctx,
                    m.outgoing ? R.color.hg_tick_on_primary_dim : R.color.hg_primary_text));
        }
        if (h.linkImage != null) {
            h.linkImage.setImageDrawable(null);
            h.linkImage.setVisibility(View.GONE);
            h.linkImage.setTag(null);
            String img = "";
            if (manifest != null) {
                String p = manifest.getPhoto() == null ? "" : manifest.getPhoto().trim();
                if (p.startsWith("http") && !p.toLowerCase(Locale.ROOT).endsWith(".svg")) img = p;
                if (img.isEmpty() && manifest.getScreenshots() != null) {
                    for (String sc : manifest.getScreenshots()) {
                        if (sc != null && sc.startsWith("http") && !sc.toLowerCase(Locale.ROOT).endsWith(".svg")) {
                            img = sc;
                            break;
                        }
                    }
                }
            }
            if (!img.isEmpty()) {
                final String imageUrl = img;
                h.linkImage.setTag(imageUrl);
                com.haligali.messenger.util.LinkPreviewFetcher.loadImage(imageUrl, 900, bmp -> {
                    if (bmp == null) return;
                    h.itemView.post(() -> {
                        if (h.getBindingAdapterPosition() != bindPos) return;
                        if (!imageUrl.equals(h.linkImage.getTag())) return;
                        h.linkImage.setImageBitmap(bmp);
                        h.linkImage.setVisibility(View.VISIBLE);
                    });
                });
            }
        }
        h.linkPreview.setOnClickListener(v -> {
            try {
                if (manifest != null) {
                    com.haligali.messenger.miniapp.MiniAppRegistry.INSTANCE.openManifest(v.getContext(), manifest);
                    return;
                }
                if (openInternalLink(v.getContext(), "hydra://app/" + ent.name)) return;
                if (openInternalLink(v.getContext(), ent.link)) return;
                String safe = normalizeExternalUrl(ent.link);
                if (safe == null) return;
                Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(safe));
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                v.getContext().startActivity(i);
            } catch (Throwable t) {
                com.haligali.messenger.util.DiagLog.w("MINIAPP", "preview click failed: " + t);
            }
        });
    }

    /** Emoji pack preview card (@emoji_<name>). */
    private void bindEmojiPackPreviewCard(H h, Msg m, com.haligali.messenger.util.EntityLinks.Entity ent) {
        Context ctx = h.itemView.getContext();
        h.linkPreview.setVisibility(View.VISIBLE);
        LinearLayout.LayoutParams bubbleLpLink = (LinearLayout.LayoutParams) h.bubble.getLayoutParams();
        bubbleLpLink.width = (int) (h.itemView.getResources().getDisplayMetrics().widthPixels * (wallMode ? 0.84f : 0.74f));
        h.bubble.setLayoutParams(bubbleLpLink);
        h.linkPreview.setBackgroundResource(m.outgoing
                ? R.drawable.bg_link_preview_out : R.drawable.bg_link_preview_in);
        if (h.entityRow != null) h.entityRow.setVisibility(View.GONE);
        if (h.linkTitle != null) {
            h.linkTitle.setVisibility(View.VISIBLE);
            h.linkTitle.setText("@" + ent.name);
            h.linkTitle.setTextColor(ContextCompat.getColor(ctx,
                    m.outgoing ? R.color.hg_bubble_out_text : R.color.text_primary));
        }
        if (h.linkDesc != null) {
            h.linkDesc.setVisibility(View.VISIBLE);
            h.linkDesc.setText(ctx.getString(R.string.entity_emoji));
            h.linkDesc.setTextColor(ContextCompat.getColor(ctx,
                    m.outgoing ? R.color.hg_meta_on_primary : R.color.text_secondary));
        }
        if (h.linkDomain != null) {
            h.linkDomain.setVisibility(View.VISIBLE);
            h.linkDomain.setText(ent.link);
            h.linkDomain.setTextColor(ContextCompat.getColor(ctx,
                    m.outgoing ? R.color.hg_tick_on_primary_dim : R.color.hg_primary_text));
        }
        if (h.linkImage != null) {
            h.linkImage.setImageDrawable(null);
            h.linkImage.setVisibility(View.GONE);
        }
        h.linkPreview.setOnClickListener(v -> {
            try {
                if (openInternalLink(v.getContext(), ent.link)) return;
                String safe = normalizeExternalUrl(ent.link);
                if (safe == null) return;
                Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(safe));
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                v.getContext().startActivity(i);
            } catch (Throwable ignored) {}
        });
    }

    private void installPackDirect(final View anchor, final String link) {
        final Context ctx = anchor.getContext();
        new Thread(() -> {
            final boolean ok = com.haligali.messenger.util.StickerStore.installFromLink(ctx, link) != null;
            anchor.post(() -> android.widget.Toast.makeText(ctx,
                    ok ? R.string.sticker_pack_installed : R.string.pack_failed,
                    android.widget.Toast.LENGTH_SHORT).show());
        }, "pack-install").start();
    }

    private android.widget.FrameLayout makeAlbumCell(Context ctx, H h, Msg m, int index,
                                                     int w, int hh, boolean overlay, int remaining) {
        final android.widget.FrameLayout frame = new android.widget.FrameLayout(ctx);
        android.widget.FrameLayout.LayoutParams fLp = new android.widget.FrameLayout.LayoutParams(w, hh);
        frame.setLayoutParams(fLp);
        // Cells are square and transparent: the parent RoundedLinearLayout clips
        // only the outer corners, so internal seams disappear into one block and
        // no square placeholder peeks out behind rounded corners.
        frame.setBackgroundColor(android.graphics.Color.TRANSPARENT);
        android.widget.ImageView iv = new android.widget.ImageView(ctx);
        android.widget.FrameLayout.LayoutParams ivLp = new android.widget.FrameLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT);
        iv.setLayoutParams(ivLp);
        iv.setScaleType(android.widget.ImageView.ScaleType.CENTER_CROP);
        iv.setBackgroundColor(android.graphics.Color.TRANSPARENT);
        String local = com.haligali.messenger.util.MediaStore.albumLocalSource(ctx, m, index);
        String url = (m.albumMediaUrls != null && index < m.albumMediaUrls.size())
                ? m.albumMediaUrls.get(index) : null;
        String key = (m.albumMediaKeys != null && index < m.albumMediaKeys.size())
                ? m.albumMediaKeys.get(index) : null;
        String src = local != null ? local
                : (key == null || key.isEmpty()) && url != null ? url : null;
        loadAlbumImage(iv, src, ctx);
        frame.addView(iv);
        if (overlay && remaining > 0) {
            android.view.View scrim = new android.view.View(ctx);
            scrim.setLayoutParams(new android.widget.FrameLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT));
            scrim.setBackgroundColor(0x88000000);
            frame.addView(scrim);
            android.widget.TextView plus = new android.widget.TextView(ctx);
            plus.setText("+" + remaining);
            plus.setTextColor(android.graphics.Color.WHITE);
            plus.setTextSize(22f);
            com.haligali.messenger.util.FontPrefs.applyStyle(plus, android.graphics.Typeface.BOLD);
            android.widget.FrameLayout.LayoutParams pLp = new android.widget.FrameLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
            pLp.gravity = android.view.Gravity.CENTER;
            plus.setLayoutParams(pLp);
            frame.addView(plus);
        }
        if (h.photoTouchListener != null) frame.setOnTouchListener(h.photoTouchListener);
        final int itemIndex = index;
        frame.setOnClickListener(v -> openAlbumItem(ctx, m, itemIndex));
        // placeholder icon on load failure handled in loadAlbumImage
        return frame;
    }

    private void loadAlbumImage(android.widget.ImageView iv, String src, Context ctx) {
        if (src == null || src.isEmpty()) {
            iv.setImageResource(R.drawable.ic_image);
            return;
        }
        if (src.startsWith("http://") || src.startsWith("https://")) {
            com.haligali.messenger.util.LinkPreviewFetcher.loadImage(src, 640, bmp -> {
                if (bmp != null) iv.post(() -> iv.setImageBitmap(bmp));
                else iv.post(() -> iv.setImageResource(R.drawable.ic_image));
            });
            return;
        }
        final String cacheKey = "album:" + src;
        try {
            android.graphics.Bitmap cached = IMG_CACHE.get(cacheKey);
            if (cached != null && !cached.isRecycled()) { iv.setImageBitmap(cached); return; }
            String uriSrc = src.startsWith("content://") || src.startsWith("file://")
                    ? src : Uri.fromFile(new File(src)).toString();
            android.graphics.Bitmap bmp = decodeBitmapRespectExif(ctx, uriSrc, 640);
            if (bmp != null) { IMG_CACHE.put(cacheKey, bmp); iv.setImageBitmap(bmp); return; }
        } catch (Throwable ignored) {}
        try { iv.setImageURI(android.net.Uri.parse(src)); }
        catch (Throwable ignored) { iv.setImageResource(R.drawable.ic_image); }
    }

    private void openAlbumItem(Context ctx, Msg m, int index) {
        if (m == null) return;
        try {
            if (m.id != null && m.peer != null) {
                android.content.Intent i = new android.content.Intent(ctx, AlbumViewerActivity.class);
                i.putExtra(AlbumViewerActivity.EXTRA_PEER, m.peer);
                i.putExtra(AlbumViewerActivity.EXTRA_MSG_ID, m.id);
                i.putExtra(AlbumViewerActivity.EXTRA_INDEX, index);
                if (!(ctx instanceof android.app.Activity)) i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(i);
                return;
            }
        } catch (Exception ignored) {}
        String src = com.haligali.messenger.util.MediaStore.albumLocalSource(ctx, m, index);
        if (src == null && m.albumMediaUrls != null && index < m.albumMediaUrls.size()) {
            String u = m.albumMediaUrls.get(index);
            if (u != null && u.startsWith("http")) src = u;
        }
        if (src == null || src.isEmpty()) return;
        try {
            android.net.Uri uri = android.net.Uri.parse(src);
            android.content.Intent i = new android.content.Intent(android.content.Intent.ACTION_VIEW);
            i.setDataAndType(uri, "image/*");
            i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
            if (!src.startsWith("http")) i.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
            ctx.startActivity(i);
        } catch (Throwable ignored) {}
    }

    /**
     * Open an article cover photo at full size in Android's built-in image
     * viewer. Web covers are downloaded (original bytes, not the downscaled
     * list bitmap) into the cache and handed over via FileProvider, because
     * many gallery apps cannot open http(s) URIs directly.
     */
    private void openArticlePhoto(View anchor, String src) {
        if (anchor == null || src == null || src.trim().isEmpty()) return;
        final Context ctx = anchor.getContext();
        final String s = src.trim();
        try {
            if (s.startsWith("http://") || s.startsWith("https://")) {
                new Thread(() -> {
                    try {
                        File dir = new File(ctx.getCacheDir(), "article-images");
                        //noinspection ResultOfMethodCallIgnored
                        dir.mkdirs();
                        String ext = ".jpg";
                        String lower = s.toLowerCase(Locale.ROOT);
                        if (lower.contains(".png")) ext = ".png";
                        else if (lower.contains(".webp")) ext = ".webp";
                        else if (lower.contains(".gif")) ext = ".gif";
                        File out = new File(dir, Integer.toHexString(s.hashCode()) + ext);
                        if (!out.exists() || out.length() == 0) {
                            java.net.HttpURLConnection c =
                                    (java.net.HttpURLConnection) new java.net.URL(
                                            com.haligali.messenger.util.MediaStore.normalizeDownloadUrl(s)).openConnection();
                            c.setInstanceFollowRedirects(true);
                            c.setConnectTimeout(15000);
                            c.setReadTimeout(20000);
                            c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) Hydra/1.0");
                            String ct = c.getContentType();
                            if (ct != null) {
                                String ctl = ct.toLowerCase(Locale.ROOT);
                                if (ctl.contains("png")) ext = ".png";
                                else if (ctl.contains("webp")) ext = ".webp";
                                else if (ctl.contains("gif")) ext = ".gif";
                                out = new File(dir, Integer.toHexString(s.hashCode()) + ext);
                            }
                            try (java.io.InputStream in = c.getInputStream();
                                 java.io.FileOutputStream fos = new java.io.FileOutputStream(out)) {
                                byte[] buf = new byte[8192];
                                int n;
                                while ((n = in.read(buf)) > 0) fos.write(buf, 0, n);
                            } finally {
                                c.disconnect();
                            }
                            if (out.length() == 0) throw new java.io.IOException("empty image");
                        }
                        final File file = out;
                        anchor.post(() -> openImageFileExternally(ctx, file));
                    } catch (Throwable t) {
                        anchor.post(() -> android.widget.Toast.makeText(
                                ctx, R.string.download_failed, android.widget.Toast.LENGTH_SHORT).show());
                    }
                }, "hg-article-photo").start();
                return;
            }
            if (s.startsWith("/")) {
                openImageFileExternally(ctx, new File(s));
                return;
            }
            // file://, content:// and anything else: hand the URI over as-is.
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(Uri.parse(s), "image/*");
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            ctx.startActivity(i);
        } catch (Throwable t) {
            android.widget.Toast.makeText(ctx, R.string.download_failed, android.widget.Toast.LENGTH_SHORT).show();
        }
    }

    private void openImageFileExternally(Context ctx, File f) {
        if (ctx == null || f == null) return;
        try {
            Uri uri;
            try {
                uri = androidx.core.content.FileProvider.getUriForFile(
                        ctx, ctx.getPackageName() + ".fileprovider", f);
            } catch (Throwable t) {
                uri = Uri.fromFile(f);
            }
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(uri, "image/*");
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            try {
                ctx.startActivity(i);
            } catch (Throwable t) {
                ctx.startActivity(Intent.createChooser(i, ctx.getString(R.string.open_file)));
            }
        } catch (Throwable t) {
            android.widget.Toast.makeText(ctx, R.string.download_failed, android.widget.Toast.LENGTH_SHORT).show();
        }
    }

    private void bindImage(H h, Msg m) {
        h.imageWrap.setVisibility(View.VISIBLE);
        h.image.setVisibility(View.VISIBLE);
        if (h.inlineVideo != null) { h.inlineVideo.setAlpha(0f); h.inlineVideo.setVisibility(View.GONE); }
        // No coloured plate and no extra frame: the photo sits in the same 8dp
        // gutter as the message text and carries its own rounded corners at the
        // bubble radius, so the picture never looks shifted inside the bubble.
        setChildMarginsDp(h, h.imageWrap, 0, 0, 0, 0);
        h.imageWrap.setBackgroundResource(R.drawable.bg_photo_rounded);
        // The photo keeps a 4dp gap to the bubble edge, so its radius is the
        // bubble radius (14dp) minus that gap: the two corners stay concentric.
        roundFrame(h.imageWrap, 10);
        if (h.image instanceof RoundImageView) {
            ((RoundImageView) h.image).setCornerRadiusPx(dp(h, 10));
        }
        View imageMetaBar = h.itemView.findViewById(R.id.imageMetaBar);
        if (imageMetaBar != null) imageMetaBar.setVisibility(View.VISIBLE);
        h.meta.setVisibility(View.GONE);
        String src = mediaSource(m);
        if (src != null && !isLocalReadable(h.itemView.getContext(), src)) {
            src = null;
        }
        if (src == null) maybeDownloadImage(h, m);
        h.image.setTag(src);
        int photoW = 0, photoH = 0;
        if (src != null) {
            android.graphics.Bitmap bmp = IMG_CACHE.get(src);
            if (bmp == null || bmp.isRecycled()) {
                try {
                    bmp = decodeBitmapRespectExif(h.itemView.getContext(), src, 1280);
                } catch (Throwable t) {
                    bmp = null;
                }
                if (bmp != null) IMG_CACHE.put(src, bmp);
            }
            if (bmp != null && !bmp.isRecycled()) {
                h.image.setImageBitmap(bmp);
                photoW = bmp.getWidth();
                photoH = bmp.getHeight();
            } else {
                try { h.image.setImageURI(Uri.parse(src)); } catch (Throwable ignored) {}
            }
        }
        bindProgress(h, m);
        bindPhotoAction(h, m);
        String time = fmt.format(new Date(m.timestamp));
        boolean hasCaption = m.text != null && !m.text.trim().isEmpty()
                && !m.text.trim().startsWith("📷")
                && !m.text.trim().equals(com.haligali.messenger.util.MediaStore.displayLabel(m));
        final boolean sticker = com.haligali.messenger.util.MediaStore.isSticker(m);
        int imgMax = sticker ? dp(h, 140)
                : mediaMaxWidth(h, 0.75f);
        h.image.setAdjustViewBounds(true);
        h.image.setMaxWidth(imgMax);
        h.image.setMaxHeight(sticker ? dp(h, 140)
                : (int) (h.itemView.getResources().getDisplayMetrics().heightPixels * 0.5f));
        if (sticker) hasCaption = false;
        h.image.setBackgroundResource(0);
        h.image.setPadding(0, 0, 0, 0);
        if (hasCaption) {
            // One bubble: the photo keeps its aspect ratio, and the bubble width
            // follows that photo; the caption plate stretches to the same width.
            Context lctx = h.itemView.getContext();
            h.bubble.setBackground(new BubbleDrawable(lctx, m.outgoing,
                    ContextCompat.getColor(lctx, m.outgoing ? R.color.hg_bubble_out : R.color.hg_bubble_in),
                    ContextCompat.getColor(lctx, m.outgoing ? R.color.hg_bubble_out_end : R.color.hg_bubble_in_end)));
            h.bubble.setClipToOutline(true);
            h.bubble.setElevation(dp(h, 2));
            h.bubble.setLayerType(View.LAYER_TYPE_SOFTWARE, null);
            // 4dp gutter around the photo on the left, right and top; the
            // caption keeps the normal 20dp text line (4dp + 16dp). With a
            // quote the gutter grows to the shared 8dp on every side so the
            // quote card never sits flush against (or past) the bubble edge
            // and lines up with the photo and the caption edges.
            // BubbleDrawable's tail eats 8dp of the bubble bounds on the
            // sender side (left incoming, right outgoing), so the tail side
            // needs that extra padding. Without it the photo extended under
            // the clipped tail contour and its right edge looked cut off.
            boolean quotedCaption = showsQuote(m);
            int sideGutter = dp(h, quotedCaption ? 8 : 4);
            int tailInset = dp(h, 8);
            int padL = sideGutter + (m.outgoing ? 0 : tailInset);
            int padR = sideGutter + (m.outgoing ? tailInset : 0);
            if (quotedCaption) {
                h.bubble.setPadding(padL, 0, padR, 0);
                setChildMarginsDp(h, h.replyBlock, 0, 8, 0, 8);
            } else {
                h.bubble.setPadding(padL, dp(h, 4), padR, 0);
            }
            // The whole bubble must be exactly as wide as the rendered photo: wrap
            // the photo and let the caption plate stretch to that same width.
            LinearLayout.LayoutParams bubbleLp = (LinearLayout.LayoutParams) h.bubble.getLayoutParams();
            bubbleLp.width = ViewGroup.LayoutParams.WRAP_CONTENT;
            h.bubble.setLayoutParams(bubbleLp);
            android.view.ViewGroup.LayoutParams wrapLp = h.imageWrap.getLayoutParams();
            if (wrapLp instanceof LinearLayout.LayoutParams) {
                LinearLayout.LayoutParams wlp = (LinearLayout.LayoutParams) wrapLp;
                wlp.width = ViewGroup.LayoutParams.WRAP_CONTENT;
                wlp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
                h.imageWrap.setLayoutParams(wlp);
            }
            // The exact photo size is applied at the end of this method
            // (applyPhotoSize), so the rounded corners land on the photo itself.
            h.body.setVisibility(View.VISIBLE);
            h.body.setText(formatBody(m.text.trim(), m.outgoing));
            h.body.setMaxWidth(imgMax);
            // Caption text line stays at 20dp from the bubble edge either way:
            // 4dp gutter + 16dp padding, or 8dp gutter (quoted) + 12dp.
            int captionPadH = quotedCaption ? 12 : 16;
            h.body.setPadding(dp(h, captionPadH), dp(h, 8), dp(h, captionPadH), 0);
            android.view.ViewGroup.LayoutParams bodyLp = h.body.getLayoutParams();
            if (bodyLp != null) {
                bodyLp.width = android.view.ViewGroup.LayoutParams.MATCH_PARENT;
                h.body.setLayoutParams(bodyLp);
            }
            // Time and delivery marks sit at the bottom right of the caption plate.
            h.meta.setVisibility(View.VISIBLE);
            h.meta.setPadding(dp(h, captionPadH), dp(h, 2), dp(h, captionPadH), dp(h, 6));
            setMeta(h, h.meta, time, m);
            if (h.metaRow != null) h.metaRow.setVisibility(View.VISIBLE);
            if (h.imageMetaBar != null) h.imageMetaBar.setVisibility(View.GONE);
            h.imageMeta.setVisibility(View.GONE);
        } else {
            // Photo-only: no bubble behind image, time overlaid on photo.
            // Exception: a quoted photo keeps the plate — without it the
            // quote card sat flush against the bubble edges (padding 0) and
            // read as spilling past the bubble. The quoted layout uses the
            // shared 8dp gutter on the sides and bottom; applyPhotoSize()
            // below pins the bubble width from this very padding.
            boolean quotedPhotoOnly = showsQuote(m) && !sticker;
            if (quotedPhotoOnly) {
                android.content.Context pctx = h.itemView.getContext();
                h.bubble.setBackground(new BubbleDrawable(pctx, m.outgoing,
                        ContextCompat.getColor(pctx, m.outgoing ? R.color.hg_bubble_out : R.color.hg_bubble_in),
                        ContextCompat.getColor(pctx, m.outgoing ? R.color.hg_bubble_out_end : R.color.hg_bubble_in_end)));
                h.bubble.setClipToOutline(true);
                h.bubble.setElevation(dp(h, 2));
                h.bubble.setLayerType(View.LAYER_TYPE_SOFTWARE, null);
                h.bubble.setPadding(dp(h, 8), 0, dp(h, 8), dp(h, 8));
                setChildMarginsDp(h, h.replyBlock, 0, 8, 0, 8);
            } else {
                h.bubble.setBackgroundResource(0);
                h.bubble.setClipToOutline(false);
                // No plate means no gutter either: the photo is the whole bubble,
                // so the bubble must wrap it exactly instead of keeping 75% width.
                h.bubble.setPadding(0, 0, 0, 0);
            }
            android.view.ViewGroup.LayoutParams bareLp = h.bubble.getLayoutParams();
            if (bareLp instanceof ViewGroup.LayoutParams) {
                bareLp.width = ViewGroup.LayoutParams.WRAP_CONTENT;
                h.bubble.setLayoutParams(bareLp);
            }
            h.body.setVisibility(View.GONE);
            h.meta.setVisibility(View.GONE);
            if (h.metaRow != null) h.metaRow.setVisibility(View.GONE);
            if (sticker) {
                h.bubble.setPadding(0, 0, 0, 0);
                // Quoted sticker: bubble padding is 0 here, so the quote
                // card carries the shared 8dp inset in its own margins.
                if (showsQuote(m)) setChildMarginsDp(h, h.replyBlock, 8, 8, 8, 8);
                setChildMarginsDp(h, h.imageWrap, 0, 0, 0, 0);
                h.imageWrap.setBackgroundResource(0);
                h.imageWrap.setClipToOutline(false);
                if (h.imageWrap instanceof RoundedFrameLayout) {
                    ((RoundedFrameLayout) h.imageWrap).setClipRadiusPx(0f);
                }
                h.image.setClipToOutline(false);
                if (h.image instanceof RoundImageView) {
                    ((RoundImageView) h.image).setCornerRadiusPx(0f);
                }
                h.imageMeta.setVisibility(View.GONE);
                if (h.imageMetaBar != null) h.imageMetaBar.setVisibility(View.GONE);
            } else {
                h.imageMeta.setVisibility(View.VISIBLE);
                if (h.imageMetaBar != null) h.imageMetaBar.setVisibility(View.VISIBLE);
                setMeta(h, h.imageMeta, time, m);
            }
        }
        // Size the photo view to the scaled bitmap itself. A wrap_content view
        // capped by maxWidth/maxHeight letterboxed the picture, so its real
        // corners stayed square and the bubble plate showed through as bands.
        if (!sticker && photoW > 0 && photoH > 0) {
            applyPhotoSize(h, photoW, photoH);
        }
        h.image.setOnClickListener(v -> open(h, m));
    }

    /** Give the photo view exactly the size of the scaled bitmap, inside the
     *  bubble content box. Then FIT_CENTER fills the view with no letterbox
     *  bands, and the 14dp clip path rounds the picture's own corners. */
    private void applyPhotoSize(H h, int bitmapW, int bitmapH) {
        if (h == null || h.image == null || bitmapW <= 0 || bitmapH <= 0) return;
        android.util.DisplayMetrics dm = h.itemView.getResources().getDisplayMetrics();
        int bubbleMax = wallMode ? wallPostWidth(h) : mediaMaxWidth(h, 0.75f);
        // The photo spans the bubble content width: subtract the bubble's own
        // left/right padding (4dp with a caption, 0 for a photo-only message).
        int gutters = h.bubble != null
                ? h.bubble.getPaddingLeft() + h.bubble.getPaddingRight() : 0;
        int maxW = Math.max(dp(h, 96), bubbleMax - gutters);
        int maxH = Math.max(dp(h, 96), (int) (dm.heightPixels * (wallMode ? 0.58f : 0.55f)));
        float scale = Math.min(wallMode ? Float.MAX_VALUE : 1f,
                Math.min(maxW / (float) bitmapW, maxH / (float) bitmapH));
        int w = Math.max(1, Math.round(bitmapW * scale));
        int ht = Math.max(1, Math.round(bitmapH * scale));
        h.image.setMaxWidth(Integer.MAX_VALUE);
        h.image.setMaxHeight(Integer.MAX_VALUE);
        h.image.setAdjustViewBounds(false);
        h.image.setScaleType(android.widget.ImageView.ScaleType.FIT_CENTER);
        android.view.ViewGroup.LayoutParams lp = h.image.getLayoutParams();
        if (lp instanceof FrameLayout.LayoutParams) {
            FrameLayout.LayoutParams flp = (FrameLayout.LayoutParams) lp;
            flp.width = w;
            flp.height = ht;
            flp.gravity = Gravity.NO_GRAVITY;
            h.image.setLayoutParams(flp);
        }
        // The frame gets the exact size of the photo, so the photo always sits
        // at 0 in the frame and the bubble gutter comes from the bubble padding
        // only. With wrap_content the frame could stay wider than the picture
        // and the photo looked shifted to one side.
        android.view.ViewGroup.LayoutParams wlp = h.imageWrap.getLayoutParams();
        if (wlp instanceof LinearLayout.LayoutParams) {
            LinearLayout.LayoutParams llp = (LinearLayout.LayoutParams) wlp;
            llp.width = w;
            llp.height = ht;
            h.imageWrap.setLayoutParams(llp);
        }
        // Pin the bubble to the photo plus its own padding: 4dp on every side
        // when there is a caption, no gutter when the photo is the message.
        // Without this the caption or the meta row could widen the bubble and
        // leave a gap on one side of the picture.
        if (h.bubble != null) {
            android.view.ViewGroup.LayoutParams blp = h.bubble.getLayoutParams();
            if (blp instanceof ViewGroup.LayoutParams) {
                blp.width = w
                        + h.bubble.getPaddingLeft() + h.bubble.getPaddingRight();
                h.bubble.setLayoutParams(blp);
            }
        }
        // Cut the corners in the pixels. Rounding the view alone left the photo
        // square: the bubble is drawn in a software layer, where clipping a
        // child view is ignored.
        android.graphics.drawable.Drawable current = h.image.getDrawable();
        if (!wallMode && current instanceof android.graphics.drawable.BitmapDrawable) {
            android.graphics.Bitmap raw = ((android.graphics.drawable.BitmapDrawable) current).getBitmap();
            Object tag = h.image.getTag();
            String key = tag instanceof String ? (String) tag : null;
            float shownScale = w / (float) Math.max(1, bitmapW);
            int radiusOnPhoto = Math.max(1,
                    Math.round(dp(h, PHOTO_RADIUS_DP) / Math.max(0.05f, shownScale)));
            android.graphics.Bitmap rounded = roundedPhoto(key, raw, radiusOnPhoto);
            if (rounded != null && rounded != raw) {
                // Drop any running scale type so the bitmap is not shrunk twice.
                h.image.setImageBitmap(rounded);
                android.view.ViewGroup.LayoutParams rlp = h.image.getLayoutParams();
                if (rlp != null) {
                    rlp.width = w;
                    rlp.height = ht;
                    h.image.setLayoutParams(rlp);
                }
            }
        }
        // A long caption must not widen the bubble past the photo: cap it at
        // the photo width so the bubble, the photo and the caption share edges.
        if (h.body != null && h.body.getVisibility() == View.VISIBLE) {
            h.body.setMaxWidth(w);
        }
    }

    /** Rounded copy of a photo. The corners live in the pixels, so the shape
     *  does not depend on view clipping or on the rendering layer. */
    private static android.graphics.Bitmap roundedPhoto(String key,
                                                        android.graphics.Bitmap src,
                                                        int radiusPx) {
        if (src == null || src.isRecycled() || radiusPx <= 0) return src;
        String cacheKey = (key == null ? "#" + System.identityHashCode(src) : key)
                + "@" + src.getWidth() + "x" + src.getHeight() + "r" + radiusPx;
        android.graphics.Bitmap hit = ROUND_CACHE.get(cacheKey);
        if (hit != null && !hit.isRecycled()) return hit;
        try {
            android.graphics.Bitmap out = android.graphics.Bitmap.createBitmap(
                    src.getWidth(), src.getHeight(), android.graphics.Bitmap.Config.ARGB_8888);
            android.graphics.Canvas canvas = new android.graphics.Canvas(out);
            android.graphics.Path clip = new android.graphics.Path();
            clip.addRoundRect(new android.graphics.RectF(0f, 0f, src.getWidth(), src.getHeight()),
                    radiusPx, radiusPx, android.graphics.Path.Direction.CW);
            canvas.clipPath(clip);
            canvas.drawBitmap(src, 0f, 0f, null);
            ROUND_CACHE.put(cacheKey, out);
            return out;
        } catch (Throwable t) {
            return src;
        }
    }

    /** Resolve the image source: content/file URIs are used as-is; only plain paths need wrapping. */
    private static String mediaSource(Msg m) {
        String p = m.mediaLocalPath;
        if (p != null) {
            if (p.startsWith("content://") || p.startsWith("file://")
                    || p.startsWith("http://") || p.startsWith("https://")) return p;
            return Uri.fromFile(new File(p)).toString();
        }
        return m.imageUri;
    }

    private void bindProgress(H h, Msg m) {
        // Keep the numeric progress visible for the whole upload. It used to
        // disappear at the 95% ceiling, which read as a freeze while the server
        // finished the request.
        boolean show = m.outgoing && m.uploading;
        h.progressWrap.setVisibility(show ? View.VISIBLE : View.GONE);
        if (show) {
            int rawPct = m.uploadProgress < 0 ? 0 : m.uploadProgress;
            int pct = Math.max(0, Math.min(100, rawPct));
            h.progressText.setText(pct + "%");
        }
    }

    private static android.graphics.Bitmap decodeBitmapRespectExif(android.content.Context ctx, String src, int maxPx) {
        try {
            Uri uri = Uri.parse(src);
            // bounds
            android.graphics.BitmapFactory.Options o = new android.graphics.BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            decodeStream(ctx, uri, o);
            int w = o.outWidth, h = o.outHeight;
            if (w <= 0 || h <= 0) return null;
            int sample = 1;
            while (w / sample > maxPx || h / sample > maxPx) sample *= 2;
            android.graphics.BitmapFactory.Options o2 = new android.graphics.BitmapFactory.Options();
            o2.inSampleSize = Math.max(1, sample);
            o2.inPreferredConfig = android.graphics.Bitmap.Config.ARGB_8888;
            android.graphics.Bitmap bmp = decodeStream(ctx, uri, o2);
            if (bmp == null) return null;
            int rotation = exifRotation(ctx, uri);
            if (rotation == 0) return bmp;
            android.graphics.Matrix m = new android.graphics.Matrix();
            m.postRotate(rotation);
            android.graphics.Bitmap rotated = android.graphics.Bitmap.createBitmap(bmp, 0, 0, bmp.getWidth(), bmp.getHeight(), m, true);
            if (rotated != bmp) bmp.recycle();
            return rotated;
        } catch (Throwable t) {
            return null;
        }
    }

    private static android.graphics.Bitmap decodeStream(android.content.Context ctx, Uri uri, android.graphics.BitmapFactory.Options opts) throws Exception {
        if ("file".equals(uri.getScheme()) || uri.getScheme() == null) {
            String p = uri.getPath();
            return android.graphics.BitmapFactory.decodeFile(p, opts);
        }
        java.io.InputStream in = ctx.getContentResolver().openInputStream(uri);
        if (in == null) return null;
        try { return android.graphics.BitmapFactory.decodeStream(in, null, opts); }
        finally { try { in.close(); } catch (Throwable ignored) {} }
    }

    private static int exifRotation(android.content.Context ctx, Uri uri) {
        try {
            java.io.InputStream in = null;
            if ("file".equals(uri.getScheme()) || uri.getScheme() == null) {
                String p = uri.getPath();
                if (p == null) return 0;
                androidx.exifinterface.media.ExifInterface exif = new androidx.exifinterface.media.ExifInterface(p);
                return exifToDegrees(exif);
            }
            in = ctx.getContentResolver().openInputStream(uri);
            if (in == null) return 0;
            try {
                androidx.exifinterface.media.ExifInterface exif = new androidx.exifinterface.media.ExifInterface(in);
                return exifToDegrees(exif);
            } finally { try { in.close(); } catch (Throwable ignored) {} }
        } catch (Throwable t) {
            return 0;
        }
    }

    private static int exifToDegrees(androidx.exifinterface.media.ExifInterface exif) {
        int o = exif.getAttributeInt(androidx.exifinterface.media.ExifInterface.TAG_ORIENTATION,
                androidx.exifinterface.media.ExifInterface.ORIENTATION_NORMAL);
        if (o == androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_90) return 90;
        if (o == androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_180) return 180;
        if (o == androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_270) return 270;
        return 0;
    }

    /** Keep a captioned photo bubble exactly as wide as the rendered photo. */
    private void fitPhotoCaptionBubbleToImage(H h, Msg m, int maxPhotoWidth) {
        if (h.currentMsg != m || h.bubble == null || h.image == null || h.body == null) return;
        int actualPhotoWidth = h.image.getWidth();
        if (actualPhotoWidth <= 0 || maxPhotoWidth <= 0) return;

        int photoWidth = Math.max(1, Math.min(actualPhotoWidth, maxPhotoWidth));
        android.view.ViewGroup.LayoutParams rawLp = h.bubble.getLayoutParams();
        if (rawLp instanceof ViewGroup.LayoutParams) {
            ViewGroup.LayoutParams lp = rawLp;
            // Caption and photo-only bubbles are reset by bind(); don't alter
            // horizontal padding or sender/outgoing gravity here.
            int horizontalPadding = h.bubble.getPaddingLeft() + h.bubble.getPaddingRight();
            int horizontalMargins = 0;
            if (h.imageWrap != null && h.imageWrap.getLayoutParams() instanceof LinearLayout.LayoutParams) {
                LinearLayout.LayoutParams imageLp = (LinearLayout.LayoutParams) h.imageWrap.getLayoutParams();
                horizontalMargins = imageLp.leftMargin + imageLp.rightMargin;
            }
            lp.width = photoWidth + horizontalPadding + horizontalMargins;
            h.bubble.setLayoutParams(lp);
        }

        h.body.setMaxWidth(photoWidth);
        h.bubble.requestLayout();
    }

    /**
     * Video bubble: a full-width frame (or the compact file row when the clip is
     * not on the device yet) with the caption plate and time below, as one bubble.
     */
    private static final java.util.Set<String> VIDEO_DL =
            java.util.Collections.synchronizedSet(new java.util.HashSet<String>());

    private static final java.util.Set<String> IMAGE_DL =
            java.util.Collections.synchronizedSet(new java.util.HashSet<String>());

    /** Self-heal media bubbles whose local copy was never fetched (e.g.
     *  outgoing remote stickers sent before local copies were kept): download
     *  once, then ChatStore.updateMediaLocal notifies and the rebind shows it. */
    private void maybeDownloadImage(H h, Msg m) {
        if (m == null || m.mediaUrl == null || m.mediaKey == null || m.id == null) return;
        if (!IMAGE_DL.add(m.id)) return;
        final Context ctx = h.itemView.getContext();
        final String msgId = m.id;
        final String url = m.mediaUrl;
        final String key = m.mediaKey;
        final String name = m.fileName != null && !m.fileName.isEmpty()
                ? m.fileName : "media_" + msgId;
        final boolean image = "image".equals(m.mediaKind);
        new Thread(() -> {
            try {
                java.io.File f = com.haligali.messenger.util.MediaStore.downloadDecrypted(
                        ctx, url, key, name);
                String img = image ? android.net.Uri.fromFile(f).toString() : null;
                com.haligali.messenger.data.ChatStore.updateMediaLocal(
                        msgId, f.getAbsolutePath(), img);
            } catch (Throwable t) {
                com.haligali.messenger.util.DiagLog.w("MEDIA", "image self-heal download failed: " + t);
            } finally {
                IMAGE_DL.remove(msgId);
            }
        }, "image-dl").start();
    }

    private void maybeDownloadVideo(H h, Msg m) {
        if (m.mediaUrl == null || m.mediaKey == null || m.id == null) return;
        if (!VIDEO_DL.add(m.id)) return;
        final Context ctx = h.itemView.getContext();
        new Thread(() -> {
            try {
                java.io.File dir = new java.io.File(ctx.getCacheDir(), "video");
                String name = m.fileName != null && !m.fileName.isEmpty()
                        ? m.fileName : "video_" + m.id + ".mp4";
                java.io.File out = com.haligali.messenger.util.MediaStore.downloadDecryptedTo(
                        ctx, m.mediaUrl, m.mediaKey, name, dir, null);
                m.mediaLocalPath = out.getAbsolutePath();
                com.haligali.messenger.data.ChatStore.updateMediaLocal(m.id, m.mediaLocalPath, m.imageUri);
            } catch (Throwable t) {
                com.haligali.messenger.util.DiagLog.w("VIDEO", "auto download failed: " + t);
            } finally {
                VIDEO_DL.remove(m.id);
            }
        }, "video-dl").start();
    }

    private void bindVideo(H h, Msg m) {
        Context ctx = h.itemView.getContext();
        try {
            com.haligali.messenger.util.DiagLog.i("VIDEO", "bind peer=" + m.peer
                    + " out=" + m.outgoing + " local=" + m.mediaLocalPath
                    + " url=" + (m.mediaUrl != null ? "y" : "n")
                    + " dims=" + m.mediaWidth + "x" + m.mediaHeight
                    + " dur=" + m.durationMs + " kind=" + m.mediaKind);
        } catch (Throwable ignored) {}
        Uri videoUri = resolveVideoUri(ctx, m);
        boolean hasFrame = videoUri != null;
        boolean hasCaption = m.text != null && !m.text.trim().isEmpty()
                && !m.text.trim().startsWith("🎬")
                && !m.text.trim().equals(com.haligali.messenger.util.MediaStore.displayLabel(m));
        String time = fmt.format(new Date(m.timestamp));
        // Captioned video sits in a bubble. Reserve the tail side (left
        // incoming, right outgoing) so the frame stays inside the visible
        // rounded contour instead of being clipped by the bubble tail.
        int videoTail = dp(h, 8);
        int videoPadL = hasCaption && !m.outgoing ? videoTail : 0;
        int videoPadR = hasCaption && m.outgoing ? videoTail : 0;

        if (hasFrame) {
            h.imageWrap.setVisibility(View.VISIBLE);
            h.image.setVisibility(View.VISIBLE);
            h.fileRow.setVisibility(View.GONE);
            setChildMarginsDp(h, h.imageWrap, 0, 0, 0, 0);
            h.imageWrap.setBackgroundResource(R.drawable.bg_photo_rounded);
            // No-caption video: no bubble plate at all — frame carries rounding.
            // Captioned video: bubble follows video edges exactly, text sits below.
            int frameRadius = 14;
            if (hasCaption) {
                h.bubble.setPadding(videoPadL, 0, videoPadR, 0);
            } else {
                h.bubble.setBackground(null);
                h.bubble.setElevation(0f);
                h.bubble.setPadding(0, 0, 0, 0);
            }
            roundFrame(h.imageWrap, frameRadius);
            if (h.image instanceof RoundImageView) {
                ((RoundImageView) h.image).setCornerRadiusPx(dp(h, frameRadius));
            }
            roundFrame(h.image, frameRadius);
            if (h.inlineVideo != null) roundFrame(h.inlineVideo, frameRadius);
            android.view.ViewGroup.LayoutParams rawWrap = h.imageWrap.getLayoutParams();
            if (rawWrap instanceof LinearLayout.LayoutParams) {
                LinearLayout.LayoutParams wlp = (LinearLayout.LayoutParams) rawWrap;
                // Explicit width: MATCH_PARENT let the bubble stretch the
                // frame to almost full screen width. The frame now keeps
                // the true aspect at this width, Telegram-style.
                wlp.width = videoWidthFor(h, m);
                wlp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
                wlp.gravity = m.outgoing ? Gravity.END : Gravity.START;
                h.imageWrap.setLayoutParams(wlp);
            }
            android.view.ViewGroup.LayoutParams rawImg = h.image.getLayoutParams();
            if (rawImg instanceof FrameLayout.LayoutParams) {
                FrameLayout.LayoutParams ilp = (FrameLayout.LayoutParams) rawImg;
                ilp.width = ViewGroup.LayoutParams.MATCH_PARENT;
                ilp.height = videoHeightFor(h, m);
                ilp.gravity = Gravity.NO_GRAVITY;
                h.image.setLayoutParams(ilp);
            }
            h.image.setAdjustViewBounds(false);
            h.image.setScaleType(android.widget.ImageView.ScaleType.CENTER_CROP);
            h.image.setBackgroundResource(0);
            h.image.setPadding(0, 0, 0, 0);
            loadVideoFrame(h, m, videoUri);
            stopInlineVideo(h);
            if (h.videoBadge != null) {
                h.videoBadge.setText(m.durationMs > 0 ? "▶ " + formatMs(m.durationMs) : "▶");
                h.videoBadge.setVisibility(View.VISIBLE);
            }
            if (h.itemView.isAttachedToWindow()) {
                // Autoplay is decided by the visible fraction of the frame
                // (Telegram model): tryStartInline stores the pending video,
                // the TextureView surface prepares it, and maybeStartInline
                // starts playback only when enough of the frame is on
                // screen. The posted reevaluation runs after layout, when
                // the fraction is measurable.
                tryStartInline(h, m, videoUri);
                h.itemView.post(() -> {
                    if (h.currentMsg == m) reevaluateInlineVideos();
                });
            }
            if (h.inlineVideo != null && h.photoTouchListener != null) {
                h.inlineVideo.setOnTouchListener(h.photoTouchListener);
            }
            h.imageAction.setVisibility(View.GONE);
        } else {
            stopInlineVideo(h);
            // No local copy yet: keep the existing file row with the play action,
            // and fetch the file in the background so the frame replaces it.
            maybeDownloadVideo(h, m);
            h.imageWrap.setVisibility(View.GONE);
            h.fileRow.setVisibility(View.VISIBLE);
            String name = m.fileName != null && !m.fileName.isEmpty()
                    ? m.fileName : ctx.getString(R.string.file_video);
            if (m.durationMs > 0) name = name + " · " + formatMs(m.durationMs);
            h.fileName.setText(name);
            bindFileAction(h, m);
        }
        bindProgress(h, m);

        LinearLayout.LayoutParams bubbleLp = (LinearLayout.LayoutParams) h.bubble.getLayoutParams();
        if (hasFrame) {
            // Keep bubble width locked to the video frame plus the bubble's
            // own horizontal padding (tail inset on the sender side) so the
            // caption/reply text cannot stretch it wider than the video itself.
            bubbleLp.width = videoWidthFor(h, m) + videoPadL + videoPadR;
        } else {
            bubbleLp.width = ViewGroup.LayoutParams.WRAP_CONTENT;
        }
        h.bubble.setLayoutParams(bubbleLp);

        if (hasCaption) {
            Context lctx = h.itemView.getContext();
            h.bubble.setBackground(new BubbleDrawable(lctx, m.outgoing,
                    ContextCompat.getColor(lctx, m.outgoing ? R.color.hg_bubble_out : R.color.hg_bubble_in),
                    ContextCompat.getColor(lctx, m.outgoing ? R.color.hg_bubble_out_end : R.color.hg_bubble_in_end)));
            h.bubble.setClipToOutline(true);
            h.bubble.setElevation(dp(h, 2));
            h.bubble.setLayerType(View.LAYER_TYPE_SOFTWARE, null);
            // Reserve the tail side: the frame fills the bubble content width
            // and the caption keeps its 12dp visible gutter on both sides.
            h.bubble.setPadding(videoPadL, 0, videoPadR, 0);
            h.body.setVisibility(View.VISIBLE);
            h.body.setText(formatBody(m.text.trim(), m.outgoing));
            h.body.setPadding(dp(h, 12), dp(h, 8), dp(h, 12), 0);
            android.view.ViewGroup.LayoutParams bodyLp = h.body.getLayoutParams();
            if (bodyLp != null) {
                bodyLp.width = ViewGroup.LayoutParams.MATCH_PARENT;
                h.body.setLayoutParams(bodyLp);
            }
            h.meta.setVisibility(View.VISIBLE);
            h.meta.setPadding(dp(h, 12), dp(h, 2), dp(h, 12), dp(h, 6));
            setMeta(h, h.meta, time, m);
            if (h.imageMeta != null) h.imageMeta.setVisibility(View.GONE);
        } else {
            h.body.setVisibility(View.GONE);
            if (hasFrame) {
                // Time/ticks on their own strip under the frame; the duration
                // pill stays on the frame (bottom-right) without overlap.
                h.meta.setVisibility(View.VISIBLE);
                h.meta.setPadding(dp(h, 4), dp(h, 2), dp(h, 4), dp(h, 2));
                setMeta(h, h.meta, time, m);
                if (h.imageMeta != null) h.imageMeta.setVisibility(View.GONE);
            } else {
                h.meta.setVisibility(View.GONE);
            }
        }
        View.OnClickListener open = v -> open(h, m);
        h.image.setOnClickListener(open);
        if (h.inlineVideo != null) h.inlineVideo.setOnClickListener(open);
        h.fileRow.setOnClickListener(open);
    }

    /** Frame width for a video: Telegram-like (<=65% of the screen, capped
     *  at 320dp, minus the bubble gutters). The height follows the true
     *  aspect ratio, clamped to 140-340dp. */
    private int videoWidthFor(H h, Msg m) {
        int availW = Math.min(dp(h, 320), mediaMaxWidth(h, 0.65f));
        return availW > 0 ? availW : dp(h, 240);
    }

    /**
     * Keep media inside the actual message row. Display width alone is too
     * optimistic when the row has selection controls, list padding, or window
     * insets; those are the cases where the right edge used to be clipped.
     */
    private int mediaMaxWidth(H h, float screenFraction) {
        if (h == null || h.itemView == null) return 0;
        android.util.DisplayMetrics dm = h.itemView.getResources().getDisplayMetrics();
        // RecyclerView has 12dp side padding; subtract it so media never
        // reaches the screen edge and gets clipped.
        int screenLimit = Math.round((dm.widthPixels - dp(h, 24)) * screenFraction);
        int rowWidth = h.itemView.getWidth();
        if (rowWidth <= 0) rowWidth = h.itemView.getResources().getDisplayMetrics().widthPixels;
        // RecyclerView has 12dp side padding; keep media inside the available
        // content width with an extra safety margin so the right edge is never
        // clipped by the screen edge.
        int safeRowWidth = rowWidth - dp(h, 32);
        return Math.max(dp(h, 96), Math.min(screenLimit, safeRowWidth));
    }

    /** Height for a video frame: aspect-true when known, clamped, else 220dp. */
    private int videoHeightFor(H h, Msg m) {
        int fallback = dp(h, 220);
        if (m == null || m.mediaWidth <= 0 || m.mediaHeight <= 0) return fallback;
        int availW = videoWidthFor(h, m);
        float hgt = (float) availW * ((float) m.mediaHeight / (float) m.mediaWidth);
        int px = Math.round(hgt);
        return Math.max(dp(h, 140), Math.min(dp(h, 340), px));
    }

    /**
     * Fraction (0..1) of the video FRAME currently visible on screen.
     * Telegram model: playback starts once a good part of the player view
     * is on screen and stops when it (almost) leaves; the same fraction
     * gates the start in the prepared callback, so a video that merely
     * flashes by while scrolling never spins up.
     */
    private float videoVisibleFraction(H h) {
        if (h == null || h.imageWrap == null) return 0f;
        try {
            int w = h.imageWrap.getWidth();
            int ht = h.imageWrap.getHeight();
            if (w <= 0 || ht <= 0) return 0f;
            android.graphics.Rect r = new android.graphics.Rect();
            if (!h.imageWrap.getGlobalVisibleRect(r)) return 0f;
            float frac = ((float) r.width() * (float) r.height()) / ((float) w * (float) ht);
            if (frac < 0f) return 0f;
            return Math.min(1f, frac);
        } catch (Throwable ignored) {
            return 0f;
        }
    }

    private boolean isRowVisibleForAutoplay(H h) {
        return videoVisibleFraction(h) >= 0.4f;
    }

    /**
     * Re-evaluate autoplay for every currently bound video after a scroll.
     * Videos in the lower half of the viewport that were skipped before start;
     * videos that scrolled fully out stop playing.
     */
    void noteScrollDy(int dy) { lastScrollDy = dy; }

    void reevaluateInlineVideos() {
        for (H h : boundHolders) {
            Msg m = h.currentMsg;
            if (m == null || !"video".equals(m.mediaKind) || h.inlineVideo == null) continue;
            boolean playing = false;
            try { playing = h.inlinePlayer != null && h.inlinePlayer.isPlaying(); }
            catch (Throwable ignored) {}
            float frac = videoVisibleFraction(h);
            if (playing) {
                // Scrolled (almost) out of view: pause, keep prepared.
                if (frac < 0.15f) pauseInline(h);
                continue;
            }
            if (frac < 0.4f) continue;
            if (h.inlineVideo.getVisibility() == View.GONE) continue; // errored: retry on rebind only
            if (h.inlinePrepared && h.inlinePlayer != null) {
                maybeStartInline(h);
                continue;
            }
            Uri uri = resolveVideoUri(h.itemView.getContext(), m);
            if (uri != null) tryStartInline(h, m, uri);
        }
    }

    private static final java.util.Set<String> ACTIVE_INLINE_VIDEOS =
            java.util.Collections.synchronizedSet(new java.util.HashSet<String>());

    /**
     * Inline muted autoplay, Telegram-style: the player renders into a
     * TextureView (like Telegram's VideoPlayer.setVideoTextureView), so
     * the surface is a normal hierarchy view and the wrapper's rounded
     * path clip applies to the moving picture too — a SurfaceView's
     * surface punches through all clipping. Playback is looped, muted,
     * started only when a good part of the frame is on screen, and at
     * most two inline videos play at once. Tap opens fullscreen.
     */
    private void tryStartInline(final H h, final Msg m, final Uri uri) {
        if (h == null || h.inlineVideo == null || uri == null || m == null || m.id == null) return;
        boolean autoplay = com.haligali.messenger.util.MediaPrefs.isAutoplay(h.itemView.getContext());
        try { com.haligali.messenger.util.DiagLog.i("VIDEO", "tryStart id=" + m.id + " autoplay=" + autoplay); } catch (Throwable ignored) {}
        if (!autoplay) {
            if (h.videoBadge != null) h.videoBadge.setVisibility(View.VISIBLE);
            return;
        }
        // A TextureView only creates its SurfaceTexture while it is VISIBLE
        // and laid out. Ours stayed GONE until playback started, so the
        // surface never appeared, prepare never ran and autoplay deadlocked
        // on the poster. Keep it visible but transparent while preparing
        // (alpha 0 lets the poster show through); alpha 1 on start.
        h.inlineVideo.setVisibility(View.VISIBLE);
        try {
            if (h.inlinePlayer == null || !h.inlinePlayer.isPlaying()) h.inlineVideo.setAlpha(0f);
        } catch (Throwable ignored) { h.inlineVideo.setAlpha(0f); }
        Object tag = h.inlineVideo.getTag();
        // Tag + pending URI must be stored BEFORE the listener is attached:
        // setSurfaceTextureListener fires onSurfaceTextureAvailable
        // synchronously for an already-attached view, and that callback
        // reads both fields.
        h.inlineVideo.setTag(m.id);
        h.pendingVideoUri = uri;
        if (m.id.equals(tag) && h.inlinePlayer != null) {
            maybeStartInline(h);
            return;
        }
        if (h.videoBadge != null) h.videoBadge.setVisibility(View.VISIBLE);
        ensureTextureListener(h);
        if (h.inlinePlayer == null && h.inlineVideo.getSurfaceTexture() != null) {
            prepareInline(h, m, uri);
        }
        // else: onSurfaceTextureAvailable prepares from pendingVideoUri.
    }

    private void ensureTextureListener(final H h) {
        if (h.textureListenerSet || h.inlineVideo == null) return;
        h.textureListenerSet = true;
        h.inlineVideo.setSurfaceTextureListener(new android.view.TextureView.SurfaceTextureListener() {
            @Override public void onSurfaceTextureAvailable(
                    android.graphics.SurfaceTexture surface, int width, int height) {
                try {
                    Msg cur = h.currentMsg;
                    Uri pending = h.pendingVideoUri;
                    try { com.haligali.messenger.util.DiagLog.i("VIDEO", "surfaceAvailable pending=" + (pending != null) + " tag=" + h.inlineVideo.getTag()); } catch (Throwable ignored) {}
                    if (pending != null && cur != null && cur.id != null
                            && cur.id.equals(h.inlineVideo.getTag())) {
                        prepareInline(h, cur, pending);
                    }
                } catch (Throwable ignored) {}
            }

            @Override public void onSurfaceTextureSizeChanged(
                    android.graphics.SurfaceTexture surface, int width, int height) {}

            @Override public boolean onSurfaceTextureDestroyed(
                    android.graphics.SurfaceTexture surface) {
                Object tag = h.inlineVideo.getTag();
                if (tag instanceof String) ACTIVE_INLINE_VIDEOS.remove((String) tag);
                releaseInlinePlayer(h);
                return true;
            }

            @Override public void onSurfaceTextureUpdated(
                    android.graphics.SurfaceTexture surface) {}
        });
    }

    private void prepareInline(final H h, final Msg m, final Uri uri) {
        try {
            releaseInlinePlayer(h);
            android.graphics.SurfaceTexture st = h.inlineVideo.getSurfaceTexture();
            if (st == null) { h.pendingVideoUri = uri; return; }
            final android.media.MediaPlayer mp = new android.media.MediaPlayer();
            h.inlinePlayer = mp;
            h.inlinePrepared = false;
            mp.setOnPreparedListener(p -> {
                h.inlinePrepared = true;
                // Tag-based check only (in maybeStartInline): a chat refresh
                // rebinds the row with a fresh Msg instance for the same id.
                try { com.haligali.messenger.util.DiagLog.i("VIDEO", "prepared id=" + m.id + " frac=" + videoVisibleFraction(h)); } catch (Throwable ignored) {}
                maybeStartInline(h);
            });
            mp.setOnErrorListener((p, what, extra) -> {
                try { com.haligali.messenger.util.DiagLog.i("VIDEO", "inline error id=" + m.id + " what=" + what + " extra=" + extra); } catch (Throwable ignored) {}
                Object tag = h.inlineVideo.getTag();
                if (tag instanceof String) ACTIVE_INLINE_VIDEOS.remove((String) tag);
                releaseInlinePlayer(h);
                h.inlineVideo.setAlpha(0f);
                h.inlineVideo.setVisibility(View.GONE);
                if (h.videoBadge != null) h.videoBadge.setVisibility(View.VISIBLE);
                return true;
            });
            mp.setDataSource(h.itemView.getContext(), uri);
            mp.setSurface(new android.view.Surface(st));
            mp.setLooping(true);
            try { mp.setVolume(0f, 0f); } catch (Throwable ignored) {}
            mp.prepareAsync();
            try { com.haligali.messenger.util.DiagLog.i("VIDEO", "prepareAsync id=" + m.id); } catch (Throwable ignored) {}
        } catch (Throwable t) {
            try { com.haligali.messenger.util.DiagLog.i("VIDEO", "prepare failed id=" + m.id + " err=" + t); } catch (Throwable ignored) {}
            releaseInlinePlayer(h);
            h.inlineVideo.setAlpha(0f);
            h.inlineVideo.setVisibility(View.GONE);
            if (h.videoBadge != null) h.videoBadge.setVisibility(View.VISIBLE);
        }
    }

    /** Start the prepared inline player if its frame is substantially on screen. */
    private void maybeStartInline(final H h) {
        try {
            if (h.inlinePlayer == null || !h.inlinePrepared || h.inlineVideo == null) return;
            if (h.inlinePlayer.isPlaying()) return;
            Object tag = h.inlineVideo.getTag();
            Msg cur = h.currentMsg;
            if (!(tag instanceof String) || cur == null || !tag.equals(cur.id)) {
                try { com.haligali.messenger.util.DiagLog.i("VIDEO", "maybeStart skip tag=" + tag + " cur=" + (cur == null ? null : cur.id)); } catch (Throwable ignored) {}
                return;
            }
            if (!com.haligali.messenger.util.MediaPrefs.isAutoplay(h.itemView.getContext())) return;
            float frac = videoVisibleFraction(h);
            if (frac < 0.4f) {
                try { com.haligali.messenger.util.DiagLog.i("VIDEO", "maybeStart defer frac=" + frac + " id=" + tag); } catch (Throwable ignored) {}
                return; // stays prepared; scroll re-eval starts it
            }
            synchronized (ACTIVE_INLINE_VIDEOS) {
                if (!ACTIVE_INLINE_VIDEOS.contains(tag) && ACTIVE_INLINE_VIDEOS.size() >= 2) return;
                ACTIVE_INLINE_VIDEOS.add((String) tag);
            }
            h.inlineVideo.setVisibility(View.VISIBLE);
            h.inlineVideo.setAlpha(1f);
            h.inlinePlayer.start();
            if (h.videoBadge != null) h.videoBadge.setVisibility(View.GONE);
            try { com.haligali.messenger.util.DiagLog.i("VIDEO", "started id=" + tag + " frac=" + frac); } catch (Throwable ignored) {}
        } catch (Throwable ignored) {}
    }

    /** True when a local path/content URI can actually be opened right now. */
    private static boolean isLocalReadable(Context ctx, String src) {
        if (src == null || src.isEmpty()) return false;
        try {
            if (src.startsWith("content://")) {
                if (ctx == null) return false;
                try (android.content.res.AssetFileDescriptor afd =
                             ctx.getContentResolver().openAssetFileDescriptor(Uri.parse(src), "r")) {
                    return afd != null;
                } catch (Exception e) {
                    return false;
                }
            }
            if (src.startsWith("file://")) {
                File f = new File(Uri.parse(src).getPath());
                return f.exists() && f.length() > 0;
            }
            if (src.startsWith("http://") || src.startsWith("https://")) return true;
            File f = new File(src);
            return f.exists() && f.length() > 0;
        } catch (Exception e) {
            return false;
        }
    }

    /** Playable local video source: a readable file, or a still-valid content URI. */
    private static Uri resolveVideoUri(Context ctx, Msg m) {
        String p = m.mediaLocalPath;
        if (p != null && !p.isEmpty() && isLocalReadable(ctx, p)) {
            if (p.startsWith("content://") || p.startsWith("file://")) return Uri.parse(p);
            return Uri.fromFile(new File(p));
        }
        String iu = m.imageUri;
        if (iu != null && !iu.isEmpty() && isLocalReadable(ctx, iu)) {
            if (iu.startsWith("content://") || iu.startsWith("file://")) return Uri.parse(iu);
            if (iu.startsWith("/")) return Uri.fromFile(new File(iu));
        }
        return null;
    }

    /** First frame of a local video, rendered into the bubble card. */
    private void loadVideoFrame(final H h, final Msg m, final Uri uri) {
        final String cacheKey = "video:" + uri;
        android.graphics.Bitmap cached = IMG_CACHE.get(cacheKey);
        if (cached != null && !cached.isRecycled()) {
            h.image.setImageBitmap(cached);
            return;
        }
        h.image.setTag(cacheKey);
        h.image.setImageDrawable(null);
        final Context ctx = h.itemView.getContext();
        new Thread(() -> {
            android.graphics.Bitmap frame = null;
            android.media.MediaMetadataRetriever mmr = new android.media.MediaMetadataRetriever();
            try {
                mmr.setDataSource(ctx, uri);
                frame = mmr.getFrameAtTime(0, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            } catch (Throwable ignored) {
            } finally {
                try { mmr.release(); } catch (Throwable ignored) {}
            }
            final android.graphics.Bitmap bmp = frame;
            h.itemView.post(() -> {
                if (h.currentMsg != m || !cacheKey.equals(h.image.getTag())) return;
                if (bmp == null && m.mediaUrl != null && m.mediaKey != null) {
                    maybeDownloadVideo(h, m);
                }
                if (bmp != null && !bmp.isRecycled()) {
                    IMG_CACHE.put(cacheKey, bmp);
                    h.image.setImageBitmap(bmp);
                    // Derive aspect from the poster when the sender did not
                    // carry dimensions (older clients): resize frame once.
                    if (m.mediaWidth <= 0 || m.mediaHeight <= 0) {
                        m.mediaWidth = bmp.getWidth();
                        m.mediaHeight = bmp.getHeight();
                        try {
                            android.view.ViewGroup.LayoutParams ilp2 = h.image.getLayoutParams();
                            if (ilp2 instanceof FrameLayout.LayoutParams) {
                                ((FrameLayout.LayoutParams) ilp2).height = videoHeightFor(h, m);
                                h.image.setLayoutParams(ilp2);
                            }
                        } catch (Throwable ignored) {}
                    }
                }
            });
        }, "video-thumb").start();
    }

    private void bindFile(H h, Msg m) {
        if (h.inlineVideo != null) { h.inlineVideo.setAlpha(0f); h.inlineVideo.setVisibility(View.GONE); }
        boolean video = "video".equals(m.mediaKind);
        h.fileRow.setVisibility(View.VISIBLE);
        String name = m.fileName != null ? m.fileName
                : ("video".equals(m.mediaKind)
                    ? h.itemView.getContext().getString(R.string.file_video)
                    : h.itemView.getContext().getString(R.string.file_file));
        if (m.durationMs > 0 && ("video".equals(m.mediaKind) || "audio".equals(m.mediaKind))) {
            name = name + " · " + formatMs(m.durationMs);
        }
        // Photo/video upload uses a large centered percentage; file upload keeps
        // the existing compact suffix in the file name.
        if (m.outgoing && m.uploading && m.uploadProgress >= 0 && !video) name = name + "  " + m.uploadProgress + "%";
        h.fileName.setText(name);
        if (m.text != null && !m.text.trim().isEmpty()
                && !m.text.trim().startsWith("📎") && !m.text.trim().startsWith("🎬")
                && !m.text.trim().equals(com.haligali.messenger.util.MediaStore.displayLabel(m))) {
            h.body.setVisibility(View.VISIBLE);
            h.body.setText(formatBody(m.text.trim(), m.outgoing));
        } else {
            h.body.setVisibility(View.GONE);
        }
        if (video) {
            boolean videoUploading = m.outgoing && m.uploading;
            if (videoUploading) {
                // Reuse the photo progress overlay, but hide the video placeholder
                // so only the large percentage is shown while uploading.
                h.imageWrap.setVisibility(View.VISIBLE);
                h.image.setVisibility(View.GONE);
                if (h.imageMetaBar != null) h.imageMetaBar.setVisibility(View.GONE);
                h.imageAction.setVisibility(View.GONE);
                if (h.imageMeta != null) h.imageMeta.setVisibility(View.GONE);
            }
            bindProgress(h, m);
        }
        bindFileAction(h, m);
        View.OnClickListener open = v -> open(h, m);
        h.fileRow.setOnClickListener(open);
        h.bubble.setOnClickListener(open);
    }

    private void setVoiceTime(H h, int elapsedMs, int totalMs) {
        String e = formatMs(elapsedMs);
        String t = formatMs(totalMs);
        SpannableString s = new SpannableString(e + " / " + t);
        s.setSpan(new ForegroundColorSpan(0xFFE2E5F0), 0, e.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        s.setSpan(new ForegroundColorSpan(0xFF7E8499), e.length(), s.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        h.voiceDuration.setText(s);
    }

    private static void setChildMarginsDp(H h, View v, int l, int t, int r, int b) {
        if (v == null || !(v.getLayoutParams() instanceof ViewGroup.MarginLayoutParams)) return;
        ViewGroup.MarginLayoutParams mlp = (ViewGroup.MarginLayoutParams) v.getLayoutParams();
        // Absolute + start/end margins together: the layout XML defines
        // marginStart/End=0 on the quote card, and once the layout direction
        // resolves those raw start/end values win over setMargins() — the
        // card then measured past the bubble's right edge. Setting both
        // makes the inset stick in either direction (callers pass symmetric
        // left/right insets, so RTL swapping is a no-op here).
        mlp.setMargins(dp(h, l), dp(h, t), dp(h, r), dp(h, b));
        mlp.setMarginStart(dp(h, l));
        mlp.setMarginEnd(dp(h, r));
        v.setLayoutParams(mlp);
    }

    /** Make a card span the bubble's content box at START gravity. */
    private static void setCardMatchParent(View v) {
        if (v == null) return;
        android.view.ViewGroup.LayoutParams lp = v.getLayoutParams();
        if (lp == null) return;
        lp.width = ViewGroup.LayoutParams.MATCH_PARENT;
        if (lp instanceof LinearLayout.LayoutParams) {
            ((LinearLayout.LayoutParams) lp).gravity = Gravity.START;
        }
        v.setLayoutParams(lp);
    }

    /** Let a card (the reply quote) size itself to its content, aligned to START. */
    private static void setCardWrapContent(View v) {
        if (v == null) return;
        android.view.ViewGroup.LayoutParams lp = v.getLayoutParams();
        if (lp == null) return;
        lp.width = ViewGroup.LayoutParams.WRAP_CONTENT;
        if (lp instanceof LinearLayout.LayoutParams) {
            ((LinearLayout.LayoutParams) lp).gravity = Gravity.START;
        }
        v.setLayoutParams(lp);
    }

    /** Clip a view (and its children) to a rounded rectangle. Applied to both
     *  the media frame and the image itself: some OEM renderers ignore
     *  clipToOutline inherited through a software-layered bubble, and the
     *  image-level clip then still keeps the corners round. */
    private static void roundFrame(View v, int radiusDp) {
        if (v == null) return;
        final int radius = (int) (radiusDp * v.getResources().getDisplayMetrics().density);
        // Path clip on the wrapper: works through software layers and for
        // the TextureView surface (outline clipping alone did neither).
        if (v instanceof RoundedFrameLayout) {
            ((RoundedFrameLayout) v).setClipRadiusPx(radius);
        }
        v.setClipToOutline(true);
        v.setOutlineProvider(new android.view.ViewOutlineProvider() {
            @Override public void getOutline(View view, android.graphics.Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), radius);
            }
        });
    }

    public static boolean isDecryptPlaceholderText(String text) {
        if (text == null) return false;
        String t = text.toLowerCase(java.util.Locale.ROOT);
        return t.contains("не удалось расшифровать")
                || t.contains("ожидание ключа шифрования")
                || t.contains("could not decrypt")
                || t.contains("decryption failed")
                || t.contains("waiting for encryption key");
    }

    private String audioFallbackTitle(Msg m) {
        String fn = m.fileName == null ? "" : m.fileName.trim();
        int dot = fn.lastIndexOf('.');
        if (dot > 0) fn = fn.substring(0, dot);
        return fn.isEmpty() ? com.haligali.messenger.util.Str.get(R.string.att_audio) : fn;
    }

    /** Cover art into the round play button (audio files only). */
    private void applyAudioCover(H h, Msg m) {
        if (h.voicePlay == null || m.id == null) return;
        android.graphics.Bitmap cover = AUDIO_COVER_CACHE.get(m.id);
        if (cover == null) {
            h.voicePlay.setBackgroundResource(R.drawable.bg_voice_btn);
            h.voicePlay.setOutlineProvider(android.view.ViewOutlineProvider.BACKGROUND);
            h.voicePlay.setClipToOutline(false);
            return;
        }
        android.graphics.drawable.BitmapDrawable dr =
                new android.graphics.drawable.BitmapDrawable(h.itemView.getContext().getResources(), cover);
        h.voicePlay.setBackground(dr);
        h.voicePlay.setOutlineProvider(new android.view.ViewOutlineProvider() {
            @Override public void getOutline(View view, android.graphics.Outline outline) {
                outline.setOval(0, 0, view.getWidth(), view.getHeight());
            }
        });
        h.voicePlay.setClipToOutline(true);
    }

    /** Read ID3/meta (title/artist/cover) from the local audio file once. */
    private void scheduleAudioMeta(final H h, final Msg m) {
        if (m.id == null || AUDIO_TITLE_CACHE.containsKey(m.id)) return;
        if (!AUDIO_META_LOADING.add(m.id)) return;
        final String path = resolvePath(m);
        if (path == null) { AUDIO_META_LOADING.remove(m.id); return; }
        new Thread(() -> {
            String titleArtist = null;
            android.graphics.Bitmap cover = null;
            try {
                android.media.MediaMetadataRetriever mmr = new android.media.MediaMetadataRetriever();
                try {
                    mmr.setDataSource(path);
                    String title = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_TITLE);
                    String artist = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_ARTIST);
                    if (artist != null && !artist.trim().isEmpty() && title != null && !title.trim().isEmpty()) {
                        titleArtist = artist.trim() + " — " + title.trim();
                    } else if (title != null && !title.trim().isEmpty()) {
                        titleArtist = title.trim();
                    } else if (artist != null && !artist.trim().isEmpty()) {
                        titleArtist = artist.trim();
                    }
                    byte[] pic = mmr.getEmbeddedPicture();
                    if (pic != null && pic.length > 0) {
                        android.graphics.Bitmap raw = android.graphics.BitmapFactory.decodeByteArray(pic, 0, pic.length);
                        if (raw != null) {
                            cover = android.graphics.Bitmap.createScaledBitmap(raw, 96, 96, true);
                            if (cover != raw) raw.recycle();
                        }
                    }
                } finally {
                    try { mmr.release(); } catch (Throwable ignored) {}
                }
            } catch (Throwable ignored) {}
            final String fTitle = titleArtist;
            final android.graphics.Bitmap fCover = cover;
            if (fTitle != null) AUDIO_TITLE_CACHE.put(m.id, fTitle);
            if (fCover != null) AUDIO_COVER_CACHE.put(m.id, fCover);
            AUDIO_META_LOADING.remove(m.id);
            if (fTitle != null || fCover != null) {
                h.itemView.post(() -> {
                    if (h.currentMsg != m) return;
                    if (fTitle != null && h.voiceTitle != null) {
                        h.voiceTitle.setText(fTitle);
                        h.voiceTitle.setVisibility(View.VISIBLE);
                    }
                    if (fCover != null) applyAudioCover(h, m);
                });
            }
        }, "audio-meta").start();
    }

    private void bindVoice(H h, Msg m) {
        // Voice bodies never show their text label/placeholder inside the
        // player bubble.
        h.body.setVisibility(View.GONE);
        boolean isAudioFile = "audio".equals(m.mediaKind);
        if (h.voiceTitle != null) {
            if (isAudioFile) {
                String cachedTitle = m.id == null ? null : AUDIO_TITLE_CACHE.get(m.id);
                h.voiceTitle.setText(cachedTitle != null ? cachedTitle : audioFallbackTitle(m));
                h.voiceTitle.setVisibility(View.VISIBLE);
                applyAudioCover(h, m);
                scheduleAudioMeta(h, m);
            } else {
                // Voice notes keep their exact original look: no title row,
                // standard round play button background.
                h.voiceTitle.setVisibility(View.GONE);
                h.voicePlay.setBackgroundResource(R.drawable.bg_voice_btn);
                h.voicePlay.setOutlineProvider(android.view.ViewOutlineProvider.BACKGROUND);
                h.voicePlay.setClipToOutline(false);
            }
        }
        // Quoted replies put the quote card above the player. Standalone
        // voice notes and audio tracks use the same inner player card, just
        // without the quote card: the outer bubble stays as the coloured
        // plate and the dark capsule lives inside it in both cases.
        boolean hasReply = showsQuote(m);
        final boolean out = m.outgoing;
        if (hasReply && h.replyBlock != null) {
            h.bubble.setPadding(dp(h, 8), 0, dp(h, 8), 0);
            setChildMarginsDp(h, h.replyBlock, 0, 8, 0, 0);
            setCardWrapContent(h.replyBlock);
        }
        // One inset player model for quoted and standalone voice/audio alike:
        // tail side carries 8dp extra (tail + 8dp visible gutter) so the card
        // sits a true 8dp inside the visible bubble contour on BOTH sides.
        int side8 = dp(h, 8);
        int tail16 = dp(h, 16);
        h.bubble.setPadding(out ? side8 : tail16, 0, out ? tail16 : side8, 0);
        if (h.voiceRow != null) {
            h.voiceRow.setBackgroundResource(R.drawable.bg_voice_capsule_quoted);
            h.voiceRow.setPadding(dp(h, 12), dp(h, 10), dp(h, 12), dp(h, 10));
            setChildMarginsDp(h, h.voiceRow, 0, 8, 0, 2);
            setCardMatchParent(h.voiceRow);
        }
        // Voice bubbles need a fixed max width (wrap_content breaks weight-based waveform).
        LinearLayout.LayoutParams bubbleLpVoice = (LinearLayout.LayoutParams) h.bubble.getLayoutParams();
        bubbleLpVoice.width = (int) (h.itemView.getResources().getDisplayMetrics().widthPixels * (wallMode ? 0.84f : 0.74f));
        h.bubble.setLayoutParams(bubbleLpVoice);
        // Time/ticks sit on their own line inside the bubble under the player.
        setChildMarginsDp(h, h.metaRow, 0, 0, 0, 0);
        if (h.meta != null) h.meta.setPadding(dp(h, 12), 0, dp(h, 12), dp(h, 8));
        h.meta.setTextColor(ContextCompat.getColor(h.itemView.getContext(),
                m.outgoing ? R.color.hg_meta_on_primary : R.color.hg_text_2));
        h.voiceRow.setVisibility(View.VISIBLE);
        h.voiceSpeed.setVisibility(View.VISIBLE);
        float[] samples = WaveformView.parse(m.waveform);
        h.voiceWave.setSamples(samples);
        Context ctx = h.itemView.getContext();
        int played = ContextCompat.getColor(ctx, m.outgoing ? R.color.hg_wave_out_played : R.color.hg_wave_in_played);
        int unplayed = ContextCompat.getColor(ctx, m.outgoing ? R.color.hg_wave_out_unplayed : R.color.hg_wave_in_unplayed);
        h.voiceWave.setColors(played, unplayed);
        h.voiceWave.setPlayerMode(true);
        h.voicePlay.setColorFilter(Color.WHITE);

        VoicePlayer vp = VoicePlayer.get();
        vp.setMuted(!com.haligali.messenger.util.MediaPrefs.isSoundOn(ctx));
        boolean playing = vp.isPlaying(m.id);
        h.voicePlay.setImageResource(playing ? R.drawable.ic_pause : R.drawable.ic_play);
        h.voiceWave.setPlayingAnim(playing);
        if (m.outgoing && m.uploading && m.uploadProgress >= 0) {
            h.voiceDuration.setText(m.uploadProgress + "%");
        } else {
            setVoiceTime(h, 0, (int) m.durationMs);
        }
        if (!playing) h.voiceWave.setProgress(0f);
        h.voiceSpeed.setText(speedLabel(vp.speed()));

        h.voicePlay.setOnClickListener(v -> {
            if (selectionMode) { toggleSelection(m); return; }
            String path = resolvePath(m);
            if (path != null) {
                startVoice(h, m, path);
            } else if (m.mediaUrl != null && m.mediaKey != null) {
                // A voice note that is not cached locally used to make the tap do
                // nothing. Fetch the blob first, then start playback.
                playVoiceAfterDownload(h, m);
            } else {
                android.widget.Toast.makeText(ctx, R.string.download_failed, android.widget.Toast.LENGTH_SHORT).show();
            }
        });

        h.voiceWave.setOnSeekListener(fraction -> {
            if (selectionMode) { toggleSelection(m); return; }
            String path = resolvePath(m);
            if (path == null) return;
            // Start through startVoice so the UI listener drives play/pause
            // state and progress; vp.play(id, path, null) left the wave frozen.
            if (!vp.isPlaying(m.id)) startVoice(h, m, path);
            vp.seekTo(m.id, fraction);
        });
        h.voiceSpeed.setOnClickListener(v -> {
            if (selectionMode) { toggleSelection(m); return; }
            vp.cycleSpeed(m.id);
            h.voiceSpeed.setText(speedLabel(vp.speed()));
        });
        h.voiceShare.setOnClickListener(v -> {
            if (actionListener != null) actionListener.onQuickForward(m);
        });
    }

    /**
     * Reply previews store the raw message text, so a formatted original would
     * show its HTML tags. Parse the markup and keep only the inline styles.
     */
    private static CharSequence formatPreview(String preview) {
        if (preview == null || preview.isEmpty()) return "";
        if (preview.indexOf('<') < 0 && preview.indexOf('&') < 0) return shortenEntityLinks(preview);
        CharSequence parsed = RichText.fromHtml(preview);
        if (!(parsed instanceof Spannable)) return RichText.toPlain(preview);
        Spannable spans = (Spannable) parsed;
        for (Object span : spans.getSpans(0, spans.length(), Object.class)) {
            // The reply card already draws its own bar; hidden spoilers must stay readable.
            if (span instanceof RichText.Quote || span instanceof RichText.Spoiler) {
                spans.removeSpan(span);
            }
        }
        return spans;
    }

    /**
     * Binds the compact Telegram-style quote card above a message: author +
     * at most two lines of text (or media summary) and a 40dp square media
     * thumbnail when the original message has one. The card wraps its content
     * so a one-word reply no longer stretches across the bubble.
     */
    private void bindReplyBlock(H h, Msg m, int maxBubbleW, boolean out) {
        Context ctx = h.itemView.getContext();
        h.replyBlock.setVisibility(View.VISIBLE);
        if (h.replyBlock.getLayoutParams() instanceof ViewGroup.MarginLayoutParams) {
            ViewGroup.MarginLayoutParams mlp = (ViewGroup.MarginLayoutParams) h.replyBlock.getLayoutParams();
            mlp.setMargins(0, dp(h, 8), 0, dp(h, 2));
            mlp.setMarginStart(0);
            mlp.setMarginEnd(0);
            mlp.width = ViewGroup.LayoutParams.WRAP_CONTENT;
            if (mlp instanceof LinearLayout.LayoutParams) {
                ((LinearLayout.LayoutParams) mlp).gravity = Gravity.START;
            }
            h.replyBlock.setLayoutParams(mlp);
        }
        h.bubble.setPadding(dp(h, 8), 0, dp(h, 8), 0);
        h.body.setPadding(dp(h, 12), dp(h, 8), dp(h, 12), 0);
        h.meta.setPadding(dp(h, 12), dp(h, 2), dp(h, 12), dp(h, 5));
        // The 3dp accent stripe is part of the plate background, so it always
        // spans the compact card's actual height.
        h.replyBlock.setBackgroundResource(out ? R.drawable.bg_reply_quote_out : R.drawable.bg_reply_quote_in);
        if (h.replyAuthor != null) {
            h.replyAuthor.setTextColor(ContextCompat.getColor(ctx,
                    out ? R.color.hg_bubble_out_text : R.color.hg_primary_text));
        }
        if (h.replyPreview != null) {
            h.replyPreview.setTextColor(ContextCompat.getColor(ctx,
                    out ? R.color.hg_meta_on_primary : R.color.hg_text_2));
        }

        final String qTarget = quoteTargetId(m);
        String stored = (m.quoteToId != null && !m.quoteToId.isEmpty() && m.quotePreview != null)
                ? m.quotePreview : m.replyPreview;
        String storedAuthor = null;
        String storedPreview = stored;
        if (storedPreview != null) {
            int sep = storedPreview.indexOf('\u241F');
            if (sep < 0) sep = storedPreview.indexOf('\u001F');
            if (sep >= 0) {
                storedAuthor = storedPreview.substring(0, sep);
                storedPreview = storedPreview.substring(sep + 1);
            }
        }
        Msg ref = null;
        if (qTarget != null) {
            try {
                ref = com.haligali.messenger.data.ChatStore.getMessage(m.peer, qTarget);
            } catch (RuntimeException e) {
                android.util.Log.w("HydraReply", "quote target lookup failed", e);
            }
        }
        boolean deletedFallback = ref == null && qTarget != null
                && com.haligali.messenger.data.ChatStore.isDeletedId(qTarget);
        ReplyQuote.Kind kind = ref != null ? ReplyQuote.kindOf(ref)
                : (deletedFallback ? ReplyQuote.Kind.DELETED : ReplyQuote.Kind.TEXT);
        String author = ref != null
                ? com.haligali.messenger.XmppManager.replyAuthorName(ref, m.peer)
                : storedAuthor;
        if (author == null || author.trim().isEmpty()) {
            author = ctx.getString(R.string.msg_reply_quote);
        }

        String preview;
        if (deletedFallback) {
            preview = ctx.getString(R.string.msg_deleted);
        } else if (ref != null) {
            if (kind == ReplyQuote.Kind.DELETED) {
                preview = ctx.getString(R.string.msg_deleted);
            } else {
                String label = replyLabel(ctx, kind);
                String caption = realReplyCaption(ref, kind);
                preview = ReplyQuote.previewText(kind, caption, ref.fileName, label, ref.durationMs,
                        ctx.getString(R.string.msg_deleted));
                if (preview == null && kind == ReplyQuote.Kind.TEXT) {
                    preview = ctx.getString(R.string.msg_reply_message);
                }
            }
        } else {
            preview = storedPreview;
            if (preview == null || preview.trim().isEmpty() || isDecryptPlaceholderText(preview)) {
                preview = ctx.getString(R.string.msg_reply_message);
            }
        }

        boolean hasThumb = bindReplyThumb(h, m, ref, kind, out);
        h.replyBlock.setPadding(dp(h, 12), dp(h, 5), dp(h, hasThumb ? 6 : 12), dp(h, 5));

        // Bubble max width minus bubble gutters and the card's own paddings.
        int textMax = Math.max(dp(h, 120), maxBubbleW - dp(h, hasThumb ? 90 : 48));
        if (h.replyAuthor != null) {
            h.replyAuthor.setMaxWidth(textMax);
            h.replyAuthor.setVisibility(View.VISIBLE);
            h.replyAuthor.setText(author);
        }
        if (h.replyPreview != null) {
            h.replyPreview.setMaxWidth(textMax);
            h.replyPreview.setMaxLines(2);
            h.replyPreview.setEllipsize(android.text.TextUtils.TruncateAt.END);
            if (preview == null || preview.trim().isEmpty()) {
                // Media without a caption: only author + square thumbnail.
                h.replyPreview.setVisibility(View.GONE);
                h.replyPreview.setText("");
            } else {
                h.replyPreview.setVisibility(View.VISIBLE);
                h.replyPreview.setText(formatPreview(preview));
            }
        }
        h.replyBlock.setOnClickListener(v -> {
            if (selectionMode) { toggleSelection(m); return; }
            if (actionListener != null && qTarget != null) actionListener.onReplyJump(qTarget);
        });
    }

    private static String replyLabel(Context ctx, ReplyQuote.Kind kind) {
        switch (kind) {
            case IMAGE: return ctx.getString(R.string.msg_reply_photo);
            case VIDEO: return ctx.getString(R.string.msg_reply_video);
            case STICKER: return ctx.getString(R.string.att_sticker);
            case VOICE: return ctx.getString(R.string.msg_reply_voice);
            case AUDIO: return ctx.getString(R.string.att_audio);
            case FILE: return ctx.getString(R.string.msg_reply_file);
            case DELETED: return ctx.getString(R.string.msg_deleted);
            default: return ctx.getString(R.string.msg_reply_media);
        }
    }

    /** Real caption text of a media message, rejecting synthetic display labels. */
    @Nullable
    private static String realReplyCaption(Msg ref, ReplyQuote.Kind kind) {
        if (ref == null || ref.text == null) return null;
        if (isDecryptPlaceholderText(ref.text)) return null;
        String plain = RichText.toPlain(ref.text).replace("\n", " ").trim();
        if (plain.isEmpty()) return null;
        if (kind == ReplyQuote.Kind.TEXT) return plain;
        String label = com.haligali.messenger.util.MediaStore.displayLabel(ref);
        if (plain.equals(label)) return null;
        if (plain.startsWith("📷") || plain.startsWith("🎬") || plain.startsWith("🎤")
                || plain.startsWith("🎵") || plain.startsWith("📎")) return null;
        return plain;
    }

    private boolean bindReplyThumb(H h, Msg owner, Msg ref, ReplyQuote.Kind kind, boolean out) {
        final RoundImageView thumb = h.replyThumb;
        if (thumb == null) return false;
        thumb.animate().cancel();
        thumb.setTag(null);
        thumb.setVisibility(View.GONE);
        thumb.setImageDrawable(null);
        thumb.clearColorFilter();
        thumb.setBackground(null);
        thumb.setPadding(0, 0, 0, 0);
        thumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
        thumb.setCornerRadiusPx(dp(h, 8));
        if (!ReplyQuote.hasSquare(kind) || ref == null) return false;
        Context ctx = h.itemView.getContext();
        thumb.setVisibility(View.VISIBLE);
        switch (kind) {
            case IMAGE:
            case STICKER: {
                boolean sticker = kind == ReplyQuote.Kind.STICKER;
                String src = mediaSource(ref);
                if (src != null && isLocalReadable(ctx, src)) {
                    String key = "reply:" + src;
                    thumb.setTag(key);
                    android.graphics.Bitmap cached = REPLY_IMG_CACHE.get(key);
                    if (cached != null && !cached.isRecycled()) {
                        applyReplyThumbBitmap(thumb, cached, sticker);
                    } else {
                        showReplyThumbIcon(h, thumb, R.drawable.ic_image, out);
                        loadReplyThumbAsync(h, owner, src, key, sticker, false);
                    }
                } else {
                    showReplyThumbIcon(h, thumb, R.drawable.ic_image, out);
                }
                return true;
            }
            case VIDEO: {
                Uri uri = resolveVideoUri(ctx, ref);
                if (uri != null) {
                    String key = "replyvideo:" + uri;
                    thumb.setTag(key);
                    android.graphics.Bitmap cached = REPLY_IMG_CACHE.get(key);
                    if (cached != null && !cached.isRecycled()) {
                        applyReplyThumbBitmap(thumb, cached, false);
                    } else {
                        showReplyThumbIcon(h, thumb, R.drawable.ic_video, out);
                        loadReplyThumbAsync(h, owner, uri.toString(), key, false, true);
                    }
                } else {
                    showReplyThumbIcon(h, thumb, R.drawable.ic_video, out);
                }
                return true;
            }
            case VOICE:
                showReplyThumbIcon(h, thumb, R.drawable.ic_mic, out);
                return true;
            case AUDIO:
                showReplyThumbIcon(h, thumb, R.drawable.ic_play, out);
                return true;
            case FILE:
                showReplyThumbIcon(h, thumb, R.drawable.ic_attach, out);
                return true;
            default:
                return false;
        }
    }

    private static void showReplyThumbIcon(H h, RoundImageView thumb, int iconRes, boolean out) {
        Context ctx = thumb.getContext();
        thumb.setImageResource(iconRes);
        thumb.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        thumb.setBackgroundResource(R.drawable.bg_reply_thumb_plate);
        int p = dp(h, 9);
        thumb.setPadding(p, p, p, p);
        thumb.setColorFilter(ContextCompat.getColor(ctx,
                out ? R.color.hg_bubble_out_text : R.color.hg_primary_text));
    }

    private static void applyReplyThumbBitmap(RoundImageView thumb, android.graphics.Bitmap bmp, boolean sticker) {
        thumb.setBackground(null);
        thumb.clearColorFilter();
        thumb.setPadding(0, 0, 0, 0);
        thumb.setScaleType(sticker ? ImageView.ScaleType.FIT_CENTER : ImageView.ScaleType.CENTER_CROP);
        thumb.setImageBitmap(bmp);
    }

    private void loadReplyThumbAsync(final H h, final Msg owner, final String src,
                                     final String cacheKey, final boolean sticker, final boolean video) {
        final Context app = h.itemView.getContext().getApplicationContext();
        new Thread(() -> {
            android.graphics.Bitmap bmp = null;
            try {
                if (video) {
                    android.media.MediaMetadataRetriever mmr = new android.media.MediaMetadataRetriever();
                    try {
                        mmr.setDataSource(app, Uri.parse(src));
                        bmp = mmr.getFrameAtTime(0,
                                android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
                    } finally {
                        try { mmr.release(); } catch (Exception e) {
                            android.util.Log.w("HydraReply", "video thumb release failed", e);
                        }
                    }
                } else {
                    bmp = decodeBitmapRespectExif(app, src, 160);
                }
            } catch (Exception e) {
                android.util.Log.w("HydraReply", "reply thumb decode failed", e);
                bmp = null;
            }
            final android.graphics.Bitmap out = bmp;
            if (out == null) return;
            h.itemView.post(() -> {
                if (h.currentMsg != owner || h.replyThumb == null) return;
                if (!cacheKey.equals(h.replyThumb.getTag())) return;
                REPLY_IMG_CACHE.put(cacheKey, out);
                applyReplyThumbBitmap(h.replyThumb, out, sticker);
            });
        }, "reply-thumb").start();
    }

    private void open(H h, Msg m) {
        // Tap on a video always opens the fullscreen player directly
        // (Telegram-style); the autoplay setting only gates inline play.
        openNow(h, m);
    }

    private void openVideoViewer(Context ctx, Uri uri, String path, Msg m) {
        Intent i = new Intent(ctx, VideoViewerActivity.class);
        if (uri != null) i.putExtra(VideoViewerActivity.EXTRA_URI, uri.toString());
        if (path != null) i.putExtra(VideoViewerActivity.EXTRA_PATH, path);
        if (m != null) {
            i.putExtra(VideoViewerActivity.EXTRA_PEER, m.peer);
            i.putExtra(VideoViewerActivity.EXTRA_MSG_ID, m.id);
        }
        if (!(ctx instanceof android.app.Activity)) i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        ctx.startActivity(i);
    }

    private void openNow(H h, Msg m) {
        try {
            if ("video".equals(m.mediaKind)) {
                Uri vuri = resolveVideoUri(h.itemView.getContext(), m);
                if (vuri != null) {
                    openVideoViewer(h.itemView.getContext(), vuri, resolvePath(m), m);
                    return;
                }
            }
            String path = resolvePath(m);
            if (path == null && m.mediaUrl != null && m.mediaKey != null) {
                downloadAndOpen(h, m);
                return;
            }
            Uri uri = null;
            if (path != null) {
                File f = new File(path);
                try {
                    uri = androidx.core.content.FileProvider.getUriForFile(h.itemView.getContext(),
                            h.itemView.getContext().getPackageName() + ".fileprovider", f);
                } catch (Throwable t) {
                    uri = Uri.fromFile(f);
                }
            } else if (m.imageUri != null) {
                uri = Uri.parse(m.imageUri);
            }
            if (uri == null) {
                android.widget.Toast.makeText(h.itemView.getContext(), R.string.download_failed, android.widget.Toast.LENGTH_SHORT).show();
                return;
            }
            Intent i = new Intent(Intent.ACTION_VIEW);
            String mime = m.mime != null ? m.mime : ("video".equals(m.mediaKind) ? "video/*" : "image/*");
            i.setDataAndType(uri, mime);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            h.itemView.getContext().startActivity(i);
        } catch (Throwable t) {
            // For APK/files with no viewer, fallback to share/save message.
            android.widget.Toast.makeText(h.itemView.getContext(), R.string.download_saved, android.widget.Toast.LENGTH_SHORT).show();
        }
    }

    private void downloadAndOpen(H h, Msg m) { downloadFile(h, m, true); }

    private void downloadFile(H h, Msg m, boolean openAfter) {
        final Context ctx = h.itemView.getContext();
        final View v = LayoutInflater.from(ctx).inflate(R.layout.dialog_download_progress, null, false);
        final TextView nameTv = v.findViewById(R.id.dlName);
        final TextView percentTv = v.findViewById(R.id.dlPercent);
        final TextView hintTv = v.findViewById(R.id.dlHint);
        final View bar = v.findViewById(R.id.dlBar);
        final TextView bgBtn = v.findViewById(R.id.dlBackground);
        final String name = (m.fileName != null && !m.fileName.isEmpty()) ? m.fileName : (m.mediaKind == null ? "file" : m.mediaKind);
        nameTv.setText(name);

        final androidx.appcompat.app.AlertDialog dlg = com.haligali.messenger.ui.modal.AppDialogs.builder(ctx)
                .setView(v)
                .setCancelable(false)
                .create();
        if (dlg.getWindow() != null) dlg.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
        View dlClose = v.findViewById(R.id.menuClose);
        if (dlClose != null) dlClose.setOnClickListener(x -> dlg.dismiss());
        final boolean[] backgrounded = {false};
        bgBtn.setOnClickListener(x -> {
            backgrounded[0] = true;
            dlg.dismiss();
            android.widget.Toast.makeText(ctx, R.string.download_bg_toast, android.widget.Toast.LENGTH_LONG).show();
        });
        dlg.show();

        // Animate track width after layout.
        bar.post(() -> {
            ViewGroup.LayoutParams lp = bar.getLayoutParams();
            lp.width = 0;
            bar.setLayoutParams(lp);
        });

        new Thread(() -> {
            try {
                File dir = com.haligali.messenger.util.DownloadStore.dir(ctx);
                final int[] last = {-1};
                File out = com.haligali.messenger.util.MediaStore.downloadDecryptedTo(ctx, m.mediaUrl, m.mediaKey, name, dir,
                        percent -> h.itemView.post(() -> {
                            if (percent == last[0]) return;
                            last[0] = percent;
                            percentTv.setText(percent + "%");
                            View track = (View) bar.getParent();
                            int full = track.getWidth();
                            if (full > 0) {
                                int target = (full * Math.max(0, Math.min(100, percent))) / 100;
                                ViewGroup.LayoutParams lp = bar.getLayoutParams();
                                if (lp.width != target) {
                                    android.animation.ValueAnimator va = android.animation.ValueAnimator.ofInt(lp.width, target);
                                    va.setDuration(180);
                                    va.addUpdateListener(a -> { lp.width = (int) a.getAnimatedValue(); bar.setLayoutParams(lp); });
                                    va.start();
                                }
                            }
                        }));
                com.haligali.messenger.util.DownloadStore.add(ctx, out.getName(), out.getAbsolutePath(), m.mime);
                m.mediaLocalPath = out.getAbsolutePath();
                h.itemView.post(() -> {
                    if (dlg.isShowing()) {
                        percentTv.setText("100%");
                        hintTv.setText(R.string.download_done);
                        View track = (View) bar.getParent();
                        ViewGroup.LayoutParams lp = bar.getLayoutParams();
                        lp.width = track.getWidth();
                        bar.setLayoutParams(lp);
                        dlg.dismiss();
                    }
                    android.widget.Toast.makeText(ctx, ctx.getString(R.string.download_saved_to, out.getName()), android.widget.Toast.LENGTH_LONG).show();
                    if (openAfter && !backgrounded[0]) {
                        try {
                            if ("video".equals(m.mediaKind)) {
                                openVideoViewer(ctx, Uri.fromFile(out), out.getAbsolutePath(), m);
                            } else {
                                Uri uri = androidx.core.content.FileProvider.getUriForFile(ctx, ctx.getPackageName() + ".fileprovider", out);
                                Intent i = new Intent(Intent.ACTION_VIEW);
                                String mime = m.mime != null ? m.mime : "*/*";
                                i.setDataAndType(uri, mime);
                                i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                                ctx.startActivity(Intent.createChooser(i, ctx.getString(R.string.open_file)));
                            }
                        } catch (Throwable ignored) {
                            // Saved is enough; file is in hg_download.
                        }
                    }
                });
            } catch (Throwable t) {
                com.haligali.messenger.util.DiagLog.e("DL", "download failed: " + t);
                h.itemView.post(() -> {
                    if (dlg.isShowing()) dlg.dismiss();
                    android.widget.Toast.makeText(ctx, R.string.download_failed, android.widget.Toast.LENGTH_SHORT).show();
                });
            }
        }, "hg-download").start();
    }

    /** Photo/video/filed media: "Скачать" (photo, file) or "Play" (video), left of the time. */
    private void bindPhotoAction(H h, Msg m) {
        // No download button on the bubble: tapping the photo itself opens
        // it, and the long-press menu carries Save for media.
        h.imageAction.setVisibility(View.GONE);
    }

    private void bindFileAction(H h, Msg m) {
        // No action button on the file row: tapping the row/name itself
        // downloads and opens (see openNow), long-press menu has Save.
        if (h.fileAction != null) h.fileAction.setVisibility(View.GONE);
    }

    /** Copy an already cached attachment into the user-visible downloads folder. */
    private void copyLocalToDownloads(H h, Msg m) {
        final Context ctx = h.itemView.getContext();
        try {
            String p = resolvePath(m);
            if (p == null) {
                android.widget.Toast.makeText(ctx, R.string.download_failed, android.widget.Toast.LENGTH_SHORT).show();
                return;
            }
            File src = new File(p);
            File dir = com.haligali.messenger.util.DownloadStore.dir(ctx);
            File out = new File(dir, src.getName());
            if (!out.equals(src) && (!out.exists() || out.length() != src.length())) {
                try (java.io.InputStream in = new java.io.FileInputStream(src);
                     java.io.OutputStream os = new java.io.FileOutputStream(out)) {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = in.read(buf)) >= 0) os.write(buf, 0, n);
                }
            }
            com.haligali.messenger.util.DownloadStore.add(ctx, out.getName(), out.getAbsolutePath(), m.mime);
            android.widget.Toast.makeText(ctx, ctx.getString(R.string.download_saved_to, out.getName()),
                    android.widget.Toast.LENGTH_LONG).show();
        } catch (Throwable t) {
            android.widget.Toast.makeText(ctx, R.string.download_failed, android.widget.Toast.LENGTH_SHORT).show();
        }
    }

    private void startVoice(H h, Msg m, String path) {
        VoicePlayer vp = VoicePlayer.get();
        vp.toggle(m.id, path, new VoicePlayer.Listener() {
            @Override public void onProgress(String id, int ms, int dur, boolean isPlaying) {
                if (!id.equals(m.id)) return;
                h.voicePlay.post(() -> {
                    h.voicePlay.setImageResource(isPlaying ? R.drawable.ic_pause : R.drawable.ic_play);
                    h.voiceWave.setPlayingAnim(isPlaying);
                    h.voiceWave.setProgress(dur > 0 ? (float) ms / dur : 0f);
                    setVoiceTime(h, ms, dur > 0 ? dur : (int) m.durationMs);
                    h.voiceSpeed.setText(speedLabel(VoicePlayer.get().speed()));
                });
            }
            @Override public void onDone(String id) {
                if (!id.equals(m.id)) return;
                h.voicePlay.post(() -> {
                    h.voicePlay.setImageResource(R.drawable.ic_play);
                    h.voiceWave.setPlayingAnim(false);
                    h.voiceWave.setProgress(0f);
                    setVoiceTime(h, 0, (int) m.durationMs);
                });
            }
            @Override public void onError(String id, String message) {
                if (id != null && !id.equals(m.id)) return;
                com.haligali.messenger.util.DiagLog.w("VOICE", "play failed id=" + id + ": " + message);
                h.voicePlay.post(() -> {
                    h.voicePlay.setImageResource(R.drawable.ic_play);
                    h.voiceWave.setPlayingAnim(false);
                    android.widget.Toast.makeText(h.itemView.getContext(),
                            R.string.audio_play_failed, android.widget.Toast.LENGTH_SHORT).show();
                });
            }
        });
        boolean now = vp.isPlaying(m.id);
        h.voicePlay.setImageResource(now ? R.drawable.ic_pause : R.drawable.ic_play);
        h.voiceWave.setPlayingAnim(now);
        markPlaying(now ? m.id : null);
    }

    /** Download a voice note that has no local file yet, then play it. */
    private void playVoiceAfterDownload(H h, Msg m) {
        final Context ctx = h.itemView.getContext();
        android.widget.Toast.makeText(ctx, R.string.download_in_progress, android.widget.Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            try {
                File dir = new File(ctx.getCacheDir(), "voice");
                String name = m.fileName != null && !m.fileName.isEmpty()
                        ? m.fileName : "voice_" + m.id + ".m4a";
                File out = com.haligali.messenger.util.MediaStore.downloadDecryptedTo(
                        ctx, m.mediaUrl, m.mediaKey, name, dir, null);
                m.mediaLocalPath = out.getAbsolutePath();
                com.haligali.messenger.data.ChatStore.updateMediaLocal(m.id, m.mediaLocalPath, m.imageUri);
                h.itemView.post(() -> startVoice(h, m, out.getAbsolutePath()));
            } catch (Throwable t) {
                com.haligali.messenger.util.DiagLog.e("VOICE", "download failed: " + t);
                h.itemView.post(() -> android.widget.Toast.makeText(ctx,
                        R.string.download_failed, android.widget.Toast.LENGTH_SHORT).show());
            }
        }, "hg-voice").start();
    }

    /** Noticeable breathing pulse for the playing voice bubble and selected rows. */
    private void startPulse(final H h) {
        stopPulse(h);
        android.animation.ValueAnimator animator =
                android.animation.ValueAnimator.ofFloat(0f, 1f);
        animator.setDuration(700);
        animator.setRepeatCount(android.animation.ValueAnimator.INFINITE);
        animator.setRepeatMode(android.animation.ValueAnimator.REVERSE);
        animator.setInterpolator(new android.view.animation.AccelerateDecelerateInterpolator());
        animator.addUpdateListener(a -> {
            float f = (float) a.getAnimatedValue();
            h.bubble.setAlpha(1f - 0.3f * f);
            float scale = 1f + 0.015f * f;
            h.bubble.setScaleX(scale);
            h.bubble.setScaleY(scale);
        });
        animator.start();
        h.pulseAnim = animator;
    }

    private void stopPulse(H h) {
        if (h.pulseAnim != null) {
            h.pulseAnim.cancel();
            h.pulseAnim = null;
        }
        h.bubble.setAlpha(1f);
        h.bubble.setScaleX(1f);
        h.bubble.setScaleY(1f);
    }

    /** Rebind only the rows whose playing state changed. */
    private void markPlaying(String id) {
        if (eq(playingId, id)) return;
        String old = playingId;
        playingId = id;
        int a = indexOfId(old);
        if (a >= 0) notifyItemChanged(a);
        int b = indexOfId(id);
        if (b >= 0 && b != a) notifyItemChanged(b);
    }

    /** Public wrapper so the media gallery resolves the same source as a bubble. */
    @NonNull public static String sourceFor(@NonNull Msg m) { return mediaSource(m); }

    /** Decode a small bitmap for gallery tiles (shares the bubble image cache). */
    @Nullable public static android.graphics.Bitmap loadThumb(@NonNull Context ctx, @Nullable String src, int maxPx) {
        if (src == null) return null;
        android.graphics.Bitmap cached = IMG_CACHE.get(src);
        if (cached != null && !cached.isRecycled()) return cached;
        android.graphics.Bitmap b = decodeBitmapRespectExif(ctx, src, maxPx);
        if (b != null) IMG_CACHE.put(src, b);
        return b;
    }

    private static String resolvePath(Msg m) {
        if (m.mediaLocalPath != null) {
            String p = m.mediaLocalPath;
            if (p.startsWith("file:")) {
                try { p = Uri.parse(p).getPath(); } catch (Throwable ignored) {}
            }
            if (p != null) {
                File f = new File(p);
                if (f.exists()) return f.getAbsolutePath();
            }
        }
        if (m.imageUri != null && m.imageUri.startsWith("file:")) {
            File f = new File(Uri.parse(m.imageUri).getPath());
            if (f.exists()) return f.getAbsolutePath();
        }
        if (m.imageUri != null && m.imageUri.startsWith("/")) {
            File f = new File(m.imageUri);
            if (f.exists()) return f.getAbsolutePath();
        }
        return null;
    }

    private static String formatMs(long ms) {
        long s = Math.max(0, ms / 1000);
        return (s / 60) + ":" + String.format(Locale.US, "%02d", s % 60);
    }

    private static String speedLabel(float s) {
        if (s == 1.5f) return "1.5\u00d7";
        if (s == 2f) return "2\u00d7";
        return "1\u00d7";
    }

    /** True when the message at pos+dir belongs to the same burst (same sender, 5 min). */
    private boolean groupedWith(List<Msg> list, int pos, int dir) {
        int other = pos + dir;
        if (other < 0 || other >= list.size()) return false;
        Msg m = list.get(pos), o = list.get(other);
        if (m == null || o == null) return false;
        if (m.outgoing != o.outgoing) return false;
        if (!eq(m.peer, o.peer)) return false;
        if (Math.abs(m.timestamp - o.timestamp) > 5 * 60 * 1000L) return false;
        return sameDay(m.timestamp, o.timestamp);
    }

    private boolean sameDay(long a, long b) {
        java.util.Calendar ca = java.util.Calendar.getInstance();
        ca.setTimeInMillis(a);
        java.util.Calendar cb = java.util.Calendar.getInstance();
        cb.setTimeInMillis(b);
        return ca.get(java.util.Calendar.YEAR) == cb.get(java.util.Calendar.YEAR)
                && ca.get(java.util.Calendar.DAY_OF_YEAR) == cb.get(java.util.Calendar.DAY_OF_YEAR);
    }

    private String formatDay(Context ctx, long ts) {
        java.util.Calendar now = java.util.Calendar.getInstance();
        java.util.Calendar c = java.util.Calendar.getInstance();
        c.setTimeInMillis(ts);
        if (now.get(java.util.Calendar.YEAR) == c.get(java.util.Calendar.YEAR)
                && now.get(java.util.Calendar.DAY_OF_YEAR) == c.get(java.util.Calendar.DAY_OF_YEAR)) {
            return com.haligali.messenger.util.Str.get(R.string.msg_today);
        }
        java.util.Calendar y = java.util.Calendar.getInstance();
        y.add(java.util.Calendar.DAY_OF_YEAR, -1);
        if (y.get(java.util.Calendar.YEAR) == c.get(java.util.Calendar.YEAR)
                && y.get(java.util.Calendar.DAY_OF_YEAR) == c.get(java.util.Calendar.DAY_OF_YEAR)) {
            return com.haligali.messenger.util.Str.get(R.string.msg_yesterday);
        }
        return dayFmt.format(new Date(ts));
    }

    static class H extends RecyclerView.ViewHolder {
        Msg currentMsg;
        final LinearLayout bubble, fileRow;
        final android.view.ViewGroup voiceRow;
        final android.widget.FrameLayout imageWrap, progressWrap;
        final ImageView image;
        final ImageButton voicePlay, voiceShare;
        final WaveformView voiceWave;
        final TextView voiceDuration, voiceSpeed, fileName, body, meta, imageMeta, progressText, dateSeparator, unreadSeparator, replyPreview, replyAuthor, signature;
        final View retryAction; // 10.2.2: компактный значок повтора
        final TextView voiceTitle;
        final ImageView imageAction, fileAction;
        final TextView videoBadge;
        final android.view.TextureView inlineVideo;
        android.media.MediaPlayer inlinePlayer;
        android.net.Uri pendingVideoUri;
        boolean inlinePrepared;
        boolean textureListenerSet;
        final View likeHeart;
        final View articleLikeHeart;
        final android.widget.LinearLayout linkPreview, albumContainer, pollContainer, buttonsContainer, btnRow;
        final android.widget.LinearLayout articleCard;
        final android.widget.LinearLayout articleButtons;
        final android.widget.LinearLayout reactionsRow, articleReactionsRow, mediaReactionsRow;
        final TextView articleSource, articleTitle, articleBody, articleMore, articleMeta;
        final ImageView articleSourceAvatar;
        final android.widget.ImageView articleSourceTelegramBadge;
        final ImageButton metaForward, imageMetaForward, articleMetaForward;
        final ImageView linkImage;
        final View entityRow;
        final TextView entityAvatar, entityTitle, entityDesc;
        final ImageView entityPhoto;
        final TextView linkTitle, linkDesc, linkDomain;
        final View linkTextBlock, spacePrivatePreview;
        final ImageView spacePrivateImage;
        final LinkPreviewViewHolder linkPreviewHolder;
        final BotPreviewViewHolder botPreviewHolder;
        final SpacePreviewViewHolder spacePreviewHolder;
        final android.widget.LinearLayout replyBlock;
        final RoundImageView replyThumb;
        final View authorRow;
        final android.widget.ImageView authorAvatar;
        final TextView authorName;
        final android.widget.ImageView authorTelegramBadge;
        final View metaRow, imageMetaBar;
        String metaFlashId;
        int metaFlashStatus = Integer.MIN_VALUE;
        // Last reaction state seen by this holder, so a newly added reaction
        // can pop in like Discord/Telegram instead of just appearing.
        String reactSeenMsg;
        String reactSeenMine = "";
        final View commentActionRow, commentDivider, articleCommentActionRow, articleCommentDivider;
        final TextView commentActionText, articleCommentActionText;
        final ImageView selectCheck;
        final ImageView lockIcon;
        final ImageView articleLock;
        final ImageView articleImage;
        android.animation.ValueAnimator pulseAnim;
        android.view.View.OnTouchListener likeTouchListener;
        android.view.View.OnTouchListener articleTouchListener;
        android.view.View.OnTouchListener photoTouchListener;
        android.view.View.OnTouchListener articlePhotoTouchListener;
        Runnable articlePressRunnable;
        long articlePressToken;
        boolean articlePressActive;
        float articlePressX;
        float articlePressY;
        long articleDownAt;
        int articleLastAction;
        H(View v) {
            super(v);
            bubble = v.findViewById(R.id.bubble);
            imageWrap = v.findViewById(R.id.imageWrap);
            progressWrap = v.findViewById(R.id.progressWrap);
            progressText = v.findViewById(R.id.progressText);
            image = v.findViewById(R.id.image);
            inlineVideo = v.findViewById(R.id.inlineVideo);
            videoBadge = v.findViewById(R.id.videoBadge);
            voiceRow = v.findViewById(R.id.voiceRow);
            btnRow = (android.widget.LinearLayout) v.findViewById(R.id.btnRow);
            voicePlay = v.findViewById(R.id.voicePlay);
            voiceWave = v.findViewById(R.id.voiceWave);
        voiceShare = v.findViewById(R.id.voiceShare);
            voiceDuration = v.findViewById(R.id.voiceDuration);
            voiceTitle = v.findViewById(R.id.voiceTitle);
            voiceSpeed = v.findViewById(R.id.voiceSpeed);
            fileRow = v.findViewById(R.id.fileRow);
            fileName = v.findViewById(R.id.fileName);
            body = v.findViewById(R.id.body);
            meta = v.findViewById(R.id.meta);
            retryAction = v.findViewById(R.id.retryAction);
            signature = v.findViewById(R.id.signature);
            imageMeta = v.findViewById(R.id.imageMeta);
            imageAction = v.findViewById(R.id.imageAction);
            fileAction = v.findViewById(R.id.fileAction);
            dateSeparator = v.findViewById(R.id.dateSeparator);
            unreadSeparator = v.findViewById(R.id.unreadSeparator);
            replyBlock = v.findViewById(R.id.replyBlock);
            replyThumb = v.findViewById(R.id.replyThumb);
            authorRow = v.findViewById(R.id.authorRow);
            authorAvatar = v.findViewById(R.id.authorAvatar);
            authorName = v.findViewById(R.id.authorName);
            authorTelegramBadge = v.findViewById(R.id.authorTelegramBadge);
            replyPreview = v.findViewById(R.id.replyPreview);
            replyAuthor = v.findViewById(R.id.replyAuthor);
            likeHeart = v.findViewById(R.id.likeHeart);
            articleLikeHeart = v.findViewById(R.id.articleLikeHeart);
            linkPreview = v.findViewById(R.id.linkPreview);
            albumContainer = v.findViewById(R.id.albumContainer);
            pollContainer = v.findViewById(R.id.pollContainer);
            buttonsContainer = v.findViewById(R.id.buttonsContainer);
            linkTitle = v.findViewById(R.id.linkTitle);
            linkDesc = v.findViewById(R.id.linkDesc);
            linkDomain = v.findViewById(R.id.linkDomain);
            linkTextBlock = v.findViewById(R.id.linkTextBlock);
            spacePrivatePreview = v.findViewById(R.id.spacePrivatePreview);
            spacePrivateImage = v.findViewById(R.id.spacePrivateImage);
            linkImage = v.findViewById(R.id.linkImage);
            linkPreviewHolder = new LinkPreviewViewHolder(v, LINK_PREVIEW_LISTENER);
            botPreviewHolder = new BotPreviewViewHolder(v);
            spacePreviewHolder = new SpacePreviewViewHolder(v, SPACE_PREVIEW_LISTENER);
            entityRow = v.findViewById(R.id.entityRow);
            entityAvatar = v.findViewById(R.id.entityAvatar);
            entityPhoto = v.findViewById(R.id.entityPhoto);
            entityTitle = v.findViewById(R.id.entityTitle);
            entityDesc = v.findViewById(R.id.entityDesc);
            selectCheck = v.findViewById(R.id.selectCheck);
            lockIcon = v.findViewById(R.id.lockIcon);
            articleLock = v.findViewById(R.id.articleLock);
            articleImage = v.findViewById(R.id.articleImage);
            articleCard = v.findViewById(R.id.articleCard);
            articleButtons = v.findViewById(R.id.articleButtons);
            articleSource = v.findViewById(R.id.articleSource);
            articleSourceAvatar = v.findViewById(R.id.articleSourceAvatar);
            articleSourceTelegramBadge = v.findViewById(R.id.articleSourceTelegramBadge);
            articleTitle = v.findViewById(R.id.articleTitle);
            articleBody = v.findViewById(R.id.articleBody);
            articleMore = v.findViewById(R.id.articleMore);
            articleMeta = v.findViewById(R.id.articleMeta);
            reactionsRow = v.findViewById(R.id.reactionsRow);
            articleReactionsRow = v.findViewById(R.id.articleReactionsRow);
            mediaReactionsRow = v.findViewById(R.id.mediaReactionsRow);
            metaForward = v.findViewById(R.id.metaForward);
            metaRow = v.findViewById(R.id.metaRow);
            imageMetaBar = v.findViewById(R.id.imageMetaBar);
            imageMetaForward = v.findViewById(R.id.imageMetaForward);
            articleMetaForward = v.findViewById(R.id.articleMetaForward);
            commentActionRow = v.findViewById(R.id.commentActionRow);
            commentDivider = v.findViewById(R.id.commentDivider);
            commentActionText = v.findViewById(R.id.commentActionText);
            articleCommentActionRow = v.findViewById(R.id.articleCommentActionRow);
            articleCommentDivider = v.findViewById(R.id.articleCommentDivider);
            articleCommentActionText = v.findViewById(R.id.articleCommentActionText);
        }
    }

    private static int dp(H h, int v) { return (int) (v * h.itemView.getResources().getDisplayMetrics().density); }

    // Stable per-author letter-avatar colors: muted mid-tones spaced around
    // the hue circle (~10 distinct tones, Telegram-like) so a white bold
    // initial stays legible on every entry; yellow is skipped for contrast.
    private static final int[] AUTHOR_AVATAR_PALETTE = {
            0xFFC05C5C, 0xFFB97A45, 0xFF7D9B4E, 0xFF4F9A6A, 0xFF419A8A,
            0xFF4E8FB8, 0xFF5B7FC7, 0xFF7A6FC0, 0xFF9A5FB8, 0xFFC05B8A,
    };

    /**
     * Author header inside a group/comment bubble: the sender's round photo
     * (static or animated GIF, fallback letter) and clickable name. Shown for
     * other people's messages in groups and for all comments; a tap opens the
     * profile, a long press behaves like anywhere else.
     */
    private void bindAuthorHeader(H h, Msg m, int pos) {
        if (h.authorRow == null || m == null) return;
        Context ctx = h.itemView.getContext();
        String domain = null;
        try {
            String own = com.haligali.messenger.XmppManager.get(ctx).ownBareJid();
            if (own != null && own.contains("@")) domain = own.substring(own.indexOf('@') + 1);
        } catch (Throwable ignored) {}
        // Telegram bridge supplies the real sender name in hg-author; show it
        // verbatim instead of treating it as a local JID / @nick.
        boolean bridgeAuthor = com.haligali.messenger.data.ChatStore.isBridgePeer(m.peer)
                && m.author != null && !m.author.trim().isEmpty();
        String authorJid = bridgeAuthor ? m.author.trim() : authorJidOf(m, domain);
        // В личных чатах и каналах свои сообщения не подписываем ником:
        // строка автора нужна только для чужих в группах и в комментариях.
        if (m.outgoing && !commentsMode) return;
        if (groupMode && !commentsMode) {
            // Group chat: header only attributes OTHER people's messages, and
            // only at the head of a same-sender burst (Telegram pattern).
            if (m.outgoing) return;
            if (authorJid == null || authorJid.isEmpty()) return;
            if (pos > 0 && pos <= items.size()
                    && groupedWith(items, pos, -1)) {
                Msg prev = items.get(pos - 1);
                String prevJid = null;
                if (prev != null) {
                    prevJid = (com.haligali.messenger.data.ChatStore.isBridgePeer(prev.peer)
                            && prev.author != null && !prev.author.trim().isEmpty())
                            ? prev.author.trim() : authorJidOf(prev, domain);
                }
                if (authorJid.equalsIgnoreCase(prevJid == null ? "" : prevJid)) return;
            }
        }
        if ((authorJid == null || authorJid.isEmpty()) && m.outgoing) {
            // Locally sent comments carry no author; fall back to our own JID.
            try { authorJid = com.haligali.messenger.XmppManager.get(ctx).ownBareJid(); }
            catch (Throwable ignored) {}
        }
        if (authorJid == null || authorJid.isEmpty()) return;
        String at = com.haligali.messenger.util.Usernames.atName(authorJid);
        String name = bridgeAuthor
                ? m.author.trim()
                : (at.isEmpty() ? com.haligali.messenger.XmppManager.displayName(authorJid) : at);
        if (h.authorName != null) {
            h.authorName.setText(name);
            int nameColor = m.outgoing ? R.color.white : R.color.text_primary;
            if (!m.outgoing && !bridgeAuthor) {
                String role = authorRoles.get(authorJid.toLowerCase(java.util.Locale.ROOT));
                if ("owner".equals(role)) nameColor = R.color.role_owner_text;
                else if ("admin".equals(role)) nameColor = R.color.hg_primary_text;
                else if ("moderator".equals(role)) nameColor = R.color.hg_tag_chat_text;
            }
            h.authorName.setTextColor(ContextCompat.getColor(ctx, nameColor));
            if (h.authorName.getLayoutParams() instanceof ViewGroup.MarginLayoutParams) {
                ViewGroup.MarginLayoutParams mlp =
                        (ViewGroup.MarginLayoutParams) h.authorName.getLayoutParams();
                // Author names sit next to the sender avatar.
                mlp.setMarginStart(0);
                h.authorName.setLayoutParams(mlp);
            }
        }
        if (h.authorAvatar != null) {
            h.authorAvatar.setOutlineProvider(new android.view.ViewOutlineProvider() {
                @Override public void getOutline(android.view.View view, android.graphics.Outline outline) {
                    outline.setOval(0, 0, view.getWidth(), view.getHeight());
                }
            });
            h.authorAvatar.setClipToOutline(true);
            boolean bound = false;
            boolean ownAuthor = false;
            try {
                String own = com.haligali.messenger.XmppManager.get(ctx).ownBareJid();
                ownAuthor = own != null && own.equalsIgnoreCase(authorJid);
            } catch (Throwable t) {
                com.haligali.messenger.util.DiagLog.w("AVATAR", "own jid check failed: " + t);
            }
            if (ownAuthor) {
                try {
                    byte[] gif = com.haligali.messenger.util.ProfilePhoto.loadGifBytes(ctx);
                    if (gif != null) {
                        h.authorAvatar.setImageDrawable(new com.haligali.messenger.util.GifDrawable(gif));
                        bound = true;
                    } else {
                        android.graphics.Bitmap ownBmp = com.haligali.messenger.util.ProfilePhoto.load(ctx);
                        if (ownBmp != null) {
                            h.authorAvatar.setImageBitmap(ownBmp);
                            bound = true;
                        }
                    }
                } catch (Throwable t) {
                    com.haligali.messenger.util.DiagLog.w("AVATAR", "own author avatar failed: " + t);
                }
            }
            if (!bound) {
                try { bound = com.haligali.messenger.util.AvatarStore.setImage(h.authorAvatar, ctx, authorJid); }
                catch (Throwable t) {
                    com.haligali.messenger.util.DiagLog.w("AVATAR", "author cache bind failed: " + t);
                }
            }
            if (!bound) {
                try {
                    h.authorAvatar.setImageBitmap(com.haligali.messenger.util.AvatarStore
                            .loadOrInitial(ctx, authorJid, name));
                } catch (Throwable t) {
                    com.haligali.messenger.util.DiagLog.w("AVATAR", "author initial fallback failed: " + t);
                }
            }
            // Fill the cache for group members we have never opened a chat with.
            if (!ownAuthor && authorJid.contains("@")
                    && !com.haligali.messenger.util.AvatarStore.has(ctx, authorJid)
                    && avatarFetchRequested.add(authorJid)) {
                try { com.haligali.messenger.XmppManager.get(ctx).fetchAvatar(authorJid); }
                catch (Throwable t) {
                    com.haligali.messenger.util.DiagLog.w("AVATAR", "author avatar fetch failed: " + t);
                }
            }
        }
        h.authorRow.setPadding(dp(h, 8), dp(h, 10), dp(h, 12), dp(h, 4));
        try {
            android.util.TypedValue tv = new android.util.TypedValue();
            if (ctx.getTheme().resolveAttribute(
                    android.R.attr.selectableItemBackgroundBorderless, tv, true)) {
                android.graphics.drawable.Drawable fg = ctx.getDrawable(tv.resourceId);
                if (fg != null) h.authorRow.setForeground(fg);
            }
        } catch (Throwable ignored) {}
        final String profileJid = authorJid;
        final String profileTitle = name;
        h.authorRow.setOnClickListener(v -> {
            if (selectionMode) { toggleSelection(m); return; }
            if (bridgeAuthor) return;
            openAuthorProfile(ctx, profileJid, profileTitle);
        });
        h.authorRow.setOnLongClickListener(v -> {
            // Article menu is manual-timer only (see the actions listener).
            if (com.haligali.messenger.util.Article.isArticle(m.text)) return true;
            if (suppressSpuriousLongPress()) return true;
            com.haligali.messenger.util.UiHaptics.longPress(v);
            if (selectionMode) { toggleSelection(m); return true; }
            if (actionListener == null) return true;
            pulseId = m.id;
            int ap = h.getBindingAdapterPosition();
            if (ap != RecyclerView.NO_POSITION) notifyItemChanged(ap);
            if (m.outgoing && m.status < 0 && m.status != Msg.STATUS_QUEUED) actionListener.onRetry(m);
            else actionListener.onMessageAction(m, v);
            return true;
        });
        h.authorRow.setVisibility(View.VISIBLE);
    }

    private boolean isWallSourcePeer(String peer) {
        return peer != null
                && (com.haligali.messenger.data.ChatStore.isChannel(peer)
                || com.haligali.messenger.data.ChatStore.isBridgePeer(peer));
    }

    private String resolveWallSourceName(Context ctx, String peer) {
        if (ctx == null) return "";
        String name = null;
        try { name = com.haligali.messenger.data.ChatStore.titleFor(peer); } catch (Exception ignored) {}
        if (name == null || name.trim().isEmpty()) {
            try { name = com.haligali.messenger.XmppManager.displayName(peer); } catch (Exception ignored) {}
        }
        if (name == null) name = "";
        name = name.trim();
        // Junk detection.
        boolean junk = name.isEmpty();
        String lower = name.toLowerCase(java.util.Locale.ROOT);
        if (lower.equals("telegram")) junk = true;
        // localpart extraction
        String localpart = peer == null ? "" : peer.trim();
        int slash = localpart.indexOf('/');
        if (slash >= 0) localpart = localpart.substring(0, slash);
        int at = localpart.indexOf('@');
        String local = at >= 0 ? localpart.substring(0, at) : localpart;
        String localLower = local.toLowerCase(java.util.Locale.ROOT);
        if (name.equals(localpart) || name.equalsIgnoreCase(local)) junk = true;
        if (localLower.startsWith("hydra-tg-") || localLower.startsWith("hydra-mx-")
                || localLower.startsWith("hydra-wa-")) junk = true;
        if (name.equalsIgnoreCase(localLower)) junk = true;
        if (junk) {
            return ctx.getString(R.string.wall_source_channel_fallback);
        }
        return name;
    }

    private String wallSourceLabel(Context ctx, String peer, String name) {
        if (ctx == null) return name == null ? "" : name;
        if (com.haligali.messenger.data.ChatStore.isBridgePeer(peer)) {
            String safe = (name == null || name.trim().isEmpty()) ? ctx.getString(R.string.wall_source_channel_fallback) : name.trim();
            return safe + " (" + ctx.getString(R.string.wall_source_telegram) + ")";
        }
        return name == null ? "" : name;
    }

    private void bindWallSourceAvatar(ImageView iv, Context ctx, String peer, String name) {
        if (iv == null || ctx == null || peer == null) return;
        try {
            if (!com.haligali.messenger.util.AvatarStore.setImage(iv, ctx, peer)) {
                iv.setImageBitmap(com.haligali.messenger.util.AvatarStore.loadOrInitial(ctx, peer, name));
            }
        } catch (Throwable t) {
            try { iv.setImageBitmap(com.haligali.messenger.util.AvatarStore.loadOrInitial(ctx, peer, name)); }
            catch (Exception ignored) {}
        }
        // Fetch if missing
        try {
            if (!com.haligali.messenger.util.AvatarStore.has(ctx, peer)
                    && avatarFetchRequested.add(peer)) {
                try {
                    if (com.haligali.messenger.data.ChatStore.isChannel(peer)
                            || com.haligali.messenger.data.ChatStore.isBridgePeer(peer)) {
                        com.haligali.messenger.XmppManager.get(ctx).fetchRoomAvatar(peer);
                    } else {
                        com.haligali.messenger.XmppManager.get(ctx).fetchAvatar(peer);
                    }
                } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {}
    }

    private void bindWallSourceHeader(H h, Msg m) {
        if (h == null || m == null) return;
        if (!wallMode || commentsMode) return;
        if (m.deletedForAll) return;
        if (!isWallSourcePeer(m.peer)) return;
        Context ctx = h.itemView.getContext();
        String name = resolveWallSourceName(ctx, m.peer);
        boolean bridge = com.haligali.messenger.data.ChatStore.isBridgePeer(m.peer);
        String label = wallSourceLabel(ctx, m.peer, name);
        if (h.authorRow != null) {
            h.authorRow.setVisibility(View.VISIBLE);
            int pad = dp(h, 14);
            h.authorRow.setPadding(pad, dp(h, 12), pad, dp(h, 8));
            h.authorRow.setOnClickListener(v -> {
                if (selectionMode) { toggleSelection(m); return; }
                // no-op / no profile open for bridge source
            });
        }
        if (h.authorName != null) {
            h.authorName.setText(label);
            h.authorName.setMaxLines(1);
            h.authorName.setEllipsize(android.text.TextUtils.TruncateAt.END);
            h.authorName.setTextColor(ContextCompat.getColor(ctx, R.color.hg_primary_text));
        }
        if (h.authorAvatar != null) {
            h.authorAvatar.setOutlineProvider(new android.view.ViewOutlineProvider() {
                @Override public void getOutline(android.view.View view, android.graphics.Outline outline) {
                    outline.setOval(0, 0, view.getWidth(), view.getHeight());
                }
            });
            h.authorAvatar.setClipToOutline(true);
            try { bindWallSourceAvatar(h.authorAvatar, ctx, m.peer, name); }
            catch (Exception ignored) {}
            h.authorAvatar.setVisibility(View.VISIBLE);
        }
        if (h.authorTelegramBadge != null) {
            h.authorTelegramBadge.setVisibility(bridge ? View.VISIBLE : View.GONE);
        }
    }

    private void openAuthorProfile(Context ctx, String jid, String title) {
        if (ctx == null || jid == null || jid.isEmpty()) return;
        try {
            Intent i;
            if (com.haligali.messenger.util.Usernames.isBot(jid)) {
                i = new Intent(ctx, BotProfileActivity.class);
                i.putExtra(BotProfileActivity.EXTRA_JID, jid);
            } else {
                i = new Intent(ctx, ProfileActivity.class);
                i.putExtra(ProfileActivity.EXTRA_JID, jid);
                i.putExtra(ProfileActivity.EXTRA_TITLE, title);
            }
            if (!(ctx instanceof android.app.Activity)) {
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            }
            ctx.startActivity(i);
        } catch (Throwable ignored) {}
    }

    private static String authorJidOf(Msg m, String domain) {
        if (m == null || m.author == null || m.author.trim().isEmpty()) return null;
        String a = m.author.trim();
        if (a.contains("@")) {
            int slash = a.indexOf('/');
            return slash >= 0 ? a.substring(0, slash) : a;
        }
        // Bare occupant nick (= username localpart in Hydra rooms): qualify
        // with our own domain instead of assuming "localhost".
        String d = (domain == null || domain.isEmpty()) ? "localhost" : domain;
        return a + "@" + d;
    }

    /** Telegram-style comment row under a channel post/article, when enabled. */
    private void bindCommentAction(H h, Msg m, View row, TextView text, View divider) {
        if (row == null) return;
        Context ctx = h.itemView.getContext();
        boolean show = !commentsMode && m != null && !m.deletedForAll
                && com.haligali.messenger.data.ChatStore.isChannel(m.peer)
                && com.haligali.messenger.util.ChannelSettings.commentsMayShow(ctx, m.peer);
        row.setVisibility(show ? View.VISIBLE : View.GONE);
        if (divider != null) divider.setVisibility(show ? View.VISIBLE : View.GONE);
        if (!show) {
            row.setOnClickListener(null);
            return;
        }
        int count = com.haligali.messenger.data.ChatStore.commentCount(m.peer, m.id);
        if (text != null) text.setText(commentLabel(ctx, count));
        row.setOnClickListener(v -> {
            if (selectionMode) { toggleSelection(m); return; }
            if (actionListener != null) actionListener.onComment(m);
        });
    }

    private static String commentLabel(Context ctx, int count) {
        if (count <= 0) return ctx.getString(R.string.channel_comment_action);
        int mod10 = count % 10;
        int mod100 = count % 100;
        if (mod10 == 1 && mod100 != 11) return ctx.getString(R.string.channel_comment_count_one, count);
        if (mod10 >= 2 && mod10 <= 4 && (mod100 < 12 || mod100 > 14)) {
            return ctx.getString(R.string.channel_comment_count_few, count);
        }
        return ctx.getString(R.string.channel_comment_count_many, count);
    }

    /** Emoji reaction chips under a message: "emoji xN", own reaction highlighted. */
    private void bindReactions(H h, Msg m, android.widget.LinearLayout row) {
        if (row == null) return;
        // Detect the transition "no reaction → my reaction" for this message on
        // the same holder. A fresh holder (scroll/recycle) never pops.
        String curMineReaction = m.myReaction == null ? "" : m.myReaction;
        boolean reactJustAdded = m.id != null && m.id.equals(h.reactSeenMsg)
                && !curMineReaction.isEmpty() && !curMineReaction.equals(h.reactSeenMine);
        h.reactSeenMsg = m.id;
        h.reactSeenMine = curMineReaction;
        row.removeAllViews();
        java.util.LinkedHashMap<String, Integer> counts =
                com.haligali.messenger.data.ChatStore.reactionCountsOf(m);
        if ("voice".equals(m.mediaKind)) {
            com.haligali.messenger.util.DiagLog.i("REACT",
                    "voice reactions id=" + m.id + " counts=" + counts.size()
                            + " my=" + (m.myReaction == null ? "" : m.myReaction));
        }
        boolean mediaRow = row == h.mediaReactionsRow;
        if (counts.isEmpty()) {
            if (wallMode && m != null && !m.deletedForAll) {
                // Muted non-interactive placeholder so empty reactions are visible
                // on the Wall without implying a tappable chip.
                Context ctx2 = h.itemView.getContext();
                TextView chip = new TextView(ctx2);
                chip.setText(ctx2.getString(R.string.wall_reactions_empty));
                chip.setTextSize(12f);
                chip.setTextColor(ContextCompat.getColor(ctx2, R.color.hg_text_3));
                chip.setPadding(dp(h, 6), dp(h, 2), dp(h, 6), dp(h, 2));
                chip.setClickable(false);
                android.widget.LinearLayout.LayoutParams lp = new android.widget.LinearLayout.LayoutParams(
                        android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                        android.widget.LinearLayout.LayoutParams.WRAP_CONTENT);
                lp.gravity = Gravity.END;
                chip.setLayoutParams(lp);
                row.removeAllViews();
                row.addView(chip);
                try {
                    android.view.ViewGroup.LayoutParams rlp = row.getLayoutParams();
                    if (rlp instanceof android.widget.LinearLayout.LayoutParams) {
                        ((android.widget.LinearLayout.LayoutParams) rlp).gravity = Gravity.END;
                        row.setLayoutParams(rlp);
                    }
                } catch (Exception ignored) {}
                row.setVisibility(View.VISIBLE);
                return;
            }
            row.setVisibility(View.GONE);
            return;
        }
        // Time plate and duration pill always stay in the bottom-right corner,
        // also for a recycled holder that once showed chips over the media.
        try {
            if (h.videoBadge != null && h.videoBadge.getLayoutParams() instanceof android.widget.FrameLayout.LayoutParams) {
                android.widget.FrameLayout.LayoutParams blp = (android.widget.FrameLayout.LayoutParams) h.videoBadge.getLayoutParams();
                blp.gravity = Gravity.BOTTOM | Gravity.END;
                h.videoBadge.setLayoutParams(blp);
            }
            View metab = h.itemView.findViewById(R.id.imageMetaBar);
            if (metab != null && metab.getLayoutParams() instanceof android.widget.FrameLayout.LayoutParams) {
                android.widget.FrameLayout.LayoutParams mlp2 = (android.widget.FrameLayout.LayoutParams) metab.getLayoutParams();
                mlp2.gravity = Gravity.BOTTOM | Gravity.END;
                metab.setLayoutParams(mlp2);
            }
            if (mediaRow) {
                android.view.ViewGroup.LayoutParams rowLp = row.getLayoutParams();
                if (rowLp instanceof android.widget.FrameLayout.LayoutParams) {
                    ((android.widget.FrameLayout.LayoutParams) rowLp).gravity = Gravity.BOTTOM | Gravity.START;
                    row.setLayoutParams(rowLp);
                }
            }
        } catch (Throwable ignored) {}
        row.setVisibility(View.VISIBLE);
        try {
            android.view.ViewGroup.LayoutParams rlp = row.getLayoutParams();
            if (rlp instanceof android.widget.LinearLayout.LayoutParams) {
                // Telegram model: reactions hug the bottom-right — inside the
                // bubble, or overlaying the media — for every direction.
                ((android.widget.LinearLayout.LayoutParams) rlp).gravity = Gravity.END;
                row.setLayoutParams(rlp);
            }
        } catch (Throwable ignored) {}
        Context ctx = h.itemView.getContext();
        String mine = m.myReaction == null ? "" : m.myReaction;
        for (java.util.Map.Entry<String, Integer> e : counts.entrySet()) {
            final String emoji = e.getKey();
            TextView chip = new TextView(ctx);
            chip.setText(emoji + " " + e.getValue());
            chip.setTextSize(13f);
            chip.setPadding(dp(h, 6), dp(h, 2), dp(h, 6), dp(h, 2));
            boolean own = emoji.equals(mine);
            chip.setBackgroundResource(own ? R.drawable.bg_reaction_chip_on : R.drawable.bg_reaction_chip);
            chip.setTextColor(own ? ContextCompat.getColor(ctx, R.color.hg_on_primary)
                    : ContextCompat.getColor(ctx, R.color.hg_text));
            android.widget.LinearLayout.LayoutParams lp = new android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.setMarginEnd(dp(h, 6));
            chip.setLayoutParams(lp);
            chip.setOnClickListener(v -> {
                if (selectionMode) { toggleSelection(m); return; }
                String cur = m.myReaction == null ? "" : m.myReaction;
                com.haligali.messenger.XmppManager.get(ctx).setMyReaction(
                        m.peer, m.id, emoji.equals(cur) ? "" : emoji);
                refreshLike(m);
            });
            row.addView(chip);
            if (own && reactJustAdded) {
                // Spring pop for the reaction I just picked: small → full size
                // with a soft overshoot so the chip feels tactile.
                chip.setScaleX(0.55f);
                chip.setScaleY(0.55f);
                chip.setAlpha(0f);
                chip.animate().scaleX(1f).scaleY(1f).alpha(1f)
                        .setDuration(280)
                        .setInterpolator(new android.view.animation.OvershootInterpolator(2.4f))
                        .start();
            }
        }
    }

    private void setMeta(H h, TextView tv, String time, Msg m) {
        Context ctx = h.itemView.getContext();
        // Отслеживаем рост статуса (отправлено → доставлено → прочитано), чтобы
        // коротко «подпрыгнуть» галочками, как в Telegram.
        boolean statusUp = false;
        if (m.outgoing && m.id != null) {
            if (m.id.equals(h.metaFlashId) && h.metaFlashStatus >= 0
                    && h.metaFlashStatus <= 2 && m.status > h.metaFlashStatus && m.status <= 2) {
                statusUp = true;
            }
            h.metaFlashId = m.id;
            h.metaFlashStatus = m.status;
        } else {
            h.metaFlashId = null;
            h.metaFlashStatus = Integer.MIN_VALUE;
        }
        // Three different surfaces can carry the meta line: the outgoing bubble (now a
        // light green plate), the incoming bubble, and the dark scrim over a photo.
        // The photo scrim is dark in both themes, so it keeps its own light-on-dark
        // tones instead of following the bubble ones.
        boolean onImage = tv.getId() == R.id.imageMeta;
        String marks = "";
        int color = ContextCompat.getColor(ctx, R.color.hg_text_3);
        // Checkmarks are a property of outgoing messages only: incoming
        // messages keep status 0 and must never show a "sent" tick.
        if (m.outgoing) {
            if (m.status == Msg.STATUS_QUEUED) { // waiting for a connection
            marks = " \uD83D\uDD53";
            color = ContextCompat.getColor(ctx, onImage ? R.color.hg_on_media_dim
                    : (m.outgoing ? R.color.hg_tick_on_primary_dim : R.color.hg_text_3));
        } else if (m.status >= 2) { // read
            marks = " ✓✓";
            color = ContextCompat.getColor(ctx, onImage ? R.color.hg_on_media_read
                    : (m.outgoing ? R.color.hg_tick_read_on_primary : R.color.hg_tick_read));
        } else if (m.status == 1) { // delivered
            marks = " ✓✓";
            color = ContextCompat.getColor(ctx, onImage ? R.color.hg_on_media_dim
                    : (m.outgoing ? R.color.hg_tick_on_primary_dim : R.color.hg_text_3));
        } else if (m.status < 0 && m.status != Msg.STATUS_QUEUED) { // failed
            marks = "  !";
            color = ContextCompat.getColor(ctx, onImage ? R.color.hg_on_media_error
                    : (m.outgoing ? R.color.hg_tick_error_on_primary : R.color.hg_danger));
        } else { // sent
            marks = " ✓";
            color = ContextCompat.getColor(ctx, onImage ? R.color.hg_on_media_dim
                    : (m.outgoing ? R.color.hg_tick_on_primary_dim : R.color.hg_text_3));
        }
        }
        String shown = time + (m.edited ? " • " + ctx.getString(R.string.msg_edited) : "") + marks;
        int reposts = com.haligali.messenger.data.ChatStore.repostCountOf(m);
        int views = com.haligali.messenger.util.ViewStore.count(ctx.getApplicationContext(), m.id);
        int replies = com.haligali.messenger.data.ChatStore.replyCount(m.peer, m.id);
        if (wallMode) {
            // Always show compact counters with real zero state on the Wall.
            shown += "  \u2197 " + reposts;
            shown += "  \uD83D\uDC41 " + views;
            shown += "  \uD83D\uDCAC " + replies;
        } else {
            if (reposts > 0) shown += "  \u2197 " + reposts;
            if (views > 0) shown += "  \uD83D\uDC41 " + views;
            if (replies > 0) shown += "  \uD83D\uDCAC " + replies;
        }
        tv.setOnClickListener(replies > 0 && actionListener != null
                ? v -> actionListener.onThreadOpen(m) : null);
        tv.setClickable(replies > 0);
        SpannableString ss = new SpannableString(shown);
        ss.setSpan(new ForegroundColorSpan(color), time.length(), ss.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        tv.setText(ss);
        if (statusUp) {
            tv.setScaleX(0.72f);
            tv.setScaleY(0.72f);
            tv.animate().scaleX(1f).scaleY(1f).setDuration(240)
                    .setInterpolator(new android.view.animation.OvershootInterpolator()).start();
        }
        ImageButton qbForward = null;
        int tid = tv.getId();
        if (tid == R.id.meta) { qbForward = h.metaForward; }
        else if (tid == R.id.articleMeta) { qbForward = h.articleMetaForward; }
        else if (tid == R.id.imageMeta) { qbForward = h.imageMetaForward; }
        if (qbForward != null) {
            final Msg qm = m;
            qbForward.setOnClickListener(v -> {
                if (selectionMode) { toggleSelection(qm); return; }
                if (actionListener != null) actionListener.onQuickForward(qm);
            });
        }
    }
}
