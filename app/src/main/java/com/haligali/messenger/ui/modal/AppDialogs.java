package com.haligali.messenger.ui.modal;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import androidx.appcompat.app.AlertDialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.view.View;
import android.widget.TextView;

import com.haligali.messenger.R;

/** Minimal styling helpers for AlertDialogs to match unified modal style. */
public final class AppDialogs {
    private AppDialogs() {}

    @NonNull public static AlertDialog.Builder builder(@NonNull Context c) {
        return new AlertDialog.Builder(c, R.style.ThemeOverlay_HG_AppDialog);
    }

    public static void stylize(@Nullable AlertDialog dlg) {
        if (dlg == null || dlg.getWindow() == null) return;
        // Plain title/message/button dialogs have no content background of
        // their own; a transparent window makes the text float over the
        // dimmed activity. Give the window the standard dialog card.
        try {
            android.graphics.drawable.Drawable bg = androidx.core.content.ContextCompat.getDrawable(
                    dlg.getContext(), R.drawable.bg_glass_dialog);
            if (bg != null) dlg.getWindow().setBackgroundDrawable(bg);
        } catch (Throwable ignored) {
            dlg.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        }
    }

    public static void showStyled(@NonNull AlertDialog dlg) {
        dlg.show();
        stylize(dlg);
        // tint buttons brand/danger by text heuristic not needed; default accent is brand
    }
}
