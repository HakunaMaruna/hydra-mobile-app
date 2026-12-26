package com.haligali.messenger.ui;

import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.net.Uri;
import android.os.Bundle;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.exifinterface.media.ExifInterface;

import com.haligali.messenger.R;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;

/**
 * Telegram-style profile photo cropper: pick the visible square area with drag
 * and pinch, then return a JPEG file path in {@link #EXTRA_OUT_PATH}.
 */
public class AvatarCropActivity extends BaseActivity {
    public static final String EXTRA_URI = "crop_uri";
    public static final String EXTRA_OUT_PATH = "crop_out_path";

    private AvatarCropView cropView;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_avatar_crop);
        cropView = findViewById(R.id.cropView);
        findViewById(R.id.cropCancel).setOnClickListener(v -> {
            setResult(RESULT_CANCELED);
            finish();
        });
        findViewById(R.id.cropDone).setOnClickListener(v -> saveAndFinish());

        String uriStr = getIntent() == null ? null : getIntent().getStringExtra(EXTRA_URI);
        if (uriStr == null || uriStr.isEmpty()) {
            setResult(RESULT_CANCELED);
            finish();
            return;
        }
        new Thread(() -> {
            Bitmap bmp = decodeRotated(Uri.parse(uriStr), 1024);
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (bmp == null) {
                    Toast.makeText(this, R.string.photo_failed, Toast.LENGTH_SHORT).show();
                    setResult(RESULT_CANCELED);
                    finish();
                } else {
                    cropView.setBitmap(bmp);
                }
            });
        }, "avatar-crop-decode").start();
    }

    private void saveAndFinish() {
        new Thread(() -> {
            Bitmap out = cropView.crop(512);
            String path = null;
            if (out != null) {
                try {
                    File dir = new File(getCacheDir(), "avatar_crop");
                    if (!dir.exists()) dir.mkdirs();
                    File f = new File(dir, "crop_" + System.currentTimeMillis() + ".jpg");
                    try (FileOutputStream os = new FileOutputStream(f)) {
                        if (out.compress(Bitmap.CompressFormat.JPEG, 90, os)) {
                            os.flush();
                            path = f.getAbsolutePath();
                        }
                    }
                    out.recycle();
                } catch (Exception ignored) {}
            }
            final String resultPath = path;
            runOnUiThread(() -> {
                if (resultPath == null) {
                    Toast.makeText(this, R.string.photo_failed, Toast.LENGTH_SHORT).show();
                    return;
                }
                Intent data = new Intent();
                data.putExtra(EXTRA_OUT_PATH, resultPath);
                setResult(RESULT_OK, data);
                finish();
            });
        }, "avatar-crop-save").start();
    }

    @Nullable
    private Bitmap decodeRotated(Uri uri, int max) {
        try {
            byte[] raw;
            try (InputStream in = getContentResolver().openInputStream(uri)) {
                if (in == null) return null;
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[16 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
                raw = bos.toByteArray();
            }
            if (raw.length == 0) return null;
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(raw, 0, raw.length, o);
            int sample = 1;
            while (o.outWidth / sample > max || o.outHeight / sample > max) sample *= 2;
            BitmapFactory.Options o2 = new BitmapFactory.Options();
            o2.inSampleSize = Math.max(1, sample);
            o2.inPreferredConfig = Bitmap.Config.ARGB_8888;
            Bitmap bmp = BitmapFactory.decodeByteArray(raw, 0, raw.length, o2);
            if (bmp == null) return null;
            int rotation = 0;
            try {
                ExifInterface exif = new ExifInterface(new ByteArrayInputStream(raw));
                int orient = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
                if (orient == ExifInterface.ORIENTATION_ROTATE_90) rotation = 90;
                else if (orient == ExifInterface.ORIENTATION_ROTATE_180) rotation = 180;
                else if (orient == ExifInterface.ORIENTATION_ROTATE_270) rotation = 270;
            } catch (Exception ignored) {}
            if (rotation != 0) {
                Matrix m = new Matrix();
                m.postRotate(rotation);
                Bitmap rotated = Bitmap.createBitmap(bmp, 0, 0, bmp.getWidth(), bmp.getHeight(), m, true);
                if (rotated != bmp) bmp.recycle();
                bmp = rotated;
            }
            return bmp;
        } catch (Throwable t) {
            return null;
        }
    }
}
