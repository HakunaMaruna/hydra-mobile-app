package com.haligali.messenger.ui;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Typeface;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.FileProvider;

import com.haligali.messenger.R;
import com.haligali.messenger.data.ChatStore;
import com.haligali.messenger.data.ChatStoreFlows;
import com.haligali.messenger.model.Msg;
import com.haligali.messenger.util.DiagLog;
import com.haligali.messenger.util.DownloadStore;
import com.haligali.messenger.util.FontPrefs;
import com.haligali.messenger.util.LinkPreviewFetcher;
import com.haligali.messenger.util.MediaStore;
import com.haligali.messenger.util.SafeUrl;
import com.haligali.messenger.util.SharedMediaUtils;
import com.haligali.messenger.util.VoicePlayer;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Redesigned shared-media section of the group/channel profile: pill tabs,
 * paginated lists/cards and a three-column photo/video grid. Keeps all view
 * building out of {@link RoomProfileActivity}.
 */
public class RoomSharedMediaController {
    private static final int PAGE_SIZE = 30;
    private static final int GRID_COLUMNS = 3;
    private static final int GRID_GAP_DP = 4;
    private static final int CONTENT_PADDING_DP = 16;
    private static final int THUMB_MAX_PX = 320;
    private static final int PREVIEW_IMG_MAX_PX = 160;
    private static final long FADE_MS = 160;
    private static final long ROW_ANIM_MS = 180;
    private static final long ROW_STAGGER_MS = 18;
    private static final long ROW_STAGGER_MAX_MS = 180;
    private static final int ROW_SLIDE_DP = 8;
    private static final String VOICE_ID_PREFIX = "shared:";
    private static final String GIF_BADGE = "GIF";
    private static final String FALLBACK_FILE_NAME = "file";
    private static final String SEPARATOR = " · ";

    private static final String[] TAB_KEYS = {
            SharedMediaUtils.TAB_MEDIA, SharedMediaUtils.TAB_FILES, SharedMediaUtils.TAB_LINKS,
            SharedMediaUtils.TAB_MUSIC, SharedMediaUtils.TAB_VOICE, SharedMediaUtils.TAB_GIF
    };
    private static final int[] TAB_LABELS = {
            R.string.media_tab_media, R.string.media_tab_files, R.string.media_tab_links,
            R.string.media_tab_music, R.string.media_tab_voice, R.string.media_tab_gif
    };
    private static final int[] TAB_EMPTY = {
            R.string.media_empty_media, R.string.media_empty_files, R.string.media_empty_links,
            R.string.media_empty_music, R.string.media_empty_voice, R.string.media_empty_gif
    };
    private static final int[] TAB_EMPTY_ICONS = {
            R.drawable.ic_image, R.drawable.ic_file, R.drawable.ic_link,
            R.drawable.ic_music, R.drawable.ic_mic, R.drawable.ic_image
    };

    private final Activity activity;
    private final String roomJid;
    private final LinearLayout tabsContainer;
    private final LinearLayout contentContainer;
    private final View emptyView;
    private final ImageView emptyIcon;
    private final TextView emptyTitle;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final List<TextView> tabViews = new ArrayList<>();
    private final Map<String, ImageView> playButtons = new HashMap<>();

    private List<Msg> allMessages = new ArrayList<>();
    private int selectedTab = 0;
    private int pageLimit = PAGE_SIZE;
    private boolean destroyed = false;
    private AutoCloseable storeObserver;

    private final VoicePlayer.Listener voiceListener = new VoicePlayer.Listener() {
        @Override public void onProgress(String id, int ms, int durationMs, boolean playing) {
            runOnUi(() -> updatePlayButton(id));
        }

        @Override public void onDone(String id) {
            runOnUi(() -> updatePlayButton(id));
        }

        @Override public void onError(String id, String message) {
            runOnUi(() -> {
                Toast.makeText(activity, R.string.audio_play_failed, Toast.LENGTH_SHORT).show();
                updatePlayButton(id);
            });
        }
    };

    public RoomSharedMediaController(@NonNull Activity activity, @NonNull String roomJid,
                                     @NonNull LinearLayout tabsContainer,
                                     @NonNull LinearLayout contentContainer,
                                     @NonNull View emptyView) {
        this.activity = activity;
        this.roomJid = roomJid;
        this.tabsContainer = tabsContainer;
        this.contentContainer = contentContainer;
        this.emptyView = emptyView;
        this.emptyIcon = emptyView.findViewById(R.id.mediaEmptyIcon);
        this.emptyTitle = emptyView.findViewById(R.id.mediaEmptyTitle);
    }

