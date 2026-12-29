package com.haligali.messenger.ui.modal;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import android.app.Activity;
import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.PopupWindow;
import android.widget.TextView;

import com.haligali.messenger.R;
import com.haligali.messenger.model.Msg;
import com.haligali.messenger.ui.PopupKit;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import com.haligali.messenger.util.Str;

/** Shared styling/positioning helpers for unified modals and popup menus. */
public final class ModalUi {
    private ModalUi() {}

    public static int dp(@NonNull Context c, int v) {
        return (int) (v * c.getResources().getDisplayMetrics().density);
    }

    public static int menuWidthPx(@NonNull Context c) {
        int screen = c.getResources().getDisplayMetrics().widthPixels;
        int byPercent = Math.round(screen * 0.62f);
        int min = dp(c, 240);
        int max = Math.min(dp(c, 320), screen - dp(c, 24));
        return Math.max(min, Math.min(byPercent, max));
    }

    public static void styleCard(@Nullable View root) {
        if (root == null) return;
        root.setBackgroundResource(R.drawable.bg_glass_dialog);
        root.setElevation(dp(root.getContext(), 10));
    }

    public static void bindDismiss(@NonNull View root, @NonNull PopupWindow popup) {
        PopupKit.closeStyled(root, popup::dismiss);
    }

    /**
     * Standard close button for modals: theme-tinted ✕, 40dp touch target.
     * Project rule: every modal ships with this button in the top-right
     * corner of its header by default (see AGENTS.md). Callers may omit it
     * only for transient anchored menus that close on outside touch.
     */
    @NonNull public static android.widget.ImageButton makeCloseButton(@NonNull Context context, @Nullable Runnable onClose) {
        android.widget.ImageButton btn = new android.widget.ImageButton(context);
        btn.setImageResource(R.drawable.ic_close);
        btn.setColorFilter(androidx.core.content.ContextCompat.getColor(context, R.color.text_secondary));
        btn.setBackground(null);
        int pad = dp(context, 8);
        btn.setPadding(pad, pad, pad, pad);
        int size = dp(context, 40);
        btn.setLayoutParams(new android.widget.LinearLayout.LayoutParams(size, size));
        btn.setContentDescription(Str.get(R.string.cd_close));
        btn.setOnClickListener(v -> {
            if (onClose != null) onClose.run();
        });
        return btn;
    }

    /**
     * Append the standard close button to a horizontal header row, which
     * places it in the top-right corner of the modal.
     */
    public static void addCloseButton(@Nullable android.widget.LinearLayout headerRow, @NonNull Runnable onClose) {
        if (headerRow == null) return;
        headerRow.addView(makeCloseButton(headerRow.getContext(), onClose));
    }

    public static void haptic(@NonNull View v) {
        try { com.haligali.messenger.util.UiHaptics.longPress(v); } catch (Throwable ignored) {}
    }

    @NonNull public static String statusLine(@NonNull Context c, @NonNull Msg msg) {
        String time = new SimpleDateFormat("HH:mm", Locale.getDefault()).format(new Date(msg.timestamp));
        if (msg.outgoing) {
            if (msg.status == Msg.STATUS_QUEUED) return c.getString(R.string.msg_status_queued);
            if (msg.status >= 2) return c.getString(R.string.msg_status_read_at, time);
            if (msg.status == 1) return c.getString(R.string.msg_status_delivered_at, time);
            return c.getString(R.string.msg_status_sent_at, time);
        }
        return c.getString(R.string.msg_status_received_at, time);
    }

