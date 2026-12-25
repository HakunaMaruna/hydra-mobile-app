package com.haligali.messenger.util;

import androidx.annotation.Nullable;

import android.graphics.Bitmap;
import android.graphics.Color;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.qrcode.QRCodeWriter;

import java.util.EnumMap;
import java.util.Map;

import com.google.zxing.EncodeHintType;
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel;

/** QR code generation (ZXing core only, no camera/scanner). */
public final class QrUtil {
    private QrUtil() {}

    /** Styled QR modal: card surface, QR inside a rounded frame stroked with the
     *  avatar-ring color (bg_qr_frame), share button below. */
    public static void show(@Nullable android.app.Activity act, @Nullable String title, @Nullable String link) {
        if (act == null || link == null || link.isEmpty()) return;
        Bitmap bmp = encode(link, 720);
        if (bmp == null) {
            android.widget.Toast.makeText(act, com.haligali.messenger.R.string.deeplink_join_failed,
                    android.widget.Toast.LENGTH_SHORT).show();
            return;
        }
        android.view.View v = act.getLayoutInflater().inflate(com.haligali.messenger.R.layout.dialog_qr, null);
        ((android.widget.TextView) v.findViewById(com.haligali.messenger.R.id.qrTitle)).setText(title == null ? "" : title);
        ((android.widget.TextView) v.findViewById(com.haligali.messenger.R.id.qrLink)).setText(link);
        ((android.widget.ImageView) v.findViewById(com.haligali.messenger.R.id.qrImage)).setImageBitmap(bmp);
        androidx.appcompat.app.AlertDialog d = com.haligali.messenger.ui.modal.AppDialogs.builder(act)
                .setView(v).create();
        v.findViewById(com.haligali.messenger.R.id.qrClose).setOnClickListener(x -> d.dismiss());
        v.findViewById(com.haligali.messenger.R.id.qrCancel).setOnClickListener(x -> d.dismiss());
        v.findViewById(com.haligali.messenger.R.id.qrShare).setOnClickListener(x -> {
            d.dismiss();
            android.content.Intent send = new android.content.Intent(android.content.Intent.ACTION_SEND);
            send.setType("text/plain");
            send.putExtra(android.content.Intent.EXTRA_TEXT, link);
            act.startActivity(android.content.Intent.createChooser(send,
                    act.getString(com.haligali.messenger.R.string.profile_qr_share)));
        });
        d.show();
        if (d.getWindow() != null) {
            d.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
            // Keep the card comfortably inside narrow screens and stable across font scales.
            int screenW = act.getResources().getDisplayMetrics().widthPixels;
            int maxW = (int) (360 * act.getResources().getDisplayMetrics().density);
            int width = Math.min(maxW, screenW - (int) (32 * act.getResources().getDisplayMetrics().density));
            d.getWindow().setLayout(Math.max(0, width), android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
        }
    }

    @Nullable public static Bitmap encode(@Nullable String text, int sizePx) {
        if (text == null || text.isEmpty()) return null;
        try {
            Map<EncodeHintType, Object> hints = new EnumMap<>(EncodeHintType.class);
            hints.put(EncodeHintType.ERROR_CORRECTION, ErrorCorrectionLevel.M);
            hints.put(EncodeHintType.CHARACTER_SET, "UTF-8");
            com.google.zxing.common.BitMatrix matrix = new QRCodeWriter().encode(
                    text, BarcodeFormat.QR_CODE, sizePx, sizePx, hints);
            Bitmap bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888);
            for (int y = 0; y < sizePx; y++) {
                for (int x = 0; x < sizePx; x++) {
                    bmp.setPixel(x, y, matrix.get(x, y) ? Color.BLACK : Color.WHITE);
                }
            }
            return bmp;
        } catch (Throwable t) {
            DiagLog.w("QR", "encode failed: " + t);
            return null;
        }
    }
}
