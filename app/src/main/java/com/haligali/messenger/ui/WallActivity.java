package com.haligali.messenger.ui;

import android.app.Dialog;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.os.Bundle;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.haligali.messenger.R;
import com.haligali.messenger.XmppManager;
import com.haligali.messenger.data.ChatStore;
import com.haligali.messenger.model.Conversation;
import com.haligali.messenger.model.Msg;
import com.haligali.messenger.util.Article;
import com.haligali.messenger.util.ChannelSettings;
import com.haligali.messenger.util.BridgeState;
import com.haligali.messenger.util.WallPrefs;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * <b>Стена</b> — one reading feed with posts from every channel the user follows.
 *
 * It reuses the chat message adapter and its article card, so a post looks the
 * same on the wall and inside its channel. There is no composer: the wall is a
 * reading screen. Tapping a post opens the channel on that exact post.
 */
public class WallActivity extends BaseActivity implements XmppManager.XmppListener {

    private static final int MAX_POSTS = 300;
    private final android.os.Handler ui = new android.os.Handler(android.os.Looper.getMainLooper());

    private RecyclerView list;
    private View empty;
    private MessageAdapter adapter;
    private LinearLayoutManager layoutManager;
    private MessageActionSheet activeWallMenu;
    /** Reactive store subscription (2.2.3); closed in onPause/onStop. */
    private AutoCloseable storeObserver;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ChatStore.init(this);
        setContentView(R.layout.activity_wall);

        list = findViewById(R.id.wallList);
        empty = findViewById(R.id.wallEmpty);
        layoutManager = new LinearLayoutManager(this);
        // Chronological feed, like a channel: oldest at the top, newest at the
        // bottom. Short walls start at the top together with the catalog link.
        layoutManager.setStackFromEnd(false);
        list.setLayoutManager(layoutManager);
        list.setItemAnimator(null);
        // Breathing room between wall posts (articles especially): a clear
        // gap before every item except the first.
        list.addItemDecoration(new androidx.recyclerview.widget.RecyclerView.ItemDecoration() {
            @Override public void getItemOffsets(android.graphics.Rect outRect, View view,
                                                 androidx.recyclerview.widget.RecyclerView parent,
                                                 androidx.recyclerview.widget.RecyclerView.State state) {
                int pos = parent.getChildAdapterPosition(view);
                float d = getResources().getDisplayMetrics().density;
                outRect.top = Math.round((pos <= 0 ? 8 : 16) * d);
                outRect.bottom = Math.round(4 * d);
            }
        });

        adapter = new MessageAdapter();
        adapter.setWallMode(true);
        adapter.setOpenListener(this::openPost);
        adapter.setActionListener(new MessageAdapter.ActionListener() {
            @Override public void onRetry(com.haligali.messenger.model.Msg msg) {}
            @Override public void onMessageAction(com.haligali.messenger.model.Msg msg, android.view.View anchor) { showMessageActions(msg); }
            @Override public void onReplyJump(String replyToId) {}
            @Override public void onLike(com.haligali.messenger.model.Msg msg, android.view.View anchor) { onQuickLike(msg, anchor); }
            @Override public void onQuickForward(com.haligali.messenger.model.Msg msg) { showForwardPicker(msg); }
            @Override public void onComment(com.haligali.messenger.model.Msg msg) { openComments(msg); }
        });
        // The catalog entry lives in the header, so the feed itself is just
        // the chronological wall list.
        list.setAdapter(adapter);

        android.view.View scrollDown = findViewById(R.id.wallScrollDown);
        if (scrollDown != null) {
            scrollDown.setOnClickListener(v -> {
                RecyclerView.Adapter<?> current = list.getAdapter();
                if (current != null && current.getItemCount() > 0)
                    list.smoothScrollToPosition(current.getItemCount() - 1);
            });
        }
        list.addOnScrollListener(new androidx.recyclerview.widget.RecyclerView.OnScrollListener() {
            @Override public void onScrolled(androidx.recyclerview.widget.RecyclerView rv, int dx, int dy) {
                if (scrollDown == null) return;
                scrollDown.setVisibility(rv.canScrollVertically(1) ? android.view.View.VISIBLE : android.view.View.GONE);
            }

            @Override public void onScrollStateChanged(androidx.recyclerview.widget.RecyclerView rv, int state) {
                // Persist the reading position as soon as the user stops
                // scrolling, so it survives the process being killed.
                if (state == androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_IDLE) captureAnchor();
            }
        });

