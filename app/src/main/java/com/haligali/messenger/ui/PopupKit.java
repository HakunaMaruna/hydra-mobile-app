package com.haligali.messenger.ui;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import android.view.View;
import android.widget.PopupWindow;

import com.haligali.messenger.R;

/** Wiring helpers shared by the island-style popups and dialogs. */
public final class PopupKit {
    private PopupKit() {}

    /**
     * Bind the common X button and apply unified modal styling.
     */
    public static void close(@NonNull View root, @NonNull Runnable dismiss) {
        closeStyled(root, dismiss);
    }

    /** Apply shared popup styling (unified modal card). */
    public static void closeStyled(@Nullable View root, @NonNull Runnable dismiss) {
        if (root == null) return;
        applyModalBg(root);
        View close = root.findViewById(R.id.menuClose);
        if (close != null) close.setOnClickListener(v -> dismiss.run());
    }

    public static void applyModalBg(@NonNull View root) {
        try {
            root.setBackgroundResource(R.drawable.bg_glass_dialog);
            root.setElevation(root.getContext().getResources().getDimension(R.dimen.hg_menu_elevation));
        } catch (Throwable ignored) {}
    }

    public static void applyAnimation(@Nullable PopupWindow popup) {
        if (popup == null) return;
        try { popup.setAnimationStyle(R.style.Animation_HG_Popup); } catch (Throwable ignored) {}
    }

    /** Legacy neon border kept for compatibility (no longer default). */
    public static void applyNeon(@NonNull View root) {
        applyModalBg(root);
    }
}
