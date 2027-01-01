package com.haligali.messenger.ui;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import android.app.Activity;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.GridLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.core.content.ContextCompat;

import com.haligali.messenger.R;
import com.haligali.messenger.util.DiagLog;
import com.haligali.messenger.util.MediaStore;
import com.haligali.messenger.util.StickerStore;

import java.util.List;

/**
 * Sticker-pack preview shared by chat cards, deep links and the standalone
 * sticker screen. Shows the pack name, description, preview grid, install
 * count and an install button.
 */
public final class StickerPreview {

    private StickerPreview() {}

    /** Resolve a link (server id or inline manifest) and show the preview. */
    public static void showLink(@Nullable final Activity activity, @NonNull final String link, @NonNull final Runnable onInstalled) {
        if (activity == null || activity.isFinishing()) return;
        StickerStore.Pack inline = StickerStore.fromDeepLinkInline(link);
        if (inline != null) {
            present(activity, inline, onInstalled);
            return;
        }
        final AlertDialog loading = loadingDialog(activity);
        loading.show();
        new Thread(() -> {
            final StickerStore.Pack pack = StickerStore.fromDeepLink(link);
            activity.runOnUiThread(() -> {
                dismiss(loading);
                if (activity.isFinishing()) return;
                if (pack == null) {
                    Toast.makeText(activity, R.string.pack_failed, Toast.LENGTH_SHORT).show();
                    return;
                }
                present(activity, pack, onInstalled);
            });
        }, "pack-preview").start();
    }

    /** Show the preview for an already resolved pack. */
    public static void present(@Nullable final Activity activity, @Nullable final StickerStore.Pack pack,
                               @Nullable final Runnable onInstalled) {
        if (activity == null || pack == null) return;
        View v = activity.getLayoutInflater().inflate(R.layout.dialog_sticker_pack_preview, null, false);
        final TextView nameView = v.findViewById(R.id.packDialogName);
        final TextView countView = v.findViewById(R.id.packDialogCount);
        final TextView descView = v.findViewById(R.id.packDialogDesc);
        final GridLayout grid = v.findViewById(R.id.packDialogGrid);
        final Button install = v.findViewById(R.id.packDialogInstall);

        nameView.setText(pack.name);
        String description = pack.description;
        if (description == null || description.trim().isEmpty()) {
            description = activity.getString(R.string.sticker_pack_default_desc, pack.items.size());
        }
        if (descView != null) {
            descView.setText(description);
            descView.setVisibility(View.VISIBLE);
        }
        countView.setText(stats(activity, pack));
        fillGrid(activity, grid, pack.items, 12, dp(activity, 60));

        final boolean installed = isInstalled(activity, pack);
        install.setText(installed ? R.string.sticker_pack_installed_short : R.string.sticker_pack_install);
        install.setEnabled(!installed);
        if (installed) install.setAlpha(0.6f);

        final AlertDialog dlg = com.haligali.messenger.ui.modal.AppDialogs.builder(activity).setView(v).create();
        if (dlg.getWindow() != null) {
            dlg.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        }
        v.findViewById(R.id.packDialogCancel).setOnClickListener(x -> dlg.dismiss());
        android.view.View previewClose = v.findViewById(R.id.packPreviewClose);
        if (previewClose != null) previewClose.setOnClickListener(x -> dlg.dismiss());
        install.setOnClickListener(x -> {
            boolean ok = StickerStore.addPack(activity.getApplicationContext(), pack);
            if (!ok) {
                Toast.makeText(activity, R.string.pack_failed, Toast.LENGTH_SHORT).show();
                return;
            }
            DiagLog.i("STICKER", "installed from preview name=" + pack.name
                    + " id=" + pack.id + " items=" + pack.items.size());
            Toast.makeText(activity, R.string.sticker_pack_installed, Toast.LENGTH_SHORT).show();
            if (pack.id != null && !pack.id.trim().isEmpty()) {
                final String id = pack.id;
                final String name = pack.name;
                new Thread(() -> {
                    int installs = StickerStore.reportInstall(id);
                    if (installs >= 0) {
                        pack.installs = installs;
                        StickerStore.updatePackMeta(activity.getApplicationContext(),
                                name, id, pack.description, installs);
                    }
                    // Multi-device: register install for this user on server.
                    try {
                        com.haligali.messenger.XmppManager xm = com.haligali.messenger.XmppManager.get(activity);
                        if (xm != null) {
                            StickerStore.reportUserInstall(activity.getApplicationContext(),
                                    xm.ownBareJid(), id);
                        }
                    } catch (Throwable ignored) {}
                    activity.runOnUiThread(() -> {
                        countView.setText(stats(activity, pack));
                        install.setText(R.string.sticker_pack_installed_short);
                        install.setEnabled(false);
                        install.setAlpha(0.6f);
                    });
                }, "pack-install-count").start();
            } else {
                install.setText(R.string.sticker_pack_installed_short);
                install.setEnabled(false);
                install.setAlpha(0.6f);
            }
            if (onInstalled != null) onInstalled.run();
        });
        dlg.show();
        if (dlg.getWindow() != null) {
            int w = (int) (activity.getResources().getDisplayMetrics().widthPixels * 0.92f);
            dlg.getWindow().setLayout(w, LinearLayout.LayoutParams.WRAP_CONTENT);
        }
    }

