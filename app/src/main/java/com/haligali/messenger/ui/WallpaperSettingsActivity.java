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
import com.haligali.messenger.util.ChatColorStore;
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
    /** Per-chat outgoing bubble colour preset (P2-4); only edited for a chat. */
    private int draftColorPreset = ChatColorStore.PRESET_DEFAULT;
    private LinearLayout colorGrid;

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

        // Per-chat message colour: only meaningful when editing a single chat.
        colorGrid = findViewById(R.id.colorGrid);
        View colorSection = findViewById(R.id.colorSection);
        if (peer != null) {
            if (colorSection != null) colorSection.setVisibility(View.VISIBLE);
            draftColorPreset = ChatColorStore.getPreset(this, peer);
            rebuildColorGrid();
        } else if (colorSection != null) {
            colorSection.setVisibility(View.GONE);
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

    /** Builds the 3x2 grid of per-chat bubble colour swatches. */
    private void rebuildColorGrid() {
        if (colorGrid == null) return;
        colorGrid.removeAllViews();
        int columns = 3;
        LinearLayout row = null;
        for (int i = 0; i < ChatColorStore.PRESET_COUNT; i++) {
            if (i % columns == 0) {
                row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setWeightSum(columns);
                LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                if (i > 0) rlp.topMargin = dp(8);
                row.setLayoutParams(rlp);
                colorGrid.addView(row);
            }
            final int preset = i;
            LinearLayout tile = new LinearLayout(this);
            tile.setOrientation(LinearLayout.VERTICAL);
            tile.setPadding(dp(4), dp(4), dp(4), dp(4));
            tile.setBackground(swatchTileBg(preset == draftColorPreset));
            tile.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

            View swatch = new View(this);
            swatch.setLayoutParams(new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(48)));
            swatch.setBackground(ChatColorStore.swatch(this, preset));
            tile.addView(swatch);

            TextView label = new TextView(this);
            label.setText(ChatColorStore.label(preset));
            label.setTextSize(12f);
            label.setMaxLines(1);
            label.setEllipsize(android.text.TextUtils.TruncateAt.END);
            label.setGravity(android.view.Gravity.CENTER);
            label.setTextColor(androidx.core.content.ContextCompat.getColor(this, R.color.text_secondary));
            LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            llp.topMargin = dp(4);
            label.setLayoutParams(llp);
            tile.addView(label);

            tile.setOnClickListener(v -> {
                draftColorPreset = preset;
                rebuildColorGrid();
            });
            if (row != null) row.addView(tile);
        }
    }

    /** Selected swatch gets a brand outline, the rest a subtle token stroke. */
    private android.graphics.drawable.Drawable swatchTileBg(boolean selected) {
        android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable();
        g.setCornerRadius(dp(12));
        g.setColor(android.graphics.Color.TRANSPARENT);
        g.setStroke(dp(selected ? 2 : 1), selected
                ? androidx.core.content.ContextCompat.getColor(this, R.color.hg_primary)
                : com.haligali.messenger.util.ThemeColors.outline(this));
        return g;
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
        if (peer != null) ChatColorStore.setPreset(this, peer, draftColorPreset);
        int msg = ok ? (peer != null ? R.string.chat_style_saved : R.string.wallpaper_saved)
                : R.string.wallpaper_save_failed;
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
        if (ok) finish();
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }
}
