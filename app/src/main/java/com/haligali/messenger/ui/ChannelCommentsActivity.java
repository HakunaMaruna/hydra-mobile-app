package com.haligali.messenger.ui;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.MediaRecorder;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.widget.GridLayout;
import android.widget.ImageButton;
import android.widget.TextView;
import android.widget.Toast;
import android.view.WindowManager;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.core.content.FileProvider;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.haligali.messenger.R;
import com.haligali.messenger.XmppManager;
import com.haligali.messenger.data.ChatStore;
import com.haligali.messenger.model.Msg;
import com.haligali.messenger.util.ChannelSettings;
import com.haligali.messenger.util.DiagLog;
import com.haligali.messenger.util.MediaStore;

import java.io.File;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Comments under one channel post. Comments are stored as replies in the
 * channel's unmoderated discussion room, filtered here by the post id.
 * The composer is the shared chat composer (composer_bar): emoji, Aa
 * formatting toggle, attach menu and voice recording behave like in chats.
 */
public class ChannelCommentsActivity extends BaseActivity {
    public static final String EXTRA_CHANNEL = "channelJid";
    public static final String EXTRA_POST_ID = "postId";
    public static final String EXTRA_POST_PREVIEW = "postPreview";
    public static final String EXTRA_TITLE = "title";
    private static final int REQ_CAMERA_PERM = 4712;

    private String channelJid;
    private String postId;
    private String postPreview;
    private String discussionJid;

    private RecyclerView list;
    private TextView empty;
    private RichEditText input;
    private ImageButton sendBtn;
    private ImageButton emojiBtn;
    private ImageButton attachBtn;
    private View composer;
    private View recordingBar;
    private TextView recordTimerView;
    private ImageButton recordPauseBtn;
    private WaveformView recordWave;
    private MessageAdapter adapter;
    private Msg commentReplyTarget;
    /** Reactive store subscription (2.2.3); closed in onPause/onStop. */
    private AutoCloseable storeObserver;
    private View commentReplyBar;
    private TextView commentReplyAuthorView;
    private TextView commentReplyTextView;
    private int lastCount = -1;
    private MessageActionSheet activeCommentMenu;
    private final Set<String> avatarRequested = new HashSet<>();
    private final Handler ui = new Handler(Looper.getMainLooper());

    private MediaRecorder recorder;
    private File recordFile;
    private boolean recording;
    private boolean recordPaused;
    private boolean recordPreview;
    private File recordPreviewFile;
    private long recordPreviewDur;
    private String recordPreviewWave;
    private long recordStartMs;
    private long recordPausedAccumMs;
    private long recordPauseStartedMs;
    private final List<Integer> recordAmps = new ArrayList<>();
    private Uri pendingCameraUri;
    private final Runnable recordTick = new Runnable() {
        @Override public void run() {
            if (!recording) return;
            long now = SystemClock.elapsedRealtime();
            long dur = (recordPaused ? recordPauseStartedMs : now) - recordStartMs - recordPausedAccumMs;
            if (recordTimerView != null) recordTimerView.setText(formatDuration(Math.max(0, dur)));
            try {
                if (recorder != null && !recordPaused) {
                    int amp = recorder.getMaxAmplitude();
                    int level = (int) Math.round(Math.sqrt(Math.min(1.0, amp / 32767.0)) * 100);
                    recordAmps.add(Math.max(0, Math.min(100, level)));
                }
            } catch (Throwable ignored) {}
            if (recordWave != null) {
                float[] samples = new float[recordAmps.size()];
                for (int i = 0; i < samples.length; i++) samples[i] = recordAmps.get(i);
                recordWave.setSamples(samples);
            }
            ui.postDelayed(this, 200);
        }
    };

    private java.util.List<Uri> previewSelected;
    private Runnable previewRefresh;
    private boolean previewAppendMode;

