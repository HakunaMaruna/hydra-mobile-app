package com.haligali.messenger.ui;

import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;

import com.haligali.messenger.R;
import com.haligali.messenger.util.WallpaperStore;
import com.haligali.messenger.util.Str;

public class WallpaperSettingsActivity extends BaseActivity {
    public static final String EXTRA_PEER = "peer";

    private String peer;
    private ImageView previewImage;
    private FrameLayout previewFrame;

    // Draft state: nothing is written to storage until "Save".
    private int draftPreset = 0;
    private boolean draftCustom = false;
    private Uri draftUri = null;
    private String committedCustomPath = null;

    private final ActivityResultLauncher<String> pickImage =
            registerForActivityResult(new ActivityResultContracts.GetContent(), uri -> {
                if (uri == null) return;
                draftCustom = true;
                draftPreset = -1;
                draftUri = uri;
                refreshPreview();
            });

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_wallpaper_settings);
        peer = getIntent().getStringExtra(EXTRA_PEER);

        TextView title = findViewById(R.id.title);
        if (title != null) title.setText(peer == null ? Str.get(R.string.wallpaper_chats_title) : Str.get(R.string.wallpaper_chat_title));

        View back = findViewById(R.id.back);
        if (back != null) back.setOnClickListener(v -> finish());

        previewFrame = findViewById(R.id.previewFrame);
        previewImage = findViewById(R.id.previewImage);

        // Load the currently stored wallpaper into the draft.
        String spec = WallpaperStore.effectiveSpec(this, peer);
        if (spec.startsWith("custom:")) {
            draftCustom = true;
            draftPreset = -1;
            committedCustomPath = spec.substring("custom:".length()).trim();
        } else {
            draftCustom = false;
            draftUri = null;
            committedCustomPath = null;
            draftPreset = WallpaperStore.effectivePreset(this, peer);
            if (draftPreset < 0) draftPreset = 0;
        }

        LinearLayout grid = findViewById(R.id.presetGrid);
        String[] labels = WallpaperStore.presetLabels();
        int columns = 3;
        LinearLayout row = null;
        for (int i = 0; i < WallpaperStore.PRESET_COUNT; i++) {
            if (i % columns == 0) {
                row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setWeightSum(columns);
                LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                if (i > 0) rlp.topMargin = dp(8);
                row.setLayoutParams(rlp);
                if (grid != null) grid.addView(row);
            }
            final int preset = i;
            LinearLayout tile = new LinearLayout(this);
            tile.setOrientation(LinearLayout.VERTICAL);
            tile.setPadding(dp(4), dp(4), dp(4), dp(4));
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            tile.setLayoutParams(tlp);

            ImageView swatch = new ImageView(this);
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(96));
            swatch.setLayoutParams(slp);
            swatch.setScaleType(ImageView.ScaleType.CENTER_CROP);
            int imageRes = WallpaperStore.imageResForPreset(preset);
            if (imageRes != 0) {
                swatch.setImageResource(imageRes);
                swatch.setScaleType(ImageView.ScaleType.CENTER_CROP);
            } else {
                swatch.setBackground(WallpaperStore.presetDrawable(this, preset));
            }

            TextView label = new TextView(this);
            label.setText(labels[i]);
            label.setTextSize(12f);
            label.setMaxLines(1);
            label.setEllipsize(android.text.TextUtils.TruncateAt.END);
            label.setGravity(android.view.Gravity.CENTER);
            LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            llp.topMargin = dp(4);
            label.setLayoutParams(llp);

            tile.addView(swatch);
            tile.addView(label);
            tile.setOnClickListener(v -> {
                draftCustom = false;
                draftUri = null;
                draftPreset = preset;
                refreshPreview();
            });
            if (row != null) row.addView(tile);
        }

        View pick = findViewById(R.id.pickWallpaper);
        if (pick != null) pick.setOnClickListener(v -> pickImage.launch("image/*"));
        View reset = findViewById(R.id.resetWallpaper);
        if (reset != null) reset.setOnClickListener(v -> {
            draftCustom = false;
            draftUri = null;
            draftPreset = 0;
            refreshPreview();
        });
        View save = findViewById(R.id.saveWallpaper);
        if (save != null) save.setOnClickListener(v -> saveDraft());

        refreshPreview();
    }

    private void refreshPreview() {
        if (previewFrame == null) return;
        if (draftCustom) {
            if (draftUri != null) {
                previewImage.setImageURI(draftUri);
                previewImage.setVisibility(View.VISIBLE);
                previewFrame.setBackgroundColor(android.graphics.Color.TRANSPARENT);
            } else if (committedCustomPath != null && !committedCustomPath.isEmpty()) {
                WallpaperStore.applySpec(this, "custom:" + committedCustomPath, previewFrame, previewImage);
            } else {
                previewImage.setImageResource(R.drawable.wallpaper_default);
                previewImage.setScaleType(ImageView.ScaleType.CENTER_CROP);
                previewImage.setVisibility(View.VISIBLE);
                previewFrame.setBackground(null);
                previewFrame.setBackgroundColor(android.graphics.Color.TRANSPARENT);
            }
        } else if (WallpaperStore.isImagePreset(draftPreset)) {
            previewImage.setImageResource(WallpaperStore.imageResForPreset(draftPreset));
            previewImage.setScaleType(ImageView.ScaleType.CENTER_CROP);
            previewImage.setVisibility(View.VISIBLE);
            previewFrame.setBackground(null);
            previewFrame.setBackgroundColor(android.graphics.Color.TRANSPARENT);
        } else {
            previewImage.setVisibility(View.GONE);
            previewImage.setImageDrawable(null);
            previewFrame.setBackground(WallpaperStore.presetDrawable(this, draftPreset));
        }
    }

    private void saveDraft() {
        boolean ok = true;
        if (draftCustom) {
            if (draftUri != null) {
                ok = WallpaperStore.setCustom(this, peer, draftUri);
            }
            // If draftUri is null, the already stored custom wallpaper stays as is.
        } else {
            WallpaperStore.setPreset(this, peer, draftPreset);
        }
        Toast.makeText(this, ok ? Str.get(R.string.wallpaper_saved) : Str.get(R.string.wallpaper_save_failed), Toast.LENGTH_SHORT).show();
        if (ok) finish();
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }
}
