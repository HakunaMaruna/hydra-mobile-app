package com.haligali.messenger.ui;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.View;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.TextView;

import androidx.annotation.Nullable;

import com.haligali.messenger.R;
import com.haligali.messenger.data.ChatStore;
import com.haligali.messenger.model.Msg;
import com.haligali.messenger.util.MediaStore;

import java.io.File;
import java.io.InputStream;
import java.util.ArrayList;

/**
 * Fullscreen photo viewer for the group/channel shared-media grid. Shows a
 * flattened list of photos (single image messages and album items) and pages
 * between them with a horizontal swipe; tap or back closes the viewer.
 * Missing remote items are downloaded on demand and polled until local.
 */
public class SharedMediaViewerActivity extends BaseActivity {
    public static final String EXTRA_PEER = "peer";
    /** ArrayList&lt;String&gt; of message ids, aligned with {@link #EXTRA_ALBUM_INDEXES}. */
    public static final String EXTRA_MSG_IDS = "msg_ids";
    /** Per-entry album index: -1 for a single image message, &gt;= 0 for an album item. */
    public static final String EXTRA_ALBUM_INDEXES = "album_indexes";
    public static final String EXTRA_START = "start";

    private static final int MAX_BITMAP_PX = 1600;
    private static final int MAX_SAMPLE_SIZE = 32;
    private static final float FLING_MIN_DX = 120f;
    private static final float FLING_MIN_VELOCITY = 200f;
    private static final long POLL_FIRST_DELAY_MS = 300;
    private static final long POLL_RETRY_DELAY_MS = 350;

    private String peer;
    private ArrayList<String> msgIds;
    private int[] albumIndexes;
    private int index;
    private ImageView photoView;
    private ProgressBar progressView;
    private TextView titleView;
    private TextView counterView;
    private final Handler handler = new Handler(Looper.getMainLooper());

    /**
     * Polls the current entry until its downloaded copy lands locally. Uses a
     * fresh {@link Msg} each tick because the downloader persists results through
     * the store, and stops when the entry has no downloadable remote source.
     */
    private final Runnable poll = new Runnable() {
        @Override public void run() {
            if (isFinishing() || isDestroyed()) return;
            Msg m = currentMsg();
            if (m == null) { finish(); return; }
            if (localSource(m, albumIndexes[index]) != null) {
                show(index);
                return;
            }
            if (!hasRemoteSource(m, albumIndexes[index])) {
                progressView.setVisibility(View.GONE);
                return;
            }
            handler.postDelayed(this, POLL_RETRY_DELAY_MS);
        }
    };

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ChatStore.init(getApplicationContext());
        peer = getIntent().getStringExtra(EXTRA_PEER);
        msgIds = getIntent().getStringArrayListExtra(EXTRA_MSG_IDS);
        albumIndexes = getIntent().getIntArrayExtra(EXTRA_ALBUM_INDEXES);
        int start = getIntent().getIntExtra(EXTRA_START, 0);
        if (peer == null || peer.isEmpty() || msgIds == null || msgIds.isEmpty()
                || albumIndexes == null || albumIndexes.length != msgIds.size()) {
            finish();
            return;
        }
        index = Math.max(0, Math.min(start, msgIds.size() - 1));

        setContentView(R.layout.activity_shared_media_viewer);
        photoView = findViewById(R.id.viewerPhoto);
        progressView = findViewById(R.id.viewerProgress);
        titleView = findViewById(R.id.viewerTitle);
        counterView = findViewById(R.id.viewerCounter);
        titleView.setText(R.string.media_preview_photo);
        findViewById(R.id.viewerBack).setOnClickListener(v -> finish());

