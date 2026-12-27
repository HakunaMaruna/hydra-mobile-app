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
import java.util.List;

/**
 * In-app fullscreen album viewer (Telegram-style). Shows cached/decrypted
 * photos for one album message; remote encrypted items are downloaded on
 * demand and paged with a horizontal swipe.
 */
public class AlbumViewerActivity extends BaseActivity {
    public static final String EXTRA_PEER = "peer";
    public static final String EXTRA_MSG_ID = "msg_id";
    public static final String EXTRA_INDEX = "index";

    private String peer;
    private String msgId;
    private int index;
    private ImageView photoView;
    private ProgressBar progressView;
    private TextView counterView;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable poll = new Runnable() {
        @Override public void run() {
            if (isFinishing() || isDestroyed()) return;
            Msg m = current();
            if (m == null) { finish(); return; }
            if (MediaStore.albumLocalSource(AlbumViewerActivity.this, m, index) != null) {
                show(index);
                return;
            }
            handler.postDelayed(this, 350);
        }
    };

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ChatStore.init(getApplicationContext());
        peer = getIntent().getStringExtra(EXTRA_PEER);
        msgId = getIntent().getStringExtra(EXTRA_MSG_ID);
        index = Math.max(0, getIntent().getIntExtra(EXTRA_INDEX, 0));
        Msg m = current();
        if (m == null || m.albumMediaUrls == null || m.albumMediaUrls.isEmpty()) {
            finish();
            return;
        }
        setContentView(R.layout.activity_album_viewer);
        photoView = findViewById(R.id.albumPhoto);
        progressView = findViewById(R.id.albumProgress);
        counterView = findViewById(R.id.albumCounter);
        findViewById(R.id.albumBack).setOnClickListener(v -> finish());

        GestureDetector detector = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onFling(MotionEvent e1, MotionEvent e2, float velocityX, float velocityY) {
                if (e1 == null || e2 == null) return false;
                float dx = e2.getX() - e1.getX();
                if (Math.abs(dx) < 120f || Math.abs(velocityX) < 200f) return false;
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

    @Nullable private Msg current() {
        if (peer == null || msgId == null) return null;
        return ChatStore.getMessage(peer, msgId);
    }

    private int count() {
        Msg m = current();
        return m == null || m.albumMediaUrls == null ? 0 : m.albumMediaUrls.size();
    }

    private void show(int i) {
        Msg m = current();
        int n = count();
        if (m == null || n == 0) { finish(); return; }
        index = Math.max(0, Math.min(i, n - 1));
        handler.removeCallbacks(poll);
        String local = MediaStore.albumLocalSource(this, m, index);
        if (local != null) {
            Bitmap bmp = decodeLocal(this, local);
            if (bmp != null) {
                photoView.setImageBitmap(bmp);
                progressView.setVisibility(View.GONE);
            } else {
                photoView.setImageResource(R.drawable.ic_image);
                progressView.setVisibility(View.GONE);
            }
        } else {
            photoView.setImageDrawable(null);
            String url = index < m.albumMediaUrls.size() ? m.albumMediaUrls.get(index) : null;
            String key = m.albumMediaKeys != null && index < m.albumMediaKeys.size()
                    ? m.albumMediaKeys.get(index) : null;
            if (url != null && key != null && !key.isEmpty() && !url.startsWith("content://")) {
                progressView.setVisibility(View.VISIBLE);
                MediaStore.downloadAlbumAsync(this, m);
                handler.postDelayed(poll, 300);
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

    @Nullable private static Bitmap decodeLocal(android.content.Context ctx, String src) {
        try {
            Uri uri = src.startsWith("content://") || src.startsWith("file://")
                    ? Uri.parse(src) : Uri.fromFile(new File(src));
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            InputStream in = open(ctx, uri);
            if (in == null) return null;
            try { BitmapFactory.decodeStream(in, null, o); } finally { try { in.close(); } catch (Exception ignored) {} }
            if (o.outWidth <= 0 || o.outHeight <= 0) return null;
            int sample = 1;
            while ((o.outWidth / sample > 1600 || o.outHeight / sample > 1600) && sample < 32) sample *= 2;
            BitmapFactory.Options o2 = new BitmapFactory.Options();
            o2.inSampleSize = sample;
            in = open(ctx, uri);
            if (in == null) return null;
            try { return BitmapFactory.decodeStream(in, null, o2); }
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
