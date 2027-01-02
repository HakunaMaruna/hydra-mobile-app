package com.haligali.messenger.ui;

import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.LayoutInflater;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.AccelerateInterpolator;
import android.view.animation.DecelerateInterpolator;
import android.widget.ArrayAdapter;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import com.haligali.messenger.R;
import com.haligali.messenger.XmppManager;
import com.haligali.messenger.data.ChatStore;
import com.haligali.messenger.data.ShopSampleData;
import com.haligali.messenger.model.Conversation;
import com.haligali.messenger.util.CommunityStore;

import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import com.haligali.messenger.util.Str;

public class ChatsActivity extends BaseActivity implements XmppManager.XmppListener {

    private ListView list;
    private View empty;
    private TextView me;
    private ConversationAdapter adapter;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final SimpleDateFormat timeFmt = new SimpleDateFormat("HH:mm", Locale.getDefault());
    private final SimpleDateFormat dayFmt = new SimpleDateFormat("d MMM", Locale.getDefault());
    private final SimpleDateFormat shortDateFmt = new SimpleDateFormat("dd.MM.yy", Locale.getDefault());
    private String searchQuery = "";
    /** Debounces search re-renders so typing doesn't block the UI thread on every keystroke. */
    private final Runnable refreshSearch = this::refresh;
    /** Active folder tab: null = "All chats", FoldersStore.ARCHIVE_ID = archive, else a folder id. */
    private String activeFolderId = null;
    /** Throttles folder sync requests while navigating back and forth. */
    private long lastFoldersSyncAt = 0L;
    // Horizontal swipe on chat rows: left = archive/unarchive, right = mark as read.
    // Thresholds mirror Telegram's gesture feel: a clear drag or a quick fling commits,
    // a short drag snaps back. Only swipeContent moves; the action background stays put.
    private static final float SWIPE_COMMIT_FRACTION = 0.28f;
    private static final float SWIPE_MAX_FRACTION = 0.85f;
    private static final int SWIPE_FLING_DP = 650;
    private float swipeStartX, swipeStartY;
    private int swipeDownPos = ListView.INVALID_POSITION;
    private View swipeRow;
    private View swipeContent;
    private boolean swiping;
    private boolean swipeLeft;
    private boolean swipeThresholdHaptic;
    private float swipeThresholdPx;
    private float swipeMaxDx;
    private VelocityTracker swipeVelocity;
    private long swipeFinishedAt;
    /** Signature of the rendered list, so presence/typing ticks don't rebuild it. */
    private String renderedSignature = null;
    /** Set of folder pills currently on screen — chip entrance plays only when it changes. */
    private String folderTabsSignature = null;
    /** Folder-tab motion timings: short, decelerating, in line with the list cross-fade. */
    private static final int CHIP_ENTER_MS = 180;
    private static final int CHIP_STAGGER_MS = 24;
    private static final int CHIP_STAGGER_MAX = 5;
    private static final float CHIP_ENTER_SCALE = 0.9f;
    /** List cross-fade on tab switch: fade + a 12dp slide-in. */
    private static final int LIST_SWITCH_MS = 180;
    private static final int LIST_SLIDE_DP = 12;
    /** Signature of the pending-invites strip. */
    private String renderedInvites = null;
    /** Cached channel/group audience sizes for chat rows (-1 = attempted, unknown). */
    private final java.util.Map<String, Integer> memberCounts =
            new java.util.concurrent.ConcurrentHashMap<>();
    private volatile boolean memberCountsFetching;
    /** Reactive store subscription (2.2.3); closed in onPause/onStop. */
    private AutoCloseable storeObserver;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        com.haligali.messenger.data.ChatStore.init(this);
        setContentView(R.layout.activity_chats);
        setupChatsTopBar();

        // Keep the XMPP connection alive in the background so notifications
        // actually arrive when the app is not in the foreground.
        try {
            androidx.core.content.ContextCompat.startForegroundService(this,
                    new Intent(this, com.haligali.messenger.service.XmppForegroundService.class));
        } catch (Throwable ignored) {}

        list = findViewById(R.id.list);
        empty = findViewById(R.id.empty);
        // Empty state offers an action instead of a dead text line.
        if (empty != null) {
            ImageView emptyIcon = empty.findViewById(R.id.emptyStateIcon);
            TextView emptyTitle = empty.findViewById(R.id.emptyStateTitle);
            TextView emptySubtitle = empty.findViewById(R.id.emptyStateSubtitle);
            TextView emptyAction = empty.findViewById(R.id.emptyStateAction);
            if (emptyIcon != null) emptyIcon.setImageResource(R.drawable.ic_chats);
            if (emptyTitle != null) emptyTitle.setText(R.string.no_chats);
            if (emptySubtitle != null) {
                emptySubtitle.setText(R.string.chats_empty_subtitle);
                emptySubtitle.setVisibility(View.VISIBLE);
            }
            if (emptyAction != null) {
                emptyAction.setText(R.string.chats_empty_action);
                emptyAction.setVisibility(View.VISIBLE);
            }
            empty.setOnClickListener(v -> {
                View compose = findViewById(R.id.newChat);
                if (compose != null) showNewChatMenu(compose);
            });
        }
        me = null; // the "Вы alice / E2E" row was removed from the header

        // Список в нормальном вертикальном потоке под шапкой/виджетами/фильтрами.
        // Верхний блок получает системный инсет статус-бара, а динамический нижний
        // отступ под остров/навигацию выставляет BottomIsland.
        final View topOverlay = findViewById(R.id.chatsTopOverlay);
        if (topOverlay != null) {
            final int baseTop = topOverlay.getPaddingTop();
            androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(topOverlay, (v, insets) -> {
                // На окнах с fitsSystemWindows=true (текущая тема, targetSdk 34)
                // системные инсеты уже применены декорацией; не добавляем их второй раз.
                if (v.getRootView() != null && v.getRootView().getFitsSystemWindows()) {
                    return insets;
                }
                androidx.core.graphics.Insets bars = insets.getInsets(
                        androidx.core.view.WindowInsetsCompat.Type.statusBars()
                                | androidx.core.view.WindowInsetsCompat.Type.displayCutout());
                int padTop = baseTop + bars.top;
                if (v.getPaddingTop() != padTop) {
                    v.setPaddingRelative(v.getPaddingStart(), padTop, v.getPaddingEnd(), v.getPaddingBottom());
                }
                return insets;
            });
            androidx.core.view.ViewCompat.requestApplyInsets(topOverlay);
        }

        // RoomStatusStore нужен для индикаторов удалённой/забаненной комнаты (10.1.2/10.1.3).
        com.haligali.messenger.data.RoomStatusStore.init(getApplicationContext());
        adapter = new ConversationAdapter(this);
        list.setAdapter(adapter);
        // Android 13+ needs an explicit runtime permission before any
        // notification (including the launcher badge) can be shown.
        com.haligali.messenger.util.Notifier.ensurePermission(this);
        handleDeepLink(getIntent());
        list.setOnItemClickListener((parent, view, position, id) -> {
            Conversation c = adapter.conversationAt(position);
            if (c == null) return;
            // 10.1.2: удалённая комната не открывается как активная.
            if (com.haligali.messenger.data.RoomStatusStore.isDeleted(c.peer)) {
                Toast.makeText(this, R.string.room_deleted_label, Toast.LENGTH_SHORT).show();
                return;
            }
            // 10.1.3: явный индикатор при попытке открыть забаненную комнату.
            if (com.haligali.messenger.data.RoomStatusStore.isBanned(c.peer)) {
                final androidx.appcompat.app.AlertDialog dlg = com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                        .setMessage(R.string.room_banned_open_message)
                        .setPositiveButton(android.R.string.ok, null)
                        .create();
                com.haligali.messenger.ui.modal.AppDialogs.showStyled(dlg);
                return;
            }
            Intent i = new Intent(this, chatActivityClass());
            i.putExtra(ChatActivity.EXTRA_PEER, c.peer);
            i.putExtra(ChatActivity.EXTRA_TITLE, c.title);
            try {
                startActivity(i);
            } catch (Throwable t) {
                com.haligali.messenger.util.DiagLog.e("CHATS", "open chat failed peer=" + c.peer + ": " + t, t);
                Toast.makeText(this, R.string.msg_render_failed, Toast.LENGTH_SHORT).show();
            }
        });
        list.setOnItemLongClickListener((parent, view, position, id) -> {
            // A pending long-press from the initial DOWN of a swipe must not open the menu.
            if (System.currentTimeMillis() - swipeFinishedAt < 600) return true;
            Conversation c = adapter.conversationAt(position);
            if (c == null) return true;
            com.haligali.messenger.util.UiHaptics.longPress(view);
            showChatMenu(view, c);
            return true;
        });
        setupSwipeGestures();

