package com.haligali.messenger.ui;

import androidx.annotation.Nullable;

import android.app.Activity;
import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.os.Build;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.Window;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.FrameLayout;

import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import com.google.android.material.bottomsheet.BottomSheetBehavior;
import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.haligali.messenger.R;
import com.haligali.messenger.model.Msg;

/**
 * Telegram-style bottom sheet for a long-pressed message.
 *
 * <p>Usage:
 * <pre>
 * MessageActionSheet sheet = MessageActionSheet.create(activity, msg, emoji -&gt; ..., id -&gt; ...);
 * if (sheet != null) {
 *     sheet.getView().findViewById(R.id.actionEdit).setVisibility(...);
 *     sheet.show();
 * }
 * </pre>
 *
 * The action rows call {@link OnAction} after the sheet is dismissed. The
 * reaction callback is followed by an automatic dismiss.</p>
 */
public final class MessageActionSheet {

    public interface OnAction {
        void onAction(int actionId);
    }

    private static final int[] ACTION_IDS = {
            R.id.actionReply, R.id.actionCopy, R.id.actionForward, R.id.actionPin,
            R.id.actionFavorite, R.id.actionRemind, R.id.actionSelect, R.id.actionJumpFirst,
            R.id.actionEdit, R.id.actionDelete,
    };

    private final Activity activity;
    private final BottomSheetDialog dialog;
    private final View root;

    private MessageActionSheet(Activity activity, BottomSheetDialog dialog, View root) {
        this.activity = activity;
        this.dialog = dialog;
        this.root = root;
    }

    /**
     * Inflate and wire the sheet without showing it yet. Returns null when the
     * activity is finishing, so callers never leak a window.
     */
    @Nullable public static MessageActionSheet create(@Nullable final Activity activity, @Nullable Msg msg,
                                            @Nullable final ReactionPanel.Pick onPick,
                                            @Nullable final OnAction onAction) {
        if (activity == null || msg == null || activity.isFinishing()) return null;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1 && activity.isDestroyed()) {
            return null;
        }

        final BottomSheetDialog dialog = new BottomSheetDialog(activity);
        final View root = LayoutInflater.from(activity).inflate(R.layout.msg_context_menu, null, false);
        dialog.setContentView(root);
        dialog.setCanceledOnTouchOutside(true);
        dialog.setCancelable(true);

        final MessageActionSheet sheet = new MessageActionSheet(activity, dialog, root);

        ReactionPanel.attach(root, msg, emoji -> {
            if (onPick != null) onPick.onPick(emoji);
            dialog.dismiss();
        });

        for (final int id : ACTION_IDS) {
            View row = root.findViewById(id);
            if (row == null) continue;
            row.setOnClickListener(v -> {
                dialog.dismiss();
                if (onAction != null) onAction.onAction(id);
            });
        }

        dialog.setOnShowListener(d -> sheet.configureWindow());
        sheet.applyInsets();
        return sheet;
    }

    @Nullable public View getView() {
        return root;
    }

    public void show() {
        hideKeyboard();
        // Material wraps the content into its own rounded container; clear it
        // so only our sheet drawable (and its top corners) is visible.
        clearContainerBackground(root);
        dialog.show();
        // onShow normally does this; repeat here for devices where the show
        // listener fires before the behavior is laid out.
        BottomSheetBehavior<FrameLayout> behavior = dialog.getBehavior();
        if (behavior != null) {
            behavior.setSkipCollapsed(true);
            behavior.setState(BottomSheetBehavior.STATE_EXPANDED);
        }
    }

    public void dismiss() {
        try {
            if (dialog.isShowing()) dialog.dismiss();
        } catch (Throwable ignored) {}
    }

    public boolean isShowing() {
        try {
            return dialog.isShowing();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void configureWindow() {
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            WindowManager.LayoutParams lp = window.getAttributes();
            int screenW = activity.getResources().getDisplayMetrics().widthPixels;
            lp.width = Math.min(screenW, dp(activity, 430));
            lp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
            lp.dimAmount = 0.56f;
            lp.flags |= WindowManager.LayoutParams.FLAG_DIM_BEHIND;
            window.setAttributes(lp);
        }
        clearContainerBackground(root);
        BottomSheetBehavior<FrameLayout> behavior = dialog.getBehavior();
        if (behavior != null) {
            behavior.setSkipCollapsed(true);
            behavior.setState(BottomSheetBehavior.STATE_EXPANDED);
        }
    }

    private void applyInsets() {
        final int baseBottom = root.getPaddingBottom();
        ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
            Insets nav = insets.getInsets(WindowInsetsCompat.Type.navigationBars());
            v.setPadding(v.getPaddingLeft(), v.getPaddingTop(), v.getPaddingRight(),
                    baseBottom + nav.bottom);
            return insets;
        });
        ViewCompat.requestApplyInsets(root);
    }

    private void hideKeyboard() {
        try {
            View focus = activity.getCurrentFocus();
            Window window = activity.getWindow();
            View tokenView = focus != null ? focus : (window != null ? window.getDecorView() : null);
            if (tokenView == null) return;
            InputMethodManager imm =
                    (InputMethodManager) activity.getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) imm.hideSoftInputFromWindow(tokenView.getWindowToken(), 0);
        } catch (Throwable ignored) {}
    }

    /**
     * The dialog's decor is transparent; Material's intermediate bottom-sheet
     * container still paints the theme background and may add padding. Strip
     * both for the first two ancestors (sheet container + its host).
     */
    private static void clearContainerBackground(View view) {
        if (view == null) return;
        ViewParent parent = view.getParent();
        for (int depth = 0; depth < 2 && parent instanceof View; depth++) {
            View container = (View) parent;
            container.setBackgroundColor(Color.TRANSPARENT);
            container.setPadding(0, 0, 0, 0);
            ViewGroup.LayoutParams lp = container.getLayoutParams();
            if (lp instanceof ViewGroup.MarginLayoutParams) {
                ((ViewGroup.MarginLayoutParams) lp).setMargins(0, 0, 0, 0);
                container.setLayoutParams(lp);
            }
            parent = container.getParent();
        }
    }

    private static int dp(Context context, int value) {
        return (int) (value * context.getResources().getDisplayMetrics().density + 0.5f);
    }
}
