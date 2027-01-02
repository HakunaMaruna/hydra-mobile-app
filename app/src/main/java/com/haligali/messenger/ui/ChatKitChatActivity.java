package com.haligali.messenger.ui;

import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.MediaRecorder;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;
import android.widget.Button;
import android.view.WindowManager;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.haligali.messenger.R;
import com.haligali.messenger.XmppManager;
import com.haligali.messenger.data.ChatStore;
import com.haligali.messenger.model.Msg;
import com.haligali.messenger.util.MediaStore;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Main chat screen (kept class name for manifest/routes).
 * Uses a simple RecyclerView adapter (not ChatKit) so we can render voice/media bubbles.
 */
public class ChatKitChatActivity extends BaseActivity implements XmppManager.XmppListener {

    public static final String EXTRA_PEER = "peer";
    /** Optional post to scroll to, used by the wall feed. */
    public static final String EXTRA_FOCUS_ID = "focus_msg";
    public static final String EXTRA_TITLE = "title";
    /** True when the user opened this room via an invite link (public or private). */
    public static final String EXTRA_INVITE_LINK = "invite_link";
    /** Shared payload injected by {@link ShareActivity}. */
    public static final String EXTRA_SHARE_TEXT = "hg_share_text";
    public static final String EXTRA_SHARE_STREAMS = "hg_share_streams";
    public static final String EXTRA_SHARE_TYPE = "hg_share_type";

    private String peer;
    private boolean silentPost = false;
    private String titleBase;
    /** True when the user opened this room via an invite link. */
    private boolean inviteLink = false;
    /** Guard against rapid Join button show/hide flicker from async permission checks. */
    private volatile boolean joinBarShown = false;
    // 10.1.3: показываем явный бан-диалог один раз за открытие комнаты.
    private volatile boolean banNoticeShown = false;
    private XmppManager xmpp;
    private MessageSender sender;
    private ReactionManager reactionManager;
    private ThreadManager threadManager;
    /** Reactive store subscription (2.2.3); closed in onPause/onStop. */
    private AutoCloseable storeObserver;
    private MessageAdapter adapter;
    private RecyclerView list;
    private EditText input;
    private RichTextPanel richPanel;
    private ImageButton muteButton;
    /** Microphone permission launcher for an outgoing call. */
    private androidx.activity.result.ActivityResultLauncher<String> callPermissionLauncher;
    /** Peer waiting for the microphone permission result. */
    private String pendingCallPeer;
    /** Cached audience size (subscribers for a channel, members for a group). */
    private volatile int roomAudienceCount = -1;
    /** Known members with a live presence status (online or away) in this room. */
    private volatile int roomOnlineCount = 0;
    private volatile String roomAudiencePeer = null;
    private volatile boolean roomAudienceFetching = false;
    /** Sender role (owner/admin/moderator) per lowercase JID, for colored names. */
    private volatile java.util.Map<String, String> roomAuthorRoles = java.util.Collections.emptyMap();
    /** Shown when the other side turned encryption off. */
    private View encBanner;
    /** Shown in a direct chat when the peer's OMEMO key changed. */
    private View keyChangeBanner;
    /** True while the room banner's quick OMEMO toggle is running. */
    private boolean roomOmemoBusy = false;
    private View jumpBottom;
    /** Unread count captured on resume, before the chat is marked read. */
    private int pendingUnread = 0;
    private boolean pendingUnreadCaptured = false;
    private boolean archiveResyncTried;
    /** OWNER / ADMIN / SUBSCRIBER of the current channel; empty when unknown. */
    private volatile String channelRole = "";
    private volatile long lastPermsRetryMs = 0L;
    private long lastComposingSent = 0;
    /** Suppress message-action menus right after the screen appears: a stray
     *  press from the previous screen (or a framework long-press delivered
     *  before the first frame) used to pop the menu on channel entry. */
    private long menuBlockUntilUptime = 0;
    /** Currently shown message action sheet; a new long-press replaces it. */
    private MessageActionSheet activeMenu;
    private View recordingBar;

    private TextView recordTimer;
    private TextView recordHint;
    private ImageButton sendBtn;
    private View botStartBar;
    private View botFatherAppBar;
    private View botCommandBar;
    private android.widget.LinearLayout botCommandList;
    private final Handler ui = new Handler(Looper.getMainLooper());
    /** Волна из трёх точек в шапке, пока собеседник печатает. */
    private TypingDotsView typingDotsView;
    private final java.util.concurrent.atomic.AtomicBoolean refreshPending = new java.util.concurrent.atomic.AtomicBoolean(false);
    private final Runnable refreshRunnable = () -> { refreshPending.set(false); refresh(); };

    // Mini-apps and widgets attached to this channel/group (server-side list).
    private volatile java.util.List<com.haligali.messenger.miniapp.CatalogApi.CatalogItem> roomApps =
            new java.util.ArrayList<>();
    private volatile java.util.List<com.haligali.messenger.miniapp.CatalogApi.CatalogItem> roomWidgets =
            new java.util.ArrayList<>();
    private volatile long roomAppsFetchedAt = 0L;
    private volatile boolean roomAppsLoading = false;
    private final Runnable trustListener = () -> ui.post(() -> updateKeyChangeBanner());

    // recording state
    private MediaRecorder recorder;
    private File recordFile;
    private boolean recording = false;
    private boolean recordLocked = false;
    private boolean recordPreview = false;
    private File recordPreviewFile = null;
    private long recordPreviewDur = 0;
    private String recordPreviewWave = "";
    private boolean recordPaused = false;
    private long recordStartMs = 0;
    private long recordPausedAccumMs = 0;
    private long recordPauseStartedMs = 0;
    private ImageButton recordPauseBtn;
    private ImageButton recordDeleteBtn;
    private ImageButton recordLockBtn;
    private com.haligali.messenger.ui.WaveformView recordWave;
    private final List<Integer> recordAmps = new ArrayList<>();
    private final java.util.List<MentionCandidate> mentionCandidates = new java.util.ArrayList<>();
    /** Last silent placeholder retry per peer (30s throttle, no toast). */
    private final java.util.HashMap<String, Long> autoDecryptRetryAt = new java.util.HashMap<>();

    /** Candidate for @ autocomplete with type info. */
    private static class MentionCandidate {
        final String name;
        final int type; // 0=USER, 1=CHANNEL, 2=GROUP, 3=BOT
        MentionCandidate(String n, int t) { name = n; type = t; }
    }
    /** Fingerprint of the rendered thread: store ticks that change nothing skip the diff. */
    private String lastRenderedSignature = null;
    private String lastRenderedLastId = null;
    private final java.util.ArrayList<String> pinnedIds = new java.util.ArrayList<>();
    private String pinnedSignature = null;
    private String pinnedShownId = null;
    /**
     * Индекс текущего отображаемого закрепа (0 = самый новый).
     * Изменяется свайпом по панели и сбрасывается при смене чата/списка закрепов.
     */
    private int pinnedCurrentIndex = 0;
    /** Swipe-хелпер для навигации по закрепам (горизонтальный свайп). */
    private PinnedBarSwipeHelper pinnedSwipeHelper = null;
    /** Refreshes the strip when pins change locally or arrive from server sync. */
    private final Runnable pinnedStoreListener = () -> runOnUiThread(() -> {
        if (!isFinishing() && !isDestroyed()) refreshPinnedBar();
    });
    private final Runnable recordTick = new Runnable() {
        @Override public void run() {
            if (!recording) return;
            long now = SystemClock.elapsedRealtime();
            long elapsed = (recordPaused ? recordPauseStartedMs : now) - recordStartMs - recordPausedAccumMs;
            if (elapsed < 0) elapsed = 0;
            recordTimer.setText(formatDur(elapsed));
            try {
                if (!recordPaused) {
                    int amp = recorder != null ? recorder.getMaxAmplitude() : 0;
                    int v = Math.min(100, (int) (Math.sqrt(Math.max(0, amp)) / 1.8));
                    recordAmps.add(v);
                }
            } catch (Throwable ignored) { if (!recordPaused) recordAmps.add(10); }
            if (recordWave != null) {
                float[] s = new float[recordAmps.size()];
                for (int i = 0; i < s.length; i++) s[i] = recordAmps.get(i) / 100f;
                recordWave.setSamples(s);
            }
            View dot = findViewById(R.id.recordDot);
            if (dot != null) {
                if (recordPaused) {
                    dot.animate().cancel();
                    dot.setAlpha(1f);
                } else {
                    long phase = (elapsed / 800) % 2;
                    float target = phase == 0 ? 1f : 0.25f;
                    if (Math.abs(dot.getAlpha() - target) > 0.05f) {
                        dot.animate().alpha(target).setDuration(450).start();
                    }
                }
            }
            ui.postDelayed(this, 200);
        }
    };

    private Uri pendingCameraUri;
    private File pendingCameraFile;
    private static final int REQ_CAMERA_LEGACY = 4711;
    private static final int REQ_CAMERA_PERM = 4712;
    private final ActivityResultLauncher<String> pickImage =
            registerForActivityResult(new ActivityResultContracts.GetContent(), uri -> { if (uri != null) onMediaPicked(uri, MediaStore.KIND_IMAGE); });
    private final ActivityResultLauncher<String> pickVideo =
            registerForActivityResult(new ActivityResultContracts.GetContent(), uri -> { if (uri != null) onMediaPicked(uri, MediaStore.KIND_VIDEO); });
    private final ActivityResultLauncher<String> pickAudio =
            registerForActivityResult(new ActivityResultContracts.GetContent(), uri -> { if (uri != null) onMediaPicked(uri, MediaStore.KIND_AUDIO); });
    private final ActivityResultLauncher<String[]> pickFile =
            registerForActivityResult(new ActivityResultContracts.OpenDocument(), uri -> {
                if (uri == null) return;
                String detected = MediaStore.KIND_FILE;
                try { detected = kindForMime(getContentResolver().getType(uri)); } catch (Throwable ignored) {}
                onMediaPicked(uri, detected);
            });
    private Uri pendingZipUri;
    private android.widget.TextView packZipNameView;
    private final ActivityResultLauncher<String[]> pickStickerZip =
            registerForActivityResult(new ActivityResultContracts.OpenDocument(), uri -> {
                if (uri == null) return;
                pendingZipUri = uri;
                if (packZipNameView != null) {
                    String name = uri.getLastPathSegment();
                    try {
                        android.database.Cursor c = getContentResolver().query(uri,
                                new String[]{android.provider.OpenableColumns.DISPLAY_NAME}, null, null, null);
                        if (c != null) {
                            try { if (c.moveToFirst()) name = c.getString(0); } finally { c.close(); }
                        }
                    } catch (Throwable ignored) {}
                    packZipNameView.setText(name);
                    packZipNameView.setVisibility(android.view.View.VISIBLE);
                }
            });
    private final ActivityResultLauncher<Uri> takePhoto =
            registerForActivityResult(new ActivityResultContracts.TakePicture(), ok -> {
                if (!ok) return;
                if (pendingCameraFile != null && pendingCameraFile.exists() && pendingCameraFile.length() > 0
                        && pendingCameraUri != null) {
                    onMediaPicked(pendingCameraUri, MediaStore.KIND_IMAGE);
                } else {
                    com.haligali.messenger.util.DiagLog.w("CAMERA", "TakePicture ok but file missing/empty");
                }
            });
    private java.util.List<Uri> previewSelected;
    private Runnable previewRefresh;
    private boolean previewAppendMode;

    private final ActivityResultLauncher<String> pickImages =
            registerForActivityResult(new ActivityResultContracts.GetMultipleContents(), uris -> {
                com.haligali.messenger.util.DiagLog.i("UI", "pickImages result count=" + (uris == null ? "null" : uris.size()));
                boolean append = previewAppendMode;
                previewAppendMode = false;
                if (uris == null || uris.isEmpty()) return;
                if (append && previewSelected != null) {
                    int room = MediaStore.MAX_ALBUM_PHOTOS - previewSelected.size();
                    boolean overflow = false;
                    int added = 0;
                    for (Uri uri : uris) {
                        if (uri == null) continue;
                        if (added >= room) { overflow = true; break; }
                        try { getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION); } catch (Exception ignored) {}
                        previewSelected.add(uri);
                        added++;
                    }
                    if (overflow || uris.size() > room) {
                        Toast.makeText(this, getString(R.string.attach_limit_photos, MediaStore.MAX_ALBUM_PHOTOS), Toast.LENGTH_SHORT).show();
                    }
                    if (previewRefresh != null) previewRefresh.run();
                    return;
                }
                int n = Math.min(MediaStore.MAX_ALBUM_PHOTOS, uris.size());
                java.util.ArrayList<Uri> picked = new java.util.ArrayList<>();
                for (int i = 0; i < n; i++) {
                    Uri uri = uris.get(i);
                    if (uri == null) continue;
                    try { getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION); } catch (Throwable ignored) {}
                    picked.add(uri);
                }
                if (uris.size() > MediaStore.MAX_ALBUM_PHOTOS) Toast.makeText(this, getString(R.string.attach_limit_photos, MediaStore.MAX_ALBUM_PHOTOS), Toast.LENGTH_SHORT).show();
                // Gallery picks go through the same preview + caption step as the camera.
                if (!picked.isEmpty()) showMediaPreview(picked, MediaStore.KIND_IMAGE);
            });
    private final ActivityResultLauncher<String> requestAudioPerm =
            registerForActivityResult(new ActivityResultContracts.RequestPermission(), granted -> {
                if (granted) startRecording();
                else Toast.makeText(this, R.string.err_mic_permission, Toast.LENGTH_SHORT).show();
            });

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        try {
        com.haligali.messenger.data.ChatStore.init(this);
        setContentView(R.layout.chatkit_activity_chat);
        callPermissionLauncher = registerForActivityResult(
                new androidx.activity.result.contract.ActivityResultContracts.RequestPermission(),
                granted -> {
                    String target = pendingCallPeer;
                    pendingCallPeer = null;
                    if (!granted) {
                        Toast.makeText(this, R.string.call_mic_denied, Toast.LENGTH_SHORT).show();
                        return;
                    }
                    if (target != null) {
                        com.haligali.messenger.call.CallManager.get(this).startCall(target);
                    }
                });
        // Edge-to-edge chat: wallpaper and messages extend under the system bars,
        // while the header and the composer keep the needed insets.
        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        getWindow().setStatusBarColor(android.graphics.Color.TRANSPARENT);
        getWindow().setNavigationBarColor(android.graphics.Color.TRANSPARENT);
        com.haligali.messenger.util.IconPack.applyToActivity(this);
        try {
            androidx.core.content.ContextCompat.startForegroundService(this,
                    new Intent(this, com.haligali.messenger.service.XmppForegroundService.class));
        } catch (Throwable ignored) {}

        peer = getIntent().getStringExtra(EXTRA_PEER);
        if (peer != null) peer = com.haligali.messenger.XmppManager.get(this).normalizeJid(peer);
        // A crash-restarted or mis-launched activity can arrive without a peer.
        // Without one every ChatStore lookup is empty, which looks like "history
        // disappeared". Never show a blank chat: close it instead.
        if (peer == null || peer.isEmpty()) {
            // A notification launched without its peer extra (e.g. a corrupted
            // PendingIntent) used to finish instantly — perceived as the app
            // crashing. Fall back to the chat list instead of disappearing.
            com.haligali.messenger.util.DiagLog.w("CHAT", "open with empty peer, opening chat list");
            try {
                Intent fallback = new Intent(this, ChatsActivity.class);
                fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                        | Intent.FLAG_ACTIVITY_CLEAR_TOP
                        | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                startActivity(fallback);
            } catch (Throwable ignored) {}
            finish();
            return;
        }
        String title = getIntent().getStringExtra(EXTRA_TITLE);
        if (title == null || title.isEmpty()) title = peer;
        titleBase = resolveHeaderTitle(peer, title);
        inviteLink = getIntent().getBooleanExtra(EXTRA_INVITE_LINK, false);
        joinBarShown = false;
        // Clean up legacy leaked key/encryption control messages in group/channel chats.
        try {
            if (XmppManager.isConferenceJid(peer)) {
                com.haligali.messenger.data.ChatStore.purgeLeakedControlMessages(peer);
            }
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("CHAT",
                    "leaked control purge failed peer=" + peer + ": " + t);
        }
        TextView headerTitle = findViewById(R.id.title);
        TextView headerSubtitle = findViewById(R.id.subtitle);
        // Ограничиваем ширину имени/статуса, чтобы капсула не расползалась
        // под длинным названием и не наезжала на правые кнопки. Учитываем
        // боковые отступы капсулы (14dp с каждой стороны).
        int pillPadding = Math.round(28f * getResources().getDisplayMetrics().density);
        int maxHeaderWidth = Math.max(140,
                (int) (getResources().getDisplayMetrics().widthPixels * 0.50f) - pillPadding);
        if (headerTitle != null) {
            headerTitle.setMaxWidth(maxHeaderWidth);
            headerTitle.setText(titleBase);
        }
        if (headerSubtitle != null) headerSubtitle.setMaxWidth(maxHeaderWidth);
        TextView typingText = findViewById(R.id.typingText);
        if (typingText != null) typingText.setMaxWidth(maxHeaderWidth);
        bindHeaderStatus();
        View header = findViewById(R.id.headerProfile);
        if (header != null) header.setOnClickListener(v -> openPeerProfile());
        findViewById(R.id.back).setOnClickListener(v -> {
            if (adapter != null && adapter.isSelectionMode()) { adapter.clearSelection(); return; }
            finish();
        });
        View chatMenu = findViewById(R.id.chatMenu);
        if (chatMenu != null) chatMenu.setOnClickListener(v -> showChatMenu(v));
        View roomAppsBtn = findViewById(R.id.roomApps);
        if (roomAppsBtn != null) roomAppsBtn.setOnClickListener(v -> showRoomAppsSheet());
        // Multi-select top bar: download, forward, share, delete.
        View selDownload = findViewById(R.id.selDownload);
        if (selDownload != null) selDownload.setOnClickListener(v -> downloadSelectedMessages());
        View selForward = findViewById(R.id.selForward);
        if (selForward != null) selForward.setOnClickListener(v -> exportSelectedMessages());
        View selShare = findViewById(R.id.selShare);
        if (selShare != null) selShare.setOnClickListener(v -> shareSelectedMessages());
        View selDelete = findViewById(R.id.selDelete);
        if (selDelete != null) selDelete.setOnClickListener(v -> deleteSelectedMessages());
        View selMore = findViewById(R.id.selMore);
        if (selMore != null) selMore.setOnClickListener(v -> showSelectionMoreMenu(v));
        // Multi-select bottom bar: reply / forward.
        View selReply = findViewById(R.id.selReply);
        if (selReply != null) selReply.setOnClickListener(v -> replyToSelectedMessage());
        View selForwardAll = findViewById(R.id.selForwardAll);
        if (selForwardAll != null) selForwardAll.setOnClickListener(v -> exportSelectedMessages());

        xmpp = XmppManager.get(this);
        try { com.haligali.messenger.util.StickerStore.setStoredUserId(this, xmpp.ownBareJid()); } catch (Throwable t) { com.haligali.messenger.util.DiagLog.w("STICKER", "setStoredUserId onCreate failed: " + t); }
        sender = new MessageSender(this, xmpp, peer, silentPost, new MessageSender.Callback() {
            @Override public void onSent(boolean ok) {}
            @Override public void onError(String msg) {}
            @Override public void showToast(int resId) {
                Toast.makeText(ChatKitChatActivity.this, resId, Toast.LENGTH_SHORT).show();
            }
            @Override public void showToast(String text) {
                Toast.makeText(ChatKitChatActivity.this, text, Toast.LENGTH_LONG).show();
            }
        });
        reactionManager = new ReactionManager(xmpp, this, new ReactionManager.Callback() {
            @Override public void onReactionToggled(Msg msg, boolean liked) {
                if (adapter != null) adapter.refreshLike(msg);
            }
            @Override public void onReactionFailed(Msg msg, Throwable t) {
                // keep optimistic state; error surfaced by XmppManager.onError()
            }
        });
        threadManager = new ThreadManager(new ThreadManager.Ui() {
            @Override public void renderReplyBar(Msg editingMsg, Msg replyTarget) {
                View bar = findViewById(R.id.replyBar);
                TextView t = findViewById(R.id.replyText);
                TextView title = findViewById(R.id.replyTitle);
                if (bar != null) {
                    bar.setVisibility(editingMsg != null || replyTarget != null ? View.VISIBLE : View.GONE);
                }
                if (title != null) {
                    title.setText(editingMsg != null ? R.string.edit_message_title : R.string.msg_reply);
                }
                if (t != null) {
                    t.setMaxLines(Integer.MAX_VALUE);
                    t.setEllipsize(null);
                    Msg target = editingMsg != null ? editingMsg : replyTarget;
                    if (target != null) t.setText(replyAuthor(target) + ": " + msgPreview(target));
                }
            }

            @Override public void startEditing(Msg msg) {
                String current = msg.text == null ? "" : msg.text;
                try { input.setText(RichText.fromHtml(current)); } catch (Throwable ignored) { input.setText(current); }
                input.setSelection(input.getText().length());
                input.requestFocus();
                try {
                    android.view.inputmethod.InputMethodManager imm =
                            (android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
                    if (imm != null) imm.showSoftInput(input, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT);
                } catch (Throwable ignored) {}
            }

            @Override public void jumpToMessage(String msgId) {
                if (msgId == null || adapter == null || list == null) return;
                int pos = adapter.indexOfId(msgId);
                if (pos < 0) {
                    Toast.makeText(ChatKitChatActivity.this, R.string.msg_reply_message, Toast.LENGTH_SHORT).show();
                    return;
                }
                LinearLayoutManager lm = (list.getLayoutManager() instanceof LinearLayoutManager)
                        ? (LinearLayoutManager) list.getLayoutManager() : null;
                if (lm != null) {
                    lm.scrollToPositionWithOffset(pos, Math.max(0, list.getHeight() / 3));
                } else {
                    list.scrollToPosition(pos);
                }
                Msg m = adapter.getItem(pos);
                if (m != null) adapter.pulse(m);
            }

            @Override public boolean isNearBottom() { return ChatKitChatActivity.this.isNearBottom(); }

            @Override public void keepBottomAfterBar(boolean nearBottom) {
                ChatKitChatActivity.this.keepBottomAfterBar(nearBottom);
            }
        });
        list = findViewById(R.id.messagesList);
        View wallpaperTarget = findViewById(R.id.chatRoot);
        View chatWallpaper = findViewById(R.id.chatWallpaper);
        com.haligali.messenger.util.WallpaperStore.apply(this, peer, wallpaperTarget,
                (android.widget.ImageView) chatWallpaper);
        LinearLayoutManager lm = new LinearLayoutManager(this);
        lm.setStackFromEnd(true);
        list.setLayoutManager(lm);
        adapter = new MessageAdapter();
        adapter.setActionListener(new MessageAdapter.ActionListener() {
            @Override public void onRetry(Msg msg) { showRetryDialog(msg); }
            @Override public void onMessageAction(Msg msg, View anchor) { showMessageActions(msg, anchor); }
            @Override public void onReplyJump(String replyToId) { jumpToMessage(replyToId); }
            @Override public void onLike(Msg msg, View anchor) { onQuickLike(msg, anchor); }
            @Override public void onQuickReply(Msg msg) { setReply(msg); }
            @Override public void onQuickForward(Msg msg) { showForwardPicker(msg); }
            @Override public void onComment(Msg msg) { openComments(msg); }
            @Override public void onBotButton(Msg msg, String data) { xmpp.sendCallbackTo(peer, msg.id, data); }
            @Override public void onPollVote(Msg msg, int optionIndex) { castPollVote(msg, optionIndex); }
            @Override public void onPostSeen(Msg msg) {
                try { xmpp.markPostViewed(peer, msg.id); } catch (Throwable ignored) {}
            }
            @Override public void onDecryptRetry(Msg msg) { retryDecrypt(msg); }
            @Override public void onDecryptRetryAuto(Msg msg) { retryDecryptAuto(msg); }
            @Override public void onThreadOpen(Msg msg) {
                String preview = msg.text == null ? ""
                        : com.haligali.messenger.ui.RichText.toPlain(msg.text);
                if (preview.isEmpty()) preview = com.haligali.messenger.util.MediaStore.displayLabel(msg);
                ChatKitChatActivity.this.startActivity(ThreadActivity.intent(
                        ChatKitChatActivity.this, peer, msg.id, preview, titleBase));
            }
        });
        try {
            com.haligali.messenger.util.PollStore.init(this);
            adapter.setPollVoterKey(xmpp.pollVoterKey(peer));
        } catch (Throwable t) {
            // Polls then render without a voter key: voting by this device
            // would silently fail, so the reason has to be in the log.
            com.haligali.messenger.util.DiagLog.w("POLL",
                    "poll init failed peer=" + peer + ": " + t);
        }
        // Group rooms show the sender name above incoming messages.
        adapter.setGroupMode(ChatStore.typeOf(peer)
                == com.haligali.messenger.model.ChatType.GROUP);
        adapter.setAuthorRoles(roomAuthorRoles);
        // Bridge (Telegram) rooms and channels are feed-like: use wide post
        // cards instead of the narrow 300dp-capped chat bubbles.
        adapter.setWallMode(ChatStore.isBridgePeer(peer) || ChatStore.isChannel(peer));
        adapter.setSelectionListener(count -> updateSelectionUi(count));
        adapter.setStickerPackListener(link -> showStickerPackPreview(link));
        list.setAdapter(adapter);
        // Default item animations slide rows around during every diff of a background
        // refresh, which read as the list "jumping by itself".
        list.setItemAnimator(null);

        // Pinned bar needs the message list + adapter to exist (isNearBottom).
        setupPinnedBar();

        muteButton = null;
        updateMuteIcon();
        // Audio call button: direct chats only. Calls are not wired yet.
        View callButton = findViewById(R.id.call);
        if (callButton != null) {
            boolean direct;
            try {
                direct = com.haligali.messenger.data.ChatStore.typeOf(peer)
                        == com.haligali.messenger.model.ChatType.DIRECT;
            } catch (Throwable t) {
                direct = false;
            }
            if (direct) {
                callButton.setOnClickListener(v -> {
                    if (androidx.core.content.ContextCompat.checkSelfPermission(this,
                            android.Manifest.permission.RECORD_AUDIO)
                            == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                        com.haligali.messenger.call.CallManager.get(this).startCall(peer);
                    } else {
                        pendingCallPeer = peer;
                        if (callPermissionLauncher != null) {
                            callPermissionLauncher.launch(android.Manifest.permission.RECORD_AUDIO);
                        }
                    }
                });
            } else {
                callButton.setVisibility(View.GONE);
            }
        }
        encBanner = findViewById(R.id.encBanner);
        View encBannerClose = findViewById(R.id.encBannerClose);
        if (encBannerClose != null) encBannerClose.setOnClickListener(v -> hideEncryptionBanner());
        jumpBottom = findViewById(R.id.jumpBottom);
        if (jumpBottom != null) jumpBottom.setOnClickListener(v -> scrollToBottom());
        list.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override public void onScrolled(RecyclerView rv, int dx, int dy) {
                adapter.noteScrollDy(dy);
                updateJumpBottom();
                // Autoplay: a video that scrolls into the reading position in
                // the lower half starts; one that scrolls out of view stops.
                // Browsers only re-run this when the view actually moves.
                try { adapter.reevaluateInlineVideos(); } catch (Throwable ignored) {}
                // Dismiss the "unread messages" divider once the user has
                // scrolled past the unread block (Telegram-style): either the
                // first unread row is no longer visible, or the list reached
                // the bottom. Otherwise the divider stayed in history forever.
                if (pendingUnread > 0 && dy > 0) {
                    LinearLayoutManager lm = (list.getLayoutManager() instanceof LinearLayoutManager)
                            ? (LinearLayoutManager) list.getLayoutManager() : null;
                    if (lm != null) {
                        int firstVisible = lm.findFirstVisibleItemPosition();
                        int firstUnread = firstUnreadIndex();
                        if (firstUnread < 0 || firstVisible >= firstUnread || isAtBottom(lm)) {
                            pendingUnread = 0;
                            scheduleRefresh();
                        }
                    }
                }
            }
            @Override public void onScrollStateChanged(RecyclerView rv, int newState) {
                if (newState != RecyclerView.SCROLL_STATE_IDLE || pendingUnread <= 0) return;
                LinearLayoutManager lm = (list.getLayoutManager() instanceof LinearLayoutManager)
                        ? (LinearLayoutManager) list.getLayoutManager() : null;
                if (lm == null) return;
                int firstVisible = lm.findFirstVisibleItemPosition();
                int firstUnread = firstUnreadIndex();
                if (firstUnread < 0 || firstVisible >= firstUnread || isAtBottom(lm)) {
                    pendingUnread = 0;
                    scheduleRefresh();
                }
            }
        });

        // Swipe right to reply, Telegram/WhatsApp style: the row slides with the
        // finger, a reply arrow grows in the revealed gutter, and the row always
        // snaps fully back (never stuck half-hidden at the edge).
        final android.graphics.Paint swipeBg = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        swipeBg.setColor(ContextCompat.getColor(this, R.color.hg_primary));
        final android.graphics.drawable.Drawable swipeIcon = ContextCompat.getDrawable(this, R.drawable.ic_reply);
        new androidx.recyclerview.widget.ItemTouchHelper(new androidx.recyclerview.widget.ItemTouchHelper.Callback() {
            private Msg pendingReply = null;
            private boolean armed = false;

            @Override public void onSelectedChanged(RecyclerView.ViewHolder vh, int actionState) {
                super.onSelectedChanged(vh, actionState);
                if (actionState == androidx.recyclerview.widget.ItemTouchHelper.ACTION_STATE_SWIPE) {
                    armed = false;
                    pendingReply = null;
                }
            }

            @Override public int getMovementFlags(RecyclerView rv, RecyclerView.ViewHolder vh) {
                if (adapter.isSelectionMode() || recording) return makeMovementFlags(0, 0);
                return makeMovementFlags(0, androidx.recyclerview.widget.ItemTouchHelper.RIGHT);
            }

            @Override public boolean onMove(RecyclerView rv, RecyclerView.ViewHolder vh, RecyclerView.ViewHolder target) { return false; }

            @Override public void onSwiped(RecyclerView.ViewHolder vh, int direction) {
                // Swipe-to-reply must never remove the row. If a swipe ever
                // completes, pull it back immediately and fire the reply.
                vh.itemView.setTranslationX(0f);
                vh.itemView.setAlpha(1f);
                vh.itemView.clearAnimation();
                final Msg m = pendingReply;
                pendingReply = null;
                armed = false;
                if (m != null) list.post(() -> setReply(m));
            }

            @Override public void clearView(RecyclerView rv, RecyclerView.ViewHolder vh) {
                super.clearView(rv, vh);
                // The bubble must not stay parked past the right edge after release.
                vh.itemView.setTranslationX(0f);
                vh.itemView.setAlpha(1f);
                final Msg m = pendingReply;
                pendingReply = null;
                armed = false;
                vh.itemView.setTranslationX(0f);
                vh.itemView.setAlpha(1f);
                vh.itemView.clearAnimation();
                if (m != null) rv.post(() -> setReply(m));
            }

            @Override public void onChildDraw(android.graphics.Canvas c, RecyclerView rv,
                                              RecyclerView.ViewHolder vh, float dX, float dY,
                                              int actionState, boolean isCurrentlyActive) {
                float max = vh.itemView.getWidth() * 0.45f;
                if (dX > max) dX = max;
                if (dX > 0 && isCurrentlyActive) {
                    float progress = Math.min(1f, dX / dp(74));
                    float cx = vh.itemView.getLeft() + dp(24);
                    float cy = vh.itemView.getTop() + vh.itemView.getHeight() / 2f;
                    swipeBg.setAlpha((int) (70 * progress));
                    c.drawCircle(cx, cy, dp(15) * (0.55f + 0.45f * progress), swipeBg);
                    if (swipeIcon != null) {
                        int s = dp(17);
                        swipeIcon.setBounds((int) (cx - s / 2f), (int) (cy - s / 2f),
                                (int) (cx + s / 2f), (int) (cy + s / 2f));
                        swipeIcon.setAlpha((int) (255 * progress));
                        swipeIcon.draw(c);
                    }
                    // Arm the reply as soon as the user has dragged far enough,
                    // so releasing triggers it without waiting for any animation.
                    if (!armed && dX >= dp(74)) {
                        int pos = vh.getBindingAdapterPosition();
                        Msg m = (pos >= 0 && adapter != null) ? adapter.getItem(pos) : null;
                        if (m != null) {
                            pendingReply = m;
                            armed = true;
                            try { vh.itemView.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP); } catch (Throwable ignored) {}
                        }
                    }
                }
                super.onChildDraw(c, rv, vh, dX, dY, actionState, isCurrentlyActive);
            }

            @Override public float getSwipeThreshold(RecyclerView.ViewHolder vh) { return 1f; }
            @Override public float getSwipeEscapeVelocity(float defaultValue) { return Float.MAX_VALUE; }
        }).attachToRecyclerView(list);

        input = findViewById(R.id.input);
        // Keep the header below the status bar and the floating composer above the
        // navigation bar / IME, while the message list gets matching bottom padding.
        View chatHeader = findViewById(R.id.chatHeader);
        applyChatHeaderScrimTheme();
        if (chatHeader != null) {
            androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(chatHeader, (v, insets) -> {
                androidx.core.graphics.Insets safe = insets.getInsets(
                        androidx.core.view.WindowInsetsCompat.Type.statusBars()
                                | androidx.core.view.WindowInsetsCompat.Type.displayCutout());
                // Keep the glass header islands clearly below the status bar
                // and any system capsule/cutout so they never merge visually.
                v.setPadding(v.getPaddingStart(), safe.top + dp(14), v.getPaddingEnd(), v.getPaddingBottom());
                refreshChatListTopPadding();
                refreshChatHeaderScrim();
                v.post(this::refreshChatListTopPadding);
                v.post(this::refreshChatHeaderScrim);
                return insets;
            });
            chatHeader.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, orr, ob) -> {
                refreshChatListTopPadding();
                refreshChatHeaderScrim();
            });
            androidx.core.view.ViewCompat.requestApplyInsets(chatHeader);
        }
        refreshChatListTopPadding();
        refreshChatHeaderScrim();
        View composerHost = findViewById(R.id.composerHost);
        if (composerHost != null) {
            androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(composerHost, (v, insets) -> {
                androidx.core.graphics.Insets nav = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.navigationBars());
                androidx.core.graphics.Insets ime = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.ime());
                int bottom = Math.max(nav.bottom, ime.bottom);
                v.setPadding(v.getPaddingStart(), v.getPaddingTop(), v.getPaddingEnd(), bottom + dp(8));
                refreshChatListBottomPadding();
                return androidx.core.view.WindowInsetsCompat.CONSUMED;
            });
            composerHost.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, orr, ob) -> refreshChatListBottomPadding());
            androidx.core.view.ViewCompat.requestApplyInsets(composerHost);
        }
        // The multi-select bottom bar is a sibling of composerHost (channels can
        // hide the composer entirely), so it owns its navigation-bar inset.
        View selectionBottomBar = findViewById(R.id.selectionBottomBar);
        if (selectionBottomBar != null) {
            androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(selectionBottomBar, (v, insets) -> {
                androidx.core.graphics.Insets nav = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.navigationBars());
                v.setPadding(v.getPaddingLeft(), v.getPaddingTop(), v.getPaddingRight(), dp(8) + nav.bottom);
                refreshChatListBottomPadding();
                return insets;
            });
            selectionBottomBar.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, orr, ob) -> refreshChatListBottomPadding());
            androidx.core.view.ViewCompat.requestApplyInsets(selectionBottomBar);
        }
        View channelReadOnly = findViewById(R.id.channelReadOnly);
        if (channelReadOnly != null) {
            channelReadOnly.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, orr, ob) -> refreshChatListBottomPadding());
        }
        View channelMuteBar = findViewById(R.id.channelMuteBar);
        if (channelMuteBar != null) {
            channelMuteBar.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, orr, ob) -> refreshChatListBottomPadding());
            }
        View joinBar = findViewById(R.id.channelJoinBar);
        if (joinBar != null) {
            joinBar.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, orr, ob) -> refreshChatListBottomPadding());
        }
        View roomDock = findViewById(R.id.roomAppsBar);
        if (roomDock != null) {
            roomDock.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, orr, ob) -> refreshChatListBottomPadding());
        }
        View joinBtn = findViewById(R.id.joinChannelBtn);
        if (joinBtn != null) joinBtn.setOnClickListener(v -> {
            // User tapped "Join": join the room and remember the membership.
            joinBtn.setEnabled(false);
            joinBtn.setAlpha(0.6f);
            new Thread(() -> {
                boolean joined = false;
                try {
                    // A declined invite must not block an explicit Join.
                    com.haligali.messenger.util.ChannelInviteStore.clearDeclined(
                            ChatKitChatActivity.this, peer);
                    joined = XmppManager.get(this).joinRoomAsMember(peer);
                    // For private (invite-only) rooms a plain muc.join() fails
                    // without server-side membership. If we have a pending
                    // invitation, accept it instead — acceptChannelInvite does
                    // joinChannel() + markRoomMember() + setType(), which works
                    // because the owner granted membership when sending the invite.
                    if (!joined) {
                        String invitedKind = com.haligali.messenger.util.ChannelInviteStore.kind(
                                ChatKitChatActivity.this, peer);
                        if (invitedKind != null && !invitedKind.isEmpty()) {
                            com.haligali.messenger.model.ChatType kindHint =
                                    "group".equalsIgnoreCase(invitedKind)
                                            ? com.haligali.messenger.model.ChatType.GROUP
                                            : com.haligali.messenger.model.ChatType.CHANNEL;
                            joined = XmppManager.get(this).acceptChannelInvite(peer, kindHint);
                        }
                    }
                } catch (Throwable t) {
                    // The invite stays unaccepted and the button appears to do
                    // nothing; the reason must be visible.
                    com.haligali.messenger.util.DiagLog.w("JOIN",
                            "accept invite failed room=" + peer + ": " + t);
                }
                final boolean ok = joined;
                runOnUiThread(() -> {
                    joinBtn.setEnabled(true);
                    joinBtn.setAlpha(1f);
                    if (ok) {
                        View blur = findViewById(R.id.inviteBlurOverlay);
                        if (blur != null) blur.setVisibility(View.GONE);
                        joinBarShown = false;
                        View jb = findViewById(R.id.channelJoinBar);
                        if (jb != null) jb.setVisibility(View.GONE);
                        Toast.makeText(this, R.string.channel_joined, Toast.LENGTH_SHORT).show();
                    } else {
                        // Keep the Join button visible on failure; anti-flicker guard
                        // prevents it from being hidden by a later async check.
                        joinBarShown = true;
                        Toast.makeText(this, R.string.channel_join_failed_private, Toast.LENGTH_LONG).show();
                    }
                    applyChannelPermissions();
                    refresh();
                });
            }, "join-channel").start();
        });
        keyChangeBanner = findViewById(R.id.keyChangeBanner);
        View keyChangeBtn = findViewById(R.id.keyChangeBtn);
        if (keyChangeBtn != null) keyChangeBtn.setOnClickListener(v -> openKeyVerification());
        // Warning overlay for OMEMO status
        View warningOverlay = findViewById(R.id.warningOverlay);
        ImageButton warningCloseBtn = findViewById(R.id.warningCloseBtn);
        Button warningBtn = findViewById(R.id.warningBtn);
        if (warningOverlay != null && warningCloseBtn != null) {
            warningCloseBtn.setOnClickListener(v -> {
                warningOverlay.setVisibility(View.GONE);
                com.haligali.messenger.util.ChannelSettings.setWarningOverlayDismissed(getApplicationContext(), peer, true);
            });
        }
        if (warningOverlay != null && warningBtn != null) {
            warningBtn.setOnClickListener(v -> onRoomOmemoQuickToggle());
        }
        refreshChatListBottomPadding();
        sendBtn = findViewById(R.id.send);
        setupBotStartBar();
        // Visual formatting panel above the composer. Markup is never shown:
        // styles live as spans and become safe HTML only on send.
        richPanel = RichTextPanel.attach(findViewById(android.R.id.content), (RichEditText) input);
        // Move the small "Aa" toggle from its own floating row into the composer
        // island itself, so the panel only takes space while it is expanded.
        try {
            android.view.View fmtToggle = findViewById(R.id.formatToggle);
            android.view.View attachBtn = findViewById(R.id.attach);
            if (fmtToggle != null && attachBtn != null && attachBtn.getParent() instanceof android.view.ViewGroup) {
                android.view.ViewGroup island = (android.view.ViewGroup) attachBtn.getParent();
                android.view.ViewGroup oldParent = (android.view.ViewGroup) fmtToggle.getParent();
                if (oldParent != null) { oldParent.setVisibility(android.view.View.GONE); oldParent.removeView(fmtToggle); }
                // Keep the Aa pill at its designed 36dp height: WRAP_CONTENT made
                // it collapse to font height and look squashed inside the island.
                int pillH = (int) android.util.TypedValue.applyDimension(
                        android.util.TypedValue.COMPLEX_UNIT_DIP, 36, getResources().getDisplayMetrics());
                android.widget.LinearLayout.LayoutParams lp = new android.widget.LinearLayout.LayoutParams(
                        android.view.ViewGroup.LayoutParams.WRAP_CONTENT, pillH);
                lp.gravity = android.view.Gravity.CENTER_VERTICAL;
                lp.setMarginEnd(2);
                island.addView(fmtToggle, island.indexOfChild(attachBtn), lp);
            }
        } catch (Throwable ignored) {}
        ImageButton silentBtn = findViewById(R.id.silentToggle);
        if (silentBtn != null) {
            silentBtn.setVisibility(com.haligali.messenger.data.ChatStore.isChannel(peer) ? View.VISIBLE : View.GONE);
            silentBtn.setOnClickListener(v -> {
                silentPost = !silentPost;
                silentBtn.setImageResource(silentPost ? R.drawable.ic_volume_off : R.drawable.ic_volume_on);
                if (sender != null) sender.setSilentPost(silentPost);
            });
        }
        ImageButton attachBtn = findViewById(R.id.attach);
        ImageButton emojiBtn = findViewById(R.id.emoji);
        recordingBar = findViewById(R.id.recordingBar);

        recordTimer = findViewById(R.id.recordTimer);
        recordHint = findViewById(R.id.recordHint);
        recordPauseBtn = findViewById(R.id.recordPause);
        recordDeleteBtn = findViewById(R.id.recordDelete);
        recordLockBtn = null;
        recordWave = findViewById(R.id.recordWave);

        updateSendIcon();
        View replyCancel = findViewById(R.id.replyCancel);
        if (replyCancel != null) replyCancel.setOnClickListener(v -> { if (threadManager.isEditing()) clearEditing(); else clearReply(); });
        input.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                updateSendIcon();
                if (s != null && s.length() > 0) maybeSendComposing();
            }
            @Override public void afterTextChanged(Editable s) { updateMentionBar(s); }
        });

        // Restore an unsent draft so closing/reopening the chat never loses typing.
        String draft = com.haligali.messenger.util.DraftStore.get(this, peer);
        if (draft != null && !draft.isEmpty()) {
            input.setText(RichText.fromHtml(draft));
            input.setSelection(input.getText().length());
            updateSendIcon();
        }

        if (recordDeleteBtn != null) recordDeleteBtn.setOnClickListener(v -> { cancelRecording(); Toast.makeText(this, R.string.record_cancel, Toast.LENGTH_SHORT).show(); });
        if (recordPauseBtn != null) recordPauseBtn.setOnClickListener(v -> togglePauseRecording());

        sendBtn.setOnClickListener(v -> {
            String text = input.getText().toString().trim();
            if (!text.isEmpty()) {
                com.haligali.messenger.util.UiHaptics.confirm(v);
                sendText();
            } else if (recording) {
                stopRecording();
            } else if (recordPreview) {
                sendRecording();
            } else {
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    requestAudioPerm.launch(Manifest.permission.RECORD_AUDIO);
                    return;
                }
                startRecording();
            }
        });

        // No swipe gestures during recording (tap controls instead);
        // лёгкое сжатие кнопки при касании — визуальный отклик, клик не трогаем.
        com.haligali.messenger.util.PressScale.attach(sendBtn);
        // Long press on send with text -> pick a time to send later.
        sendBtn.setOnLongClickListener(v -> {
            if (input == null || input.getText().toString().trim().isEmpty()) return false;
            com.haligali.messenger.util.UiHaptics.longPress(v);
            showScheduleMenu();
            return true;
        });

        if (attachBtn != null) attachBtn.setOnClickListener(v -> showAttachMenu());
        if (emojiBtn != null) emojiBtn.setOnClickListener(v -> showEmojiPicker());

        ChatStore.ensureThread(peer, titleBase);
        loadMentionCandidates();
        handleIncomingShare(getIntent());
        refresh();
        try {
            com.haligali.messenger.util.DiagLog.i("CHAT", "open peer=" + peer
                    + " cached=" + ChatStore.messagesFor(peer).size()
                    + " threads=" + ChatStore.threadCount());
        } catch (Throwable ignored) {}
        // Opened from the wall: land on the exact post, not on the newest one.
        String focusId = getIntent() == null ? null : getIntent().getStringExtra(EXTRA_FOCUS_ID);
        if (focusId != null && !focusId.isEmpty() && list != null) {
            list.postDelayed(() -> jumpToMessage(focusId), 300);
        }
        } catch (Throwable t) {
            // Opening a chat (from the list or a notification) must never crash the app.
            try { com.haligali.messenger.util.DiagLog.e("CHAT", "open failed peer=" + peer + ": " + t, t); } catch (Throwable logErr) {}
            try { Toast.makeText(this, R.string.msg_render_failed, Toast.LENGTH_SHORT).show(); } catch (Throwable toastErr) {}
            try {
                Intent fallback = new Intent(this, ChatsActivity.class);
                fallback.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                startActivity(fallback);
            } catch (Throwable fallbackErr) {}
            finish();
        }
    }

    // ---------------- incoming share sheet ----------------
    private void handleIncomingShare(Intent intent) {
        if (intent == null) return;
        String sharedText = intent.getStringExtra(EXTRA_SHARE_TEXT);
        ArrayList<String> streams = intent.getStringArrayListExtra(EXTRA_SHARE_STREAMS);
        String shareType = intent.getStringExtra(EXTRA_SHARE_TYPE);
        boolean hasStreams = streams != null && !streams.isEmpty();
        boolean hasText = sharedText != null && !sharedText.trim().isEmpty();
        if (!hasStreams && !hasText) return;

        String caption = sharedText == null ? "" : sharedText.trim();
        if (hasStreams) {
            String kind = kindForMime(shareType);
            if (MediaStore.KIND_IMAGE.equals(kind)) {
                int n = Math.min(MediaStore.MAX_ALBUM_PHOTOS, streams.size());
                java.util.ArrayList<Uri> uris = new java.util.ArrayList<>();
                for (int idx = 0; idx < n; idx++) {
                    String raw = streams.get(idx);
                    if (raw == null || raw.isEmpty()) continue;
                    uris.add(Uri.parse(raw));
                }
                if (streams.size() > MediaStore.MAX_ALBUM_PHOTOS) {
                    Toast.makeText(this, getString(R.string.attach_limit_photos, MediaStore.MAX_ALBUM_PHOTOS), Toast.LENGTH_SHORT).show();
                }
                if (uris.size() > 1) {
                    final int count = uris.size();
                    new Thread(() -> {
                        try {
                            xmpp.sendAlbum(peer, uris, caption, false, null, null);
                            ui.post(() -> {
                                refresh();
                                Toast.makeText(this, getString(R.string.toast_attachments_sent, count), Toast.LENGTH_SHORT).show();
                            });
                        } catch (Throwable t) {
                            com.haligali.messenger.util.DiagLog.e("SHARE", "shared album failed: " + t);
                            ui.post(() -> refresh());
                        }
                    }, "share-album").start();
                    return;
                }
                if (!uris.isEmpty()) {
                    try { sendPickedMedia(uris.get(0), MediaStore.KIND_IMAGE, caption, false); } catch (Throwable t) {
                        com.haligali.messenger.util.DiagLog.e("SHARE", "shared photo failed: " + t);
                    }
                    return;
                }
                return;
            }
            int n = Math.min(10, streams.size());
            boolean first = true;
            int sent = 0;
            for (int idx = 0; idx < n; idx++) {
                String raw = streams.get(idx);
                if (raw == null || raw.isEmpty()) continue;
                Uri uri = Uri.parse(raw);
                String streamCaption = first ? caption : "";
                first = false;
                try {
                    String sendKind = kind;
                    if (MediaStore.KIND_FILE.equals(kind)) {
                        try { sendKind = kindForMime(getContentResolver().getType(uri)); } catch (Throwable ignored) {}
                    }
                    sendPickedMedia(uri, sendKind, streamCaption, false);
                    sent++;
                } catch (Throwable t) {
                    com.haligali.messenger.util.DiagLog.e("SHARE", "shared stream failed: " + t);
                }
            }
            if (sent > 1) Toast.makeText(this, getString(R.string.toast_attachments_sent, sent), Toast.LENGTH_SHORT).show();
            return;
        }

        // Plain text share: prefill composer; user chooses when to send.
        input.setText(caption);
        input.setSelection(input.getText().length());
        updateSendIcon();
    }

    private static String kindForMime(String type) {
        if (type == null) return MediaStore.KIND_FILE;
        String t = type.toLowerCase(Locale.ROOT);
        if (t.startsWith("image/")) return MediaStore.KIND_IMAGE;
        if (t.startsWith("video/")) return MediaStore.KIND_VIDEO;
        if (t.startsWith("audio/")) return MediaStore.KIND_AUDIO;
        return MediaStore.KIND_FILE;
    }

    // ---------------- bot first-start ----------------
    private void setupBotStartBar() {
        botStartBar = findViewById(R.id.botStartBar);
        View btn = findViewById(R.id.botStartBtn);
        if (btn != null) btn.setOnClickListener(v -> {
            // Hide only after the send really succeeded: an optimistic hide
            // left the user without the button when the connection was down.
            v.setEnabled(false);
            new Thread(() -> {
                boolean ok = false;
                try {
                    ok = xmpp.sendMessage(peer, "/start");
                } catch (Throwable t) {
                    com.haligali.messenger.util.DiagLog.w("BOT",
                            "start command failed peer=" + peer + ": " + t);
                }
                final boolean sent = ok;
                ui.post(() -> {
                    v.setEnabled(true);
                    if (!sent) Toast.makeText(this, R.string.err_no_connection, Toast.LENGTH_SHORT).show();
                    updateBotStartBar(ChatStore.messagesFor(peer));
                });
            }, "bot-start").start();
        });
        updateBotStartBar(ChatStore.messagesFor(peer));
        // BotFather chat only: shortcut to the botfather_app mini app,
        // right above the composer (next to the /start bar).
        botFatherAppBar = findViewById(R.id.botFatherAppBar);
        View appBtn = findViewById(R.id.botFatherAppBtn);
        if (botFatherAppBar != null) {
            String lp = com.haligali.messenger.util.Usernames.localpart(peer);
            boolean isFather = lp.equals("botfather_bot") || lp.equals("botfather");
            botFatherAppBar.setVisibility(isFather ? View.VISIBLE : View.GONE);
            if (appBtn != null) appBtn.setOnClickListener(v ->
                    com.haligali.messenger.miniapp.MiniAppRegistry.INSTANCE.open(this, "botfather_app"));
        }
        setupBotCommandBar();
    }

    // ---------------- botfather command menu ----------------
    private void setupBotCommandBar() {
        botCommandBar = findViewById(R.id.botCommandBar);
        botCommandList = findViewById(R.id.botCommandList);
        if (botCommandBar == null || botCommandList == null) return;
        String lp = com.haligali.messenger.util.Usernames.localpart(peer);
        boolean isFather = "botfather_bot".equals(lp) || "botfather".equals(lp);
        if (!isFather) {
            botCommandBar.setVisibility(View.GONE);
            return;
        }
        // Root BotFather commands (see server/botfather/botfather.py). Tapping a
        // chip fills the composer instead of sending blindly, so arguments can
        // still be typed before dispatch.
        final String[] commands = {"/newbot", "/mybots", "/publishapp",
                "/publishwidget", "/menu", "/help"};
        botCommandList.removeAllViews();
        int pad = (int) (10 * getResources().getDisplayMetrics().density);
        for (String cmd : commands) {
            TextView chip = new TextView(this);
            chip.setText(cmd);
            chip.setTextSize(13f);
            chip.setBackgroundResource(R.drawable.bg_chip);
            chip.setTextColor(getResources().getColor(R.color.hg_primary_text));
            chip.setPadding(pad, pad / 2, pad, pad / 2);
            android.widget.LinearLayout.LayoutParams chipLp =
                    new android.widget.LinearLayout.LayoutParams(
                            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT);
            chipLp.rightMargin = pad / 2;
            chip.setLayoutParams(chipLp);
            chip.setOnClickListener(v -> {
                input.setText(cmd);
                input.setSelection(cmd.length());
                input.requestFocus();
                updateSendIcon();
            });
            botCommandList.addView(chip);
        }
        botCommandBar.setVisibility(View.VISIBLE);
    }

    private void updateBotStartBar(java.util.List<Msg> msgs) {
        if (botStartBar == null) return;
        boolean show = false;
        try {
            if (com.haligali.messenger.util.Usernames.isBot(peer)) {
                show = true;
                if (msgs != null) for (Msg m : msgs) {
                    // Only a /start that reached the transport counts (status 0+).
                    // A failed send (status -1) must keep the button visible.
                    if (m != null && m.outgoing && m.status >= 0 && m.text != null
                            && m.text.trim().toLowerCase(java.util.Locale.ROOT).startsWith("/start")) {
                        show = false;
                        break;
                    }
                }
            }
        } catch (Throwable ignored) {}
        botStartBar.setVisibility(show ? View.VISIBLE : View.GONE);
    }

    /**
     * Group rules for regular members: granular send permission and slow mode.
     * Owners, admins and moderators bypass both. Returns true when the send
     * must be stopped (a toast explains why).
     */
    private boolean blockedByGroupRules(String permKey) {
        if (peer == null) return false;
        if (ChatStore.typeOf(peer) != com.haligali.messenger.model.ChatType.GROUP) return false;
        String role = channelRole == null ? "" : channelRole;
        boolean manager = "OWNER".equals(role) || "ADMIN".equals(role) || "MODERATOR".equals(role);
        if (manager) return false;
        if (permKey != null && !com.haligali.messenger.util.ChannelSettings.permission(this, peer, permKey)) {
            Toast.makeText(this, R.string.group_perm_send_blocked, Toast.LENGTH_SHORT).show();
            return true;
        }
        int slow = com.haligali.messenger.util.ChannelSettings.slowModeSeconds(this, peer);
        if (slow > 0) {
            long last = com.haligali.messenger.util.ChannelSettings.lastSentAt(peer);
            long now = System.currentTimeMillis();
            long wait = slow * 1000L - (now - last);
            if (last > 0 && wait > 0) {
                long secs = Math.max(1, (wait + 999) / 1000);
                Toast.makeText(this, getString(R.string.group_slow_mode_wait, secs), Toast.LENGTH_SHORT).show();
                return true;
            }
            com.haligali.messenger.util.ChannelSettings.setLastSentAt(peer, now);
        }
        return false;
    }

    // ---------------- text ----------------
    private void sendText() {
        String plain = input.getText().toString().trim();
        if (plain.isEmpty()) return;
        // Spans become the safe HTML subset the transport and message list use.
        String text = RichText.toHtml(input.getText()).trim();
        if (text.isEmpty()) text = plain;
        final Msg editing = threadManager.editingMsg();
        if (editing != null) {
            final Msg target = editing;
            final String editedText = text;
            input.setText("");
            if (richPanel != null) richPanel.collapse();
            clearEditing();
            new Thread(() -> {
                xmpp.sendChatState(peer, "active");
                boolean ok = xmpp.editMessage(peer, target.id, editedText);
                if (!ok) ui.post(() -> {
                    Toast.makeText(this, R.string.err_no_connection, Toast.LENGTH_SHORT).show();
                    if (input.getText().toString().trim().isEmpty()) {
                        startEdit(target);
                        try { input.setText(RichText.fromHtml(editedText)); } catch (Throwable ignored) { input.setText(editedText); }
                        input.setSelection(input.getText().length());
                    }
                });
            }, "send-edit").start();
            return;
        }
        if (blockedByGroupRules(com.haligali.messenger.util.ChannelSettings.PERM_SEND_MESSAGES)) return;
        input.setText("");
        if (richPanel != null) richPanel.collapse();
        com.haligali.messenger.util.DraftStore.clear(this, peer);
        final String msgText = text;
        // Захватываем цель ответа до обнуления reply-bar, иначе sendText()
        // получит null и уйдёт без цитаты (XEP-0461 + hg-reply не встроятся).
        Msg replyTarget = threadManager.replyTarget();
        clearReply();
        sender.sendText(msgText, null, replyTarget, new MessageSender.Callback() {
            @Override public void onSent(boolean ok) {}
            @Override public void onError(String msg) {
                if (isFinishing() || isDestroyed()) return;
                // Keep the typed text; the concrete reason is shown by onError()
                // ("Шифрование недоступно…", "not connected", …).
                if (input.getText().toString().trim().isEmpty()) input.setText(RichText.fromHtml(msgText));
            }
            @Override public void showToast(int resId) {
                Toast.makeText(ChatKitChatActivity.this, resId, Toast.LENGTH_SHORT).show();
            }
            @Override public void showToast(String text) {
                Toast.makeText(ChatKitChatActivity.this, text, Toast.LENGTH_LONG).show();
            }
        });
    }

    private void wireCaptionFormat(View root, EditText target) {
        if (root == null || target == null) return;
        View b = root.findViewById(R.id.fmtBold); if (b != null) b.setOnClickListener(x -> insertFormatTag(target, "<b>", "</b>"));
        View i = root.findViewById(R.id.fmtItalic); if (i != null) i.setOnClickListener(x -> insertFormatTag(target, "<i>", "</i>"));
        View c = root.findViewById(R.id.fmtMono); if (c != null) c.setOnClickListener(x -> insertFormatTag(target, "<code>", "</code>"));
        View q = root.findViewById(R.id.fmtQuote); if (q != null) q.setOnClickListener(x -> insertFormatTag(target, "<blockquote>", "</blockquote>"));
        View l = root.findViewById(R.id.fmtLink); if (l != null) l.setOnClickListener(x -> insertFormatTag(target, "<a href=\"\">", "</a>"));
    }

    private void insertFormatTag(EditText target, String open, String close) {
        if (target == null) return;
        int start = target.getSelectionStart();
        int end = target.getSelectionEnd();
        if (start < 0) { start = target.getText().length(); end = start; }
        int a = Math.min(start, end);
        int b = Math.max(start, end);
        String sel = "";
        try { sel = target.getText().toString().substring(a, b); } catch (Throwable ignored) {}
        String replacement = open + sel + close;
        try { target.getText().replace(a, b, replacement); } catch (Throwable ignored) {}
        int newPos = a + open.length() + sel.length();
        try { target.setSelection(newPos); } catch (Throwable ignored) {}
    }

        private void insertFormatTag(String open, String close) {
            if (input == null) return;
            int start = input.getSelectionStart();
            int end = input.getSelectionEnd();
            if (start < 0) { start = input.getText().length(); end = start; }
            int a = Math.min(start, end);
            int b = Math.max(start, end);
            String sel = "";
            try { sel = input.getText().toString().substring(a, b); } catch (Throwable ignored) {}
            String replacement = open + sel + close;
            try { input.getText().replace(a, b, replacement); } catch (Throwable ignored) {}
            int newPos = a + open.length() + sel.length();
            try { input.setSelection(newPos); } catch (Throwable ignored) {}
        }

        private void updateSendIcon() {
            if (sendBtn == null || input == null) return;
            boolean hasText = !input.getText().toString().trim().isEmpty();
            // Кнопка становится акцентной, когда есть что отправить (текст/запись).
            sendBtn.setSelected(recording || recordPreview || hasText);
            if (recording) {
                sendBtn.setImageResource(R.drawable.ic_stop);
                sendBtn.setContentDescription(getString(R.string.record_stop));
            } else if (recordPreview) {
                sendBtn.setImageResource(R.drawable.ic_send);
                sendBtn.setContentDescription(getString(R.string.send));
            } else {
                sendBtn.setImageResource(hasText ? R.drawable.ic_send : R.drawable.ic_mic);
                sendBtn.setContentDescription(getString(hasText ? R.string.send : R.string.voice_message));
            }
            View attach = findViewById(R.id.attach);
            View emoji = findViewById(R.id.emoji);
            boolean hideExtras = recording || recordPreview;
            if (attach != null) attach.setVisibility(hideExtras ? View.INVISIBLE : View.VISIBLE);
            if (emoji != null) emoji.setVisibility(hideExtras ? View.INVISIBLE : View.VISIBLE);
        }

        // ---------------- attachments ----------------
        private void showAttachMenu() {
            View anchor = findViewById(R.id.attach);
            if (anchor == null) anchor = list;
            View menu = getLayoutInflater().inflate(R.layout.attach_menu, null, false);
            int screenW = getResources().getDisplayMetrics().widthPixels;
            // Compact, thumb-friendly menu: ~240dp on normal phones, never edge-to-edge.
            int menuW = Math.max(dp(200), Math.min(dp(240), screenW - dp(96)));
            final android.widget.PopupWindow popup = new android.widget.PopupWindow(
                    menu, menuW, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, true);
            popup.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
            popup.setOutsideTouchable(false);
            popup.setElevation(dp(8));
            PopupKit.close(menu, popup::dismiss);
            menu.findViewById(R.id.actPhoto).setOnClickListener(v -> { popup.dismiss(); pickImages.launch("image/*"); });
            menu.findViewById(R.id.actCamera).setOnClickListener(v -> { popup.dismiss(); launchCamera(); });
            menu.findViewById(R.id.actVideo).setOnClickListener(v -> { popup.dismiss(); pickVideo.launch("video/*"); });
            menu.findViewById(R.id.actAudio).setOnClickListener(v -> { popup.dismiss(); pickAudio.launch("audio/*"); });
            menu.findViewById(R.id.actFile).setOnClickListener(v -> { popup.dismiss(); pickFile.launch(new String[]{"*/*"}); });
            View pollRow = menu.findViewById(R.id.actPoll);
            if (pollRow != null) {
                pollRow.setOnClickListener(v -> { popup.dismiss(); showPollDialog(); });
            }
            // Article is a channel post: hide it in direct chats and groups.
            final View articleRow = menu.findViewById(R.id.actArticle);
            if (articleRow != null) {
                boolean channel = com.haligali.messenger.data.ChatStore.isChannel(peer);
                articleRow.setVisibility(channel ? View.VISIBLE : View.GONE);
                articleRow.setOnClickListener(v -> { popup.dismiss(); openArticleEditor(); });
            }
            final View a = anchor;
            a.post(() -> popup.showAtLocation(a, android.view.Gravity.CENTER, 0, 0));
        }

        /** Create a poll: question, 2–10 options, one or several answers. */
        private void showPollDialog() {
            if (peer == null) return;
            View content = getLayoutInflater().inflate(R.layout.dialog_poll_editor, null, false);
            final androidx.appcompat.app.AlertDialog dlg = com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                    .setView(content)
                    .create();
            com.haligali.messenger.ui.modal.AppDialogs.showStyled(dlg);
            if (dlg.getWindow() != null) {
                dlg.getWindow().setGravity(android.view.Gravity.BOTTOM);
                dlg.getWindow().setDimAmount(0.5f);
            }
            com.haligali.messenger.ui.modal.ModalUi.styleCard(content);
            android.widget.LinearLayout header = content.findViewById(R.id.pollHeader);
            com.haligali.messenger.ui.modal.ModalUi.addCloseButton(header, dlg::dismiss);

            final android.widget.LinearLayout options = content.findViewById(R.id.pollOptions);
            final android.widget.EditText question = content.findViewById(R.id.pollQuestion);
            addPollOptionRow(options);
            addPollOptionRow(options);
            content.findViewById(R.id.pollAddOption).setOnClickListener(v -> {
                if (options.getChildCount() < com.haligali.messenger.util.Poll.MAX_OPTIONS) {
                    addPollOptionRow(options);
                }
            });
            content.findViewById(R.id.pollPublish).setOnClickListener(v -> {
                String q = question.getText().toString().trim();
                java.util.ArrayList<String> opts = new java.util.ArrayList<>();
                for (int i = 0; i < options.getChildCount(); i++) {
                    View child = options.getChildAt(i);
                    if (child instanceof android.widget.EditText) {
                        String t = ((android.widget.EditText) child).getText().toString().trim();
                        if (!t.isEmpty()) opts.add(t);
                    }
                }
                if (q.isEmpty() || opts.size() < 2) {
                    Toast.makeText(this, R.string.poll_need_fields, Toast.LENGTH_SHORT).show();
                    return;
                }
                android.widget.CheckBox multiBox = content.findViewById(R.id.pollMulti);
                final String body = com.haligali.messenger.util.Poll.build(q, opts,
                        multiBox != null && multiBox.isChecked());
                dlg.dismiss();
                new Thread(() -> {
                    boolean ok = false;
                    try {
                        if (com.haligali.messenger.data.ChatStore.isChannel(peer)) {
                            String[] err = new String[1];
                            ok = xmpp.sendChannelMessage(peer, body, silentPost, err);
                        } else {
                            ok = xmpp.sendMessage(peer, body);
                        }
                    } catch (Throwable t) {
                        com.haligali.messenger.util.DiagLog.w("POLL",
                                "poll send failed peer=" + peer + ": " + t);
                    }
                    if (!ok) ui.post(() -> Toast.makeText(this,
                            R.string.poll_send_failed, Toast.LENGTH_SHORT).show());
                }, "send-poll").start();
            });
        }

        private void addPollOptionRow(android.widget.LinearLayout box) {
            if (box == null) return;
            android.widget.EditText et = new android.widget.EditText(this);
            et.setHint(getString(R.string.poll_option_hint, box.getChildCount() + 1));
            et.setSingleLine(true);
            et.setTextSize(15f);
            et.setTextColor(androidx.core.content.ContextCompat.getColor(this, R.color.text_primary));
            et.setHintTextColor(androidx.core.content.ContextCompat.getColor(this, R.color.text_secondary));
            et.setBackgroundResource(R.drawable.bg_input);
            et.setPadding(dp(12), dp(10), dp(12), dp(10));
            android.widget.LinearLayout.LayoutParams lp =
                    new android.widget.LinearLayout.LayoutParams(
                            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                            android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(8);
            box.addView(et, lp);
        }

        /** Tap on a poll option: replace a single choice, toggle in a multi poll. */
        private void castPollVote(Msg msg, int optionIndex) {
            if (msg == null || msg.id == null || msg.id.isEmpty() || msg.deletedForAll) return;
            com.haligali.messenger.util.Poll.Data poll = com.haligali.messenger.util.Poll.parse(msg.text);
            String key = xmpp.pollVoterKey(peer);
            java.util.Set<Integer> mine = com.haligali.messenger.util.PollStore.votesOf(msg.id, key);
            java.util.LinkedHashSet<Integer> next = new java.util.LinkedHashSet<>(mine);
            if (poll != null && poll.multi) {
                if (!next.add(optionIndex)) next.remove(optionIndex);
            } else {
                next.clear();
                next.add(optionIndex);
            }
            xmpp.castPollVote(peer, msg.id, next);
        }

        /** Long channel post editor. The article is sent as one channel message. */
        private void openArticleEditor() {
            if (peer == null) return;
            android.content.Intent i = new android.content.Intent(this, ArticleEditorActivity.class);
            i.putExtra(ArticleEditorActivity.EXTRA_PEER, peer);
            i.putExtra(ArticleEditorActivity.EXTRA_CHANNEL,
                    titleBase != null ? titleBase : XmppManager.displayName(peer));
            startActivity(i);
        }

        private File newCameraCacheFile() {
            File dir = new File(getCacheDir(), "camera");
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            return new File(dir, "photo_" + System.currentTimeMillis() + ".jpg");
        }

        private void launchCamera() {
            // Honor/Huawei camera blocks ACTION_IMAGE_CAPTURE for apps whose
            // CAMERA runtime permission is not granted ("with revoked
            // permission android.permission.CAMERA"), even though the system
            // camera app does the actual capture. Request it first (system
            // dialog), then retry automatically from the permission callback.
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                androidx.core.app.ActivityCompat.requestPermissions(
                        this, new String[]{Manifest.permission.CAMERA}, REQ_CAMERA_PERM);
                return;
            }
            // Primary: result-contract capture into a FileProvider file.
            try {
                pendingCameraFile = newCameraCacheFile();
                pendingCameraUri = androidx.core.content.FileProvider.getUriForFile(
                        this, getPackageName() + ".fileprovider", pendingCameraFile);
                takePhoto.launch(pendingCameraUri);
                return;
            } catch (Throwable t) {
                com.haligali.messenger.util.DiagLog.e("CAMERA", "TakePicture launch failed: " + t);
            }
            // Fallback 1: classic capture intent with EXTRA_OUTPUT file.
            try {
                if (pendingCameraFile == null) pendingCameraFile = newCameraCacheFile();
                pendingCameraUri = androidx.core.content.FileProvider.getUriForFile(
                        this, getPackageName() + ".fileprovider", pendingCameraFile);
                Intent intent = new Intent(android.provider.MediaStore.ACTION_IMAGE_CAPTURE);
                intent.putExtra(android.provider.MediaStore.EXTRA_OUTPUT, pendingCameraUri);
                intent.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION);
                if (intent.resolveActivity(getPackageManager()) == null) {
                    throw new IllegalStateException("no camera activity");
                }
                startActivityForResult(intent, REQ_CAMERA_LEGACY);
                return;
            } catch (Throwable t) {
                com.haligali.messenger.util.DiagLog.e("CAMERA", "legacy capture with file failed: " + t);
            }
            // Fallback 2: capture without EXTRA_OUTPUT (thumbnail in result data).
            // Some OEM camera apps reject content-URI writes from third parties.
            try {
                pendingCameraUri = null;
                pendingCameraFile = null;
                Intent intent = new Intent(android.provider.MediaStore.ACTION_IMAGE_CAPTURE);
                if (intent.resolveActivity(getPackageManager()) == null) {
                    throw new IllegalStateException("no camera activity");
                }
                startActivityForResult(intent, REQ_CAMERA_LEGACY);
            } catch (Throwable t) {
                com.haligali.messenger.util.DiagLog.e("CAMERA", "legacy thumbnail capture failed: " + t);
                Toast.makeText(this, R.string.err_camera, Toast.LENGTH_SHORT).show();
            }
        }

        @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
            super.onRequestPermissionsResult(requestCode, permissions, grantResults);
            if (requestCode != REQ_CAMERA_PERM) return;
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                launchCamera();
            } else {
                com.haligali.messenger.util.DiagLog.w("CAMERA", "permission denied by user");
                Toast.makeText(this, R.string.err_camera, Toast.LENGTH_SHORT).show();
            }
        }

        @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
            super.onActivityResult(requestCode, resultCode, data);
            if (requestCode != REQ_CAMERA_LEGACY || resultCode != RESULT_OK) return;
            try {
                if (pendingCameraUri != null && pendingCameraFile != null
                        && pendingCameraFile.exists() && pendingCameraFile.length() > 0) {
                    onMediaPicked(pendingCameraUri, MediaStore.KIND_IMAGE);
                    return;
                }
                Object thumb = data != null && data.getExtras() != null ? data.getExtras().get("data") : null;
                if (thumb instanceof android.graphics.Bitmap) {
                    File f = newCameraCacheFile();
                    try (java.io.FileOutputStream out = new java.io.FileOutputStream(f)) {
                        ((android.graphics.Bitmap) thumb).compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, out);
                    }
                    pendingCameraFile = f;
                    pendingCameraUri = androidx.core.content.FileProvider.getUriForFile(
                            this, getPackageName() + ".fileprovider", f);
                    onMediaPicked(pendingCameraUri, MediaStore.KIND_IMAGE);
                    return;
                }
                com.haligali.messenger.util.DiagLog.w("CAMERA", "legacy capture ok but no file/thumbnail");
                Toast.makeText(this, R.string.err_camera, Toast.LENGTH_SHORT).show();
            } catch (Throwable t) {
                com.haligali.messenger.util.DiagLog.e("CAMERA", "legacy result handling failed: " + t);
                Toast.makeText(this, R.string.err_camera, Toast.LENGTH_SHORT).show();
            }
        }

        /** Every picked photo, video, audio or file opens the same preview with a caption. */
        private void onMediaPicked(Uri uri, String kind) {
            com.haligali.messenger.util.DiagLog.i("UI", "onMediaPicked kind=" + kind
                    + " uri=" + (uri == null ? "null" : uri.getScheme()));
            if (uri == null) return;
            try { getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION); } catch (Throwable ignored) {}
            java.util.ArrayList<Uri> picked = new java.util.ArrayList<>();
            picked.add(uri);
            showMediaPreview(picked, kind);
        }

        /** Preview + caption + compression choice before sending picked media. */
        private void showMediaPreview(final java.util.List<Uri> uris, final String kind) {
            if (uris == null || uris.isEmpty()) return;
            final java.util.ArrayList<Uri> selected = new java.util.ArrayList<>(uris);
            final Uri first = selected.get(0);
            final boolean image = MediaStore.KIND_IMAGE.equals(kind);
            final boolean video = MediaStore.KIND_VIDEO.equals(kind);

            View v = getLayoutInflater().inflate(R.layout.dialog_media_preview, null, false);
            final android.widget.ImageView preview = v.findViewById(R.id.mediaPreview);
            final android.widget.ImageView badge = v.findViewById(R.id.mediaPlayBadge);
            final View host = v.findViewById(R.id.mediaHost);
            final android.widget.HorizontalScrollView thumbsScroll = v.findViewById(R.id.mediaThumbsScroll);
            final android.widget.LinearLayout thumbs = v.findViewById(R.id.mediaThumbs);
            TextView fileName = v.findViewById(R.id.mediaFileName);
            final TextView title = v.findViewById(R.id.mediaTitle);
            final RichEditText cap = v.findViewById(R.id.mediaCaptionInput);
            final android.widget.Switch noCompress = v.findViewById(R.id.mediaNoCompress);
            View noCompressRow = v.findViewById(R.id.mediaNoCompressRow);
            TextView asFile = v.findViewById(R.id.mediaAsFile);
            RichTextPanel.attach(v, cap);

            if (title != null) title.setText(video ? R.string.media_preview_video : R.string.media_preview_photo);
            // Compression applies to photos only; a video is always sent as is.
            if (noCompressRow != null) noCompressRow.setVisibility(image ? View.VISIBLE : View.GONE);
            if (asFile != null) asFile.setVisibility((image || video) ? View.VISIBLE : View.GONE);

            if (image) {
                host.setVisibility(View.VISIBLE);
                try { preview.setImageURI(first); } catch (Throwable ignored) {}
            } else if (video) {
                host.setVisibility(View.VISIBLE);
                if (badge != null) badge.setVisibility(View.VISIBLE);
                loadPreviewFrame(preview, first);
            } else {
                host.setVisibility(View.GONE);
            }
            if (!image && !video) {
                if (host != null) host.setVisibility(View.GONE);
            }
            if (!image) {
                String name = null;
                try {
                    android.database.Cursor c = getContentResolver().query(first, new String[]{android.provider.OpenableColumns.DISPLAY_NAME}, null, null, null);
                    if (c != null) { if (c.moveToFirst()) name = c.getString(0); c.close(); }
                } catch (Throwable ignored) {}
                if (name == null || name.isEmpty()) name = kind == null ? getString(R.string.attach_file) : kind;
                if (fileName != null) { fileName.setVisibility(View.VISIBLE); fileName.setText(name); }
            }

            if (image && thumbs != null) {
                if (thumbsScroll != null) thumbsScroll.setVisibility(View.VISIBLE);
                final int cellPx = dp(58);
                final int gapPx = dp(6);
                final Runnable[] refreshThumbs = new Runnable[1];
                refreshThumbs[0] = () -> {
                    thumbs.removeAllViews();
                    for (int i = 0; i < selected.size(); i++) {
                        final int idx = i;
                        android.widget.FrameLayout cell = new android.widget.FrameLayout(this);
                        android.widget.LinearLayout.LayoutParams lp =
                                new android.widget.LinearLayout.LayoutParams(cellPx, cellPx);
                        lp.setMargins(0, 0, gapPx, 0);
                        cell.setLayoutParams(lp);
                        cell.setBackgroundResource(R.drawable.bg_photo_rounded);
                        cell.setClipToOutline(true);
                        android.widget.ImageView iv = new android.widget.ImageView(this);
                        iv.setLayoutParams(new android.widget.FrameLayout.LayoutParams(
                                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                                android.view.ViewGroup.LayoutParams.MATCH_PARENT));
                        iv.setScaleType(android.widget.ImageView.ScaleType.CENTER_CROP);
                        try { iv.setImageURI(selected.get(idx)); } catch (Exception ignored) {}
                        cell.addView(iv);
                        if (selected.size() > 1) {
                            android.widget.TextView remove = new android.widget.TextView(this);
                            int rpx = dp(18);
                            android.widget.FrameLayout.LayoutParams rlp =
                                    new android.widget.FrameLayout.LayoutParams(rpx, rpx);
                            rlp.gravity = android.view.Gravity.TOP | android.view.Gravity.END;
                            rlp.setMargins(0, dp(2), dp(2), 0);
                            remove.setLayoutParams(rlp);
                            remove.setText("×");
                            remove.setTextColor(android.graphics.Color.WHITE);
                            remove.setTextSize(12f);
                            remove.setGravity(android.view.Gravity.CENTER);
                            remove.setBackgroundResource(R.drawable.bg_chat_header_island_circle);
                            remove.setOnClickListener(x -> {
                                if (idx < selected.size() && selected.size() > 1) {
                                    selected.remove(idx);
                                    refreshThumbs[0].run();
                                    try { preview.setImageURI(selected.get(0)); } catch (Exception ignored) {}
                                }
                            });
                            cell.addView(remove);
                        }
                        cell.setOnClickListener(x -> {
                            try { preview.setImageURI(selected.get(idx)); } catch (Exception ignored) {}
                        });
                        thumbs.addView(cell);
                    }
                    if (selected.size() < MediaStore.MAX_ALBUM_PHOTOS) {
                        android.widget.TextView add = new android.widget.TextView(this);
                        android.widget.LinearLayout.LayoutParams lp =
                                new android.widget.LinearLayout.LayoutParams(cellPx, cellPx);
                        add.setLayoutParams(lp);
                        add.setText("+");
                        add.setTextSize(24f);
                        add.setTextColor(androidx.core.content.ContextCompat.getColor(this, R.color.text_primary));
                        add.setGravity(android.view.Gravity.CENTER);
                        add.setBackgroundResource(R.drawable.bg_modal_item);
                        add.setContentDescription(getString(R.string.attach_photo));
                        add.setOnClickListener(x -> {
                            previewAppendMode = true;
                            pickImages.launch("image/*");
                        });
                        thumbs.addView(add);
                    }
                    if (title != null) {
                        title.setText(selected.size() > 1
                                ? getString(R.string.media_preview_photo) + " · " + selected.size()
                                : getString(R.string.media_preview_photo));
                    }
                };
                previewSelected = selected;
                previewRefresh = refreshThumbs[0];
                refreshThumbs[0].run();
            }

            final android.app.Dialog dlg = new android.app.Dialog(this);
            dlg.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
            dlg.setContentView(v);
            dlg.setCanceledOnTouchOutside(true);
            dlg.setOnDismissListener(d -> {
                if (previewSelected == selected) {
                    previewSelected = null;
                    previewRefresh = null;
                    previewAppendMode = false;
                }
            });
            final android.view.Window win = dlg.getWindow();
            if (win != null) {
                win.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
                win.addFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND);
                android.view.WindowManager.LayoutParams attrs = win.getAttributes();
                attrs.dimAmount = 0.55f;
                win.setAttributes(attrs);
                // Shrink the window when the keyboard opens, so the caption, the
                // switch and the buttons stay on screen.
                win.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
            }
            View close = v.findViewById(R.id.menuClose);
            if (close != null) close.setOnClickListener(x -> dlg.dismiss());
            View cancel = v.findViewById(R.id.mediaCancel);
            if (cancel != null) cancel.setOnClickListener(x -> dlg.dismiss());
            View send = v.findViewById(R.id.mediaSend);
            if (send != null) send.setOnClickListener(x -> {
                String text = RichText.toHtml(cap.getText()).trim();
                boolean keepOriginal = noCompress != null && noCompress.isChecked();
                final String[] reply = captureReplyForSend();
                final java.util.ArrayList<Uri> out = new java.util.ArrayList<>(selected);
                dlg.dismiss();
                if (out.isEmpty()) return;
                if (image && out.size() > 1) {
                    new Thread(() -> {
                        try {
                            xmpp.sendAlbum(peer, out, text, keepOriginal, reply[0], reply[1]);
                            ui.post(this::refresh);
                        } catch (Throwable t) {
                            com.haligali.messenger.util.DiagLog.e("UI", "sendAlbum failed: " + t);
                            ui.post(() -> Toast.makeText(ChatKitChatActivity.this, getString(R.string.toast_not_sent, t.getMessage() == null ? t.toString() : t.getMessage()), Toast.LENGTH_LONG).show());
                        }
                    }, "send-album").start();
                } else {
                    for (int i = 0; i < out.size(); i++) {
                        sendPickedMedia(out.get(i), kind, i == 0 ? text : "", keepOriginal);
                    }
                }
            });
            if (asFile != null) asFile.setOnClickListener(x -> {
                String text = RichText.toHtml(cap.getText()).trim();
                final java.util.ArrayList<Uri> out = new java.util.ArrayList<>(selected);
                dlg.dismiss();
                for (int i = 0; i < out.size(); i++) {
                    sendPickedMedia(out.get(i), MediaStore.KIND_FILE, i == 0 ? text : "", true);
                }
            });
            dlg.show();
            if (win != null) {
                // Narrow card: 340dp at most, with 24dp free on each side.
                int screenW = getResources().getDisplayMetrics().widthPixels;
                int width = Math.min(screenW - dp(48), dp(340));
                win.setLayout(width, android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
            }
            cap.requestFocus();
            keepPreviewAboveKeyboard(dlg, cap);
        }

        /**
         * Bounds the scrolling preview card to the space the window really has, so
         * the caption, the "no recompression" switch and the buttons stay reachable
         * while the keyboard is open. Runs again on every window size change.
         */
        private void keepPreviewAboveKeyboard(final android.app.Dialog dlg, final View caption) {
            final android.view.Window win = dlg.getWindow();
            if (win == null) return;
            final View root = win.getDecorView();
            final android.widget.ScrollView scroll = root.findViewById(R.id.mediaScroll);
            final View content = root.findViewById(R.id.mediaContent);
            if (scroll == null || content == null) return;
            final int[] last = {Integer.MIN_VALUE};
            root.getViewTreeObserver().addOnGlobalLayoutListener(() -> {
                int avail = root.getHeight();
                if (avail <= 0) return;
                int contentH = content.getHeight();
                int target = Math.min(contentH > 0 ? contentH : avail, avail);
                if (target == last[0]) return;
                last[0] = target;
                android.view.ViewGroup.LayoutParams lp = scroll.getLayoutParams();
                if (lp == null) return;
                lp.height = target;
                scroll.setLayoutParams(lp);
                scroll.post(() -> {
                    if (caption == null) return;
                    caption.requestRectangleOnScreen(new android.graphics.Rect(
                            0, 0, caption.getWidth(), caption.getHeight() + dp(8)), true);
                });
            });
        }

        /** First frame of a picked video, drawn in the preview card. */
        private void loadPreviewFrame(final android.widget.ImageView target, final Uri uri) {
            if (target == null || uri == null) return;
            new Thread(() -> {
                android.graphics.Bitmap frame = null;
                android.media.MediaMetadataRetriever mmr = new android.media.MediaMetadataRetriever();
                try {
                    mmr.setDataSource(this, uri);
                    frame = mmr.getFrameAtTime(0, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
                } catch (Throwable ignored) {
                } finally {
                    try { mmr.release(); } catch (Throwable ignored) {}
                }
                final android.graphics.Bitmap bmp = frame;
                ui.post(() -> { if (bmp != null && !isFinishing()) target.setImageBitmap(bmp); });
            }, "video-frame").start();
        }

        private void sendPickedMedia(Uri uri, String kind, String caption, boolean noCompress) {
            String perm = com.haligali.messenger.util.MediaStore.KIND_VOICE.equals(kind)
                    ? com.haligali.messenger.util.ChannelSettings.PERM_SEND_VOICE
                    : com.haligali.messenger.util.MediaStore.KIND_FILE.equals(kind)
                            ? com.haligali.messenger.util.ChannelSettings.PERM_SEND_FILES
                            : com.haligali.messenger.util.ChannelSettings.PERM_SEND_MEDIA;
            if (blockedByGroupRules(perm)) return;
            final String[] reply = captureReplyForSend();
            Toast.makeText(this, R.string.sending_attachment, Toast.LENGTH_SHORT).show();
            sender.sendMedia(uri, kind, caption, noCompress, reply[0], reply[1], mediaSendCallback());
        }

        private MessageSender.Callback mediaSendCallback() {
            return new MessageSender.Callback() {
                @Override public void onSent(boolean ok) { ui.post(ChatKitChatActivity.this::refresh); }
                @Override public void onError(String msg) {
                    Toast.makeText(ChatKitChatActivity.this, msg, Toast.LENGTH_LONG).show();
                }
                @Override public void showToast(int resId) {
                    Toast.makeText(ChatKitChatActivity.this, resId, Toast.LENGTH_SHORT).show();
                }
                @Override public void showToast(String text) {
                    Toast.makeText(ChatKitChatActivity.this, text, Toast.LENGTH_LONG).show();
                }
            };
        }

        private void retryDecrypt(Msg msg) {
            retryDecryptInternal(msg, true);
        }

        private void retryDecryptAuto(Msg msg) {
            retryDecryptInternal(msg, false);
        }

        private void retryDecryptInternal(Msg msg, boolean showToast) {
            if (msg == null) return;
            String p = msg.peer != null && !msg.peer.isEmpty() ? msg.peer : peer;
            if (p == null) return;
            if (showToast) {
                Toast.makeText(this, R.string.toast_key_refresh, Toast.LENGTH_SHORT).show();
            } else {
                long now = System.currentTimeMillis();
                Long last = autoDecryptRetryAt.get(p);
                if (last != null && now - last < 30_000L) return;
                autoDecryptRetryAt.put(p, now);
            }
            new Thread(() -> {
                try {
                    if (!xmpp.isConferenceJid(p)) {
                        xmpp.announceKey(p, true);
                    } else {
                        // Group OMEMO: there is no 1:1 key exchange; nudge sync/reconnect.
                        xmpp.ensureConnected();
                        xmpp.requestMamSync();
                    }
                } catch (Throwable t) {
                    com.haligali.messenger.util.DiagLog.w("CRYPTO", "decrypt retry failed peer=" + p, t);
                }
            }, "decrypt-retry").start();
        }

        private void showRetryDialog(Msg msg) {
            if (msg == null) return;
            com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                    .setTitle(R.string.retry_title)
                    .setMessage(msg.text == null ? "" : msg.text)
                    .setPositiveButton(R.string.retry, (d,w) -> {
                        new Thread(() -> {
                            if (msg.mediaKind != null && msg.mediaUrl != null) {
                                xmpp.resendMediaDescriptor(msg);
                            } else if (msg.mediaKind != null) {
                                ui.post(() -> Toast.makeText(this, R.string.err_retry_attachment, Toast.LENGTH_SHORT).show());
                            } else {
                                com.haligali.messenger.data.ChatStore.deleteMessageLocal(msg.peer, msg.id);
                                xmpp.sendMessage(msg.peer, msg.text);
                            }
                            ui.post(this::refresh);
                        }, "retry-send").start();
                    })
                    .setNegativeButton(android.R.string.cancel, null)
                    .show();
        }

        private void showMessageActions(Msg msg) { showMessageActions(msg, null); }

        private void showMessageActions(Msg msg, View anchor) {
            if (msg == null) return;
            if (SystemClock.uptimeMillis() < menuBlockUntilUptime) {
                com.haligali.messenger.util.DiagLog.i("MENU",
                        "suppressed action menu right after open id=" + msg.id);
                return;
            }
            final boolean protectedCh = com.haligali.messenger.data.ChatStore.isChannel(peer)
                    && com.haligali.messenger.util.ChannelSettings.protectedChannel(this, peer);
            MessageActionSheet sheet = MessageActionSheet.create(this, msg,
                    emoji -> {
                        try {
                            // Повторный выбор того же эмодзи снимает реакцию (как в эталоне).
                            String cur = msg.myReaction == null ? "" : msg.myReaction;
                            xmpp.setMyReaction(msg.peer, msg.id, emoji.equals(cur) ? "" : emoji);
                            if (adapter != null) adapter.refreshLike(msg);
                        } catch (Throwable ignored) {}
                    },
                    actionId -> handleMessageMenuAction(msg, actionId, protectedCh));
            if (sheet == null) return;
            View menu = sheet.getView();

            View forwardBtn = menu.findViewById(R.id.actionForward);
            if (forwardBtn != null && protectedCh) forwardBtn.setVisibility(View.GONE);

            TextView favText = menu.findViewById(R.id.textFavorite);
            boolean fav = com.haligali.messenger.util.ChatFolders.isFavorite(this, msg.id);
            if (favText != null) favText.setText(fav ? R.string.msg_unfavorite : R.string.msg_favorite);

            View editBtn = menu.findViewById(R.id.actionEdit);
            boolean room = XmppManager.isConferenceJid(peer);
            boolean channel = com.haligali.messenger.data.ChatStore.isChannel(peer);
            boolean isChannelAdmin = "OWNER".equals(channelRole) || "ADMIN".equals(channelRole);
            boolean canEdit = msg.outgoing && !msg.deletedForAll
                    && (msg.mediaKind == null || msg.mediaKind.isEmpty())
                    && msg.text != null && !msg.text.isEmpty()
                    && (!channel || isChannelAdmin)
                    && (!room || (!com.haligali.messenger.util.ChannelSettings.encrypted(this, peer)
                    && (!channel || isChannelAdmin)));
            if (editBtn != null) editBtn.setVisibility(canEdit ? View.VISIBLE : View.GONE);

            TextView pinText = menu.findViewById(R.id.textPin);
            boolean pinned = com.haligali.messenger.util.PinnedStore.isPinned(this, peer, msg.id);
            if (pinText != null) pinText.setText(pinned ? R.string.msg_unpin : R.string.msg_pin);

            if (activeMenu != null) activeMenu.dismiss();
            activeMenu = sheet;
            com.haligali.messenger.util.DiagLog.i("MENU", "bottom sheet show peer=" + peer + " id=" + msg.id);
            sheet.show();
        }

        /** Runs the chosen action after the bottom sheet has closed. */
        private void handleMessageMenuAction(final Msg msg, int actionId, boolean protectedCh) {
            if (msg == null) return;
            if (actionId == R.id.actionReply) {
                setReply(msg);
            } else if (actionId == R.id.actionCopy) {
                android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                String clip = msg.text == null ? "" : msg.text;
                if (com.haligali.messenger.util.Poll.isPoll(clip)) {
                    // Copy what the poll shows (question + options), not the
                    // raw HGPOLL1 protocol payload.
                    com.haligali.messenger.util.Poll.Data pd =
                            com.haligali.messenger.util.Poll.parse(clip);
                    if (pd != null) {
                        StringBuilder sb = new StringBuilder(pd.question == null ? "" : pd.question);
                        if (pd.options != null) {
                            for (String opt : pd.options) {
                                if (opt != null) sb.append("\n• ").append(opt);
                            }
                        }
                        clip = sb.toString();
                    }
                } else if (com.haligali.messenger.util.Article.isArticle(clip)) {
                    clip = com.haligali.messenger.util.Article.title(clip) + "\n\n"
                            + com.haligali.messenger.ui.RichText.toPlain(
                                    com.haligali.messenger.util.Article.body(clip));
                } else if (clip.matches("(?s).*</?[a-zA-Z][^>]*>.*")) {
                    // Formatted (bot) messages are HTML: copy what the user sees, not the tags.
                    clip = com.haligali.messenger.ui.RichText.toPlain(
                            clip.replaceAll("(?i)<(/?)code\\b", "<$1tt")).trim();
                }
                if (cm != null) cm.setPrimaryClip(android.content.ClipData.newPlainText("msg", clip));
                Toast.makeText(this, R.string.copied, Toast.LENGTH_SHORT).show();
            } else if (actionId == R.id.actionForward) {
                if (!protectedCh) showForwardPicker(msg);
            } else if (actionId == R.id.actionPin) {
                if (XmppManager.isConferenceJid(peer)
                        && !com.haligali.messenger.util.Permissions.canPin(
                        com.haligali.messenger.util.Permissions.fromRoomRole(channelRole))) {
                    Toast.makeText(this, R.string.msg_no_rights, Toast.LENGTH_SHORT).show();
                    return;
                }
                com.haligali.messenger.util.PinnedStore.toggle(this, peer, msg.id);
                com.haligali.messenger.util.PinnedSync.pushPeerAsync(this, peer);
                boolean nowPinned = com.haligali.messenger.util.PinnedStore.isPinned(this, peer, msg.id);
                Toast.makeText(this, nowPinned ? R.string.msg_pinned : R.string.msg_unpinned, Toast.LENGTH_SHORT).show();
                refreshPinnedBar();
            } else if (actionId == R.id.actionFavorite) {
                com.haligali.messenger.util.ChatFolders.toggleFavorite(this, msg.id);
                boolean nowFav = com.haligali.messenger.util.ChatFolders.isFavorite(this, msg.id);
                String favPeer = com.haligali.messenger.data.ChatStore.favoritesPeer();
                com.haligali.messenger.data.ChatStore.ensureThread(favPeer, getString(R.string.favorites_title),
                        com.haligali.messenger.model.ChatType.FAVORITES);
                com.haligali.messenger.data.ChatStore.setType(favPeer, com.haligali.messenger.model.ChatType.FAVORITES);
                if (nowFav) {
                    if (!com.haligali.messenger.data.ChatStore.isFavoritesPeer(peer)) {
                        String favTitle = com.haligali.messenger.data.ChatStore.titleFor(peer);
                        if (favTitle == null || favTitle.isEmpty()) favTitle = XmppManager.displayName(peer);
                        com.haligali.messenger.util.ChatFolders.saveFavoriteMeta(this, msg.id, peer,
                                favTitle, msgPreview(msg), msg.timestamp);
                    }
                    com.haligali.messenger.model.Msg copy = new com.haligali.messenger.model.Msg();
                    copy.id = msg.id;
                    copy.peer = favPeer;
                    copy.outgoing = false;
                    copy.text = msg.text;
                    copy.encrypted = msg.encrypted;
                    copy.timestamp = msg.timestamp > 0 ? msg.timestamp : System.currentTimeMillis();
                    copy.imageUri = msg.imageUri;
                    copy.status = 2;
                    copy.mediaUrl = msg.mediaUrl;
                    copy.mediaKey = msg.mediaKey;
                    copy.mime = msg.mime;
                    copy.fileName = msg.fileName;
                    copy.durationMs = msg.durationMs;
                    copy.waveform = msg.waveform;
                    copy.mediaLocalPath = msg.mediaLocalPath;
                    copy.mediaKind = msg.mediaKind;
                    copy.author = msg.author;
                    com.haligali.messenger.data.ChatStore.addMessage(copy);
                } else {
                    com.haligali.messenger.util.ChatFolders.removeFavoriteMeta(this, msg.id);
                    com.haligali.messenger.data.ChatStore.deleteMessageLocal(favPeer, msg.id);
                }
                Toast.makeText(this, nowFav ? R.string.msg_fav_added : R.string.msg_fav_removed, Toast.LENGTH_SHORT).show();
            } else if (actionId == R.id.actionRemind) {
                showRemindMenu(msg);
            } else if (actionId == R.id.actionSelect) {
                adapter.startSelection(msg);
                updateSelectionUi(adapter.getSelected().size());
            } else if (actionId == R.id.actionJumpFirst) {
                jumpToFirstMessage();
            } else if (actionId == R.id.actionEdit) {
                startEdit(msg);
            } else if (actionId == R.id.actionDelete) {
                confirmDeleteMessage(msg);
            }
        }

        private void loadMentionCandidates() {
            new Thread(() -> {
                try {
                    java.util.LinkedHashMap<String, Integer> map = new java.util.LinkedHashMap<>(); // name -> type
                    String own = "";
                    try { own = xmpp.ownLocalpart(); } catch (Throwable ignored) {}
                    if (XmppManager.isConferenceJid(peer)) {
                        // In a room: occupants (users) + room itself if it's a channel/group
                        for (String u : xmpp.roomOccupants(peer)) {
                            if (u != null && !u.isEmpty()) map.put(u, 0); // USER
                        }
                        // Add the room itself as channel/group
                        com.haligali.messenger.model.ChatType rt = ChatStore.typeOf(peer);
                        if (rt == com.haligali.messenger.model.ChatType.CHANNEL) {
                            String rn = com.haligali.messenger.util.Usernames.localpart(peer);
                            if (!rn.isEmpty()) map.put(rn, 1); // CHANNEL
                        } else if (rt == com.haligali.messenger.model.ChatType.GROUP) {
                            String rn = com.haligali.messenger.util.Usernames.localpart(peer);
                            if (!rn.isEmpty()) map.put(rn, 2); // GROUP
                        }
                    } else {
                        // Direct chat: peer + friends + direct conversations
                        String pl = com.haligali.messenger.util.Usernames.localpart(peer);
                        if (!pl.isEmpty()) map.put(pl, 0);
                        try {
                            for (String fj : com.haligali.messenger.util.FriendsStore.list(this)) {
                                String fn = com.haligali.messenger.util.Usernames.localpart(fj);
                                if (!fn.isEmpty()) map.put(fn, 0);
                            }
                        } catch (Throwable ignored) {}
                        try {
                            for (com.haligali.messenger.model.Conversation c : ChatStore.conversations()) {
                                if (c.type == com.haligali.messenger.model.ChatType.DIRECT
                                        || c.type == com.haligali.messenger.model.ChatType.SHOP) {
                                    String fn = com.haligali.messenger.util.Usernames.localpart(c.peer);
                                    if (!fn.isEmpty()) map.put(fn, 0);
                                } else if (c.type == com.haligali.messenger.model.ChatType.CHANNEL) {
                                    String fn = com.haligali.messenger.util.Usernames.localpart(c.peer);
                                    if (!fn.isEmpty()) map.put(fn, 1);
                                } else if (c.type == com.haligali.messenger.model.ChatType.GROUP) {
                                    String fn = com.haligali.messenger.util.Usernames.localpart(c.peer);
                                    if (!fn.isEmpty()) map.put(fn, 2);
                                }
                            }
                        } catch (Throwable ignored) {}
                        // Bots from conversations
                        try {
                            for (com.haligali.messenger.model.Conversation c : ChatStore.conversations()) {
                                if (c.peer != null && com.haligali.messenger.util.Usernames.isBot(c.peer)) {
                                    String fn = com.haligali.messenger.util.Usernames.localpart(c.peer);
                                    if (!fn.isEmpty()) map.put(fn, 3); // BOT
                                }
                            }
                        } catch (Throwable ignored) {}
                    }
                    map.remove("");
                    if (own != null && !own.isEmpty()) map.remove(own.toLowerCase(java.util.Locale.ROOT));
                    java.util.List<MentionCandidate> list = new java.util.ArrayList<>();
                    for (java.util.Map.Entry<String, Integer> e : map.entrySet()) {
                        list.add(new MentionCandidate(e.getKey(), e.getValue()));
                    }
                    synchronized (mentionCandidates) {
                        mentionCandidates.clear();
                        mentionCandidates.addAll(list);
                    }
                } catch (Throwable ignored) {}
            }, "mention-cands").start();
        }

        private static boolean isMentionChar(char c) {
            return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_';
        }

        private void updateMentionBar(android.text.Editable s) {
            View bar = findViewById(R.id.mentionBar);
            android.widget.LinearLayout list = findViewById(R.id.mentionList);
            if (bar == null || list == null || s == null) return;
            int cursor = input.getSelectionStart();
            if (cursor < 0 || cursor > s.length()) cursor = s.length();
            int at = -1;
            for (int i = cursor - 1; i >= 0; i--) {
                char ch = s.charAt(i);
                if (ch == '@') { at = i; break; }
                if (!isMentionChar(ch)) break;
            }
            if (at < 0 || (at > 0 && !Character.isWhitespace(s.charAt(at - 1)))) {
                bar.setVisibility(View.GONE);
                return;
            }
            String q = s.subSequence(at + 1, cursor).toString().toLowerCase(java.util.Locale.ROOT);
            if (q.isEmpty()) {
                bar.setVisibility(View.GONE);
                return;
            }
            // Group matches by type
            java.util.List<MentionCandidate> friends = new java.util.ArrayList<>();
            java.util.List<MentionCandidate> channels = new java.util.ArrayList<>();
            java.util.List<MentionCandidate> groups = new java.util.ArrayList<>();
            java.util.List<MentionCandidate> bots = new java.util.ArrayList<>();
            synchronized (mentionCandidates) {
                for (MentionCandidate cand : mentionCandidates) {
                    if (cand.name.startsWith(q)) {
                        switch (cand.type) {
                            case 1: channels.add(cand); break;
                            case 2: groups.add(cand); break;
                            case 3: bots.add(cand); break;
                            default: friends.add(cand); break;
                        }
                        if (friends.size() + channels.size() + groups.size() + bots.size() >= 8) break;
                    }
                }
            }
            if (friends.isEmpty() && channels.isEmpty() && groups.isEmpty() && bots.isEmpty()) {
                bar.setVisibility(View.GONE);
                return;
            }
            final int atPos = at;
            final int curPos = cursor;
            final View mentionBar = bar;
            list.removeAllViews();
            // Add sections in order: Friends → Channels → Groups → Bots
            addMentionSection(list, "👤 " + getString(R.string.mention_friends), friends, atPos, curPos, " 👤", mentionBar);
            addMentionSection(list, "📢 " + getString(R.string.mention_channels), channels, atPos, curPos, " 📢", mentionBar);
            addMentionSection(list, "👥 " + getString(R.string.mention_groups), groups, atPos, curPos, " 👥", mentionBar);
            addMentionSection(list, "🤖 " + getString(R.string.mention_bots), bots, atPos, curPos, " 🤖", mentionBar);
            bar.setVisibility(View.VISIBLE);
        }

        private void addMentionSection(android.widget.LinearLayout list, String header,
                                       java.util.List<MentionCandidate> items,
                                       int atPos, int curPos, String typeIcon, View mentionBar) {
            if (items.isEmpty()) return;
            // Section header
            TextView hdr = new TextView(this);
            hdr.setText(header);
            hdr.setTextColor(getColor(R.color.text_secondary));
            hdr.setTextSize(13);
            hdr.setPadding(dp(12), dp(8), dp(12), dp(4));
            com.haligali.messenger.util.FontPrefs.applyStyle(hdr, android.graphics.Typeface.BOLD);
            list.addView(hdr);
            // Chips
            for (final MentionCandidate cand : items) {
                TextView chip = new TextView(this);
                chip.setText("@" + cand.name + typeIcon);
                chip.setTextColor(getColor(R.color.text_primary));
                chip.setTextSize(15);
                chip.setPadding(dp(12), dp(7), dp(12), dp(7));
                chip.setBackgroundResource(R.drawable.bg_fmt_button);
                android.widget.LinearLayout.LayoutParams lp = new android.widget.LinearLayout.LayoutParams(
                        android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                        android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.setMarginEnd(dp(6));
                chip.setLayoutParams(lp);
                chip.setOnClickListener(v -> {
                    try {
                        android.text.Editable et = input.getText();
                        int st = Math.min(atPos, et.length());
                        int en = Math.min(curPos, et.length());
                        if (st <= en) {
                            et.replace(st, en, "@" + cand.name + " ");
                            input.setSelection(st + cand.name.length() + 2);
                        }
                    } catch (Throwable ignored) {}
                    mentionBar.setVisibility(View.GONE);
                });
                list.addView(chip);
            }
        }

        private void startEdit(Msg msg) {
            threadManager.startEdit(msg);
        }

        private void clearEditing() {
            threadManager.clearEditing();
        }

        private void openComments(Msg msg) {
            if (msg == null || msg.peer == null || msg.id == null) return;
            if (!com.haligali.messenger.util.ChannelSettings.commentsMayShow(this, msg.peer)) {
                Toast.makeText(this, R.string.channel_comments_disabled, Toast.LENGTH_SHORT).show();
                return;
            }
            String preview = replyAuthor(msg) + "\u241F" + msgPreview(msg);
            startActivity(ChannelCommentsActivity.intentFor(this, msg, preview));
        }

        private void setReply(Msg msg) {
            threadManager.setReply(msg);
        }

        private void clearReply() {
            threadManager.clearReply();
        }

        private void jumpToMessage(String replyToId) {
            threadManager.jumpToMessage(replyToId);
        }

        private String msgPreview(Msg msg) {
            if (msg == null) return "";
            if (msg.deletedForAll) return getString(R.string.msg_reply_message);
            if (com.haligali.messenger.util.Poll.isPoll(msg.text)) {
                com.haligali.messenger.util.Poll.Data pd = com.haligali.messenger.util.Poll.parse(msg.text);
                if (pd != null) return pd.question;
            }
            if (msg.mediaKind != null && !"text".equals(msg.mediaKind)) {
                String label = com.haligali.messenger.util.MediaStore.displayLabel(msg);
                if (msg.text != null && !msg.text.isEmpty() && !msg.text.equals(label)
                        && !msg.text.startsWith("📷") && !msg.text.startsWith("🎬")
                        && !msg.text.startsWith("🎤") && !msg.text.startsWith("🎵") && !msg.text.startsWith("📎")) {
                    return label + ": " + RichText.toPlain(msg.text).replace("\n", " ");
                }
                return label != null ? label : getString(R.string.msg_reply_message);
            }
            if (msg.text != null && !msg.text.isEmpty()) return RichText.toPlain(msg.text).replace("\n", " ");
            if (msg.mediaKind != null) return com.haligali.messenger.util.MediaStore.displayLabel(msg);
            return getString(R.string.msg_reply_message);
        }

        private String replyAuthor(Msg msg) {
            if (msg == null) return getString(R.string.msg_reply_quote);
            if (msg.outgoing) return getString(R.string.you_sender);
            if (msg.author != null && !msg.author.trim().isEmpty()) {
                return XmppManager.replyAuthorName(msg, peer);
            }
            if (peer != null && !XmppManager.isConferenceJid(peer)) {
                if (titleBase != null && !titleBase.isEmpty()) return titleBase;
                return XmppManager.displayName(peer);
            }
            return getString(R.string.msg_reply_quote);
        }

        private void showStickerPackPreview(String link) {
            StickerPreview.showLink(this, link, () -> {
                if (pickerRender != null) pickerRender.run();
            });
        }

        private int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density); }

        /**
         * Light theme keeps the light theme-aware scrim so dark status-bar icons
         * and dark header text stay readable; dark theme uses the stronger dark
         * contrast scrim. Called after inflation, when the active theme is final.
         */
        private void applyChatHeaderScrimTheme() {
            View scrim = findViewById(R.id.chatHeaderScrim);
            if (scrim == null) return;
            boolean dark = com.haligali.messenger.util.ThemePrefs.isDark(this);
            scrim.setBackgroundResource(dark
                    ? R.drawable.bg_chat_header_scrim
                    : R.drawable.bg_chat_top_scrim);
        }

        /**
         * Matches the scrim to the measured header height (status bar inset +
         * header controls) and leaves a short fade below the pills. Only the
         * overlay height changes; list padding and touch handling are untouched.
         */
        private void refreshChatHeaderScrim() {
            View scrim = findViewById(R.id.chatHeaderScrim);
            if (scrim == null) return;
            View header = findViewById(R.id.chatHeader);
            int headerH = header != null && header.getHeight() > 0
                    ? header.getHeight()
                    : getResources().getDimensionPixelSize(R.dimen.hg_chat_header_height);
            int height = Math.max(headerH + dp(36), dp(120));
            android.view.ViewGroup.LayoutParams lp = scrim.getLayoutParams();
            if (lp != null && lp.height != height) {
                lp.height = height;
                scrim.setLayoutParams(lp);
            }
        }

        /**
         * The message list starts at the very top of the screen; its first item is
         * inset by the full header height (status bar safe inset + header controls),
         * then scrolls underneath the transparent overlay header. When the pinned
         * strip is visible, it sits just under the header and the list inset grows
         * by the strip height so messages never hide behind it.
         */
        private void refreshChatListTopPadding() {
            if (list == null) return;
            View header = findViewById(R.id.chatHeader);
            int headerH = getResources().getDimensionPixelSize(R.dimen.hg_chat_header_height);
            if (header != null && header.getHeight() > 0) headerH = header.getHeight();
            View bar = findViewById(R.id.pinnedBar);
            int barH = 0;
            if (bar != null) {
                ViewGroup.LayoutParams lp = bar.getLayoutParams();
                if (lp instanceof android.widget.FrameLayout.LayoutParams) {
                    int topMargin = headerH + dp(10);
                    if (((android.widget.FrameLayout.LayoutParams) lp).topMargin != topMargin) {
                        ((android.widget.FrameLayout.LayoutParams) lp).topMargin = topMargin;
                        bar.setLayoutParams(lp);
                    }
                }
                if (bar.getVisibility() == View.VISIBLE) {
                    // Before the first measure use a safe fallback so the first
                    // message does not jump under the strip for one frame.
                    barH = (bar.getHeight() > 0 ? bar.getHeight() : dp(56)) + dp(10);
                }
            }
            int top = headerH + barH;
            if (list.getPaddingTop() != top) {
                list.setPadding(list.getPaddingStart(), top, list.getPaddingEnd(), list.getPaddingBottom());
            }
            // No padding clip: bubbles must scroll under both the transparent
            // header and the floating composer. clipToPadding is all-or-nothing,
            // so clipping at the top hard-cut the list at the composer edge.
            list.setClipToPadding(false);
        }

        /** Keeps the last message visible above the floating composer/island. */
        private void refreshChatListBottomPadding() {
            if (list == null) return;
            View composer = findViewById(R.id.composerHost);
            View readOnly = findViewById(R.id.channelReadOnly);
            View muteBar = findViewById(R.id.channelMuteBar);
            View joinBar = findViewById(R.id.channelJoinBar);
            View dock = findViewById(R.id.roomAppsBar);
            int overlayH = 0;
            if (composer != null && composer.getVisibility() != View.GONE) overlayH = Math.max(overlayH, composer.getHeight());
            View selBar = findViewById(R.id.selectionBottomBar);
            if (selBar != null && selBar.getVisibility() != View.GONE) overlayH = Math.max(overlayH, selBar.getHeight());
            if (readOnly != null && readOnly.getVisibility() != View.GONE) overlayH = Math.max(overlayH, readOnly.getHeight());
            if (muteBar != null && muteBar.getVisibility() != View.GONE) overlayH = Math.max(overlayH, muteBar.getHeight());
            if (joinBar != null && joinBar.getVisibility() != View.GONE) overlayH = Math.max(overlayH, joinBar.getHeight() + dp(14));
            // The dock is anchored to the bottom like the composer; lift it above
            // whichever bottom bar is currently visible and add its own height
            // to the message list inset so the last bubble stays readable.
            if (dock != null) {
                boolean dockVisible = dock.getVisibility() != View.GONE;
                dock.setTranslationY(-overlayH);
                if (dockVisible) overlayH += dock.getHeight();
            }
            list.setPadding(list.getPaddingStart(), list.getPaddingTop(), list.getPaddingEnd(), overlayH + dp(12));
            list.setClipToPadding(false);
        }

        /** Width for the three-dot/list menus: roomy enough for 17sp labels, never edge-to-edge. */
        private int menuWidth() {
            int screenW = getResources().getDisplayMetrics().widthPixels;
            return Math.max(dp(240), Math.min(dp(280), screenW - dp(48)));
        }

        private void confirmDeleteMessage(Msg msg) {
            View menu = getLayoutInflater().inflate(R.layout.delete_msg_menu, null, false);
            final android.widget.PopupWindow popup = new android.widget.PopupWindow(
                    menu, android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT, true);
            popup.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
            popup.setOutsideTouchable(false);
            popup.setElevation(dp(8));
            PopupKit.close(menu, popup::dismiss);
            View delAll = menu.findViewById(R.id.actionDeleteAll);
            if (delAll != null) delAll.setVisibility(msg.outgoing ? View.VISIBLE : View.GONE);
            // Room rules: channels — only managers delete; groups — managers any, members own (local only).
            if (ChatStore.isChannel(peer) || ChatStore.typeOf(peer) == com.haligali.messenger.model.ChatType.GROUP) {
                final boolean isGroup = ChatStore.typeOf(peer) == com.haligali.messenger.model.ChatType.GROUP;
                final View delLocalRow = menu.findViewById(R.id.actionDeleteLocal);
                if (delLocalRow != null) delLocalRow.setVisibility(View.GONE);
                if (delAll != null) delAll.setVisibility(View.GONE);
                new Thread(() -> {
                    boolean mgr = false;
                    try {
                        mgr = XmppManager.get(ChatKitChatActivity.this).isRoomManager(
                                peer, XmppManager.get(ChatKitChatActivity.this).ownBareJid());
                    } catch (Throwable ignored) {}
                    com.haligali.messenger.util.DiagLog.i("DELETE",
                            "delete gate peer=" + peer + " manager=" + mgr + " role=" + channelRole);
                    final boolean isMgr = mgr;
                    ui.post(() -> {
                        if (!popup.isShowing()) return;
                        boolean allow = isMgr || (isGroup && msg.outgoing);
                        if (!allow) {
                            popup.dismiss();
                            Toast.makeText(ChatKitChatActivity.this, R.string.msg_delete_no_rights, Toast.LENGTH_SHORT).show();
                            return;
                        }
                        if (delLocalRow != null) delLocalRow.setVisibility(View.VISIBLE);
                        if (delAll != null) delAll.setVisibility(isMgr ? View.VISIBLE : View.GONE);
                    });
                }, "delete-gate").start();
            }
            menu.findViewById(R.id.actionDeleteLocal).setOnClickListener(v -> {
                popup.dismiss();
                com.haligali.messenger.data.ChatStore.deleteMessageLocal(msg.peer, msg.id);
                refresh();
            });
            if (delAll != null) delAll.setOnClickListener(v -> {
                popup.dismiss();
                com.haligali.messenger.XmppManager.get(this).deleteMessageForAll(msg.peer, msg.id);
                refresh();
                ui.postDelayed(() -> { try { ChatStore.purgeTombstones(peer); } catch (Throwable ignored) {} }, 2 * 60 * 1000L + 1000L);
            });
            popup.showAtLocation(list, android.view.Gravity.CENTER, 0, 0);
        }

        private void showForwardPicker(Msg msg) {
            startActivity(ForwardPickerActivity.intent(this, msg, peer));
        }
        private void forwardMessageTo(Msg msg, String toPeer) {
            new Thread(() -> {
                try {
                    if (msg.mediaKind != null && (msg.mediaLocalPath != null || msg.imageUri != null)) {
                        // forward as media by reusing local file/url if present
                        String local = msg.mediaLocalPath != null ? msg.mediaLocalPath : msg.imageUri;
                        Uri uri = null;
                        if (local != null) {
                            if (local.startsWith("content://") || local.startsWith("file://")) uri = Uri.parse(local);
                            else uri = Uri.fromFile(new java.io.File(local));
                        }
                        if (uri != null) {
                            String caption = (msg.text != null && !msg.text.startsWith("📷") && !msg.text.startsWith("🎤") && !msg.text.startsWith("📎")) ? msg.text : "";
                            xmpp.sendMedia(toPeer, uri, msg.mediaKind, caption, msg.durationMs, msg.waveform);
                        } else if (msg.text != null && !msg.text.isEmpty()) {
                            xmpp.sendMessage(toPeer, msg.text);
                        }
                    } else {
                        String text = msg.text == null ? "" : msg.text;
                        if (!text.isEmpty()) xmpp.sendMessage(toPeer, text);
                    }
                    xmpp.recordRepost(msg.peer, msg.id, toPeer);
                    ui.post(() -> Toast.makeText(this, R.string.msg_forwarded, Toast.LENGTH_SHORT).show());
                } catch (Throwable t) {
                    ui.post(() -> Toast.makeText(this, R.string.msg_save_failed, Toast.LENGTH_SHORT).show());
                }
            }, "forward-msg").start();
        }

        private void saveMessageMedia(Msg msg) { saveMessageMedia(msg, false); }

        private void saveMessageMedia(final Msg msg, final boolean fromDownload) {
            String local = msg.mediaLocalPath;
            if (local == null && msg.imageUri != null) local = msg.imageUri;
            if (local == null && !fromDownload && msg.mediaUrl != null && msg.mediaKey != null) {
                // Not downloaded yet: fetch the decrypted copy first, then
                // save it through the normal path below (one retry only).
                Toast.makeText(this, R.string.media_save, Toast.LENGTH_SHORT).show();
                new Thread(() -> {
                    try {
                        java.io.File f = com.haligali.messenger.util.MediaStore.downloadDecrypted(
                                getApplicationContext(), msg.mediaUrl, msg.mediaKey,
                                msg.fileName != null ? msg.fileName : "hydra_file");
                        if (f != null) msg.mediaLocalPath = f.getAbsolutePath();
                    } catch (Throwable ignored) {}
                    ui.post(() -> saveMessageMedia(msg, true));
                }, "save-media-dl").start();
                return;
            }
            if (local == null) {
                Toast.makeText(this, R.string.msg_save_failed, Toast.LENGTH_SHORT).show();
                return;
            }
            try {
                Uri src = local.startsWith("content://") || local.startsWith("file://")
                        ? Uri.parse(local) : Uri.fromFile(new java.io.File(local));
                String name = msg.fileName != null ? msg.fileName : ("haligali_" + System.currentTimeMillis());
                String mime = msg.mime != null ? msg.mime : "application/octet-stream";
                java.io.InputStream in;
                if ("content".equals(src.getScheme())) in = getContentResolver().openInputStream(src);
                else in = new java.io.FileInputStream(new java.io.File(src.getPath()));
                if (in == null) throw new IllegalStateException("no input");
                if (android.os.Build.VERSION.SDK_INT >= 29) {
                    android.content.ContentValues cv = new android.content.ContentValues();
                    cv.put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, name);
                    cv.put(android.provider.MediaStore.MediaColumns.MIME_TYPE, mime);
                    cv.put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, android.os.Environment.DIRECTORY_DOWNLOADS + "/hydrachat");
                    Uri dest = getContentResolver().insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                    if (dest == null) throw new IllegalStateException("no dest");
                    try (java.io.OutputStream os = getContentResolver().openOutputStream(dest)) {
                        byte[] buf = new byte[8192]; int n; while ((n = in.read(buf)) >= 0) os.write(buf, 0, n);
                    }
                    in.close();
                } else {
                    java.io.File dir = new java.io.File(
                            android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS),
                            "hydrachat");
                    if (!dir.exists()) dir.mkdirs();
                    java.io.File out = new java.io.File(dir, name);
                    try (java.io.OutputStream os = new java.io.FileOutputStream(out)) {
                        byte[] buf = new byte[8192]; int n; while ((n = in.read(buf)) >= 0) os.write(buf, 0, n);
                    }
                    in.close();
                }
                Toast.makeText(this, R.string.msg_saved, Toast.LENGTH_SHORT).show();
            } catch (Throwable t) {
                Toast.makeText(this, R.string.msg_save_failed, Toast.LENGTH_SHORT).show();
            }
        }

        /** Built-in emoji tab content (inserted into the composer, panel stays open). */
        private final String[] pickerEmojis = new String[]{
                "😀", "😂", "😍", "🥰", "😘", "😎", "🤩", "🥳", "😇", "🤪",
                "😜", "😴", "🤔", "🫠", "🫡", "🤯", "🥺", "😢", "😡", "😱",
                "🙄", "😬", "🤗", "🙏", "👏", "👍", "👌", "🤝", "💯", "🔥",
                "❤️", "💔", "💕", "🧡", "💛", "💚", "💙", "💜", "🖤", "🤍",
                "🎉", "🎂", "🍺", "☕", "🌹", "⚡", "⭐", "💪", "👋", "✌️",
                "🤞", "🫶", "👀", "💤", "😹", "😻", "🐶", "🐱", "🦄", "🐸",
                "🌸", "🍀", "🌈", "☀️", "🌙", "🍕", "🍫", "🎁", "🎈", "💎",
                "🚀", "🏆", "💰", "📱", "🎧", "🎮", "⚽", "🏀", "🚗", "🏖️",
                "😅", "😆", "😉", "😊", "🙂", "😋", "😛", "🤤", "😌", "😷",
                "🤒", "🤕", "🤑", "🤠", "🥸", "😈", "👻", "👽", "🤖", "💩",
                "🙌", "👊", "💥", "✨", "❄️", "🌊", "🍓", "🍇", "🌺", "🦋"
        };

        /** Seed for the "Frequently used" section before anything was tapped. */
        private final String[] pickerDefaultFrequent = new String[]{
                "😂", "😍", "🥰", "😎", "🤔", "👍", "🙏", "👏", "🔥", "❤️",
                "🎉", "💯", "😀", "😘", "🥳", "😢", "💪", "👋", "✨", "⭐",
                "🫶", "🤩", "😴", "🤗"
        };

        // Rail/grid section sentinels (Telegram-style picker).
        private static final String FREQUENT_PICKER_PACK = "\u0001frequent";
        private static final String BUILTIN_EMOJI_PACK = "\u0001builtin";
        private static final String RECENT_STICKER_PACK = "\u0001recent";
        private static final String FAVORITE_STICKER_PACK = "\u0001fav";

        private static final class PickerState {
            int mode = 0; // 0 emoji, 1 stickers, 2 video stickers
            String query = "";
            final java.util.Map<String, Integer> sectionPos = new java.util.HashMap<>();
        }

        private static final class PickerEntry {
            final com.haligali.messenger.util.StickerStore.Pack pack;
            final com.haligali.messenger.util.StickerStore.Sticker sticker;
            PickerEntry(com.haligali.messenger.util.StickerStore.Pack p,
                        com.haligali.messenger.util.StickerStore.Sticker s) {
                pack = p;
                sticker = s;
            }
        }

        /** Full-width section header in the continuous picker grid. */
        private static final class PickerHeader {
            final String key;
            final String title;
            final boolean clearable;
            PickerHeader(String k, String t, boolean c) {
                key = k;
                title = t;
                clearable = c;
            }
        }

        // Inline bottom panel (Telegram-style): included in the chat layout
        // under the composer, slid up/down instead of a centered popup.
        private View pickerPanel;
        private androidx.compose.ui.platform.ComposeView composePickerPanel;
        private boolean pickerOpen = false;
        private PickerState pickerState;
        private volatile long lastStickerSyncMs = 0;
        private PickerGridAdapter pickerGridAdapter;
        private PickerRailAdapter pickerRailAdapter;
        private androidx.recyclerview.widget.RecyclerView pickerGridView;
        private androidx.recyclerview.widget.RecyclerView pickerRailView;
        private TextView pickerTabEmoji;
        private TextView pickerTabStickers;
        private TextView pickerTabVideo;
        private android.widget.EditText pickerSearchView;
        private View pickerVideoBox;
        private TextView pickerEmptyView;
        private ImageButton pickerSideBtn;
        private View pickerSectionBar;
        private TextView pickerSectionTitleView;
        private TextView pickerSectionClearView;
        private Runnable pickerRender;
        private boolean pickerDragCandidate = false;
        private boolean pickerDragging = false;
        private boolean pickerDragOverGrid = false;
        private float pickerDragStartX, pickerDragStartY;
        private long pickerDragStartTime;

        private boolean matchesPickerSticker(com.haligali.messenger.util.StickerStore.Sticker st, String q) {
            String[] fields = new String[]{st.keywords, st.name, st.value, st.alt};
            for (String f : fields) {
                if (f != null && f.toLowerCase(java.util.Locale.ROOT).contains(q)) return true;
            }
            return false;
        }

        private void setTabPills(TextView a, TextView b, TextView c, int mode) {
            TextView[] tabs = new TextView[]{a, b, c};
            for (int i = 0; i < tabs.length; i++) {
                TextView t = tabs[i];
                if (t == null) continue;
                boolean on = mode == i;
                t.setBackgroundResource(on ? R.drawable.bg_tab_active : 0);
                t.setTextColor(ContextCompat.getColor(this,
                        on ? R.color.hg_primary_text : R.color.text_secondary));
                com.haligali.messenger.util.FontPrefs.applyStyle(t, on  ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
            }
        }

        private void setPickerSpan(androidx.recyclerview.widget.RecyclerView grid, int span) {
            if (grid == null) return;
            androidx.recyclerview.widget.RecyclerView.LayoutManager lm = grid.getLayoutManager();
            if (lm instanceof androidx.recyclerview.widget.GridLayoutManager) {
                ((androidx.recyclerview.widget.GridLayoutManager) lm).setSpanCount(span);
            }
        }

        private void addPickerHeader(PickerState state, PickerGridAdapter ga,
                                     String key, String title, boolean clearable) {
            state.sectionPos.put(key, ga.items.size());
            ga.items.add(new PickerHeader(key, title, clearable));
        }

        private com.haligali.messenger.util.StickerStore.Pack findPackByName(
                java.util.List<com.haligali.messenger.util.StickerStore.Pack> packs, String name) {
            if (packs == null || name == null) return null;
            for (com.haligali.messenger.util.StickerStore.Pack p : packs) {
                if (p != null && name.equals(p.name)) return p;
            }
            return null;
        }

        /** Frequent emoji grid objects: unicode Strings and/or custom-emoji entries. */
        private java.util.List<Object> buildFrequentEmojiItems(
                java.util.List<com.haligali.messenger.util.StickerStore.Pack> emojiPacks) {
            java.util.ArrayList<Object> out = new java.util.ArrayList<>();
            for (String key : com.haligali.messenger.util.PickerRecent.emojiKeys(this)) {
                if (out.size() >= 24) break;
                if (key.startsWith("u\u0001")) {
                    String e = key.substring(2);
                    if (!e.isEmpty()) out.add(e);
                } else if (key.startsWith("e\u0001")) {
                    String[] parts = key.split("\u0001", -1);
                    if (parts.length != 3) continue;
                    try {
                        int idx = Integer.parseInt(parts[2]);
                        com.haligali.messenger.util.StickerStore.Pack p =
                                findPackByName(emojiPacks, parts[1]);
                        if (p != null && idx >= 0 && idx < p.items.size() && p.items.get(idx) != null) {
                            out.add(new PickerEntry(p, p.items.get(idx)));
                        }
                    } catch (Throwable ignored) {}
                }
            }
            if (out.isEmpty()) {
                for (String e : pickerDefaultFrequent) out.add(e);
            }
            return out;
        }

        private java.util.List<Object> resolveRecentStickers(
                java.util.List<com.haligali.messenger.util.StickerStore.Pack> allPacks) {
            java.util.ArrayList<Object> out = new java.util.ArrayList<>();
            for (String key : com.haligali.messenger.util.PickerRecent.stickerKeys(this)) {
                if (out.size() >= 24) break;
                String[] parts = key.split("\u0001", -1);
                if (parts.length != 2) continue;
                try {
                    int idx = Integer.parseInt(parts[1]);
                    com.haligali.messenger.util.StickerStore.Pack p =
                            findPackByName(allPacks, parts[0]);
                    if (p != null && idx >= 0 && idx < p.items.size() && p.items.get(idx) != null
                            && !isEmojiPack(p) && !isEmojiGlyphSticker(p.items.get(idx))) {
                        out.add(new PickerEntry(p, p.items.get(idx)));
                    }
                } catch (Throwable ignored) {}
            }
            return out;
        }

        private java.util.List<Object> resolveFavoriteStickers(
            java.util.List<com.haligali.messenger.util.StickerStore.Pack> allPacks) {
            java.util.ArrayList<Object> out = new java.util.ArrayList<>();
            for (String key : com.haligali.messenger.util.PickerRecent.favoriteKeys(this)) {
                String[] parts = key.split("\u0001", -1);
                if (parts.length != 2) continue;
                try {
                    int idx = Integer.parseInt(parts[1]);
                    com.haligali.messenger.util.StickerStore.Pack p =
                            findPackByName(allPacks, parts[0]);
                    if (p != null && idx >= 0 && idx < p.items.size() && p.items.get(idx) != null
                            && !isEmojiPack(p) && !isEmojiGlyphSticker(p.items.get(idx))) {
                        out.add(new PickerEntry(p, p.items.get(idx)));
                    }
                } catch (Throwable ignored) {}
            }
            return out;
        }

        private boolean isEmojiGlyphSticker(com.haligali.messenger.util.StickerStore.Sticker s) {
            return s != null && "emoji".equals(s.type) && s.url == null && s.value != null;
        }

        /*. Legacy packs stored plain emoji strings as regular packs:
         *  a pack whose items are all glyph-only belongs on the emoji tab. */
        private boolean isEmojiPack(com.haligali.messenger.util.StickerStore.Pack p) {
            if (p == null) return false;
            if ("emoji".equals(p.type)) return true;
            if (p.items == null || p.items.isEmpty()) return false;
            for (com.haligali.messenger.util.StickerStore.Sticker s : p.items) {
                if (s != null && !isEmojiGlyphSticker(s)) return false;
            }
            return true;
        }

        private void updatePickerSectionBar(String title, boolean clearable) {
            if (pickerSectionBar == null) return;
            if (title == null || title.isEmpty()) {
                pickerSectionBar.setVisibility(View.GONE);
                return;
            }
            pickerSectionBar.setVisibility(View.VISIBLE);
            if (pickerSectionTitleView != null) pickerSectionTitleView.setText(title);
            if (pickerSectionClearView != null) {
                pickerSectionClearView.setVisibility(clearable ? View.VISIBLE : View.GONE);
            }
        }

        private void renderPickerInto(PickerState state, PickerGridAdapter gridAdapter,
                                      PickerRailAdapter railAdapter,
                                      androidx.recyclerview.widget.RecyclerView grid,
                                      androidx.recyclerview.widget.RecyclerView rail,
                                      TextView tabEmoji, TextView tabStickers, TextView tabVideo,
                                      android.widget.EditText search, View videoBox,
                                      TextView emptyView, ImageButton sideBtn, View searchRow) {
            setTabPills(tabEmoji, tabStickers, tabVideo, state.mode);
            boolean stickers = state.mode == 1;
            boolean video = state.mode == 2;
            if (sideBtn != null) {
                // Telegram: gear (pack settings) on stickers, backspace elsewhere.
                sideBtn.setImageResource(stickers ? R.drawable.ic_settings : R.drawable.ic_backspace);
                sideBtn.setContentDescription(getString(stickers
                        ? R.string.create_sticker_pack : R.string.picker_backspace));
            }
            if (searchRow != null) searchRow.setVisibility(video ? View.GONE : View.VISIBLE);
            if (rail != null) rail.setVisibility(stickers && state.query.isEmpty() || state.mode == 0 ? View.VISIBLE : View.GONE);
            if (videoBox != null) videoBox.setVisibility(video ? View.VISIBLE : View.GONE);
            if (grid != null) grid.setVisibility(video ? View.GONE : View.VISIBLE);
            if (emptyView != null) emptyView.setVisibility(View.GONE);
            if (gridAdapter == null) return;
            gridAdapter.emojiGrid = state.mode == 0;
            state.sectionPos.clear();

            gridAdapter.items.clear();
            if (video) {
                updatePickerSectionBar(null, false);
                setPickerSpan(grid, 4);
                gridAdapter.notifyDataSetChanged();
                return;
            }

            java.util.List<com.haligali.messenger.util.StickerStore.Pack> packs =
                    com.haligali.messenger.util.StickerStore.packs(this);

            if (state.mode == 0) {
                // Emoji tab, Telegram-style continuous sections:
                // Frequently used -> All emoji -> custom emoji packs (the rail
                // chip of a pack is its first emoji, never the name).
                java.util.List<com.haligali.messenger.util.StickerStore.Pack> emojiPacks =
                        new java.util.ArrayList<>();
                for (com.haligali.messenger.util.StickerStore.Pack p : packs) {
                    if (isEmojiPack(p)) emojiPacks.add(p);
                }
                addPickerHeader(state, gridAdapter, FREQUENT_PICKER_PACK,
                        getString(R.string.picker_frequent), false);
                gridAdapter.items.addAll(buildFrequentEmojiItems(emojiPacks));
                addPickerHeader(state, gridAdapter, BUILTIN_EMOJI_PACK,
                        getString(R.string.picker_all_emoji), false);
                for (final String e : pickerEmojis) gridAdapter.items.add(e);
                for (com.haligali.messenger.util.StickerStore.Pack p : emojiPacks) {
                    addPickerHeader(state, gridAdapter, p.name, p.name, false);
                    for (com.haligali.messenger.util.StickerStore.Sticker st : p.items) {
                        if (st != null) gridAdapter.items.add(new PickerEntry(p, st));
                    }
                    gridAdapter.items.add(new PickerEntry(p, null)); // share footer
                }
                setPickerSpan(grid, 8);
                if (railAdapter != null) {
                    railAdapter.packs.clear();
                    railAdapter.packs.add(new com.haligali.messenger.util.StickerStore.Pack(
                            FREQUENT_PICKER_PACK, new java.util.ArrayList<>(), true));
                    railAdapter.packs.add(new com.haligali.messenger.util.StickerStore.Pack(
                            BUILTIN_EMOJI_PACK, new java.util.ArrayList<>(), true));
                    railAdapter.packs.addAll(emojiPacks);
                    railAdapter.emojiMode = true;
                    railAdapter.activeName = FREQUENT_PICKER_PACK;
                    railAdapter.notifyDataSetChanged();
                }
                updatePickerSectionBar(getString(R.string.picker_frequent), false);
                gridAdapter.notifyDataSetChanged();
                if (grid != null) grid.scrollToPosition(0);
                return;
            }

            // Stickers tab: regular packs only (custom emoji lives on emoji tab).
            java.util.List<com.haligali.messenger.util.StickerStore.Pack> regular =
                    new java.util.ArrayList<>();
            for (com.haligali.messenger.util.StickerStore.Pack p : packs) {
                if (!isEmojiPack(p)) regular.add(p);
            }

            if (railAdapter != null) {
                railAdapter.packs.clear();
                railAdapter.packs.addAll(regular);
                railAdapter.packs.add(0, new com.haligali.messenger.util.StickerStore.Pack(
                        FAVORITE_STICKER_PACK, new java.util.ArrayList<>(), true));
                railAdapter.emojiMode = false;
                railAdapter.activeName = null;
            }

            if (!state.query.isEmpty()) {
                // Search across every regular pack (keywords/name/value/alt).
                String q = state.query.toLowerCase(java.util.Locale.ROOT);
                boolean full = false;
                for (com.haligali.messenger.util.StickerStore.Pack p : regular) {
                    if (full) break;
                    for (com.haligali.messenger.util.StickerStore.Sticker st : p.items) {
                        if (st != null && !isEmojiGlyphSticker(st) && matchesPickerSticker(st, q)) {
                            gridAdapter.items.add(new PickerEntry(p, st));
                            if (gridAdapter.items.size() >= 240) {
                                full = true;
                                break;
                            }
                        }
                    }
                }
                updatePickerSectionBar(null, false);
                setPickerSpan(grid, 4);
                gridAdapter.notifyDataSetChanged();
                if (gridAdapter.items.isEmpty() && emptyView != null && grid != null) {
                    emptyView.setVisibility(View.VISIBLE);
                    grid.setVisibility(View.GONE);
                }
                return;
            }

            java.util.List<Object> favorites = resolveFavoriteStickers(packs);
            if (!favorites.isEmpty()) {
                addPickerHeader(state, gridAdapter, FAVORITE_STICKER_PACK,
                        getString(R.string.picker_favorites), false);
                gridAdapter.items.addAll(favorites);
            }
            java.util.List<Object> recent = resolveRecentStickers(packs);
            if (!recent.isEmpty()) {
                addPickerHeader(state, gridAdapter, RECENT_STICKER_PACK,
                        getString(R.string.picker_recent), true);
                gridAdapter.items.addAll(recent);
                if (railAdapter != null) {
                    int at = railAdapter.packs.isEmpty() ? 0
                        : (FAVORITE_STICKER_PACK.equals(railAdapter.packs.get(0).name) ? 1 : 0);
                    railAdapter.packs.add(at, new com.haligali.messenger.util.StickerStore.Pack(
                            RECENT_STICKER_PACK, new java.util.ArrayList<>(), true));
                }
            }
            for (com.haligali.messenger.util.StickerStore.Pack p : regular) {
                addPickerHeader(state, gridAdapter, p.name, p.name, false);
                for (com.haligali.messenger.util.StickerStore.Sticker st : p.items) {
                    if (st != null && !isEmojiGlyphSticker(st)) gridAdapter.items.add(new PickerEntry(p, st));
                }
                gridAdapter.items.add(new PickerEntry(p, null)); // share footer
            }
            if (railAdapter != null) {
                if (!favorites.isEmpty()) {
                    railAdapter.activeName = FAVORITE_STICKER_PACK;
                } else if (!recent.isEmpty()) {
                    railAdapter.activeName = RECENT_STICKER_PACK;
                } else if (!regular.isEmpty()) {
                    railAdapter.activeName = regular.get(0).name;
                }
                railAdapter.notifyDataSetChanged();
            }
            updatePickerSectionBar(
                !favorites.isEmpty() ? getString(R.string.picker_favorites)
                    : !recent.isEmpty() ? getString(R.string.picker_recent)
                    : (!regular.isEmpty() ? regular.get(0).name : null),
                !favorites.isEmpty() || recent.isEmpty() ? false : true);
            setPickerSpan(grid, 4);
            gridAdapter.notifyDataSetChanged();
            if (grid != null) grid.scrollToPosition(0);
            if (gridAdapter.items.isEmpty() && emptyView != null && grid != null) {
                emptyView.setVisibility(View.VISIBLE);
                grid.setVisibility(View.GONE);
            }
        }

        private void syncPickerRailToGrid() {
            if (pickerState == null || pickerGridAdapter == null || pickerRailAdapter == null
                    || pickerGridView == null || pickerRailView == null) return;
            if (pickerState.mode == 2 || !pickerState.query.isEmpty()) return;
            androidx.recyclerview.widget.RecyclerView.LayoutManager lm =
                    pickerGridView.getLayoutManager();
            if (!(lm instanceof androidx.recyclerview.widget.GridLayoutManager)) return;
            int first = ((androidx.recyclerview.widget.GridLayoutManager) lm)
                    .findFirstVisibleItemPosition();
            if (first < 0) return;
            for (int i2 = first; i2 >= 0; i2--) {
                if (i2 >= pickerGridAdapter.items.size()) continue;
                Object o = pickerGridAdapter.items.get(i2);
                if (o instanceof PickerHeader) {
                    String key = ((PickerHeader) o).key;
                    updatePickerSectionBar(((PickerHeader) o).title, ((PickerHeader) o).clearable);
                    if (!key.equals(pickerRailAdapter.activeName)) {
                        pickerRailAdapter.activeName = key;
                        pickerRailAdapter.notifyDataSetChanged();
                        for (int k = 0; k < pickerRailAdapter.packs.size(); k++) {
                            if (pickerRailAdapter.packs.get(k).name.equals(key)) {
                                pickerRailView.scrollToPosition(k);
                                break;
                            }
                        }
                    }
                    break;
                }
            }
        }

        private void setupEmojiPicker() {
            if (pickerPanel != null) return;
            pickerPanel = findViewById(R.id.pickerPanel);
            if (pickerPanel == null) return;

            // Keep the bottom tab switcher clear of the gesture/nav bar.
            androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(pickerPanel, (v, insets) -> {
                androidx.core.graphics.Insets nav = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.navigationBars());
                v.setPadding(v.getPaddingLeft(), v.getPaddingTop(), v.getPaddingRight(), nav.bottom);
                return insets;
            });
            androidx.core.view.ViewCompat.requestApplyInsets(pickerPanel);

            pickerState = new PickerState();
            pickerGridView = pickerPanel.findViewById(R.id.pickerGrid);
            pickerRailView = pickerPanel.findViewById(R.id.packRail);
            pickerTabEmoji = pickerPanel.findViewById(R.id.tabEmoji);
            pickerTabStickers = pickerPanel.findViewById(R.id.tabStickers);
            pickerTabVideo = pickerPanel.findViewById(R.id.tabVideoStickers);
            // Video stickers are not implemented as a separate wire format yet:
            // hide the tab instead of sending a regular video from it.
            if (pickerTabVideo != null) pickerTabVideo.setVisibility(View.GONE);
            pickerSearchView = pickerPanel.findViewById(R.id.packSearch);
            pickerVideoBox = pickerPanel.findViewById(R.id.videoBox);
            pickerEmptyView = pickerPanel.findViewById(R.id.pickerEmpty);
            pickerSideBtn = pickerPanel.findViewById(R.id.pickerSideBtn);
            pickerSectionBar = pickerPanel.findViewById(R.id.pickerSectionBar);
            pickerSectionTitleView = pickerPanel.findViewById(R.id.pickerSectionTitle);
            pickerSectionClearView = pickerPanel.findViewById(R.id.pickerSectionClear);
            if (pickerSectionClearView != null) pickerSectionClearView.setOnClickListener(v -> {
                if (pickerGridAdapter != null && pickerGridAdapter.onClearRecent != null) {
                    pickerGridAdapter.onClearRecent.run();
                }
            });
            final View searchRow = pickerPanel.findViewById(R.id.searchRow);
            final View closeBtn = pickerPanel.findViewById(R.id.pickerCloseBtn);
            final View addBtn = pickerPanel.findViewById(R.id.pickerAddBtn);
            final View videoBtn = pickerPanel.findViewById(R.id.videoPickBtn);
            if (videoBtn != null) videoBtn.setVisibility(View.GONE);

            pickerGridAdapter = new PickerGridAdapter();
            pickerGridAdapter.afterPick = () -> hideEmojiPicker();
            pickerGridAdapter.onClearRecent = () -> {
                if (pickerState.mode == 0) {
                    com.haligali.messenger.util.PickerRecent.clearEmojis(this);
                } else {
                    com.haligali.messenger.util.PickerRecent.clearStickers(this);
                }
                if (pickerRender != null) pickerRender.run();
            };
            pickerGridView.setAdapter(pickerGridAdapter);
            final androidx.recyclerview.widget.GridLayoutManager glm =
                    new androidx.recyclerview.widget.GridLayoutManager(this, 8);
            glm.setSpanSizeLookup(new androidx.recyclerview.widget.GridLayoutManager.SpanSizeLookup() {
                @Override public int getSpanSize(int position) {
                    if (position < 0 || position >= pickerGridAdapter.items.size()) return 1;
                    int vt = pickerGridAdapter.getItemViewType(position);
                    return (vt == 3 || vt == 4) ? glm.getSpanCount() : 1;
                }
            });
            pickerGridView.setLayoutManager(glm);
            pickerGridView.setItemAnimator(null);
            pickerGridView.addOnScrollListener(new androidx.recyclerview.widget.RecyclerView.OnScrollListener() {
                @Override public void onScrolled(androidx.recyclerview.widget.RecyclerView rv, int dx, int dy) {
                    syncPickerRailToGrid();
                }
            });

            pickerRailAdapter = new PickerRailAdapter();
            pickerRailView.setAdapter(pickerRailAdapter);
            pickerRailView.setLayoutManager(new androidx.recyclerview.widget.LinearLayoutManager(
                    this, androidx.recyclerview.widget.LinearLayoutManager.HORIZONTAL, false));
            pickerRailView.setItemAnimator(null);

            pickerRender = () -> renderPickerInto(pickerState, pickerGridAdapter, pickerRailAdapter,
                    pickerGridView, pickerRailView, pickerTabEmoji, pickerTabStickers, pickerTabVideo,
                    pickerSearchView, pickerVideoBox, pickerEmptyView, pickerSideBtn, searchRow);

            pickerRailAdapter.onPick = p -> {
                pickerRailAdapter.activeName = p.name;
                pickerRailAdapter.notifyDataSetChanged();
                Integer pos = pickerState.sectionPos.get(p.name);
                if (pos != null) pickerGridView.smoothScrollToPosition(pos);
            };
            pickerRailAdapter.onLongPress = p -> {
                java.util.ArrayList<String> actions = new java.util.ArrayList<>();
                actions.add(getString(R.string.sticker_pack_share));
                if (!p.builtIn) actions.add(getString(R.string.pack_delete));
                com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                        .setTitle(p.name)
                        .setItems(actions.toArray(new String[0]), (d, w) -> {
                            if (w == 0) {
                                offerSharePack(p);
                            } else {
                                com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                                        .setTitle(R.string.pack_delete)
                                        .setMessage(p.name)
                                        .setPositiveButton(R.string.clear, (dd, ww) -> {
                                            com.haligali.messenger.util.StickerStore.removePack(this, p.name);
                                            if (p.id != null && !p.id.trim().isEmpty()) {
                                                final String pid = p.id.trim();
                                                final String xmppUid = xmpp != null ? xmpp.ownBareJid() : null;
                                                final String uid = (xmppUid != null && !xmppUid.trim().isEmpty())
                                                        ? xmppUid : com.haligali.messenger.util.StickerStore.getStoredUserId(this);
                                                if (uid != null && !uid.trim().isEmpty()) {
                                                    new Thread(() -> com.haligali.messenger.util.StickerStore.reportUserUninstall(
                                                            ChatKitChatActivity.this, uid, pid), "user-uninstall").start();
                                                }
                                            }
                                            if (pickerRender != null) pickerRender.run();
                                        })
                                        .setNegativeButton(android.R.string.cancel, null)
                                        .show();
                            }
                        })
                        .show();
            };

            if (pickerSearchView != null) {
                pickerSearchView.addTextChangedListener(new android.text.TextWatcher() {
                    @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
                    @Override public void onTextChanged(CharSequence s, int a, int b, int c) {
                        pickerState.query = s == null ? "" : s.toString().trim();
                        if (pickerState.mode == 0 && !pickerState.query.isEmpty()) pickerState.mode = 1;
                        if (pickerRender != null) pickerRender.run();
                    }
                    @Override public void afterTextChanged(android.text.Editable s) {}
                });
            }
            if (pickerTabEmoji != null) pickerTabEmoji.setOnClickListener(v -> {
                pickerState.mode = 0;
                pickerState.query = "";
                if (pickerSearchView != null) pickerSearchView.setText("");
                if (pickerRender != null) pickerRender.run();
            });
            if (pickerTabStickers != null) pickerTabStickers.setOnClickListener(v -> {
                pickerState.mode = 1;
                pickerState.query = "";
                if (pickerSearchView != null) pickerSearchView.setText("");
                if (pickerRender != null) pickerRender.run();
            });
            if (pickerTabVideo != null) pickerTabVideo.setOnClickListener(v -> {
                pickerState.mode = 2;
                pickerState.query = "";
                if (pickerSearchView != null) pickerSearchView.setText("");
                if (pickerRender != null) pickerRender.run();
            });
            if (addBtn != null) addBtn.setOnClickListener(v -> {
                hideEmojiPicker();
                showPackAddCreateChooser();
            });
            if (pickerSideBtn != null) pickerSideBtn.setOnClickListener(v -> {
                if (pickerState.mode == 1) {
                    hideEmojiPicker();
                    showPackAddCreateChooser();
                } else {
                    deleteCharBeforeCursor();
                }
            });
            if (closeBtn != null) closeBtn.setOnClickListener(v -> hideEmojiPicker());
            final String[] filterEmojis = new String[]{"❤️", "👍", "👎", "🎉", "👋", "😊"};
            final int[] filterIds = new int[]{R.id.pickerFilterHeart, R.id.pickerFilterLike,
                R.id.pickerFilterDislike, R.id.pickerFilterParty, R.id.pickerFilterWave,
                R.id.pickerFilterSmile};
            for (int fi = 0; fi < filterIds.length; fi++) {
                final String fe = filterEmojis[fi];
                final View fb = pickerPanel.findViewById(filterIds[fi]);
                if (fb != null) fb.setOnClickListener(v -> {
                    pickerState.mode = 1;
                    pickerState.query = fe;
                    if (pickerSearchView != null
                        && !fe.equals(pickerSearchView.getText().toString())) {
                            pickerSearchView.setText(fe);
                    }
                    if (pickerRender != null) pickerRender.run();
                });
            }

            if (videoBtn != null) videoBtn.setOnClickListener(v -> {
                hideEmojiPicker();
                pickVideoForSticker();
            });
            // Tapping the text field switches back to the soft keyboard.
            if (input != null) input.setOnTouchListener((v, e) -> {
                if (pickerOpen) hideEmojiPicker();
                return false;
            });

            pickerRender.run();
        }

        private void showPackAddCreateChooser() {
            View v = getLayoutInflater().inflate(R.layout.dialog_pack_chooser, null, false);
            final AlertDialog dlg = com.haligali.messenger.ui.modal.AppDialogs.builder(this).setView(v).create();
            com.haligali.messenger.ui.modal.AppDialogs.showStyled(dlg);
            if (dlg.getWindow() != null) {
                dlg.getWindow().setGravity(android.view.Gravity.BOTTOM);
                dlg.getWindow().setDimAmount(0.5f);
            }
            View close = v.findViewById(R.id.packChooserClose);
            if (close != null) close.setOnClickListener(x -> dlg.dismiss());
            v.findViewById(R.id.packChooserCreate).setOnClickListener(x -> {
                dlg.dismiss();
                promptCreatePack();
            });
            v.findViewById(R.id.packChooserLink).setOnClickListener(x -> {
                dlg.dismiss();
                promptAddPackLink();
            });
            if (dlg.getWindow() != null) {
                int w = (int) (getResources().getDisplayMetrics().widthPixels * 0.92f);
                dlg.getWindow().setLayout(w, android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
            }
        }

        private void deleteCharBeforeCursor() {
            try {
                if (input == null || input.getText() == null) return;
                int pos = input.getSelectionStart();
                int end = input.getSelectionEnd();
                if (pos < 0) pos = input.getText().length();
                if (end < 0) end = pos;
                if (end < pos) { int t = pos; pos = end; end = t; }
                if (end > pos) {
                    input.getText().delete(pos, end);
                    return;
                }
                if (pos <= 0) return;
                int cp = Character.codePointBefore(input.getText(), pos);
                input.getText().delete(pos - Character.charCount(cp), pos);
            } catch (Throwable ignored) {}
        }

        private int pickerPanelHeightPx() {
            if (pickerPanel == null) return dp(320);
            if (pickerPanel.getHeight() > 0) return pickerPanel.getHeight();
            android.view.ViewGroup.LayoutParams lp = pickerPanel.getLayoutParams();
            return lp != null && lp.height > 0 ? lp.height : dp(320);
        }

        private int composePanelHeightPx() {
            if (composePickerPanel == null) return dp(416);
            if (composePickerPanel.getHeight() > 0) return composePickerPanel.getHeight();
            android.view.ViewGroup.LayoutParams lp = composePickerPanel.getLayoutParams();
            return lp != null && lp.height > 0 ? lp.height : dp(416);
        }

        private void hideKeyboard() {
            try {
                android.view.inputmethod.InputMethodManager imm =
                        (android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
                if (imm != null && input != null) imm.hideSoftInputFromWindow(input.getWindowToken(), 0);
            } catch (Throwable t) { android.util.Log.w("ChatKit", "ime hide failed", t); }
        }

        private void startStickerSync() {
            long now = System.currentTimeMillis();
            if (now - lastStickerSyncMs <= 5 * 60 * 1000L || xmpp == null) return;
            lastStickerSyncMs = now;
            final String uid = xmpp.ownBareJid();
            final android.content.Context ctx = this;
            new Thread(() -> {
                try {
                    boolean changed = com.haligali.messenger.util.StickerStore.syncInstalledSets(ctx, uid);
                    if (changed) {
                        runOnUiThread(() -> {
                            if (!pickerOpen) return;
                            if (composePickerPanel != null && composePickerPanel.getVisibility() == View.VISIBLE) {
                                bindComposePicker();
                            }
                            if (pickerRender != null) pickerRender.run();
                        });
                    }
                } catch (Throwable t) { android.util.Log.w("ChatKit", "sync failed", t); }
            }, "sticker-sync").start();
        }

        /** Bind the Compose panel: fresh pack list + callbacks into this chat. */
        private void bindComposePicker() {
            if (composePickerPanel == null) return;
            final String userId = (xmpp != null ? xmpp.ownBareJid()
                    : com.haligali.messenger.util.StickerStore.getStoredUserId(ChatKitChatActivity.this));
            com.haligali.messenger.ui.stickers.ComposePickerBridge.INSTANCE.setup(
                composePickerPanel,
                userId,
                (emoji) -> { insertEmoji(emoji); return kotlin.Unit.INSTANCE; },
                (sticker) -> { sendStickerByPack(sticker.getPackName(), sticker.getIndex()); return kotlin.Unit.INSTANCE; },
                () -> { hideEmojiPicker(); showPackAddCreateChooser(); return kotlin.Unit.INSTANCE; },
                (packName) -> { sharePackByName(packName); return kotlin.Unit.INSTANCE; },
                (packId) -> { installPackFromPanel(packId); return kotlin.Unit.INSTANCE; },
                (packName) -> { confirmRemovePack(packName); return kotlin.Unit.INSTANCE; }
            );
        }

        private void confirmRemovePack(String packName) {
            final com.haligali.messenger.util.StickerStore.Pack p =
                    com.haligali.messenger.util.StickerStore.findPackByName(this, packName);
            if (p == null || p.builtIn) return;
            com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                    .setTitle(R.string.pack_delete)
                    .setMessage(p.name)
                    .setPositiveButton(R.string.pack_delete, (d, w) -> removePack(p))
                    .setNegativeButton(android.R.string.cancel, null)
                    .show();
        }

        private void removePack(com.haligali.messenger.util.StickerStore.Pack p) {
            if (p == null) return;
            if (p.id != null && !p.id.trim().isEmpty()) {
                com.haligali.messenger.util.StickerStore.removePackById(this, p.id.trim());
            } else {
                com.haligali.messenger.util.StickerStore.removePack(this, p.name);
            }
            if (p.id != null && !p.id.trim().isEmpty()) {
                final String pid = p.id.trim();
                final String xmppUid = xmpp != null ? xmpp.ownBareJid() : null;
                final String uid = (xmppUid != null && !xmppUid.trim().isEmpty())
                        ? xmppUid : com.haligali.messenger.util.StickerStore.getStoredUserId(this);
                if (uid != null && !uid.trim().isEmpty()) {
                    new Thread(() -> com.haligali.messenger.util.StickerStore.reportUserUninstall(
                            ChatKitChatActivity.this, uid, pid), "user-uninstall").start();
                }
            }
            if (pickerOpen) bindComposePicker();
            if (pickerRender != null) pickerRender.run();
        }

        private void sharePackByName(String packName) {
            try {
                com.haligali.messenger.util.StickerStore.Pack p =
                        com.haligali.messenger.util.StickerStore.findPackByName(this, packName);
                if (p != null) offerSharePack(p);
            } catch (Throwable t) {
                com.haligali.messenger.util.DiagLog.w("STICKER", "share pack failed: " + t);
            }
        }

        private void installPackFromPanel(final String packId) {
            final android.content.Context c = this;
            final String userId = (xmpp != null ? xmpp.ownBareJid()
                    : com.haligali.messenger.util.StickerStore.getStoredUserId(c));
            new Thread(() -> {
                String name = null;
                try {
                    name = com.haligali.messenger.util.StickerStore.installPackById(c, packId, userId);
                } catch (Throwable t) {
                    com.haligali.messenger.util.DiagLog.w("STICKER", "installPackById failed: " + t);
                }
                final String installedName = name;
                runOnUiThread(() -> {
                    if (installedName != null) {
                        Toast.makeText(c, R.string.sticker_pack_installed, Toast.LENGTH_SHORT).show();
                        if (pickerOpen) bindComposePicker();
                    } else {
                        Toast.makeText(c, R.string.pack_failed, Toast.LENGTH_SHORT).show();
                    }
                });
            }, "add-pack").start();
        }

        /** Lift the Compose picker content above the gesture/nav bar. */
        private void applyComposePickerInsets() {
            if (composePickerPanel == null) return;
            int bottom = 0;
            boolean haveInsets = false;
            try {
                androidx.core.view.WindowInsetsCompat wi =
                        androidx.core.view.ViewCompat.getRootWindowInsets(composePickerPanel);
                if (wi != null) {
                    bottom = wi.getInsets(androidx.core.view.WindowInsetsCompat.Type.navigationBars()).bottom;
                    haveInsets = true;
                }
            } catch (Throwable ignored) {}
            if (!haveInsets) {
                try {
                    int res = getResources().getIdentifier("navigation_bar_height", "dimen", "android");
                    if (res > 0) bottom = getResources().getDimensionPixelSize(res);
                } catch (Throwable ignored) {}
            }
            composePickerPanel.setPadding(composePickerPanel.getPaddingLeft(),
                    composePickerPanel.getPaddingTop(), composePickerPanel.getPaddingRight(), bottom);
        }

        private void showEmojiPicker() {
            // Compose-based picker (Hydra style, Telegram-like logic).
            if (composePickerPanel == null) {
                composePickerPanel = findViewById(R.id.composePickerPanel);
                if (composePickerPanel != null) {
                    // Keep the bottom Emoji/Stickers tabs clear of the gesture/nav bar.
                    androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(composePickerPanel, (v, insets) -> {
                        androidx.core.graphics.Insets nav = insets.getInsets(
                                androidx.core.view.WindowInsetsCompat.Type.navigationBars());
                        v.setPadding(v.getPaddingLeft(), v.getPaddingTop(), v.getPaddingRight(), nav.bottom);
                        return insets;
                    });
                    androidx.core.view.ViewCompat.requestApplyInsets(composePickerPanel);
                }
            }
            if (composePickerPanel != null) {
                if (pickerOpen) {
                    hideEmojiPicker();
                    return;
                }
                pickerOpen = true;
                composePickerPanel.animate().cancel();
                // Rebind on every open so packs added outside the panel
                // (link install, create dialog, sync) are always visible.
                bindComposePicker();
                startStickerSync();
                applyComposePickerInsets();
                composePickerPanel.setVisibility(View.VISIBLE);
                composePickerPanel.setTranslationY(composePanelHeightPx());
                composePickerPanel.animate().translationY(0f).setDuration(220)
                        .setInterpolator(new android.view.animation.DecelerateInterpolator()).start();
                try {
                    android.view.inputmethod.InputMethodManager imm =
                            (android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
                    if (imm != null && input != null) imm.hideSoftInputFromWindow(input.getWindowToken(), 0);
                } catch (Throwable t) { android.util.Log.w("ChatKit", "ime hide failed", t); }
                return;
            }
            setupEmojiPicker();
            if (pickerPanel == null) return;
            if (pickerOpen) {
                hideEmojiPicker();
                return;
            }
            pickerOpen = true;
            pickerPanel.animate().cancel();
            startStickerSync();
            if (pickerRender != null) pickerRender.run();
            pickerPanel.setVisibility(View.VISIBLE);
            pickerPanel.setTranslationY(pickerPanelHeightPx());
            pickerPanel.animate().translationY(0f).setDuration(220)
                    .setInterpolator(new android.view.animation.DecelerateInterpolator()).start();
            try {
                android.view.inputmethod.InputMethodManager imm =
                        (android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
                if (imm != null && input != null) imm.hideSoftInputFromWindow(input.getWindowToken(), 0);
            } catch (Throwable ignored) {}
        }

        private void hideEmojiPicker() {
            if (composePickerPanel != null && composePickerPanel.getVisibility() == View.VISIBLE) {
                pickerOpen = false;
                composePickerPanel.animate().cancel();
                composePickerPanel.animate().translationY(composePanelHeightPx()).setDuration(180)
                        .setInterpolator(new android.view.animation.AccelerateInterpolator())
                        .withEndAction(() -> {
                            if (!pickerOpen && composePickerPanel != null) {
                                composePickerPanel.setVisibility(View.GONE);
                                composePickerPanel.setTranslationY(0f);
                            }
                        }).start();
                return;
            }
            if (pickerPanel == null) {
                pickerOpen = false;
                return;
            }
            if (!pickerOpen) return;
            pickerOpen = false;
            pickerPanel.animate().cancel();
            pickerPanel.animate().translationY(pickerPanelHeightPx()).setDuration(180)
                    .withEndAction(() -> {
                        if (!pickerOpen) {
                            pickerPanel.setVisibility(View.GONE);
                            pickerPanel.setTranslationY(0f);
                        }
                    }).start();
        }

        /** Grid cell: section header (full width), unicode emoji, small custom
         *  emoji, large sticker image, or the full-width share footer. */
        private final class PickerGridAdapter
                extends androidx.recyclerview.widget.RecyclerView.Adapter<PickerGridAdapter.Holder> {
            final java.util.List<Object> items = new java.util.ArrayList<>();
            boolean emojiGrid;
            Runnable afterPick;
            Runnable onClearRecent;

            class Holder extends androidx.recyclerview.widget.RecyclerView.ViewHolder {
                final android.widget.FrameLayout root;
                final TextView text;
                final android.widget.ImageView image;
                final TextView clearBtn;
                Holder(android.widget.FrameLayout r, TextView t, android.widget.ImageView i, TextView c) {
                    super(r);
                    root = r;
                    text = t;
                    image = i;
                    clearBtn = c;
                }
            }

            @Override public int getItemCount() { return items.size(); }

            @Override public int getItemViewType(int position) {
                Object o = items.get(position);
                if (o instanceof String) return 0;
                if (o instanceof PickerHeader) return 4;
                PickerEntry e = (PickerEntry) o;
                if (e.sticker == null) return 3; // share footer
                boolean textEmoji = "emoji".equals(e.sticker.type)
                        && e.sticker.value != null && e.sticker.url == null;
                if ("emoji".equals(e.pack.type)) return textEmoji ? 1 : 5;
                return textEmoji ? 1 : 2;
            }

            @Override public Holder onCreateViewHolder(android.view.ViewGroup parent, int viewType) {
                android.content.Context ctx = parent.getContext();
                android.widget.FrameLayout root = new android.widget.FrameLayout(ctx);
                int h = viewType == 3 ? 48 : viewType == 4 ? 38 : viewType == 2 ? 92 : 46;
                root.setLayoutParams(new androidx.recyclerview.widget.RecyclerView.LayoutParams(
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT, dp(h)));
                TextView text = new TextView(ctx);
                text.setGravity(android.view.Gravity.CENTER);
                text.setLayoutParams(new android.widget.FrameLayout.LayoutParams(
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT));
                root.addView(text);
                android.widget.ImageView image = new android.widget.ImageView(ctx);
                image.setScaleType(android.widget.ImageView.ScaleType.FIT_CENTER);
                image.setPadding(dp(6), dp(6), dp(6), dp(6));
                image.setLayoutParams(new android.widget.FrameLayout.LayoutParams(
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT));
                root.addView(image);
                TextView clearBtn = new TextView(ctx);
                clearBtn.setText("✕");
                clearBtn.setTextSize(15);
                clearBtn.setGravity(android.view.Gravity.CENTER);
                clearBtn.setPadding(dp(10), dp(4), dp(10), dp(4));
                clearBtn.setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary));
                clearBtn.setBackgroundResource(R.drawable.tab_ripple);
                android.widget.FrameLayout.LayoutParams clp = new android.widget.FrameLayout.LayoutParams(
                        android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT);
                clp.gravity = android.view.Gravity.END | android.view.Gravity.CENTER_VERTICAL;
                clearBtn.setLayoutParams(clp);
                clearBtn.setVisibility(View.GONE);
                root.addView(clearBtn);
                return new Holder(root, text, image, clearBtn);
            }

            @Override public void onBindViewHolder(Holder holder, int position) {
                final Object item = items.get(position);
                final android.content.Context ctx = holder.root.getContext();
                holder.text.setText(null);
                com.haligali.messenger.util.FontPrefs.applyStyle(holder.text, android.graphics.Typeface.NORMAL);
                holder.text.setGravity(android.view.Gravity.CENTER);
                holder.text.setPadding(0, 0, 0, 0);
                holder.image.setImageDrawable(null);
                holder.image.setTag(null);
                holder.clearBtn.setVisibility(View.GONE);
                holder.clearBtn.setOnClickListener(null);
                holder.text.setVisibility(View.GONE);
                holder.image.setVisibility(View.GONE);
                holder.root.setBackgroundResource(0);
                holder.root.setOnClickListener(null);
                holder.root.setOnLongClickListener(null);
                if (item instanceof String) {
                    final String emoji = (String) item;
                    holder.text.setVisibility(View.VISIBLE);
                    holder.text.setText(emoji);
                    holder.text.setTextSize(26);
                    holder.root.setBackgroundResource(R.drawable.tab_ripple);
                    // Emoji tab: insert and stay open so several can be picked.
                    holder.root.setOnClickListener(v -> {
                        com.haligali.messenger.util.PickerRecent.recordEmoji(ctx, emoji);
                        insertEmoji(emoji);
                    });
                    return;
                }
                if (item instanceof PickerHeader) {
                    final PickerHeader header = (PickerHeader) item;
                    holder.text.setVisibility(View.VISIBLE);
                    holder.text.setText(header.title);
                    holder.text.setTextSize(15);
                    com.haligali.messenger.util.FontPrefs.applyStyle(holder.text, android.graphics.Typeface.BOLD);
                    holder.text.setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary));
                    holder.text.setGravity(android.view.Gravity.START | android.view.Gravity.CENTER_VERTICAL);
                    holder.text.setPadding(dp(14), 0, dp(20), 0);
                    holder.root.setContentDescription(header.title);
                    if (header.clearable) {
                        holder.clearBtn.setVisibility(View.VISIBLE);
                        holder.clearBtn.setContentDescription(getString(R.string.picker_clear_recent));
                        holder.clearBtn.setOnClickListener(v -> {
                            if (onClearRecent != null) onClearRecent.run();
                        });
                    }
                    return;
                }
                final PickerEntry e = (PickerEntry) item;
                if (e.sticker == null) {
                    // Share footer: full-width row after the pack's last item.
                    holder.text.setVisibility(View.VISIBLE);
                    holder.text.setText("↗ " + getString(R.string.sticker_pack_share));
                    holder.text.setTextSize(15);
                    com.haligali.messenger.util.FontPrefs.applyStyle(holder.text, android.graphics.Typeface.BOLD);
                    holder.text.setTextColor(ContextCompat.getColor(ctx, R.color.hg_primary_text));
                    holder.root.setBackgroundResource(R.drawable.bg_chip);
                    holder.root.setOnClickListener(v -> offerSharePack(e.pack));
                    return;
                }
                final com.haligali.messenger.util.StickerStore.Sticker st = e.sticker;
                final int vt = getItemViewType(position);
                // Any item of a custom-emoji pack inserts its inline token
                // (and the panel stays open, like unicode emojis).
                final boolean tokenPick = "emoji".equals(e.pack.type);
                holder.root.setBackgroundResource(R.drawable.tab_ripple);
                if (vt == 1) {
                    holder.text.setVisibility(View.VISIBLE);
                    holder.text.setText(st.value);
                    holder.text.setTextSize(30);
                } else {
                    holder.image.setVisibility(View.VISIBLE);
                    if (st.value != null && st.url == null) {
                        int rid = ctx.getResources().getIdentifier(st.value, "drawable", ctx.getPackageName());
                        if (rid != 0) holder.image.setImageResource(rid);
                    } else if (st.url != null) {
                        loadImageInto(holder.image, st.url, st.key);
                    }
                }
                holder.root.setOnClickListener(v -> {
                    final int pidx = e.pack.items.indexOf(st);
                    if (tokenPick) {
                        com.haligali.messenger.util.PickerRecent.recordCustomEmoji(ctx, e.pack.name, pidx);
                        insertEmoji(com.haligali.messenger.util.StickerStore.emojiToken(e.pack, pidx, st));
                    } else {
                        com.haligali.messenger.util.PickerRecent.recordSticker(ctx, e.pack.name, pidx);
                        sendSticker(st);
                        if (afterPick != null) afterPick.run();
                    }
                });
                holder.root.setOnLongClickListener(v -> {
                    final int li = e.pack.items.indexOf(st);
                    if (tokenPick || li < 0) return true;
                    final boolean fav = com.haligali.messenger.util.PickerRecent.isFavoriteSticker(
                        ctx, e.pack.name, li);
                    com.haligali.messenger.ui.modal.AppDialogs.builder(ctx)
                        .setItems(new String[]{getString(fav
                                ? R.string.picker_remove_favorite
                                : R.string.picker_add_favorite)}, (d, w) -> {
                            com.haligali.messenger.util.PickerRecent.toggleFavoriteSticker(
                                    ctx, e.pack.name, li);
                            if (pickerRender != null) pickerRender.run();
                        })
                        .show();
                    return true;
                });
            }
        }

        /** Telegram-style horizontal rail: icon-only chips (52dp, active one
         *  pill-highlighted). Emoji mode chips show only the first emoji of a
         *  pack; sticker mode chips show the pack's first sticker image. */
        private final class PickerRailAdapter
                extends androidx.recyclerview.widget.RecyclerView.Adapter<PickerRailAdapter.Holder> {
            final java.util.List<com.haligali.messenger.util.StickerStore.Pack> packs = new java.util.ArrayList<>();
            String activeName;
            boolean emojiMode;
            java.util.function.Consumer<com.haligali.messenger.util.StickerStore.Pack> onPick;
            java.util.function.Consumer<com.haligali.messenger.util.StickerStore.Pack> onLongPress;

            class Holder extends androidx.recyclerview.widget.RecyclerView.ViewHolder {
                final android.widget.FrameLayout root;
                final android.widget.ImageView avatar;
                final TextView avatarText;
                Holder(android.widget.FrameLayout r, android.widget.ImageView a, TextView at) {
                    super(r);
                    root = r;
                    avatar = a;
                    avatarText = at;
                }
            }

            @Override public int getItemCount() { return packs.size(); }

            @Override public Holder onCreateViewHolder(android.view.ViewGroup parent, int viewType) {
                android.content.Context ctx = parent.getContext();
                android.widget.FrameLayout root = new android.widget.FrameLayout(ctx);
                androidx.recyclerview.widget.RecyclerView.LayoutParams lp =
                        new androidx.recyclerview.widget.RecyclerView.LayoutParams(dp(42), dp(42));
                lp.setMargins(0, 0, dp(6), 0);
                root.setLayoutParams(lp);

                TextView avatarText = new TextView(ctx);
                avatarText.setGravity(android.view.Gravity.CENTER);
                avatarText.setTextSize(20);
                avatarText.setLayoutParams(new android.widget.FrameLayout.LayoutParams(
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT));
                root.addView(avatarText);

                android.widget.ImageView avatar = new android.widget.ImageView(ctx);
                avatar.setScaleType(android.widget.ImageView.ScaleType.FIT_CENTER);
                avatar.setPadding(dp(3), dp(3), dp(3), dp(3));
                android.widget.FrameLayout.LayoutParams alp = new android.widget.FrameLayout.LayoutParams(
                        dp(38), dp(38));
                alp.gravity = android.view.Gravity.CENTER;
                avatar.setLayoutParams(alp);
                root.addView(avatar);
                return new Holder(root, avatar, avatarText);
            }

            @Override public void onBindViewHolder(Holder holder, int position) {
                holder.avatar.setVisibility(View.GONE);
                holder.avatarText.setVisibility(View.GONE);
                holder.avatar.setImageDrawable(null);
                holder.avatar.setTag(null);
                holder.root.setOnClickListener(null);
                holder.root.setOnLongClickListener(null);
                final com.haligali.messenger.util.StickerStore.Pack p = packs.get(position);
                final boolean builtin = BUILTIN_EMOJI_PACK.equals(p.name);
                final boolean frequent = FREQUENT_PICKER_PACK.equals(p.name);
                final boolean recent = RECENT_STICKER_PACK.equals(p.name);
                final boolean favorite = FAVORITE_STICKER_PACK.equals(p.name);
                final boolean active = p.name.equals(activeName);
                holder.root.setBackgroundResource(active ? R.drawable.bg_rail_active : 0);
                holder.root.setContentDescription(favorite ? getString(R.string.picker_favorites)
                        : frequent ? getString(R.string.picker_frequent)
                        : recent ? getString(R.string.picker_recent)
                        : builtin ? getString(R.string.emoji) : p.name);
                if (favorite) {
                    holder.avatarText.setVisibility(View.VISIBLE);
                    holder.avatarText.setText("⭐");
                    holder.avatarText.setTextSize(20);
                } else if (frequent || recent) {
                    holder.avatarText.setVisibility(View.VISIBLE);
                    holder.avatarText.setText("🕐");
                    holder.avatarText.setTextSize(20);
                } else if (builtin) {
                    holder.avatarText.setVisibility(View.VISIBLE);
                    holder.avatarText.setText("😀");
                    holder.avatarText.setTextSize(26);
                } else {
                    com.haligali.messenger.util.StickerStore.Sticker first = null;
                    for (com.haligali.messenger.util.StickerStore.Sticker s : p.items) {
                        if (s != null && !isEmojiGlyphSticker(s)) {
                            first = s;
                            break;
                        }
                    }
                    if (first == null) for (com.haligali.messenger.util.StickerStore.Sticker s : p.items) {
                        if (s != null) {
                            first = s;
                            break;
                        }
                    }
                    if (first != null) {
                        android.content.Context ctx = holder.avatar.getContext();
                        if (emojiMode && first.alt != null && !first.alt.trim().isEmpty()) {
                            // Emoji packs: the chip IS the pack's first emoji.
                            holder.avatarText.setVisibility(View.VISIBLE);
                            holder.avatarText.setText(first.alt.trim());
                            holder.avatarText.setTextSize(26);
                        } else if ("emoji".equals(first.type) && first.value != null && first.url == null) {
                            holder.avatarText.setVisibility(View.VISIBLE);
                            holder.avatarText.setText(first.value);
                            holder.avatarText.setTextSize(24);
                        } else if (first.url != null) {
                            holder.avatar.setVisibility(View.VISIBLE);
                            loadImageInto(holder.avatar, first.url, first.key);
                        } else if (first.value != null) {
                            int rid = ctx.getResources().getIdentifier(first.value, "drawable", ctx.getPackageName());
                            if (rid != 0) {
                                holder.avatar.setVisibility(View.VISIBLE);
                                holder.avatar.setImageResource(rid);
                            }
                        }
                    }
                }
                holder.root.setOnClickListener(v -> {
                    if (onPick != null) onPick.accept(p);
                });
                if (!builtin && !frequent && !recent && !favorite) {
                    holder.root.setOnLongClickListener(v -> {
                        if (onLongPress != null) onLongPress.accept(p);
                        return true;
                    });
                }
            }
        }

        private void loadImageInto(android.widget.ImageView iv, String url, String key) {
            final Object tag = (key != null && !key.isEmpty()) ? ("k:" + key) : ("u:" + url);
            iv.setTag(tag);
            new Thread(() -> {
                try {
                    java.io.File f;
                    if (key != null && !key.isEmpty()) {
                        f = com.haligali.messenger.util.MediaStore.downloadDecrypted(getApplicationContext(), url, key, "sticker");
                    } else {
                        java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(
                                com.haligali.messenger.util.MediaStore.normalizeDownloadUrl(url)).openConnection();
                        c.setConnectTimeout(8000); c.setReadTimeout(8000);
                        java.io.InputStream in = c.getInputStream();
                        java.io.File dir = new java.io.File(getCacheDir(), "stickers"); dir.mkdirs();
                        java.io.File out = new java.io.File(dir, Math.abs(url.hashCode()) + ".img");
                        if (!out.exists()) {
                            java.io.FileOutputStream fos = new java.io.FileOutputStream(out);
                            byte[] buf = new byte[8192]; int n;
                            while ((n = in.read(buf)) >= 0) fos.write(buf, 0, n);
                            fos.close();
                        }
                        in.close();
                        f = out;
                    }
                    final android.graphics.Bitmap bmp = android.graphics.BitmapFactory.decodeFile(f.getAbsolutePath());
                    if (bmp != null) iv.post(() -> { if (tag.equals(iv.getTag())) iv.setImageBitmap(bmp); });
                } catch (Throwable ignored) {}
            }, "sticker-load").start();
        }

        /**
     * Mark a locally added sticker/photo as failed so the bubble keeps a retry
     * affordance instead of spinning forever.
     */
    private void markStickerFailed(String peer, String id) {
        try {
            ChatStore.updateMessageStatus(peer, id, -1);
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("STICKER",
                    "status update failed peer=" + peer + " id=" + id + ": " + t);
        }
    }

    private void toastStickerFailed() {
            try { Toast.makeText(this, R.string.sticker_send_failed, Toast.LENGTH_SHORT).show(); }
            catch (Throwable ignored) {
                // A toast that cannot be shown is not worth crashing the send
                // path over; the failure itself is already logged by the caller.
            }
        }

        /**
         * Add lowercased JIDs from one membership source to {@code out}.
         *
         * <p>Room membership comes from several places that can each fail on
         * their own (form fields, disco, occupant list). One broken source must
         * not abort the others, but it must be visible in the log: an empty set
         * silently removes the member counter from the channel header.</p>
         */
        private void addLowercase(java.util.Set<String> out, String source,
                                  java.util.function.Supplier<java.util.List<String>> load) {
            try {
                java.util.List<String> items = load.get();
                if (items == null) return;
                for (String jid : items) {
                    if (jid != null && !jid.isEmpty()) {
                        out.add(jid.toLowerCase(java.util.Locale.ROOT));
                    }
                }
            } catch (Throwable t) {
                com.haligali.messenger.util.DiagLog.w("CHAT",
                        "room audience source " + source + " failed: " + t);
            }
        }

        private void sendSticker(com.haligali.messenger.util.StickerStore.Sticker st) {
            if (st == null) return;
            try {
                if ("emoji".equals(st.type)) {
                    if (st.value == null || st.value.isEmpty()) {
                        com.haligali.messenger.util.DiagLog.w("STICKER", "emoji sticker without value");
                        toastStickerFailed();
                        return;
                    }
                    com.haligali.messenger.util.DiagLog.i("STICKER",
                            "send emoji sticker to=" + peer + " chars=" + st.value.length());
                    xmpp.sendMessage(peer, st.value);
                    return;
                }
                if (st.url != null) {
                    final boolean video = "video".equals(st.type);
                    final com.haligali.messenger.util.StickerStore.Sticker fst = st;
                    com.haligali.messenger.model.Msg m =
                            new com.haligali.messenger.model.Msg(peer, true, "", true);
                    m.mediaKind = video
                            ? com.haligali.messenger.util.MediaStore.KIND_VIDEO
                            : com.haligali.messenger.util.MediaStore.KIND_IMAGE;
                    m.mediaUrl = st.url;
                    m.mediaKey = st.key;
                    m.mime = st.mime;
                    m.fileName = video
                            ? (st.name != null && !st.name.isEmpty() ? st.name : "hgstk_video.mp4")
                            : "hgstk_" + (st.name != null && !st.name.isEmpty() ? st.name : "sticker");
                    if (!video) m.text = "📷\u0001HGSTK1";
                    com.haligali.messenger.data.ChatStore.addMessage(m);
                    final com.haligali.messenger.model.Msg fm = m;
                    // Background: descriptor FIRST (the recipient gets the
                    // sticker even if the local-copy download is slow or the
                    // socket is still reconnecting right after a voice
                    // message), with retries on transient disconnects; then
                    // fetch the local copy so the sender sees it too (the
                    // adapter self-heal covers the gap while it downloads).
                    new Thread(() -> {
                        try {
                            boolean sent = false;
                            for (int attempt = 0; attempt < 3 && !sent; attempt++) {
                                sent = xmpp.resendMediaDescriptor(fm);
                                com.haligali.messenger.util.DiagLog.i("STICKER",
                                        "remote sticker attempt=" + attempt + " sent=" + sent
                                                + " kind=" + fm.mediaKind + " name=" + fm.fileName
                                                + " key=" + (fst.key != null));
                                if (!sent && attempt < 2) {
                                    try { Thread.sleep(8000); } catch (InterruptedException ie) {
                                        Thread.currentThread().interrupt();
                                        break;
                                    }
                                }
                            }
                            if (fst.key != null && !fst.key.isEmpty()) {
                                try {
                                    java.io.File f = com.haligali.messenger.util.MediaStore.downloadDecrypted(
                                            getApplicationContext(), fst.url, fst.key, fm.fileName);
                                    fm.mediaLocalPath = f.getAbsolutePath();
                                    if (!video) fm.imageUri = android.net.Uri.fromFile(f).toString();
                                    com.haligali.messenger.data.ChatStore.updateMediaLocal(
                                            fm.id, fm.mediaLocalPath, fm.imageUri);
                                } catch (Throwable dl) {
                                    com.haligali.messenger.util.DiagLog.w("STICKER",
                                            "local copy download failed: " + dl);
                                }
                            }
                            if (!sent) {
                                markStickerFailed(peer, fm.id);
                                com.haligali.messenger.util.ResendWorker.enqueue(getApplicationContext());
                                ui.post(() -> toastStickerFailed());
                            }
                        } catch (Throwable t) {
                            com.haligali.messenger.util.DiagLog.w("STICKER", "send remote failed: " + t);
                            markStickerFailed(peer, fm.id);
                            com.haligali.messenger.util.ResendWorker.enqueue(getApplicationContext());
                            ui.post(() -> toastStickerFailed());
                        }
                    }, "send-sticker-remote").start();
                    return;
                }
                if (st.value != null) {
                    int rid = getResources().getIdentifier(st.value, "drawable", getPackageName());
                    android.graphics.drawable.Drawable d = rid == 0 ? null
                            : ContextCompat.getDrawable(this, rid);
                    if (d == null) {
                        com.haligali.messenger.util.DiagLog.w("STICKER",
                                "drawable sticker not found: " + st.value);
                        toastStickerFailed();
                        return;
                    }
                    int w = d.getIntrinsicWidth() > 0 ? d.getIntrinsicWidth() : 256;
                    int h = d.getIntrinsicHeight() > 0 ? d.getIntrinsicHeight() : 256;
                    android.graphics.Bitmap bmp = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888);
                    android.graphics.Canvas canvas = new android.graphics.Canvas(bmp);
                    d.setBounds(0, 0, w, h);
                    d.draw(canvas);
                    java.io.File dir = new java.io.File(getCacheDir(), "stickers"); dir.mkdirs();
                    java.io.File out = new java.io.File(dir, st.value + ".png");
                    java.io.FileOutputStream fos = new java.io.FileOutputStream(out);
                    bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, fos);
                    fos.close();
                    bmp.recycle();
                    android.net.Uri uri = android.net.Uri.fromFile(out);
                    final String fPath = out.getAbsolutePath();
                    final String fName = "hgstk_" + st.value + ".png";
                    new Thread(() -> {
                        try {
                            com.haligali.messenger.util.MediaStore.UploadResult up =
                                    com.haligali.messenger.util.MediaStore.uploadEncrypted(
                                            getApplicationContext(), uri, null);
                            com.haligali.messenger.model.Msg m = new com.haligali.messenger.model.Msg(peer, true, "📷\u0001HGSTK1", true);
                            m.mediaKind = com.haligali.messenger.util.MediaStore.KIND_IMAGE;
                            m.mediaUrl = up.url;
                            m.mediaKey = up.keyB64;
                            m.mime = "image/png";
                            m.fileName = fName;
                            m.mediaLocalPath = fPath;
                            m.imageUri = uri.toString();
                            com.haligali.messenger.data.ChatStore.addMessage(m);
                            boolean sent = false;
                            for (int attempt = 0; attempt < 3 && !sent; attempt++) {
                                sent = xmpp.resendMediaDescriptor(m);
                                if (!sent && attempt < 2) {
                                    try { Thread.sleep(8000); } catch (InterruptedException ie) {
                                        Thread.currentThread().interrupt();
                                        break;
                                    }
                                }
                            }
                            com.haligali.messenger.util.DiagLog.i("STICKER",
                                    "builtin sticker sent=" + sent + " name=" + fName);
                            if (!sent) {
                                markStickerFailed(peer, m.id);
                                com.haligali.messenger.util.ResendWorker.enqueue(getApplicationContext());
                                ui.post(() -> toastStickerFailed());
                            }
                        } catch (Throwable t) {
                            com.haligali.messenger.util.DiagLog.w("STICKER", "send builtin failed: " + t);
                            ui.post(() -> toastStickerFailed());
                        }
                    }, "send-sticker").start();
                    return;
                }
                com.haligali.messenger.util.DiagLog.w("STICKER",
                        "sticker without url/value type=" + st.type + " name=" + st.name);
                toastStickerFailed();
            } catch (Throwable t) {
                com.haligali.messenger.util.DiagLog.w("STICKER", "send failed: " + t);
                toastStickerFailed();
            }
        }

        private void pickVideoForSticker() {
            try { pickVideo.launch("video/*"); } catch (Throwable t) { com.haligali.messenger.util.DiagLog.w("STICKER", "pickVideo failed: " + t); }
        }
        public void sendStickerByPack(String packName, int index) {
            try {
                com.haligali.messenger.util.StickerStore.Pack pk = com.haligali.messenger.util.StickerStore.findPackByName(this, packName);
                if (pk == null || pk.items == null || index < 0 || index >= pk.items.size()) return;
                sendSticker(pk.items.get(index));
                // Keep the panel open while it is the Compose sheet (Telegram
                // behavior: send several stickers in a row); the legacy XML
                // panel still closes on pick.
                boolean composeVisible = composePickerPanel != null
                        && composePickerPanel.getVisibility() == View.VISIBLE;
                if (!composeVisible) hideEmojiPicker();
                // Report usage to server (recent) for multi-device sync.
                if (pk.id != null && !pk.id.trim().isEmpty()) {
                    final String pid = pk.id.trim();
                    final String uid = (xmpp != null ? xmpp.ownBareJid() : com.haligali.messenger.util.StickerStore.getStoredUserId(this));
                    new Thread(() -> {
                        try {
                            com.haligali.messenger.util.StickerStore.addRecentPack(uid, pid);
                            // Let the still-open panel refresh its "Recent" tab.
                            runOnUiThread(() -> com.haligali.messenger.ui.stickers.ComposePickerBridge.INSTANCE.bumpRecent());
                        } catch (Throwable t) { android.util.Log.w("ChatKit", "addRecent failed", t); }
                    }, "recent-report").start();
                }
            } catch (Throwable t) { android.util.Log.w("ChatKit", "sendStickerByPack failed", t); }
        }


        private void insertEmoji(String emoji) {
            try {
                int start = Math.max(input.getSelectionStart(), 0);
                int end = Math.max(input.getSelectionEnd(), 0);
                input.getText().replace(Math.min(start, end), Math.max(start, end), emoji);
            } catch (Throwable ignored) {}
        }

        private void promptAddPackLink() {
            showStickerPackDialog(false);
        }

        private void promptCreatePack() {
            showStickerPackDialog(true);
        }

        private void showStickerPackDialog(final boolean createMode) {
            pendingZipUri = null;
            View v = getLayoutInflater().inflate(R.layout.dialog_sticker_pack, null, false);
            TextView title = v.findViewById(R.id.packDialogTitle);
            title.setText(createMode ? R.string.create_sticker_pack : R.string.add_pack_by_link);
            final EditText nameField = v.findViewById(R.id.packNameField);
            final EditText descField = v.findViewById(R.id.packDescriptionField);
            final EditText linksField = v.findViewById(R.id.packLinksField);
            final android.widget.CheckBox emojiTypeBox = v.findViewById(R.id.packEmojiType);
            if (emojiTypeBox != null) {
                emojiTypeBox.setVisibility(createMode ? View.VISIBLE : View.GONE);
            }
            if (descField != null) {
                descField.setVisibility(createMode ? View.VISIBLE : View.GONE);
            }
            TextView zipName = v.findViewById(R.id.packZipName);
            packZipNameView = zipName;
            zipName.setVisibility(View.GONE);
            android.widget.Button createBtn = v.findViewById(R.id.packCreateBtn);
            createBtn.setText(createMode ? R.string.sticker_pack_create_btn : R.string.sticker_pack_install);
            final AlertDialog dlg = com.haligali.messenger.ui.modal.AppDialogs.builder(this).setView(v).create();
            if (dlg.getWindow() != null) {
                dlg.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
            }
            v.findViewById(R.id.packCancelBtn).setOnClickListener(x -> dlg.dismiss());
            View packClose = v.findViewById(R.id.packDialogClose);
            if (packClose != null) packClose.setOnClickListener(x -> dlg.dismiss());
            v.findViewById(R.id.packZipButton).setOnClickListener(x -> {
                try {
                    pickStickerZip.launch(new String[]{"application/zip", "application/x-zip-compressed", "*/*"});
                } catch (Throwable ignored) {}
            });
            createBtn.setOnClickListener(x -> {
                String name = nameField.getText() != null ? nameField.getText().toString().trim() : "";
                String desc = createMode && descField != null && descField.getText() != null
                        ? descField.getText().toString().trim() : "";
                String raw = linksField.getText() != null ? linksField.getText().toString().trim() : "";
                if (pendingZipUri == null && raw.isEmpty()) {
                    Toast.makeText(this, R.string.err_fields, Toast.LENGTH_SHORT).show();
                    return;
                }
                dlg.dismiss();
                boolean emojiType = emojiTypeBox != null && emojiTypeBox.isChecked();
                installPackFromDialog(createMode, name, desc, raw, pendingZipUri, emojiType);
            });
            dlg.show();
            if (dlg.getWindow() != null) {
                int w = (int) (getResources().getDisplayMetrics().widthPixels * 0.92f);
                dlg.getWindow().setLayout(w, android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
            }
        }

        /** Branded info/error dialog (card surface, close X, primary OK). */
        private void showInfoDialog(int titleRes, String message) {
            View v = getLayoutInflater().inflate(R.layout.dialog_info, null, false);
            TextView title = v.findViewById(R.id.infoTitle);
            if (title != null) title.setText(titleRes);
            TextView msgView = v.findViewById(R.id.infoMessage);
            if (msgView != null) msgView.setText(message == null ? "" : message);
            final AlertDialog dlg = com.haligali.messenger.ui.modal.AppDialogs.builder(this).setView(v).create();
            if (dlg.getWindow() != null) {
                dlg.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
            }
            View closeBtn = v.findViewById(R.id.infoClose);
            if (closeBtn != null) closeBtn.setOnClickListener(x -> dlg.dismiss());
            View okBtn = v.findViewById(R.id.infoOk);
            if (okBtn != null) okBtn.setOnClickListener(x -> dlg.dismiss());
            dlg.show();
            if (dlg.getWindow() != null) {
                int w = (int) (getResources().getDisplayMetrics().widthPixels * 0.9f);
                dlg.getWindow().setLayout(w, android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
            }
        }

        /** Branded modal progress with a percent and a stage line. */
        private AlertDialog showPackProgress(String title) {
            View v = getLayoutInflater().inflate(R.layout.dialog_sticker_progress, null, false);
            TextView t = v.findViewById(R.id.stickerProgressTitle);
            if (t != null && title != null) t.setText(title);
            final AlertDialog dlg = com.haligali.messenger.ui.modal.AppDialogs.builder(this).setView(v).setCancelable(false).create();
            if (dlg.getWindow() != null) {
                dlg.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
            }
            dlg.show();
            if (dlg.getWindow() != null) {
                int w = (int) (getResources().getDisplayMetrics().widthPixels * 0.9f);
                dlg.getWindow().setLayout(w, android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
            }
            return dlg;
        }

        private void updatePackProgress(AlertDialog dlg, int percent, String stage) {
            if (dlg == null || !dlg.isShowing()) return;
            try {
                android.widget.ProgressBar bar = dlg.findViewById(R.id.stickerProgressBar);
                TextView pct = dlg.findViewById(R.id.stickerProgressPercent);
                TextView st = dlg.findViewById(R.id.stickerProgressStage);
                if (bar != null) {
                    bar.setIndeterminate(false);
                    bar.setProgress(Math.max(0, Math.min(100, percent)));
                }
                if (pct != null) pct.setText(Math.max(0, Math.min(100, percent)) + "%");
                if (st != null && stage != null) st.setText(stage);
            } catch (Throwable ignored) {}
        }

        private void installPackFromDialog(final boolean createMode, final String name,
                                           final String description, final String raw,
                                           final Uri zipUri) {
            installPackFromDialog(createMode, name, description, raw, zipUri, false);
        }

        private void installPackFromDialog(final boolean createMode, final String name,
                                           final String description, final String raw,
                                           final Uri zipUri, final boolean emojiType) {
            final AlertDialog progress = showPackProgress(getString(R.string.sticker_pack_progress_title));
            new Thread(() -> {
                com.haligali.messenger.util.StickerStore.Pack pack = null;
                String error = null;
                try {
                    if (zipUri != null) {
                        long size = -1;
                        String displayName = "";
                        try {
                            android.database.Cursor sc = getContentResolver().query(zipUri,
                                    new String[]{android.provider.OpenableColumns.DISPLAY_NAME,
                                            android.provider.OpenableColumns.SIZE},
                                    null, null, null);
                            if (sc != null) {
                                try {
                                    if (sc.moveToFirst()) {
                                        displayName = sc.getString(0);
                                        if (!sc.isNull(1)) size = sc.getLong(1);
                                    }
                                } finally { sc.close(); }
                            }
                            com.haligali.messenger.util.DiagLog.i("STICKER",
                                    "zip source name=" + displayName + " size=" + size
                                            + " type=" + getContentResolver().getType(zipUri));
                        } catch (Throwable ignored) {}
                        try (java.io.InputStream in = getContentResolver().openInputStream(zipUri)) {
                            com.haligali.messenger.util.StickerStore.ZipImport imported =
                                    com.haligali.messenger.util.StickerStore.importZip(
                                            getApplicationContext(), in,
                                            name.isEmpty() ? null : name, size,
                                            (pct, stage) -> ui.post(() -> updatePackProgress(progress, pct, stage)), emojiType);
                            pack = imported.pack;
                            error = imported.error;
                            com.haligali.messenger.util.DiagLog.i("STICKER",
                                    "zip import done pack=" + (pack != null)
                                            + " uploaded=" + imported.uploaded + " failed=" + imported.failed
                                            + " ignored=" + imported.ignored + " tgs=" + imported.tgs
                                            + " error=" + error);
                        }
                    } else {
                        ui.post(() -> updatePackProgress(progress, 20, getString(R.string.sticker_pack_loading)));
                        pack = com.haligali.messenger.util.StickerStore.fromDeepLink(raw);
                        if (pack == null) pack = com.haligali.messenger.util.StickerStore.fromUrl(raw);
                        if (pack == null) {
                            java.util.ArrayList<com.haligali.messenger.util.StickerStore.Sticker> list =
                                    new java.util.ArrayList<>();
                            for (String line : raw.split("[\\r\\n]+")) {
                                String s = line.trim();
                                if (s.isEmpty()) continue;
                                list.add(com.haligali.messenger.util.StickerStore.Sticker.remoteImage(s, null, null, null));
                            }
                            if (!list.isEmpty()) {
                                pack = new com.haligali.messenger.util.StickerStore.Pack(
                                        name.isEmpty() ? getString(R.string.sticker_pack_my) : name, list, false);
                            }
                        } else if (!name.isEmpty()) {
                            pack = new com.haligali.messenger.util.StickerStore.Pack(
                                    name, pack.items, false, pack.id, pack.description, pack.installs);
                        } else if (createMode) {
                            pack = new com.haligali.messenger.util.StickerStore.Pack(
                                    getString(R.string.sticker_pack_my), pack.items, false, pack.id, pack.description, pack.installs);
                        }
                        ui.post(() -> updatePackProgress(progress, 100, getString(R.string.sticker_pack_created)));
                    }
                } catch (Throwable t) {
                    com.haligali.messenger.util.DiagLog.w("STICKER", "pack load failed: " + t);
                    error = t.getMessage();
                }
                if (pack != null && description != null && !description.trim().isEmpty()) {
                    pack.description = description.trim();
                }
                final com.haligali.messenger.util.StickerStore.Pack finalPack = pack;
                final String finalError = error;
                if (pack != null) {
                    if (emojiType) pack.type = "emoji";
                    try {
                        if ((pack.author == null || pack.author.isEmpty()) && xmpp != null) {
                            pack.author = xmpp.ownBareJid();
                        }
                    } catch (Throwable ignored) {}
                }
                ui.post(() -> {
                    StickerPreview.dismiss(progress);
                    if (finalPack == null) {
                        String msg = finalError != null && !finalError.trim().isEmpty()
                                ? finalError : getString(R.string.pack_failed);
                        showInfoDialog(R.string.pack_failed, msg);
                        return;
                    }
                    boolean ok = com.haligali.messenger.util.StickerStore.addPack(this, finalPack);
                    if (!ok) {
                        Toast.makeText(this, R.string.pack_failed, Toast.LENGTH_SHORT).show();
                        return;
                    }
                    // Refresh picker immediately so the new pack shows up.
                    if (pickerOpen && pickerRender != null) pickerRender.run();
                    if (finalPack.id != null) {
                        com.haligali.messenger.util.StickerStore.updatePackMeta(this,
                                finalPack.name, finalPack.id, finalPack.description, finalPack.installs);
                        // Determine uid: prefer xmpp own bare JID, fall back to stored prefs, then empty
                        final String xmppUid = xmpp != null ? xmpp.ownBareJid() : null;
                        final String uid = (xmppUid != null && !xmppUid.trim().isEmpty())
                                ? xmppUid : com.haligali.messenger.util.StickerStore.getStoredUserId(ChatKitChatActivity.this);
                        com.haligali.messenger.util.DiagLog.i("STICKER",
                                "installPackFromDialog uid=" + uid + " xmppNull=" + (xmpp == null) + " xmppUid=" + xmppUid);
                        if (uid != null && !uid.trim().isEmpty()) {
                            final String pid = finalPack.id;
                            new Thread(() -> {
                                boolean reportOk = com.haligali.messenger.util.StickerStore.reportUserInstall(
                                        ChatKitChatActivity.this, uid, pid);
                                com.haligali.messenger.util.DiagLog.i("STICKER",
                                        "reportUserInstall uid=" + uid + " pid=" + pid + " result=" + reportOk);
                            }, "user-install").start();
                        } else {
                            com.haligali.messenger.util.DiagLog.w("STICKER",
                                    "skipping reportUserInstall: uid=null/empty uid=" + uid);
                        }
                    }
                    Toast.makeText(this, createMode ? R.string.sticker_pack_created : R.string.pack_added,
                            Toast.LENGTH_SHORT).show();
                    offerSharePack(finalPack);
                });
            }, "pack-load").start();
        }

        /**
         * Publish the pack to the server and show its deep link with the install
         * counter. Already published packs skip straight to the dialog; offline
         * the inline manifest link still works, only the counter is missing.
         */
        private void offerSharePack(final com.haligali.messenger.util.StickerStore.Pack pack) {
            if (pack == null) return;
            final AlertDialog progress = showPackProgress(getString(R.string.sticker_pack_share));
            updatePackProgress(progress, 15, getString(R.string.sticker_pack_loading));
            new Thread(() -> {
                String id = pack.id;
                if (id == null || id.trim().isEmpty()) {
                    id = com.haligali.messenger.util.StickerStore.publish(pack);
                }
                final boolean online = id != null && !id.trim().isEmpty();
                final String link = com.haligali.messenger.util.StickerStore.deepLink(pack);
                if (online) {
                    com.haligali.messenger.util.StickerStore.updatePackMeta(this,
                            pack.name, id, pack.description, pack.installs);
                    // Newly created packs get their id only after publishing;
                    // register the install for this user now so the server
                    // sync list stays in step with the device.
                    final String xmppUid = xmpp != null ? xmpp.ownBareJid() : null;
                    final String uid = (xmppUid != null && !xmppUid.trim().isEmpty())
                            ? xmppUid : com.haligali.messenger.util.StickerStore.getStoredUserId(this);
                    if (uid != null && !uid.trim().isEmpty()) {
                        final String pid = id.trim();
                        final android.content.Context ctx = this;
                        new Thread(() -> {
                            boolean ok = com.haligali.messenger.util.StickerStore.reportUserInstall(ctx, uid, pid);
                            com.haligali.messenger.util.DiagLog.i("STICKER",
                                    "reportUserInstall after publish uid=" + uid + " pid=" + pid + " ok=" + ok);
                        }, "user-install-publish").start();
                    }
                }
                final String finalLink = link;
                ui.post(() -> {
                    StickerPreview.dismiss(progress);
                    if (finalLink == null) {
                        Toast.makeText(this, R.string.pack_failed, Toast.LENGTH_SHORT).show();
                        return;
                    }
                    String stats = StickerPreview.stats(this, pack);
                    String message = stats + "\n\n" + finalLink;
                    if (!online) {
                        message = getString(R.string.sticker_pack_offline) + "\n\n" + message;
                    }
                    showThemedShareDialog(message, finalLink);
                });
            }, "pack-publish").start();
        }

        /** Themed modal per AGENTS.md: app card style + close X top-right. */
        private static final class ThemedDialog {
            android.app.Dialog dialog;
            android.widget.LinearLayout root;
        }

        private ThemedDialog themedDialog(String title) {
            ThemedDialog out = new ThemedDialog();
            out.dialog = new android.app.Dialog(this);
            out.dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
            android.widget.LinearLayout root = new android.widget.LinearLayout(this);
            root.setOrientation(android.widget.LinearLayout.VERTICAL);
            int pad = dp(20);
            root.setPadding(pad, pad, pad, pad);
            com.haligali.messenger.ui.modal.ModalUi.styleCard(root);
            android.widget.LinearLayout header = new android.widget.LinearLayout(this);
            header.setOrientation(android.widget.LinearLayout.HORIZONTAL);
            header.setGravity(android.view.Gravity.CENTER_VERTICAL);
            TextView titleView = new TextView(this);
            titleView.setText(title);
            titleView.setTextColor(ContextCompat.getColor(this, R.color.text_primary));
            titleView.setTextSize(20f);
            com.haligali.messenger.util.FontPrefs.applyStyle(titleView, android.graphics.Typeface.BOLD);
            android.widget.LinearLayout.LayoutParams titleLp = new android.widget.LinearLayout.LayoutParams(
                    0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            titleView.setLayoutParams(titleLp);
            header.addView(titleView);
            com.haligali.messenger.ui.modal.ModalUi.addCloseButton(header, out.dialog::dismiss);
            root.addView(header);
            out.root = root;
            out.dialog.setContentView(root);
            if (out.dialog.getWindow() != null) {
                out.dialog.getWindow().setBackgroundDrawable(
                        new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
                int w = Math.min(dp(360), (int) (getResources().getDisplayMetrics().widthPixels * 0.88f));
                out.dialog.getWindow().setLayout(w, android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
            }
            return out;
        }

        private android.widget.Button themedDialogButton(android.app.Dialog dialog, String text, boolean primary, View.OnClickListener click) {
            android.widget.Button b = new android.widget.Button(this);
            b.setText(text);
            b.setAllCaps(false);
            b.setTextSize(15f);
            com.haligali.messenger.util.FontPrefs.applyStyle(b, android.graphics.Typeface.BOLD);
            b.setTextColor(ContextCompat.getColor(this, R.color.text_primary));
            b.setBackgroundResource(primary ? R.drawable.bg_btn_primary : R.drawable.bg_btn_secondary);
            android.widget.LinearLayout.LayoutParams lp = new android.widget.LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
            lp.topMargin = dp(10);
            b.setLayoutParams(lp);
            b.setOnClickListener(v -> { dialog.dismiss(); if (click != null) click.onClick(v); });
            return b;
        }

        private void showThemedShareDialog(final String message, final String finalLink) {
            ThemedDialog themed = themedDialog(getString(R.string.sticker_pack_share));
            TextView body = new TextView(this);
            body.setText(message);
            body.setTextColor(ContextCompat.getColor(this, R.color.text_primary));
            body.setTextSize(15f);
            body.setTextIsSelectable(true);
            android.widget.LinearLayout.LayoutParams bodyLp = new android.widget.LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
            bodyLp.topMargin = dp(12);
            body.setLayoutParams(bodyLp);
            themed.root.addView(body);
            themed.root.addView(themedDialogButton(themed.dialog, getString(R.string.sticker_pack_copy), true, v -> {
                android.content.ClipboardManager cm =
                        (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("stickerpack", finalLink));
                }
                Toast.makeText(this, R.string.copied, Toast.LENGTH_SHORT).show();
            }));
            // Send through MessageSender: OMEMO encryption can block on a
            // network round-trip, so it must not run on the UI thread.
            themed.root.addView(themedDialogButton(themed.dialog, getString(R.string.sticker_pack_send_chat), false, v ->
                    sender.sendText(finalLink, null, null, new MessageSender.Callback() {
                        @Override public void onSent(boolean ok) {}
                        @Override public void onError(String msg) {
                            if (isFinishing() || isDestroyed()) return;
                            Toast.makeText(ChatKitChatActivity.this, msg, Toast.LENGTH_LONG).show();
                        }
                        @Override public void showToast(int resId) {
                            Toast.makeText(ChatKitChatActivity.this, resId, Toast.LENGTH_SHORT).show();
                        }
                        @Override public void showToast(String text) {
                            Toast.makeText(ChatKitChatActivity.this, text, Toast.LENGTH_LONG).show();
                        }
                    })));
            themed.dialog.show();
        }

        // ---------------- voice recording ----------------

        private void startRecording() {
            if (recording) return;
            try {
                File dir = new File(getCacheDir(), "voice");
                //noinspection ResultOfMethodCallIgnored
                dir.mkdirs();
                recordFile = new File(dir, "voice_" + System.currentTimeMillis() + ".m4a");
                MediaRecorder mr = new MediaRecorder();
                // Publish the reference right away: if prepare() throws, the
                // catch path calls cleanupRecorder(), which must see and
                // release this instance or the mic stays locked.
                recorder = mr;
                mr.setAudioSource(MediaRecorder.AudioSource.MIC);
                mr.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
                mr.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
                mr.setAudioEncodingBitRate(64000);
                mr.setAudioSamplingRate(44100);
                mr.setMaxDuration(15 * 60 * 1000); // 15 min
                mr.setOutputFile(recordFile.getAbsolutePath());
                mr.prepare();
                mr.start();
                recordAmps.clear();
                recordStartMs = SystemClock.elapsedRealtime();
                recordPausedAccumMs = 0;
                recordPauseStartedMs = 0;
                recording = true;
                recordLocked = false;
                recordPaused = false;
                // Keep screen on during recording to prevent interruption
                getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                input.setVisibility(View.INVISIBLE);
                recordingBar.setVisibility(View.VISIBLE);

                if (recordHint != null) recordHint.setText(R.string.recording_in_progress);
                if (recordPauseBtn != null) { recordPauseBtn.setImageResource(R.drawable.ic_pause); recordPauseBtn.setContentDescription(getString(R.string.record_pause)); }
                if (recordLockBtn != null) recordLockBtn.setAlpha(1f);
                recordTimer.setText("0:00");
                updateSendIcon();
                ui.removeCallbacks(recordTick);
                ui.post(recordTick);
            } catch (Throwable t) {
                com.haligali.messenger.util.DiagLog.e("VOICE", "record start failed: " + t);
                Toast.makeText(this, R.string.err_record_start, Toast.LENGTH_SHORT).show();
                cleanupRecorder();
                resetRecordUi();
            }
        }

        private void togglePauseRecording() {
            if (!recording || recorder == null) return;
            try {
                if (!recordPaused) {
                    recorder.pause();
                    recordPaused = true;
                    recordPauseStartedMs = SystemClock.elapsedRealtime();
                    if (recordPauseBtn != null) { recordPauseBtn.setImageResource(R.drawable.ic_play); recordPauseBtn.setContentDescription(getString(R.string.record_resume)); }
                    if (recordHint != null) recordHint.setText(R.string.record_pause);
                } else {
                    recorder.resume();
                    recordPausedAccumMs += SystemClock.elapsedRealtime() - recordPauseStartedMs;
                    recordPaused = false;
                    if (recordPauseBtn != null) { recordPauseBtn.setImageResource(R.drawable.ic_pause); recordPauseBtn.setContentDescription(getString(R.string.record_pause)); }
                    if (recordHint != null) recordHint.setText(recordLocked ? R.string.record_locked_hint : R.string.recording_in_progress);
                }
            } catch (Throwable t) {
                com.haligali.messenger.util.DiagLog.w("VOICE", "pause/resume failed: " + t);
            }
        }


        private void stopRecording() {
            if (!recording) { resetRecordUi(); return; }
            long now = SystemClock.elapsedRealtime();
            long dur = (recordPaused ? recordPauseStartedMs : now) - recordStartMs - recordPausedAccumMs;
            if (dur < 0) dur = 0;
            File f = recordFile;
            String wave = buildWaveform(recordAmps, 48);
            cleanupRecorder();
            if (f == null || !f.exists() || dur < 1000) {
                if (f != null) //noinspection ResultOfMethodCallIgnored
                    f.delete();
                recordPreview = false;
                resetRecordUi();
                return;
            }
            recordPreview = true;
            recordPreviewFile = f;
            recordPreviewDur = dur;
            recordPreviewWave = wave;
            // keep recordingBar visible for preview
            input.setVisibility(View.INVISIBLE);
            recordingBar.setVisibility(View.VISIBLE);
            if (recordTimer != null) recordTimer.setText(formatDur(dur));
            updateSendIcon();
        }

        /** Capture the pending reply quote for a media send and clear the reply bar. */
        private String[] captureReplyForSend() {
            Msg target = threadManager.replyTarget();
            if (target == null) return new String[]{null, null};
            String id = target.id;
            String prev = replyAuthor(target) + "\u241F" + msgPreview(target);
            clearReply();
            return new String[]{id, prev};
        }

        private void sendRecording() {
            if (!recordPreview || recordPreviewFile == null) return;
            final File f = recordPreviewFile;
            final long duration = recordPreviewDur;
            final String waveform = recordPreviewWave;
            final String[] reply = captureReplyForSend();
            recordPreview = false;
            recordPreviewFile = null;
            resetRecordUi();
            Toast.makeText(this, R.string.sending_voice, Toast.LENGTH_SHORT).show();
            sender.sendRecording(Uri.fromFile(f), duration, waveform, reply[0], reply[1], mediaSendCallback());
        }

        private void cancelRecording() {
            File f = recordFile;
            if (recordPreviewFile != null) { try { recordPreviewFile.delete(); } catch (Throwable ignored) {} }
            recordPreview = false;
            recordPreviewFile = null;
            cleanupRecorder();
            resetRecordUi();
            if (f != null) //noinspection ResultOfMethodCallIgnored
                f.delete();
        }

        private void cleanupRecorder() {
            ui.removeCallbacks(recordTick);
            if (recorder != null) {
                try {
                    if (recordPaused && android.os.Build.VERSION.SDK_INT >= 24) {
                        // resume before stop to avoid IllegalStateException on some devices
                        recorder.resume();
                    }
                } catch (Throwable ignored) {}
                try { recorder.stop(); } catch (Throwable ignored) {}
                try { recorder.release(); } catch (Throwable ignored) {}
            }
            recorder = null;
            recording = false;
            recordLocked = false;
            recordPaused = false;
            recordPausedAccumMs = 0;
            recordPauseStartedMs = 0;
        }

        private void resetRecordUi() {
            recordingBar.setVisibility(View.GONE);
            // Allow screen to turn off again
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

            View dot = findViewById(R.id.recordDot);
            if (dot != null) { dot.animate().cancel(); dot.setAlpha(1f); }
            if (recordPauseBtn != null) { recordPauseBtn.setImageResource(R.drawable.ic_pause); recordPauseBtn.setAlpha(1f); }
            if (recordLockBtn != null) recordLockBtn.setAlpha(1f);
            input.setVisibility(View.VISIBLE);
            updateSendIcon();
        }

        private static String buildWaveform(List<Integer> amps, int target) {
            if (amps == null || amps.isEmpty()) return "";
            int n = Math.min(target, amps.size());
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < n; i++) {
                int idx = (int) ((long) i * amps.size() / n);
                if (i > 0) sb.append(',');
                sb.append(Math.max(4, amps.get(idx)));
            }
            return sb.toString();
        }

        private float dp(float v) { return v * getResources().getDisplayMetrics().density; }

        private static String formatDur(long ms) {
            long s = Math.max(0, ms / 1000);
            return (s / 60) + ":" + String.format(Locale.US, "%02d", s % 60);
        }

        /**
         * Serialises chat-state stanzas so they stay ordered between themselves without
         * blocking the UI thread: a synchronous stanza write on the main thread froze
         * typing and made all queued list refreshes fire in a burst afterwards.
         */
        private static final java.util.concurrent.ExecutorService chatStateExecutor =
                java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                    Thread t = new Thread(r, "chat-state");
                    t.setDaemon(true);
                    return t;
                });

        private void maybeSendComposing() {
            long now = System.currentTimeMillis();
            if (now - lastComposingSent < 3000) return;
            lastComposingSent = now;
            try {
                chatStateExecutor.execute(() -> {
                    try { xmpp.sendChatState(peer, "composing"); } catch (Throwable ignored) {}
                });
            } catch (Throwable ignored) {}
        }

        private void updateTypingTitle() {
            if (adapter != null && adapter.isSelectionMode()) return;
            bindHeaderStatus();
        }

        private void updateSelectionUi(int count) {
            View actions = findViewById(R.id.selectionActions);
            TextView title = findViewById(R.id.title);
            boolean on = count > 0;
            if (actions != null) actions.setVisibility(on ? View.VISIBLE : View.GONE);
            // The chat menu and "jump to unread" only make sense outside multi-select.
            View menuButton = findViewById(R.id.chatMenu);
            if (menuButton != null) menuButton.setVisibility(on ? View.GONE : View.VISIBLE);
            // mute button removed from header; mute is available in the chat menu.
            // Keep the capsule island itself hidden in multi-select: selectionActions overlays it.
            View headerActions = findViewById(R.id.headerActions);
            if (headerActions != null) headerActions.setVisibility(on ? View.GONE : View.VISIBLE);
            // Telegram-style header: X on the left, compact count next to it.
            ImageButton backBtn = findViewById(R.id.back);
            if (backBtn != null) backBtn.setImageResource(on ? R.drawable.ic_close : R.drawable.ic_back);
            TextView selCountCompact = findViewById(R.id.selCountCompact);
            if (selCountCompact != null) {
                selCountCompact.setVisibility(on ? View.VISIBLE : View.GONE);
                selCountCompact.setText(on ? String.valueOf(count) : "");
            }
            View headerProfile = findViewById(R.id.headerProfile);
            if (headerProfile != null) headerProfile.setVisibility(on ? View.INVISIBLE : View.VISIBLE);
            // Composer and the bottom selection bar never show together.
            View composerBar = findViewById(R.id.composerBar);
            if (composerBar != null) composerBar.setVisibility(on ? View.GONE : View.VISIBLE);
            View selBar = findViewById(R.id.selectionBottomBar);
            if (selBar != null) selBar.setVisibility(on ? View.VISIBLE : View.GONE);
            // Download is not offered for protected channels (same rule as the menu).
            boolean protectedCh = false;
            try {
                protectedCh = ChatStore.isChannel(peer)
                        && com.haligali.messenger.util.ChannelSettings.protectedChannel(this, peer);
            } catch (Throwable ignored) {}
            View selDownload = findViewById(R.id.selDownload);
            if (selDownload != null) selDownload.setVisibility(protectedCh ? View.GONE : View.VISIBLE);
            if (on) {
                View jumpBottomBtn = findViewById(R.id.jumpBottom);
                if (jumpBottomBtn != null) jumpBottomBtn.setVisibility(View.GONE);
                // Keep title text stable (hidden behind INVISIBLE profile pill) to avoid layout jumps.
                if (title != null) title.setText(titleBase);
            } else {
                if (title != null) title.setText(titleBase);
                bindHeaderStatus();
                updateJumpBottom();
            }
            refreshChatListBottomPadding();
            if (list != null) list.post(this::refreshChatListBottomPadding);
        }

        private void showSelectionMoreMenu(View anchor) {
            int count = (adapter != null) ? adapter.getSelected().size() : 0;
            android.widget.PopupMenu pm = new android.widget.PopupMenu(this, anchor);
            android.view.Menu menu = pm.getMenu();
            android.view.MenuItem info = menu.add(0, 1, 0, getString(R.string.selection_header_count, count));
            info.setEnabled(false);
            pm.show();
        }

        private void deleteSelectedMessages() {
            java.util.List<Msg> selected = adapter.getSelected();
            if (selected.isEmpty()) return;
            boolean roomSel = ChatStore.isChannel(peer) || ChatStore.typeOf(peer) == com.haligali.messenger.model.ChatType.GROUP;
            if (roomSel) {
                final boolean isGroupSel = ChatStore.typeOf(peer) == com.haligali.messenger.model.ChatType.GROUP;
                final java.util.List<Msg> selCopy = selected;
                new Thread(() -> {
                    boolean mgr = false;
                    try {
                        mgr = XmppManager.get(ChatKitChatActivity.this).isRoomManager(
                                peer, XmppManager.get(ChatKitChatActivity.this).ownBareJid());
                    } catch (Throwable ignored) {}
                    com.haligali.messenger.util.DiagLog.i("DELETE",
                            "delete gate peer=" + peer + " manager=" + mgr + " role=" + channelRole);
                    final boolean isMgrSel = mgr;
                    ui.post(() -> {
                        java.util.List<Msg> allowed = new java.util.ArrayList<>();
                        for (Msg m : selCopy) if (isMgrSel || (isGroupSel && m.outgoing)) allowed.add(m);
                        if (allowed.isEmpty()) {
                            Toast.makeText(ChatKitChatActivity.this, R.string.msg_delete_no_rights, Toast.LENGTH_SHORT).show();
                            return;
                        }
                        confirmDeleteSelected(allowed);
                    });
                }, "sel-delete-gate").start();
                return;
            }
            confirmDeleteSelected(selected);
        }

        private void confirmDeleteSelected(java.util.List<Msg> selected) {
            View menu = getLayoutInflater().inflate(R.layout.confirm_delete_menu, null, false);
            final android.widget.PopupWindow popup = new android.widget.PopupWindow(
                    menu, android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT, true);
            popup.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
            popup.setOutsideTouchable(false);
            popup.setElevation(dp(8));
            ((TextView) menu.findViewById(R.id.confirmTitle)).setText(R.string.msg_delete);
            ((TextView) menu.findViewById(R.id.confirmText)).setText(getString(R.string.delete_selected_confirm, selected.size()));
            ((TextView) menu.findViewById(R.id.confirmOk)).setText(R.string.msg_delete);
            menu.findViewById(R.id.confirmOk).setOnClickListener(v -> {
                popup.dismiss();
                for (Msg m : selected) com.haligali.messenger.data.ChatStore.deleteMessageLocal(m.peer, m.id);
                adapter.clearSelection();
                refresh();
            });
            menu.findViewById(R.id.confirmCancel).setOnClickListener(v -> popup.dismiss());
            popup.showAtLocation(list, android.view.Gravity.CENTER, 0, 0);
        }

        private void exportSelectedMessages() {
            java.util.List<Msg> selected = adapter.getSelected();
            if (selected.isEmpty()) return;
            if (selected.size() == 1) {
                Msg m = selected.get(0);
                adapter.clearSelection();
                updateSelectionUi(0);
                startActivity(ForwardPickerActivity.intent(this, m, peer));
                return;
            }
            // Multiple: forward one by one via picker not supported; fall back to share.
            StringBuilder sb = new StringBuilder();
            for (Msg m : selected) {
                String who = m.outgoing ? getString(R.string.chat_author_me) : (titleBase == null ? peer : titleBase);
                String text = m.text == null ? "" : m.text;
                if (text.trim().isEmpty()) text = msgPreview(m);
                sb.append(who).append(": ").append(text).append("\n");
            }
            android.content.Intent send = new android.content.Intent(android.content.Intent.ACTION_SEND);
            send.setType("text/plain");
            send.putExtra(android.content.Intent.EXTRA_TEXT, sb.toString().trim());
            adapter.clearSelection();
            updateSelectionUi(0);
            startActivity(android.content.Intent.createChooser(send, getString(R.string.export_chat)));
        }

        /** Top-bar download in multi-select: saves the media of every selected message. */
        private void downloadSelectedMessages() {
            java.util.List<Msg> selected = adapter.getSelected();
            if (selected.isEmpty()) return;
            int saved = 0;
            for (Msg m : selected) {
                if (m == null) continue;
                boolean hasMedia = m.mediaLocalPath != null || m.imageUri != null || m.mediaUrl != null;
                if (!hasMedia) continue;
                saveMessageMedia(m);
                saved++;
            }
            if (saved == 0) {
                Toast.makeText(this, R.string.selection_no_media, Toast.LENGTH_SHORT).show();
                return;
            }
            adapter.clearSelection();
            updateSelectionUi(0);
        }

        /** Top-bar share in multi-select: system share sheet with all selected texts. */
        private void shareSelectedMessages() {
            java.util.List<Msg> selected = adapter.getSelected();
            if (selected.isEmpty()) return;
            StringBuilder sb = new StringBuilder();
            for (Msg m : selected) {
                if (m == null) continue;
                String text = m.text == null ? "" : RichText.toPlain(m.text).trim();
                if (text.isEmpty()) text = msgPreview(m);
                if (sb.length() > 0) sb.append("\n\n");
                sb.append(text);
            }
            Intent send = new Intent(Intent.ACTION_SEND);
            send.setType("text/plain");
            send.putExtra(Intent.EXTRA_TEXT, sb.toString());
            startActivity(Intent.createChooser(send, getString(R.string.msg_share)));
        }

        /** Bottom-bar reply in multi-select: replies to the newest selected message. */
        private void replyToSelectedMessage() {
            java.util.List<Msg> selected = adapter.getSelected();
            if (selected.isEmpty()) return;
            Msg target = selected.get(selected.size() - 1);
            adapter.clearSelection();
            updateSelectionUi(0);
            setReply(target);
        }

        private void setupPinnedBar() {
            View bar = findViewById(R.id.pinnedBar);
            if (bar == null) return;
            // The strip is an overlay below the floating header: once it is measured,
            // grow the list top inset so the first bubble stays below it.
            bar.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, orr, ob) -> {
                if ((b - t) != (ob - ot)) refreshChatListTopPadding();
            });
            View listBtn = findViewById(R.id.pinnedListBtn);
            if (listBtn != null) listBtn.setOnClickListener(v -> {
                if (pinnedIds.size() > 1) showPinnedList();
                else if (!pinnedIds.isEmpty()) jumpToCurrentPinned();
            });
            View textArea = findViewById(R.id.pinnedTextArea);
            // Свайп-хелпер: горизонтальный свайп переключает закрепы, тап — переход к сообщению
            if (textArea != null) {
                pinnedSwipeHelper = new PinnedBarSwipeHelper(
                    this,
                    textArea,
                    this::swipePinnedLeft,   // свайп влево = к более старому
                    this::swipePinnedRight,  // свайп вправо = к более новому
                    this::jumpToCurrentPinned // тап = переход к текущему закрепу
                );
                pinnedSwipeHelper.attach();
            }
            View close = findViewById(R.id.pinnedClose);
            if (close != null) close.setOnClickListener(v -> {
                // Открепляем текущий отображаемый закреп (по индексу)
                if (pinnedIds.isEmpty()) return;
                int idx = Math.max(0, Math.min(pinnedCurrentIndex, pinnedIds.size() - 1));
                String id = pinnedIds.get(pinnedIds.size() - 1 - idx);
                com.haligali.messenger.util.PinnedStore.unpin(this, peer, id);
                com.haligali.messenger.util.PinnedSync.pushPeerAsync(this, peer);
                Toast.makeText(this, R.string.msg_unpinned, Toast.LENGTH_SHORT).show();
                // Сбрасываем индекс к началу
                pinnedCurrentIndex = 0;
                if (pinnedSwipeHelper != null) pinnedSwipeHelper.resetAnimation();
                refreshPinnedBar();
            });
            refreshPinnedBar();
        }

        /**
         * Переход к текущему отображаемому закреплённому сообщению (по индексу).
         * Скроллит список и подсвечивает сообщение.
         */
        private void jumpToCurrentPinned() {
            if (pinnedIds.isEmpty()) return;
            int idx = Math.max(0, Math.min(pinnedCurrentIndex, pinnedIds.size() - 1));
            // pinnedIds: [0] = oldest, [size-1] = newest; pinnedCurrentIndex 0 = newest
            String id = pinnedIds.get(pinnedIds.size() - 1 - idx);
            jumpToMessage(id);
        }

        /**
         * Свайп влево: переходим к более старому закрепу (index + 1).
         */
        private void swipePinnedLeft() {
            if (pinnedIds.size() <= 1) return;
            pinnedCurrentIndex = Math.min(pinnedCurrentIndex + 1, pinnedIds.size() - 1);
            updatePinnedDisplay();
        }

        /**
         * Свайп вправо: переходим к более новому закрепу (index - 1).
         */
        private void swipePinnedRight() {
            if (pinnedIds.size() <= 1) return;
            pinnedCurrentIndex = Math.max(pinnedCurrentIndex - 1, 0);
            updatePinnedDisplay();
        }

        /**
         * Обновляет содержимое панели закрепа без полного refresh.
         * Вызывается после свайпа для быстрого переключения.
         */
        private void updatePinnedDisplay() {
            TextView preview = findViewById(R.id.pinnedPreview);
            TextView counter = findViewById(R.id.pinnedCounter);
            if (preview == null || pinnedIds.isEmpty()) return;
            int idx = Math.max(0, Math.min(pinnedCurrentIndex, pinnedIds.size() - 1));
            // pinnedIds: [0] = oldest, [size-1] = newest
            String shownId = pinnedIds.get(pinnedIds.size() - 1 - idx);
            Msg pinned = ChatStore.getMessage(peer, shownId);
            String author = pinnedAuthor(pinned);
            String previewText = pinned == null ? "" : msgPreview(pinned);
            setPinnedPreview(preview, author, previewText);
            pinnedShownId = shownId;
            // Обновляем счётчик: (currentIndex+1) / total
            if (counter != null && pinnedIds.size() > 1) {
                counter.setText((idx + 1) + "/" + pinnedIds.size());
                counter.setVisibility(View.VISIBLE);
            }
            // Обновляем точки пейджера
            updatePagerDots(idx, pinnedIds.size());
        }

        /**
         * Обновляет индикатор точек (pager dots) для нескольких закрепов.
         * При 1 закрепе скрывает, при 2-5 показывает точки, при >5 — 5 точек с многоточием.
         */
        private void updatePagerDots(int currentIndex, int total) {
            android.widget.LinearLayout dotsContainer = findViewById(R.id.pinnedPagerDots);
            if (dotsContainer == null) return;
            if (total <= 1) {
                dotsContainer.setVisibility(View.GONE);
                return;
            }
            dotsContainer.setVisibility(View.VISIBLE);
            int dotCount = Math.min(total, 5);
            // Перестраиваем точки, если их количество изменилось
            if (dotsContainer.getChildCount() != dotCount) {
                dotsContainer.removeAllViews();
                int dotSize = dp(6);
                int dotMargin = dp(3);
                for (int i = 0; i < dotCount; i++) {
                    View dot = new View(this);
                    android.widget.LinearLayout.LayoutParams lp = new android.widget.LinearLayout.LayoutParams(dotSize, dotSize);
                    lp.setMargins(dotMargin, 0, dotMargin, 0);
                    dot.setLayoutParams(lp);
                    dot.setBackgroundResource(R.drawable.bg_pager_dot);
                    dotsContainer.addView(dot);
                }
            }
            // Выделяем активную точку
            int activeIdx = currentIndex;
            if (total > 5) activeIdx = Math.min(currentIndex, 4);
            for (int i = 0; i < dotsContainer.getChildCount(); i++) {
                View dot = dotsContainer.getChildAt(i);
                boolean active = (i == activeIdx);
                dot.setAlpha(active ? 1f : 0.35f);
                // Плавная анимация масштаба для активной точки
                dot.animate().cancel();
                dot.animate().scaleX(active ? 1.2f : 1f).scaleY(active ? 1.2f : 1f)
                        .setDuration(120).start();
            }
        }

        private void refreshPinnedBar() {
            View bar = findViewById(R.id.pinnedBar);
            TextView preview = findViewById(R.id.pinnedPreview);
            TextView counter = findViewById(R.id.pinnedCounter);
            View textArea = findViewById(R.id.pinnedTextArea);
            if (bar == null || preview == null) return;

            // ChatStore loads Room on a background thread. Before that finishes
            // getMessage() returns null for every id, so cleaning "stale" pins here
            // would erase valid pins right after a cold start. Wait for the load;
            // the store observer calls refresh() again once it completes.
            if (!ChatStore.isLoaded()) {
                pinnedIds.clear();
                pinnedSignature = null;
                pinnedShownId = null;
                pinnedCurrentIndex = 0;
                if (bar.getVisibility() != View.GONE) {
                    bar.animate().cancel();
                    bar.setVisibility(View.GONE);
                    bar.setAlpha(1f);
                    bar.setTranslationY(0f);
                    refreshChatListTopPadding();
                }
                return;
            }

            java.util.List<String> stored = com.haligali.messenger.util.PinnedStore.list(this, peer);
            java.util.ArrayList<String> existing = new java.util.ArrayList<>();
            for (String id : stored) {
                if (id != null && !existing.contains(id) && ChatStore.getMessage(peer, id) != null) {
                    existing.add(id);
                }
            }

            // Если список закрепов изменился, сбросить индекс к началу (самый новый)
            boolean listChanged = existing.size() != pinnedIds.size();
            if (!listChanged) {
                for (int i = 0; i < existing.size(); i++) {
                    if (!existing.get(i).equals(pinnedIds.get(i))) {
                        listChanged = true;
                        break;
                    }
                }
            }
            if (listChanged) {
                pinnedCurrentIndex = 0;
                if (pinnedSwipeHelper != null) pinnedSwipeHelper.resetAnimation();
            }

            // Keep stored IDs even when a message is not in Room yet: on a fresh
            // device history/MAM may still be loading; the server copy is
            // authoritative for pins across devices.
            pinnedIds.clear();
            pinnedIds.addAll(existing);

            boolean shown = !existing.isEmpty();
            // Показываем закреп по индексу: 0 = newest (last in list), N-1 = oldest (first in list)
            int idx = Math.max(0, Math.min(pinnedCurrentIndex, existing.size() - 1));
            String shownId = shown ? existing.get(existing.size() - 1 - idx) : null;
            Msg pinned = shownId == null ? null : ChatStore.getMessage(peer, shownId);
            String author = shown ? pinnedAuthor(pinned) : null;
            String previewText = pinned == null ? "" : msgPreview(pinned);
            String sig = shownId + "|" + existing.size() + "|" + idx + "|"
                    + (pinned == null ? 0 : pinned.timestamp) + "|"
                    + previewText + "|" + (author == null ? "" : author);
            boolean visible = bar.getVisibility() == View.VISIBLE;
            if (sig.equals(pinnedSignature) && visible == shown) return;
            boolean sameShown = shown && shownId != null && shownId.equals(pinnedShownId);
            pinnedSignature = sig;
            pinnedShownId = shownId;

            if (!shown) {
                pinnedCurrentIndex = 0;
                bar.animate().cancel();
                bar.setVisibility(View.GONE);
                bar.setAlpha(1f);
                bar.setTranslationY(0f);
                refreshChatListTopPadding();
                return;
            }

            if (counter != null) {
                if (existing.size() > 1) {
                    // Показываем (currentIndex+1) / total, например "2/5"
                    counter.setText((idx + 1) + "/" + existing.size());
                    counter.setVisibility(View.VISIBLE);
                } else {
                    counter.setVisibility(View.GONE);
                }
            }
            setPinnedPreview(preview, author, previewText);

            boolean anim = Build.VERSION.SDK_INT < 26
                    || android.animation.ValueAnimator.areAnimatorsEnabled();
            if (!visible) {
                bar.setVisibility(View.VISIBLE);
                if (anim) {
                    bar.setAlpha(0f);
                    bar.setTranslationY(-dp(10));
                    bar.animate().alpha(1f).translationY(0f).setDuration(180)
                            .setInterpolator(new android.view.animation.DecelerateInterpolator())
                            .start();
                } else {
                    bar.setAlpha(1f);
                    bar.setTranslationY(0f);
                }
                refreshChatListTopPadding();
                bar.post(this::refreshChatListTopPadding);
            } else {
                refreshChatListTopPadding();
                // Subtle cross-fade when a new pin replaces the one on screen.
                if (!sameShown && textArea != null && anim) {
                    textArea.animate().cancel();
                    textArea.setAlpha(0.45f);
                    textArea.animate().alpha(1f).setDuration(160)
                            .setInterpolator(new android.view.animation.DecelerateInterpolator())
                            .start();
                }
            }
            // Обновляем точки пейджера
            updatePagerDots(idx, existing.size());
        }

        /** Author line for groups/channels; direct chats show only the preview. */
        private String pinnedAuthor(Msg m) {
            if (m == null || peer == null) return null;
            com.haligali.messenger.model.ChatType type = ChatStore.typeOf(peer);
            boolean channel = ChatStore.isChannel(peer)
                    || type == com.haligali.messenger.model.ChatType.CHANNEL;
            boolean group = type == com.haligali.messenger.model.ChatType.GROUP;
            if (!channel && !group) return null;
            if (channel) {
                if (titleBase != null && !titleBase.isEmpty()) return titleBase;
                String title = ChatStore.titleFor(peer);
                if (title != null && !title.isEmpty()) return title;
                return XmppManager.displayName(peer);
            }
            if (m.outgoing) return getString(R.string.you_sender);
            if (m.author != null && !m.author.trim().isEmpty()) {
                return XmppManager.replyAuthorName(m, peer);
            }
            return null;
        }

        private void setPinnedPreview(TextView view, String author, String body) {
            String text = body == null ? "" : body;
            if (author == null || author.trim().isEmpty()) {
                view.setText(text);
                return;
            }
            String name = author.trim();
            android.text.SpannableStringBuilder sb = new android.text.SpannableStringBuilder();
            sb.append(name).append(": ");
            int end = name.length();
            sb.setSpan(new android.text.style.StyleSpan(android.graphics.Typeface.BOLD),
                    0, end, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.setSpan(new android.text.style.ForegroundColorSpan(
                            ContextCompat.getColor(this, R.color.text_secondary)),
                    0, end + 2, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.append(text);
            view.setText(sb);
        }

        /** Full pinned list for this chat (synced across the account's devices). */
        private void showPinnedList() {
            java.util.List<String> ids = com.haligali.messenger.util.PinnedStore.list(this, peer);
            java.util.ArrayList<Msg> msgs = new java.util.ArrayList<>();
            // Newest pin first, matching the strip that always shows the last pinned message.
            for (int i = ids.size() - 1; i >= 0; i--) {
                Msg m = ChatStore.getMessage(peer, ids.get(i));
                if (m != null) msgs.add(m);
            }
            if (msgs.isEmpty()) return;
            android.widget.LinearLayout box = new android.widget.LinearLayout(this);
            box.setOrientation(android.widget.LinearLayout.VERTICAL);
            int pad = dp(16);
            box.setPadding(pad, pad / 2, pad, pad / 2);
            TextView note = new TextView(this);
            note.setText(R.string.pinned_local_note);
            note.setTextSize(12);
            note.setTextColor(ContextCompat.getColor(this, R.color.text_secondary));
            box.addView(note);
                         final androidx.appcompat.app.AlertDialog[] holder = new androidx.appcompat.app.AlertDialog[1];
            for (final Msg m : msgs) {
                android.widget.LinearLayout row = new android.widget.LinearLayout(this);
                row.setOrientation(android.widget.LinearLayout.HORIZONTAL);
                row.setPadding(0, dp(10), 0, dp(10));
                android.widget.LinearLayout texts = new android.widget.LinearLayout(this);
                texts.setOrientation(android.widget.LinearLayout.VERTICAL);
                TextView author = new TextView(this);
                String pinnedBy = pinnedAuthor(m);
                author.setText(pinnedBy != null && !pinnedBy.isEmpty()
                        ? pinnedBy : getString(R.string.pinned_title));
                author.setTextSize(12);
                author.setTextColor(ContextCompat.getColor(this, R.color.text_secondary));
                texts.addView(author);
                TextView preview = new TextView(this);
                preview.setText(msgPreview(m));
                preview.setMaxLines(3);
                preview.setEllipsize(android.text.TextUtils.TruncateAt.END);
                preview.setTextColor(ContextCompat.getColor(this, R.color.hg_primary_text));
                texts.addView(preview);
                row.addView(texts, new android.widget.LinearLayout.LayoutParams(
                        0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
                TextView remove = new TextView(this);
                remove.setText("✕");
                remove.setTextSize(16);
                remove.setTextColor(ContextCompat.getColor(this, R.color.text_secondary));
                remove.setPadding(dp(10), dp(6), dp(2), dp(6));
                remove.setOnClickListener(v -> {
                    com.haligali.messenger.util.PinnedStore.unpin(this, peer, m.id);
                    com.haligali.messenger.util.PinnedSync.pushPeerAsync(this, peer);
                    Toast.makeText(this, R.string.msg_unpinned, Toast.LENGTH_SHORT).show();
                    if (holder[0] != null) holder[0].dismiss();
                    refreshPinnedBar();
                });
                row.addView(remove);
                row.setOnClickListener(v -> {
                    if (holder[0] != null) holder[0].dismiss();
                    jumpToMessage(m.id);
                });
                box.addView(row);
            }
            android.widget.ScrollView scroll = new android.widget.ScrollView(this);
            scroll.addView(box);
            androidx.appcompat.app.AlertDialog dialog = com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                    .setTitle(R.string.pinned_list_title)
                    .setView(scroll)
                    .create();
            holder[0] = dialog;
            dialog.show();
        }

        /** Адрес/username/@-хэндл — не человеческое имя для заголовка. */
        private static boolean looksLikeAddress(String value, String peer) {
            if (value == null) return true;
            String t = value.trim();
            if (t.isEmpty()) return true;
            if (t.startsWith("@")) return true;
            if (t.indexOf('@') >= 0 && t.indexOf(' ') < 0) return true;
            return peer != null && t.equalsIgnoreCase(peer);
        }

        private static String cleanHumanTitle(String peer, String raw) {
            if (raw == null) return "";
            String cleaned = XmppManager.cleanRoomDisplayName(raw).trim();
            // Stored titles keep XEP-0106 escapes (pradamaruna\40ya.ru): decode
            // so the header never shows a raw \40 to the user.
            if (cleaned.indexOf('\\') >= 0) cleaned = XmppManager.unescapeEmailLocalpart(cleaned).trim();
            if (cleaned.isEmpty() || looksLikeAddress(cleaned, peer)) return "";
            return cleaned;
        }

        /** Имя для шапки: всегда человеческое имя, а не @username/JID. */
        private String resolveHeaderTitle(String peer, String extra) {
            String best = "";
            boolean room = false;
            try {
                room = XmppManager.isConferenceJid(peer)
                        || com.haligali.messenger.data.ChatStore.isChannel(peer)
                        || com.haligali.messenger.data.ChatStore.typeOf(peer) == com.haligali.messenger.model.ChatType.GROUP;
            } catch (Exception ignored) {}
            try {
                if (room) {
                    best = cleanHumanTitle(peer, com.haligali.messenger.data.ChatStore.titleFor(peer));
                    if (best.isEmpty()) best = cleanHumanTitle(peer, extra);
                } else {
                    String cached = com.haligali.messenger.util.ProfileNameStore.cached(peer);
                    if (cached != null && !cached.trim().isEmpty() && !looksLikeAddress(cached, peer)) {
                        best = cached.trim();
                    }
                    if (best.isEmpty()) best = cleanHumanTitle(peer, extra);
                    if (best.isEmpty()) best = cleanHumanTitle(peer, com.haligali.messenger.data.ChatStore.titleFor(peer));
                }
            } catch (Throwable t) {
                com.haligali.messenger.util.DiagLog.w("CHAT",
                        "header title resolve failed peer=" + peer + ": " + t);
            }
            if (best.isEmpty()) {
                best = XmppManager.displayName(peer);
                while (best.startsWith("@")) best = best.substring(1);
            }
            if (best.trim().isEmpty()) best = XmppManager.displayName(peer);
            return best.trim();
        }

        /** Counts subscribers/members like the chat list and channel settings. */
        private void ensureRoomAudience() {
            if (peer == null || roomAudienceFetching) return;
            boolean room = ChatStore.isChannel(peer)
                    || ChatStore.typeOf(peer) == com.haligali.messenger.model.ChatType.GROUP;
            if (!room) return;
            // A live member_joined/member_left event (the same source the chat
            // list uses) always wins over a slow roster lookup, and a bigger
            // live count must force a fresh read instead of keeping a stale one.
            int liveKnown = com.haligali.messenger.data.RoomStatusStore.memberCount(peer);
            if (peer.equals(roomAudiencePeer) && roomAudienceCount >= 0
                    && roomAudienceCount >= liveKnown) return;
            roomAudienceFetching = true;
            final String p = peer;
            final android.content.Context app = getApplicationContext();
            new Thread(() -> {
                java.util.Set<String> audience = new java.util.HashSet<>();
                int count = 0;
                try {
                    com.haligali.messenger.data.RoomStatusStore.init(app);
                    XmppManager xm = XmppManager.get(app);
                    // One lookup right after opening a busy room often times out on
                    // the member list and returns only the owner, which showed
                    // "1 member" for a group of three. Retry once before showing
                    // such a low count.
                    for (int attempt = 0; attempt < 2; attempt++) {
                        if (attempt > 0) {
                            try { Thread.sleep(4000L); }
                            catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
                            audience.clear();
                        }
                        int serverCount = xm.publicRoomSubscriberCount(p);
                        addLowercase(audience, "members", () -> xm.channelMembers(p));
                        addLowercase(audience, "admins", () -> xm.channelAdmins(p));
                        addLowercase(audience, "owners", () -> xm.channelOwners(p));
                        // A member who joined through an invite can be absent from
                        // the affiliation lists; add the people now in the room so
                        // the header never shows fewer members than the chat list.
                        addLowercase(audience, "occupants", () -> xm.roomOccupantBareJids(p));
                        // Never show fewer people than the chat list: the live
                        // event count and the roster size are both sources of
                        // truth, so take the largest one.
                        count = Math.max(audience.size(), Math.max(serverCount,
                                com.haligali.messenger.data.RoomStatusStore.memberCount(p)));
                        if (count > 1) break;
                    }
                } catch (Throwable t) {
                    com.haligali.messenger.util.DiagLog.w("CHAT",
                            "room audience unavailable room=" + p + ": " + t);
                }
                final int result = count;
                // Discord-style "N online": count known audience members whose presence is live.
                int onlineNow = 0;
                for (String j : audience) {
                    String st = com.haligali.messenger.data.ChatStore.getStatus(j);
                    if (com.haligali.messenger.data.ChatStore.STATUS_ONLINE.equals(st)
                            || com.haligali.messenger.data.ChatStore.STATUS_AWAY.equals(st)) onlineNow++;
                }
                final int onlineResult = onlineNow;
                // Colored sender names by role (Discord-style) in group chats:
                // resolve each known member once per room open. Bounded so a
                // huge audience never blocks the chat thread.
                final java.util.Map<String, String> roles = new java.util.HashMap<>();
                try {
                    if (ChatStore.typeOf(p) == com.haligali.messenger.model.ChatType.GROUP) {
                        XmppManager xm2 = XmppManager.get(app);
                        for (String j : audience) {
                            if (roles.size() >= 300) break;
                            String r = xm2.roomMemberRole(p, j);
                            if ("OWNER".equals(r)) roles.put(j, "owner");
                            else if ("ADMIN".equals(r)) roles.put(j, "admin");
                            else if ("MODERATOR".equals(r)) roles.put(j, "moderator");
                        }
                    }
                } catch (Throwable t) {
                    com.haligali.messenger.util.DiagLog.w("CHAT",
                            "room roles unavailable room=" + p + ": " + t);
                }
                ui.post(() -> {
                    roomAudienceFetching = false;
                    if (p.equals(peer)) {
                        boolean freshRoles = !p.equals(roomAudiencePeer);
                        roomAudiencePeer = p;
                        roomAuthorRoles = roles;
                        roomAudienceCount = result;
                        roomOnlineCount = onlineResult;
                        bindHeaderStatus();
                        if (adapter != null && (freshRoles || !roles.isEmpty())) {
                            adapter.setAuthorRoles(roles);
                            if (freshRoles) adapter.notifyDataSetChanged();
                        }
                    }
                });
            }, "room-audience").start();
        }

        /** Точка присутствия рядом с именем вместо текстового статуса в шапке. */
        private void applyHeaderPresence(boolean online, boolean away) {
            TextView title = findViewById(R.id.title);
            if (title == null) return;
            if (!online && !away) {
                title.setCompoundDrawablesRelativeWithIntrinsicBounds(null, null, null, null);
                return;
            }
            android.graphics.drawable.Drawable dot = ContextCompat.getDrawable(this, R.drawable.ic_presence_dot);
            if (dot == null) return;
            dot = dot.mutate();
            dot.setTint(ContextCompat.getColor(this,
                    online ? R.color.hg_presence_online : R.color.hg_presence_away));
            title.setCompoundDrawablePadding(Math.round(6f * getResources().getDisplayMetrics().density));
            title.setCompoundDrawablesRelativeWithIntrinsicBounds(null, null, dot, null);
        }

        private void stopTypingIndicator() {
            if (typingDotsView != null) {
                typingDotsView.stop();
                typingDotsView = null;
            }
            View row = findViewById(R.id.typingRow);
            if (row != null) row.setVisibility(View.GONE);
        }

        private void startTypingIndicator() {
            View row = findViewById(R.id.typingRow);
            if (row == null) return;
            row.setVisibility(View.VISIBLE);
            TypingDotsView dots = findViewById(R.id.typingDots);
            if (dots == null) return;
            dots.setDotColor(ContextCompat.getColor(this, R.color.chats_accent));
            dots.start();
            typingDotsView = dots;
        }

        private void bindHeaderStatus() {
            TextView sub = findViewById(R.id.subtitle);
            stopTypingIndicator();
            boolean channel = ChatStore.isChannel(peer)
                    || ChatStore.typeOf(peer) == com.haligali.messenger.model.ChatType.GROUP;
            if (channel) hideEncryptionBanner();
            if (channel) {
                // В группах и каналах точка присутствия не нужна: там счётчик участников.
                applyHeaderPresence(false, false);
                if (sub != null) {
                    sub.setTextColor(ContextCompat.getColor(this, R.color.chats_text_secondary));
                    sub.setText("");
                    sub.setVisibility(View.GONE);
                }
                ensureRoomAudience();
                if (sub != null) {
                    boolean isCh = ChatStore.typeOf(peer) == com.haligali.messenger.model.ChatType.CHANNEL;
                    // Показываем счётчик только когда он реально известен и больше нуля:
                    // «0 подписчиков» и @username под именем выглядят некрасиво.
                    int shown = Math.max(roomAudienceCount,
                            com.haligali.messenger.data.RoomStatusStore.memberCount(peer));
                    if (peer.equals(roomAudiencePeer) && shown > 0) {
                        CharSequence head = getResources().getQuantityString(
                                isCh ? R.plurals.channel_subscribers_count : R.plurals.channel_members_count,
                                shown, shown);
                        if (roomOnlineCount > 0 && roomOnlineCount <= shown) {
                            sub.setText(head + " · " + getString(R.string.chat_online_now, roomOnlineCount));
                        } else {
                            sub.setText(head);
                        }
                    }
                    // Long-press the subtitle to copy the clean external channel link.
                    sub.setOnLongClickListener(v -> {
                        try {
                            String link = com.haligali.messenger.util.ChannelAddress.publicLink(peer);
                            if (link.isEmpty()) return false;
                            android.content.ClipboardManager cm = (android.content.ClipboardManager)
                                    getSystemService(CLIPBOARD_SERVICE);
                            if (cm != null) {
                                cm.setPrimaryClip(android.content.ClipData.newPlainText("hydra", link));
                                Toast.makeText(this, R.string.channel_address_copied, Toast.LENGTH_SHORT).show();
                                return true;
                            }
                        } catch (Throwable ignored) {}
                        return false;
                    });
                    appendAutoDeleteStatus(sub);
                    CharSequence subText = sub.getText();
                    sub.setVisibility(subText != null && subText.toString().trim().length() > 0
                            ? View.VISIBLE : View.GONE);
                }
                return;
            }
            // Личный чат: «в сети»/«отошёл» показываем только цветной точкой у имени,
            // а «Не в сети» не показываем вовсе — шапка остаётся чистой и компактной.
            String st = com.haligali.messenger.data.ChatStore.getStatus(peer);
            boolean online = com.haligali.messenger.data.ChatStore.STATUS_ONLINE.equals(st);
            boolean away = com.haligali.messenger.data.ChatStore.STATUS_AWAY.equals(st);
            applyHeaderPresence(online, away);
            if (sub != null) {
                sub.setTextColor(ContextCompat.getColor(this, R.color.chats_text_secondary));
                sub.setOnLongClickListener(null);
            }
            if (com.haligali.messenger.data.ChatStore.isTyping(peer)) {
                // Статус печати живёт в отдельной строке под именем внутри
                // капсулы: текст «печатает» + плавная волна точек (без мигания).
                if (sub != null) sub.setVisibility(View.GONE);
                startTypingIndicator();
                return;
            }
            // Подзаголовок остаётся только для реально полезных меток
            // (модератор, автоудаление); иначе он скрыт и пилюля с именем — в одну строку.
            // Custom XMPP presence status (e.g. «на связи») is shown under the
            // name like Telegram's "about"; moderator tag remains as fallback.
            String custom = com.haligali.messenger.data.ChatStore.getCustomStatus(peer);
            String label;
            if (custom != null && !custom.trim().isEmpty()) {
                label = custom.trim();
            } else {
                label = com.haligali.messenger.util.RoleStore.isModerator(this, peer)
                        ? getString(R.string.tag_moderator) : "";
            }
            if (sub != null) {
                sub.setText(label);
                appendAutoDeleteStatus(sub);
                CharSequence text = sub.getText();
                sub.setVisibility(text != null && text.toString().trim().length() > 0
                        ? View.VISIBLE : View.GONE);
            }
        }

        private void appendAutoDeleteStatus(TextView sub) {
            if (sub == null || peer == null) return;
            int seconds = com.haligali.messenger.util.ChannelSettings.autoDeleteSeconds(this, peer);
            if (seconds <= 0) return;
            int label = seconds <= 3600 ? R.string.channel_autodelete_hour
                    : seconds <= 86400 ? R.string.channel_autodelete_day : R.string.channel_autodelete_week;
            CharSequence current = sub.getText();
            String clean = current == null ? "" : current.toString();
            int[] timerLabels = {R.string.channel_autodelete_hour, R.string.channel_autodelete_day,
                    R.string.channel_autodelete_week};
            for (int timerLabel : timerLabels) {
                String suffix = getString(timerLabel);
                clean = clean.replace(" · " + suffix, "").replace(suffix, "").trim();
            }
            sub.setText(clean.isEmpty() ? getString(label) : clean + " · " + getString(label));
        }

        private void openKeyVerification() {
            if (peer == null) return;
            android.content.Intent i = new android.content.Intent(this, KeyVerificationActivity.class);
            i.putExtra(KeyVerificationActivity.EXTRA_JID, peer);
            i.putExtra(KeyVerificationActivity.EXTRA_TITLE, titleBase);
            startActivity(i);
        }

        /** Top strip shown in a direct chat when the peer's OMEMO key changed. */
        private void updateKeyChangeBanner() {
            if (keyChangeBanner == null || peer == null) return;
            boolean direct = !ChatStore.isChannel(peer)
                    && ChatStore.typeOf(peer) != com.haligali.messenger.model.ChatType.GROUP
                    && !com.haligali.messenger.util.Usernames.isBot(peer);
            if (!direct) { keyChangeBanner.setVisibility(View.GONE); return; }
            boolean changed = false;
            try {
                changed = com.haligali.messenger.util.OmemoTrustStore.hasChangedKey(this, peer);
            } catch (Throwable t) {
                // Fail visible: if we cannot tell whether the peer's key changed,
                // show the warning instead of reassuring the user for free.
                com.haligali.messenger.util.DiagLog.w("OMEMO",
                        "key-change check failed peer=" + peer + ": " + t);
                changed = true;
            }
            keyChangeBanner.setVisibility(changed ? View.VISIBLE : View.GONE);
        }

        private void openPeerProfile() {
            if (peer == null) return;
            // Rooms (channels AND groups) open their room screen, never the
            // human profile (friends/OMEMO/write/QR actions make no sense
            // for a MUC room and "write" only toasted "user not found").
            if (ChatStore.isChannel(peer)
                    || ChatStore.typeOf(peer) == com.haligali.messenger.model.ChatType.GROUP) {
                // Telegram flow: header tap opens the room profile; the profile's
                // gear leads to the management screen for owners/admins.
                openRoomProfile();
                return;
            }
            // Боты — в профиль бота, а не в обычный профиль пользователя.
            if (com.haligali.messenger.util.Usernames.isBot(peer)) {
                android.content.Intent i = new android.content.Intent(this, BotProfileActivity.class);
                i.putExtra(BotProfileActivity.EXTRA_JID, peer);
                i.putExtra(BotProfileActivity.EXTRA_NAME, com.haligali.messenger.util.Usernames.localpart(peer));
                i.putExtra(BotProfileActivity.EXTRA_DISPLAY_NAME, titleBase);
                startActivity(i);
                return;
            }
            android.content.Intent i = new android.content.Intent(this, ProfileActivity.class);
            i.putExtra(ProfileActivity.EXTRA_JID, peer);
            i.putExtra(ProfileActivity.EXTRA_TITLE, titleBase);
            startActivity(i);
        }

        // ---------------- room mini-apps ----------------

        /** Load mini-apps attached to this room; throttled unless force=true. */
        private void refreshRoomApps(boolean force) {
            if (peer == null || !(ChatStore.isChannel(peer)
                    || ChatStore.typeOf(peer) == com.haligali.messenger.model.ChatType.GROUP)) {
                updateRoomAppsButton();
                return;
            }
            long now = android.os.SystemClock.elapsedRealtime();
            if (!force && (roomAppsLoading || (roomAppsFetchedAt > 0L && now - roomAppsFetchedAt < 15000L))) {
                return;
            }
            roomAppsLoading = true;
            final String room = peer;
            new Thread(() -> {
                com.haligali.messenger.miniapp.CatalogApi.RoomApps res = null;
                try {
                    res = com.haligali.messenger.miniapp.CatalogApi.fetchRoomAppsSync(
                            getApplicationContext(), room);
                } catch (Throwable t) {
                    com.haligali.messenger.util.DiagLog.w("ROOM_APPS", "chat load failed: " + t);
                }
                final com.haligali.messenger.miniapp.CatalogApi.RoomApps loaded = res;
                runOnUiThread(() -> {
                    roomAppsLoading = false;
                    if (isFinishing() || isDestroyed()) return;
                    if (peer == null || !peer.equals(room)) return;
                    if (loaded != null) {
                        roomApps = new java.util.ArrayList<>(loaded.apps);
                        roomWidgets = new java.util.ArrayList<>(loaded.widgets);
                        roomAppsFetchedAt = android.os.SystemClock.elapsedRealtime();
                    }
                    updateRoomAppsButton();
                });
            }, "room-apps-chat").start();
        }

        private void updateRoomAppsButton() {
            View btn = findViewById(R.id.roomApps);
            if (btn == null) return;
            boolean room = false;
            try {
                room = peer != null && (ChatStore.isChannel(peer)
                        || ChatStore.typeOf(peer) == com.haligali.messenger.model.ChatType.GROUP);
            } catch (Throwable t) {
                com.haligali.messenger.util.DiagLog.w("ROOM_APPS", "room check failed: " + t);
            }
            boolean hasApps = roomApps != null && !roomApps.isEmpty();
            boolean hasWidgets = roomWidgets != null && !roomWidgets.isEmpty();
            boolean show = room && (hasApps || hasWidgets);
            btn.setVisibility(show ? View.VISIBLE : View.GONE);
            renderRoomDock();
        }

        /** Horizontal dock of attached apps/widgets above the composer. */
        private void renderRoomDock() {
            View bar = findViewById(R.id.roomAppsBar);
            android.widget.LinearLayout row = findViewById(R.id.roomAppsRow);
            if (bar == null || row == null) return;
            row.removeAllViews();
            boolean room = false;
            try {
                room = peer != null && (ChatStore.isChannel(peer)
                        || ChatStore.typeOf(peer) == com.haligali.messenger.model.ChatType.GROUP);
            } catch (Throwable ignored) {}
            java.util.List<com.haligali.messenger.miniapp.CatalogApi.CatalogItem> apps =
                    roomApps != null ? roomApps : java.util.Collections.emptyList();
            java.util.List<com.haligali.messenger.miniapp.CatalogApi.CatalogItem> widgets =
                    roomWidgets != null ? roomWidgets : java.util.Collections.emptyList();
            boolean show = room && (!apps.isEmpty() || !widgets.isEmpty());
            bar.setVisibility(show ? View.VISIBLE : View.GONE);
            if (!show) {
                refreshChatListBottomPadding();
                return;
            }
            for (com.haligali.messenger.miniapp.CatalogApi.CatalogItem item : apps) {
                if (item != null) row.addView(roomDockChip(item, false));
            }
            // Виджеты отключены в базовой версии: в доке комнаты только приложения.
            refreshChatListBottomPadding();
        }

        private android.widget.TextView roomDockChip(
                final com.haligali.messenger.miniapp.CatalogApi.CatalogItem item,
                boolean widget) {
            android.widget.TextView chip = new android.widget.TextView(this);
            String title = item.title == null || item.title.trim().isEmpty()
                    ? item.id : item.title.trim();
            chip.setText(title);
            chip.setTextColor(getColor(R.color.hg_primary_text));
            chip.setTextSize(13);
            chip.setSingleLine(true);
            chip.setEllipsize(android.text.TextUtils.TruncateAt.END);
            chip.setGravity(android.view.Gravity.CENTER_VERTICAL);
            chip.setBackgroundResource(R.drawable.bg_btn_secondary);
            chip.setPadding(dp(12), dp(8), dp(12), dp(8));
            chip.setCompoundDrawablesWithIntrinsicBounds(
                    widget ? R.drawable.ic_widget_on : R.drawable.ic_apps, 0, 0, 0);
            chip.setCompoundDrawablePadding(dp(6));
            androidx.core.widget.TextViewCompat.setCompoundDrawableTintList(chip,
                    android.content.res.ColorStateList.valueOf(getColor(R.color.hg_primary_text)));
            chip.setClickable(true);
            chip.setFocusable(true);
            android.widget.LinearLayout.LayoutParams lp =
                    new android.widget.LinearLayout.LayoutParams(
                            android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                            android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMarginEnd(dp(6));
            chip.setLayoutParams(lp);
            chip.setOnClickListener(v -> {
                try { openRoomItem(item); }
                catch (Throwable t) {
                    com.haligali.messenger.util.DiagLog.w("ROOM_APPS", "dock open failed: " + t);
                }
            });
            return chip;
        }

        /** Launch an attached mini-app or widget. */
        private void openRoomItem(com.haligali.messenger.miniapp.CatalogApi.CatalogItem item) {
            if (item == null) return;
            String title = item.title == null || item.title.trim().isEmpty()
                    ? item.id : item.title.trim();
            if ("widget".equalsIgnoreCase(item.type)) {
                com.haligali.messenger.miniapp.WidgetRegistry.openOrFallback(
                        this, item.id, title, item.openUrl, item.url);
            } else {
                com.haligali.messenger.miniapp.MiniAppRegistry.openCatalogItem(this, item);
            }
        }

        /** Full sheet with every attached mini-app and widget. */
        private void showRoomAppsSheet() {
            java.util.List<com.haligali.messenger.miniapp.CatalogApi.CatalogItem> apps =
                    roomApps != null ? roomApps : java.util.Collections.emptyList();
            java.util.List<com.haligali.messenger.miniapp.CatalogApi.CatalogItem> widgets =
                    roomWidgets != null ? roomWidgets : java.util.Collections.emptyList();
            if (apps.isEmpty() && widgets.isEmpty()) {
                refreshRoomApps(true);
                return;
            }
            final int pad = dp(12);
            android.widget.LinearLayout box = new android.widget.LinearLayout(this);
            box.setOrientation(android.widget.LinearLayout.VERTICAL);
            box.setPadding(pad, dp(4), pad, dp(4));
            addRoomSheetSection(box, getString(R.string.room_apps_title), apps, false);
            addRoomSheetSection(box, getString(R.string.room_widgets_title), widgets, true);
            android.widget.ScrollView scroll = new android.widget.ScrollView(this);
            scroll.addView(box);
            new androidx.appcompat.app.AlertDialog.Builder(this)
                    .setTitle(R.string.room_items_title)
                    .setView(scroll)
                    .setNegativeButton(android.R.string.cancel, null)
                    .show();
        }

        private void addRoomSheetSection(android.widget.LinearLayout box, String heading,
                java.util.List<com.haligali.messenger.miniapp.CatalogApi.CatalogItem> items,
                boolean widget) {
            if (items == null || items.isEmpty()) return;
            final int pad = dp(12);
            android.widget.TextView header = new android.widget.TextView(this);
            header.setText(heading);
            header.setTextColor(getColor(R.color.text_secondary));
            header.setTextSize(12);
            header.setPadding(dp(4), dp(8), dp(4), dp(4));
            box.addView(header);
            for (final com.haligali.messenger.miniapp.CatalogApi.CatalogItem item : items) {
                if (item == null) continue;
                android.widget.TextView btn = new android.widget.TextView(this);
                String title = item.title == null || item.title.trim().isEmpty()
                        ? item.id : item.title.trim();
                StringBuilder label = new StringBuilder(title);
                StringBuilder meta = new StringBuilder();
                if (item.ratingCount > 0 && item.ratingAvg > 0) {
                    meta.append(getString(R.string.bots_rating,
                            String.format(java.util.Locale.getDefault(), "%.1f", item.ratingAvg)));
                }
                if (item.installsCount > 0) {
                    if (meta.length() > 0) meta.append(" · ");
                    meta.append(getString(R.string.catalog_installs_short, item.installsCount));
                }
                if (meta.length() > 0) label.append("\n").append(meta);
                btn.setText(label);
                btn.setTextColor(getColor(R.color.hg_primary_text));
                btn.setTextSize(15);
                btn.setGravity(android.view.Gravity.CENTER_VERTICAL);
                btn.setPadding(dp(14), dp(10), dp(14), dp(10));
                btn.setBackgroundResource(R.drawable.bg_btn_secondary);
                btn.setClickable(true);
                btn.setFocusable(true);
                android.widget.LinearLayout.LayoutParams lp =
                        new android.widget.LinearLayout.LayoutParams(
                                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                                android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.setMargins(0, dp(3), 0, dp(3));
                btn.setLayoutParams(lp);
                btn.setOnClickListener(v -> {
                    try { openRoomItem(item); }
                    catch (Throwable t) {
                        com.haligali.messenger.util.DiagLog.w("ROOM_APPS", "open failed: " + t);
                    }
                });
                box.addView(btn);
            }
        }

        /** Opens the owner/member channel screen, optionally straight into "invite friends". */
        private void openChannelSettings(boolean invite) {
            android.content.Intent i = new android.content.Intent(this, ChannelSettingsActivity.class);
            i.putExtra(ChannelSettingsActivity.EXTRA_JID, peer);
            i.putExtra(ChannelSettingsActivity.EXTRA_TITLE, titleBase);
            i.putExtra(ChannelSettingsActivity.EXTRA_INVITE, invite);
            startActivity(i);
        }

        private void openRoomProfile() {
            if (peer == null) return;
            android.content.Intent i = new android.content.Intent(this, RoomProfileActivity.class);
            i.putExtra(RoomProfileActivity.EXTRA_JID, peer);
            i.putExtra(RoomProfileActivity.EXTRA_TITLE, titleBase);
            startActivity(i);
        }

        private void openRoomMembers() {
            if (peer == null) return;
            android.content.Intent i = new android.content.Intent(this, RoomMembersActivity.class);
            i.putExtra(RoomMembersActivity.EXTRA_ROOM, peer);
            startActivity(i);
        }

        /** Probe server-side discussion room when local comments setting is unknown. */
        private void maybeDiscoverComments() {
            if (peer == null || !com.haligali.messenger.data.ChatStore.isChannel(peer)) return;
            // Already known locally: nothing to discover.
            if (com.haligali.messenger.util.ChannelSettings.commentsEnabled(this, peer)
                    || com.haligali.messenger.util.ChannelSettings.commentsExplicitlyDisabled(this, peer)) return;
            // Open channel: comments may exist on the server even without a
            // local flag. Private (invite-only) channel: only members may see
            // comments, and they must have joined the room already.
            boolean openChannel = !com.haligali.messenger.util.ChannelSettings.inviteOnly(this, peer);
            if (!openChannel && !com.haligali.messenger.util.ChannelSettings.isMember(this, peer)) return;
            final String roomPeer = peer;
            new Thread(() -> {
                try {
                    com.haligali.messenger.XmppManager xm = com.haligali.messenger.XmppManager.get(ChatKitChatActivity.this);
                    boolean joined = xm.discoverDiscussionRoom(roomPeer);
                    if (!joined) {
                        // Retry once after a short delay: network may not be
                        // ready yet when the chat first opens.
                        java.lang.Thread.sleep(1500);
                        try {
                            xm = com.haligali.messenger.XmppManager.get(ChatKitChatActivity.this);
                            joined = xm.discoverDiscussionRoom(roomPeer);
                        } catch (Throwable t) {
                            com.haligali.messenger.util.DiagLog.w("COMMENT",
                                    "discussion room discover failed room=" + roomPeer + ": " + t);
                        }
                    }
                    if (!joined) return;
                    runOnUiThread(() -> {
                        if (isFinishing()) return;
                        refresh();
                        applyChannelPermissions();
                    });
                } catch (Throwable t) {
                    com.haligali.messenger.util.DiagLog.w("COMMENT",
                            "comment discovery task failed room=" + peer + ": " + t);
                }
            }, "comment-discover").start();
        }

        // ---------------- lifecycle / store ----------------
        /**
         * Channels are broadcast: subscribers get a read-only hint strip instead
         * of the composer, the owner and admins keep it. Fail-closed: the
         * composer appears only after an OWNER/ADMIN role is positively
         * resolved; banned (outcast) accounts get a "posting forbidden" hint
         * instead of the plain "admins only" one. Open groups are unaffected.
         * For non-members a "Join" button is shown instead of the composer.
         */
        private void applyChannelPermissions() {
            if (peer == null || !(com.haligali.messenger.data.ChatStore.isChannel(peer)
                    || com.haligali.messenger.data.ChatStore.typeOf(peer) == com.haligali.messenger.model.ChatType.GROUP)) return;
            // 10.1.3: RoomStatusStore должен быть инициализирован для проверки ban/deleted.
            com.haligali.messenger.data.RoomStatusStore.init(getApplicationContext());
            final View host = findViewById(R.id.composerHost);
            final View readOnly = findViewById(R.id.channelReadOnly);
            final View muteBar = findViewById(R.id.channelMuteBar);
            final View joinBar = findViewById(R.id.channelJoinBar);
            if (host == null) return;

            boolean openGroup = false;
            try {
                // Imported Telegram bridge rooms are always writable groups.
                openGroup = com.haligali.messenger.data.ChatStore.isBridgePeer(peer)
                        || (com.haligali.messenger.data.ChatStore.typeOf(peer)
                            == com.haligali.messenger.model.ChatType.GROUP
                            && !com.haligali.messenger.util.ChannelSettings.adminsOnly(this, peer));
            } catch (Throwable ignored) {}

            // Type may have been repaired (CHANNEL -> GROUP) after adapter creation.
            if (adapter != null) {
                adapter.setGroupMode(ChatStore.typeOf(peer)
                        == com.haligali.messenger.model.ChatType.GROUP);
            }
            // Don't flash the Join button; only show it when we positively know the user is not a member.
            if (joinBar != null) joinBar.setVisibility(View.GONE);

            // The user explicitly declined this invitation.
            boolean declined = false;
            try {
                declined = com.haligali.messenger.util.ChannelInviteStore.isDeclined(this, peer);
            } catch (Throwable ignored) {}
            if (declined) {
                host.setVisibility(View.GONE);
                if (muteBar != null) muteBar.setVisibility(View.GONE);
                boolean channelType = com.haligali.messenger.data.ChatStore.typeOf(peer)
                        == com.haligali.messenger.model.ChatType.CHANNEL;
                // Приватная комната — только по приглашению.
                boolean privateRoom = false;
                try { privateRoom = com.haligali.messenger.util.ChannelSettings.inviteOnly(this, peer); } catch (Throwable ignored) {}
                // Кнопка "Вступить" показывается для публичной группы/канала,
                // и для приватной комнаты, если пользователь зашёл по invite-ссылке.
                boolean showJoin = (!privateRoom) || (privateRoom && inviteLink);
                View inviteBlur = findViewById(R.id.inviteBlurOverlay);
                if (showJoin) {
                    // Размываем сообщения только в приватной комнате до вступления.
                    if (inviteBlur != null) inviteBlur.setVisibility(privateRoom ? View.VISIBLE : View.GONE);
                    if (readOnly != null) readOnly.setVisibility(View.GONE);
                    if (joinBar != null) {
                        joinBar.setVisibility(View.VISIBLE);
                        View jb = findViewById(R.id.joinChannelBtn);
                        if (jb instanceof TextView) {
                            ((TextView) jb).setText(channelType ? R.string.join_channel : R.string.join_group);
                        }
                    }
                } else {
                    // Приватная комната без invite-ссылки: только текст об отклонении.
                    if (inviteBlur != null) inviteBlur.setVisibility(View.GONE);
                    if (readOnly != null) {
                        if (readOnly instanceof TextView) {
                            ((TextView) readOnly).setTextSize(16f);
                            ((TextView) readOnly).setText(channelType
                                    ? R.string.declined_channel_read_only
                                    : R.string.declined_group_read_only);
                        }
                        readOnly.setVisibility(View.VISIBLE);
                    }
                }
                refreshChatListBottomPadding();
                return;
            }

            if (!openGroup) {
                host.setVisibility(View.GONE);
                if (muteBar != null) muteBar.setVisibility(View.GONE);
                if (readOnly != null) {
                    if (readOnly instanceof TextView) {
                        boolean channelType = ChatStore.typeOf(peer)
                                == com.haligali.messenger.model.ChatType.CHANNEL;
                        ((TextView) readOnly).setText(channelType
                                ? R.string.channel_read_only : R.string.group_admins_only_message);
                    }
                    readOnly.setVisibility(View.VISIBLE);
                }
            } else {
                host.setVisibility(View.VISIBLE);
                if (muteBar != null) muteBar.setVisibility(View.GONE);
                if (readOnly != null) readOnly.setVisibility(View.GONE);
            }

            final boolean groupOpen = openGroup;
            new Thread(() -> {
                boolean canPost = groupOpen;
                String role = "";
                boolean banned = false;
                boolean joined = false;
                boolean knownMember = false;
                try {
                    XmppManager xm = XmppManager.get(this);
                    joined = xm.isJoinedToRoom(peer);
                    // Rejoin silently only for known members (accepted invite / already joined before).
                    // Do NOT auto-join just because user opened a room preview.
                    boolean knownMemberLocal = xm.isRoomMember(peer);
                    boolean triedRejoin = false;
                    boolean deletedLocal = false;
                    try { deletedLocal = com.haligali.messenger.util.DeletedChatsStore.isDeleted(ChatKitChatActivity.this, peer); } catch (Throwable ignored) {}
                    // 10.1.2/10.1.3: не пытаемся rejoin в удалённую/забаненную комнату.
                    boolean bannedLocal = com.haligali.messenger.data.RoomStatusStore.isBanned(peer);
                    boolean deletedServer = com.haligali.messenger.data.RoomStatusStore.isDeleted(peer);
                    if (!joined && knownMemberLocal && !deletedLocal && !bannedLocal && !deletedServer) {
                        triedRejoin = true;
                        try {
                            xm.joinChannel(peer);
                        } catch (Throwable t) {
                            // A known member who cannot rejoin sees an empty,
                            // read-only room with no explanation.
                            com.haligali.messenger.util.DiagLog.w("JOIN",
                                    "rejoin failed room=" + peer + ": " + t);
                        }
                        joined = xm.isJoinedToRoom(peer);
                    }
                    role = xm.channelRole(peer);
                    banned = bannedLocal || xm.isBannedFromChannel(peer);
                    canPost = xm.canPublishInChannel(peer);
                    boolean selfOcc = xm.isSelfOccupant(peer);
                    boolean hasRole = "OWNER".equals(role) || "ADMIN".equals(role) || "SUBSCRIBER".equals(role);
                    // Local flag alone is not enough after a failed rejoin (stale leave state).
                    // Keep preview/read-only users on the Join bar instead of treating them as members.
                    knownMember = joined
                            || selfOcc
                            || hasRole
                            || (knownMemberLocal && !triedRejoin && !deletedLocal);
                } catch (Throwable ignored) {}
                final boolean post = canPost;
                final boolean isBanned = banned;
                final String resolvedRole = role == null ? "" : role;
                final boolean member = knownMember;
                final boolean joinedNow = joined;
                com.haligali.messenger.util.DiagLog.i("CHANNEL",
                        "permissions peer=" + peer + " type=" + ChatStore.typeOf(peer)
                                + " role=" + resolvedRole
                                + " canPost=" + post + " banned=" + isBanned
                                + " joined=" + joinedNow + " member=" + member);
                ui.post(() -> {
                    channelRole = resolvedRole;
                    updateRoomSecurityBanner();
                    // 10.1.3: явный индикатор "вы забанены" при открытии комнаты.
                    if (isBanned && !banNoticeShown) {
                        banNoticeShown = true;
                        if (!isFinishing() && !isDestroyed()) {
                            final androidx.appcompat.app.AlertDialog dlg = com.haligali.messenger.ui.modal.AppDialogs.builder(ChatKitChatActivity.this)
                                    .setMessage(R.string.room_banned_open_message)
                                    .setPositiveButton(android.R.string.ok, null)
                                    .create();
                            com.haligali.messenger.ui.modal.AppDialogs.showStyled(dlg);
                        }
                    }

                    // Not a confirmed member and not joined -> show Join button.
                    // (Only when we truly could not join / no affiliation was found.)
                    if (!member) {
                        host.setVisibility(View.GONE);
                        if (muteBar != null) muteBar.setVisibility(View.GONE);
                        if (readOnly != null) readOnly.setVisibility(View.GONE);
                        // Anti-flicker: once the Join button is shown, keep it visible
                        // until we positively confirm membership. Async permission
                        // re-checks must not hide/show it repeatedly.
                        if (!joinBarShown && joinBar != null) {
                            joinBar.setVisibility(View.VISIBLE);
                            joinBarShown = true;
                            boolean channelType = ChatStore.typeOf(peer)
                                    == com.haligali.messenger.model.ChatType.CHANNEL;
                            View jb = findViewById(R.id.joinChannelBtn);
                            if (jb instanceof TextView) {
                                ((TextView) jb).setText(channelType ? R.string.join_channel : R.string.join_group);
                            }
                        }
                        // Private (invite-only) room: dim messages until the user joins.
                        boolean privateRoom = false;
                        try { privateRoom = com.haligali.messenger.util.ChannelSettings.inviteOnly(this, peer); } catch (Throwable ignored) {}
                        View blur = findViewById(R.id.inviteBlurOverlay);
                        if (blur != null) blur.setVisibility(privateRoom ? View.VISIBLE : View.GONE);
                        refreshChatListBottomPadding();
                        return;
                    }

                    // Confirmed member: hide Join button for good.
                    joinBarShown = false;
                    if (joinBar != null) joinBar.setVisibility(View.GONE);

                    // Member but cannot post.
                    if (!post) {
                        host.setVisibility(View.GONE);
                        if (joinBar != null) joinBar.setVisibility(View.GONE);
                        boolean channelType = ChatStore.typeOf(peer)
                                == com.haligali.messenger.model.ChatType.CHANNEL;
                        // Show mute/unmute for channel subscribers (and for members in read-only channels).
                        // Banned users see reason text.
                        boolean subscriberBar = channelType && !isBanned;
                        // For admins-only groups, keep hint (no mute bar as primary control in groups).
                        if (!channelType) subscriberBar = false;
                        if (muteBar != null) muteBar.setVisibility(subscriberBar ? View.VISIBLE : View.GONE);
                        if (subscriberBar) updateChannelMuteButton();
                        // User is inside the room: clear any invite blur overlay.
                        View blur = findViewById(R.id.inviteBlurOverlay);
                        if (blur != null) blur.setVisibility(View.GONE);
                        if (readOnly != null) {
                            boolean showHint = !subscriberBar;
                            if (showHint && readOnly instanceof TextView) {
                                ((TextView) readOnly).setText(isBanned
                                        ? R.string.room_banned_open_message
                                        : (channelType ? R.string.channel_read_only
                                                : R.string.group_admins_only_message));
                            }
                            readOnly.setVisibility(showHint ? View.VISIBLE : View.GONE);
                        }
                    } else {
                        host.setVisibility(View.VISIBLE);
                        if (joinBar != null) joinBar.setVisibility(View.GONE);
                        if (muteBar != null) muteBar.setVisibility(View.GONE);
                        if (readOnly != null) readOnly.setVisibility(View.GONE);
                        // User is inside the room: clear any invite blur overlay.
                        View blur = findViewById(R.id.inviteBlurOverlay);
                        if (blur != null) blur.setVisibility(View.GONE);
                    }
                    refreshChatListBottomPadding();
                });
            }, "channel-permissions").start();
        }

        @Override protected void onNewIntent(Intent intent) {
            super.onNewIntent(intent);
            try {
                setIntent(intent);
                String np = intent == null ? null : intent.getStringExtra(EXTRA_PEER);
                if (np != null) np = XmppManager.get(this).normalizeJid(np);
                if (np == null || np.isEmpty()) return;
                if (peer != null && np.equalsIgnoreCase(peer)) {
                    String focus = intent.getStringExtra(EXTRA_FOCUS_ID);
                    if (focus != null && !focus.isEmpty()) jumpToMessage(focus);
                    else scrollToBottom();
                    return;
                }
                recreate();
            } catch (Throwable ignored) {}
        }

        @Override protected void onResume() {
            super.onResume();
            try {
            // Entering a chat must never pop the message menu by itself. For
            // the first 800ms any action-menu request is treated as a stray
            // touch from the previous screen and dropped.
            menuBlockUntilUptime = android.os.SystemClock.uptimeMillis() + 800;
            View wallpaperTarget = findViewById(R.id.chatRoot);
            View chatWallpaper = findViewById(R.id.chatWallpaper);
            com.haligali.messenger.util.WallpaperStore.apply(this, peer, wallpaperTarget,
                    (android.widget.ImageView) chatWallpaper);
            try { XmppManager.get(this).ensureConnected(); } catch (Throwable ignored) {}
            applyChannelPermissions();
            // Force on resume: owner may have just added/removed an app in settings.
            refreshRoomApps(true);
            updateRoomSecurityBanner();
            updateKeyChangeBanner();
            com.haligali.messenger.util.OmemoTrustStore.addListener(trustListener);
            bindEncryptionUi();
            bindHeaderStatus();
            com.haligali.messenger.miniapp.MiniAppHost.updateJumpBottom(this);
            // MAM is synced on login/reconnect; don't re-read the archive on every
            // onResume — that used to re-add old messages and bury new ones.
            // Capture the unread count BEFORE setActivePeer()/markRead() zero it:
            // the header "к первому непрочитанному" button and the "Unread
            // messages" divider both need the count from the moment of opening.
            // Only once per open: a later onResume (returning from a dialog or
            // another screen) must not overwrite it with the now-zero value.
            if (!pendingUnreadCaptured) {
                pendingUnread = ChatStore.unreadCount(peer);
                pendingUnreadCaptured = true;
            }
            ChatStore.setOwnLocal(xmpp.ownBareJid() != null ? xmpp.ownBareJid().split("@")[0] : null);
            ChatStore.setActivePeer(peer);
            // Self-heal divergence: chat list preview exists but the opened
            // thread is empty (load-time purges/cleared history vs persisted
            // preview, seen with @botfather where the server archive is full).
            // Rewind the MAM cursor once per open so history replays; cleared
            // chats stay cleared via ClearedStore filtering during replay.
            if (!archiveResyncTried) {
                // Heal once per open when the thread is empty (load-time
                // purges/cleared history vs persisted preview) OR its tail is
                // older than the global archive cursor: the global tail sync
                // only fetches the newest window, so recent messages from
                // this peer can be missing while older history is present.
                // The peer-scoped fetch is cheap, deduped on insert, and
                // cleared/deleted chats stay filtered during replay.
                try {
                    java.util.List<Msg> existing = ChatStore.messagesFor(peer);
                    long newest = existing.isEmpty() ? 0L
                            : existing.get(existing.size() - 1).timestamp;
                    long cursor = 0L;
                    try { cursor = xmpp.archiveCursor(); } catch (Throwable ignored) {}
                    if (existing.isEmpty()
                            || (cursor > 0L && newest > 0L && newest < cursor - 120000L)) {
                        archiveResyncTried = true;
                        xmpp.syncArchiveForChat(peer);
                    }
                } catch (Throwable ignored) {}
            }
            ChatStore.markRead(peer);
            com.haligali.messenger.util.Notifier.clear(this, peer);
            // Remove tombstones left from previous session / older than grace period.
            try { ChatStore.purgeTombstones(peer); } catch (Throwable ignored) {}
            try { ChatStore.purgeExpired(peer); } catch (Throwable ignored) {}
            xmpp.addListener(this);
            closeStoreObserver();
            storeObserver = com.haligali.messenger.data.ChatStoreFlows.observe(this::onStoreChanged);
            com.haligali.messenger.util.PinnedStore.addListener(pinnedStoreListener);
            // Stay joined to the MUC room so live messages arrive and outgoing
            // posts can be delivered (sendChannelMessage requires muc.isJoined()).
            if (ChatStore.isChannel(peer)
                    || ChatStore.typeOf(peer) == com.haligali.messenger.model.ChatType.GROUP) {
                // muc.join() is a blocking network round-trip: never on the
                // main thread in onResume (ANR / NetworkOnMainThreadException).
                final String roomPeer = peer;
                new Thread(() -> {
                    try {
                        // Only members stay joined; a previewing non-member gets
                        // the Join bar and must not silently join the room.
                        if (xmpp.isRoomMember(roomPeer)
                                && !com.haligali.messenger.util.DeletedChatsStore.isDeleted(ChatKitChatActivity.this, roomPeer)) {
                            xmpp.joinChannel(roomPeer);
                            ui.post(() -> { if (!isFinishing()) applyChannelPermissions(); });
                        }
                    } catch (Throwable t) {
                        com.haligali.messenger.util.DiagLog.w("MUC",
                                "rejoin from chat failed room=" + roomPeer + ": " + t);
                    }
                }, "muc-join-ui").start();
            }
            refresh();
            // Pull server pins on chat open (also re-applies anything missed
            // while offline); listener refreshes the strip when state changes.
            com.haligali.messenger.util.PinnedSync.syncAllAsync(this, null);
            maybeDiscoverComments();
            // Long-press in the fullscreen video viewer returns here with the menu.
            String[] pendingMenu = MessageAdapter.consumePendingMenu();
            if (pendingMenu != null && peer != null && peer.equalsIgnoreCase(pendingMenu[0])) {
                Msg pendingMsg = ChatStore.getMessage(peer, pendingMenu[1]);
                if (pendingMsg != null) ui.post(() -> showMessageActions(pendingMsg));
            }
            // Also purge after grace period while chat stays open.
            ui.postDelayed(() -> { try { ChatStore.purgeTombstones(peer); } catch (Throwable ignored) {} }, 2 * 60 * 1000L + 1000L);
            // Archive is already synced on connect/login. Re-reading it every time a
            // chat opens re-inserted/re-timed history and made the thread visibly
            // "re-sort" while it was open, so skip it here.
            // Mark last incoming as displayed when opening chat.
            new Thread(() -> {
                try {
                    // Email gateway peers are SMTP mailboxes: no XMPP read receipts.
                    // Sending displayed markers to them is converted by the gateway
                    // into outbound mail (open-chat must stay read-only).
                    if (XmppManager.isEmailPeer(peer)) return;
                    String last = com.haligali.messenger.data.ChatStore.lastIncomingMessageId(peer);
                    if (last != null) {
                        if (com.haligali.messenger.data.ChatStore.isBridgePeer(peer)) {
                            xmpp.sendBridgeReadReceipt(peer, last);
                        } else if (xmpp.isConferenceJid(peer)) {
                            // Group/channel: mark every post read in this room so
                            // the authors see green ticks, not just the last one.
                            java.util.List<Msg> all = com.haligali.messenger.data.ChatStore.messagesFor(peer);
                            int marked = 0;
                            for (int i = all.size() - 1; i >= 0 && marked < 20; i--) {
                                Msg mm = all.get(i);
                                if (mm == null || mm.outgoing || mm.id == null || mm.id.isEmpty()) continue;
                                xmpp.sendDisplayed(peer, mm.id);
                                marked++;
                            }
                        } else {
                            xmpp.sendDisplayed(peer, last);
                        }
                    }
                } catch (Throwable ignored) {}
            }, "displayed-on-open").start();
            } catch (Throwable t) {
                try { com.haligali.messenger.util.DiagLog.e("CHAT", "resume failed peer=" + peer + ": " + t, t); } catch (Throwable logErr) {}
            }
        }

        @Override protected void onPause() {
            super.onPause();
            com.haligali.messenger.util.OmemoTrustStore.removeListener(trustListener);
            // A pending "show menu on return" from the video viewer must live
            // for that return only, never leak into the next channel opening.
            try { MessageAdapter.clearPendingMenu(); } catch (Throwable ignored) {}
            // Keep whatever is typed in the composer as a draft for this chat.
            if (input != null) {
                com.haligali.messenger.util.DraftStore.save(this, peer, RichText.toHtml(input.getText()));
            }
            ChatStore.clearActivePeer(peer);
            xmpp.removeListener(this);
            closeStoreObserver();
            com.haligali.messenger.util.PinnedStore.removeListener(pinnedStoreListener);
            if (recording) cancelRecording();
        }

        @Override protected void onDestroy() {
            super.onDestroy();
            stopTypingIndicator();
            cleanupRecorder();
        }

        @Override
        public boolean dispatchTouchEvent(android.view.MotionEvent ev) {
            final View activePanel = (composePickerPanel != null
                    && composePickerPanel.getVisibility() == View.VISIBLE)
                    ? composePickerPanel
                    : (pickerPanel != null && pickerPanel.getVisibility() == View.VISIBLE
                            ? pickerPanel : null);
            if (!pickerOpen || activePanel == null) {
                return super.dispatchTouchEvent(ev);
            }
            final boolean isCompose = activePanel == composePickerPanel;
            switch (ev.getActionMasked()) {
                case android.view.MotionEvent.ACTION_DOWN: {
                    pickerDragging = false;
                    pickerDragStartX = ev.getRawX();
                    pickerDragStartY = ev.getRawY();
                    pickerDragStartTime = ev.getEventTime();
                    int[] lp = new int[2];
                    activePanel.getLocationInWindow(lp);
                    float x = ev.getRawX(), y = ev.getRawY();
                    boolean inside = x >= lp[0] && x <= lp[0] + activePanel.getWidth()
                            && y >= lp[1] && y <= lp[1] + activePanel.getHeight();
                    pickerDragOverGrid = false;
                    if (isCompose) {
                        // Compose: drag from the handle/search/tabs zone always,
                        // or from the grid only when it is scrolled to the top
                        // (same rule as Telegram's bottom sheet).
                        boolean topZone = inside && y <= lp[1] + dp(116);
                        pickerDragCandidate = inside && (topZone
                                || com.haligali.messenger.ui.stickers.ComposePickerBridge.isContentAtTop());
                    } else {
                        pickerDragCandidate = inside;
                        if (pickerDragCandidate && pickerGridView != null && pickerGridView.getVisibility() == View.VISIBLE) {
                            int[] gp = new int[2];
                            pickerGridView.getLocationInWindow(gp);
                            pickerDragOverGrid = x >= gp[0] && x <= gp[0] + pickerGridView.getWidth()
                                    && y >= gp[1] && y <= gp[1] + pickerGridView.getHeight();
                        }
                    }
                    break;
                }
                case android.view.MotionEvent.ACTION_MOVE: {
                    if (!pickerDragCandidate && !pickerDragging) break;
                    float dx = ev.getRawX() - pickerDragStartX;
                    float dy = ev.getRawY() - pickerDragStartY;
                    if (!pickerDragging) {
                        if (dy > dp(10) && dy > Math.abs(dx) * 1.2f) {
                            boolean gridBlocks = !isCompose && pickerDragOverGrid && pickerGridView != null
                                    && pickerGridView.canScrollVertically(-1);
                            if (!gridBlocks) {
                                pickerDragging = true;
                                activePanel.animate().cancel();
                                android.view.MotionEvent cancel = android.view.MotionEvent.obtain(ev);
                                cancel.setAction(android.view.MotionEvent.ACTION_CANCEL);
                                super.dispatchTouchEvent(cancel);
                                cancel.recycle();
                            }
                        }
                    }
                    if (pickerDragging) {
                        activePanel.setTranslationY(Math.max(0f, dy));
                        return true;
                    }
                    break;
                }
                case android.view.MotionEvent.ACTION_UP:
                case android.view.MotionEvent.ACTION_CANCEL: {
                    if (pickerDragging) {
                        pickerDragging = false;
                        pickerDragCandidate = false;
                        float ty = ev.getActionMasked() == android.view.MotionEvent.ACTION_UP
                                ? Math.max(0f, ev.getRawY() - pickerDragStartY)
                                : Math.max(0f, activePanel.getTranslationY());
                        long dur = Math.max(1L, ev.getEventTime() - pickerDragStartTime);
                        float threshold = Math.max(dp(80), activePanel.getHeight() * 0.25f);
                        boolean fling = ty > dp(28) && dur < 250;
                        if (ty > threshold || fling) {
                            hideEmojiPicker();
                        } else {
                            activePanel.animate().translationY(0f).setDuration(160)
                                    .setInterpolator(new android.view.animation.DecelerateInterpolator()).start();
                        }
                        return true;
                    }
                    pickerDragCandidate = false;
                    pickerDragOverGrid = false;
                    break;
                }
            }
            return super.dispatchTouchEvent(ev);
        }

        @Override
        public void onBackPressed() {
            if (findViewById(R.id.chatSearchOverlay) != null) {
                closeSearchOverlay();
                return;
            }
            if (pickerOpen) {
                hideEmojiPicker();
                return;
            }
            if (recording) {
                com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                    .setMessage(R.string.record_cancel_confirm)
                    .setPositiveButton(android.R.string.ok, (d, w) -> { cancelRecording(); super.onBackPressed(); })
                    .setNegativeButton(android.R.string.cancel, null)
                    .show();
                return;
            }
            super.onBackPressed();
        }

        private boolean isNearBottom() {
            if (list == null || adapter == null) return true;
            LinearLayoutManager lm = (LinearLayoutManager) list.getLayoutManager();
            if (lm == null) return true;
            int last = lm.findLastVisibleItemPosition();
            int total = adapter.getItemCount();
            return total == 0 || last >= total - 3;
        }

        /** True only when the very last message is fully visible: the auto-follow trigger. */
        private boolean isAtBottom(LinearLayoutManager lm) {
            if (lm == null) return true;
            int total = adapter.getItemCount();
            if (total == 0) return true;
            int last = lm.findLastVisibleItemPosition();
            if (last < total - 1) return false;
            View child = lm.findViewByPosition(last);
            if (child == null) return false;
            return child.getBottom() <= list.getHeight() - list.getPaddingBottom() + dp(4);
        }

        private void refresh() {
            if (list == null || adapter == null) return;
            try {
            refreshScheduledBar();
            List<Msg> msgs = ChatStore.messagesFor(peer);
            updateBotStartBar(msgs);
            // Self-heal unlock: the room type can be repaired (CHANNEL ->
            // GROUP) after this screen opened, while the composer was
            // already hidden by applyChannelPermissions. Re-resolve the
            // posting permission (throttled) instead of staying read-only
            // until the chat is reopened.
            try {
                if (ChatStore.typeOf(peer) == com.haligali.messenger.model.ChatType.GROUP
                        && !com.haligali.messenger.util.ChannelSettings.adminsOnly(this, peer)) {
                    View host = findViewById(R.id.composerHost);
                    long nowMs = System.currentTimeMillis();
                    if (host != null && host.getVisibility() != View.VISIBLE
                            && nowMs - lastPermsRetryMs > 3000L) {
                        lastPermsRetryMs = nowMs;
                        applyChannelPermissions();
                    }
                }
            } catch (Throwable ignored) {}
            // A store tick can be presence, typing, another chat or a like. Rebuilding
            // and re-scrolling on every tick made the chat look like it was constantly
            // "loading" or re-sorting, so compare a cheap fingerprint first.
            boolean channelComments = ChatStore.isChannel(peer)
                    && com.haligali.messenger.util.ChannelSettings.commentsEnabled(this, peer);
            StringBuilder fp = new StringBuilder(msgs.size() * 16 + 16);
            fp.append(channelComments ? 1 : 0).append('\n');
            final String pollVoter = xmpp != null ? xmpp.pollVoterKey(peer) : "";
            for (Msg m : msgs) {
                fp.append(m.id).append(':').append(m.status).append(':')
                        // A pure timestamp correction reorders the thread:
                        // without the stamp in the signature the UI kept the
                        // stale order until some unrelated change redrew it
                        // (history "appearing later" / jumping on scroll).
                        .append(m.timestamp).append(':')
                        .append(m.liked ? 1 : 0).append(':').append(m.uploadProgress).append(':')
                        .append(m.mediaLocalPath).append(':').append(m.imageUri).append(':')
                        // Reactions are part of the visible row: without them the
                        // signature stayed identical and refresh() returned early,
                        // so new reaction chips never appeared until a restart.
                        .append(m.reactionUsers).append(':').append(m.myReaction).append(':')
                        .append(m.repostUsers).append(':')
                        .append(channelComments ? ChatStore.commentCount(peer, m.id) : 0).append(':')
                        .append(m.text == null ? 0 : m.text.hashCode()).append(':')
                        // Edit/delete flags and album media change the row but
                        // were missing here, so refresh() early-returned and
                        // the change showed only after leaving and re-entering.
                        .append(m.edited ? 1 : 0).append(':').append(m.deletedForAll ? 1 : 0).append(':')
                        .append(m.uploading ? 1 : 0).append(':')
                        .append(m.mediaUrl == null ? 0 : m.mediaUrl.hashCode()).append(':')
                        .append(m.albumMediaUrls == null ? 0 : m.albumMediaUrls.hashCode()).append(':');
                // Votes live in PollStore, not on Msg: include them so casting
                // a vote is not skipped by the unchanged-thread early return.
                if (com.haligali.messenger.util.Poll.isPoll(m.text)) {
                    com.haligali.messenger.util.Poll.Data pd =
                            com.haligali.messenger.util.Poll.parse(m.text);
                    int optCount = m.pollOptions != null ? m.pollOptions.size()
                            : (pd != null && pd.options != null ? pd.options.size() : 0);
                    fp.append(java.util.Arrays.toString(
                                    com.haligali.messenger.util.PollStore.counts(m.id, optCount)))
                            .append(':')
                            .append(com.haligali.messenger.util.PollStore.voters(m.id))
                            .append(':')
                            .append(com.haligali.messenger.util.PollStore.votesOf(m.id, pollVoter));
                }
                fp.append('\n');
            }
            // Anchor for the "Unread messages" divider: first message below the
            // unread count captured at open. Part of the fingerprint so the divider
            // appears/disappears even when no message itself changed.
            int unreadIdx = pendingUnread > 0 && !msgs.isEmpty()
                    ? Math.max(0, msgs.size() - Math.min(pendingUnread, msgs.size())) : -1;
            String firstUnreadId = unreadIdx >= 0 && msgs.get(unreadIdx) != null
                    ? msgs.get(unreadIdx).id : null;
            fp.append("u=").append(firstUnreadId).append('\n');
            String signature = fp.toString();
            if (signature.equals(lastRenderedSignature) && adapter.getItemCount() == msgs.size()) {
                updateTypingTitle();
                updateJumpBottom();
                return;
            }
            lastRenderedSignature = signature;
            LinearLayoutManager lm = (list.getLayoutManager() instanceof LinearLayoutManager)
                    ? (LinearLayoutManager) list.getLayoutManager() : null;
            // Never fight the finger: while the user scrolls or a fling is settling, leave
            // the viewport alone and let the next idle refresh reconcile it.
            boolean userScrolling = list.getScrollState() != RecyclerView.SCROLL_STATE_IDLE;
            boolean followBottom = lm != null && isAtBottom(lm);
            String anchorId = null;
            int anchorTop = 0;
            if (!followBottom && lm != null) {
                int first = lm.findFirstVisibleItemPosition();
                if (first != RecyclerView.NO_POSITION) {
                    Msg anchor = adapter.getItem(first);
                    if (anchor != null && anchor.id != null && !anchor.id.isEmpty()) anchorId = anchor.id;
                    View child = lm.findViewByPosition(first);
                    if (child != null) anchorTop = child.getTop();
                }
            }
            adapter.setFirstUnreadId(firstUnreadId);
            adapter.setItems(msgs);
            // Auto-dismiss the divider if every unread message is already on
            // screen (bottom reached): nothing left to "catch up" on.
            if (pendingUnread > 0 && lm != null && isAtBottom(lm)) {
                pendingUnread = 0;
                adapter.setFirstUnreadId(null);
            }
            try {
                com.haligali.messenger.util.DiagLog.i("CHAT", "refresh peer=" + peer
                        + " msgs=" + msgs.size() + " adapter=" + adapter.getItemCount()
                        + " lm=" + (lm != null)
                        + " first=" + (msgs.isEmpty() ? "-" : String.valueOf(msgs.get(0).text == null ? 0 : msgs.get(0).text.length()))
                        + " last=" + (msgs.isEmpty() ? "-" : String.valueOf(msgs.get(msgs.size() - 1).text == null ? 0 : msgs.get(msgs.size() - 1).text.length())));
                if (adapter.getItemCount() == 0 && !msgs.isEmpty()) {
                    // Safety net: diff dispatch lost the insert — force full rebind.
                    adapter.notifyDataSetChanged();
                }
            } catch (Throwable ignored) {}
            final String newLastId = msgs.isEmpty() ? null : msgs.get(msgs.size() - 1).id;
            final boolean firstLoad = lastRenderedLastId == null && !msgs.isEmpty();
            final boolean appended = newLastId != null && !newLastId.equals(lastRenderedLastId);
            lastRenderedLastId = newLastId;
            if (lm != null && adapter.getItemCount() > 0 && !userScrolling) {
                final boolean toBottom = followBottom;
                final String anchor = anchorId;
                final int top = anchorTop;
                final LinearLayoutManager layout = lm;
                // Apply after layout: a changed pinned bar or re-grouped row changes heights,
                // and anchoring to the message id (not its index) keeps the same content
                // under the finger when old history is inserted above.
                list.post(() -> {
                    if (isFinishing() || list == null || adapter == null) return;
                    // A finger may have landed between build time and layout time.
                    if (list.getScrollState() != RecyclerView.SCROLL_STATE_IDLE) return;
                    if (toBottom) {
                        // Only follow when a message was actually added: re-scrolling on
                        // every edit/heartbeat is what made the screen jitter.
                        if (firstLoad || appended) {
                            list.scrollToPosition(adapter.getItemCount() - 1);
                            // A last bubble taller than the viewport (long bot
                            // HELP texts) anchors at its TOP on scrollToPosition,
                            // hiding everything after it below the fold. Nudge
                            // so its bottom edge is visible.
                            list.post(() -> {
                                try {
                                    View lastChild = layout.findViewByPosition(adapter.getItemCount() - 1);
                                    int bottomLimit = list.getHeight() - list.getPaddingBottom();
                                    if (lastChild != null && lastChild.getBottom() > bottomLimit) {
                                        list.scrollBy(0, lastChild.getBottom() - bottomLimit);
                                    }
                                } catch (Throwable ignored) {}
                            });
                        }
                    } else if (anchor != null) {
                        int idx = adapter.indexOfId(anchor);
                        if (idx >= 0) layout.scrollToPositionWithOffset(idx, top);
                    }
                });
            }
            updateTypingTitle();
            refreshPinnedBar();
            updateJumpBottom();
            } catch (Throwable t) {
                com.haligali.messenger.util.DiagLog.e("CHAT", "refresh failed peer=" + peer, t);
            }
        }

        /** Index of the first message that was unread when the chat was opened, -1 if none. */
        private int firstUnreadIndex() {
            if (pendingUnread <= 0) return -1;
            int total = adapter == null ? 0 : adapter.getItemCount();
            if (total <= 0) return -1;
            return Math.max(0, total - Math.min(pendingUnread, total));
        }

        private void toggleMute() {
            boolean muted = com.haligali.messenger.util.MuteStore.toggle(this, peer);
            updateMuteIcon();
            Toast.makeText(this, muted ? R.string.chat_muted : R.string.chat_unmuted, Toast.LENGTH_SHORT).show();
        }

        /** Telegram-style mute picker: 1h / 8h / 1d / 1w / 1m / forever. */
        private void showMuteOptions() {
            MuteDialog.show(this, peer, () -> {
                updateMuteIcon();
                bindHeaderStatus();
            });
        }

        /**
         * Lock in the chat header. A chat is encrypted by default; turning the lock
         * off is the unusual step, so it asks first and can be cancelled.
         */
        private void toggleChatEncryption() {
            // Encryption is always on; the header lock is informational only.
        }

        /** Store the new encryption state and tell the other side about it. */
        private void applyChatEncryption(boolean on) {
            if (peer == null) return;
            com.haligali.messenger.util.ChannelSettings.setChatEncryption(this, peer, on);
            updateEncryptionIcon();
            if (on) hideEncryptionBanner();
            final boolean state = on;
            new Thread(() -> {
                try {
                    xmpp.sendEncryptionState(peer, state);
                } catch (Throwable t) {
                    com.haligali.messenger.util.DiagLog.w("SEND",
                            "encryption state not delivered peer=" + peer + ": " + t);
                }
                if (state) {
                    try {
                        xmpp.announceKeyTo(peer);
                    } catch (Throwable t) {
                        com.haligali.messenger.util.DiagLog.w("KEY",
                                "key announce failed peer=" + peer + ": " + t);
                    }
                }
            }, "enc-state").start();
            Toast.makeText(this, on ? R.string.chat_encryption_on : R.string.chat_encryption_off,
                    Toast.LENGTH_SHORT).show();
        }

        private void updateEncryptionIcon() {
            // The header lock was removed in the floating-island redesign.
        }

        private void showEncryptionBanner() {
            if (encBanner == null || peer == null || ChatStore.isChannel(peer)) return;
            encBanner.setVisibility(View.VISIBLE);
        }

        private void hideEncryptionBanner() {
            if (encBanner != null) encBanner.setVisibility(View.GONE);
        }

        /** True for group chats and channels (both are conference rooms). */
        private boolean isRoomChat() {
            return peer != null && (ChatStore.isChannel(peer)
                    || ChatStore.typeOf(peer) == com.haligali.messenger.model.ChatType.GROUP);
        }

        /**
         * Top strip of a group or channel when OMEMO is off. Managers get a
         * one-tap switch; everyone else sees why the room is not protected.
         */
        private void updateRoomSecurityBanner() {
            // Defensive: a banner glitch must never crash the chat screen.
            try { updateRoomSecurityBannerInner(); } catch (Throwable ignored) {}
        }

        private void updateRoomSecurityBannerInner() {
            if (!isRoomChat()) {
                hideWarningOverlay();
                return;
            }
            boolean encrypted = false;
            try { encrypted = com.haligali.messenger.util.ChannelSettings.encrypted(this, peer); }
            catch (Throwable ignored) {}
            if (encrypted) {
                hideWarningOverlay();
                return;
            }
            // OMEMO warning overlay disabled per user request.
            hideWarningOverlay();
        }

        private void showWarningOverlay() {
            // Do not show overlay if the user dismissed it for this channel
            if (com.haligali.messenger.util.ChannelSettings.isWarningOverlayDismissed(getApplicationContext(), peer)) return;
            View warningOverlay = findViewById(R.id.warningOverlay);
            TextView warningText = findViewById(R.id.warningText);
            View warningBtn = findViewById(R.id.warningBtn);
            if (warningOverlay != null) warningOverlay.setVisibility(View.VISIBLE);
            if (warningText != null) warningText.setText(R.string.warning_overlay_text);
            // Only owners/admins may enable encryption: fail closed while the
            // role is still unknown, so plain members never see the button.
            boolean manager = "OWNER".equals(channelRole) || "ADMIN".equals(channelRole);
            if (warningBtn != null) warningBtn.setVisibility(manager ? View.VISIBLE : View.GONE);
        }

        private void hideWarningOverlay() {
            View warningOverlay = findViewById(R.id.warningOverlay);
            if (warningOverlay != null) warningOverlay.setVisibility(View.GONE);
        }

        /** Quick toggle in the room banner: prepare the room for OMEMO and turn it on. */
        private void onRoomOmemoQuickToggle() {
            if (peer == null || roomOmemoBusy) return;
            if (!"OWNER".equals(channelRole) && !"ADMIN".equals(channelRole)) return;
            roomOmemoBusy = true;
            updateRoomSecurityBanner();
            final String room = peer;
            final android.content.Context app = getApplicationContext();
            new Thread(() -> {
                boolean ready = false;
                try {
                    ready = XmppManager.get(app).prepareChannelForOmemo(room);
                    if (ready) {
                        com.haligali.messenger.util.ChannelSettings.setEncrypted(app, room, true);
                        com.haligali.messenger.util.ChannelSettings.setInviteOnly(app, room, true);
                        try { XmppManager.get(app).sendRoomEncryptionConfig(room, true); } catch (Throwable ignored) {}
                    }
                } catch (Throwable t) {
                    com.haligali.messenger.util.DiagLog.w("CHANNEL", "quick omemo failed: " + t);
                }
                final boolean ok = ready;
                ui.post(() -> {
                    if (isFinishing()) return;
                    roomOmemoBusy = false;
                    Toast.makeText(this, ok
                                    ? (ChatStore.typeOf(room) == com.haligali.messenger.model.ChatType.CHANNEL
                                            ? R.string.channel_encryption_enabled
                                            : R.string.group_encryption_enabled)
                                    : R.string.channel_encryption_unavailable,
                            ok ? Toast.LENGTH_SHORT : Toast.LENGTH_LONG).show();
                    updateRoomSecurityBanner();
                    bindHeaderStatus();
                });
            }, "room-omemo-quick").start();
        }

        /** Reflect the saved per-chat state when the chat screen opens. */
        private void bindEncryptionUi() {
            updateEncryptionIcon();
            if (peer == null || isRoomChat() || ChatStore.isChannel(peer)
                    || XmppManager.isConferenceJid(peer)) { hideEncryptionBanner(); return; }
            if (com.haligali.messenger.util.ChannelSettings.chatEncryption(this, peer)) {
                hideEncryptionBanner();
            } else {
                showEncryptionBanner();
            }
            // Reconcile with the other side: a missed control message no longer
            // leaves the two clients out of sync.
            final boolean state = com.haligali.messenger.util.ChannelSettings.chatEncryption(this, peer);
            new Thread(() -> {
                try {
                    xmpp.sendEncryptionState(peer, state);
                } catch (Throwable t) {
                    // The two clients keep disagreeing about the chat's mode.
                    com.haligali.messenger.util.DiagLog.w("ENC",
                            "encryption state not sent peer=" + peer + ": " + t);
                }
                // Start key exchange proactively so the very first message can be
                // encrypted instead of falling back to plain text.
                if (state) {
                    try {
                        xmpp.announceKeyTo(peer);
                    } catch (Throwable t) {
                        com.haligali.messenger.util.DiagLog.w("ENC",
                                "key announce failed peer=" + peer + ": " + t);
                    }
                }
            }, "enc-reconcile").start();
        }

        private void updateMuteIcon() {
            if (muteButton != null) {
                boolean muted = com.haligali.messenger.util.MuteStore.isMuted(this, peer);
                muteButton.setImageResource(muted ? R.drawable.ic_volume_off : R.drawable.ic_volume_on);
                muteButton.setContentDescription(getString(muted ? R.string.unmute_chat : R.string.mute_chat));
                muteButton.setImageTintList(android.content.res.ColorStateList.valueOf(
                        androidx.core.content.ContextCompat.getColor(this,
                                muted ? R.color.chats_accent : R.color.chats_text_primary)));
                muteButton.setAlpha(1f);
            }
            updateChannelMuteButton();
        }

        /**
         * Bottom bar of a channel subscriber: one search pill. The search runs
         * over this channel's posts only (see showSearchInChat).
         */
        private void updateChannelMuteButton() {
            // Channel mute control was removed per user request; keep the bar as
            // the subscriber's search entry point.
            android.view.View search = findViewById(R.id.channelSearchButton);
            if (search == null) return;
            search.setOnClickListener(v -> {
                com.haligali.messenger.util.UiHaptics.tap(v);
                showSearchInChat();
            });
        }

        private void onQuickLike(Msg msg, View anchor) {
            if (msg == null || msg.id == null) return;
            boolean liked = reactionManager.toggleLike(msg);
            if (liked) {
                String quick = com.haligali.messenger.util.ReactionPrefs.getQuickReaction(this);
                if (ReactionManager.REACTION_HEART.equals(quick)) showHeartBurst(anchor);
                try { com.haligali.messenger.util.UiHaptics.longPress(anchor != null ? anchor : list); } catch (Throwable ignored) {}
            }
        }

        /** A burst of hearts flying away from the liked message/photo. */
        private void showHeartBurst(View anchor) {
            try {
                android.view.View root = findViewById(android.R.id.content);
                if (!(root instanceof android.view.ViewGroup)) return;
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
                burst.setClickable(false);
                vg.addView(burst, new android.view.ViewGroup.LayoutParams(
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT));
            } catch (Throwable ignored) {}
        }

        /**
         * One three-dot menu for both chat types. The common actions always come in
         * the same order (search, notifications, then context actions, then danger),
         * and only the middle block depends on the chat type and the channel role.
         */
        private void openWallpaperSettings() {
            Intent i = new Intent(this, WallpaperSettingsActivity.class);
            i.putExtra(WallpaperSettingsActivity.EXTRA_PEER, peer);
            startActivity(i);
        }

        private void showChatMenu(View anchor) {
            java.util.List<ChatMenu.Item> items = new java.util.ArrayList<>();
            boolean channel = ChatStore.isChannel(peer)
                    || ChatStore.typeOf(peer) == com.haligali.messenger.model.ChatType.GROUP;
            boolean group = ChatStore.typeOf(peer) == com.haligali.messenger.model.ChatType.GROUP;
            boolean muted = com.haligali.messenger.util.MuteStore.isMuted(this, peer);
            int searchLabel = !channel ? R.string.menu_search
                    : (group ? R.string.menu_group_search : R.string.menu_channel_search);
            items.add(ChatMenu.Item.of(R.drawable.ic_search,
                    getString(searchLabel),
                    this::showSearchInChat));
            items.add(ChatMenu.Item.of(muted ? R.drawable.ic_volume_off : R.drawable.ic_volume_on,
                    getString(muted ? R.string.unmute_chat : R.string.mute_chat),
                    this::showMuteOptions));
            items.add(ChatMenu.Item.of(R.drawable.ic_settings,
                    getString(R.string.menu_wallpaper),
                    this::openWallpaperSettings));
            items.add(ChatMenu.Item.gap());
            if (channel) addChannelItems(items);
            else addDirectChatItems(items);
            ChatMenu.show(this, anchor, items);
        }

        /** Actions that only a direct chat has. */
        private void addDirectChatItems(java.util.List<ChatMenu.Item> items) {
            items.add(ChatMenu.Item.of(R.drawable.ic_history,
                    getString(R.string.channel_autodelete), this::showAutoDeleteDialog));
            items.add(ChatMenu.Item.of(R.drawable.ic_jump_first,
                    getString(R.string.menu_jump_first), this::jumpToFirstMessage));
            items.add(ChatMenu.Item.of(R.drawable.ic_history,
                    getString(R.string.menu_history), this::showChatHistory));
            items.add(ChatMenu.Item.of(R.drawable.ic_history,
                    getString(R.string.menu_clear_history_local), this::clearHistoryLocal));
            items.add(ChatMenu.Item.of(R.drawable.ic_history,
                    getString(R.string.menu_clear_history), this::confirmClearHistory));
            items.add(ChatMenu.Item.of(R.drawable.ic_shield,
                    getString(R.string.menu_verify_keys), this::openKeyVerification));
            items.add(ChatMenu.Item.of(R.drawable.ic_flag,
                    getString(R.string.msg_report), () -> showReportDialog(peer, "", "", "")));
            items.add(ChatMenu.Item.gap());
            items.add(ChatMenu.Item.danger(R.drawable.ic_trash,
                    getString(R.string.menu_delete_chat), this::confirmDeleteChat));
        }

        private void showAutoDeleteDialog() {
            final int[] values = {0, 3600, 86400, 604800};
            final String[] labels = {
                    getString(R.string.channel_autodelete_never),
                    getString(R.string.channel_autodelete_hour),
                    getString(R.string.channel_autodelete_day),
                    getString(R.string.channel_autodelete_week)
            };
            int checked = 0;
            int current = com.haligali.messenger.util.ChannelSettings.autoDeleteSeconds(this, peer);
            for (int i = 0; i < values.length; i++) if (values[i] == current) checked = i;
            final androidx.appcompat.app.AlertDialog dialog = com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                    .setTitle(ChatStore.typeOf(peer) == com.haligali.messenger.model.ChatType.GROUP
                            ? R.string.group_autodelete_label : R.string.channel_autodelete)
                    .setSingleChoiceItems(labels, checked, (d, which) -> {
                        com.haligali.messenger.util.ChannelSettings.setAutoDeleteSeconds(this, peer, values[which]);
                        bindHeaderStatus();
                        d.dismiss();
                    })
                    .setNegativeButton(android.R.string.cancel, null)
                    .create();
            com.haligali.messenger.ui.modal.AppDialogs.showStyled(dialog);
            android.view.Window window = dialog.getWindow();
            if (window != null) {
                int screenWidth = getResources().getDisplayMetrics().widthPixels;
                int maxWidth = com.haligali.messenger.ui.modal.ModalUi.dp(this, 320);
                int sideMargin = com.haligali.messenger.ui.modal.ModalUi.dp(this, 48);
                window.setLayout(Math.min(maxWidth, screenWidth - sideMargin),
                        android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
                android.view.WindowManager.LayoutParams params = window.getAttributes();
                params.dimAmount = 0.42f;
                window.setAttributes(params);
            }
        }

        /**
         * Actions of a channel, chosen by the role of this account: an owner or an
         * admin manages the channel, a plain member reports or leaves it.
         * Fail-closed: only a positively resolved OWNER/ADMIN sees the management
         * items. An unknown role (lookup failed / not answered yet) is treated
         * like a plain subscriber, so channel settings never appear for
         * non-admins. Posting is equally fail-closed for channels
         * (see canPublishInChannel): no composer until an OWNER/ADMIN role
         * is positively resolved.
         */
        private void addChannelItems(java.util.List<ChatMenu.Item> items) {
            boolean group = ChatStore.typeOf(peer) == com.haligali.messenger.model.ChatType.GROUP;
            items.add(ChatMenu.Item.of(R.drawable.ic_info,
                    getString(group ? R.string.group_info_menu : R.string.channel_info_menu),
                    this::openRoomProfile));
            items.add(ChatMenu.Item.of(R.drawable.ic_history,
                    getString(group ? R.string.group_autodelete_label : R.string.channel_autodelete),
                    this::showAutoDeleteDialog));
            // Members are readable in a group by every member, not only the owner.
            if (group) {
                items.add(ChatMenu.Item.of(R.drawable.ic_group,
                        getString(R.string.group_members_title),
                        this::openRoomMembers));
            }
            // Only the creator (owner) manages the room and appoints admins.
            boolean owner = "OWNER".equals(channelRole);
            com.haligali.messenger.util.DiagLog.i("MENU",
                    "channel menu peer=" + peer + " role=" + channelRole + " owner=" + owner);
            if (owner) {
                items.add(ChatMenu.Item.of(R.drawable.ic_settings, getString(ChatStore.typeOf(peer) == com.haligali.messenger.model.ChatType.GROUP ? R.string.group_settings_title : R.string.channel_settings),
                        () -> openChannelSettings(false)));
                items.add(ChatMenu.Item.of(R.drawable.ic_group, getString(ChatStore.typeOf(peer) == com.haligali.messenger.model.ChatType.GROUP ? R.string.group_invite_members : R.string.channel_invite_subscribers),
                        () -> openChannelSettings(true)));
                items.add(ChatMenu.Item.gap());
            }
            items.add(ChatMenu.Item.of(R.drawable.ic_jump_first,
                    getString(R.string.menu_channel_jump_first), this::jumpToFirstMessage));
            if (!owner) {
                items.add(ChatMenu.Item.of(R.drawable.ic_flag,
                        getString(R.string.menu_channel_report), this::showChannelReport));
            }
            items.add(ChatMenu.Item.gap());
            items.add(ChatMenu.Item.danger(R.drawable.ic_logout,
                    getString(group ? R.string.menu_group_leave : R.string.menu_channel_leave),
                    this::confirmLeaveChannel));
        }

        /** Channel complaint reasons; the report itself goes to the owners, not to the room. */
        private void showChannelReport() {
            final int[] reasons = {
                    R.string.channel_report_spam, R.string.channel_report_abuse,
                    R.string.channel_report_scam, R.string.channel_report_other
            };
            View menu = getLayoutInflater().inflate(R.layout.dialog_list_menu, null, false);
            final android.widget.PopupWindow popup = new android.widget.PopupWindow(menu,
                    menuWidth(), android.view.ViewGroup.LayoutParams.WRAP_CONTENT, true);
            popup.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
            popup.setOutsideTouchable(false);
            popup.setElevation(dp(8));
            PopupKit.close(menu, popup::dismiss);
            TextView title = menu.findViewById(R.id.menuTitle);
            if (title != null) title.setText(R.string.channel_report_title);
            android.widget.LinearLayout items = menu.findViewById(R.id.menuItems);
            if (items != null) {
                items.removeAllViews();
                for (final int reason : reasons) {
                    items.addView(menuRow(0, reason, false, v -> {
                        popup.dismiss();
                        sendChannelReport(getString(reason));
                    }));
                }
            }
            popup.showAtLocation(list != null ? list : menu,
                    android.view.Gravity.TOP | android.view.Gravity.END, dp(8), dp(56));
        }

        private void showReportDialog(Msg msg) {
            if (msg == null) return;
            showReportDialog(msg.peer, XmppManager.isConferenceJid(msg.peer) ? msg.peer : "",
                    msg.id == null ? "" : msg.id, "");
        }

        private void showReportDialog(final String targetJid, final String roomJid,
                                      final String messageId, final String preview) {
            final String[] keys = {"spam", "abuse", "violence", "adult", "fraud", "other"};
            String[] reasons = getResources().getStringArray(R.array.report_reasons);
            android.widget.LinearLayout box = new android.widget.LinearLayout(this);
            box.setOrientation(android.widget.LinearLayout.VERTICAL);
            int pad = (int) (16 * getResources().getDisplayMetrics().density);
            box.setPadding(pad, pad / 2, pad, 0);
            android.widget.TextView note = new android.widget.TextView(this);
            note.setText(R.string.report_note);
            note.setTextSize(13);
            box.addView(note);
            final android.widget.RadioGroup group = new android.widget.RadioGroup(this);
            for (int i = 0; i < reasons.length; i++) {
                android.widget.RadioButton rb = new android.widget.RadioButton(this);
                rb.setId(View.generateViewId());
                rb.setText(reasons[i]);
                rb.setTag(keys[i]);
                if (i == 0) rb.setChecked(true);
                group.addView(rb);
            }
            box.addView(group);
            final android.widget.EditText comment = new android.widget.EditText(this);
            comment.setHint(R.string.report_comment_hint);
            box.addView(comment);
            com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                    .setTitle(R.string.msg_report)
                    .setView(box)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(R.string.report_send, (d, w) -> {
                        android.widget.RadioButton checked = null;
                        int cid = group.getCheckedRadioButtonId();
                        if (cid != View.NO_ID) checked = group.findViewById(cid);
                        String reason = checked != null && checked.getTag() != null
                                ? String.valueOf(checked.getTag()) : "other";
                        String cmt = comment.getText() == null ? "" : comment.getText().toString().trim();
                        if (messageId != null && !messageId.isEmpty()) {
                            // Rebuild the reported message snapshot for preview text.
                            Msg found = null;
                            try { found = ChatStore.getMessage(targetJid, messageId); } catch (Throwable ignored) {}
                            if (found != null) xmpp.reportMessage(found, reason, cmt);
                            else xmpp.reportTarget(targetJid, roomJid == null ? "" : roomJid, reason, cmt);
                        } else {
                            xmpp.reportTarget(targetJid, roomJid == null ? "" : roomJid, reason, cmt);
                        }
                        Toast.makeText(this, R.string.report_sent, Toast.LENGTH_SHORT).show();
                    })
                    .show();
        }

        private void sendChannelReport(final String reason) {
            new Thread(() -> {
                boolean ok = false;
                try { ok = xmpp.reportChannel(peer, reason); } catch (Throwable ignored) {}
                boolean botOk = false;
                try {
                    String key = reason != null && reason.contains("Спам") ? "spam"
                            : reason != null && reason.contains("Оскорб") ? "abuse"
                            : reason != null && reason.contains("Мошен") ? "fraud" : "other";
                    // BotFather path: stored + owners notified by the bot
                    // even when the direct owner list was not visible.
                    botOk = xmpp.reportTarget(peer, peer, key, "");
                } catch (Throwable ignored) {}
                final boolean sent = ok || botOk;
                runOnUiThread(() -> Toast.makeText(this,
                        sent ? R.string.channel_report_sent : R.string.channel_report_failed,
                        Toast.LENGTH_SHORT).show());
            }, "channel-report").start();
        }

        private void confirmLeaveChannel() {
            showConfirm(R.string.menu_channel_leave, R.string.channel_leave_confirm,
                    R.string.menu_channel_leave, () -> new Thread(() -> {
                        boolean ok = false;
                        try { ok = xmpp.leaveChannel(peer); } catch (Throwable ignored) {}
                        final boolean left = ok;
                        runOnUiThread(() -> {
                            if (!left) {
                                Toast.makeText(this, R.string.channel_leave_failed, Toast.LENGTH_SHORT).show();
                                return;
                            }
                            ChatStore.deleteConversation(peer);
                            Toast.makeText(this, R.string.channel_left, Toast.LENGTH_SHORT).show();
                            finish();
                        });
                    }, "channel-leave").start());
        }

        /** One icon + label row of the chat menu. */
        private android.view.View menuRow(int iconRes, int labelRes, boolean danger,
                                          android.view.View.OnClickListener l) {
            android.view.View row = getLayoutInflater().inflate(R.layout.menu_row, null, false);
            ImageView icon = row.findViewById(R.id.menuRowIcon);
            if (iconRes != 0) icon.setImageResource(iconRes);
            TextView label = row.findViewById(R.id.menuRowText);
            label.setText(labelRes);
            if (danger) {
                int red = ContextCompat.getColor(this, R.color.hg_danger);
                label.setTextColor(red);
                icon.setColorFilter(red);
            }
            row.setOnClickListener(l);
            return row;
        }

        private android.view.View menuSection(int titleRes) {
            android.view.View v = getLayoutInflater().inflate(R.layout.menu_section, null, false);
            if (v instanceof TextView) ((TextView) v).setText(titleRes);
            return v;
        }

        private void closeSearchOverlay() {
            View chatRoot = findViewById(R.id.chatRoot);
            if (!(chatRoot instanceof ViewGroup)) return;
            View overlay = chatRoot.findViewById(R.id.chatSearchOverlay);
            if (overlay == null) return;
            View field = overlay.findViewById(R.id.searchField);
            try {
                android.view.inputmethod.InputMethodManager imm =
                        (android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
                if (imm != null && field != null) {
                    imm.hideSoftInputFromWindow(field.getWindowToken(), 0);
                }
            } catch (Throwable ignored) {}
            ((ViewGroup) chatRoot).removeView(overlay);
        }

        /** One search result: snippet plus sender/time line. */
        private View searchResultRow(Msg m, View.OnClickListener l) {
            android.widget.LinearLayout row = new android.widget.LinearLayout(this);
            row.setOrientation(android.widget.LinearLayout.VERTICAL);
            row.setPadding(dp(12), dp(10), dp(12), dp(10));
            row.setBackgroundResource(R.drawable.tab_ripple);
            row.setClickable(true);
            row.setFocusable(true);
            row.setLayoutParams(new android.view.ViewGroup.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT));

            TextView text = new TextView(this);
            String preview = msgPreview(m);
            text.setText(preview == null ? "" : preview);
            text.setTextSize(15f);
            text.setTextColor(ContextCompat.getColor(this, R.color.text_primary));
            text.setMaxLines(3);
            text.setEllipsize(android.text.TextUtils.TruncateAt.END);
            row.addView(text);

            String who = m.outgoing ? getString(R.string.search_author_me)
                    : (m.author != null && !m.author.trim().isEmpty()
                            ? XmppManager.displayName(m.author.trim()) : "");
            if (who == null) who = "";
            String when = new java.text.SimpleDateFormat("dd.MM.yyyy · HH:mm",
                    Locale.getDefault()).format(new java.util.Date(m.timestamp));
            String sub = who.isEmpty() ? when : (who + " · " + when);
            TextView meta = new TextView(this);
            meta.setText(sub);
            meta.setTextSize(12f);
            meta.setTextColor(ContextCompat.getColor(this, R.color.text_secondary));
            meta.setPadding(0, dp(3), 0, 0);
            meta.setSingleLine(true);
            meta.setEllipsize(android.text.TextUtils.TruncateAt.END);
            row.addView(meta);

            row.setOnClickListener(l);
            return row;
        }

        private void showSearchInChat() {
            if (peer == null) return;
            final java.util.List<Msg> msgs = ChatStore.messagesFor(peer);
            final ViewGroup chatRoot = findViewById(R.id.chatRoot);
            if (chatRoot == null) return;
            View stale = chatRoot.findViewById(R.id.chatSearchOverlay);
            if (stale != null) chatRoot.removeView(stale);
            final View overlay = getLayoutInflater().inflate(R.layout.overlay_chat_search, chatRoot, false);
            chatRoot.addView(overlay, new android.widget.FrameLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT));
            androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(overlay, (v, insets) -> {
                androidx.core.graphics.Insets safe = insets.getInsets(
                        androidx.core.view.WindowInsetsCompat.Type.statusBars()
                                | androidx.core.view.WindowInsetsCompat.Type.displayCutout());
                androidx.core.graphics.Insets nav = insets.getInsets(
                        androidx.core.view.WindowInsetsCompat.Type.navigationBars());
                androidx.core.graphics.Insets ime = insets.getInsets(
                        androidx.core.view.WindowInsetsCompat.Type.ime());
                v.setPadding(0, safe.top + dp(4), 0, Math.max(nav.bottom, ime.bottom));
                return insets;
            });
            androidx.core.view.ViewCompat.requestApplyInsets(overlay);

            final EditText field = overlay.findViewById(R.id.searchField);
            final View clear = overlay.findViewById(R.id.searchClear);
            final View back = overlay.findViewById(R.id.searchBack);
            final android.widget.LinearLayout fRow = overlay.findViewById(R.id.searchFilterRow);
            final android.widget.LinearLayout dRow = overlay.findViewById(R.id.searchDateRow);
            final android.widget.LinearLayout results = overlay.findViewById(R.id.searchResults);
            final android.widget.ScrollView resultsScroll = overlay.findViewById(R.id.searchResultsScroll);
            final TextView meta = overlay.findViewById(R.id.searchMeta);
            if (field == null || fRow == null || dRow == null || results == null) {
                chatRoot.removeView(overlay);
                return;
            }
            if (back != null) back.setOnClickListener(v -> closeSearchOverlay());
            if (clear != null) clear.setOnClickListener(v -> { field.setText(""); field.requestFocus(); });
            field.setHint(ChatStore.isChannel(peer)
                    ? R.string.menu_channel_search : R.string.search_in_chat_hint);

            // Content filters: all, text only, photos, other files, links.
            final String[] filter = {"all"};
            final String[] fKeys = {"all", "text", "photo", "file", "link"};
            final int[] fLabels = {R.string.search_filter_all, R.string.search_filter_text,
                    R.string.search_filter_photo, R.string.search_filter_files, R.string.search_filter_links};
            final TextView[] fChips = new TextView[fKeys.length];
            // Date chips: any date, today, last 7 days, last 30 days.
            final String[] dateKey = {"any"};
            final String[] dKeys = {"any", "today", "7", "30"};
            final int[] dLabels = {R.string.search_date_any, R.string.search_date_today,
                    R.string.search_date_week, R.string.search_date_month};
            final TextView[] dChips = new TextView[dKeys.length];
            // Author chip: any author, you, or one of the senders in this chat.
            final String[] authorKey = {""};
            final java.util.LinkedHashMap<String, String> authors = new java.util.LinkedHashMap<>();
            for (Msg m : msgs) {
                if (m == null || m.deletedForAll) continue;
                String key = m.outgoing ? "me"
                        : (m.author != null && !m.author.trim().isEmpty() ? m.author.trim() : peer);
                if (!authors.containsKey(key)) {
                    authors.put(key, "me".equals(key) ? getString(R.string.search_author_me) : key);
                }
            }
            final TextView authorChip = new TextView(this);
            authorChip.setTextSize(12f);
            authorChip.setPadding(dp(12), dp(6), dp(12), dp(6));

            final Runnable render = () -> {
                results.removeAllViews();
                for (int k = 0; k < fKeys.length; k++) {
                    TextView tv = fChips[k];
                    if (tv == null) continue;
                    boolean sel = fKeys[k].equals(filter[0]);
                    tv.setTextColor(ContextCompat.getColor(ChatKitChatActivity.this,
                            sel ? R.color.hg_on_primary : R.color.hg_primary_text));
                    android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
                    bg.setCornerRadius(dp(14));
                    bg.setColor(ContextCompat.getColor(ChatKitChatActivity.this,
                            sel ? R.color.hg_primary : R.color.hg_surface_2));
                    tv.setBackground(bg);
                }
                boolean authorOn = !authorKey[0].isEmpty();
                authorChip.setText(authorOn ? authors.get(authorKey[0]) : getString(R.string.search_author_any));
                authorChip.setTextColor(ContextCompat.getColor(ChatKitChatActivity.this,
                        authorOn ? R.color.hg_on_primary : R.color.hg_primary_text));
                {
                    android.graphics.drawable.GradientDrawable abg = new android.graphics.drawable.GradientDrawable();
                    abg.setCornerRadius(dp(14));
                    abg.setColor(ContextCompat.getColor(ChatKitChatActivity.this,
                            authorOn ? R.color.hg_primary : R.color.hg_surface_2));
                    authorChip.setBackground(abg);
                }
                for (int k = 0; k < dKeys.length; k++) {
                    TextView tv = dChips[k];
                    if (tv == null) continue;
                    boolean sel = dKeys[k].equals(dateKey[0]);
                    tv.setTextColor(ContextCompat.getColor(ChatKitChatActivity.this,
                            sel ? R.color.hg_on_primary : R.color.hg_primary_text));
                    android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
                    bg.setCornerRadius(dp(14));
                    bg.setColor(ContextCompat.getColor(ChatKitChatActivity.this,
                            sel ? R.color.hg_primary : R.color.hg_surface_2));
                    tv.setBackground(bg);
                }
                String q = field.getText() == null ? ""
                        : field.getText().toString().trim().toLowerCase(Locale.getDefault());
                if (clear != null) clear.setVisibility(q.isEmpty() ? View.GONE : View.VISIBLE);
                boolean idle = q.isEmpty() && "all".equals(filter[0])
                        && "any".equals(dateKey[0]) && authorKey[0].isEmpty();
                if (meta != null) meta.setVisibility(View.GONE);
                if (idle) {
                    TextView hint = new TextView(ChatKitChatActivity.this);
                    hint.setText(R.string.search_start_hint);
                    hint.setTextSize(14f);
                    hint.setTextColor(ContextCompat.getColor(ChatKitChatActivity.this, R.color.text_secondary));
                    hint.setGravity(android.view.Gravity.CENTER_HORIZONTAL);
                    hint.setPadding(dp(16), dp(56), dp(16), dp(16));
                    hint.setLayoutParams(new android.view.ViewGroup.LayoutParams(
                            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                            android.view.ViewGroup.LayoutParams.WRAP_CONTENT));
                    results.addView(hint);
                    if (resultsScroll != null) resultsScroll.scrollTo(0, 0);
                    return;
                }
                int shown = 0;
                for (int i = msgs.size() - 1; i >= 0 && shown < 40; i--) {
                    final Msg m = msgs.get(i);
                    if (m == null || m.deletedForAll) continue;
                    if (!matchesSearchFilter(m, q, filter[0])) continue;
                    if (!matchesSearchDate(m, dateKey[0])) continue;
                    if (!authorKey[0].isEmpty()) {
                        String mk = m.outgoing ? "me"
                                : (m.author != null && !m.author.trim().isEmpty() ? m.author.trim() : peer);
                        if (!authorKey[0].equals(mk)) continue;
                    }
                    shown++;
                    results.addView(searchResultRow(m, v -> {
                        closeSearchOverlay();
                        jumpToMessage(m.id);
                    }));
                }
                if (shown == 0) {
                    TextView none = new TextView(ChatKitChatActivity.this);
                    none.setText(R.string.search_no_results);
                    none.setTextSize(14f);
                    none.setTextColor(ContextCompat.getColor(ChatKitChatActivity.this, R.color.text_secondary));
                    none.setGravity(android.view.Gravity.CENTER_HORIZONTAL);
                    none.setPadding(dp(16), dp(48), dp(16), dp(16));
                    none.setLayoutParams(new android.view.ViewGroup.LayoutParams(
                            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                            android.view.ViewGroup.LayoutParams.WRAP_CONTENT));
                    results.addView(none);
                } else if (meta != null) {
                    meta.setText(getString(R.string.search_results_count, shown));
                    meta.setVisibility(View.VISIBLE);
                }
                if (resultsScroll != null) resultsScroll.scrollTo(0, 0);
            };

            for (int k = 0; k < fKeys.length; k++) {
                final String key = fKeys[k];
                TextView tv = new TextView(this);
                tv.setText(fLabels[k]);
                tv.setTextSize(12f);
                tv.setPadding(dp(12), dp(6), dp(12), dp(6));
                android.widget.LinearLayout.LayoutParams clp = new android.widget.LinearLayout.LayoutParams(
                        android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                        android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
                clp.setMarginEnd(dp(6));
                tv.setLayoutParams(clp);
                tv.setOnClickListener(v -> { filter[0] = key; render.run(); });
                fChips[k] = tv;
                fRow.addView(tv);
            }
            for (int k = 0; k < dKeys.length; k++) {
                final String key = dKeys[k];
                TextView tv = new TextView(this);
                tv.setText(dLabels[k]);
                tv.setTextSize(12f);
                tv.setPadding(dp(12), dp(6), dp(12), dp(6));
                android.widget.LinearLayout.LayoutParams clp = new android.widget.LinearLayout.LayoutParams(
                        android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                        android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
                clp.setMarginEnd(dp(6));
                tv.setLayoutParams(clp);
                tv.setOnClickListener(v -> { dateKey[0] = key; render.run(); });
                dChips[k] = tv;
                dRow.addView(tv);
            }
            android.widget.LinearLayout.LayoutParams alp = new android.widget.LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
            alp.setMarginStart(dp(2));
            alp.setMarginEnd(dp(6));
            authorChip.setLayoutParams(alp);
            authorChip.setOnClickListener(v -> {
                java.util.List<String> labels = new java.util.ArrayList<>();
                final java.util.List<String> keys = new java.util.ArrayList<>();
                labels.add(getString(R.string.search_author_any));
                keys.add("");
                for (java.util.Map.Entry<String, String> e : authors.entrySet()) {
                    labels.add(e.getValue());
                    keys.add(e.getKey());
                }
                com.haligali.messenger.ui.modal.ModalUi.showListPicker(ChatKitChatActivity.this,
                        overlay, getString(R.string.search_author_any), labels, which -> {
                            authorKey[0] = which >= 0 && which < keys.size() ? keys.get(which) : "";
                            render.run();
                        });
            });
            dRow.addView(authorChip);
            field.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                @Override public void afterTextChanged(Editable s) {}
                @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                    render.run();
                }
            });
            render.run();
            field.requestFocus();
            field.post(() -> {
                try {
                    android.view.inputmethod.InputMethodManager imm =
                            (android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
                    if (imm != null) {
                        imm.showSoftInput(field, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT);
                    }
                } catch (Throwable ignored) {}
            });
        }

        /** True when a message falls inside the chosen date window. */
        private boolean matchesSearchDate(Msg m, String dateKey) {
            if (dateKey == null || "any".equals(dateKey)) return true;
            java.util.Calendar from = java.util.Calendar.getInstance();
            if ("today".equals(dateKey)) {
                from.set(java.util.Calendar.HOUR_OF_DAY, 0);
                from.set(java.util.Calendar.MINUTE, 0);
                from.set(java.util.Calendar.SECOND, 0);
                from.set(java.util.Calendar.MILLISECOND, 0);
            } else {
                int days = "7".equals(dateKey) ? 7 : 30;
                from.add(java.util.Calendar.DAY_OF_YEAR, -days);
            }
            return m.timestamp >= from.getTimeInMillis();
        }

        /** True when a message fits the chosen in-chat search filter and query. */
        private boolean matchesSearchFilter(Msg m, String q, String filter) {
            String plain = m.text == null ? "" : RichText.toPlain(m.text);
            String lower = plain.toLowerCase(Locale.getDefault());
            String kind = m.mediaKind == null ? "" : m.mediaKind;
            String mime = m.mime == null ? "" : m.mime.toLowerCase(Locale.getDefault());
            boolean image = "image".equals(kind) || mime.startsWith("image/");
            boolean file = m.hasMedia() && !image;
            boolean link = lower.contains("http://") || lower.contains("https://");
            if ("photo".equals(filter)) {
                if (!image) return false;
            } else if ("file".equals(filter)) {
                if (!file) return false;
            } else if ("link".equals(filter)) {
                if (!link) return false;
            } else if ("text".equals(filter)) {
                if (m.hasMedia() || plain.isEmpty()) return false;
            }
            if (q.isEmpty()) return true;
            if (lower.contains(q)) return true;
            String name = m.fileName == null ? "" : m.fileName.toLowerCase(Locale.getDefault());
            if (name.contains(q)) return true;
            String preview = msgPreview(m);
            return preview != null && preview.toLowerCase(Locale.getDefault()).contains(q);
        }

        /** Strip above the chat with messages waiting to be sent later. */
        private void refreshScheduledBar() {
            View bar = findViewById(R.id.scheduledBar);
            android.widget.LinearLayout cards = findViewById(R.id.scheduledCards);
            if (bar == null || cards == null) return;
            java.util.List<com.haligali.messenger.util.ScheduledStore.Item> items =
                    com.haligali.messenger.util.ScheduledStore.forPeer(this, peer);
            cards.removeAllViews();
            if (items.isEmpty()) { bar.setVisibility(View.GONE); return; }
            bar.setVisibility(View.VISIBLE);
            for (final com.haligali.messenger.util.ScheduledStore.Item it : items) {
                android.widget.LinearLayout row = new android.widget.LinearLayout(this);
                row.setOrientation(android.widget.LinearLayout.HORIZONTAL);
                row.setGravity(android.view.Gravity.CENTER_VERTICAL);
                android.widget.TextView tv = new android.widget.TextView(this);
                String preview = RichText.toPlain(it.text == null ? "" : it.text).replace("\n", " ");
                if (preview.length() > 60) preview = preview.substring(0, 60) + "…";
                tv.setText(getString(R.string.scheduled_will_send, fmtScheduled(it.at) + " · " + preview));
                tv.setTextSize(12f);
                tv.setTextColor(ContextCompat.getColor(this, R.color.text_secondary));
                tv.setSingleLine(true);
                tv.setEllipsize(android.text.TextUtils.TruncateAt.END);
                row.addView(tv, new android.widget.LinearLayout.LayoutParams(
                        0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                android.widget.ImageButton cancel = new android.widget.ImageButton(this);
                cancel.setImageResource(R.drawable.ic_close);
                cancel.setBackgroundColor(android.graphics.Color.TRANSPARENT);
                cancel.setPadding(dp(5), dp(5), dp(5), dp(5));
                cancel.setScaleType(android.widget.ImageView.ScaleType.CENTER_INSIDE);
                cancel.setContentDescription(getString(R.string.scheduled_cancel));
                cancel.setOnClickListener(v -> {
                    com.haligali.messenger.util.ScheduledStore.remove(this, it.id);
                    Toast.makeText(this, R.string.scheduled_cancelled, Toast.LENGTH_SHORT).show();
                    refreshScheduledBar();
                });
                row.addView(cancel, new android.widget.LinearLayout.LayoutParams(dp(24), dp(24)));
                cards.addView(row);
            }
        }

        private String fmtScheduled(long at) {
            java.util.Calendar now = java.util.Calendar.getInstance();
            java.util.Calendar c = java.util.Calendar.getInstance();
            c.setTimeInMillis(at);
            String time = new java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault()).format(new java.util.Date(at));
            boolean sameDay = now.get(java.util.Calendar.YEAR) == c.get(java.util.Calendar.YEAR)
                    && now.get(java.util.Calendar.DAY_OF_YEAR) == c.get(java.util.Calendar.DAY_OF_YEAR);
            if (sameDay) return time;
            now.add(java.util.Calendar.DAY_OF_YEAR, 1);
            boolean tomorrow = now.get(java.util.Calendar.YEAR) == c.get(java.util.Calendar.YEAR)
                    && now.get(java.util.Calendar.DAY_OF_YEAR) == c.get(java.util.Calendar.DAY_OF_YEAR);
            if (tomorrow) return getString(R.string.scheduled_tomorrow) + ", " + time;
            return new java.text.SimpleDateFormat("dd.MM, HH:mm", java.util.Locale.getDefault())
                    .format(new java.util.Date(at));
        }

        /** Small menu to pick when to remind about a message. */
        private void showRemindMenu(final Msg msg) {
            if (msg == null) return;
            final String msgId = msg.id;
            final String preview = msgPreview(msg);
            final android.widget.PopupWindow[] holder = new android.widget.PopupWindow[1];
            android.widget.LinearLayout box = new android.widget.LinearLayout(this);
            box.setOrientation(android.widget.LinearLayout.VERTICAL);
            box.setPadding(dp(4), dp(4), dp(4), dp(4));
            long now = System.currentTimeMillis();
            long[] times = { now + 3600_000L, tomorrowNine() };
            int[] labels = { R.string.remind_1h, R.string.remind_tomorrow };
            for (int i = 0; i < times.length; i++) {
                final long at = times[i];
                android.view.View row = getLayoutInflater().inflate(R.layout.menu_row, null, false);
                android.widget.TextView label = row.findViewById(R.id.menuRowText);
                if (label != null) label.setText(labels[i]);
                row.setOnClickListener(v -> {
                    if (holder[0] != null) holder[0].dismiss();
                    String title = com.haligali.messenger.data.ChatStore.titleFor(peer);
                    if (title == null || title.isEmpty()) title = XmppManager.displayName(peer);
                    com.haligali.messenger.util.ReminderStore.Item it =
                            com.haligali.messenger.util.ReminderStore.add(this, peer, msgId, title, preview, at);
                    if (it != null) {
                        com.haligali.messenger.util.ReminderScheduler.schedule(this, it);
                        Toast.makeText(this, getString(R.string.remind_added, fmtScheduled(at)), Toast.LENGTH_SHORT).show();
                    }
                });
                box.addView(row);
            }
            final android.widget.PopupWindow popup = new android.widget.PopupWindow(box,
                    com.haligali.messenger.ui.modal.ModalUi.menuWidthPx(this),
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT, true);
            holder[0] = popup;
            com.haligali.messenger.ui.modal.ModalUi.bindDismiss(box, popup);
            try {
                popup.showAtLocation(findViewById(android.R.id.content),
                        android.view.Gravity.CENTER, 0, 0);
            } catch (Throwable ignored) {}
        }

        /** Anchored menu next to the send button: pick when the typed message goes out. */
        private void showScheduleMenu() {
            final String plain = input.getText().toString().trim();
            if (plain.isEmpty()) return;
            String html = RichText.toHtml(input.getText()).trim();
            if (html.isEmpty()) html = plain;
            final String msgHtml = html;
            final android.widget.PopupWindow[] holder = new android.widget.PopupWindow[1];
            android.widget.LinearLayout box = new android.widget.LinearLayout(this);
            box.setOrientation(android.widget.LinearLayout.VERTICAL);
            box.setPadding(dp(4), dp(4), dp(4), dp(4));
            long now = System.currentTimeMillis();
            long[] times = {now + 15L * 60_000L, now + 3600_000L, now + 3L * 3600_000L, tomorrowNine() };
            int[] labels = {R.string.schedule_15m, R.string.schedule_1h, R.string.schedule_3h, R.string.schedule_tomorrow};
            for (int i = 0; i < times.length; i++) {
                final long at = times[i];
                android.view.View row = getLayoutInflater().inflate(R.layout.menu_row, null, false);
                android.widget.TextView label = row.findViewById(R.id.menuRowText);
                if (label != null) label.setText(labels[i]);
                row.setOnClickListener(v -> {
                    if (holder[0] != null) holder[0].dismiss();
                    com.haligali.messenger.util.ScheduledStore.add(this, peer, msgHtml, at);
                    input.setText("");
                    if (richPanel != null) richPanel.collapse();
                    com.haligali.messenger.util.DraftStore.clear(this, peer);
                    clearReply();
                    updateSendIcon();
                    Toast.makeText(this, getString(R.string.scheduled_added, fmtScheduled(at)), Toast.LENGTH_SHORT).show();
                    refreshScheduledBar();
                });
                box.addView(row);
            }
            final android.widget.PopupWindow popup = new android.widget.PopupWindow(box,
                    com.haligali.messenger.ui.modal.ModalUi.menuWidthPx(this),
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT, true);
            holder[0] = popup;
            com.haligali.messenger.ui.modal.ModalUi.bindDismiss(box, popup);
            try {
                popup.showAtLocation(sendBtn, android.view.Gravity.BOTTOM | android.view.Gravity.END,
                        dp(12), dp(96));
            } catch (Throwable ignored) {}
        }

        private long tomorrowNine() {
            java.util.Calendar c = java.util.Calendar.getInstance();
            c.add(java.util.Calendar.DAY_OF_YEAR, 1);
            c.set(java.util.Calendar.HOUR_OF_DAY, 9);
            c.set(java.util.Calendar.MINUTE, 0);
            c.set(java.util.Calendar.SECOND, 0);
            c.set(java.util.Calendar.MILLISECOND, 0);
            return c.getTimeInMillis();
        }

        private void clearHistoryLocal() {
            showConfirm(R.string.menu_clear_history_local, R.string.clear_history_local_confirm, R.string.clear, () -> {
                // Local-only clear: the server archive and the peer's copy stay
                // untouched, so the other side never loses history by accident.
                ChatStore.clearMessages(peer);
                com.haligali.messenger.util.ClearedStore.markCleared(this, peer);
                com.haligali.messenger.util.PinnedStore.clear(this, peer);
                com.haligali.messenger.util.PinnedSync.pushPeerAsync(this, peer);
                pinnedSignature = null;
                pinnedCurrentIndex = 0;
                pendingUnread = 0;
                refresh();
            });
        }

        private void confirmClearHistory() {
            showConfirm(R.string.menu_clear_history, R.string.clear_history_confirm, R.string.clear, () -> {
                // Clear here AND on the other side: the control message also makes the
                // server drop the archive and the offline queue for this chat pair.
                boolean synced = false;
                try {
                    synced = xmpp.clearChatHistory(peer);
                } catch (Throwable t) {
                    // Treated exactly like "offline": local clear + marker, so
                    // the history cannot come back from the archive. Log why.
                    com.haligali.messenger.util.DiagLog.w("CLEAR",
                            "server-side clear failed peer=" + peer + ": " + t);
                }
                if (!synced) {
                    // Offline: clear locally and remember the moment, so the archive
                    // replay after the next login cannot pour the same history back in.
                    ChatStore.clearMessages(peer);
                    com.haligali.messenger.util.ClearedStore.markCleared(this, peer);
                }
                com.haligali.messenger.util.PinnedStore.clear(this, peer);
                com.haligali.messenger.util.PinnedSync.pushPeerAsync(this, peer);
                pinnedSignature = null;
                pinnedCurrentIndex = 0;
                pendingUnread = 0;
                refresh();
            });
        }

        /** Re-pin the viewport to the newest message after the pinned bar changed height. */
        private void keepBottomAfterBar(boolean nearBottom) {
            if (!nearBottom || list == null || adapter == null || adapter.getItemCount() == 0) return;
            list.post(() -> {
                if (list == null || adapter == null || adapter.getItemCount() == 0) return;
                if (list.getScrollState() != RecyclerView.SCROLL_STATE_IDLE) return;
                list.scrollToPosition(adapter.getItemCount() - 1);
            });
        }

        private void confirmDeleteChat() {
            showConfirm(R.string.menu_delete_chat, R.string.delete_chat_confirm, R.string.menu_delete_chat, () -> {
                ChatStore.deleteConversation(peer);
                finish();
            });
        }

        /** Shared two-button confirmation sheet used by the destructive chat actions. */
        private void showConfirm(int titleRes, int textRes, int okRes, final Runnable action) {
            View menu = getLayoutInflater().inflate(R.layout.confirm_delete_menu, null, false);
            final android.widget.PopupWindow popup = new android.widget.PopupWindow(menu,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, true);
            popup.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
            popup.setOutsideTouchable(false);
            popup.setElevation(dp(8));
            PopupKit.close(menu, popup::dismiss);
            ((TextView) menu.findViewById(R.id.confirmTitle)).setText(titleRes);
            ((TextView) menu.findViewById(R.id.confirmText)).setText(textRes);
            ((TextView) menu.findViewById(R.id.confirmOk)).setText(okRes);
            menu.findViewById(R.id.confirmOk).setOnClickListener(v -> { popup.dismiss(); action.run(); });
            menu.findViewById(R.id.confirmCancel).setOnClickListener(v -> popup.dismiss());
            popup.showAtLocation(list != null ? list : menu, android.view.Gravity.CENTER, 0, 0);
        }

        private void updateJumpBottom() {
            if (jumpBottom == null || adapter == null) return;
            boolean show = adapter.getItemCount() > 0 && !isNearBottom();
            jumpBottom.setVisibility(show ? View.VISIBLE : View.GONE);
            // Стрелка держится над композером и переезжает влево, пока
            // внизу справа открыта лента свёрнутых мини-приложений.
            com.haligali.messenger.miniapp.MiniAppHost.updateJumpBottom(this);
        }

        private void scrollToBottom() {
            if (list == null || adapter == null || adapter.getItemCount() == 0) return;
            pendingUnread = 0;
            list.smoothScrollToPosition(adapter.getItemCount() - 1);
        }

        private android.view.View chatMenuItem(String label, android.view.View.OnClickListener l) {
            TextView tv = new TextView(this);
            tv.setText(label);
            tv.setTextColor(ContextCompat.getColor(this, R.color.text_primary));
            tv.setTextSize(15);
            tv.setPadding(dp(12), dp(12), dp(12), dp(12));
            tv.setLayoutParams(new android.view.ViewGroup.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT));
            tv.setBackgroundResource(R.drawable.tab_ripple);
            tv.setOnClickListener(l);
            return tv;
        }

        private void jumpToFirstMessage() {
            java.util.List<Msg> msgs = ChatStore.messagesFor(peer);
            if (msgs.isEmpty()) { Toast.makeText(this, R.string.channel_no_messages, Toast.LENGTH_SHORT).show(); return; }
            if (list == null || adapter == null) return;
            String firstId = msgs.get(0).id;
            int pos = firstId != null ? adapter.indexOfId(firstId) : 0;
            list.scrollToPosition(Math.max(0, pos));
        }

        private void showChatHistory() {
            java.util.List<Msg> msgs = ChatStore.messagesFor(peer);
            View root = getLayoutInflater().inflate(R.layout.dialog_list_menu, null, false);
            final android.widget.PopupWindow popup = new android.widget.PopupWindow(root, dp(320),
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT, true);
            popup.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
            popup.setOutsideTouchable(false);
            popup.setElevation(dp(12));
            PopupKit.close(root, popup::dismiss);
            TextView title = root.findViewById(R.id.menuTitle);
            if (title != null) title.setText(R.string.menu_history);
            android.widget.LinearLayout items = root.findViewById(R.id.menuItems);
            // simple HG-style tabs
            final String[] TABS = {getString(R.string.chat_tab_media), getString(R.string.chat_tab_links), getString(R.string.chat_tab_attachments)};
            final int[] tab = {0};
            final android.widget.LinearLayout tabRow = new android.widget.LinearLayout(this);
            tabRow.setOrientation(android.widget.LinearLayout.HORIZONTAL);
            tabRow.setPadding(dp(6), dp(4), dp(6), dp(4));
            if (items != null) items.addView(tabRow);
            for (int i = 0; i < TABS.length; i++) {
                final int idx = i;
                TextView t = new TextView(this);
                t.setText(TABS[i]);
                t.setTextSize(13);
                t.setPadding(dp(8), dp(6), dp(8), dp(6));
                t.setTextColor(ContextCompat.getColor(this, idx == 0 ? R.color.hg_primary : R.color.text_secondary));
                t.setOnClickListener(v -> { tab[0] = idx; renderHistory(items, tabRow, msgs, tab, popup); });
                tabRow.addView(t);
            }
            renderHistory(items, tabRow, msgs, tab, popup);
            popup.showAtLocation(list != null ? list : root, android.view.Gravity.CENTER, 0, 0);
        }

        private void renderHistory(android.widget.LinearLayout items, android.widget.LinearLayout tabRow,
                                   java.util.List<Msg> msgs, int[] tab, android.widget.PopupWindow popup) {
            if (items == null) return;
            // re-style tabs
            for (int i = 0; i < tabRow.getChildCount(); i++) {
                android.view.View c = tabRow.getChildAt(i);
                if (c instanceof TextView) ((TextView) c).setTextColor(ContextCompat.getColor(this, i == tab[0] ? R.color.hg_primary : R.color.text_secondary));
            }
            // remove rows after tabs
            while (items.getChildCount() > 1) items.removeViewAt(items.getChildCount() - 1);
            if (tab[0] == 0) renderMediaGallery(items, msgs, popup);
            else if (tab[0] == 1) renderLinkSection(items, msgs);
            else renderAttachmentSection(items, msgs, popup);
        }

        /** Grid of photo and video thumbnails inside the history modal. */
        private void renderMediaGallery(android.widget.LinearLayout items, java.util.List<Msg> msgs,
                                        android.widget.PopupWindow popup) {
            android.widget.GridLayout grid = new android.widget.GridLayout(this);
            grid.setColumnCount(3);
            grid.setPadding(dp(8), dp(6), dp(8), dp(8));
            int cell = dp(84);
            int shown = 0;
            for (Msg m : msgs) {
                String kind = m.mediaKind == null ? "" : m.mediaKind;
                boolean photo = "image".equals(kind);
                boolean video = "video".equals(kind);
                if (!photo && !video) continue;
                if (shown++ >= 30) break;
                grid.addView(galleryTile(m, video, cell, popup));
            }
            if (shown == 0) { items.addView(historyHint(R.string.media_gallery_empty)); return; }
            items.addView(grid);
        }

        private android.view.View galleryTile(Msg m, boolean video, int cell, android.widget.PopupWindow popup) {
            android.widget.FrameLayout tile = new android.widget.FrameLayout(this);
            android.widget.GridLayout.LayoutParams lp = new android.widget.GridLayout.LayoutParams();
            lp.width = cell;
            lp.height = cell;
            int gap = dp(3);
            lp.setMargins(gap, gap, gap, gap);
            tile.setLayoutParams(lp);
            tile.setBackgroundResource(0);
            android.widget.ImageView img = new android.widget.ImageView(this);
            img.setScaleType(android.widget.ImageView.ScaleType.CENTER_CROP);
            img.setImageResource(video ? R.drawable.ic_video : R.drawable.ic_image);
            tile.addView(img, new android.widget.FrameLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT));
            if (video) {
                android.widget.ImageView play = new android.widget.ImageView(this);
                play.setImageResource(R.drawable.ic_play);
                play.setColorFilter(0xFFFFFFFF);
                tile.addView(play, new android.widget.FrameLayout.LayoutParams(dp(26), dp(26),
                        android.view.Gravity.CENTER));
            }
            final String src = MessageAdapter.sourceFor(m);
            if (src != null) {
                new Thread(() -> {
                    android.graphics.Bitmap bmp = MessageAdapter.loadThumb(
                            getApplicationContext(), src, cell * 2);
                    if (bmp != null) img.post(() -> img.setImageBitmap(bmp));
                }, "hg-thumb").start();
            }
            tile.setOnClickListener(v -> {
                popup.dismiss();
                if (m.id != null) jumpToMessage(m.id);
            });
            return tile;
        }

        private void renderLinkSection(android.widget.LinearLayout items, java.util.List<Msg> msgs) {
            java.util.LinkedHashSet<String> seen = new java.util.LinkedHashSet<>();
            int shown = 0;
            for (Msg m : msgs) {
                for (String link : extractLinks(m.text)) {
                    if (!seen.add(link)) continue;
                    shown++;
                    final String url = link;
                    items.addView(historyCard(linkHost(link), link, v -> {
                        final String safeUrl = com.haligali.messenger.util.SafeUrl.normalizeExternal(url);
                        if (safeUrl == null) return;
                        try {
                            android.content.Intent i = new android.content.Intent(
                                    android.content.Intent.ACTION_VIEW, android.net.Uri.parse(safeUrl));
                            i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                            startActivity(i);
                        } catch (Throwable ignored) {}
                    }));
                }
            }
            if (shown == 0) items.addView(historyHint(R.string.media_links_empty));
        }

        private void renderAttachmentSection(android.widget.LinearLayout items, java.util.List<Msg> msgs,
                                            android.widget.PopupWindow popup) {
            int shown = 0;
            for (Msg m : msgs) {
                if (!m.hasMedia()) continue;
                String kind = m.mediaKind == null ? "" : m.mediaKind;
                if ("image".equals(kind) || "video".equals(kind) || "voice".equals(kind) || "audio".equals(kind)) continue;
                shown++;
                String name = m.fileName != null ? m.fileName : MediaStore.displayLabel(m);
                items.addView(historyCard(name, m.mime != null ? m.mime : getString(R.string.attach), v -> {
                    popup.dismiss();
                    if (m.id != null) jumpToMessage(m.id);
                }));
            }
            if (shown == 0) items.addView(historyHint(R.string.media_files_empty));
        }

        /** One rounded card row used by the links and attachments sections. */
        private android.view.View historyCard(String title, String subtitle,
                                             android.view.View.OnClickListener l) {
            android.widget.LinearLayout card = new android.widget.LinearLayout(this);
            card.setOrientation(android.widget.LinearLayout.VERTICAL);
            card.setBackgroundResource(R.drawable.bg_card);
            card.setPadding(dp(12), dp(10), dp(12), dp(10));
            android.widget.LinearLayout.LayoutParams clp = new android.widget.LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
            clp.setMargins(dp(10), dp(3), dp(10), dp(3));
            card.setLayoutParams(clp);
            TextView t = new TextView(this);
            t.setText(title);
            t.setTextColor(ContextCompat.getColor(this, R.color.text_primary));
            t.setTextSize(15);
            t.setMaxLines(1);
            t.setEllipsize(android.text.TextUtils.TruncateAt.END);
            card.addView(t);
            if (subtitle != null && !subtitle.isEmpty()) {
                TextView sub = new TextView(this);
                sub.setText(subtitle);
                sub.setTextColor(ContextCompat.getColor(this, R.color.text_secondary));
                sub.setTextSize(13);
                sub.setMaxLines(1);
                sub.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
                card.addView(sub);
            }
            card.setOnClickListener(l);
            return card;
        }

        private TextView historyHint(int stringRes) {
            TextView tv = new TextView(this);
            tv.setText(stringRes);
            tv.setTextColor(ContextCompat.getColor(this, R.color.text_secondary));
            tv.setTextSize(13);
            tv.setPadding(dp(14), dp(16), dp(14), dp(16));
            return tv;
        }

        private String linkHost(String link) {
            try {
                String host = new java.net.URL(link).getHost();
                if (host != null && host.startsWith("www.")) host = host.substring(4);
                if (host != null && !host.isEmpty()) return host;
            } catch (Throwable ignored) {}
            return link;
        }

        private java.util.List<String> extractLinks(String text) {
            java.util.ArrayList<String> out = new java.util.ArrayList<>();
            if (text == null) return out;
            java.util.regex.Matcher matcher = java.util.regex.Pattern
                    .compile("https?://[\\S]+|www\\.[\\S]+").matcher(text);
            while (matcher.find()) out.add(matcher.group());
            return out;
        }

        private void scheduleRefresh() {
            if (refreshPending.compareAndSet(false, true)) {
                ui.postDelayed(refreshRunnable, 120);
            }
        }

        public void onStoreChanged() { scheduleRefresh(); }
        @Override public void onConnected(String ownBareJid) {
            try { com.haligali.messenger.util.StickerStore.setStoredUserId(ChatKitChatActivity.this, ownBareJid); } catch (Throwable t) { com.haligali.messenger.util.DiagLog.w("STICKER", "setStoredUserId onConnected failed: " + t); }
        }
        @Override public void onDisconnected(String reason) {}
        @Override public void onMessage(Msg msg) { if (peer != null && peer.equals(msg.peer)) scheduleRefresh(); }
        @Override public void onKeyUpdate(String p) { scheduleRefresh(); }
        @Override public void onEncryptionChanged(String p, boolean on) {
            if (peer == null || p == null || !peer.equalsIgnoreCase(p)) return;
            if (isRoomChat() || XmppManager.isConferenceJid(peer)) return;
            // Encryption is always on; ignore any "turned off" notification.
            if (!on) return;
            try {
                xmpp.announceKeyTo(peer);
            } catch (Throwable t) {
                com.haligali.messenger.util.DiagLog.w("KEY",
                        "key announce on peer key update failed peer=" + peer + ": " + t);
            }
            ui.post(() -> {
                updateEncryptionIcon();
                hideEncryptionBanner();
            });
        }
        @Override public void onError(String message) {
            // "MAM: загружено N" is routine background sync, not an error worth a toast
            // in the open chat (it looked like the chat kept reloading).
            if (message == null || message.isEmpty() || message.startsWith("MAM: загружено")) return;
            ui.post(() -> Toast.makeText(this, message, Toast.LENGTH_SHORT).show());
        }
    
    private void closeStoreObserver() {
        if (storeObserver != null) {
            try { storeObserver.close(); } catch (Throwable ignored) {}
            storeObserver = null;
        }
    }
}
