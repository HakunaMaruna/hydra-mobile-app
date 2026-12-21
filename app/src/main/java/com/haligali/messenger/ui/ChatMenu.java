package com.haligali.messenger.ui;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.DecelerateInterpolator;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.core.content.ContextCompat;

import com.haligali.messenger.R;

import java.util.List;

/**
 * The single three-dot ("More options") menu used by every chat screen.
 *
 * <p>Direct chats and channels used to build two separate popups with their own
 * layouts, sizes and spacing. This component renders one fixed look - rounded
 * dark surface, 50dp rows, 22dp stroke icons, 15sp single-line labels - and the
 * screens only pass a declarative list of items. The item list is built per chat
 * type and per channel role, so the visual result is identical everywhere.</p>
 */
public final class ChatMenu {

    /** One menu entry: icon, label, optional danger colour and the click handler. */
    public static final class Item {
        final int iconRes;
        final CharSequence label;
        final boolean danger;
        final boolean gap;
        final Runnable action;

        private Item(int iconRes, CharSequence label, boolean danger, boolean gap, Runnable action) {
            this.iconRes = iconRes;
            this.label = label;
            this.danger = danger;
            this.gap = gap;
            this.action = action;
        }

        /** Normal, neutral row. */
        @NonNull public static Item of(int iconRes, @NonNull CharSequence label, @NonNull Runnable action) {
            return new Item(iconRes, label, false, false, action);
        }

        /** Row in the accent danger colour (delete, leave, ...). */
        @NonNull public static Item danger(int iconRes, @NonNull CharSequence label, @NonNull Runnable action) {
            return new Item(iconRes, label, true, false, action);
        }

        /** Small empty space between two groups of rows; drawn as no line. */
        @NonNull public static Item gap() {
            return new Item(0, null, false, true, null);
        }
    }

    private static final int WIDTH_DP = 260;
    private static final int MAX_WIDTH_MARGIN_DP = 56;
    private static final int MAX_HEIGHT_DP = 420;
    private static final int GROUP_GAP_DP = 8;
    private static final int OPEN_MS = 180;
    private static final int CLOSE_MS = 120;

    private ChatMenu() {}

    /** Shows the menu under {@code anchor}, right-aligned with the three-dot icon. */
    public static void show(@Nullable final Activity activity, @Nullable final View anchor, @Nullable final List<Item> items) {
        if (activity == null || activity.isFinishing() || items == null || items.isEmpty()) return;
        final float density = activity.getResources().getDisplayMetrics().density;

        View root = activity.getLayoutInflater().inflate(R.layout.chat_menu, null, false);
        LinearLayout host = root.findViewById(R.id.chatMenuItems);
        if (host == null) return;
        // Keep the menu from growing to the full screen height: scroll the rows.
        ViewGroup hostParent = (ViewGroup) host.getParent();
        if (hostParent != null) {
            int maxH = Math.min((int) (activity.getResources().getDisplayMetrics().heightPixels * 0.55f),
                    px(density, MAX_HEIGHT_DP));
            ScrollView scroller = new ScrollView(activity);
            scroller.setLayoutParams(new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, maxH));
            hostParent.removeView(host);
            scroller.addView(host, new ScrollView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            hostParent.addView(scroller);
        }

        final int neutral = ContextCompat.getColor(activity, R.color.hg_menu_icon);
        final int dangerColor = ContextCompat.getColor(activity, R.color.hg_danger);

        final AnimatedPopup[] holder = new AnimatedPopup[1];

        for (final Item item : items) {
            if (item == null) continue;
            if (item.gap) {
                View space = new View(activity);
                space.setLayoutParams(new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, px(density, GROUP_GAP_DP)));
                host.addView(space);
                continue;
            }
            View row = activity.getLayoutInflater().inflate(R.layout.chat_menu_row, host, false);
            ImageView icon = row.findViewById(R.id.chatMenuIcon);
            TextView label = row.findViewById(R.id.chatMenuLabel);
            if (icon != null) {
                if (item.iconRes != 0) icon.setImageResource(item.iconRes);
                else icon.setVisibility(View.GONE);
                icon.setColorFilter(item.danger ? dangerColor : neutral);
            }
            if (label != null) {
                label.setText(item.label);
                if (item.danger) label.setTextColor(dangerColor);
            }
            row.setOnClickListener(v -> {
                AnimatedPopup popup = holder[0];
                if (popup != null) popup.dismissAnimated(item.action);
                else if (item.action != null) item.action.run();
            });
            host.addView(row);
        }

        int screenW = activity.getResources().getDisplayMetrics().widthPixels;
        int width = Math.min(px(density, WIDTH_DP), screenW - px(density, MAX_WIDTH_MARGIN_DP));
        final AnimatedPopup popup = new AnimatedPopup(root, width,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        holder[0] = popup;
        View closeBtn = root.findViewById(R.id.menuClose);
        if (closeBtn != null) {
            closeBtn.setOnClickListener(v -> {
                AnimatedPopup p = holder[0];
                if (p != null) p.dismissAnimated(null);
            });
        }
        popup.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        popup.setOutsideTouchable(true);
        popup.setFocusable(true);
        popup.setElevation(px(density, 12));
        // Never resize the whole window for the menu; the composer keeps its keyboard.
        popup.setInputMethodMode(PopupWindow.INPUT_METHOD_NOT_NEEDED);

        root.setAlpha(0f);
        root.setScaleX(0.96f);
        root.setScaleY(0.96f);

        if (anchor == null || anchor.getWindowToken() == null) {
            popup.showAtLocation(activity.getWindow().getDecorView(), Gravity.TOP | Gravity.END,
                    px(density, 8), px(density, 56));
        } else {
            // Align the popup's right edge with the button's right edge.
            boolean rtl = anchor.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
            int dx = rtl ? 0 : anchor.getWidth() - width;
            // Do not let a wide menu hang off the left edge on narrow screens.
            if (!rtl && anchor.getLeft() + dx < px(density, 8)) {
                dx = px(density, 8) - anchor.getLeft();
            }
            popup.showAsDropDown(anchor, dx, px(density, 6));
        }
        root.animate().alpha(1f).scaleX(1f).scaleY(1f)
                .setDuration(OPEN_MS).setInterpolator(new DecelerateInterpolator()).start();
    }

    private static int px(float density, int dp) {
        return Math.round(density * dp);
    }

    /** Popup that fades/shrinks before it disappears, so open and close match. */
    private static final class AnimatedPopup extends PopupWindow {
        AnimatedPopup(View content, int width, int height) {
            super(content, width, height, true);
        }

        void dismissAnimated(final Runnable after) {
            View content = getContentView();
            if (content == null || !isShowing()) {
                closeNow();
                if (after != null) after.run();
                return;
            }
            content.animate().alpha(0f).scaleX(0.98f).scaleY(0.98f)
                    .setDuration(CLOSE_MS).setInterpolator(new DecelerateInterpolator())
                    .withEndAction(() -> {
                        closeNow();
                        if (after != null) after.run();
                    }).start();
        }

        private void closeNow() {
            try { super.dismiss(); } catch (Throwable ignored) {}
        }
    }
}