    /** Builds the tab pills and renders the first page of the default tab. */
    public void bind() {
        buildTabs();
        reload();
        // ChatStore loads asynchronously and can receive new media while the screen is open.
        storeObserver = ChatStoreFlows.observe(() -> {
            if (!destroyed) reload();
        });
    }

    /** Re-reads the chat messages and re-renders the current tab. */
    public void reload() {
        List<Msg> loaded = new ArrayList<>();
        try {
            List<Msg> all = ChatStore.messagesFor(roomJid);
            if (all != null) {
                for (Msg m : all) {
                    if (m != null && !m.deletedForAll) loaded.add(m);
                }
            }
        } catch (Throwable t) {
            DiagLog.w("SharedMedia", "messagesFor failed: " + t);
        }
        allMessages = loaded;
        render(true, true);
    }

    /** Stops pending UI work and the audio player owned by this screen. */
    public void destroy() {
        destroyed = true;
        if (storeObserver != null) {
            try { storeObserver.close(); } catch (Exception ignored) {}
            storeObserver = null;
        }
        mainHandler.removeCallbacksAndMessages(null);
        String current = VoicePlayer.get().currentId();
        if (current != null && current.startsWith(VOICE_ID_PREFIX)) VoicePlayer.get().stop();
        playButtons.clear();
    }

    // ---- tabs ----

    private void buildTabs() {
        tabsContainer.removeAllViews();
        tabViews.clear();
        for (int i = 0; i < TAB_KEYS.length; i++) {
            final int index = i;
            TextView tab = new TextView(activity);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMarginEnd(dp(8));
            tab.setLayoutParams(lp);
            tab.setMinHeight(dp(36));
            tab.setGravity(Gravity.CENTER);
            tab.setText(TAB_LABELS[i]);
            tab.setTextSize(13);
            tab.setPadding(dp(14), 0, dp(14), 0);
            tab.setClickable(true);
            tab.setFocusable(true);
            tab.setOnClickListener(v -> selectTab(index));
            tabsContainer.addView(tab);
            tabViews.add(tab);
        }
        updateTabStyles();
    }

    private void selectTab(int index) {
        selectedTab = index;
        pageLimit = PAGE_SIZE;
        updateTabStyles();
        render(true, true);
    }

    private void updateTabStyles() {
        for (int i = 0; i < tabViews.size(); i++) {
            TextView tab = tabViews.get(i);
            boolean on = i == selectedTab;
            tab.setBackgroundResource(on
                    ? R.drawable.bg_media_chip_active : R.drawable.bg_media_chip_inactive);
            tab.setTextColor(color(on ? R.color.hg_on_primary : R.color.text_secondary));
            FontPrefs.applyStyle(tab, on ? Typeface.BOLD : Typeface.NORMAL);
        }
    }

    // ---- rendering ----

    private void render(boolean fade, boolean stagger) {
        if (destroyed) return;
        contentContainer.removeAllViews();
        playButtons.clear();
        String key = TAB_KEYS[selectedTab];
        List<Msg> items = SharedMediaUtils.filterForTab(allMessages, key);
        if (items.isEmpty()) {
            contentContainer.setVisibility(View.GONE);
            showEmpty();
            return;
        }
        emptyView.setVisibility(View.GONE);
        contentContainer.setVisibility(View.VISIBLE);
        List<Msg> page = items.subList(0, Math.min(pageLimit, items.size()));
        if (SharedMediaUtils.TAB_MEDIA.equals(key) || SharedMediaUtils.TAB_GIF.equals(key)) {
            renderGrid(buildGridEntries(page), stagger);
        } else if (SharedMediaUtils.TAB_FILES.equals(key)) {
            renderFiles(page, stagger);
        } else if (SharedMediaUtils.TAB_LINKS.equals(key)) {
            renderLinks(page, stagger);
        } else if (SharedMediaUtils.TAB_MUSIC.equals(key)) {
            renderAudio(page, false, stagger);
        } else if (SharedMediaUtils.TAB_VOICE.equals(key)) {
            renderAudio(page, true, stagger);
        }
        refreshPlayButtons();
        if (items.size() > pageLimit) addLoadMore();
        if (fade) {
            contentContainer.setAlpha(0f);
            contentContainer.animate().alpha(1f).setDuration(FADE_MS).start();
        } else {
            contentContainer.setAlpha(1f);
        }
    }

    private void showEmpty() {
        emptyView.setVisibility(View.VISIBLE);
        emptyIcon.setImageResource(TAB_EMPTY_ICONS[selectedTab]);
        emptyIcon.setImageTintList(ColorStateList.valueOf(color(R.color.text_tertiary)));
        emptyTitle.setText(TAB_EMPTY[selectedTab]);
        emptyView.setAlpha(0f);
        emptyView.animate().alpha(1f).setDuration(FADE_MS).start();
    }