        GestureDetector detector = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onFling(MotionEvent e1, MotionEvent e2, float velocityX, float velocityY) {
                if (e1 == null || e2 == null) return false;
                float dx = e2.getX() - e1.getX();
                if (Math.abs(dx) < FLING_MIN_DX || Math.abs(velocityX) < FLING_MIN_VELOCITY) return false;
                if (dx < 0) show(index + 1); else show(index - 1);
                return true;
            }
            @Override public boolean onSingleTapUp(MotionEvent e) {
                finish();
                return true;
            }
        });
        photoView.setOnTouchListener((v, e) -> detector.onTouchEvent(e));
        show(index);
    }

    @Nullable private Msg currentMsg() {
        if (msgIds == null || index < 0 || index >= msgIds.size()) return null;
        String id = msgIds.get(index);
        if (peer == null || id == null) return null;
        return ChatStore.getMessage(peer, id);
    }

    private void show(int i) {
        Msg m = currentMsg();
        int n = msgIds.size();
        if (m == null) { finish(); return; }
        index = Math.max(0, Math.min(i, n - 1));
        handler.removeCallbacks(poll);
        int albumIndex = albumIndexes[index];
        String local = localSource(m, albumIndex);
        if (local != null) {
            Bitmap bmp = decodeLocal(this, local);
            if (bmp != null) {
                photoView.setImageBitmap(bmp);
            } else {
                photoView.setImageResource(R.drawable.ic_image);
            }
            progressView.setVisibility(View.GONE);
        } else {
            photoView.setImageDrawable(null);
            if (hasRemoteSource(m, albumIndex)) {
                progressView.setVisibility(View.VISIBLE);
                if (albumIndex >= 0) MediaStore.downloadAlbumAsync(this, m);
                else MediaStore.downloadSingleAsync(this, m);
                handler.postDelayed(poll, POLL_FIRST_DELAY_MS);
            } else {
                progressView.setVisibility(View.GONE);
            }
        }
        if (n > 1) {
            counterView.setVisibility(View.VISIBLE);
            counterView.setText((index + 1) + " / " + n);
        } else {
            counterView.setVisibility(View.GONE);
        }
    }

    /**
     * Usable local source (path or URI) for the given entry, or null.
     * Album items come from the message's album local list; a single image is
     * resolved from {@code mediaLocalPath} first, then {@code imageUri}.
     */
    @Nullable private String localSource(@Nullable Msg m, int albumIndex) {
        if (m == null) return null;
        if (albumIndex >= 0) return MediaStore.albumLocalSource(this, m, albumIndex);
        if (MediaStore.albumLocalValid(this, m.mediaLocalPath)) return m.mediaLocalPath;
        String uri = m.imageUri;
        if (uri == null || uri.isEmpty()) return null;
        if (uri.startsWith("content://") || uri.startsWith("file://")) return uri;
        return MediaStore.albumLocalValid(this, uri) ? uri : null;
    }

    /** True when the entry has a downloadable remote source (not a local content URI). */
    private boolean hasRemoteSource(@Nullable Msg m, int albumIndex) {
        if (m == null) return false;
        if (albumIndex >= 0) {
            if (m.albumMediaUrls == null || albumIndex >= m.albumMediaUrls.size()) return false;
            String url = m.albumMediaUrls.get(albumIndex);
            String key = m.albumMediaKeys != null && albumIndex < m.albumMediaKeys.size()
                    ? m.albumMediaKeys.get(albumIndex) : null;
            return url != null && key != null && !key.isEmpty() && !url.startsWith("content://");
        }
        return m.mediaUrl != null && m.mediaKey != null && !m.mediaKey.isEmpty()
                && !m.mediaUrl.startsWith("content://");
    }

    /** Decodes a local image downscaled to at most {@link #MAX_BITMAP_PX} on its long side. */
    @Nullable private static Bitmap decodeLocal(android.content.Context ctx, String src) {
        try {
            Uri uri = src.startsWith("content://") || src.startsWith("file://")
                    ? Uri.parse(src) : Uri.fromFile(new File(src));
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            InputStream in = open(ctx, uri);
            if (in == null) return null;
            try { BitmapFactory.decodeStream(in, null, bounds); } finally { try { in.close(); } catch (Exception ignored) {} }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
            int sample = 1;
            while ((bounds.outWidth / sample > MAX_BITMAP_PX || bounds.outHeight / sample > MAX_BITMAP_PX)
                    && sample < MAX_SAMPLE_SIZE) sample *= 2;
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            in = open(ctx, uri);
            if (in == null) return null;
            try { return BitmapFactory.decodeStream(in, null, opts); }
            finally { try { in.close(); } catch (Exception ignored) {} }
        } catch (Exception ignored) {
            return null;
        }
    }

    @Nullable private static InputStream open(android.content.Context ctx, Uri uri) {
        try {
            if ("file".equals(uri.getScheme()) || uri.getScheme() == null) {
                return new java.io.FileInputStream(new File(uri.getPath()));
            }
            return ctx.getContentResolver().openInputStream(uri);
        } catch (Exception ignored) {
            return null;
        }
    }

    @Override protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }
}
