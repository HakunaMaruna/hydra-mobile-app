package com.haligali.messenger.ui;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;

import com.haligali.messenger.R;
import com.haligali.messenger.ui.modal.AppDialogs;
import com.haligali.messenger.ui.modal.ModalUi;
import com.haligali.messenger.util.QrUtil;

/**
 * Themed modal with wallet addresses for voluntary project donations
 * (USDT TRC-20 / TON / ERC-20 and Bitcoin). Each row shows a QR code and a
 * tappable address that copies to the clipboard.
 */
public final class DonateDialog {

    public static final String DONATE_PAGE_URL = "https://hydrachat.online/donate.html";

    private static final class Wallet {
        final String title;
        final String network;
        final String address;
        final int color;

        Wallet(String title, String network, String address, int color) {
            this.title = title;
            this.network = network;
            this.address = address;
            this.color = color;
        }
    }

    private static final Wallet[] WALLETS = new Wallet[]{
            new Wallet("USDT", "TRC-20", "TD1ymUXzjEU6F2qx3zTLDUNkvxyAFvpid1", 0xFF26A17B),
            new Wallet("USDT", "TON", "UQAzi5FEt52VSG5FhaxWWC0Q5u9-n3agJnOQMLKJ7S7M60gJ", 0xFF0098EA),
            new Wallet("USDT", "ERC-20", "0x76EbF1d788a98Fd99337Dc61a28064480E6ca8A9", 0xFF627EEA),
            new Wallet("Bitcoin", "BTC", "bc1qcz6ng2rwz839y7k4a00sgvg479ydswl9h24yzg", 0xFFF7931A)
    };

    private DonateDialog() {}

    public static void show(@Nullable Activity act) {
        if (act == null || act.isFinishing() || act.isDestroyed()) return;

        LayoutInflater inflater = LayoutInflater.from(act);
        View root = inflater.inflate(R.layout.dialog_donate, null);
        LinearLayout header = root.findViewById(R.id.donateHeader);
        LinearLayout list = root.findViewById(R.id.donateList);

        final AlertDialog dlg = AppDialogs.builder(act).setView(root).create();
        // Project modal rule: close button in the top-right corner of the header.
        ModalUi.addCloseButton(header, dlg::dismiss);

        for (Wallet wallet : WALLETS) {
            list.addView(buildWalletRow(act, inflater, list, wallet));
        }

        TextView openSite = root.findViewById(R.id.donateOpenSite);
        openSite.setOnClickListener(v -> {
            try {
                act.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(DONATE_PAGE_URL)));
            } catch (Throwable t) {
                Toast.makeText(act, R.string.donate_open_failed, Toast.LENGTH_SHORT).show();
            }
        });
        TextView close = root.findViewById(R.id.donateClose);
        close.setOnClickListener(v -> dlg.dismiss());

        // Size the dialog explicitly so it never grows past 86% of the screen;
        // the root ScrollView makes the content scrollable on small screens.
        android.util.DisplayMetrics dm = act.getResources().getDisplayMetrics();
        int width = Math.min(ModalUi.dp(act, 380), Math.max(0, dm.widthPixels - ModalUi.dp(act, 24)));
        int maxHeight = (int) (dm.heightPixels * 0.86f);
        int contentHeight = maxHeight;
        if (root instanceof ViewGroup && ((ViewGroup) root).getChildCount() > 0) {
            View content = ((ViewGroup) root).getChildAt(0);
            content.measure(
                    View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
            contentHeight = Math.min(content.getMeasuredHeight(), maxHeight);
        }

        dlg.show();
        Window window = dlg.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.setLayout(width, contentHeight);
        }
    }

    private static View buildWalletRow(Activity act, LayoutInflater inflater, LinearLayout parent, Wallet wallet) {
        View item = inflater.inflate(R.layout.item_donate_wallet, parent, false);
        TextView title = item.findViewById(R.id.donateWalletTitle);
        TextView pill = item.findViewById(R.id.donatePill);
        TextView address = item.findViewById(R.id.donateAddr);
        View addressRow = item.findViewById(R.id.donateAddrRow);
        ImageView qr = item.findViewById(R.id.donateQr);

        title.setText(wallet.title);
        pill.setText(wallet.network);
        address.setText(wallet.address);
        stylePill(act, pill, wallet.color);

        Bitmap bmp = QrUtil.encode(wallet.address, 320);
        if (bmp != null) qr.setImageBitmap(bmp);

        addressRow.setOnClickListener(v -> copyAddress(act, wallet.address, addressRow));

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = ModalUi.dp(act, 10);
        item.setLayoutParams(lp);
        return item;
    }

    /** Network pill tinted with the coin's brand colour (works in light and dark themes). */
    private static void stylePill(Context ctx, TextView pill, int color) {
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setCornerRadius(ModalUi.dp(ctx, 99));
        bg.setColor(Color.argb(28, Color.red(color), Color.green(color), Color.blue(color)));
        bg.setStroke(ModalUi.dp(ctx, 1), Color.argb(110, Color.red(color), Color.green(color), Color.blue(color)));
        pill.setBackground(bg);
        pill.setTextColor(color);
    }

    private static void copyAddress(Activity act, String address, View row) {
        try {
            ClipboardManager cm = (ClipboardManager) act.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("wallet", address));
            // Subtle press feedback in addition to the toast.
            row.setAlpha(0.6f);
            row.postDelayed(() -> row.setAlpha(1f), 180);
            Toast.makeText(act, R.string.donate_copied, Toast.LENGTH_SHORT).show();
        } catch (Throwable t) {
            Toast.makeText(act, R.string.donate_copy_failed, Toast.LENGTH_SHORT).show();
        }
    }
}