        findViewById(R.id.back).setOnClickListener(v -> BottomIsland.finishWithTransition(this));
        View gear = findViewById(R.id.wallSettings);
        if (gear != null) gear.setOnClickListener(v ->
                startActivity(new Intent(this, WallSettingsActivity.class)));
        View catalogLink = findViewById(R.id.wallCatalogLink);
        if (catalogLink != null) catalogLink.setOnClickListener(v ->
                startActivity(new Intent(this, ChannelCatalogActivity.class)));
        View catalog = findViewById(R.id.wallOpenCatalog);
        if (catalog != null) catalog.setOnClickListener(v ->
                startActivity(new Intent(this, ChannelCatalogActivity.class)));

        // The shared bottom island stays on screen while the wall scrolls and
        // keeps the same fill/elevation as on every other tab.
        BottomIsland.attach(this, BottomIsland.TAB_WALL);

        // Transparent overlay header: content scrolls underneath; the feed is
        // padded by the real header and bottom-island heights (incl. safe insets).
        View wallHeader = findViewById(R.id.wallHeader);
        if (wallHeader != null) {
            androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(wallHeader, (v, insets) -> {
                androidx.core.graphics.Insets status = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.statusBars());
                v.setPadding(v.getPaddingStart(), status.top + dp(8), v.getPaddingEnd(), v.getPaddingBottom());
                refreshWallFeedPadding();
                v.post(this::refreshWallFeedPadding);
                return insets;
            });
            wallHeader.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, orr, ob) -> refreshWallFeedPadding());
            androidx.core.view.ViewCompat.requestApplyInsets(wallHeader);
        }
        View island = findViewById(R.id.islandRoot);
        if (island != null) island.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, orr, ob) -> refreshWallFeedPadding());
        refreshWallFeedPadding();
    }

    @Override protected void onStart() {
        super.onStart();
        try { XmppManager.get(this).addListener(this); } catch (Throwable ignored) {}
        try {
            closeStoreObserver();
            storeObserver = com.haligali.messenger.data.ChatStoreFlows.observe(this::onStoreChanged);
        } catch (Throwable ignored) {}
    }

    @Override protected void onStop() {
        try { XmppManager.get(this).removeListener(this); } catch (Throwable ignored) {}
        closeStoreObserver();
        super.onStop();
    }

    public void onStoreChanged() { ui.post(this::refresh); }

    @Override protected void onResume() {
        super.onResume();
        refresh();
        refreshBridgeStateAsync();
        syncWallArchives();
        // Long-press in the fullscreen video viewer returns here with the menu.
        String[] pendingMenu = MessageAdapter.consumePendingMenu();
        if (pendingMenu != null) {
            com.haligali.messenger.model.Msg pendingMsg =
                    com.haligali.messenger.data.ChatStore.getMessage(pendingMenu[0], pendingMenu[1]);
            if (pendingMsg != null && list != null) list.post(() -> showMessageActions(pendingMsg));
        }
        BottomIsland.updateBadges(this);
        restoreAnchor();
    }

    @Override protected void onPause() {
        super.onPause();
        captureAnchor();
        try { MessageAdapter.clearPendingMenu(); } catch (Throwable ignored) {}
    }

    /** Check the panel bridge status in the background, then refresh the feed. */
    private void refreshBridgeStateAsync() {
        final boolean before = BridgeState.isConnected(this);
        new Thread(() -> {
            boolean now = BridgeState.refresh(this);
            ui.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                refresh();
                if (now && !before) syncWallArchives();
            });
        }, "wall-bridge-state").start();
    }

    private boolean wallBridgeActive() {
        return WallPrefs.bridgeEnabled(this) && BridgeState.isConnected(this);
    }

    /** Put the list back where the reader left it, or on the newest post when
     *  the previous visit ended at the tail. First ever visit lands on the
     *  newest post too, the same way opening a channel shows the last message. */
    private void restoreAnchor() {
        if (adapter == null || list == null) return;
        final int count = adapter.getItemCount();
        if (count <= 0) return;
        final String id = WallPrefs.anchorId(this);
        final int savedIndex = WallPrefs.anchorIndex(this);
        final int offset = WallPrefs.anchorOffset(this);
        final boolean atBottom = WallPrefs.anchorAtBottom(this);
        list.post(() -> {
            LinearLayoutManager lm = list.getLayoutManager() instanceof LinearLayoutManager
                    ? (LinearLayoutManager) list.getLayoutManager() : null;
            if (lm == null) return;
            int pos;
            if (atBottom || id == null) {
                pos = adapter.getItemCount() - 1;
            } else {
                pos = adapter.indexOfId(id);
                // The anchored post may have been deleted or hidden meanwhile;
                // fall back to its old index instead of jumping to the top.
                if (pos < 0 && savedIndex >= 0) pos = Math.min(savedIndex, adapter.getItemCount() - 1);
            }
            if (pos < 0) pos = 0;
            lm.scrollToPositionWithOffset(pos, atBottom ? 0 : offset);
            com.haligali.messenger.util.DiagLog.i("WALL", "restore anchor atBottom=" + atBottom
                    + " id=" + id + " index=" + savedIndex + " offset=" + offset
                    + " -> pos=" + pos + " count=" + adapter.getItemCount());
        });
    }

    /** Remember the first visible post and its offset. */
    private void captureAnchor() {
        if (adapter == null || list == null) return;
        LinearLayoutManager lm = list.getLayoutManager() instanceof LinearLayoutManager
                ? (LinearLayoutManager) list.getLayoutManager() : null;
        if (lm == null) return;
        int pos = lm.findFirstVisibleItemPosition();
        if (pos == RecyclerView.NO_POSITION) return;
        com.haligali.messenger.model.Msg m = adapter.getItem(pos);
        android.view.View v = lm.findViewByPosition(pos);
        int offset = (v == null) ? 0 : v.getTop() - list.getPaddingTop();
        boolean atBottom = !list.canScrollVertically(1);
        WallPrefs.setAnchor(this, m == null ? null : m.id, pos, offset, atBottom);
        com.haligali.messenger.util.DiagLog.i("WALL", "capture anchor id=" + (m == null ? null : m.id)
                + " index=" + pos + " offset=" + offset + " atBottom=" + atBottom
                + " count=" + adapter.getItemCount());
    }

    // Live updates: a new channel post lands on the wall without reopening it.
    @Override public void onConnected(String ownBareJid) {}
    @Override public void onDisconnected(String reason) {}
    @Override public void onKeyUpdate(String peer) {}
    @Override public void onError(String message) {}
    @Override public void onMessage(Msg msg) {
        if (msg == null || msg.peer == null) return;
        // Wall shows channels, their discussion threads, and — when the
        // separate bridge feed is enabled and the bridge is connected —
        // imported Telegram rooms.
        boolean bridgePost = ChatStore.isBridgePeer(msg.peer) && wallBridgeActive();
        if (!bridgePost && ChatStore.typeOf(msg.peer) != com.haligali.messenger.model.ChatType.CHANNEL
                && !ChannelSettings.isDiscussionJid(msg.peer)) return;
        runOnUiThread(() -> {
            // Follow the tail only when the reader is already there; someone
            // reading older posts must not be yanked down by a new post.
            boolean follow = !list.canScrollVertically(1);
            refresh();
            if (follow && adapter.getItemCount() > 0) {
                list.post(() -> list.scrollToPosition(adapter.getItemCount() - 1));
            }
        });
    }

    private void openComments(Msg msg) {
        if (msg == null || msg.peer == null || msg.id == null) return;
        if (!ChannelSettings.commentsMayShow(this, msg.peer)) {
            android.widget.Toast.makeText(this, R.string.channel_comments_disabled, android.widget.Toast.LENGTH_SHORT).show();
            return;
        }
        String body = Article.isArticle(msg.text)
                ? Article.title(msg.text)
                : RichText.toPlain(msg.text == null ? "" : msg.text);
        String preview = XmppManager.displayName(msg.peer) + "\u241F" + body;
        startActivity(ChannelCommentsActivity.intentFor(this, msg, preview));
    }

    // ------------------------------------------------------------ feed

    /**
     * Pull the room archive for every channel the wall shows. Channel posts
     * live in the room's own MUC archive, so a wall on a fresh install (or one
     * whose local messages were cleared) stayed empty even though the server
     * had every post. Throttled per room inside syncArchiveForRoom.
     */
    private void syncWallArchives() {
        new Thread(() -> {
            try {
                com.haligali.messenger.XmppManager xmpp = com.haligali.messenger.XmppManager.get(this);
                boolean bridgeOn = wallBridgeActive();
                for (Conversation c : ChatStore.conversations()) {
                    if (c == null || c.peer == null) continue;
                    boolean bridge = ChatStore.isBridgePeer(c.peer);
                    if (bridge) {
                        if (!bridgeOn) continue;
                    } else if (ChatStore.typeOf(c.peer) != com.haligali.messenger.model.ChatType.CHANNEL) {
                        continue;
                    }
                    try { xmpp.syncArchiveForRoom(c.peer); } catch (Throwable ignored) {}
                }
            } catch (Throwable ignored) {}
        }, "wall-archive-sync").start();
    }

    private void refresh() {
        if (adapter == null) return;
        Set<String> hidden = WallPrefs.hiddenChannels(this);
        Set<String> hiddenBridge = WallPrefs.hiddenBridgeChannels(this);
        boolean onlyArticles = WallPrefs.onlyArticles(this);
        boolean bridgeOn = wallBridgeActive();

        List<Msg> posts = new ArrayList<>();
        for (Conversation c : ChatStore.conversations()) {
            if (c == null || c.peer == null) continue;
            boolean bridge = ChatStore.isBridgePeer(c.peer);
            if (bridge) {
                if (!bridgeOn || hiddenBridge.contains(c.peer)) continue;
            } else {
                // Wall shows ONLY channels (type == CHANNEL), not groups, private chats, or bots.
                if (ChatStore.typeOf(c.peer) != com.haligali.messenger.model.ChatType.CHANNEL) continue;
                if (hidden.contains(c.peer)) continue;
            }
            List<Msg> msgs = ChatStore.messagesFor(c.peer);
            if (msgs == null) continue;
            for (Msg m : msgs) {
                if (m == null || m.deletedForAll) continue;
                if (onlyArticles && !Article.isArticle(m.text)) continue;
                posts.add(m);
            }
        }
        // Always chronological: oldest at the top, newest at the bottom, just
        // like a channel feed. Ties keep their channel/thread order.
        posts.sort((a, b) -> Long.compare(a.timestamp, b.timestamp));
        // Keep the newest slice when trimming: the old code cut subList(0, n)
        // and dropped the latest posts from a long wall.
        if (posts.size() > MAX_POSTS) {
            posts = new ArrayList<>(posts.subList(posts.size() - MAX_POSTS, posts.size()));
        }

        adapter.setItems(posts);
        if (layoutManager != null) layoutManager.setStackFromEnd(posts.size() > 3);
        boolean noPosts = posts.isEmpty();
        empty.setVisibility(noPosts ? View.VISIBLE : View.GONE);
        list.setVisibility(noPosts ? View.GONE : View.VISIBLE);
    }

    private void onQuickLike(com.haligali.messenger.model.Msg msg, android.view.View anchor) {
        if (msg == null || msg.id == null) return;
        String quick = com.haligali.messenger.util.ReactionPrefs.getQuickReaction(this);
        String cur = msg.myReaction == null ? "" : msg.myReaction;
        String neu = quick.equals(cur) ? "" : quick;
        boolean liked = !neu.isEmpty();
        try { com.haligali.messenger.XmppManager.get(this).setMyReaction(msg.peer, msg.id, neu); }
        catch (Throwable t) { msg.liked = liked; }
        if (adapter != null) adapter.refreshLike(msg);
        if (liked && "\u2764\uFE0F".equals(quick)) {
            try { new HeartBurstView(this, 0, 0); } catch (Throwable ignored) {}
            try {
                android.view.View root = findViewById(android.R.id.content);
                if (root instanceof android.view.ViewGroup) {
                    android.view.ViewGroup vg = (android.view.ViewGroup) root;
                    int[] rootLoc = new int[2];
                    vg.getLocationInWindow(rootLoc);
                    float cx = vg.getWidth() / 2f;
                    float cy = vg.getHeight() * 0.55f;
                    if (anchor != null && anchor.getWidth() > 0) {
                        int[] aLoc = new int[2];
                        anchor.getLocationInWindow(aLoc);
                        cx = aLoc[0] - rootLoc[0] + anchor.getWidth() / 2f;
                        cy = aLoc[1] - rootLoc[1] + anchor.getHeight() / 2f;
                    }
                    HeartBurstView burst = new HeartBurstView(this, cx, cy);
                    vg.addView(burst, new android.view.ViewGroup.LayoutParams(
                            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                            android.view.ViewGroup.LayoutParams.MATCH_PARENT));
                }
            } catch (Throwable ignored) {}
        }
        if (liked) {
            try { com.haligali.messenger.util.UiHaptics.longPress(anchor != null ? anchor : list); } catch (Throwable ignored) {}
        }
    }

    private void showMessageActions(final com.haligali.messenger.model.Msg msg) {
        if (msg == null) return;
        MessageActionSheet sheet = MessageActionSheet.create(this, msg,
                emoji -> {
                    try {
                        String cur = msg.myReaction == null ? "" : msg.myReaction;
                        com.haligali.messenger.XmppManager.get(this).setMyReaction(msg.peer, msg.id,
                                emoji.equals(cur) ? "" : emoji);
                        if (adapter != null) adapter.refreshLike(msg);
                    } catch (Throwable ignored) {}
                },
                actionId -> {
                    if (actionId == R.id.actionCopy) shareMessage(msg);
                    else if (actionId == R.id.actionForward) showForwardPicker(msg);
                });
        if (sheet == null) return;
        View menu = sheet.getView();

        // The wall menu is deliberately minimal: reactions, share, forward.
        // Everything else stays hidden so the sheet does not offer actions
        // that make no sense for a feed post.
        int[] hideIds = {R.id.actionEdit, R.id.actionReply, R.id.actionPin,
                R.id.actionFavorite, R.id.actionSelect, R.id.actionJumpFirst,
                R.id.actionDelete};
        for (int id : hideIds) {
            View row = menu.findViewById(id);
            if (row != null) row.setVisibility(View.GONE);
        }

        View copy = menu.findViewById(R.id.actionCopy);
        if (copy instanceof android.view.ViewGroup) {
            // The copy row becomes Share on the wall.
            android.view.ViewGroup row = (android.view.ViewGroup) copy;
            for (int i = 0; i < row.getChildCount(); i++) {
                View child = row.getChildAt(i);
                if (child instanceof android.widget.ImageView) {
                    ((android.widget.ImageView) child).setImageResource(R.drawable.ic_share);
                } else if (child instanceof android.widget.TextView) {
                    ((android.widget.TextView) child).setText(R.string.msg_share);
                }
            }
        }
        if (activeWallMenu != null) activeWallMenu.dismiss();
        activeWallMenu = sheet;
        com.haligali.messenger.util.DiagLog.i("MENU", "wall bottom sheet id=" + msg.id);
        sheet.show();
    }

    private void shareMessage(com.haligali.messenger.model.Msg msg) {
        try {
            android.content.Intent intent = new android.content.Intent(android.content.Intent.ACTION_SEND);
            String local = msg.mediaLocalPath;
            if (local != null && local.startsWith("/")) {
                java.io.File f = new java.io.File(local);
                if (f.exists()) {
                    android.net.Uri uri = androidx.core.content.FileProvider.getUriForFile(
                            this, getPackageName() + ".fileprovider", f);
                    intent.setType(msg.mime != null && !msg.mime.isEmpty() ? msg.mime : "*/*");
                    intent.putExtra(android.content.Intent.EXTRA_STREAM, uri);
                    intent.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
                }
            }
            if (intent.getType() == null) {
                intent.setType("text/plain");
                String clip = msg.text == null ? "" : msg.text;
                if (com.haligali.messenger.util.Article.isArticle(clip)) {
                    clip = com.haligali.messenger.util.Article.title(clip) + "\n\n"
                            + com.haligali.messenger.ui.RichText.toPlain(
                                    com.haligali.messenger.util.Article.body(clip));
                } else {
                    clip = com.haligali.messenger.ui.RichText.toPlain(clip);
                }
                intent.putExtra(android.content.Intent.EXTRA_TEXT, clip);
            }
            startActivity(android.content.Intent.createChooser(intent, getString(R.string.msg_share)));
        } catch (Throwable ignored) {}
    }

    private void showForwardPicker(com.haligali.messenger.model.Msg msg) {
        startActivity(ForwardPickerActivity.intent(this, msg, msg.peer));
    }
    private void forwardMessageTo(com.haligali.messenger.model.Msg msg, String toPeer) {
        new Thread(() -> {
            try {
                com.haligali.messenger.XmppManager.get(this).sendChannelMessage(toPeer, msg.text == null ? "" : msg.text);
                com.haligali.messenger.XmppManager.get(this).recordRepost(msg.peer, msg.id, toPeer);
            } catch (Throwable ignored) {}
            runOnUiThread(() -> android.widget.Toast.makeText(this, R.string.msg_forwarded, android.widget.Toast.LENGTH_SHORT).show());
        }, "forward-msg").start();
    }

    private int menuWidth() {
        int screenW = getResources().getDisplayMetrics().widthPixels;
        return Math.max(dp(240), Math.min(dp(280), screenW - dp(48)));
    }

    /** Open the channel itself and jump to this post. */
    private void openPost(Msg m) {
        if (m == null || m.peer == null) return;
        Intent i = new Intent(this, ChatKitChatActivity.class);
        i.putExtra(ChatKitChatActivity.EXTRA_PEER, m.peer);
        i.putExtra(ChatKitChatActivity.EXTRA_TITLE, XmppManager.displayName(m.peer));
        if (m.id != null) i.putExtra(ChatKitChatActivity.EXTRA_FOCUS_ID, m.id);
        startActivity(i);
    }

    /**
     * Feed is full-edge-to-edge: top padding matches the transparent overlay
     * header (status inset + controls), bottom padding matches the glass bottom
     * island so the last post can scroll fully above it while content passes
     * underneath both panels.
     */
    private void refreshWallFeedPadding() {
        if (list == null) return;
        View header = findViewById(R.id.wallHeader);
        int top = getResources().getDimensionPixelSize(R.dimen.hg_chat_header_height);
        if (header != null && header.getHeight() > 0) top = header.getHeight();
        View island = findViewById(R.id.islandRoot);
        int islandH = dp(76);
        if (island != null && island.getHeight() > 0) islandH = island.getHeight();
        int bottom = islandH + dp(12);
        list.setPadding(list.getPaddingStart(), top, list.getPaddingEnd(), bottom);
        // Same as the chat list: posts must not be drawn under the header.
        list.setClipToPadding(true);
        View scrollDown = findViewById(R.id.wallScrollDown);
        if (scrollDown != null) {
            android.view.ViewGroup.LayoutParams lp = scrollDown.getLayoutParams();
            if (lp instanceof android.view.ViewGroup.MarginLayoutParams
                    && ((android.view.ViewGroup.MarginLayoutParams) lp).bottomMargin != bottom) {
                ((android.view.ViewGroup.MarginLayoutParams) lp).bottomMargin = bottom;
                scrollDown.setLayoutParams(lp);
            }
        }
    }

    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density);
    }

    private void closeStoreObserver() {
        if (storeObserver != null) {
            try { storeObserver.close(); } catch (Throwable ignored) {}
            storeObserver = null;
        }
    }
}