    private void addLoadMore() {
        TextView more = new TextView(activity);
        more.setText(R.string.media_load_more);
        more.setTextSize(13);
        more.setTextColor(color(R.color.hg_primary_text));
        more.setBackgroundResource(R.drawable.bg_media_chip_inactive);
        more.setGravity(Gravity.CENTER);
        more.setPadding(dp(18), 0, dp(18), 0);
        more.setClickable(true);
        more.setFocusable(true);
        FontPrefs.applyStyle(more, Typeface.BOLD);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(40));
        lp.gravity = Gravity.CENTER_HORIZONTAL;
        lp.topMargin = dp(8);
        lp.bottomMargin = dp(8);
        more.setLayoutParams(lp);
        more.setOnClickListener(v -> {
            pageLimit += PAGE_SIZE;
            render(false, false);
        });
        contentContainer.addView(more);
    }

    private void animateRow(View view, int index) {
        view.setAlpha(0f);
        view.setTranslationY(dp(ROW_SLIDE_DP));
        view.animate()
                .alpha(1f)
                .translationY(0f)
                .setStartDelay(Math.min(index * ROW_STAGGER_MS, ROW_STAGGER_MAX_MS))
                .setDuration(ROW_ANIM_MS)
                .setInterpolator(new DecelerateInterpolator())
                .start();
    }

    // ---- grid (media / gif) ----

    /** One grid cell: a single image/video message or one item of an album. */
    private static final class GridEntry {
        final Msg msg;
        final int albumIndex;
        final boolean video;
        final boolean gif;
        @Nullable final String source;

        GridEntry(Msg msg, int albumIndex, boolean video, boolean gif, @Nullable String source) {
            this.msg = msg;
            this.albumIndex = albumIndex;
            this.video = video;
            this.gif = gif;
            this.source = source;
        }
    }

    private List<GridEntry> buildGridEntries(List<Msg> page) {
        List<GridEntry> out = new ArrayList<>();
        for (Msg m : page) {
            if (m == null) continue;
            if (m.albumMediaUrls != null && !m.albumMediaUrls.isEmpty()) {
                boolean gif = SharedMediaUtils.isGif(m);
                for (int i = 0; i < m.albumMediaUrls.size(); i++) {
                    out.add(new GridEntry(m, i, false, gif, gridSource(m, i)));
                }
            } else {
                out.add(new GridEntry(m, -1, "video".equals(m.mediaKind),
                        SharedMediaUtils.isGif(m), gridSource(m, -1)));
            }
        }
        return out;
    }

    /** Local file:// / content:// source usable for thumbnails, or null when remote-only. */
    @Nullable
    private String gridSource(@NonNull Msg m, int albumIndex) {
        if (albumIndex >= 0) {
            String local = MediaStore.albumLocalSource(activity, m, albumIndex);
            if (TextUtils.isEmpty(local)) return null;
            if (local.startsWith("content://") || local.startsWith("file://")) return local;
            return Uri.fromFile(new File(local)).toString();
        }
        String src = MessageAdapter.sourceFor(m);
        if (TextUtils.isEmpty(src)) return null;
        if (src.startsWith("http://") || src.startsWith("https://")) return null;
        return src;
    }

    private void renderGrid(List<GridEntry> entries, boolean stagger) {
        int screenWidth = activity.getResources().getDisplayMetrics().widthPixels;
        int tilePx = (screenWidth - dp(CONTENT_PADDING_DP * 2) - (GRID_COLUMNS - 1) * dp(GRID_GAP_DP))
                / GRID_COLUMNS;
        if (tilePx <= 0) return;
        LinearLayout row = null;
        int col = 0;
        int rowIndex = 0;
        for (GridEntry entry : entries) {
            if (row == null) {
                row = new LinearLayout(activity);
                row.setOrientation(LinearLayout.HORIZONTAL);
                LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                rlp.topMargin = dp(GRID_GAP_DP);
                row.setLayoutParams(rlp);
                if (stagger) animateRow(row, rowIndex++);
                contentContainer.addView(row);
            }
            FrameLayout tile = buildTile(entry, entries);
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(tilePx, tilePx);
            if (col < GRID_COLUMNS - 1) tlp.setMarginEnd(dp(GRID_GAP_DP));
            tile.setLayoutParams(tlp);
            row.addView(tile);
            col++;
            if (col == GRID_COLUMNS) {
                col = 0;
                row = null;
            }
        }
    }

    private FrameLayout buildTile(GridEntry entry, List<GridEntry> entries) {
        FrameLayout tile = new FrameLayout(activity);
        tile.setBackgroundResource(R.drawable.bg_media_tile);
        tile.setClipToOutline(true);
        tile.setForeground(activity.getDrawable(R.drawable.fg_media_tile_ripple));
        tile.setClickable(true);
        tile.setFocusable(true);

        ImageView image = new ImageView(activity);
        image.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        image.setScaleType(ImageView.ScaleType.CENTER);
        image.setImageResource(entry.video ? R.drawable.ic_video : R.drawable.ic_image);
        image.setImageTintList(ColorStateList.valueOf(color(R.color.text_tertiary)));
        tile.addView(image);

        if (entry.video) addPlayBadge(tile);
        addTileBadge(tile, entry);
        if (!TextUtils.isEmpty(entry.source)) {
            if (entry.video) loadVideoFrame(image, entry.source);
            else loadImageThumb(image, entry.source);
        }
        tile.setOnClickListener(v -> {
            if (entry.video) openVideo(entry);
            else openPhoto(entry, entries);
        });
        return tile;
    }

    private void addPlayBadge(FrameLayout tile) {
        FrameLayout badge = new FrameLayout(activity);
        int size = dp(36);
        badge.setLayoutParams(new FrameLayout.LayoutParams(size, size, Gravity.CENTER));
        badge.setBackgroundResource(R.drawable.bg_media_play_badge);
        ImageView play = new ImageView(activity);
        play.setLayoutParams(new FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER));
        play.setImageResource(R.drawable.ic_play_outline);
        play.setImageTintList(ColorStateList.valueOf(color(R.color.white)));
        badge.addView(play);
        tile.addView(badge);
    }

    private void addTileBadge(FrameLayout tile, GridEntry entry) {
        String label = entry.gif ? GIF_BADGE
                : (entry.video ? SharedMediaUtils.formatDuration(entry.msg.durationMs) : "");
        if (TextUtils.isEmpty(label)) return;
        TextView badge = new TextView(activity);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.END);
        lp.setMarginEnd(dp(6));
        lp.bottomMargin = dp(6);
        badge.setLayoutParams(lp);
        badge.setBackgroundResource(R.drawable.bg_media_badge);
        badge.setText(label);
        badge.setTextColor(color(R.color.white));
        badge.setTextSize(11);
        badge.setPadding(dp(6), dp(2), dp(6), dp(2));
        tile.addView(badge);
    }

    private void loadImageThumb(ImageView view, String src) {
        view.setTag(src);
        final Context app = activity.getApplicationContext();
        new Thread(() -> {
            Bitmap bmp = MessageAdapter.loadThumb(app, src, THUMB_MAX_PX);
            if (bmp == null) return;
            runOnUi(() -> {
                if (!src.equals(view.getTag())) return;
                view.setImageTintList(null);
                view.setScaleType(ImageView.ScaleType.CENTER_CROP);
                view.setImageBitmap(bmp);
            });
        }, "shared-media-thumb").start();
    }

    private void loadVideoFrame(ImageView view, String src) {
        view.setTag(src);
        final Context app = activity.getApplicationContext();
        new Thread(() -> {
            Bitmap frame = null;
            MediaMetadataRetriever mmr = new MediaMetadataRetriever();
            try {
                mmr.setDataSource(app, Uri.parse(src));
                frame = mmr.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            } catch (Exception ignored) {
                // No poster frame: the ic_video placeholder stays visible.
            } finally {
                try { mmr.release(); } catch (Exception ignored) {}
            }
            if (frame == null) return;
            final Bitmap out = frame;
            runOnUi(() -> {
                if (!src.equals(view.getTag())) return;
                view.setImageTintList(null);
                view.setScaleType(ImageView.ScaleType.CENTER_CROP);
                view.setImageBitmap(out);
            });
        }, "shared-video-thumb").start();
    }

    private void openPhoto(GridEntry clicked, List<GridEntry> entries) {
        ArrayList<String> msgIds = new ArrayList<>();
        ArrayList<Integer> albumIndexes = new ArrayList<>();
        int start = 0;
        for (GridEntry e : entries) {
            if (e.video || e.msg.id == null) continue;
            if (e == clicked) start = msgIds.size();
            msgIds.add(e.msg.id);
            albumIndexes.add(e.albumIndex);
        }
        if (msgIds.isEmpty()) return;
        int[] indexes = new int[albumIndexes.size()];
        for (int i = 0; i < indexes.length; i++) indexes[i] = albumIndexes.get(i);
        Intent i = new Intent(activity, SharedMediaViewerActivity.class);
        i.putExtra(SharedMediaViewerActivity.EXTRA_PEER, roomJid);
        i.putExtra(SharedMediaViewerActivity.EXTRA_MSG_IDS, msgIds);
        i.putExtra(SharedMediaViewerActivity.EXTRA_ALBUM_INDEXES, indexes);
        i.putExtra(SharedMediaViewerActivity.EXTRA_START, start);
        try {
            activity.startActivity(i);
        } catch (Throwable t) {
            DiagLog.w("SharedMedia", "viewer start failed: " + t);
        }
    }

    private void openVideo(GridEntry entry) {
        Msg m = entry.msg;
        if (!TextUtils.isEmpty(entry.source)) {
            startVideoViewer(entry.source, localFilePath(m), m);
            return;
        }
        if (TextUtils.isEmpty(m.mediaUrl) || TextUtils.isEmpty(m.mediaKey)) {
            toast(R.string.download_failed);
            return;
        }
        toast(R.string.download_in_progress);
        final Context app = activity.getApplicationContext();
        final String name = downloadName(m);
        new Thread(() -> {
            try {
                File dir = new File(app.getCacheDir(), "shared_media/video");
                File out = MediaStore.downloadDecryptedTo(app, m.mediaUrl, m.mediaKey, name, dir, null);
                ChatStore.updateMediaLocal(m.id, out.getAbsolutePath(), Uri.fromFile(out).toString());
                m.mediaLocalPath = out.getAbsolutePath();
                String uri = Uri.fromFile(out).toString();
                runOnUi(() -> startVideoViewer(uri, out.getAbsolutePath(), m));
            } catch (Throwable t) {
                runOnUi(() -> toast(R.string.download_failed));
            }
        }, "shared-video-dl").start();
    }

    private void startVideoViewer(String uri, @Nullable String path, Msg m) {
        Intent i = new Intent(activity, VideoViewerActivity.class);
        i.putExtra(VideoViewerActivity.EXTRA_URI, uri);
        if (path != null) i.putExtra(VideoViewerActivity.EXTRA_PATH, path);
        i.putExtra(VideoViewerActivity.EXTRA_PEER, m.peer != null ? m.peer : roomJid);
        if (m.id != null) i.putExtra(VideoViewerActivity.EXTRA_MSG_ID, m.id);
        try {
            activity.startActivity(i);
        } catch (Throwable t) {
            DiagLog.w("SharedMedia", "video viewer start failed: " + t);
        }
    }

    // ---- files ----

    private void renderFiles(List<Msg> page, boolean stagger) {
        int index = 0;
        for (Msg m : page) {
            if (m == null) continue;
            LinearLayout row = buildFileRow(m);
            if (stagger) animateRow(row, index);
            index++;
            contentContainer.addView(row);
        }
    }

    private LinearLayout buildFileRow(Msg m) {
        LinearLayout row = newCardRow(68);
        row.addView(iconTile(44, fileIconRes(m), 22));

        String localPath = localFilePath(m);
        LinearLayout texts = new LinearLayout(activity);
        texts.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.setMarginStart(dp(12));
        texts.setLayoutParams(tlp);

        TextView title = new TextView(activity);
        title.setTextAppearance(R.style.TextAppearance_HG_BodyStrong);
        title.setTextColor(color(R.color.text_primary));
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        title.setText(TextUtils.isEmpty(m.fileName)
                ? activity.getString(R.string.media_file_item) : m.fileName);
        texts.addView(title);

        String ext = SharedMediaUtils.fileExtension(m.fileName).toUpperCase(Locale.ROOT);
        String size = localPath != null
                ? SharedMediaUtils.formatSize(activity, new File(localPath).length()) : "";
        String subtitle = joinNonEmpty(SEPARATOR, ext, size,
                SharedMediaUtils.formatDateShort(m.timestamp));
        if (!subtitle.isEmpty()) {
            TextView sub = new TextView(activity);
            sub.setTextAppearance(R.style.TextAppearance_HG_BodySmall);
            sub.setTextColor(color(R.color.text_secondary));
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            slp.topMargin = dp(2);
            sub.setLayoutParams(slp);
            sub.setText(subtitle);
            texts.addView(sub);
        }
        row.addView(texts);

        ImageView trailing = new ImageView(activity);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(dp(24), dp(24));
        ilp.setMarginStart(dp(8));
        trailing.setLayoutParams(ilp);
        trailing.setImageResource(localPath != null
                ? R.drawable.ic_open_outline : R.drawable.ic_download);
        trailing.setImageTintList(ColorStateList.valueOf(color(R.color.text_tertiary)));
        row.addView(trailing);

        row.setOnClickListener(v -> {
            String path = localFilePath(m);
            if (path != null) {
                openFile(m, new File(path));
                return;
            }
            if (!TextUtils.isEmpty(m.mediaUrl) && !TextUtils.isEmpty(m.mediaKey)) {
                downloadFile(m, trailing);
            }
        });
        return row;
    }

    private int fileIconRes(Msg m) {
        String ext = SharedMediaUtils.fileExtension(m.fileName);
        if (ext.equals("zip") || ext.equals("rar") || ext.equals("7z")
                || ext.equals("tar") || ext.equals("gz")) {
            return R.drawable.ic_archive;
        }
        String mime = m.mime == null ? "" : m.mime.toLowerCase(Locale.ROOT);
        if (mime.startsWith("audio/") || ext.equals("mp3") || ext.equals("m4a")
                || ext.equals("ogg") || ext.equals("wav") || ext.equals("flac")
                || ext.equals("aac") || ext.equals("opus")) {
            return R.drawable.ic_music;
        }
        return R.drawable.ic_file;
    }

    private void downloadFile(Msg m, ImageView trailingIcon) {
        toast(R.string.download_in_progress);
        final Context app = activity.getApplicationContext();
        final String name = downloadName(m);
        new Thread(() -> {
            try {
                File out = MediaStore.downloadDecryptedTo(app, m.mediaUrl, m.mediaKey, name,
                        DownloadStore.dir(app), null);
                DownloadStore.add(app, out.getName(), out.getAbsolutePath(), m.mime);
                ChatStore.updateMediaLocal(m.id, out.getAbsolutePath(), null);
                m.mediaLocalPath = out.getAbsolutePath();
                runOnUi(() -> {
                    trailingIcon.setImageResource(R.drawable.ic_open_outline);
                    Toast.makeText(activity,
                            activity.getString(R.string.download_saved_to, out.getName()),
                            Toast.LENGTH_SHORT).show();
                    openFile(m, out);
                });
            } catch (Throwable t) {
                runOnUi(() -> toast(R.string.download_failed));
            }
        }, "shared-file-dl").start();
    }

    private void openFile(Msg m, File file) {
        try {
            Uri uri = FileProvider.getUriForFile(activity,
                    activity.getPackageName() + ".fileprovider", file);
            Intent i = new Intent(Intent.ACTION_VIEW);
            String mime = TextUtils.isEmpty(m.mime) ? "*/*" : m.mime;
            i.setDataAndType(uri, mime);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            activity.startActivity(Intent.createChooser(i, activity.getString(R.string.open_file)));
        } catch (Throwable t) {
            toast(R.string.download_failed);
        }
    }

    // ---- links ----

    private void renderLinks(List<Msg> page, boolean stagger) {
        int index = 0;
        for (Msg m : page) {
            String url = LinkPreviewFetcher.firstLink(m.text);
            if (url == null) continue;
            LinearLayout row = buildLinkRow(url);
            if (stagger) animateRow(row, index);
            index++;
            contentContainer.addView(row);
        }
    }

    private LinearLayout buildLinkRow(String url) {
        LinearLayout row = newCardRow(72);

        LinearLayout left = new LinearLayout(activity);
        left.setOrientation(LinearLayout.VERTICAL);
        left.setLayoutParams(new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView domain = new TextView(activity);
        domain.setTextAppearance(R.style.TextAppearance_HG_Caption);
        domain.setTextColor(color(R.color.hg_primary_text));
        domain.setSingleLine(true);
        domain.setEllipsize(TextUtils.TruncateAt.END);
        domain.setText(SharedMediaUtils.domainFromUrl(url));
        left.addView(domain);

        TextView title = new TextView(activity);
        title.setTextAppearance(R.style.TextAppearance_HG_BodyStrong);
        title.setTextColor(color(R.color.text_primary));
        title.setMaxLines(2);
        title.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.topMargin = dp(2);
        title.setLayoutParams(tlp);
        title.setText(url);
        left.addView(title);

        TextView description = new TextView(activity);
        description.setTextAppearance(R.style.TextAppearance_HG_BodySmall);
        description.setTextColor(color(R.color.text_secondary));
        description.setMaxLines(2);
        description.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dlp.topMargin = dp(2);
        description.setLayoutParams(dlp);
        description.setVisibility(View.GONE);
        left.addView(description);
        row.addView(left);

        FrameLayout thumbWrap = new FrameLayout(activity);
        LinearLayout.LayoutParams wlp = new LinearLayout.LayoutParams(dp(64), dp(64));
        wlp.setMarginStart(dp(12));
        thumbWrap.setLayoutParams(wlp);
        thumbWrap.setBackgroundResource(R.drawable.bg_media_tile);
        thumbWrap.setClipToOutline(true);
        ImageView thumb = new ImageView(activity);
        thumb.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        thumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
        thumb.setVisibility(View.GONE);
        thumbWrap.addView(thumb);
        row.addView(thumbWrap);

        row.setOnClickListener(v -> openLink(url));
        row.setOnLongClickListener(v -> {
            copyLink(url);
            return true;
        });
        loadPreview(url, row, domain, title, description, thumb);
        return row;
    }

    private void loadPreview(String url, View row, TextView domain, TextView title,
                             TextView description, ImageView thumb) {
        LinkPreviewFetcher.fetch(url, p -> {
            if (p == null) return;
            runOnUi(() -> {
                if (row.getParent() == null) return;
                if (!TextUtils.isEmpty(p.domain)) domain.setText(p.domain);
                if (!TextUtils.isEmpty(p.title)) title.setText(p.title);
                if (!TextUtils.isEmpty(p.description)) {
                    description.setText(p.description);
                    description.setVisibility(View.VISIBLE);
                }
                if (TextUtils.isEmpty(p.image)) return;
                LinkPreviewFetcher.loadImage(p.image, PREVIEW_IMG_MAX_PX, bmp -> {
                    if (bmp == null) return;
                    runOnUi(() -> {
                        if (row.getParent() == null) return;
                        thumb.setImageBitmap(bmp);
                        thumb.setVisibility(View.VISIBLE);
                    });
                });
            });
        });
    }

    private void openLink(String url) {
        String safe = SafeUrl.normalizeExternal(url);
        if (safe == null) return;
        try {
            activity.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(safe)));
        } catch (Throwable t) {
            DiagLog.w("SharedMedia", "link open failed: " + t);
        }
    }

    private void copyLink(String url) {
        try {
            ClipboardManager cm = (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("link", url));
            toast(R.string.media_copy_link);
        } catch (Throwable t) {
            DiagLog.w("SharedMedia", "copy link failed: " + t);
        }
    }

    // ---- music / voice ----

    private void renderAudio(List<Msg> page, boolean voice, boolean stagger) {
        int index = 0;
        for (Msg m : page) {
            if (m == null) continue;
            LinearLayout row = buildAudioRow(m, voice);
            if (stagger) animateRow(row, index);
            index++;
            contentContainer.addView(row);
        }
    }

    private LinearLayout buildAudioRow(Msg m, boolean voice) {
        LinearLayout row = newCardRow(68);
        row.addView(iconTile(48, voice ? R.drawable.ic_mic : R.drawable.ic_music, 22));

        LinearLayout texts = new LinearLayout(activity);
        texts.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.setMarginStart(dp(12));
        texts.setLayoutParams(tlp);

        TextView title = new TextView(activity);
        title.setTextAppearance(R.style.TextAppearance_HG_BodyStrong);
        title.setTextColor(color(R.color.text_primary));
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        if (voice) {
            title.setText(R.string.media_voice_item);
        } else {
            String stripped = SharedMediaUtils.stripExtension(m.fileName);
            title.setText(TextUtils.isEmpty(stripped)
                    ? activity.getString(R.string.media_audio_item) : stripped);
        }
        texts.addView(title);

        String subtitle = joinNonEmpty(SEPARATOR,
                SharedMediaUtils.formatDuration(m.durationMs),
                SharedMediaUtils.formatDate(m.timestamp));
        if (!subtitle.isEmpty()) {
            TextView sub = new TextView(activity);
            sub.setTextAppearance(R.style.TextAppearance_HG_BodySmall);
            sub.setTextColor(color(R.color.text_secondary));
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            slp.topMargin = dp(2);
            sub.setLayoutParams(slp);
            sub.setText(subtitle);
            texts.addView(sub);
        }
        row.addView(texts);

        FrameLayout play = new FrameLayout(activity);
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(dp(36), dp(36));
        plp.setMarginStart(dp(8));
        play.setLayoutParams(plp);
        play.setBackgroundResource(R.drawable.bg_icon_circle);
        play.setClickable(true);
        play.setFocusable(true);
        ImageView playIcon = new ImageView(activity);
        playIcon.setLayoutParams(new FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER));
        playIcon.setImageResource(R.drawable.ic_play_outline);
        playIcon.setImageTintList(ColorStateList.valueOf(color(R.color.text_secondary)));
        play.addView(playIcon);
        row.addView(play);

        String voiceId = VOICE_ID_PREFIX + m.id;
        playButtons.put(voiceId, playIcon);
        row.setOnClickListener(v -> toggleAudio(m, voiceId));
        play.setOnClickListener(v -> toggleAudio(m, voiceId));
        return row;
    }

    private void toggleAudio(Msg m, String voiceId) {
        String path = localFilePath(m);
        if (path != null) {
            startVoice(voiceId, path);
            return;
        }
        if (TextUtils.isEmpty(m.mediaUrl) || TextUtils.isEmpty(m.mediaKey)) return;
        toast(R.string.download_in_progress);
        final Context app = activity.getApplicationContext();
        final String name = downloadName(m);
        new Thread(() -> {
            try {
                File dir = new File(app.getCacheDir(), "shared_media/audio");
                File out = MediaStore.downloadDecryptedTo(app, m.mediaUrl, m.mediaKey, name, dir, null);
                ChatStore.updateMediaLocal(m.id, out.getAbsolutePath(), null);
                m.mediaLocalPath = out.getAbsolutePath();
                runOnUi(() -> startVoice(voiceId, out.getAbsolutePath()));
            } catch (Throwable t) {
                runOnUi(() -> toast(R.string.download_failed));
            }
        }, "shared-audio-dl").start();
    }

    private void startVoice(String voiceId, String path) {
        String previousId = VoicePlayer.get().currentId();
        VoicePlayer.get().toggle(voiceId, path, voiceListener);
        updatePlayButton(previousId);
        updatePlayButton(voiceId);
    }

    private void refreshPlayButtons() {
        for (String id : playButtons.keySet()) updatePlayButton(id);
    }

    private void updatePlayButton(@Nullable String id) {
        if (id == null) return;
        ImageView icon = playButtons.get(id);
        if (icon == null) return;
        boolean playing = VoicePlayer.get().isPlaying(id);
        icon.setImageResource(playing ? R.drawable.ic_pause : R.drawable.ic_play_outline);
        icon.setImageTintList(ColorStateList.valueOf(
                color(playing ? R.color.hg_primary : R.color.text_secondary)));
    }

    // ---- shared helpers ----

    private LinearLayout newCardRow(int minHeightDp) {
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(minHeightDp));
        int pad = dp(12);
        row.setPadding(pad, pad, pad, pad);
        row.setBackgroundResource(R.drawable.bg_media_card);
        row.setClickable(true);
        row.setFocusable(true);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(8);
        row.setLayoutParams(lp);
        return row;
    }

    private FrameLayout iconTile(int sizeDp, int iconRes, int iconSizeDp) {
        FrameLayout tile = new FrameLayout(activity);
        tile.setLayoutParams(new LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp)));
        tile.setBackgroundResource(R.drawable.bg_media_icon_tile);
        ImageView icon = new ImageView(activity);
        icon.setLayoutParams(new FrameLayout.LayoutParams(dp(iconSizeDp), dp(iconSizeDp), Gravity.CENTER));
        icon.setImageResource(iconRes);
        icon.setImageTintList(ColorStateList.valueOf(color(R.color.text_secondary)));
        tile.addView(icon);
        return tile;
    }

    /** Local file for a message (mediaLocalPath first, then imageUri), or null. */
    @Nullable
    private String localFilePath(Msg m) {
        if (m == null) return null;
        File f = toLocalFile(m.mediaLocalPath);
        if (f != null && f.exists()) return f.getAbsolutePath();
        f = toLocalFile(m.imageUri);
        if (f != null && f.exists()) return f.getAbsolutePath();
        return null;
    }

    @Nullable
    private static File toLocalFile(@Nullable String raw) {
        if (TextUtils.isEmpty(raw)) return null;
        String path = raw;
        if (path.startsWith("file://")) {
            try { path = Uri.parse(path).getPath(); } catch (Exception ignored) {}
        }
        if (TextUtils.isEmpty(path) || path.startsWith("content://")
                || path.startsWith("http://") || path.startsWith("https://")) {
            return null;
        }
        return new File(path);
    }

    private String downloadName(Msg m) {
        if (!TextUtils.isEmpty(m.fileName)) return m.fileName;
        return TextUtils.isEmpty(m.mediaKind) ? FALLBACK_FILE_NAME : m.mediaKind;
    }

    private static String joinNonEmpty(String separator, String... parts) {
        StringBuilder sb = new StringBuilder();
        for (String part : parts) {
            if (part == null || part.isEmpty()) continue;
            if (sb.length() > 0) sb.append(separator);
            sb.append(part);
        }
        return sb.toString();
    }

    private void runOnUi(@NonNull Runnable action) {
        if (destroyed) return;
        mainHandler.post(() -> {
            if (destroyed) return;
            if (activity.isFinishing() || activity.isDestroyed()) return;
            action.run();
        });
    }

    private void toast(int stringRes) {
        Toast.makeText(activity, stringRes, Toast.LENGTH_SHORT).show();
    }

    private int color(int colorRes) {
        return activity.getColor(colorRes);
    }

    private int dp(int value) {
        return (int) (value * activity.getResources().getDisplayMetrics().density + 0.5f);
    }
}