        View compose = findViewById(R.id.newChat);
        if (compose != null) compose.setOnClickListener(v -> {
            com.haligali.messenger.util.UiHaptics.tap(v);
            showNewChatMenu(v);
        });
        com.haligali.messenger.data.ChatStore.setOwnLocal(XmppManager.get(this).ownBareJid() != null ? XmppManager.get(this).ownBareJid().split("@")[0] : null);
        android.widget.EditText searchBox = findViewById(R.id.search);
        if (searchBox != null) {
            searchBox.addTextChangedListener(new android.text.TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                    searchQuery = s == null ? "" : s.toString().trim().toLowerCase(Locale.getDefault());
                    // Debounce: don't re-render the whole chat list on every keystroke while
                    // XMPP sync is writing the store — that blocked the UI thread (ANR).
                    ui.removeCallbacks(refreshSearch);
                    ui.postDelayed(refreshSearch, 250);
                }
                @Override public void afterTextChanged(android.text.Editable s) {}
            });
        }

        // Виджеты мини-приложений отключены в базовой версии: строку не заполняем.
        View widgetRow = findViewById(R.id.miniAppWidgets);
        if (widgetRow != null) widgetRow.setVisibility(View.GONE);

        // bottom navigation "island" (shared)
        BottomIsland.attach(this, BottomIsland.TAB_CHATS);
        BottomIsland.applyContentClearance(this, R.id.list);

        // Market chat is disabled: purge any leftover thread (exact jid or title).
        try { com.haligali.messenger.data.ChatStore.purgeMarketThreads(); } catch (Throwable ignored) {}
    }

    private void openDemoShop() {
        Intent i = new Intent(this, chatActivityClass());
        i.putExtra(ChatActivity.EXTRA_PEER, ShopSampleData.DEMO_SHOP_JID);
        i.putExtra(ChatActivity.EXTRA_TITLE, ShopSampleData.DEMO_SHOP_NAME);
        startActivity(i);
    }

    /** Reference header: avatar profile button, title and favorites/downloads shortcuts. */
    private void setupChatsTopBar() {
        try {
            int canvas = androidx.core.content.ContextCompat.getColor(this, R.color.chats_bg);
            getWindow().setStatusBarColor(canvas);
            getWindow().setNavigationBarColor(canvas);
        } catch (Throwable ignored) {}

        View avatar = findViewById(R.id.headerProfileAvatar);
        if (avatar != null) avatar.setOnClickListener(v -> BottomIsland.openProfile(this));
        View fav = findViewById(R.id.btnFavorites);
        if (fav != null) fav.setOnClickListener(v -> startActivity(
                new Intent(this, FavoritesActivity.class)));
        View dl = findViewById(R.id.btnDownloads);
        if (dl != null) dl.setOnClickListener(v -> openDownloads());
    }

    private int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density); }

    /**
     * Telegram-style horizontal swipe on chat rows without replacing the ListView:
     * swipe left to archive/restore, swipe right to mark the chat as read.
     * The gesture starts immediately on a horizontal drag (no long-press gating);
     * a vertical drag still scrolls the list because we only claim the touch once
     * the horizontal delta clearly dominates.
     */
    private void setupSwipeGestures() {
        final float slop = android.view.ViewConfiguration.get(this).getScaledTouchSlop();
        final float minFlingPx = dp(SWIPE_FLING_DP);
        list.setOnTouchListener((v, event) -> {
            int action = event.getActionMasked();
            if (action == android.view.MotionEvent.ACTION_DOWN) {
                resetVisibleSwipeRows();
                recycleSwipeVelocity();
                swipeStartX = event.getX();
                swipeStartY = event.getY();
                swipeDownPos = list.pointToPosition((int) event.getX(), (int) event.getY());
                swipeRow = null;
                swipeContent = null;
                swiping = false;
                swipeThresholdHaptic = false;
                swipeVelocity = VelocityTracker.obtain();
                swipeVelocity.addMovement(event);
                return false;
            }
            if (action == android.view.MotionEvent.ACTION_MOVE) {
                if (swipeVelocity != null) swipeVelocity.addMovement(event);
                float dx = event.getX() - swipeStartX;
                float dy = event.getY() - swipeStartY;
                if (!swiping) {
                    if (swipeDownPos == ListView.INVALID_POSITION) return false;
                    if (Math.abs(dx) <= slop || Math.abs(dx) <= Math.abs(dy) * 1.5f) return false;
                    Conversation c = adapter.conversationAt(swipeDownPos);
                    if (c == null || com.haligali.messenger.data.RoomStatusStore.isDeleted(c.peer)) return false;
                    View row = list.getChildAt(swipeDownPos - list.getFirstVisiblePosition());
                    if (row == null) return false;
                    View content = row.findViewById(R.id.swipeContent);
                    if (content == null || row.findViewById(R.id.swipeBg) == null) return false;
                    cancelVisibleSwipeAnimations();
                    // The ListView armed its long-press callback on DOWN. Swipe must
                    // begin at once and must not wait for or trigger that menu.
                    list.cancelLongPress();
                    list.cancelPendingInputEvents();
                    list.setPressed(false);
                    row.setPressed(false);
                    content.setPressed(false);
                    swipeRow = row;
                    swipeContent = content;
                    swipeLeft = dx < 0;
                    swipeThresholdPx = row.getWidth() * SWIPE_COMMIT_FRACTION;
                    swipeMaxDx = row.getWidth() * SWIPE_MAX_FRACTION;
                    swiping = true;
                    swipeThresholdHaptic = false;
                    prepareSwipeAppearance(row, c, swipeLeft);
                    com.haligali.messenger.util.UiHaptics.tap(row);
                }
                // Lock the direction once the gesture starts; dragging back past the
                // origin simply returns the row to rest instead of flipping sides.
                float signed = swipeLeft ? Math.min(0f, dx) : Math.max(0f, dx);
                signed = Math.max(-swipeMaxDx, Math.min(swipeMaxDx, signed));
                swipeContent.setTranslationX(signed);
                updateSwipeProgress(swipeRow, Math.abs(signed));
                return true;
            }
            if (action == android.view.MotionEvent.ACTION_UP || action == android.view.MotionEvent.ACTION_CANCEL) {
                if (!swiping) {
                    recycleSwipeVelocity();
                    return false;
                }
                swiping = false;
                swipeFinishedAt = System.currentTimeMillis();
                View row = swipeRow;
                View content = swipeContent;
                swipeRow = null;
                swipeContent = null;
                float velocityX = 0f;
                if (swipeVelocity != null) {
                    swipeVelocity.addMovement(event);
                    swipeVelocity.computeCurrentVelocity(1000);
                    velocityX = swipeVelocity.getXVelocity();
                    recycleSwipeVelocity();
                }
                if (row == null || content == null) return true;
                float dx = content.getTranslationX();
                float width = row.getWidth();
                boolean fling = Math.abs(velocityX) >= minFlingPx
                        && ((swipeLeft && velocityX < 0f) || (!swipeLeft && velocityX > 0f));
                boolean commit = action == android.view.MotionEvent.ACTION_UP
                        && (Math.abs(dx) >= swipeThresholdPx || fling);
                int position = swipeDownPos;
                Conversation c = adapter.conversationAt(position);
                // Right swipe only makes sense when there is something to mark read.
                if (commit && !swipeLeft && (c == null || ChatStore.unreadCount(c.peer) <= 0)) commit = false;
                if (commit && c != null) {
                    if (!swipeThresholdHaptic) {
                        swipeThresholdHaptic = true;
                        com.haligali.messenger.util.UiHaptics.confirm(row);
                    }
                    content.animate().translationX(swipeLeft ? -width : width)
                            .setDuration(150)
                            .setInterpolator(new AccelerateInterpolator(1.5f))
                            .withEndAction(() -> resetSwipeRow(row)).start();
                    performSwipeAction(c, swipeLeft);
                } else {
                    content.animate().translationX(0f)
                            .setDuration(200)
                            .setInterpolator(new DecelerateInterpolator(1.5f))
                            .withEndAction(() -> resetSwipeRow(row)).start();
                }
                return true;
            }
            return false;
        });
    }

    private void prepareSwipeAppearance(View row, Conversation c, boolean left) {
        View bg = row.findViewById(R.id.swipeBg);
        View indicator = row.findViewById(R.id.swipeIndicator);
        ImageView icon = row.findViewById(R.id.swipeIcon);
        TextView label = row.findViewById(R.id.swipeLabel);
        if (bg == null || indicator == null || icon == null || label == null) return;
        int colorRes;
        int iconRes;
        int labelRes;
        if (left) {
            boolean archived = com.haligali.messenger.util.ChatFolders.isArchived(this, c.peer);
            colorRes = archived ? R.color.hg_swipe_unarchive : R.color.hg_swipe_archive;
            iconRes = R.drawable.ic_archive;
            labelRes = archived ? R.string.chat_unarchive : R.string.chat_archive;
        } else {
            colorRes = R.color.hg_swipe_read;
            iconRes = R.drawable.ic_check;
            labelRes = R.string.swipe_mark_read;
        }
        bg.setBackgroundColor(androidx.core.content.ContextCompat.getColor(this, colorRes));
        bg.setVisibility(View.VISIBLE);
        indicator.setVisibility(View.VISIBLE);
        indicator.setAlpha(0.55f);
        icon.setImageResource(iconRes);
        icon.setScaleX(0.82f);
        icon.setScaleY(0.82f);
        label.setText(labelRes);
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) indicator.getLayoutParams();
        lp.gravity = (left ? android.view.Gravity.END : android.view.Gravity.START)
                | android.view.Gravity.CENTER_VERTICAL;
        int margin = dp(16);
        lp.setMarginStart(left ? 0 : margin);
        lp.setMarginEnd(left ? margin : 0);
        indicator.setLayoutParams(lp);
    }

    private void updateSwipeProgress(View row, float absDx) {
        View indicator = row.findViewById(R.id.swipeIndicator);
        if (indicator == null) return;
        float threshold = swipeThresholdPx > 0f ? swipeThresholdPx : row.getWidth() * SWIPE_COMMIT_FRACTION;
        float progress = threshold > 0f ? Math.min(1f, absDx / threshold) : 0f;
        indicator.setAlpha(0.55f + 0.45f * progress);
        ImageView icon = row.findViewById(R.id.swipeIcon);
        if (icon != null) {
            float scale = 0.82f + 0.18f * progress;
            icon.setScaleX(scale);
            icon.setScaleY(scale);
        }
        if (progress >= 1f && !swipeThresholdHaptic) {
            swipeThresholdHaptic = true;
            com.haligali.messenger.util.UiHaptics.confirm(row);
        }
    }

    private void recycleSwipeVelocity() {
        if (swipeVelocity != null) {
            try { swipeVelocity.recycle(); } catch (RuntimeException e) {
                com.haligali.messenger.util.DiagLog.w("CHATS", "swipe velocity recycle failed: " + e);
            }
            swipeVelocity = null;
        }
    }

    private void performSwipeAction(Conversation c, boolean left) {
        if (left) {
            boolean archived = com.haligali.messenger.util.ChatFolders.isArchived(this, c.peer);
            com.haligali.messenger.util.ChatFolders.setArchived(this, c.peer, !archived);
            ui.post(() -> {
                Toast.makeText(this, archived ? R.string.chat_unarchived : R.string.chat_archived, Toast.LENGTH_SHORT).show();
                refresh();
            });
        } else {
            if (ChatStore.unreadCount(c.peer) <= 0) return;
            ChatStore.markRead(c.peer);
            try { com.haligali.messenger.util.Notifier.clear(this, c.peer); } catch (RuntimeException e) {
                com.haligali.messenger.util.DiagLog.w("CHATS", "notifier clear failed: " + e);
            }
            ui.post(() -> {
                Toast.makeText(this, R.string.swipe_mark_read, Toast.LENGTH_SHORT).show();
                refresh();
            });
        }
    }

    private void resetSwipeRow(View row) {
        if (row == null) return;
        row.setTranslationX(0f);
        View content = row.findViewById(R.id.swipeContent);
        if (content != null) {
            content.setTranslationX(0f);
            content.setPressed(false);
        }
        View bg = row.findViewById(R.id.swipeBg);
        if (bg != null) bg.setVisibility(View.GONE);
        View indicator = row.findViewById(R.id.swipeIndicator);
        if (indicator != null) {
            indicator.setVisibility(View.GONE);
            indicator.setAlpha(1f);
        }
        ImageView icon = row.findViewById(R.id.swipeIcon);
        if (icon != null) {
            icon.setScaleX(1f);
            icon.setScaleY(1f);
        }
    }

    private void resetVisibleSwipeRows() {
        cancelVisibleSwipeAnimations();
        for (int i = 0; i < list.getChildCount(); i++) resetSwipeRow(list.getChildAt(i));
    }

    private void cancelVisibleSwipeAnimations() {
        for (int i = 0; i < list.getChildCount(); i++) cancelSwipeAnimation(list.getChildAt(i));
    }

    private void cancelSwipeAnimation(View row) {
        if (row == null) return;
        View content = row.findViewById(R.id.swipeContent);
        if (content != null) content.animate().cancel();
        else row.animate().cancel();
    }

    private void showChatMenu(View anchor, Conversation c) {
        View menu = getLayoutInflater().inflate(R.layout.chat_context_menu, null, false);
        final android.widget.PopupWindow popup = new android.widget.PopupWindow(
                menu, com.haligali.messenger.ui.modal.ModalUi.menuWidthPx(this),
                ViewGroup.LayoutParams.WRAP_CONTENT, true);
        com.haligali.messenger.ui.modal.ModalUi.bindDismiss(menu, popup);

        TextView menuTitle = menu.findViewById(R.id.menuTitle);
        if (menuTitle != null) {
            menuTitle.setText(c.title != null && !c.title.isEmpty() ? c.title
                    : (c.peer != null ? c.peer : getString(R.string.chat_menu_title)));
        }

        View markReadAction = menu.findViewById(R.id.actionMarkRead);
        boolean hasUnread = com.haligali.messenger.data.ChatStore.unreadCount(c.peer) > 0;
        if (markReadAction != null) {
            markReadAction.setVisibility(hasUnread ? View.VISIBLE : View.GONE);
            markReadAction.setOnClickListener(v -> {
                popup.dismiss();
                com.haligali.messenger.data.ChatStore.markRead(c.peer);
                ui.post(this::refresh);
            });
        }

        TextView tArchive = menu.findViewById(R.id.textArchive);
        boolean archived = com.haligali.messenger.util.ChatFolders.isArchived(this, c.peer);
        tArchive.setText(archived ? R.string.chat_unarchive : R.string.chat_archive);

        TextView tPin = menu.findViewById(R.id.textPin);
        boolean pinned = com.haligali.messenger.util.ChatPins.isPinned(this, c.peer);
        if (tPin != null) tPin.setText(pinned ? R.string.chat_unpin : R.string.chat_pin);
        View pinAction = menu.findViewById(R.id.actionPin);
        if (pinAction != null) pinAction.setOnClickListener(v -> {
            popup.dismiss();
            boolean nowPinned = com.haligali.messenger.util.ChatPins.toggle(this, c.peer);
            Toast.makeText(this, nowPinned ? R.string.chat_pinned : R.string.chat_unpinned, Toast.LENGTH_SHORT).show();
            refresh();
        });

        View folderAction = menu.findViewById(R.id.actionFolder);
        if (folderAction != null) {
            java.util.List<com.haligali.messenger.util.ChatFolder> currentFolders =
                    com.haligali.messenger.util.FoldersStore.foldersContaining(this, c.peer);
            TextView tFolder = menu.findViewById(R.id.textFolder);
            if (tFolder != null) {
                tFolder.setText(currentFolders.isEmpty()
                        ? getString(R.string.chat_folder)
                        : getString(R.string.chat_folder_in, currentFolders.get(0).name));
            }
            folderAction.setOnClickListener(v -> {
                popup.dismiss();
                showFolderPicker(c);
            });
        }

        menu.findViewById(R.id.actionArchive).setOnClickListener(v -> {
            popup.dismiss();
            com.haligali.messenger.util.ChatFolders.setArchived(this, c.peer, !archived);
            // Dismiss first + async refresh avoids a brief hang when pulling a chat/shop out of Archive.
            ui.post(() -> {
                Toast.makeText(this, archived ? R.string.chat_unarchived : R.string.chat_archived, Toast.LENGTH_SHORT).show();
                refresh();
            });
        });
        menu.findViewById(R.id.actionDelete).setOnClickListener(v -> {
            popup.dismiss();
            confirmDeleteChat(anchor, c);
        });
        com.haligali.messenger.ui.modal.ModalUi.showAnchored(this, anchor, menu, popup);
    }

    /** Telegram-style folder membership: toggle this chat in each folder or create a new one. */
    private void showFolderPicker(Conversation c) {
        java.util.List<com.haligali.messenger.util.ChatFolder> folders =
                com.haligali.messenger.util.FoldersStore.list(this);
        View menu = getLayoutInflater().inflate(R.layout.dialog_list_menu, null, false);
        final android.widget.PopupWindow popup = new android.widget.PopupWindow(
                menu, com.haligali.messenger.ui.modal.ModalUi.menuWidthPx(this),
                ViewGroup.LayoutParams.WRAP_CONTENT, true);
        com.haligali.messenger.ui.modal.ModalUi.bindDismiss(menu, popup);
        ((TextView) menu.findViewById(R.id.menuTitle)).setText(R.string.folder_pick);
        android.widget.LinearLayout items = menu.findViewById(R.id.menuItems);
        for (com.haligali.messenger.util.ChatFolder f : folders) {
            boolean in = f.includesExplicitly(c.peer);
            TextView row = new TextView(this);
            String rowLabel = (in ? "✓  " : "") + f.name;
            if (FolderIcons.isVector(f.icon)) {
                row.setText(FolderIcons.labelWithIcon(this, f.icon, rowLabel,
                        getResources().getColor(R.color.text_primary)));
            } else {
                row.setText((in ? "✓  " : "") + (f.icon.isEmpty() ? "" : f.icon + "  ") + f.name);
            }
            row.setTextSize(15f);
            row.setTextColor(getResources().getColor(R.color.text_primary));
            row.setContentDescription(rowLabel);
            row.setPadding(dp(12), dp(12), dp(12), dp(12));
            row.setBackgroundResource(R.drawable.tab_ripple);
            row.setOnClickListener(v -> {
                popup.dismiss();
                com.haligali.messenger.util.FoldersStore.setChatIncluded(this, f.id, c.peer, !in);
                com.haligali.messenger.util.FoldersSync.pushAsync(this);
                renderedSignature = null;
                refresh();
            });
            items.addView(row);
        }
        TextView add = new TextView(this);
        add.setText("+ " + getString(R.string.folder_new));
        add.setTextSize(15f);
        add.setTextColor(getResources().getColor(R.color.hg_primary_text));
        add.setPadding(dp(12), dp(12), dp(12), dp(12));
        add.setBackgroundResource(R.drawable.tab_ripple);
        add.setOnClickListener(v -> {
            popup.dismiss();
            Intent i = new Intent(this, FolderEditActivity.class);
            i.putExtra(FolderEditActivity.EXTRA_PEER, c.peer);
            startActivity(i);
        });
        items.addView(add);
        if (!com.haligali.messenger.util.FoldersStore.foldersContaining(this, c.peer).isEmpty()) {
            TextView clear = new TextView(this);
            clear.setText(R.string.folder_remove_from_all);
            clear.setTextSize(15f);
            clear.setTextColor(getResources().getColor(R.color.text_secondary));
            clear.setPadding(dp(12), dp(12), dp(12), dp(12));
            clear.setBackgroundResource(R.drawable.tab_ripple);
            clear.setOnClickListener(v -> {
                popup.dismiss();
                for (com.haligali.messenger.util.ChatFolder f
                        : com.haligali.messenger.util.FoldersStore.foldersContaining(this, c.peer)) {
                    com.haligali.messenger.util.FoldersStore.setChatIncluded(this, f.id, c.peer, false);
                }
                com.haligali.messenger.util.FoldersSync.pushAsync(this);
                renderedSignature = null;
                refresh();
            });
            items.addView(clear);
        }
        com.haligali.messenger.ui.modal.ModalUi.showCentered(this, findViewById(R.id.list), menu, popup);
    }

    private void confirmDeleteChat(View anchor, Conversation c) {
        if (c != null && com.haligali.messenger.data.ChatStore.isFavoritesPeer(c.peer)) {
            Toast.makeText(this, R.string.favorites_title, Toast.LENGTH_SHORT).show();
            return;
        }
        View menu = getLayoutInflater().inflate(R.layout.confirm_delete_menu, null, false);
        final android.widget.PopupWindow popup = new android.widget.PopupWindow(
                menu, ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, true);
        popup.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
        popup.setOutsideTouchable(true);
        popup.setElevation(dp(8));
        PopupKit.close(menu, popup::dismiss);
        ((TextView) menu.findViewById(R.id.confirmTitle)).setText(R.string.chat_delete);
        ((TextView) menu.findViewById(R.id.confirmText)).setText(c.title == null ? c.peer : c.title);
        ((TextView) menu.findViewById(R.id.confirmOk)).setText(R.string.chat_delete);
        menu.findViewById(R.id.confirmOk).setOnClickListener(v -> {
            popup.dismiss();
            final String roomJid = c.peer;
            final boolean room = com.haligali.messenger.XmppManager.isConferenceJid(roomJid);
            // Optimistic: mark deleted locally first so the UI reflects the change immediately.
            // Room lifecycle flags (hg_room_status) are for MUC rooms only; for direct chats
            // only deleteConversation() runs, otherwise the conversation would stay hidden
            // from the chat list forever even after new messages.
            if (room) com.haligali.messenger.data.ChatStore.markDeleted(roomJid, System.currentTimeMillis());
            new Thread(() -> {
                boolean left = true;
                if (room) {
                    try { left = com.haligali.messenger.XmppManager.get(ChatsActivity.this).leaveChannel(roomJid); } catch (Throwable t) { left = false; }
                }
                final boolean leftOk = left;
                ui.post(() -> {
                    if (!leftOk) {
                        // Rollback optimistic mark if server rejected the leave.
                        if (room) com.haligali.messenger.data.ChatStore.unmarkDeleted(roomJid);
                        Toast.makeText(ChatsActivity.this, R.string.channel_leave_failed, Toast.LENGTH_SHORT).show();
                        return;
                    }
                    ChatStore.deleteConversation(roomJid);
                    com.haligali.messenger.util.ChatFolders.setArchived(ChatsActivity.this, roomJid, false);
                    com.haligali.messenger.util.ChatFolders.assign(ChatsActivity.this, roomJid, null);
                    Toast.makeText(ChatsActivity.this, R.string.chat_deleted, Toast.LENGTH_SHORT).show();
                    refresh();
                });
            }, "channel-leave-list").start();
        });
        menu.findViewById(R.id.confirmCancel).setOnClickListener(v -> popup.dismiss());
        com.haligali.messenger.ui.modal.ModalUi.showCentered(this, anchor, menu, popup);
    }

    private void openFavoritesChat() {
        String peer = com.haligali.messenger.data.ChatStore.favoritesPeer();
        com.haligali.messenger.data.ChatStore.ensureThread(peer, getString(R.string.favorites_title),
                com.haligali.messenger.model.ChatType.FAVORITES);
        com.haligali.messenger.data.ChatStore.setType(peer, com.haligali.messenger.model.ChatType.FAVORITES);
        Intent i = new Intent(this, chatActivityClass());
        i.putExtra(ChatActivity.EXTRA_PEER, peer);
        i.putExtra(ChatActivity.EXTRA_TITLE, getString(R.string.favorites_title));
        startActivity(i);
    }

    private void openDownloads() {
        try {
            View v = getLayoutInflater().inflate(R.layout.dialog_downloads, null, false);
            final androidx.appcompat.app.AlertDialog dlg = com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                    .setView(v)
                    .create();
            com.haligali.messenger.ui.modal.AppDialogs.showStyled(dlg);
            if (dlg.getWindow() != null) {
                dlg.getWindow().setGravity(android.view.Gravity.BOTTOM);
                dlg.getWindow().setDimAmount(0.5f);
            }
            android.view.View dlClose = v.findViewById(R.id.menuClose);
            if (dlClose != null) dlClose.setOnClickListener(x -> dlg.dismiss());

            v.findViewById(R.id.dlInternal).setOnClickListener(x -> {
                dlg.dismiss();
                try {
                    java.io.File dir = com.haligali.messenger.util.DownloadStore.dir(this);
                    android.net.Uri uri = androidx.core.content.FileProvider.getUriForFile(this, getPackageName() + ".fileprovider", dir);
                    Intent i = new Intent(Intent.ACTION_VIEW);
                    i.setDataAndType(uri, "resource/folder");
                    i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    startActivity(Intent.createChooser(i, getString(R.string.downloads_folder)));
                } catch (Throwable t) {
                    try {
                        Intent i = new Intent(Intent.ACTION_VIEW);
                        android.net.Uri uri = android.net.Uri.parse("content://com.android.externalstorage.documents/root/primary");
                        i.setDataAndType(uri, "vnd.android.document/root");
                        startActivity(i);
                    } catch (Throwable t2) { openDownloadsFallback(); }
                }
            });
            v.findViewById(R.id.dlSystem).setOnClickListener(x -> {
                dlg.dismiss();
                try {
                    startActivity(new Intent(android.app.DownloadManager.ACTION_VIEW_DOWNLOADS));
                } catch (Throwable t) { openDownloadsFallback(); }
            });
            v.findViewById(R.id.dlGallery).setOnClickListener(x -> {
                dlg.dismiss();
                try {
                    Intent i = new Intent(Intent.ACTION_VIEW);
                    i.setType("image/*");
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(i);
                } catch (Throwable t) {
                    try { startActivity(new Intent(Intent.ACTION_VIEW, android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI)); }
                    catch (Throwable ignored) { Toast.makeText(this, R.string.downloads_gallery, Toast.LENGTH_SHORT).show(); }
                }
            });

            android.widget.LinearLayout recent = v.findViewById(R.id.dlRecentList);
            View empty = v.findViewById(R.id.dlEmpty);
            java.util.List<com.haligali.messenger.util.DownloadStore.Item> items = com.haligali.messenger.util.DownloadStore.list(this);
            recent.removeAllViews();
            if (items.isEmpty()) {
                ImageView emptyIcon = empty.findViewById(R.id.emptyStateIcon);
                TextView emptyTitle = empty.findViewById(R.id.emptyStateTitle);
                if (emptyIcon != null) emptyIcon.setImageResource(R.drawable.ic_download);
                if (emptyTitle != null) emptyTitle.setText(R.string.downloads_empty);
                empty.setVisibility(View.VISIBLE);
            } else {
                empty.setVisibility(View.GONE);
                int limit = Math.min(8, items.size());
                for (int i = 0; i < limit; i++) {
                    final com.haligali.messenger.util.DownloadStore.Item it = items.get(i);
                    TextView row = new TextView(this);
                    row.setText(it.name);
                    row.setTextColor(getColor(R.color.text_primary));
                    row.setTextSize(15f);
                    row.setPadding(dp(10), dp(10), dp(10), dp(10));
                    row.setBackgroundResource(R.drawable.tab_ripple);
                    row.setMaxLines(1);
                    row.setEllipsize(android.text.TextUtils.TruncateAt.END);
                    row.setOnClickListener(xx -> {
                        dlg.dismiss();
                        openDownloadedFile(it);
                    });
                    recent.addView(row);
                }
            }
        } catch (Throwable t) {
            openDownloadsFallback();
        }
    }

    private void openDownloadsFallback() {
        try {
            startActivity(new Intent(android.app.DownloadManager.ACTION_VIEW_DOWNLOADS));
        } catch (Throwable t) {
            Toast.makeText(this, R.string.downloads_title, Toast.LENGTH_SHORT).show();
        }
    }

    private void openDownloadedFile(com.haligali.messenger.util.DownloadStore.Item it) {
        try {
            java.io.File f = new java.io.File(it.path);
            if (!f.exists()) {
                Toast.makeText(this, R.string.download_failed, Toast.LENGTH_SHORT).show();
                return;
            }
            android.net.Uri uri = androidx.core.content.FileProvider.getUriForFile(this, getPackageName() + ".fileprovider", f);
            Intent i = new Intent(Intent.ACTION_VIEW);
            String mime = (it.mime == null || it.mime.isEmpty()) ? "*/*" : it.mime;
            i.setDataAndType(uri, mime);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(i, getString(R.string.open_file)));
        } catch (Throwable t) {
            Toast.makeText(this, R.string.download_failed, Toast.LENGTH_SHORT).show();
        }
    }

    private void showNewChatMenu(android.view.View anchor) {
        try {
            android.view.View menu = getLayoutInflater().inflate(R.layout.new_chat_menu, null, false);
            final android.widget.PopupWindow popup = new android.widget.PopupWindow(
                    menu, ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT, true);
            popup.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
            popup.setOutsideTouchable(true);
            popup.setElevation(dp(8));
            PopupKit.close(menu, popup::dismiss);
            menu.findViewById(R.id.actionNewChat).setOnClickListener(v -> {
                popup.dismiss();
                startActivity(new Intent(this, NewChatActivity.class));
            });
            menu.findViewById(R.id.actionNewGroup).setOnClickListener(v -> {
                popup.dismiss();
                startActivity(new Intent(this, GroupMembersActivity.class));
            });
            menu.findViewById(R.id.actionNewChannel).setOnClickListener(v -> {
                popup.dismiss();
                showNewChannelDialog(false);
            });
            View spaces = menu.findViewById(R.id.actionCommunities);
            if (spaces != null) spaces.setOnClickListener(v -> {
                popup.dismiss();
                startActivity(new Intent(this, CommunitiesActivity.class));
            });
            View scanQr = menu.findViewById(R.id.actionScanQr);
            if (scanQr != null) scanQr.setOnClickListener(v -> {
                popup.dismiss();
                startActivity(new Intent(this, QrScanActivity.class));
            });
            View browse = menu.findViewById(R.id.actionBrowseChannels);
            if (browse != null) browse.setOnClickListener(v -> {
                popup.dismiss();
                showChannelCatalog();
            });
            // Show above the bottom FAB / island area.
            View root = findViewById(android.R.id.content);
            if (root == null) root = anchor;
            final View r = root;
            r.post(() -> {
                try {
                    popup.showAtLocation(r, android.view.Gravity.BOTTOM | android.view.Gravity.END, dp(20), dp(140));
                } catch (Throwable t) {
                    try { popup.showAsDropDown(anchor, 0, -dp(8)); } catch (Throwable ignored) {}
                }
            });
        } catch (Throwable t) {
            android.util.Log.e("HG", "showNewChatMenu", t);
            Toast.makeText(this, Str.get(R.string.err_menu), Toast.LENGTH_SHORT).show();
        }
    }

    private void showNewChatDialog() {
      try {
        View menu = getLayoutInflater().inflate(R.layout.dialog_new_chat, null, false);
        final android.widget.PopupWindow popup = new android.widget.PopupWindow(
                menu, ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, true);
        popup.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
        popup.setOutsideTouchable(true);
        popup.setFocusable(true);
        popup.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE);
        popup.setElevation(dp(8));
        PopupKit.close(menu, popup::dismiss);
        final EditText input = menu.findViewById(R.id.inputJid);
        View unameField = menu.findViewById(R.id.inputUsername);
        if (unameField != null) unameField.setVisibility(View.GONE);
        menu.findViewById(R.id.btnCancel).setOnClickListener(v -> popup.dismiss());
        menu.findViewById(R.id.btnOk).setOnClickListener(v -> {
            String raw = input.getText().toString().trim();
            if (raw.isEmpty()) return;
            String jid = XmppManager.get(this).normalizeJid(raw);
            String own = XmppManager.get(this).ownBareJid();
            if (own != null && jid.equalsIgnoreCase(own)) {
                Toast.makeText(this, R.string.err_self_chat, Toast.LENGTH_SHORT).show();
                return;
            }
            final String title = XmppManager.displayName(jid);
            new Thread(() -> {
                boolean exists = XmppManager.get(this).userExists(jid);
                ui.post(() -> {
                    if (!exists) {
                        Toast.makeText(this, Str.get(R.string.err_user_not_found), Toast.LENGTH_SHORT).show();
                        return;
                    }
                    ChatStore.ensureThread(jid, title);
                    popup.dismiss();
                    Intent i = new Intent(this, chatActivityClass());
                    i.putExtra(ChatActivity.EXTRA_PEER, jid);
                    i.putExtra(ChatActivity.EXTRA_TITLE, title);
                    startActivity(i);
                });
            }, "new-chat-check").start();
        });
        popup.showAtLocation(findViewById(R.id.list), android.view.Gravity.CENTER, 0, 0);
        input.requestFocus();
      } catch (Throwable t) {
        android.util.Log.e("HG", "showNewChatDialog", t);
        Toast.makeText(this, Str.get(R.string.err_generic), Toast.LENGTH_SHORT).show();
      }
    }

    private void showNewChannelDialog() { showNewChannelDialog(true); }

    private void showNewChannelDialog(boolean startAsGroup) {
      try {
        View menu = getLayoutInflater().inflate(R.layout.dialog_new_chat, null, false);
        final android.widget.PopupWindow popup = new android.widget.PopupWindow(
                menu, ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, true);
        popup.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
        popup.setOutsideTouchable(true);
        popup.setFocusable(true);
        popup.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE);
        popup.setElevation(dp(8));
        PopupKit.close(menu, popup::dismiss);
        final EditText input = menu.findViewById(R.id.inputJid);
        input.setHint(R.string.group_name_hint);
        final EditText unameInput = menu.findViewById(R.id.inputUsername);
        final boolean[] unameTouched = {false};
        final boolean[] applyingSuggestion = {false};
        if (unameInput != null) {
            unameInput.addTextChangedListener(new android.text.TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int st, int c, int a) {}
                @Override public void onTextChanged(CharSequence s, int st, int b, int c) {
                    if (!applyingSuggestion[0]) unameTouched[0] = true;
                }
                @Override public void afterTextChanged(android.text.Editable s) {}
            });
            input.addTextChangedListener(new android.text.TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int st, int c, int a) {}
                @Override public void onTextChanged(CharSequence s, int st, int b, int c) {
                    if (!unameTouched[0]) {
                        applyingSuggestion[0] = true;
                        unameInput.setText(com.haligali.messenger.util.Usernames.suggestSlug(s.toString()));
                        unameInput.setSelection(unameInput.getText().length());
                        applyingSuggestion[0] = false;
                    }
                }
                @Override public void afterTextChanged(android.text.Editable s) {}
            });
        }
        TextView titleTv = menu.findViewById(R.id.dialogTitle);
        if (titleTv != null) titleTv.setText(R.string.new_group);
        final boolean[] groupSel = {startAsGroup};
        final TextView typeGroup = menu.findViewById(R.id.typeGroup);
        final TextView typeChannel = menu.findViewById(R.id.typeChannel);
        final Runnable refreshType = () -> {
            boolean g = groupSel[0];
            if (typeGroup != null) {
                typeGroup.setSelected(g);
                typeGroup.setTextColor(getColor(g ? R.color.hg_primary_text : R.color.text_primary));
            }
            if (typeChannel != null) {
                typeChannel.setSelected(!g);
                typeChannel.setTextColor(getColor(!g ? R.color.hg_primary_text : R.color.text_primary));
            }
            if (titleTv != null) titleTv.setText(g ? R.string.new_group : R.string.new_channel);
            input.setHint(g ? R.string.group_name_hint : R.string.channel_name_hint);
            View ms = menu.findViewById(R.id.membersSection);
            if (ms != null) ms.setVisibility(g ? View.VISIBLE : View.GONE);
            View ml = menu.findViewById(R.id.membersLabel);
            if (ml != null) ml.setVisibility(g ? View.VISIBLE : View.GONE);
        };
        final java.util.Set<String> pickedMembers = new java.util.LinkedHashSet<>();
        {
            View ml2 = menu.findViewById(R.id.membersList);
            if (ml2 instanceof android.widget.LinearLayout) {
                android.widget.LinearLayout box = (android.widget.LinearLayout) ml2;
                java.util.List<String> fr = new java.util.ArrayList<>();
                try { fr.addAll(com.haligali.messenger.util.FriendsStore.list(this)); } catch (Throwable ignored) {}
                for (String fj : fr) {
                    final String fjid = fj;
                    android.widget.LinearLayout row = new android.widget.LinearLayout(this);
                    row.setOrientation(android.widget.LinearLayout.HORIZONTAL);
                    row.setGravity(android.view.Gravity.CENTER_VERTICAL);
                    row.setPadding(dp(4), dp(8), dp(4), dp(8));
                    android.widget.TextView nm = new android.widget.TextView(this);
                    nm.setLayoutParams(new android.widget.LinearLayout.LayoutParams(0,
                            android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                    nm.setText(com.haligali.messenger.XmppManager.displayName(fjid));
                    nm.setTextColor(getColor(R.color.text_primary));
                    nm.setTextSize(15);
                    row.addView(nm);
                    android.widget.TextView ck = new android.widget.TextView(this);
                    ck.setText("\u2713");
                    ck.setTextSize(16);
                    ck.setTextColor(getColor(R.color.hg_primary_text));
                    ck.setVisibility(View.GONE);
                    row.addView(ck);
                    row.setOnClickListener(v -> {
                        if (pickedMembers.contains(fjid)) { pickedMembers.remove(fjid); ck.setVisibility(View.GONE); }
                        else { pickedMembers.add(fjid); ck.setVisibility(View.VISIBLE); }
                    });
                    box.addView(row);
                }
            }
        }
        refreshType.run();
        if (typeGroup != null) typeGroup.setOnClickListener(v -> { groupSel[0] = true; refreshType.run(); });
        if (typeChannel != null) typeChannel.setOnClickListener(v -> { groupSel[0] = false; refreshType.run(); });
        menu.findViewById(R.id.btnCancel).setOnClickListener(v -> popup.dismiss());
        menu.findViewById(R.id.btnOk).setOnClickListener(v -> {
            String name = input.getText().toString().trim();
            if (name.isEmpty()) return;
            new Thread(() -> {
                String uname = unameInput == null ? ""
                        : com.haligali.messenger.util.Usernames.normalize(unameInput.getText().toString());
                if (!uname.isEmpty()) {
                    if (!com.haligali.messenger.util.Usernames.isValid(uname)) {
                        ui.post(() -> Toast.makeText(this, R.string.username_invalid, Toast.LENGTH_SHORT).show());
                        return;
                    }
                    if (XmppManager.get(this).usernameTaken(uname)) {
                        ui.post(() -> Toast.makeText(this, R.string.username_taken, Toast.LENGTH_SHORT).show());
                        return;
                    }
                }
                String roomJid = groupSel[0]
                        ? XmppManager.get(this).createGroup(name, uname.isEmpty() ? null : uname)
                        : XmppManager.get(this).createChannel(name, uname.isEmpty() ? null : uname);
                if (groupSel[0] && roomJid != null && !roomJid.isEmpty()) {
                    for (String inv : pickedMembers) {
                        try { XmppManager.get(this).inviteToChannel(roomJid, inv); } catch (Throwable ignored) {}
                    }
                }
                ui.post(() -> {
                    if (roomJid == null || roomJid.isEmpty()) {
                        Toast.makeText(this, groupSel[0] ? Str.get(R.string.err_group_create) : Str.get(R.string.err_channel_create), Toast.LENGTH_SHORT).show();
                        return;
                    }
                    com.haligali.messenger.model.ChatType createdType = groupSel[0]
                            ? com.haligali.messenger.model.ChatType.GROUP
                            : com.haligali.messenger.model.ChatType.CHANNEL;
                    com.haligali.messenger.util.DeletedChatsStore.forget(this, roomJid);
                    ChatStore.ensureThread(roomJid, name, createdType);
                    ChatStore.setType(roomJid, createdType);
                    popup.dismiss();
                    Toast.makeText(this, groupSel[0] ? R.string.group_created : R.string.channel_created, Toast.LENGTH_SHORT).show();
                    Intent i = new Intent(this, chatActivityClass());
                    i.putExtra(ChatActivity.EXTRA_PEER, roomJid);
                    i.putExtra(ChatActivity.EXTRA_TITLE, name);
                    startActivity(i);
                });
            }, "create-channel").start();
        });
        popup.showAtLocation(findViewById(R.id.list), android.view.Gravity.CENTER, 0, 0);
        input.requestFocus();
      } catch (Throwable t) {
        android.util.Log.e("HG", "showNewChannelDialog", t);
        Toast.makeText(this, Str.get(R.string.err_generic), Toast.LENGTH_SHORT).show();
      }
    }

    private void showChannelCatalog() {
        startActivity(new Intent(this, ChannelCatalogActivity.class));
    }

    @Override protected void onResume() {
        super.onResume();
        try { XmppManager.get(this).ensureConnected(); } catch (Throwable ignored) {}
        // The archive is synced on connect/login. Re-reading it on every return to
        // this screen re-imported up to a thousand old messages and rewrote their
        // timestamps, which flooded the store (and the log) and made the list jump.
        XmppManager.get(this).addListener(this);
        closeStoreObserver();
        storeObserver = com.haligali.messenger.data.ChatStoreFlows.observe(this::onStoreChanged);
        XmppManager x = XmppManager.get(this);
        com.haligali.messenger.data.ChatStore.setOwnLocal(x.ownBareJid() != null ? x.ownBareJid().split("@")[0] : null);
        if (me != null) me.setText(getString(R.string.my_jid, XmppManager.displayName(x.ownBareJid())));
        renderedSignature = null;
        activeFolderId = com.haligali.messenger.util.FoldersStore.activeId(this);
        // Counts that came back empty (e.g. fetched while offline) get a retry.
        memberCounts.entrySet().removeIf(e -> e.getValue() == null || e.getValue() <= 0);
        refresh();
        // Pull folder changes made on other devices (throttled).
        long nowFolders = System.currentTimeMillis();
        if (nowFolders - lastFoldersSyncAt > 15000L) {
            lastFoldersSyncAt = nowFolders;
            com.haligali.messenger.util.FoldersSync.syncAllAsync(this, () -> {
                activeFolderId = com.haligali.messenger.util.FoldersStore.activeId(this);
                renderedSignature = null;
                refresh();
                if (com.haligali.messenger.util.FoldersStore.consumeConflict(this)) {
                    Toast.makeText(this, R.string.folder_sync_conflict, Toast.LENGTH_LONG).show();
                }
            });
        }
        // Bot logos live in vCard photos; re-fetch them so rows pick up new photos.
        try {
            for (com.haligali.messenger.model.Conversation c : ChatStore.conversations()) {
                if (c != null && com.haligali.messenger.util.Usernames.isBot(c.peer)) {
                    x.fetchAvatar(c.peer);
                }
            }
        } catch (Throwable ignored) {}
        try { com.haligali.messenger.util.RoleStore.refreshAsync(this); } catch (Throwable ignored) {}
        BottomIsland.updateBadges(this);
        com.haligali.messenger.util.Notifier.refreshSummary(this);
        try { com.haligali.messenger.push.HydraUnifiedPush.ensureRegistered(this); } catch (Throwable t) { android.util.Log.w("HG", "UnifiedPush init failed", t); }
        try { com.haligali.messenger.push.HydraFcmRegistration.ensureRegistered(this); } catch (Throwable t) { android.util.Log.w("HG", "FCM register failed", t); }
        // FCM room_event триггерит сверку публичного каталога, но только если флаг выставлен.
        if (com.haligali.messenger.push.HydraPushStore.consumeRoomsRefreshNeeded(this)) {
            final XmppManager xmpp = x;
            new Thread(() -> {
                try { xmpp.refreshPublicRooms(); }
                catch (Throwable t) { android.util.Log.w("HG", "FCM rooms refresh failed", t); }
            }, "hydra-fcm-rooms").start();
        }
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == com.haligali.messenger.util.Notifier.REQ_PERMISSION) {
            boolean granted = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            Toast.makeText(this, granted ? R.string.notify_permission_on : R.string.notify_permission_off,
                    Toast.LENGTH_LONG).show();
            if (granted) com.haligali.messenger.util.Notifier.refreshSummary(this);
        }
    }

    @Override protected void onPause() {
        super.onPause();
        XmppManager.get(this).removeListener(this);
        closeStoreObserver();
    }

    @Override protected void onDestroy() {
        super.onDestroy();
        closeStoreObserver();
    }

    public void onStoreChanged() { ui.post(this::refresh); }

    /**
     * Folder tabs (Telegram-style pills): "All chats" first, then user folders
     * in their saved order, then the built-in Archive tab (only when archived
     * chats exist) and a "+" button to create a folder. Long-press a folder tab
     * to edit it. The active tab replaces the legacy category filter.
     */
    private void renderFolderTabs() {
        android.widget.HorizontalScrollView strip = findViewById(R.id.folderFilters);
        android.widget.LinearLayout chips = findViewById(R.id.folderChips);
        if (strip == null || chips == null) return;
        strip.setVisibility(View.VISIBLE);
        java.util.List<com.haligali.messenger.util.ChatFolder> folders =
                com.haligali.messenger.util.FoldersStore.list(this);
        if (activeFolderId != null && !com.haligali.messenger.util.FoldersStore.ARCHIVE_ID.equals(activeFolderId)
                && com.haligali.messenger.util.FoldersStore.get(this, activeFolderId) == null) {
            activeFolderId = null;
            com.haligali.messenger.util.FoldersStore.setActive(this, null);
        }
        java.util.List<Conversation> convs = ChatStore.conversations();
        chips.removeAllViews();
        boolean archiveExists = false;
        // One pass over chats: archive flags are parsed once and reused for every
        // folder tab (previously archived_json was re-parsed per tab x chat).
        java.util.Map<String, Boolean> archivedMap = new java.util.HashMap<>();
        java.util.List<Conversation> unreadConvs = new java.util.ArrayList<>();
        for (Conversation c : convs) {
            if (c == null || c.peer == null) continue;
            if (c.type == com.haligali.messenger.model.ChatType.FAVORITES
                    || ChatStore.isFavoritesPeer(c.peer)) continue;
            if ("events".equals(com.haligali.messenger.util.Usernames.localpart(c.peer))) continue;
            boolean arch = com.haligali.messenger.util.ChatFolders.isArchived(this, c.peer);
            if (arch) archiveExists = true;
            archivedMap.put(c.peer, arch);
            if (ChatStore.unreadCount(c.peer) > 0) unreadConvs.add(c);
        }
        // The pills re-render on every refresh (unread counts change); the entrance
        // animation must play only when the set of folders itself changed.
        StringBuilder sigBuilder = new StringBuilder("all|");
        for (com.haligali.messenger.util.ChatFolder f : folders) sigBuilder.append(f.id).append('|');
        boolean showArchive = archiveExists
                || com.haligali.messenger.util.FoldersStore.ARCHIVE_ID.equals(activeFolderId);
        if (showArchive) sigBuilder.append("archive");
        String tabsSignature = sigBuilder.toString();
        boolean chipsChanged = !tabsSignature.equals(folderTabsSignature);
        folderTabsSignature = tabsSignature;
        chips.addView(makeFolderTab("", getString(R.string.folder_all), countUnread(null, false, unreadConvs, archivedMap),
                activeFolderId == null, getResources().getColor(R.color.hg_primary),
                v -> selectFolderTab(null), null));
        for (com.haligali.messenger.util.ChatFolder f : folders) {
            final String fid = f.id;
            chips.addView(makeFolderTab(f.icon, f.name, countUnread(f, false, unreadConvs, archivedMap),
                    fid.equals(activeFolderId), parseHexColor(f.color),
                    v -> selectFolderTab(fid), v -> {
                        Intent i = new Intent(this, FolderEditActivity.class);
                        i.putExtra(FolderEditActivity.EXTRA_FOLDER_ID, fid);
                        startActivity(i);
                        return true;
                    }));
        }
        if (showArchive) {
            chips.addView(makeFolderTab("🗄", getString(R.string.folder_archive), countUnread(null, true, unreadConvs, archivedMap),
                    com.haligali.messenger.util.FoldersStore.ARCHIVE_ID.equals(activeFolderId),
                    getResources().getColor(R.color.hg_surface_3),
                    v -> selectFolderTab(com.haligali.messenger.util.FoldersStore.ARCHIVE_ID), null));
        }
        TextView add = makeFolderTab("", "+", 0, false,
                getResources().getColor(R.color.hg_surface_2),
                v -> startActivity(new Intent(this, FolderEditActivity.class)),
                v -> { startActivity(new Intent(this, FoldersActivity.class)); return true; });
        add.setContentDescription(getString(R.string.folders_add));
        chips.addView(add);
        if (chipsChanged && animationsEnabled()) {
            int count = chips.getChildCount();
            for (int i = 0; i < count; i++) {
                View chip = chips.getChildAt(i);
                chip.setAlpha(0f);
                chip.setScaleX(CHIP_ENTER_SCALE);
                chip.setScaleY(CHIP_ENTER_SCALE);
                chip.animate().alpha(1f).scaleX(1f).scaleY(1f)
                        .setStartDelay(Math.min(i, CHIP_STAGGER_MAX) * CHIP_STAGGER_MS)
                        .setDuration(CHIP_ENTER_MS)
                        .setInterpolator(new DecelerateInterpolator()).start();
            }
        }
    }

    private void selectFolderTab(String id) {
        activeFolderId = id;
        com.haligali.messenger.util.FoldersStore.setActive(this, id);
        renderedSignature = null;
        refresh();
        crossFadeList();
    }

    /** One folder pill: optional icon + name + unread count, colored by the folder. */
    private TextView makeFolderTab(String icon, String label, int unread, boolean selected, int color,
                                   View.OnClickListener onClick, View.OnLongClickListener onLong) {
        TextView tv = new TextView(this);
        int textColor = selected ? contrastColor(color) : getResources().getColor(R.color.hg_primary_text);
        android.text.SpannableStringBuilder ssb = new android.text.SpannableStringBuilder();
        if (FolderIcons.isVector(icon)) {
            // Vector folder icon rendered inline as a tinted ImageSpan.
            android.graphics.drawable.Drawable d = FolderIcons.drawable(this, icon, dp(16), textColor);
            if (d != null) {
                int st = ssb.length();
                ssb.append(" ");
                ssb.setSpan(new android.text.style.ImageSpan(d, android.text.style.ImageSpan.ALIGN_CENTER),
                        st, st + 1, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                ssb.append("  ");
            }
        } else if (icon != null && !icon.isEmpty()) {
            ssb.append(icon).append("  ");
        }
        ssb.append(label);
        if (unread > 0) {
            int st = ssb.length();
            ssb.append("  ").append(unread > 99 ? "99+" : String.valueOf(unread));
            ssb.setSpan(new android.text.style.RelativeSizeSpan(0.82f), st, ssb.length(),
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            ssb.setSpan(new android.text.style.StyleSpan(android.graphics.Typeface.BOLD), st, ssb.length(),
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        tv.setText(ssb);
        tv.setSingleLine(true);
        tv.setTextSize(13f);
        tv.setTypeface(null, selected ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
        tv.setGravity(android.view.Gravity.CENTER_VERTICAL);
        tv.setPadding(dp(14), dp(8), dp(14), dp(8));
        android.widget.LinearLayout.LayoutParams lp = new android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMarginEnd(dp(8));
        tv.setLayoutParams(lp);
        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
        bg.setCornerRadius(dp(18));
        if (selected) {
            bg.setColor(color);
            tv.setTextColor(textColor);
        } else {
            bg.setColor(getResources().getColor(R.color.hg_surface_2));
            bg.setStroke(dp(1), color);
            tv.setTextColor(textColor);
        }
        android.content.res.ColorStateList rippleColor =
                android.content.res.ColorStateList.valueOf(getResources().getColor(R.color.hg_ripple));
        tv.setBackground(new android.graphics.drawable.RippleDrawable(rippleColor, bg, null));
        tv.setClickable(true);
        tv.setSelected(selected);
        String desc = label + (unread > 0 ? ", " + unread : "");
        if (selected) desc = desc + ", " + getString(R.string.folder_tab_selected);
        tv.setContentDescription(desc);
        tv.setOnClickListener(onClick);
        if (onLong != null) tv.setOnLongClickListener(onLong);
        return tv;
    }

    /** Unread chat count for a folder tab (or All chats / Archive when {@code folder == null}). */
    private int countUnread(com.haligali.messenger.util.ChatFolder folder, boolean archiveOnly,
                            java.util.List<Conversation> unreadConvs, java.util.Map<String, Boolean> archivedMap) {
        int n = 0;
        for (Conversation c : unreadConvs) {
            boolean archived = Boolean.TRUE.equals(archivedMap.get(c.peer));
            if (archiveOnly) {
                if (archived) n++;
            } else if (folder == null) {
                if (!archived) n++;
            } else if (folder.matches(c.peer, com.haligali.messenger.util.ChatFolder.typeKeyOf(c), true, archived)) {
                n++;
            }
        }
        return n;
    }

    private int parseHexColor(String hex) {
        try { return android.graphics.Color.parseColor(hex); }
        catch (Throwable t) { return getResources().getColor(R.color.hg_primary); }
    }

    private int contrastColor(int bg) {
        double lum = (0.299 * android.graphics.Color.red(bg)
                + 0.587 * android.graphics.Color.green(bg)
                + 0.114 * android.graphics.Color.blue(bg)) / 255.0;
        return lum > 0.62 ? android.graphics.Color.parseColor("#111113") : android.graphics.Color.WHITE;
    }

    /** Soft cross-fade plus a small slide so a tab switch reads as a new list, not a blink. */
    private void crossFadeList() {
        if (list == null) return;
        if (!animationsEnabled()) {
            list.setAlpha(1f);
            list.setTranslationX(0f);
            return;
        }
        list.setAlpha(0f);
        list.setTranslationX(dp(LIST_SLIDE_DP));
        list.animate().alpha(1f).translationX(0f).setDuration(LIST_SWITCH_MS)
                .setInterpolator(new android.view.animation.DecelerateInterpolator()).start();
    }

    /** False when the system animator scale is 0 (battery saver, accessibility reduced motion). */
    private boolean animationsEnabled() {
        if (android.animation.ValueAnimator.areAnimatorsEnabled()) return true;
        try {
            return android.provider.Settings.Global.getFloat(getContentResolver(),
                    android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f) != 0f;
        } catch (Throwable t) {
            android.util.Log.w("HG", "animator scale read failed", t);
            return true;
        }
    }

    private void bindOwnStatus() {
        android.widget.TextView status = findViewById(R.id.chatsStatus);
        android.view.View chatsTitle = findViewById(R.id.chatsHeaderTitle);
        if (status == null) return;
        String st = com.haligali.messenger.util.ProfilePrefs.status(this);
        String trimmed = (st == null) ? "" : st.trim();
        if (trimmed.isEmpty()) {
            // No status: restore the centered "Чаты" title and hide the bubble.
            if (chatsTitle != null) chatsTitle.setVisibility(View.VISIBLE);
            if (status.getVisibility() == View.VISIBLE) {
                status.animate().alpha(0f).setDuration(160).withEndAction(() -> {
                    status.setText("");
                    status.setVisibility(View.GONE);
                    status.setAlpha(1f);
                }).start();
            } else {
                status.setText("");
                status.setVisibility(View.GONE);
            }
            return;
        }
        // Status present: give the bubble the whole center area (hide "Чаты").
        if (chatsTitle != null) chatsTitle.setVisibility(View.GONE);
        boolean wasVisible = status.getVisibility() == View.VISIBLE;
        status.setText(trimmed);
        status.setOnClickListener(v -> startActivity(
                new Intent(this, ProfileSettingsActivity.class)));
        if (!wasVisible) {
            status.setAlpha(0f);
            status.setVisibility(View.VISIBLE);
            status.animate().alpha(1f).setDuration(200).start();
        }
    }

    private void refresh() {
        bindOwnStatus();
        renderFolderTabs();
        renderInvites();
        List<Conversation> convs = ChatStore.conversations();
        BottomIsland.updateBadges(this);
        java.util.ArrayList<Conversation> filtered = new java.util.ArrayList<>();
        final java.util.Map<String, Integer> searchScores = new java.util.HashMap<>();
        String q = com.haligali.messenger.util.Usernames.normalizeQuery(searchQuery);
        boolean archiveOnly = com.haligali.messenger.util.FoldersStore.ARCHIVE_ID.equals(activeFolderId);
        com.haligali.messenger.util.ChatFolder activeFolder =
                (activeFolderId == null || archiveOnly) ? null
                        : com.haligali.messenger.util.FoldersStore.get(this, activeFolderId);
        for (Conversation c : convs) {
            // "Избранное" is not a list item: it opens from the star button only.
            if (c.type == com.haligali.messenger.model.ChatType.FAVORITES
                    || ChatStore.isFavoritesPeer(c.peer)) continue;
            // "events" is a service peer that delivers room lifecycle notices;
            // its JSON must never surface as a chat.
            if ("events".equals(com.haligali.messenger.util.Usernames.localpart(c.peer))) continue;
            boolean archived = com.haligali.messenger.util.ChatFolders.isArchived(this, c.peer);
            if (archiveOnly) {
                if (!archived) continue;
            } else {
                // Archive chats appear only in the Archive tab or in folders that opt in.
                if (archived && (activeFolder == null || !activeFolder.includeArchived)) continue;
                if (activeFolder != null && !activeFolder.matches(c.peer,
                        com.haligali.messenger.util.ChatFolder.typeKeyOf(c),
                        ChatStore.unreadCount(c.peer) > 0, archived)) continue;
            }
            if (q.isEmpty()) { filtered.add(c); continue; }
            String local = com.haligali.messenger.util.Usernames.localpart(c.peer);
            java.util.List<String> peerTags = com.haligali.messenger.util.SearchTokens.noTags();
            if (c.peer != null && c.peer.toLowerCase(Locale.ROOT).contains("conference")) {
                try {
                    peerTags = com.haligali.messenger.util.ChannelSettings.tags(this, c.peer);
                } catch (Throwable ignored) {}
            }
            // Tokenized AND search (multi-word and "#tag" queries work);
            // higher is better, -1 = no match.
            int score = com.haligali.messenger.util.SearchTokens.score(
                    searchQuery, c.title, local, peerTags, c.peer == null ? "" : c.peer);
            if (score < 0) continue;
            searchScores.put(c.peer, score);
            filtered.add(c);
        }
        ensureMemberCounts(filtered);
        // Pinned chats stay on top, everything else is newest-first.
        java.util.Collections.sort(filtered, (a, b) -> {
            boolean pa = com.haligali.messenger.util.ChatPins.isPinned(this, a.peer);
            boolean pb = com.haligali.messenger.util.ChatPins.isPinned(this, b.peer);
            if (pa != pb) return pa ? -1 : 1;
            int sa = searchScores.getOrDefault(a.peer, 0);
            int sb = searchScores.getOrDefault(b.peer, 0);
            if (sa != sb) return Integer.compare(sb, sa);
            return Long.compare(b.lastTimestamp, a.lastTimestamp);
        });
        // Rebuilding the whole ListView on every store tick (presence, typing,
        // MAM sync) made the chat list flicker and look like it was re-sorting.
        StringBuilder sig = new StringBuilder(filtered.size() * 24 + 16);
        for (Conversation c : filtered) {
            // Tag part of the signature: never let a prefs/search hiccup
            // take down the whole chat list render (list must always draw).
            String peerTagSig = "";
            if (c.peer != null && c.peer.toLowerCase(Locale.ROOT).contains("conference")) {
                try {
                    peerTagSig = com.haligali.messenger.util.SearchTokens.joinTags(
                            com.haligali.messenger.util.ChannelSettings.tags(this, c.peer));
                } catch (Throwable ignored) {}
            }
            sig.append(c.peer).append('|').append(c.lastTimestamp).append('|')
                    .append(c.lastMessage).append('|').append(c.title).append('|')
                    .append(c.type).append('|')
                    .append(com.haligali.messenger.util.ChatVisibility.isPublic(this, c.peer)).append('|')
                    .append(ChatStore.unreadCount(c.peer)).append('|')
                    .append(ChatStore.getStatus(c.peer)).append('|')
                    .append(ChatStore.isTyping(c.peer)).append('|')
                    .append(com.haligali.messenger.util.MuteStore.isMuted(this, c.peer)).append('|')
                    .append(com.haligali.messenger.util.ChatPins.isPinned(this, c.peer)).append('|')
                    .append(com.haligali.messenger.util.AvatarStore.lastModified(this, c.peer)).append('|')
                    .append(memberCounts.getOrDefault(c.peer, 0)).append('|')
                    .append(peerTagSig)
                    .append('|')
                    .append(com.haligali.messenger.util.DraftStore.get(this, c.peer)).append('\n');
        }
        String signature = sig.toString();
        if (signature.equals(renderedSignature) && adapter.chatCount() == filtered.size()) {
            updateEmptyState(filtered.isEmpty());
            return;
        }
        renderedSignature = signature;
        adapter.setItems(filtered);
        adapter.notifyDataSetChanged();
        updateEmptyState(filtered.isEmpty());
    }

    /** Updates the empty state view based on the current filter. */
    private void updateEmptyState(boolean isEmpty) {
        if (empty == null) return;
        empty.setVisibility(isEmpty ? View.VISIBLE : View.GONE);
        if (!isEmpty) return;
        // Customize empty state text for specific filters
        TextView emptyTitle = empty.findViewById(R.id.emptyStateTitle);
        TextView emptySubtitle = empty.findViewById(R.id.emptyStateSubtitle);
        TextView emptyAction = empty.findViewById(R.id.emptyStateAction);
        if (!searchQuery.isEmpty()) {
            // Search found nothing: "No chats yet" with a Create button is wrong here.
            if (emptyTitle != null) emptyTitle.setText(R.string.search_no_results);
            if (emptySubtitle != null) emptySubtitle.setVisibility(View.GONE);
            if (emptyAction != null) emptyAction.setVisibility(View.GONE);
            empty.setOnClickListener(null);
        } else if (com.haligali.messenger.util.FoldersStore.ARCHIVE_ID.equals(activeFolderId)) {
            if (emptyTitle != null) emptyTitle.setText(R.string.folder_archive_empty);
            if (emptySubtitle != null) emptySubtitle.setVisibility(View.GONE);
            if (emptyAction != null) emptyAction.setVisibility(View.GONE);
            empty.setOnClickListener(null);
        } else if (activeFolderId != null) {
            final String folderId = activeFolderId;
            com.haligali.messenger.util.ChatFolder af =
                    com.haligali.messenger.util.FoldersStore.get(this, folderId);
            if (emptyTitle != null) emptyTitle.setText(getString(R.string.folder_empty_title,
                    af != null ? af.name : ""));
            if (emptySubtitle != null) emptySubtitle.setVisibility(View.GONE);
            if (emptyAction != null) {
                emptyAction.setText(R.string.folder_empty_edit);
                emptyAction.setVisibility(View.VISIBLE);
            }
            empty.setOnClickListener(v -> {
                Intent i = new Intent(this, FolderEditActivity.class);
                i.putExtra(FolderEditActivity.EXTRA_FOLDER_ID, folderId);
                startActivity(i);
            });
        } else {
            // Default chats empty state
            if (emptyTitle != null) emptyTitle.setText(R.string.no_chats);
            if (emptySubtitle != null) {
                emptySubtitle.setText(R.string.chats_empty_subtitle);
                emptySubtitle.setVisibility(View.VISIBLE);
            }
            if (emptyAction != null) {
                emptyAction.setText(R.string.chats_empty_action);
                emptyAction.setVisibility(View.VISIBLE);
            }
            empty.setOnClickListener(v -> {
                View compose = findViewById(R.id.newChat);
                if (compose != null) showNewChatMenu(compose);
            });
        }
    }

    /**
     * Audience sizes for channel/group rows, counted like in channel
     * settings (members + admins/owners, excluding people who have not
     * accepted an invite yet). Runs off the UI thread; results land in
     * memberCounts and the signature above re-renders the rows with them.
     */
    private void ensureMemberCounts(java.util.List<Conversation> convs) {
        if (memberCountsFetching || convs == null) return;
        com.haligali.messenger.data.RoomStatusStore.init(getApplicationContext());
        final java.util.List<String> missing = new java.util.ArrayList<>();
        for (Conversation c : convs) {
            if (c == null || c.peer == null) continue;
            if (c.type != com.haligali.messenger.model.ChatType.CHANNEL
                    && c.type != com.haligali.messenger.model.ChatType.GROUP) continue;
            // A live member_joined/member_left event already told us the size;
            // show it at once and skip the server round trip.
            if (!memberCounts.containsKey(c.peer) || memberCounts.get(c.peer) == 0) {
                int live = com.haligali.messenger.data.RoomStatusStore.memberCount(c.peer);
                if (live > 0) {
                    memberCounts.put(c.peer, live);
                    continue;
                }
            }
            // -1 means "already tried, count unknown": never retry in a loop
            // for rooms that return item-not-found / have no accessible roster.
            if (!memberCounts.containsKey(c.peer) || memberCounts.get(c.peer) == 0) missing.add(c.peer);
        }
        if (missing.isEmpty()) return;
        memberCountsFetching = true;
        final Context appCtx = getApplicationContext();
        new Thread(() -> {
            try {
                XmppManager xmpp = XmppManager.get(appCtx);
                for (String peer : missing) {
                    int serverCount = xmpp.publicRoomSubscriberCount(peer);
                    if (serverCount >= 0) {
                        memberCounts.put(peer, serverCount);
                        continue;
                    }
                    java.util.Set<String> audience = new java.util.HashSet<>();
                    try {
                        for (String j : xmpp.channelMembers(peer)) audience.add(j.toLowerCase(Locale.ROOT));
                    } catch (Throwable ignored) {}
                    try {
                        for (String j : xmpp.channelAdmins(peer)) audience.add(j.toLowerCase(Locale.ROOT));
                    } catch (Throwable ignored) {}
                    try {
                        for (String j : xmpp.channelOwners(peer)) audience.add(j.toLowerCase(Locale.ROOT));
                    } catch (Throwable ignored) {}
                    // Drop people who have been invited but have not accepted yet.
                    try {
                        for (String p : com.haligali.messenger.util.ChannelInviteStore.sent(appCtx, peer)) {
                            audience.remove(p.toLowerCase(Locale.ROOT));
                        }
                    } catch (Throwable ignored) {}
                    if (audience.isEmpty()) {
                        try {
                            for (String j : xmpp.roomOccupantBareJids(peer)) audience.add(j.toLowerCase(Locale.ROOT));
                        } catch (Throwable ignored) {}
                    }
                    int fallbackCount = audience.size();
                    memberCounts.put(peer, fallbackCount > 0 ? fallbackCount : -1);
                }
            } catch (Throwable ignored) {
            } finally {
                memberCountsFetching = false;
            }
            ui.post(() -> {
                if (!isFinishing() && !isDestroyed()) {
                    renderedSignature = null;
                    refresh();
                }
            });
        }, "chat-member-counts").start();
    }

    // ---- pending friend requests / channel invitations ----

    /**
     * Invitations sit above the chats: a friend request or a channel invitation
     * shows up here with Accept and a red Decline link.
     */
    private void renderInvites() {
        android.widget.LinearLayout host = findViewById(R.id.invitesHost);
        if (host == null) return;
        java.util.List<com.haligali.messenger.util.ChannelInviteStore.Invite> invites =
                com.haligali.messenger.util.ChannelInviteStore.list(this);
        java.util.List<String> requests = com.haligali.messenger.util.FriendsStore.incoming(this);
        StringBuilder sig = new StringBuilder();
        for (com.haligali.messenger.util.ChannelInviteStore.Invite inv : invites)
            sig.append(inv.room).append('@')
                    .append(com.haligali.messenger.util.AvatarStore.lastModified(this, inv.room)).append('|');
        sig.append('#');
        for (String jid : requests)
            sig.append(jid).append('@')
                    .append(com.haligali.messenger.util.AvatarStore.lastModified(this, jid)).append('|');
        String signature = sig.toString();
        boolean empty = invites.isEmpty() && requests.isEmpty();
        if (signature.equals(renderedInvites)) {
            host.setVisibility(empty ? View.GONE : View.VISIBLE);
            return;
        }
        renderedInvites = signature;
        host.removeAllViews();
        for (com.haligali.messenger.util.ChannelInviteStore.Invite inv : invites) {
            host.addView(channelInviteCard(inv));
        }
        // One or two requests keep the full inline card. A wave of requests
        // collapses into one summary card so the chat list stays reachable;
        // the full list opens in a themed dialog with Accept/Decline per row.
        if (requests.size() > FRIEND_REQUESTS_MAX_INLINE) {
            host.addView(friendRequestsSummaryCard(requests));
        } else {
            for (String jid : requests) host.addView(friendRequestCard(jid));
        }
        host.setVisibility(empty ? View.GONE : View.VISIBLE);
    }

    private static final int FRIEND_REQUESTS_MAX_INLINE = 2;

    /** Photo when cached, otherwise the letter avatar (friend cards also kick off a fetch). */
    private void bindInviteAvatar(View card, String peerJid, String fallbackName) {
        TextView letter = card.findViewById(R.id.invAvatar);
        ImageView photo = card.findViewById(R.id.invPhoto);
        if (photo instanceof RoundImageView) {
            ((RoundImageView) photo).setCornerRadiusPx(dp(20));
        }
        boolean hasPhoto = false;
        if (photo != null && peerJid != null) {
            try {
                hasPhoto = com.haligali.messenger.util.AvatarStore.setImage(photo, this, peerJid);
            } catch (Exception ignored) {}
        }
        if (photo != null && hasPhoto) {
            photo.setVisibility(View.VISIBLE);
            if (letter != null) letter.setVisibility(View.GONE);
            return;
        }
        int sysAvatar = peerJid == null ? 0
                : com.haligali.messenger.util.AvatarStore.systemBotAvatarRes(peerJid);
        if (photo != null && sysAvatar != 0) {
            photo.setImageResource(sysAvatar);
            photo.setVisibility(View.VISIBLE);
            if (letter != null) letter.setVisibility(View.GONE);
            return;
        }
        if (photo != null) photo.setVisibility(View.GONE);
        if (letter != null) {
            letter.setVisibility(View.VISIBLE);
            String n = fallbackName == null ? "" : fallbackName;
            letter.setText(n.isEmpty() ? "?" : n.substring(0, 1).toUpperCase(Locale.getDefault()));
        }
    }

    private View channelInviteCard(final com.haligali.messenger.util.ChannelInviteStore.Invite inv) {
        View card = getLayoutInflater().inflate(R.layout.item_social_invite, null, false);
        String roomName = inv.name != null && !inv.name.isEmpty()
                ? inv.name : XmppManager.displayName(inv.room);
        boolean group = "group".equalsIgnoreCase(inv.kind);
        ((TextView) card.findViewById(R.id.invTitle)).setText(group
                ? R.string.invite_group_title : R.string.invite_channel_title);
        ((TextView) card.findViewById(R.id.invSubtitle))
                .setText(getString(group ? R.string.invite_group_subtitle : R.string.invite_channel_subtitle, roomName));
        bindInviteAvatar(card, inv.room, roomName);
        card.findViewById(R.id.invAccept).setOnClickListener(v -> acceptChannelInvite(inv));
        card.findViewById(R.id.invDecline).setOnClickListener(v -> declineChannelInvite(inv));
        // A tap on the card itself shows what the room is before a decision.
        card.setOnClickListener(v -> showChannelInvitePreview(inv));
        return card;
    }

    /**
     * Dark preview of an invited channel: name, public/private, member count,
     * description and inviter. Accept joins the channel, close keeps the invite.
     */
    private void showChannelInvitePreview(final com.haligali.messenger.util.ChannelInviteStore.Invite inv) {
        final android.app.Dialog dialog = new android.app.Dialog(this);
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        View content = getLayoutInflater().inflate(R.layout.dialog_channel_invite_preview, null, false);
        dialog.setContentView(content);
        dialog.setCanceledOnTouchOutside(true);
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawable(
                    new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
            int side = (int) (20 * getResources().getDisplayMetrics().density);
            int width = getResources().getDisplayMetrics().widthPixels - side * 2;
            dialog.getWindow().setLayout(Math.max(side * 8, width),
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
        }

        String channelName = inv.name != null && !inv.name.isEmpty()
                ? inv.name : XmppManager.displayName(inv.room);
        if (channelName == null || channelName.trim().isEmpty()) channelName = inv.room;
        ((TextView) content.findViewById(R.id.previewAvatar))
                .setText(channelName.isEmpty() ? "?"
                        : channelName.substring(0, 1).toUpperCase(Locale.getDefault()));
        ((TextView) content.findViewById(R.id.previewName)).setText(channelName);

        boolean isPublic = com.haligali.messenger.util.ChatVisibility.isPublic(this, inv.room);
        ((TextView) content.findViewById(R.id.previewBadge))
                .setText(isPublic ? R.string.invite_preview_public : R.string.invite_preview_private);
        content.findViewById(R.id.previewEncryption).setVisibility(
                com.haligali.messenger.util.ChannelSettings.encrypted(this, inv.room)
                        ? View.VISIBLE : View.GONE);

        final TextView members = content.findViewById(R.id.previewMembers);
        members.setText(R.string.invite_preview_no_members);

        TextView description = content.findViewById(R.id.previewDescription);
        String desc = com.haligali.messenger.util.ChannelSettings.description(this, inv.room);
        if (desc == null || desc.trim().isEmpty()) {
            description.setVisibility(View.GONE);
        } else {
            description.setText(RichText.fromHtml(desc));
            description.setVisibility(View.VISIBLE);
        }

        TextView inviter = content.findViewById(R.id.previewInviter);
        String inviterJid = inv.inviter == null ? "" : inv.inviter.trim();
        String inviterName = inviterJid.isEmpty() ? "" : XmppManager.displayName(inviterJid);
        if (inviterName == null || inviterName.trim().isEmpty()) inviterName = inviterJid;
        if (inviterName.isEmpty()) {
            inviter.setVisibility(View.GONE);
        } else {
            inviter.setText(getString(R.string.invite_preview_invited_by, inviterName));
        }

        content.findViewById(R.id.previewClose).setOnClickListener(v -> dialog.dismiss());
        content.findViewById(R.id.previewDecline).setOnClickListener(v -> {
            dialog.dismiss();
            declineChannelInvite(inv);
        });
        content.findViewById(R.id.previewAccept).setOnClickListener(v -> {
            dialog.dismiss();
            acceptChannelInvite(inv);
        });
        dialog.show();

        final String previewName = channelName;
        new Thread(() -> {
            // Fresh disco metadata without joining: name/description/occupants
            // straight from the server (XEP-0045). Fall back to the cached
            // values above and to the members-list count when disco carries
            // no occupant total (private rooms may refuse disco to outsiders).
            XmppManager.RoomPreview preview = null;
            try { preview = XmppManager.get(this).roomPreview(inv.room); }
            catch (Throwable ignored) {}
            int total = preview != null ? preview.occupants : -1;
            if (total <= 0) {
                try { total = XmppManager.get(this).channelMembers(inv.room).size(); }
                catch (Throwable ignored) { total = 0; }
            }
            final XmppManager.RoomPreview pv = preview;
            final int totalCount = total;
            ui.post(() -> {
                if (pv != null) {
                    if (pv.name != null && !pv.name.trim().isEmpty()
                            && !pv.name.equals(previewName)) {
                        ((TextView) content.findViewById(R.id.previewName)).setText(pv.name);
                        ((TextView) content.findViewById(R.id.previewAvatar))
                                .setText(pv.name.substring(0, 1).toUpperCase(java.util.Locale.getDefault()));
                    }
                    if (pv.description != null && !pv.description.trim().isEmpty()
                            && description.getVisibility() != View.VISIBLE) {
                        description.setText(RichText.fromHtml(pv.description));
                        description.setVisibility(View.VISIBLE);
                    }
                }
                if (totalCount > 0) {
                    members.setText(getResources().getQuantityString(
                            R.plurals.channel_subscribers_count, totalCount, totalCount));
                }
            });
        }, "invite-preview").start();
    }

    private void declineChannelInvite(final com.haligali.messenger.util.ChannelInviteStore.Invite inv) {
        XmppManager.get(this).declineChannelInvite(inv.room);
        Toast.makeText(this, R.string.invite_declined, Toast.LENGTH_SHORT).show();
        refresh();
    }

    private void acceptChannelInvite(final com.haligali.messenger.util.ChannelInviteStore.Invite inv) {
        new Thread(() -> {
            boolean joined = false;
            try {
                com.haligali.messenger.model.ChatType kindHint = "group".equalsIgnoreCase(inv.kind)
                        ? com.haligali.messenger.model.ChatType.GROUP
                        : ("channel".equalsIgnoreCase(inv.kind) ? com.haligali.messenger.model.ChatType.CHANNEL : null);
                joined = XmppManager.get(this).acceptChannelInvite(inv.room, kindHint);
            } catch (Throwable t) {
                android.util.Log.e("HG", "acceptChannelInvite", t);
            }
            final boolean ok = joined;
            ui.post(() -> {
                if (!ok) {
                    Toast.makeText(this, R.string.invite_accept_failed, Toast.LENGTH_SHORT).show();
                    return;
                }
                SuccessCheckView.show(this);
                Toast.makeText(this, R.string.channel_joined, Toast.LENGTH_SHORT).show();
                refresh();
                // The invitation is accepted: open the room.
                android.content.Intent open = new android.content.Intent(this, ChatKitChatActivity.class);
                open.putExtra(ChatKitChatActivity.EXTRA_PEER, inv.room);
                open.putExtra(ChatKitChatActivity.EXTRA_TITLE,
                        inv.name != null && !inv.name.isEmpty()
                                ? inv.name : XmppManager.displayName(inv.room));
                startActivity(open);
            });
        }, "accept-channel-invite").start();
    }

    private View friendRequestCard(final String jid) {
        View card = getLayoutInflater().inflate(R.layout.item_social_invite, null, false);
        final String name = XmppManager.displayName(jid);
        TextView title = card.findViewById(R.id.invTitle);
        title.setText(name);
        title.setTextAppearance(R.style.TextAppearance_HG_Title);
        title.setTextColor(getResources().getColor(R.color.hg_primary_text));
        ((TextView) card.findViewById(R.id.invSubtitle))
                .setText(R.string.invite_friend_wants);
        // The sender's name and photo open the profile, as a link would.
        View header = card.findViewById(R.id.invHeader);
        if (header != null) {
            android.util.TypedValue press = new android.util.TypedValue();
            if (getTheme().resolveAttribute(android.R.attr.selectableItemBackground, press, true)) {
                header.setBackgroundResource(press.resourceId);
            }
            header.setClickable(true);
            header.setOnClickListener(v -> {
                try {
                    android.content.Intent i = new android.content.Intent(this, ProfileActivity.class);
                    i.putExtra(ProfileActivity.EXTRA_JID, jid);
                    i.putExtra(ProfileActivity.EXTRA_TITLE, name);
                    startActivity(i);
                } catch (Throwable ignored) {}
            });
        }
        bindInviteAvatar(card, jid, name);
        // Pull the sender's photo now; fetchAvatar caches it and nudges the
        // store, which re-renders this card with the photo (see signature).
        if (com.haligali.messenger.util.AvatarStore.load(this, jid) == null) {
            try { XmppManager.get(this).fetchAvatar(jid); } catch (Throwable ignored) {}
        }
        card.findViewById(R.id.invAccept).setOnClickListener(v -> {
            boolean ok = XmppManager.get(this).acceptFriend(jid);
            if (ok) {
                SuccessCheckView.show(this);
                Toast.makeText(this, R.string.friend_accepted, Toast.LENGTH_SHORT).show();
            } else {
                Toast.makeText(this, R.string.invite_accept_failed, Toast.LENGTH_SHORT).show();
            }
            refresh();
        });
        card.findViewById(R.id.invDecline).setOnClickListener(v -> {
            XmppManager.get(this).declineFriend(jid);
            Toast.makeText(this, R.string.invite_declined, Toast.LENGTH_SHORT).show();
            refresh();
        });
        return card;
    }

    /** Collapsed card for many incoming friend requests: count, Accept all, Show all. */
    private View friendRequestsSummaryCard(final java.util.List<String> requests) {
        View card = getLayoutInflater().inflate(R.layout.item_friend_requests_summary, null, false);
        final int n = requests.size();
        ((TextView) card.findViewById(R.id.friendRequestsCount)).setText(String.valueOf(n));
        ((TextView) card.findViewById(R.id.friendRequestsSubtitle))
                .setText(getResources().getQuantityString(R.plurals.friend_requests_count, n, n));
        card.findViewById(R.id.friendRequestsShowAll).setOnClickListener(v -> showFriendRequestsDialog());
        card.findViewById(R.id.friendRequestsAcceptAll).setOnClickListener(v -> {
            int accepted = 0;
            for (String jid : new java.util.ArrayList<>(
                    com.haligali.messenger.util.FriendsStore.incoming(this))) {
                if (XmppManager.get(this).acceptFriend(jid)) accepted++;
            }
            if (accepted > 0) {
                SuccessCheckView.show(this);
                Toast.makeText(this, R.string.friend_requests_all_accepted, Toast.LENGTH_SHORT).show();
            }
            refresh();
        });
        return card;
    }

    /** Themed dialog with every incoming friend request and per-row actions. */
    private void showFriendRequestsDialog() {
        View content = getLayoutInflater().inflate(R.layout.dialog_friend_requests, null, false);
        final androidx.appcompat.app.AlertDialog dialog =
                com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                        .setView(content).create();
        com.haligali.messenger.ui.modal.AppDialogs.showStyled(dialog);
        com.haligali.messenger.ui.modal.ModalUi.styleCard(content);
        com.haligali.messenger.ui.modal.ModalUi.addCloseButton(
                content.findViewById(R.id.friendRequestsDialogHeader), dialog::dismiss);
        final android.widget.LinearLayout listView = content.findViewById(R.id.friendRequestsList);
        final android.widget.ScrollView scroll = content.findViewById(R.id.friendRequestsScroll);
        final Runnable[] rebuild = new Runnable[1];
        rebuild[0] = () -> {
            java.util.List<String> now = com.haligali.messenger.util.FriendsStore.incoming(this);
            listView.removeAllViews();
            if (now.isEmpty()) {
                dialog.dismiss();
                return;
            }
            for (final String jid : now) {
                View row = getLayoutInflater().inflate(R.layout.item_friend_request_row, null, false);
                final String name = XmppManager.displayName(jid);
                ((TextView) row.findViewById(R.id.invTitle)).setText(name);
                bindInviteAvatar(row, jid, name);
                if (com.haligali.messenger.util.AvatarStore.load(this, jid) == null) {
                    try { XmppManager.get(this).fetchAvatar(jid); } catch (Exception e) { /* optional */ }
                }
                row.findViewById(R.id.invAccept).setOnClickListener(v -> {
                    boolean ok = XmppManager.get(this).acceptFriend(jid);
                    if (ok) {
                        SuccessCheckView.show(this);
                        Toast.makeText(this, R.string.friend_accepted, Toast.LENGTH_SHORT).show();
                    } else {
                        Toast.makeText(this, R.string.invite_accept_failed, Toast.LENGTH_SHORT).show();
                    }
                    refresh();
                    rebuild[0].run();
                });
                row.findViewById(R.id.invDecline).setOnClickListener(v -> {
                    XmppManager.get(this).declineFriend(jid);
                    Toast.makeText(this, R.string.invite_declined, Toast.LENGTH_SHORT).show();
                    refresh();
                    rebuild[0].run();
                });
                listView.addView(row);
            }
            android.view.ViewGroup.LayoutParams lp = scroll.getLayoutParams();
            int maxH = (int) (getResources().getDisplayMetrics().heightPixels * 0.55f);
            lp.height = now.size() > 5 ? maxH : android.view.ViewGroup.LayoutParams.WRAP_CONTENT;
            scroll.setLayoutParams(lp);
        };
        rebuild[0].run();
        dialog.show();
    }

    // ---- XmppListener ----
    @Override public void onConnected(String ownBareJid) { ui.post(() -> { if (me != null) me.setText(getString(R.string.my_jid, XmppManager.displayName(ownBareJid))); }); }
    @Override public void onDisconnected(String reason) {}
    @Override public void onMessage(com.haligali.messenger.model.Msg msg) { ui.post(this::refresh); }
    @Override public void onKeyUpdate(String peer) { ui.post(this::refresh); }
    @Override public void onError(String message) { ui.post(() -> {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
        if (XmppManager.isAuthError(message)) {
            // Saved password no longer works (e.g. changed on the server):
            // drop the user back to the login form instead of spinning forever.
            Intent i = new Intent(this, LoginActivity.class);
            i.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
            startActivity(i);
        }
    }); }
    @Override public void onSocialChanged() { ui.post(this::refresh); }

    private String formatListTime(long ts) {
        if (ts <= 0) return "";
        Calendar now = Calendar.getInstance();
        Calendar then = Calendar.getInstance();
        then.setTimeInMillis(ts);
        if (now.get(Calendar.YEAR) == then.get(Calendar.YEAR)
                && now.get(Calendar.DAY_OF_YEAR) == then.get(Calendar.DAY_OF_YEAR)) {
            return timeFmt.format(new Date(ts));
        }
        Calendar yesterday = Calendar.getInstance();
        yesterday.add(Calendar.DAY_OF_YEAR, -1);
        if (yesterday.get(Calendar.YEAR) == then.get(Calendar.YEAR)
                && yesterday.get(Calendar.DAY_OF_YEAR) == then.get(Calendar.DAY_OF_YEAR)) {
            return getString(R.string.yesterday);
        }
        if (now.get(Calendar.YEAR) == then.get(Calendar.YEAR)) {
            return dayFmt.format(new Date(ts));
        }
        return shortDateFmt.format(new Date(ts));
    }

    // ---- adapter ----

    /**
     * Chat list with two sections: pinned chats first, then all others.
     * A section header is a plain String row; a chat row is a Conversation
     * drawn with item_chat, exactly as before.
     */
    class ConversationAdapter extends BaseAdapter {
        private final java.util.List<Object> rows = new java.util.ArrayList<>();

        ConversationAdapter(Context ctx) {}

        Context getContext() { return ChatsActivity.this; }

        /** Rebuilds the rows: pinned header, pinned chats, all header, rest. */
        void setItems(List<Conversation> items) {
            rows.clear();
            java.util.List<Conversation> pinned = new java.util.ArrayList<>();
            java.util.List<Conversation> rest = new java.util.ArrayList<>();
            for (Conversation c : items) {
                if (c == null) continue;
                if (com.haligali.messenger.util.ChatPins.isPinned(getContext(), c.peer)) pinned.add(c);
                else rest.add(c);
            }
            if (!pinned.isEmpty()) {
                rows.add(getString(R.string.section_pinned));
                rows.addAll(pinned);
                if (!rest.isEmpty()) rows.add(getString(R.string.section_all));
            }
            rows.addAll(rest);
        }

        /** Chat rows only, without the section headers. */
        int chatCount() {
            int n = 0;
            for (Object o : rows) if (o instanceof Conversation) n++;
            return n;
        }

        Conversation conversationAt(int position) {
            if (position < 0 || position >= rows.size()) return null;
            Object o = rows.get(position);
            return o instanceof Conversation ? (Conversation) o : null;
        }

        @Override public int getCount() { return rows.size(); }
        @Override public Object getItem(int position) { return rows.get(position); }
        @Override public long getItemId(int position) { return position; }
        @Override public int getViewTypeCount() { return 2; }
        @Override public int getItemViewType(int position) { return getItem(position) instanceof String ? 0 : 1; }
        @Override public boolean isEnabled(int position) { return getItem(position) instanceof Conversation; }

        private View headerView(String label, View convertView, ViewGroup parent) {
            TextView tv = convertView instanceof TextView ? (TextView) convertView : new TextView(getContext());
            tv.setText(label);
            tv.setTextSize(12f);
            tv.setTextColor(getResources().getColor(R.color.chats_text_muted));
            tv.setPadding(dp(20), dp(14), dp(20), dp(4));
            tv.setTypeface(tv.getTypeface(), android.graphics.Typeface.BOLD);
            tv.setLetterSpacing(0.04f);
            return tv;
        }

        @Override public View getView(int position, View convertView, ViewGroup parent) {
            Object row = getItem(position);
            if (row instanceof String) return headerView((String) row, convertView, parent);
            if (convertView == null)
                convertView = LayoutInflater.from(getContext()).inflate(R.layout.item_chat, parent, false);
            // A recycled row must never keep a previous swipe offset/background.
            if (swipeRow != convertView) {
                cancelSwipeAnimation(convertView);
                resetSwipeRow(convertView);
            }
            Conversation c = (Conversation) row;
            TextView avatar = convertView.findViewById(R.id.avatar);
            ImageView avatarPhoto = convertView.findViewById(R.id.avatarPhoto);
            ImageView presenceDot = convertView.findViewById(R.id.presenceDot);
            TextView title = convertView.findViewById(R.id.title);
            TextView preview = convertView.findViewById(R.id.preview);
            TextView time = convertView.findViewById(R.id.time);
            TextView tag = convertView.findViewById(R.id.tag);
            TextView unreadBadge = convertView.findViewById(R.id.unreadBadge);
            TextView mentionBadge = convertView.findViewById(R.id.mentionBadge);
            TextView memberCountView = convertView.findViewById(R.id.memberCount);
            TextView visibilityBadge = convertView.findViewById(R.id.visibilityBadge);
            ImageView muteIcon = convertView.findViewById(R.id.muteIcon);
            boolean muted = com.haligali.messenger.util.MuteStore.isMuted(getContext(), c.peer);
            if (muteIcon != null) muteIcon.setVisibility(muted ? View.VISIBLE : View.GONE);
            ImageView pinIcon = convertView.findViewById(R.id.pinIcon);
            boolean pinned = com.haligali.messenger.util.ChatPins.isPinned(getContext(), c.peer);
            if (pinIcon != null) {
                pinIcon.setVisibility(pinned ? View.VISIBLE : View.GONE);
                if (pinned && pinIcon.getTag() == null) {
                    pinIcon.setTag("pulsed");
                    android.animation.ObjectAnimator anim = android.animation.ObjectAnimator.ofPropertyValuesHolder(pinIcon,
                            android.animation.PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.25f, 1f),
                            android.animation.PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.25f, 1f));
                    anim.setDuration(700);
                    anim.setRepeatCount(2);
                    anim.start();
                }
            }

            // Discord-style shapes: groups and channels are communities, so they
            // get a rounded square; people (direct chats) stay round.
            boolean squircle = c.type == com.haligali.messenger.model.ChatType.CHANNEL
                    || c.type == com.haligali.messenger.model.ChatType.GROUP;
            int avatarShape = squircle ? R.drawable.bg_avatar_squircle : R.drawable.avatar_bg;
            if (avatar != null) avatar.setBackgroundResource(avatarShape);
            if (avatarPhoto != null) avatarPhoto.setBackgroundResource(avatarShape);

            if (c.type == com.haligali.messenger.model.ChatType.FAVORITES) {
                avatarPhoto.setImageResource(R.drawable.ic_star);
                avatarPhoto.setVisibility(View.VISIBLE);
                avatar.setVisibility(View.GONE);
            } else {
                // Two-letter monogram fills the circle when there is no photo.
                String letter;
                if (c.isShop) {
                    letter = "🛍";
                } else if (c.title.isEmpty()) {
                    letter = "?";
                } else {
                    String t = XmppManager.displayName(c.title).trim();
                    while (t.startsWith("@")) t = t.substring(1).trim();
                    if (t.codePointCount(0, t.length()) >= 2) {
                        letter = t.substring(0, t.offsetByCodePoints(0, 2)).toUpperCase(Locale.getDefault());
                    } else {
                        letter = t.toUpperCase(Locale.getDefault());
                    }
                    if (letter.isEmpty()) letter = "?";
                }
                avatar.setText(letter);
                avatar.setTextSize(letter.codePointCount(0, letter.length()) >= 2 && !c.isShop ? 13f : 18f);
                // Уникальный цвет по собеседнику: список перестаёт быть «зелёной стеной».
                com.haligali.messenger.util.AvatarPalette.tint(avatar, getContext(), c.peer);
                android.graphics.Bitmap av = c.isShop ? null
                        : com.haligali.messenger.util.AvatarStore.load(getContext(), c.peer);
                int sysAvatar = c.isShop ? 0
                        : com.haligali.messenger.util.AvatarStore.systemBotAvatarRes(c.peer);
                if (av != null) {
                    if (!com.haligali.messenger.util.AvatarStore.setImage(avatarPhoto, getContext(), c.peer)) {
                        avatarPhoto.setImageBitmap(av);
                    }
                    avatarPhoto.setVisibility(View.VISIBLE);
                    avatar.setVisibility(View.GONE);
                } else if (sysAvatar != 0) {
                    // Official bots keep their bundled photo in the chat list too.
                    avatarPhoto.setImageResource(sysAvatar);
                    avatarPhoto.setVisibility(View.VISIBLE);
                    avatar.setVisibility(View.GONE);
                } else {
                    avatarPhoto.setVisibility(View.GONE);
                    avatar.setVisibility(View.VISIBLE);
                }
                // Room photos live on the server now; pull them into the cache
                // so release installs and other devices stop showing bare letters.
                if ((c.type == com.haligali.messenger.model.ChatType.CHANNEL
                        || c.type == com.haligali.messenger.model.ChatType.GROUP)
                        && XmppManager.get(getContext()).roomPhotoNeedsSync(c.peer)) {
                    try { XmppManager.get(getContext()).fetchRoomAvatar(c.peer); }
                    catch (Throwable ignored) {}
                }
            }
            // Presence dot on the avatar: only direct chats, never for stores.
            if (presenceDot != null) {
                String st = null;
                if (c.type == com.haligali.messenger.model.ChatType.DIRECT && !c.isShop) {
                    st = com.haligali.messenger.data.ChatStore.getStatus(c.peer);
                }
                if (com.haligali.messenger.data.ChatStore.STATUS_ONLINE.equals(st)) {
                    presenceDot.setImageResource(R.drawable.status_online);
                    presenceDot.setVisibility(View.VISIBLE);
                } else if (com.haligali.messenger.data.ChatStore.STATUS_AWAY.equals(st)) {
                    presenceDot.setImageResource(R.drawable.status_away);
                    presenceDot.setVisibility(View.VISIBLE);
                } else {
                    presenceDot.setVisibility(View.GONE);
                }
            }
            // Всегда человеческое имя: @username/JID в списке чатов не показываем.
            String titleText = XmppManager.displayName(c.title.isEmpty() ? c.peer : c.title);
            int audience = (c.type == com.haligali.messenger.model.ChatType.CHANNEL
                    || c.type == com.haligali.messenger.model.ChatType.GROUP)
                    ? memberCounts.getOrDefault(c.peer, 0) : 0;
            String previewText = c.lastMessage == null ? "" : RichText.toPlain(
                    com.haligali.messenger.util.Poll.preview(c.lastMessage)).replace('\n', ' ');
            if (previewText.indexOf('\u0001') >= 0) {
                // Служебный маркер стикера («📷\u0001HGSTK1») в списке не показываем.
                previewText = getString(R.string.att_sticker);
            }
            if (com.haligali.messenger.ui.MessageAdapter.isDecryptPlaceholderText(previewText)) {
                // Технический текст «не удалось расшифровать» остаётся в самом
                // сообщении (там по нему можно обновить ключ), а в списке чатов
                // показываем спокойную подпись, как в Telegram.
                previewText = getString(R.string.chat_preview_encrypted);
            }
            // A channel subscriber never types or keeps drafts: show the audience size instead.
            boolean typing = c.type != com.haligali.messenger.model.ChatType.CHANNEL
                    && com.haligali.messenger.data.ChatStore.isTyping(c.peer);
            if (typing) previewText = getString(R.string.chat_typing_subtitle);
            String draft = c.type != com.haligali.messenger.model.ChatType.CHANNEL
                    ? com.haligali.messenger.util.DraftStore.get(getContext(), c.peer) : null;
            if (!typing && draft != null && !draft.trim().isEmpty()) {
                previewText = getString(R.string.draft_prefix, RichText.toPlain(draft).replace('\n', ' ').trim());
            }
            if (audience > 0) {
                String countText = getResources().getQuantityString(
                        c.type == com.haligali.messenger.model.ChatType.CHANNEL
                                ? R.plurals.channel_subscribers_count
                                : R.plurals.channel_members_count, audience, audience);
                previewText = previewText.isEmpty() ? countText : countText + " · " + previewText;
            }
            // Keep list previews calm: drop the loud warning glyph, keep the text.
            previewText = previewText.replaceFirst("^[\\s\\u26A0\\uFE0F\\u2757]+", "").trim();
            String timeText = formatListTime(c.lastTimestamp);
            // 10.1.2/10.1.3: явный статус комнаты в списке (удалена/бан).
            boolean roomDeleted = com.haligali.messenger.data.RoomStatusStore.isDeleted(c.peer);
            boolean roomBanned = !roomDeleted && com.haligali.messenger.data.RoomStatusStore.isBanned(c.peer);
            if (roomDeleted) {
                title.setTextColor(getResources().getColor(R.color.chats_text_muted));
                title.setPaintFlags(title.getPaintFlags() | android.graphics.Paint.STRIKE_THRU_TEXT_FLAG);
                preview.setTextColor(getResources().getColor(R.color.chats_text_muted));
                previewText = getString(R.string.room_deleted_label);
                titleText = titleText; // keep name visible but struck through
            } else if (roomBanned) {
                title.setTextColor(getResources().getColor(R.color.chats_text_muted));
                title.setPaintFlags(title.getPaintFlags() & (~android.graphics.Paint.STRIKE_THRU_TEXT_FLAG));
                preview.setTextColor(getResources().getColor(R.color.chats_text_muted));
                previewText = getString(R.string.room_banned_label);
            } else {
                title.setTextColor(getResources().getColor(R.color.chats_text_primary));
                title.setPaintFlags(title.getPaintFlags() & (~android.graphics.Paint.STRIKE_THRU_TEXT_FLAG));
                preview.setTextColor(getResources().getColor(R.color.chats_text_secondary));
            }

            title.setText(titleText);
            preview.setText(previewText);
            time.setText(timeText);
            applyTag(tag, c.type, c.peer);
            com.haligali.messenger.util.ChatVisibility.bind(visibilityBadge, getContext(), c.peer, c.type);
            int unread = com.haligali.messenger.data.ChatStore.unreadCount(c.peer);
            int mentionCount = com.haligali.messenger.data.ChatStore.mentionCount(c.peer);
            if (unread > 0) {
                unreadBadge.setVisibility(View.VISIBLE);
                unreadBadge.setText(unread > 99 ? "99+" : String.valueOf(unread));
                // Telegram-приём: у непрочитанного чата время и превью подсвечены акцентом,
                // а имя набрано жирным; прочитанные — спокойным средним весом.
                time.setTextColor(getResources().getColor(R.color.hg_primary_text));
                if (!roomDeleted && !roomBanned) {
                    preview.setTextColor(getResources().getColor(R.color.chats_text_primary));
                }
                title.setTypeface(androidx.core.content.res.ResourcesCompat.getFont(getContext(), R.font.inter_bold));
            } else {
                unreadBadge.setVisibility(View.GONE);
                time.setTextColor(getResources().getColor(R.color.chats_text_muted));
                title.setTypeface(androidx.core.content.res.ResourcesCompat.getFont(getContext(), R.font.inter_medium));
            }
            // A peer typing is "live" news: tint the preview even on a read chat.
            if (typing && unread == 0 && !roomDeleted && !roomBanned) {
                preview.setTextColor(getResources().getColor(R.color.hg_primary_text));
            }
            if (mentionCount > 0 && unread > 0) {
                mentionBadge.setVisibility(View.VISIBLE);
                mentionBadge.setText("@" + (mentionCount > 99 ? "99+" : String.valueOf(mentionCount)));
            } else {
                mentionBadge.setVisibility(View.GONE);
            }

            // Audience size lives in the preview line now; the right column
            // keeps only time, mute and unread.
            if (memberCountView != null) memberCountView.setVisibility(View.GONE);

            StringBuilder cd = new StringBuilder(titleText);
            if (!previewText.isEmpty()) cd.append(", ").append(previewText);
            if (!timeText.isEmpty()) cd.append(", ").append(timeText);
            if (unread > 0) cd.append(", ").append(getString(R.string.unread_count, unread));
            if (typing) cd.append(", ").append(getString(R.string.chat_typing_subtitle));
            if (c.encrypted) cd.append(", ").append(getString(R.string.encrypted_lock));
            if (muted) cd.append(", ").append(getString(R.string.muted_chat));
            if (pinned) cd.append(", ").append(getString(R.string.pinned_chat));
            convertView.setContentDescription(cd.toString());
            return convertView;
        }

        private void applyTag(TextView tag, com.haligali.messenger.model.ChatType type, String peer) {
            if (tag == null) return;
            if (com.haligali.messenger.util.Usernames.isBot(peer)) {
                tag.setText(getString(R.string.tag_bot));
                tag.setTextColor(getResources().getColor(R.color.hg_tag_bot_text, null));
                tag.setBackgroundResource(R.drawable.bg_chat_tag_bot);
                tag.setVisibility(View.VISIBLE);
                return;
            }
            com.haligali.messenger.model.ChatType t = type != null
                    ? type : com.haligali.messenger.model.ChatType.DIRECT;
            if (t == com.haligali.messenger.model.ChatType.DIRECT) {
                tag.setText(getString(R.string.tag_chat));
                tag.setTextColor(getResources().getColor(R.color.hg_tag_chat_text, null));
                tag.setBackgroundResource(R.drawable.bg_chat_tag_chat);
                tag.setVisibility(View.VISIBLE);
                return;
            }
            // Groups/channels keep the visibility pill; other types have no tag.
            tag.setVisibility(View.GONE);
        }
    }

    private Class<? extends AppCompatActivity> chatActivityClass() {
        // We use ChatKit for the conversation screen.
        return ChatKitChatActivity.class;
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleDeepLink(intent);
        // Возврат на главный экран чатов: показываем начало списка под виджетами/фильтрами.
        resetChatsScrollToTop();
    }

    /** Сбрасывает скролл к первому чату, чтобы список начинался под виджетами и фильтрами. */
    private void resetChatsScrollToTop() {
        if (list == null) return;
        list.post(() -> {
            if (list == null) return;
            list.setSelection(0);
        });
    }

    /** Ask before a deep link joins a channel (audit #21): links are
     *  untrusted input, joining stays one explicit tap away. */
    private void confirmDeeplinkJoin(String roomName, Runnable onConfirm) {
        Runnable show = () -> com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                .setTitle(R.string.deeplink_join_confirm_title)
                .setMessage(getString(R.string.deeplink_join_confirm, roomName))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.deeplink_join_button, (d, w) -> onConfirm.run())
                .show();
        android.view.View decor = getWindow() != null ? getWindow().getDecorView() : null;
        if (decor != null) decor.post(show);
        else show.run();
    }

    private void openSpaceDeepLink(String rawSlug, String token) {
        String slug = com.haligali.messenger.util.Usernames.spaceSlug(rawSlug);
        if (!com.haligali.messenger.util.Usernames.isValidSpaceSlug(slug)) return;
        CommunityStore.Community existing = CommunityStore.bySlug(this, slug);
        if (existing != null) {
            startActivity(CommunityActivity.intent(this, existing.id));
            return;
        }
        new Thread(() -> {
            org.json.JSONObject preview = com.haligali.messenger.util.SpaceCloudSync
                    .preview(getApplicationContext(), slug, token);
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (preview == null) {
                    Toast.makeText(this, R.string.community_join_failed, Toast.LENGTH_LONG).show();
                    return;
                }
                String name = preview.optString("name", "@" + slug);
                String desc = preview.optString("description", "").trim();
                org.json.JSONArray peers = preview.optJSONArray("peers");
                int count = peers == null ? 0 : peers.length();
                boolean needsApproval = "approval".equals(preview.optString("joinMode", "open"));
                String previewMessage = getString(R.string.community_join_preview, count);
                if (!desc.isEmpty()) previewMessage = desc + "\n\n" + previewMessage;
                com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                        .setTitle(getString(R.string.community_join_title, name))
                        .setMessage(previewMessage)
                        .setNegativeButton(android.R.string.cancel, null)
                        .setPositiveButton(needsApproval ? R.string.community_request_join
                                : R.string.community_join, (d, w) -> new Thread(() -> {
                            org.json.JSONObject response = com.haligali.messenger.util.SpaceCloudSync
                                    .requestJoin(getApplicationContext(), slug, token);
                            org.json.JSONObject space = response == null ? null
                                    : response.optJSONObject("space");
                            boolean pending = response != null && space != null
                                    && (response.optBoolean("pending", false)
                                    || space.optBoolean("pending", false));
                            final CommunityStore.Community joined = !pending && space != null
                                    ? CommunityStore.mergeRemote(getApplicationContext(), space) : null;
                            runOnUiThread(() -> {
                                if (isFinishing() || isDestroyed()) return;
                                if (pending) {
                                    Toast.makeText(this, R.string.community_join_requested,
                                            Toast.LENGTH_LONG).show();
                                } else if (joined == null) {
                                    Toast.makeText(this, R.string.community_join_failed, Toast.LENGTH_LONG).show();
                                } else {
                                    startActivity(CommunityActivity.intent(this, joined.id));
                                }
                            });
                        }, "space-join").start())
                        .show();
            });
        }, "space-preview").start();
    }

    /** hydra:// and https://hydrachat.online deep links, including shared spaces. */
    private void handleDeepLink(Intent intent) {
        if (intent == null || intent.getData() == null) return;
        try {
            android.net.Uri uri = intent.getData();
            String host = uri.getHost();
            String path = uri.getPath() == null ? "" : uri.getPath();
            if ("my_space".equalsIgnoreCase(host)) {
                String slug = path.replaceFirst("^/", "").split("/", 2)[0];
                openSpaceDeepLink(slug, uri.getQueryParameter("t"));
                return;
            }
            // Sticker packs: hydra://stickerpack?id=... (published) or ?d=...
            if ("stickerpack".equalsIgnoreCase(host)) {
                // Log shape only, never the query: ?d= carries a base64 pack
                // payload and ?t= an invite token (audit #22).
                com.haligali.messenger.util.DiagLog.i("DEEPLINK",
                        "stickerpack link " + uri.getScheme() + "://" + host + path);
                StickerPreview.showLink(this, uri.toString(), null);
                return;
            }
            if ("download".equalsIgnoreCase(host) || "/download".equals(path)) {
                startActivity(new Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://hydrachat.online/")));
                return;
            }
            String[] seg = path.split("/");
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(java.util.Locale.ROOT);
            boolean hydraScheme = "hydra".equals(scheme) || "haligali".equals(scheme);
            String section;
            String arg;
            boolean rootShort;
            if (hydraScheme) {
                // Authority form: hydra://<section>/<name> (c, u, b, join, app, emoji, sticker…).
                // Path form: hydra:///c/<name> (legacy/hostless).
                String h = host == null ? "" : host.toLowerCase(java.util.Locale.ROOT);
                boolean authoritySection = h.equals("c") || h.equals("join") || h.equals("chat")
                        || h.equals("u") || h.equals("b") || h.equals("s") || h.equals("app")
                        || h.equals("a") || h.equals("emoji") || h.equals("e") || h.equals("sticker")
                        || h.equals("share");
                if (authoritySection && seg.length > 1) {
                    section = h;
                    arg = seg[1];
                } else {
                    section = seg.length > 1 ? seg[1] : "";
                    arg = seg.length > 2 ? seg[2] : "";
                }
                rootShort = true;
            } else {
                section = seg.length > 1 ? seg[1] : "";
                arg = seg.length > 2 ? seg[2] : "";
                rootShort = seg.length < 3;
                // Short root links: https://hydrachat.online/<name>_channel|_group|_bot|_app
                // and https://hydrachat.online/<username>, plus subdomain links.
                if ((section.isEmpty() || arg.isEmpty())
                        && (scheme.equals("http") || scheme.equals("https"))) {
                    com.haligali.messenger.util.EntityLinks.Entity e =
                            com.haligali.messenger.util.EntityLinks.find(uri.toString());
                    if (e != null) {
                        section = e.section;
                        arg = e.name;
                        rootShort = true;
                    }
                }
            }
            // Короткий /<id> без суффикса может быть id мини-приложения (bridge, max_web).
            if (rootShort && "u".equals(section) && !arg.isEmpty()
                    && com.haligali.messenger.miniapp.MiniAppRegistry.INSTANCE.byId(arg) != null) {
                section = "app";
            }
            if (section.isEmpty()) return;
            if ("my_space".equals(section) && !arg.isEmpty()) {
                openSpaceDeepLink(arg, uri.getQueryParameter("t"));
            } else if (("app".equals(section) || "a".equals(section)) && !arg.isEmpty()) {
                String appId = arg.replaceAll("[^A-Za-z0-9_.-]", "");
                if (!appId.isEmpty()) com.haligali.messenger.miniapp.MiniAppRegistry.INSTANCE.open(this, appId);
            } else if (("sticker".equals(section) || "s".equals(section)
                    || "emoji".equals(section) || "e".equals(section)) && !arg.isEmpty()) {
                openStickerOrEmojiPack(arg);
            } else if ("c".equals(section) && !arg.isEmpty()) {
                final String roomName = arg.toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z0-9._-]", "");
                if (roomName.isEmpty()) return;
                final String room = roomName + "@conference.localhost";
                // Confirm first (audit #21): a link must not silently join
                // the user into an arbitrary/public channel.
                confirmDeeplinkJoin(roomName, () -> {
                    new Thread(() -> { try { XmppManager.get(ChatsActivity.this).acceptChannelInvite(room, com.haligali.messenger.model.ChatType.CHANNEL); } catch (Throwable ignored) {} }, "deeplink-join").start();
                    Intent i = new Intent(ChatsActivity.this, ChatKitChatActivity.class);
                    i.putExtra(ChatActivity.EXTRA_PEER, room);
                    i.putExtra(ChatActivity.EXTRA_TITLE, roomName);
                    startActivity(i);
                });
            } else if ("join".equals(section) && !arg.isEmpty()) {
                final String roomName = arg.toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z0-9._-]", "");
                if (roomName.isEmpty()) return;
                final String room = roomName + "@conference.localhost";
                final String inviteToken = uri.getQueryParameter("t");
                confirmDeeplinkJoin(roomName, () -> new Thread(() -> {
                    int outcome = 2; // 0 joined, 1 request sent, 2 failed
                    try {
                        XmppManager xm = XmppManager.get(ChatsActivity.this);
                        String status = (inviteToken != null && !inviteToken.trim().isEmpty())
                                ? xm.redeemServerInvite(room, inviteToken.trim()) : "";
                        if ("pending".equals(status)) {
                            outcome = 1;
                        } else {
                            // Approved (membership already granted server-side),
                            // or no/bad token: joining still works for open
                            // rooms and fails cleanly for members-only ones.
                            outcome = xm.acceptChannelInvite(room) ? 0 : 2;
                        }
                    } catch (Throwable ignored) { outcome = 2; }
                    final int o = outcome;
                    runOnUiThread(() -> Toast.makeText(ChatsActivity.this,
                            o == 0 ? R.string.channel_joined
                                    : o == 1 ? R.string.channel_link_pending_sent
                                    : R.string.deeplink_join_failed,
                            Toast.LENGTH_SHORT).show());
                }, "deeplink-join").start());
            } else if (("chat".equals(section) || "u".equals(section) || "b".equals(section)) && !arg.isEmpty()) {
                String user = arg.split("@")[0].toLowerCase(java.util.Locale.ROOT)
                        .replaceAll("[^a-z0-9._-]", "");
                if (user.isEmpty()) return;
                final String jid = user + "@localhost";
                final String title = XmppManager.displayName(jid);
                new Thread(() -> {
                    boolean exists;
                    try {
                        exists = XmppManager.get(ChatsActivity.this).userExists(jid);
                    } catch (Throwable t) {
                        com.haligali.messenger.util.DiagLog.w("DEEPLINK", "user exists check failed: " + t);
                        exists = false;
                    }
                    if (!exists) {
                        runOnUiThread(() -> Toast.makeText(ChatsActivity.this,
                                Str.get(R.string.err_user_not_found), Toast.LENGTH_SHORT).show());
                        return;
                    }
                    runOnUiThread(() -> {
                        Intent i = new Intent(ChatsActivity.this, chatActivityClass());
                        i.putExtra(ChatActivity.EXTRA_PEER, jid);
                        i.putExtra(ChatActivity.EXTRA_TITLE, title);
                        startActivity(i);
                    });
                }, "deeplink-user").start();
            } else if ("share".equals(section)) {
                String text = uri.getQueryParameter("text");
                if (text != null && !text.isEmpty()) {
                    if (text.length() > 10000) text = text.substring(0, 10000);
                    android.content.ClipboardManager cm = (android.content.ClipboardManager)
                            getSystemService(android.content.Context.CLIPBOARD_SERVICE);
                    if (cm != null) cm.setPrimaryClip(android.content.ClipData.newPlainText("hydra", text));
                    Toast.makeText(this, R.string.deeplink_copied, Toast.LENGTH_SHORT).show();
                }
            }
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("DEEPLINK", "handle failed: " + t);
        }
    }

    /** Open a sticker or emoji pack from hydra://sticker/<name>, /emoji/<name> or /s/<id>. */
    private void openStickerOrEmojiPack(String raw) {
        String clean = raw == null ? "" : raw.replaceAll("[^A-Za-z0-9_-]", "");
        if (clean.isEmpty()) return;
        try {
            com.haligali.messenger.util.StickerStore.Pack local =
                    com.haligali.messenger.util.StickerStore.findPackByName(this, clean);
            if (local != null) {
                StickerPreview.present(this, local, null);
                return;
            }
        } catch (Throwable ignored) {}
        StickerPreview.showLink(this, "hydra://stickerpack?id=" + clean, null);
    }

    private void closeStoreObserver() {
        ui.removeCallbacks(refreshSearch);
        if (storeObserver != null) {
            try { storeObserver.close(); } catch (Throwable ignored) {}
            storeObserver = null;
        }
    }
}