    /** "N стикеров · M установок" line. */
    @NonNull public static String stats(@NonNull Context ctx, @NonNull StickerStore.Pack pack) {
        String count = ctx.getString(R.string.sticker_pack_subtitle, pack.items.size());
        if (pack.author != null && !pack.author.trim().isEmpty()) {
            String at = com.haligali.messenger.util.Usernames.atName(pack.author);
            count += " · " + ctx.getString(R.string.sticker_pack_author,
                    at.isEmpty() ? pack.author : at);
        }
        if (pack.installs > 0) {
            count += " · " + ctx.getString(R.string.sticker_pack_installs, pack.installs);
        }
        return count;
    }

    public static boolean isInstalled(@NonNull Context ctx, @Nullable StickerStore.Pack pack) {
        if (pack == null) return false;
        try {
            for (StickerStore.Pack p : StickerStore.packs(ctx)) {
                if (pack.id != null && !pack.id.trim().isEmpty()
                        && pack.id.equals(p.id)) return true;
                if (p.name != null && p.name.equalsIgnoreCase(pack.name)) return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    public static void fillGrid(@NonNull Context ctx, @Nullable GridLayout grid, @Nullable List<StickerStore.Sticker> items,
                                int max, int cellPx) {
        if (grid == null) return;
        grid.removeAllViews();
        if (items == null) return;
        int shown = 0;
        for (final StickerStore.Sticker st : items) {
            if (st == null || shown >= max) continue;
            shown++;
            if ("emoji".equals(st.type) && st.value != null) {
                TextView tv = new TextView(ctx);
                tv.setText(st.value);
                tv.setTextSize(30);
                tv.setGravity(Gravity.CENTER);
                GridLayout.LayoutParams lp = new GridLayout.LayoutParams();
                lp.width = cellPx;
                lp.height = cellPx;
                lp.setMargins(dp(ctx, 4), dp(ctx, 4), dp(ctx, 4), dp(ctx, 4));
                tv.setLayoutParams(lp);
                grid.addView(tv);
                continue;
            }
            ImageView iv = new ImageView(ctx);
            iv.setAdjustViewBounds(true);
            iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
            GridLayout.LayoutParams lp = new GridLayout.LayoutParams();
            lp.width = cellPx;
            lp.height = cellPx;
            lp.setMargins(dp(ctx, 4), dp(ctx, 4), dp(ctx, 4), dp(ctx, 4));
            iv.setLayoutParams(lp);
            if (st.value != null && st.url == null) {
                int rid = ctx.getResources().getIdentifier(st.value, "drawable", ctx.getPackageName());
                if (rid != 0) iv.setImageResource(rid);
            } else if (st.url != null) {
                loadImage(ctx, iv, st.url, st.key);
            }
            grid.addView(iv);
        }
    }

    public static void loadImage(@NonNull final Context ctx, @NonNull final ImageView iv,
                                 @NonNull final String url, @Nullable final String key) {
        new Thread(() -> {
            Bitmap bmp = null;
            try {
                java.io.File f;
                if (key != null && !key.isEmpty()) {
                    f = MediaStore.downloadDecrypted(ctx, url, key, "sticker");
                } else {
                    java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
                    c.setConnectTimeout(8000);
                    c.setReadTimeout(8000);
                    java.io.InputStream in = c.getInputStream();
                    java.io.File dir = new java.io.File(ctx.getCacheDir(), "stickers");
                    //noinspection ResultOfMethodCallIgnored
                    dir.mkdirs();
                    java.io.File out = new java.io.File(dir, Math.abs(url.hashCode()) + ".img");
                    if (!out.exists()) {
                        try (java.io.FileOutputStream fos = new java.io.FileOutputStream(out)) {
                            byte[] buf = new byte[8192];
                            int n;
                            while ((n = in.read(buf)) >= 0) fos.write(buf, 0, n);
                        }
                    }
                    in.close();
                    f = out;
                }
                if (f != null) bmp = BitmapFactory.decodeFile(f.getAbsolutePath());
            } catch (Throwable ignored) {}
            final Bitmap result = bmp;
            if (result != null) iv.post(() -> iv.setImageBitmap(result));
        }, "sticker-load").start();
    }

    @NonNull public static AlertDialog loadingDialog(@NonNull Activity activity) {
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER);
        int pad = dp(activity, 22);
        box.setPadding(pad, pad, pad, pad);
        box.setBackgroundResource(R.drawable.bg_glass_dialog);

        ProgressBar bar = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
        bar.setIndeterminate(true);
        bar.setIndeterminateTintList(ColorStateList.valueOf(
                ContextCompat.getColor(activity, R.color.hg_primary)));
        box.addView(bar, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(activity, 6)));

        TextView tv = new TextView(activity);
        tv.setText(R.string.sticker_pack_loading);
        tv.setTextColor(ContextCompat.getColor(activity, R.color.text_secondary));
        tv.setTextSize(15);
        tv.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(activity, 12);
        box.addView(tv, lp);

        AlertDialog dlg = com.haligali.messenger.ui.modal.AppDialogs.builder(activity).setView(box).create();
        if (dlg.getWindow() != null) {
            dlg.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        }
        dlg.setCancelable(false);
        return dlg;
    }

    public static void dismiss(@Nullable AlertDialog dlg) {
        try {
            if (dlg != null && dlg.isShowing()) dlg.dismiss();
        } catch (Throwable ignored) {}
    }

    public static int dp(@NonNull Context ctx, int v) {
        return (int) (v * ctx.getResources().getDisplayMetrics().density);
    }
}