    private final ActivityResultLauncher<String> pickImage =
            registerForActivityResult(new ActivityResultContracts.GetMultipleContents(), uris -> {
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
                java.util.ArrayList<Uri> picked = new java.util.ArrayList<>();
                int n = Math.min(MediaStore.MAX_ALBUM_PHOTOS, uris.size());
                for (int i = 0; i < n; i++) {
                    Uri uri = uris.get(i);
                    if (uri == null) continue;
                    try { getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION); } catch (Exception ignored) {}
                    picked.add(uri);
                }
                if (uris.size() > MediaStore.MAX_ALBUM_PHOTOS) {
                    Toast.makeText(this, getString(R.string.attach_limit_photos, MediaStore.MAX_ALBUM_PHOTOS), Toast.LENGTH_SHORT).show();
                }
                if (picked.size() == 1) onMediaPicked(picked.get(0), MediaStore.KIND_IMAGE);
                else if (picked.size() > 1) showAlbumCommentPreview(picked);
            });
    private final ActivityResultLauncher<String> pickVideo =
            registerForActivityResult(new ActivityResultContracts.GetContent(),
                    uri -> { if (uri != null) onMediaPicked(uri, MediaStore.KIND_VIDEO); });
    private final ActivityResultLauncher<String> pickAudio =
            registerForActivityResult(new ActivityResultContracts.GetContent(),
                    uri -> { if (uri != null) onMediaPicked(uri, MediaStore.KIND_AUDIO); });
    private final ActivityResultLauncher<String[]> pickFile =
            registerForActivityResult(new ActivityResultContracts.OpenDocument(), uri -> {
                if (uri == null) return;
                String kind = MediaStore.KIND_FILE;
                try {
                    String mime = getContentResolver().getType(uri);
                    if (mime != null) {
                        if (mime.startsWith("image/")) kind = MediaStore.KIND_IMAGE;
                        else if (mime.startsWith("video/")) kind = MediaStore.KIND_VIDEO;
                        else if (mime.startsWith("audio/")) kind = MediaStore.KIND_AUDIO;
                    }
                } catch (Throwable ignored) {}
                onMediaPicked(uri, kind);
            });
    private final ActivityResultLauncher<Uri> takePhoto =
            registerForActivityResult(new ActivityResultContracts.TakePicture(), ok -> {
                if (ok && pendingCameraUri != null) onMediaPicked(pendingCameraUri, MediaStore.KIND_IMAGE);
            });
    private final ActivityResultLauncher<String> requestAudioPerm =
            registerForActivityResult(new ActivityResultContracts.RequestPermission(), granted -> {
                if (granted) startRecording();
                else Toast.makeText(this, R.string.err_mic_permission, Toast.LENGTH_SHORT).show();
            });

    @NonNull public static Intent intentFor(@NonNull Context ctx, @Nullable Msg post, @Nullable String preview) {
        Intent i = new Intent(ctx, ChannelCommentsActivity.class);
        if (post != null) {
            i.putExtra(EXTRA_CHANNEL, post.peer);
            i.putExtra(EXTRA_POST_ID, post.id);
            i.putExtra(EXTRA_TITLE, XmppManager.displayName(post.peer));
        }
        i.putExtra(EXTRA_POST_PREVIEW, preview == null ? "" : preview);
        return i;
    }

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ChatStore.init(this);
        setContentView(R.layout.activity_channel_comments);

        channelJid = getIntent() == null ? null : getIntent().getStringExtra(EXTRA_CHANNEL);
        postId = getIntent() == null ? null : getIntent().getStringExtra(EXTRA_POST_ID);
        postPreview = getIntent() == null ? "" : getIntent().getStringExtra(EXTRA_POST_PREVIEW);
        String title = getIntent() == null ? "" : getIntent().getStringExtra(EXTRA_TITLE);
        if (channelJid == null || channelJid.isEmpty() || postId == null || postId.isEmpty()) {
            finish();
            return;
        }
        discussionJid = ChannelSettings.discussionJid(channelJid);
        if (title == null || title.isEmpty()) title = XmppManager.displayName(channelJid);
        final String roomTitle = getString(R.string.channel_comments_room_title, title);
        ChatStore.ensureThread(discussionJid, roomTitle, com.haligali.messenger.model.ChatType.GROUP);

        findViewById(R.id.back).setOnClickListener(v -> finish());
        TextView subtitle = findViewById(R.id.commentsSubtitle);
        if (subtitle != null) subtitle.setText(title);

        View previewCard = findViewById(R.id.postPreviewCard);
        TextView preview = findViewById(R.id.postPreview);
        String plainPreview = plainPreview(postPreview);
        boolean hasPreview = !plainPreview.isEmpty();
        if (previewCard != null) previewCard.setVisibility(hasPreview ? View.VISIBLE : View.GONE);
        if (preview != null) preview.setText(plainPreview);

        list = findViewById(R.id.commentsList);
        empty = findViewById(R.id.commentsEmpty);
        input = findViewById(R.id.input);
        sendBtn = findViewById(R.id.send);
        emojiBtn = findViewById(R.id.emoji);
        attachBtn = findViewById(R.id.attach);
        composer = findViewById(R.id.commentComposer);
        recordingBar = findViewById(R.id.recordingBar);
        recordTimerView = findViewById(R.id.recordTimer);
        recordPauseBtn = findViewById(R.id.recordPause);
        recordWave = findViewById(R.id.recordWave);
        if (input != null) input.setHint(R.string.channel_comment_hint);

        LinearLayoutManager lm = new LinearLayoutManager(this);
        lm.setStackFromEnd(true);
        list.setLayoutManager(lm);
        list.setItemAnimator(null);
        adapter = new MessageAdapter();
        adapter.setCommentsMode(true);
        adapter.setThreadPostId(postId);
        adapter.setActionListener(new MessageAdapter.ActionListener() {
            @Override public void onRetry(Msg msg) {
                // Failed comments are resent from the composer; nothing to retry here.
            }
            @Override public void onMessageAction(Msg msg, View anchor) {
                showCommentActions(msg);
            }
            @Override public void onReplyJump(String replyToId) {
                if (replyToId == null || adapter == null || list == null) return;
                int pos = adapter.indexOfId(replyToId);
                if (pos >= 0) list.scrollToPosition(pos);
            }
            @Override public void onLike(Msg msg, View anchor) {
                toggleCommentLike(msg, anchor);
            }
        });
        list.setAdapter(adapter);

        commentReplyBar = findViewById(R.id.commentReplyBar);
        commentReplyAuthorView = findViewById(R.id.commentReplyAuthor);
        commentReplyTextView = findViewById(R.id.commentReplyText);
        View replyClose = findViewById(R.id.commentReplyClose);
        if (replyClose != null) replyClose.setOnClickListener(v -> clearCommentReply());
        attachCommentSwipeReply();

        RichTextPanel.attach(findViewById(android.R.id.content), input);
        // Move the Aa toggle into the composer island, exactly like in chats.
        try {
            View fmtToggle = findViewById(R.id.formatToggle);
            if (fmtToggle != null && attachBtn != null && attachBtn.getParent() instanceof android.view.ViewGroup) {
                android.view.ViewGroup island = (android.view.ViewGroup) attachBtn.getParent();
                android.view.ViewGroup oldParent = (android.view.ViewGroup) fmtToggle.getParent();
                if (oldParent != null) { oldParent.setVisibility(View.GONE); oldParent.removeView(fmtToggle); }
                int pillH = (int) android.util.TypedValue.applyDimension(
                        android.util.TypedValue.COMPLEX_UNIT_DIP, 36, getResources().getDisplayMetrics());
                android.widget.LinearLayout.LayoutParams lp = new android.widget.LinearLayout.LayoutParams(
                        android.view.ViewGroup.LayoutParams.WRAP_CONTENT, pillH);
                lp.gravity = android.view.Gravity.CENTER_VERTICAL;
                lp.setMarginEnd(2);
                island.addView(fmtToggle, island.indexOfChild(attachBtn), lp);
            }
        } catch (Throwable ignored) {}

        if (input != null) {
            input.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                @Override public void onTextChanged(CharSequence s, int start, int before, int count) { updateSendIcon(); }
                @Override public void afterTextChanged(Editable s) {}
            });
        }
        if (sendBtn != null) sendBtn.setOnClickListener(v -> onSendButton());
        if (emojiBtn != null) emojiBtn.setOnClickListener(v -> showEmojiPicker());
        if (attachBtn != null) attachBtn.setOnClickListener(v -> showAttachMenu());
        View recDelete = findViewById(R.id.recordDelete);
        if (recDelete != null) recDelete.setOnClickListener(v -> cancelRecording());
        if (recordPauseBtn != null) recordPauseBtn.setOnClickListener(v -> togglePauseRecording());
        updateSendIcon();

        new Thread(() -> {
            boolean ok = false;
            try { ok = XmppManager.get(this).ensureDiscussionRoom(channelJid); } catch (Throwable ignored) {}
            if (ok) {
                // Comments live in the discussion ROOM: fetch its own archive,
                // the user archive only holds our own stanzas for a room.
                try { XmppManager.get(this).syncArchiveForChat(discussionJid); } catch (Throwable ignored) {}
            }
            runOnUiThread(this::refresh);
        }, "comment-room").start();

        refresh();
    }

    private void updateSendIcon() {
        if (sendBtn == null) return;
        int icon;
        int desc;
        if (recordPreview) {
            icon = R.drawable.ic_send;
            desc = R.string.send;
        } else if (recording) {
            icon = R.drawable.ic_stop;
            desc = R.string.record_stop;
        } else {
            boolean hasText = input != null && input.getText() != null
                    && input.getText().toString().trim().length() > 0;
            icon = hasText ? R.drawable.ic_send : R.drawable.ic_mic;
            desc = hasText ? R.string.send : R.string.voice_message;
        }
        sendBtn.setImageResource(icon);
        sendBtn.setContentDescription(getString(desc));
        if (attachBtn != null) {
            attachBtn.setVisibility((recording || recordPreview) ? View.INVISIBLE : View.VISIBLE);
        }
    }

    private void onSendButton() {
        if (recordPreview) {
            sendRecording();
            return;
        }
        if (recording) {
            stopToPreview();
            return;
        }
        String plain = input == null || input.getText() == null ? "" : input.getText().toString().trim();
        if (plain.isEmpty()) startRecording();
        else sendComment();
    }

    private static String formatDuration(long ms) {
        long sec = Math.max(0, ms / 1000);
        return String.format(Locale.ROOT, "%d:%02d", sec / 60, sec % 60);
    }

    // ------------------------------------------------------------- emoji picker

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

    // Rail/grid section sentinels (Telegram-style picker), same as in chats.
    private static final String FREQUENT_PICKER_PACK = "\u0001frequent";
    private static final String BUILTIN_EMOJI_PACK = "\u0001builtin";
    private static final String RECENT_STICKER_PACK = "\u0001recent";
    private static final String FAVORITE_STICKER_PACK = "\u0001fav";

    private static final class PickerState {
        int mode = 0; // 0 emoji, 1 stickers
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

    // Inline bottom panel (Telegram-style), same behaviour as in chats.
    // Comments keep 2 tabs: no video-sticker creation, no pack management.
    private View pickerPanel;
    private View pickerSectionBar;
    private TextView pickerSectionTitleView;
    private TextView pickerSectionClearView;
    private boolean pickerOpen = false;
    private PickerState pickerState;
    private PickerGridAdapter pickerGridAdapter;
    private PickerRailAdapter pickerRailAdapter;
    private androidx.recyclerview.widget.RecyclerView pickerGridView;
    private androidx.recyclerview.widget.RecyclerView pickerRailView;
    private Runnable pickerRender;

    private boolean matchesPickerSticker(com.haligali.messenger.util.StickerStore.Sticker st, String q) {
        String[] fields = new String[]{st.keywords, st.name, st.value, st.alt};
        for (String f : fields) {
            if (f != null && f.toLowerCase(java.util.Locale.ROOT).contains(q)) return true;
        }
        return false;
    }

    private void setTabPills(TextView a, TextView b, int mode) {
        TextView[] tabs = new TextView[]{a, b};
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
                                  TextView tabEmoji, TextView tabStickers,
                                  android.widget.EditText search, TextView emptyView, View searchRow) {
        setTabPills(tabEmoji, tabStickers, state.mode);
        boolean stickers = state.mode == 1;
        if (searchRow != null) searchRow.setVisibility(View.VISIBLE);
        if (rail != null) rail.setVisibility(stickers && state.query.isEmpty() || state.mode == 0 ? View.VISIBLE : View.GONE);
        if (emptyView != null) emptyView.setVisibility(View.GONE);
        if (gridAdapter == null) return;
        gridAdapter.emojiGrid = state.mode == 0;
        state.sectionPos.clear();
        gridAdapter.items.clear();

        java.util.List<com.haligali.messenger.util.StickerStore.Pack> packs =
                com.haligali.messenger.util.StickerStore.packs(this);

        if (state.mode == 0) {
            // Emoji tab, continuous sections: Frequent -> All -> emoji packs.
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

        // Stickers tab: regular packs only, continuous with a Recent section.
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
        if (!pickerState.query.isEmpty()) return;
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

        // Same picker as in chats, but 2 tabs: video creation and pack
        // management stay in chats.
        View tabVideo = pickerPanel.findViewById(R.id.tabVideoStickers);
        if (tabVideo != null) tabVideo.setVisibility(View.GONE);
        View addBtn = pickerPanel.findViewById(R.id.pickerAddBtn);
        if (addBtn != null) addBtn.setVisibility(View.GONE);
        View videoBox = pickerPanel.findViewById(R.id.videoBox);
        if (videoBox != null) videoBox.setVisibility(View.GONE);

        pickerState = new PickerState();
        pickerGridView = pickerPanel.findViewById(R.id.pickerGrid);
        pickerRailView = pickerPanel.findViewById(R.id.packRail);
        final TextView tabEmoji = pickerPanel.findViewById(R.id.tabEmoji);
        final TextView tabStickers = pickerPanel.findViewById(R.id.tabStickers);
        final android.widget.EditText search = pickerPanel.findViewById(R.id.packSearch);
        final TextView emptyView = pickerPanel.findViewById(R.id.pickerEmpty);
        final ImageButton sideBtn = pickerPanel.findViewById(R.id.pickerSideBtn);
        final View searchRow = pickerPanel.findViewById(R.id.searchRow);
        final View closeBtn = pickerPanel.findViewById(R.id.pickerCloseBtn);
        pickerSectionBar = pickerPanel.findViewById(R.id.pickerSectionBar);
        pickerSectionTitleView = pickerPanel.findViewById(R.id.pickerSectionTitle);
        pickerSectionClearView = pickerPanel.findViewById(R.id.pickerSectionClear);
        if (pickerSectionClearView != null) pickerSectionClearView.setOnClickListener(v -> {
            if (pickerGridAdapter != null && pickerGridAdapter.onClearRecent != null) {
                pickerGridAdapter.onClearRecent.run();
            }
        });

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
                return pickerGridAdapter.getItemViewType(position) == 4 ? glm.getSpanCount() : 1;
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
                pickerGridView, pickerRailView, tabEmoji, tabStickers, search, emptyView, searchRow);

        pickerRailAdapter.onPick = p -> {
            pickerRailAdapter.activeName = p.name;
            pickerRailAdapter.notifyDataSetChanged();
            Integer pos = pickerState.sectionPos.get(p.name);
            if (pos != null) pickerGridView.smoothScrollToPosition(pos);
        };
        pickerRailAdapter.onLongPress = p -> {
            com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                    .setTitle(R.string.pack_delete)
                    .setMessage(p.name)
                    .setPositiveButton(R.string.clear, (d, w) -> {
                        com.haligali.messenger.util.StickerStore.removePack(this, p.name);
                        if (pickerRender != null) pickerRender.run();
                    })
                    .setNegativeButton(android.R.string.cancel, null)
                    .show();
        };

        if (search != null) {
            search.addTextChangedListener(new android.text.TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
                @Override public void onTextChanged(CharSequence s, int a, int b, int c) {
                    pickerState.query = s == null ? "" : s.toString().trim();
                    if (pickerState.mode == 0 && !pickerState.query.isEmpty()) pickerState.mode = 1;
                    if (pickerRender != null) pickerRender.run();
                }
                @Override public void afterTextChanged(android.text.Editable s) {}
            });
        }
        if (tabEmoji != null) tabEmoji.setOnClickListener(v -> {
            pickerState.mode = 0;
            pickerState.query = "";
            if (search != null) search.setText("");
            if (pickerRender != null) pickerRender.run();
        });
        if (tabStickers != null) tabStickers.setOnClickListener(v -> {
            pickerState.mode = 1;
            pickerState.query = "";
            if (search != null) search.setText("");
            if (pickerRender != null) pickerRender.run();
        });
        if (sideBtn != null) sideBtn.setOnClickListener(v -> deleteCharBeforeCursor());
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
                if (search != null
                    && !fe.equals(search.getText().toString())) {
                        search.setText(fe);
                }
                if (pickerRender != null) pickerRender.run();
            });
        }

        if (input != null) input.setOnTouchListener((v, e) -> {
            if (pickerOpen) hideEmojiPicker();
            return false;
        });

        pickerRender.run();
    }

    private void deleteCharBeforeCursor() {
        try {
            if (input == null || input.getText() == null) return;
            int pos = input.getSelectionStart();
            if (pos < 0) pos = input.getText().length();
            int end = input.getSelectionEnd();
            if (end < pos) { int t = pos; pos = end; end = t; }
            if (end > pos) {
                input.getText().delete(pos, end);
                return;
            }
            if (pos <= 0) return;
            int cp = Character.codePointBefore(input.getText(), pos);
            input.getText().delete(pos - Character.charCount(cp), pos);
            updateSendIcon();
        } catch (Throwable ignored) {}
    }

    private int pickerPanelHeightPx() {
        if (pickerPanel == null) return dp(320);
        if (pickerPanel.getHeight() > 0) return pickerPanel.getHeight();
        android.view.ViewGroup.LayoutParams lp = pickerPanel.getLayoutParams();
        return lp != null && lp.height > 0 ? lp.height : dp(320);
    }

    private void showEmojiPicker() {
        if (input == null) return;
        setupEmojiPicker();
        if (pickerPanel == null) return;
        if (pickerOpen) {
            hideEmojiPicker();
            return;
        }
        pickerOpen = true;
        pickerPanel.animate().cancel();
        if (pickerRender != null) pickerRender.run();
        pickerPanel.setVisibility(View.VISIBLE);
        pickerPanel.setTranslationY(pickerPanelHeightPx());
        pickerPanel.animate().translationY(0f).setDuration(220)
                .setInterpolator(new android.view.animation.DecelerateInterpolator()).start();
        try {
            android.view.inputmethod.InputMethodManager imm =
                    (android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            if (imm != null) imm.hideSoftInputFromWindow(input.getWindowToken(), 0);
        } catch (Throwable ignored) {}
    }

    private void hideEmojiPicker() {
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

    @Override public void onBackPressed() {
        if (pickerOpen) {
            hideEmojiPicker();
            return;
        }
        super.onBackPressed();
    }

    /** Grid cell: section header (full width), unicode emoji, small custom
     *  emoji or large sticker image. */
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
            boolean textEmoji = "emoji".equals(e.sticker.type)
                    && e.sticker.value != null && e.sticker.url == null;
            if ("emoji".equals(e.pack.type)) return textEmoji ? 1 : 5;
            return textEmoji ? 1 : 2;
        }

        @Override public Holder onCreateViewHolder(android.view.ViewGroup parent, int viewType) {
            android.content.Context ctx = parent.getContext();
            android.widget.FrameLayout root = new android.widget.FrameLayout(ctx);
            int h = viewType == 4 ? 38 : viewType == 2 ? 92 : 46;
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
            final com.haligali.messenger.util.StickerStore.Sticker st = e.sticker;
            final int vt = getItemViewType(position);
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
                    loadStickerThumb(holder.image, st.url, st.key);
                }
            }
            holder.root.setOnClickListener(v -> {
                final int pidx = e.pack.items.indexOf(st);
                if (tokenPick) {
                    com.haligali.messenger.util.PickerRecent.recordCustomEmoji(ctx, e.pack.name, pidx);
                    insertEmoji(com.haligali.messenger.util.StickerStore.emojiToken(e.pack, pidx, st));
                } else {
                    com.haligali.messenger.util.PickerRecent.recordSticker(ctx, e.pack.name, pidx);
                    if (afterPick != null) afterPick.run();
                    sendCommentSticker(st);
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

    /** Telegram-style icon-only rail (52dp chips, first emoji / first sticker). */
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
                        holder.avatarText.setVisibility(View.VISIBLE);
                        holder.avatarText.setText(first.alt.trim());
                        holder.avatarText.setTextSize(26);
                    } else if ("emoji".equals(first.type) && first.value != null && first.url == null) {
                        holder.avatarText.setVisibility(View.VISIBLE);
                        holder.avatarText.setText(first.value);
                        holder.avatarText.setTextSize(24);
                    } else if (first.url != null) {
                        holder.avatar.setVisibility(View.VISIBLE);
                        loadStickerThumb(holder.avatar, first.url, first.key);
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
            if (!builtin && !frequent && !recent && !favorite && !p.builtIn) {
                holder.root.setOnLongClickListener(v -> {
                    if (onLongPress != null) onLongPress.accept(p);
                    return true;
                });
            }
        }
    }

    private void loadStickerThumb(android.widget.ImageView iv, String url, String key) {
        final Object tag = (key != null && !key.isEmpty()) ? ("k:" + key) : ("u:" + url);
        iv.setTag(tag);
        new Thread(() -> {
            try {
                File f = downloadStickerFile(url, key);
                if (f == null) return;
                final android.graphics.Bitmap bmp = android.graphics.BitmapFactory.decodeFile(f.getAbsolutePath());
                if (bmp != null) iv.post(() -> { if (tag.equals(iv.getTag())) iv.setImageBitmap(bmp); });
            } catch (Throwable ignored) {}
        }, "comment-sticker-thumb").start();
    }

    private File downloadStickerFile(String url, String key) throws Exception {
        if (key != null && !key.isEmpty()) {
            return MediaStore.downloadDecrypted(getApplicationContext(), url, key, "sticker");
        }
        File dir = new File(getCacheDir(), "stickers");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        File out = new File(dir, Math.abs(url.hashCode()) + ".img");
        if (out.exists() && out.length() > 0) return out;
        java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
        c.setConnectTimeout(8000);
        c.setReadTimeout(8000);
        try (java.io.InputStream in = c.getInputStream();
             java.io.FileOutputStream fos = new java.io.FileOutputStream(out)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) fos.write(buf, 0, n);
        } finally {
            c.disconnect();
        }
        return out.length() > 0 ? out : null;
    }

    private void sendCommentSticker(com.haligali.messenger.util.StickerStore.Sticker st) {
        if (st == null) return;
        if (!ChannelSettings.commentsMayShow(this, channelJid)) {
            Toast.makeText(this, R.string.channel_comments_disabled, Toast.LENGTH_SHORT).show();
            return;
        }
        final String[] quote = takeCommentQuote();
        if ("emoji".equals(st.type)) {
            final String text = st.value;
            if (text == null || text.isEmpty()) return;
            new Thread(() -> {
                boolean ok = false;
                try {
                    ok = XmppManager.get(this).sendChannelComment(channelJid, postId, postPreview, text, quote[0], quote[1]);
                } catch (Throwable t) {
                    DiagLog.w("COMMENT", "emoji sticker send failed: " + t);
                }
                final boolean done = ok;
                runOnUiThread(() -> {
                    if (!done) Toast.makeText(this, R.string.channel_comment_send_failed, Toast.LENGTH_LONG).show();
                    refresh();
                });
            }, "send-comment-sticker").start();
            return;
        }
        new Thread(() -> {
            boolean ok = false;
            try {
                boolean video = "video".equals(st.type);
                File out;
                if (st.url == null && st.value != null) {
                    int rid = getResources().getIdentifier(st.value, "drawable", getPackageName());
                    if (rid == 0) throw new java.io.IOException("no drawable");
                    android.graphics.drawable.Drawable d = ContextCompat.getDrawable(this, rid);
                    if (d == null) throw new java.io.IOException("no drawable");
                    int w = d.getIntrinsicWidth() > 0 ? d.getIntrinsicWidth() : 256;
                    int hh = d.getIntrinsicHeight() > 0 ? d.getIntrinsicHeight() : 256;
                    android.graphics.Bitmap bmp = android.graphics.Bitmap.createBitmap(w, hh, android.graphics.Bitmap.Config.ARGB_8888);
                    android.graphics.Canvas canvas = new android.graphics.Canvas(bmp);
                    d.setBounds(0, 0, w, hh);
                    d.draw(canvas);
                    File dir = new File(getCacheDir(), "stickers");
                    //noinspection ResultOfMethodCallIgnored
                    dir.mkdirs();
                    out = new File(dir, "hgstk_" + st.value + ".png");
                    try (java.io.FileOutputStream fos = new java.io.FileOutputStream(out)) {
                        bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, fos);
                    }
                    bmp.recycle();
                } else if (st.url != null) {
                    File src = downloadStickerFile(st.url, st.key);
                    if (src == null) throw new java.io.IOException("download failed");
                    String base = st.name != null ? st.name.replaceAll("[^A-Za-z0-9_.-]", "_") : "sticker";
                    if (base.isEmpty()) base = "sticker";
                    File dir = new File(getCacheDir(), "stickers");
                    //noinspection ResultOfMethodCallIgnored
                    dir.mkdirs();
                    out = new File(dir, "hgstk_" + base + (video ? ".mp4" : ".png"));
                    if (!src.getAbsolutePath().equals(out.getAbsolutePath())) {
                        try (java.io.InputStream in = new java.io.FileInputStream(src);
                             java.io.FileOutputStream fos = new java.io.FileOutputStream(out)) {
                            byte[] buf = new byte[8192];
                            int n;
                            while ((n = in.read(buf)) > 0) fos.write(buf, 0, n);
                        }
                    }
                } else {
                    throw new java.io.IOException("empty sticker");
                }
                String kind = video ? MediaStore.KIND_VIDEO : MediaStore.KIND_IMAGE;
                String caption = video ? "" : "\uD83D\uDCF7\u0001HGSTK1";
                ok = XmppManager.get(this).sendChannelCommentMedia(
                        channelJid, postId, postPreview, Uri.fromFile(out), kind, caption, 0, null, quote[0], quote[1]);
            } catch (Throwable t) {
                DiagLog.w("COMMENT", "sticker send failed: " + t);
            }
            final boolean done = ok;
            runOnUiThread(() -> {
                if (!done) Toast.makeText(this, R.string.channel_comment_send_failed, Toast.LENGTH_LONG).show();
                refresh();
            });
        }, "send-comment-sticker").start();
    }

    private void insertEmoji(String emoji) {
        if (input == null || input.getText() == null) return;
        int pos = input.getSelectionStart();
        if (pos < 0) pos = input.getText().length();
        input.getText().insert(pos, emoji);
        input.setSelection(pos + emoji.length());
        updateSendIcon();
    }

    // ------------------------------------------------------------- attachments

    private void showAttachMenu() {
        View anchor = attachBtn != null ? attachBtn : composer;
        if (anchor == null) return;
        View menu = getLayoutInflater().inflate(R.layout.attach_menu, null, false);
        int screenW = getResources().getDisplayMetrics().widthPixels;
        int menuW = Math.max(dp(200), Math.min(dp(240), screenW - dp(96)));
        final android.widget.PopupWindow popup = new android.widget.PopupWindow(
                menu, menuW, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, true);
        popup.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
        popup.setOutsideTouchable(false);
        popup.setElevation(dp(8));
        PopupKit.close(menu, popup::dismiss);
        View articleRow = menu.findViewById(R.id.actArticle);
        if (articleRow != null) articleRow.setVisibility(View.GONE);
        menu.findViewById(R.id.actPhoto).setOnClickListener(v -> { popup.dismiss(); pickImage.launch("image/*"); });
        menu.findViewById(R.id.actCamera).setOnClickListener(v -> { popup.dismiss(); launchCamera(); });
        menu.findViewById(R.id.actVideo).setOnClickListener(v -> { popup.dismiss(); pickVideo.launch("video/*"); });
        menu.findViewById(R.id.actAudio).setOnClickListener(v -> { popup.dismiss(); pickAudio.launch("audio/*"); });
        menu.findViewById(R.id.actFile).setOnClickListener(v -> { popup.dismiss(); pickFile.launch(new String[]{"*/*"}); });
        anchor.post(() -> popup.showAtLocation(anchor, Gravity.CENTER, 0, 0));
    }

    private void launchCamera() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            androidx.core.app.ActivityCompat.requestPermissions(
                    this, new String[]{Manifest.permission.CAMERA}, REQ_CAMERA_PERM);
            return;
        }
        launchCameraNow();
    }

    private void launchCameraNow() {
        try {
            File dir = new File(getCacheDir(), "comment-camera");
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            File f = new File(dir, "photo_" + System.currentTimeMillis() + ".jpg");
            pendingCameraUri = FileProvider.getUriForFile(this, getPackageName() + ".fileprovider", f);
            takePhoto.launch(pendingCameraUri);
        } catch (Throwable t) {
            DiagLog.w("COMMENT", "camera launch failed: " + t);
            Toast.makeText(this, R.string.err_camera, Toast.LENGTH_SHORT).show();
        }
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_CAMERA_PERM
                && grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            launchCameraNow();
        }
    }

    private void onMediaPicked(Uri uri, String kind) {
        if (uri == null || kind == null) return;
        if (!ChannelSettings.commentsMayShow(this, channelJid)) {
            Toast.makeText(this, R.string.channel_comments_disabled, Toast.LENGTH_SHORT).show();
            return;
        }
        String caption = "";
        if (input != null && input.getText() != null) {
            caption = RichText.toHtml(input.getText()).trim();
            input.setText("");
            updateSendIcon();
        }
        final String cap = caption;
        final String[] quote = takeCommentQuote();
        new Thread(() -> {
            boolean ok = false;
            try {
                ok = XmppManager.get(this).sendChannelCommentMedia(
                        channelJid, postId, postPreview, uri, kind, cap, 0, null, quote[0], quote[1]);
            } catch (Throwable t) {
                DiagLog.w("COMMENT", "media send failed: " + t);
            }
            final boolean done = ok;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (!done) Toast.makeText(this, R.string.channel_comment_send_failed, Toast.LENGTH_LONG).show();
                refresh();
            });
        }, "send-comment-media").start();
    }

    /** Preview + optional caption for a multi-photo comment (up to 5 photos). */
    private void showAlbumCommentPreview(final List<Uri> uris) {
        if (uris == null || uris.isEmpty()) return;
        if (!ChannelSettings.commentsMayShow(this, channelJid)) {
            Toast.makeText(this, R.string.channel_comments_disabled, Toast.LENGTH_SHORT).show();
            return;
        }
        final ArrayList<Uri> selected = new ArrayList<>(uris);
        final View v = getLayoutInflater().inflate(R.layout.dialog_media_preview, null, false);
        final android.widget.ImageView preview = v.findViewById(R.id.mediaPreview);
        final View host = v.findViewById(R.id.mediaHost);
        final android.widget.HorizontalScrollView thumbsScroll = v.findViewById(R.id.mediaThumbsScroll);
        final android.widget.LinearLayout thumbs = v.findViewById(R.id.mediaThumbs);
        final TextView title = v.findViewById(R.id.mediaTitle);
        final RichEditText cap = v.findViewById(R.id.mediaCaptionInput);
        View noCompressRow = v.findViewById(R.id.mediaNoCompressRow);
        View asFile = v.findViewById(R.id.mediaAsFile);
        if (noCompressRow != null) noCompressRow.setVisibility(View.GONE);
        if (asFile != null) asFile.setVisibility(View.GONE);
        if (host != null) host.setVisibility(View.VISIBLE);
        RichTextPanel.attach(v, cap);
        // Carry over anything already typed in the comment composer as the caption.
        if (input != null && input.getText() != null && input.getText().length() > 0) {
            try {
                cap.setText(RichText.fromHtml(RichText.toHtml(input.getText()).trim()));
                cap.setSelection(cap.getText().length());
            } catch (Exception ignored) {
                cap.setText(input.getText().toString());
            }
        }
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
                    rlp.gravity = Gravity.TOP | Gravity.END;
                    rlp.setMargins(0, dp(2), dp(2), 0);
                    remove.setLayoutParams(rlp);
                    remove.setText("×");
                    remove.setTextColor(android.graphics.Color.WHITE);
                    remove.setTextSize(12f);
                    remove.setGravity(Gravity.CENTER);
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
                add.setLayoutParams(new android.widget.LinearLayout.LayoutParams(cellPx, cellPx));
                add.setText("+");
                add.setTextSize(24f);
                add.setTextColor(ContextCompat.getColor(this, R.color.text_primary));
                add.setGravity(Gravity.CENTER);
                add.setBackgroundResource(R.drawable.bg_modal_item);
                add.setContentDescription(getString(R.string.attach_photo));
                add.setOnClickListener(x -> {
                    previewAppendMode = true;
                    pickImage.launch("image/*");
                });
                thumbs.addView(add);
            }
            if (title != null) {
                title.setText(getString(R.string.media_preview_photo) + " · " + selected.size());
            }
        };
        previewSelected = selected;
        previewRefresh = refreshThumbs[0];
        if (thumbsScroll != null) thumbsScroll.setVisibility(View.VISIBLE);
        try { preview.setImageURI(selected.get(0)); } catch (Exception ignored) {}
        refreshThumbs[0].run();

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
        View close = v.findViewById(R.id.menuClose);
        if (close != null) close.setOnClickListener(x -> dlg.dismiss());
        View cancel = v.findViewById(R.id.mediaCancel);
        if (cancel != null) cancel.setOnClickListener(x -> dlg.dismiss());
        View send = v.findViewById(R.id.mediaSend);
        if (send != null) send.setOnClickListener(x -> {
            String text = RichText.toHtml(cap.getText()).trim();
            final ArrayList<Uri> out = new ArrayList<>(selected);
            dlg.dismiss();
            if (out.isEmpty()) return;
            if (input != null) { input.setText(""); updateSendIcon(); }
            final String[] quote = takeCommentQuote();
            new Thread(() -> {
                boolean ok = false;
                try {
                    XmppManager xmpp = XmppManager.get(this);
                    if (out.size() > 1) {
                        ok = xmpp.sendChannelCommentAlbum(channelJid, postId, postPreview, out, text, quote[0], quote[1]);
                    } else {
                        ok = xmpp.sendChannelCommentMedia(channelJid, postId, postPreview, out.get(0),
                                MediaStore.KIND_IMAGE, text, 0, null, quote[0], quote[1]);
                    }
                } catch (Throwable t) {
                    DiagLog.w("COMMENT", "album comment send failed: " + t);
                }
                final boolean done = ok;
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    if (!done) Toast.makeText(this, R.string.channel_comment_send_failed, Toast.LENGTH_LONG).show();
                    refresh();
                });
            }, "send-comment-album").start();
        });
        dlg.show();
        final android.view.Window win = dlg.getWindow();
        if (win != null) {
            win.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
            win.addFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            android.view.WindowManager.LayoutParams attrs = win.getAttributes();
            attrs.dimAmount = 0.55f;
            win.setAttributes(attrs);
            win.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
            int screenW = getResources().getDisplayMetrics().widthPixels;
            win.setLayout(Math.min(screenW - dp(48), dp(340)), android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
        }
    }

    // ------------------------------------------------------------- voice recording

    private void startRecording() {
        if (recording || recordPreview) return;
        if (!ChannelSettings.commentsMayShow(this, channelJid)) {
            Toast.makeText(this, R.string.channel_comments_disabled, Toast.LENGTH_SHORT).show();
            return;
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            requestAudioPerm.launch(Manifest.permission.RECORD_AUDIO);
            return;
        }
        try {
            File dir = new File(getCacheDir(), "voice");
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            recordFile = new File(dir, "comment_" + System.currentTimeMillis() + ".m4a");
            MediaRecorder mr = new MediaRecorder();
            mr.setAudioSource(MediaRecorder.AudioSource.MIC);
            mr.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            mr.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            mr.setAudioEncodingBitRate(64000);
            mr.setAudioSamplingRate(44100);
            mr.setMaxDuration(15 * 60 * 1000);
            mr.setOutputFile(recordFile.getAbsolutePath());
            mr.prepare();
            mr.start();
            recorder = mr;
            recordAmps.clear();
            recordStartMs = SystemClock.elapsedRealtime();
            recordPausedAccumMs = 0;
            recordPauseStartedMs = 0;
            recording = true;
            recordPaused = false;
            recordPreview = false;
            // Keep screen on during recording to prevent interruption
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            if (input != null) input.setVisibility(View.INVISIBLE);
            if (recordingBar != null) recordingBar.setVisibility(View.VISIBLE);
            if (recordPauseBtn != null) recordPauseBtn.setImageResource(R.drawable.ic_pause);
            if (recordTimerView != null) recordTimerView.setText("0:00");
            if (recordWave != null) recordWave.setSamples(new float[0]);
            updateSendIcon();
            ui.removeCallbacks(recordTick);
            ui.post(recordTick);
        } catch (Throwable t) {
            DiagLog.w("COMMENT", "record start failed: " + t);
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
                if (recordPauseBtn != null) recordPauseBtn.setImageResource(R.drawable.ic_play);
            } else {
                recorder.resume();
                recordPausedAccumMs += SystemClock.elapsedRealtime() - recordPauseStartedMs;
                recordPaused = false;
                if (recordPauseBtn != null) recordPauseBtn.setImageResource(R.drawable.ic_pause);
            }
        } catch (Throwable t) {
            DiagLog.w("COMMENT", "pause/resume failed: " + t);
        }
    }

    private void stopToPreview() {
        if (!recording) return;
        long now = SystemClock.elapsedRealtime();
        long dur = (recordPaused ? recordPauseStartedMs : now) - recordStartMs - recordPausedAccumMs;
        if (dur < 0) dur = 0;
        File f = recordFile;
        String wave = buildWaveform(recordAmps);
        cleanupRecorder();
        recording = false;
        if (f == null || !f.exists() || dur < 1000) {
            if (f != null) {
                try { f.delete(); } catch (Throwable ignored) {}
            }
            recordFile = null;
            resetRecordUi();
            return;
        }
        recordPreview = true;
        recordPreviewFile = f;
        recordPreviewDur = dur;
        recordPreviewWave = wave;
        recordFile = null;
        if (input != null) input.setVisibility(View.INVISIBLE);
        if (recordingBar != null) recordingBar.setVisibility(View.VISIBLE);
        if (recordTimerView != null) recordTimerView.setText(formatDuration(dur));
        updateSendIcon();
    }

    private void sendRecording() {
        if (!recordPreview || recordPreviewFile == null) return;
        final File f = recordPreviewFile;
        final long duration = recordPreviewDur;
        final String waveform = recordPreviewWave;
        final String[] quote = takeCommentQuote();
        recordPreview = false;
        recordPreviewFile = null;
        resetRecordUi();
        Toast.makeText(this, R.string.sending_voice, Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            boolean ok = false;
            try {
                ok = XmppManager.get(this).sendChannelCommentMedia(channelJid, postId, postPreview,
                        Uri.fromFile(f), MediaStore.KIND_VOICE, "", duration, waveform, quote[0], quote[1]);
            } catch (Throwable t) {
                DiagLog.w("COMMENT", "voice send failed: " + t);
            }
            final boolean done = ok;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (!done) Toast.makeText(this, R.string.channel_comment_send_failed, Toast.LENGTH_LONG).show();
                refresh();
            });
        }, "send-comment-voice").start();
    }

    private void cancelRecording() {
        File f = recordFile;
        if (recordPreviewFile != null) {
            try { recordPreviewFile.delete(); } catch (Throwable ignored) {}
        }
        recordPreview = false;
        recordPreviewFile = null;
        cleanupRecorder();
        recording = false;
        resetRecordUi();
        if (f != null) {
            try { f.delete(); } catch (Throwable ignored) {}
        }
        recordFile = null;
    }

    private void cleanupRecorder() {
        ui.removeCallbacks(recordTick);
        if (recorder != null) {
            try {
                if (recordPaused) recorder.resume();
            } catch (Throwable ignored) {}
            try { recorder.stop(); } catch (Throwable ignored) {}
            try { recorder.release(); } catch (Throwable ignored) {}
        }
        recorder = null;
        recording = false;
        recordPaused = false;
        recordPausedAccumMs = 0;
        recordPauseStartedMs = 0;
    }

    private void resetRecordUi() {
        if (recordingBar != null) recordingBar.setVisibility(View.GONE);
        // Allow screen to turn off again
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (input != null) input.setVisibility(View.VISIBLE);
        if (recordPauseBtn != null) recordPauseBtn.setImageResource(R.drawable.ic_pause);
        updateSendIcon();
    }

    private static String buildWaveform(List<Integer> amps) {
        if (amps == null || amps.isEmpty()) return "50";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < amps.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(amps.get(i));
        }
        return sb.toString();
    }

    // ------------------------------------------------------------- text comments

    private static String plainPreview(String raw) {
        if (raw == null) return "";
        String text = raw;
        int sep = text.indexOf('\u241F');
        if (sep < 0) sep = text.indexOf('\u001F');
        if (sep >= 0) text = text.substring(sep + 1);
        text = RichText.toPlain(text).replace('\n', ' ').trim();
        if (text.length() > 220) text = text.substring(0, 220) + "…";
        return text;
    }

    // -------------------------------------------------- swipe-to-reply to a comment

    private String commentAuthorName(Msg m) {
        if (m == null) return getString(R.string.msg_reply_quote);
        if (m.outgoing) return getString(R.string.you_sender);
        String a = m.author;
        if (a != null && a.trim().contains("@")) {
            return XmppManager.displayName(a.trim().split("/")[0]);
        }
        if (a != null && !a.trim().isEmpty()) return a.trim();
        return getString(R.string.msg_reply_quote);
    }

    private String commentPreviewText(Msg m) {
        if (m == null) return "";
        String t = m.text == null ? "" : RichText.toPlain(m.text).trim();
        if (t.isEmpty()) t = MediaStore.displayLabel(m);
        return t;
    }

    private void setCommentReply(Msg msg) {
        if (msg == null || msg.id == null) return;
        commentReplyTarget = msg;
        if (commentReplyBar != null) commentReplyBar.setVisibility(View.VISIBLE);
        if (commentReplyAuthorView != null) commentReplyAuthorView.setText(commentAuthorName(msg));
        if (commentReplyTextView != null) commentReplyTextView.setText(commentPreviewText(msg));
    }

    private void clearCommentReply() {
        commentReplyTarget = null;
        if (commentReplyBar != null) commentReplyBar.setVisibility(View.GONE);
    }

    /** Quote id+preview for the next send; clears the pending reply (like chats). */
    private String[] takeCommentQuote() {
        Msg t = commentReplyTarget;
        clearCommentReply();
        if (t == null || t.id == null) return new String[]{null, null};
        return new String[]{t.id, commentAuthorName(t) + "\u241F" + commentPreviewText(t)};
    }

    // Same swipe-to-reply as in chats: row slides with the finger, a reply
    // arrow grows in the revealed gutter, release past the threshold replies.
    private void attachCommentSwipeReply() {
        if (list == null) return;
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
                if (adapter != null && adapter.isSelectionMode()) return makeMovementFlags(0, 0);
                if (recording || recordPreview) return makeMovementFlags(0, 0);
                return makeMovementFlags(0, androidx.recyclerview.widget.ItemTouchHelper.RIGHT);
            }

            @Override public boolean onMove(RecyclerView rv, RecyclerView.ViewHolder vh, RecyclerView.ViewHolder target) { return false; }

            @Override public void onSwiped(RecyclerView.ViewHolder vh, int direction) {
                vh.itemView.setTranslationX(0f);
                vh.itemView.setAlpha(1f);
                vh.itemView.clearAnimation();
                final Msg m = pendingReply;
                pendingReply = null;
                armed = false;
                if (m != null) list.post(() -> setCommentReply(m));
            }

            @Override public void clearView(RecyclerView rv, RecyclerView.ViewHolder vh) {
                super.clearView(rv, vh);
                vh.itemView.setTranslationX(0f);
                vh.itemView.setAlpha(1f);
                final Msg m = pendingReply;
                pendingReply = null;
                armed = false;
                vh.itemView.setTranslationX(0f);
                vh.itemView.setAlpha(1f);
                vh.itemView.clearAnimation();
                if (m != null) rv.post(() -> setCommentReply(m));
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
    }

    private void sendComment() {
        if (input == null) return;
        String plain = input.getText() == null ? "" : input.getText().toString().trim();
        if (plain.isEmpty()) return;
        if (!ChannelSettings.commentsMayShow(this, channelJid)) {
            Toast.makeText(this, R.string.channel_comments_disabled, Toast.LENGTH_SHORT).show();
            return;
        }
        String text = RichText.toHtml(input.getText()).trim();
        if (text.isEmpty()) text = plain;
        final String msgText = text;
        final String[] quote = takeCommentQuote();
        input.setText("");
        updateSendIcon();
        new Thread(() -> {
            boolean ok = false;
            try { ok = XmppManager.get(this).sendChannelComment(channelJid, postId, postPreview, msgText, quote[0], quote[1]); }
            catch (Throwable t) { DiagLog.w("COMMENT", "send failed: " + t); }
            final boolean done = ok;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (!done) {
                    if (input != null && input.getText().toString().trim().isEmpty()) {
                        input.setText(RichText.fromHtml(msgText));
                        input.setSelection(input.getText().length());
                    }
                    Toast.makeText(this, R.string.channel_comment_send_failed, Toast.LENGTH_LONG).show();
                }
                refresh();
            });
        }, "send-comment").start();
    }

    private void refresh() {
        if (adapter == null || discussionJid == null) return;
        boolean enabled = ChannelSettings.commentsMayShow(this, channelJid);
        if (!enabled && (recording || recordPreview)) cancelRecording();
        if (composer != null && !recording && !recordPreview) {
            composer.setVisibility(enabled ? View.VISIBLE : View.GONE);
        }
        if (input != null) input.setEnabled(enabled);
        if (sendBtn != null) {
            sendBtn.setEnabled(enabled);
            sendBtn.setAlpha(enabled ? 1f : 0.4f);
        }
        if (emojiBtn != null) emojiBtn.setEnabled(enabled);
        if (attachBtn != null) attachBtn.setEnabled(enabled);
        List<Msg> comments = ChatStore.messagesForReply(discussionJid, postId);
        try {
            XmppManager xmpp = XmppManager.get(this);
            for (Msg c : comments) {
                if (c == null || c.outgoing || c.author == null) continue;
                String a = c.author.trim();
                String jid = a.contains("@") ? a.split("/")[0] : a + "@localhost";
                if (avatarRequested.add(jid)) xmpp.fetchAvatar(jid);
            }
        } catch (Throwable ignored) {}
        adapter.setItems(comments);
        boolean noComments = comments.isEmpty();
        if (empty != null) {
            empty.setVisibility(noComments ? View.VISIBLE : View.GONE);
            empty.setText(enabled ? R.string.channel_comments_empty : R.string.channel_comments_disabled);
        }
        if (list != null) {
            list.setVisibility(noComments ? View.GONE : View.VISIBLE);
            if (!comments.isEmpty() && (lastCount < 0 || comments.size() != lastCount)) {
                list.scrollToPosition(comments.size() - 1);
            }
        }
        lastCount = comments.size();
    }

    // ------------------------------------------------------------- likes / actions menu

    /** Double-tap quick reaction, exactly like in chats. */
    private void toggleCommentLike(Msg msg, View anchor) {
        if (msg == null || msg.id == null) return;
        String quick = com.haligali.messenger.util.ReactionPrefs.getQuickReaction(this);
        String cur = msg.myReaction == null ? "" : msg.myReaction;
        String neu = quick.equals(cur) ? "" : quick;
        boolean liked = !neu.isEmpty();
        try {
            XmppManager.get(this).setMyReaction(msg.peer, msg.id, neu);
        } catch (Throwable t) {
            msg.liked = liked;
        }
        if (adapter != null) adapter.refreshLike(msg);
        if (liked) {
            try { com.haligali.messenger.util.UiHaptics.longPress(anchor != null ? anchor : list); }
            catch (Throwable ignored) {}
        }
    }

    private void showCommentActions(final Msg msg) {
        if (msg == null) return;
        MessageActionSheet sheet = MessageActionSheet.create(this, msg,
                emoji -> {
                    try {
                        String cur = msg.myReaction == null ? "" : msg.myReaction;
                        XmppManager.get(this).setMyReaction(msg.peer, msg.id, emoji.equals(cur) ? "" : emoji);
                        if (adapter != null) adapter.refreshLike(msg);
                    } catch (Throwable ignored) {}
                },
                actionId -> {
                    if (actionId == R.id.actionReply) {
                        setCommentReply(msg);
                    } else if (actionId == R.id.actionCopy) {
                        String clip = msg.text == null ? "" : RichText.toPlain(msg.text).trim();
                        if (clip.isEmpty()) clip = MediaStore.displayLabel(msg);
                        android.content.ClipboardManager cm =
                                (android.content.ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                        if (cm != null) cm.setPrimaryClip(android.content.ClipData.newPlainText("msg", clip));
                        Toast.makeText(this, R.string.copied, Toast.LENGTH_SHORT).show();
                    } else if (actionId == R.id.actionFavorite) {
                        toggleCommentFavorite(msg);
                    } else if (actionId == R.id.actionDelete) {
                        try { XmppManager.get(this).deleteMessageForAll(msg.peer, msg.id); }
                        catch (Throwable ignored) {}
                        refresh();
                    }
                });
        if (sheet == null) return;
        View menu = sheet.getView();
        // Rows that make no sense for a comment stay hidden.
        int[] hideIds = {R.id.actionEdit, R.id.actionForward, R.id.actionPin,
                R.id.actionRemind, R.id.actionSelect, R.id.actionJumpFirst};
        for (int id : hideIds) {
            View row = menu.findViewById(id);
            if (row != null) row.setVisibility(View.GONE);
        }

        TextView favText = menu.findViewById(R.id.textFavorite);
        boolean fav = com.haligali.messenger.util.ChatFolders.isFavorite(this, msg.id);
        if (favText != null) favText.setText(fav ? R.string.msg_unfavorite : R.string.msg_favorite);

        View delBtn = menu.findViewById(R.id.actionDelete);
        if (delBtn != null) {
            delBtn.setVisibility(msg.outgoing && !msg.deletedForAll ? View.VISIBLE : View.GONE);
        }
        if (activeCommentMenu != null) activeCommentMenu.dismiss();
        activeCommentMenu = sheet;
        DiagLog.i("MENU", "comments bottom sheet id=" + msg.id);
        sheet.show();
    }

    private void toggleCommentFavorite(Msg msg) {
        com.haligali.messenger.util.ChatFolders.toggleFavorite(this, msg.id);
        boolean nowFav = com.haligali.messenger.util.ChatFolders.isFavorite(this, msg.id);
        String favPeer = ChatStore.favoritesPeer();
        ChatStore.ensureThread(favPeer, getString(R.string.favorites_title),
                com.haligali.messenger.model.ChatType.FAVORITES);
        ChatStore.setType(favPeer, com.haligali.messenger.model.ChatType.FAVORITES);
        if (nowFav) {
            String t = ChatStore.titleFor(msg.peer);
            if (t == null || t.isEmpty()) t = XmppManager.displayName(msg.peer);
            String p = msg.text == null ? "" : RichText.toPlain(msg.text).replace("\n", " ");
            com.haligali.messenger.util.ChatFolders.saveFavoriteMeta(this, msg.id, msg.peer,
                    t, p, msg.timestamp);
            Msg copy = new Msg();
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
            ChatStore.addMessage(copy);
        } else {
            com.haligali.messenger.util.ChatFolders.removeFavoriteMeta(this, msg.id);
            ChatStore.deleteMessageLocal(favPeer, msg.id);
        }
        Toast.makeText(this, nowFav ? R.string.msg_fav_added : R.string.msg_fav_removed, Toast.LENGTH_SHORT).show();
    }

    private void showCommentReportDialog(Msg msg) {
        if (msg == null) return;
        final String[] keys = {"spam", "abuse", "violence", "adult", "fraud", "other"};
        String[] reasons = getResources().getStringArray(R.array.report_reasons);
        android.widget.LinearLayout box = new android.widget.LinearLayout(this);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        int pad = dp(16);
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
                    new Thread(() -> {
                        try { XmppManager.get(this).reportMessage(msg, reason, cmt); }
                        catch (Throwable ignored) {}
                    }, "comment-report").start();
                    Toast.makeText(this, R.string.report_sent, Toast.LENGTH_SHORT).show();
                })
                .show();
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }

    @Override protected void onResume() {
        super.onResume();
        closeStoreObserver();
        storeObserver = com.haligali.messenger.data.ChatStoreFlows.observe(this::onStoreChanged);
        refresh();
    }

    @Override protected void onPause() {
        if (recording || recordPreview) cancelRecording();
        closeStoreObserver();
        super.onPause();
    }

    public void onStoreChanged() {
        try { runOnUiThread(this::refresh); } catch (Throwable ignored) {}
    }

    private void closeStoreObserver() {
        if (storeObserver != null) {
            try { storeObserver.close(); } catch (Throwable ignored) {}
            storeObserver = null;
        }
    }
}