    /**
     * Standard list picker: themed card, title, close button and one row per
     * label. Used for "choose one of these" lists instead of the plain
     * system list dialog.
     */
    public static void showListPicker(@Nullable Activity activity, @Nullable View anchor, @Nullable String title,
                                      @Nullable java.util.List<String> labels,
                                      @Nullable java.util.function.IntConsumer onPick) {
        if (activity == null || labels == null || labels.isEmpty()) return;
        View menu = activity.getLayoutInflater().inflate(R.layout.dialog_list_menu, null, false);
        PopupWindow popup = new PopupWindow(menu,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT, true);
        TextView titleView = menu.findViewById(R.id.menuTitle);
        if (titleView != null) titleView.setText(title == null ? "" : title);
        View close = menu.findViewById(R.id.menuClose);
        if (close != null) close.setOnClickListener(v -> popup.dismiss());
        android.widget.LinearLayout items = menu.findViewById(R.id.menuItems);
        int pad = dp(activity, 12);
        for (int i = 0; i < labels.size(); i++) {
            final int index = i;
            TextView row = new TextView(activity);
            row.setText(labels.get(i));
            row.setTextSize(15f);
            row.setTextColor(androidx.core.content.ContextCompat.getColor(activity, R.color.text_primary));
            row.setPadding(pad, pad, pad, pad);
            row.setBackgroundResource(R.drawable.tab_ripple);
            row.setOnClickListener(v -> {
                popup.dismiss();
                if (onPick != null) onPick.accept(index);
            });
            items.addView(row);
        }
        View root = anchor != null ? anchor : activity.getWindow().getDecorView();
        showCentered(activity, root, menu, popup);
    }

    public static void showAnchored(@NonNull Activity activity, @NonNull View anchor, @NonNull View content, @NonNull PopupWindow popup) {
        popup.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        popup.setOutsideTouchable(true);
        popup.setFocusable(true);
        popup.setElevation(dp(activity, 10));
        PopupKit.applyAnimation(popup);
        content.setClickable(true);

        content.measure(
                View.MeasureSpec.makeMeasureSpec(menuWidthPx(activity), View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(activity.getResources().getDisplayMetrics().heightPixels, View.MeasureSpec.AT_MOST));
        int popupH = content.getMeasuredHeight();
        int popupW = content.getMeasuredWidth();

        int[] loc = new int[2];
        anchor.getLocationOnScreen(loc);
        int anchorX = loc[0];
        int anchorY = loc[1];
        int anchorH = anchor.getHeight();
        int anchorW = anchor.getWidth();
        int screenH = activity.getResources().getDisplayMetrics().heightPixels;
        int screenW = activity.getResources().getDisplayMetrics().widthPixels;
        int margin = dp(activity, 8);

        int yBelow = anchorY + anchorH + margin;
        int yAbove = anchorY - popupH - margin;
        boolean showAbove = yBelow + popupH > screenH - margin && yAbove >= margin;
        int y = showAbove ? Math.max(margin, yAbove) : Math.min(yBelow, screenH - popupH - margin);

        // align to anchor start, clamp to screen
        int x = anchorX;
        if (x + popupW > screenW - margin) x = screenW - popupW - margin;
        if (x < margin) x = margin;
        // if anchor is narrow/left, prefer aligning near it
        if (anchorW < popupW && anchorX + anchorW + margin < screenW) {
            // keep x as anchorX clamped
        }

        popup.showAtLocation(anchor, Gravity.NO_GRAVITY, x, y);
        dimBehind(popup, 0.45f);
    }

    public static void dimBehind(@NonNull PopupWindow popup, float amount) {
        try {
            View container = popup.getContentView().getRootView();
            Context context = popup.getContentView().getContext();
            WindowManager wm = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
            WindowManager.LayoutParams p = (WindowManager.LayoutParams) container.getLayoutParams();
            if (p == null) return;
            p.flags |= WindowManager.LayoutParams.FLAG_DIM_BEHIND;
            p.dimAmount = amount;
            wm.updateViewLayout(container, p);
        } catch (Throwable ignored) {}
    }

    public static void showCentered(@NonNull Activity activity, @NonNull View root, @NonNull View content, @NonNull PopupWindow popup) {
        popup.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        popup.setOutsideTouchable(true);
        popup.setFocusable(true);
        popup.setElevation(dp(activity, 10));
        PopupKit.applyAnimation(popup);
        content.setClickable(true);
        popup.showAtLocation(root, Gravity.CENTER, 0, 0);
        dimBehind(popup, 0.45f);
    }
}
