package com.haligali.messenger.ui;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Bundle;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.View;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;

import com.haligali.messenger.R;
import com.haligali.messenger.XmppManager;
import com.haligali.messenger.util.AvatarStore;
import com.haligali.messenger.util.GifDrawable;

import java.io.File;
import java.io.FileInputStream;
import java.util.List;

/**
 * Fullscreen profile-photo gallery (Telegram-style): the current photo
 * first, then every earlier photo this client has seen for the user
 * (see {@link AvatarStore#history}). Opened by tapping another user's
 * photo in their profile or their sender header in a group/comment.
 * Swipe or tap edges to page; tap the photo to close.
 */
public class ProfilePhotoViewerActivity extends BaseActivity {
    public static final String EXTRA_JID = "jid";
    public static final String EXTRA_TITLE = "title";

    public static void start(@NonNull Context ctx, @NonNull String jid) {
        start(ctx, jid, null);
    }

    public static void start(@Nullable Context ctx, @Nullable String jid, @Nullable String title) {
        if (ctx == null || jid == null || jid.isEmpty()) return;
        Intent i = new Intent(ctx, ProfilePhotoViewerActivity.class);
        i.putExtra(EXTRA_JID, jid);
        if (title != null && !title.isEmpty()) i.putExtra(EXTRA_TITLE, title);
        if (!(ctx instanceof android.app.Activity)) i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        ctx.startActivity(i);
    }

    private List<File> files;
    private int sysRes;
    private int index;
    private ImageView photoView;
    private TextView counterView;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_profile_photo);

        String jid = getIntent().getStringExtra(EXTRA_JID);
        String title = getIntent().getStringExtra(EXTRA_TITLE);
        if (jid == null) jid = "";
        if (title == null || title.isEmpty()) title = XmppManager.displayName(jid);

        files = AvatarStore.history(this, jid);
        sysRes = AvatarStore.systemBotAvatarRes(jid);
        if (files.isEmpty() && sysRes == 0) {
            // Nothing to show (no photo ever seen): don't open an empty screen.
            finish();
            return;
        }

        photoView = findViewById(R.id.photo);
        counterView = findViewById(R.id.photoCounter);
        ((TextView) findViewById(R.id.photoTitle)).setText(title);
        findViewById(R.id.photoBack).setOnClickListener(v -> finish());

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

        show(0);
    }

    private int count() {
        return files == null || files.isEmpty() ? (sysRes != 0 ? 1 : 0) : files.size();
    }

    private void show(int i) {
        int n = count();
        if (n == 0) return;
        index = Math.max(0, Math.min(i, n - 1));
        if (files != null && !files.isEmpty()) {
            File f = files.get(index);
            byte[] raw = readFile(f);
            boolean gif = f.getName().endsWith(".gif") || AvatarStore.isGifBytes(raw);
            if (gif) {
                try {
                    photoView.setImageDrawable(new GifDrawable(raw));
                } catch (Throwable t) {
                    Bitmap bmp = decodeSampled(f);
                    if (bmp != null) photoView.setImageBitmap(bmp);
                }
            } else {
                Bitmap bmp = decodeSampled(f);
                if (bmp != null) photoView.setImageBitmap(bmp);
            }
        } else if (sysRes != 0) {
            photoView.setImageResource(sysRes);
        }
        if (n > 1) {
            counterView.setVisibility(View.VISIBLE);
            counterView.setText((index + 1) + " / " + n);
        } else {
            counterView.setVisibility(View.GONE);
        }
    }

    private static byte[] readFile(File f) {
        try (FileInputStream in = new FileInputStream(f)) {
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toByteArray();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Bitmap decodeSampled(File f) {
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(f.getAbsolutePath(), o);
            int sample = 1;
            while ((o.outWidth / sample > 1600 || o.outHeight / sample > 1600) && sample < 32) {
                sample *= 2;
            }
            o.inJustDecodeBounds = false;
            o.inSampleSize = sample;
            return BitmapFactory.decodeFile(f.getAbsolutePath(), o);
        } catch (Throwable ignored) {
            return null;
        }
    }
}
