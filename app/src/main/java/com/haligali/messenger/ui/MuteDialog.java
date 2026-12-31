package com.haligali.messenger.ui;

import android.app.Activity;
import android.view.ViewGroup;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;

import com.haligali.messenger.R;
import com.haligali.messenger.ui.modal.AppDialogs;
import com.haligali.messenger.ui.modal.ModalUi;
import com.haligali.messenger.util.MuteStore;

import java.util.ArrayList;
import java.util.List;

/**
 * Telegram-style notification mute picker: 1 hour, 8 hours, 1 day, 1 week,
 * 1 month or forever, plus "unmute" when the chat is currently muted.
 */
public final class MuteDialog {
    private MuteDialog() {}

    private static final long HOUR = 3600_000L;
    private static final long DAY = 24 * HOUR;

    public static void show(@NonNull Activity activity, @Nullable String peer,
                            @Nullable Runnable onChanged) {
        if (activity == null || activity.isFinishing() || peer == null) return;
        boolean muted = MuteStore.isMuted(activity, peer);
        final List<String> labels = new ArrayList<>();
        final List<Long> durations = new ArrayList<>();
        if (muted) {
            labels.add(activity.getString(R.string.mute_turn_on));
            durations.add(-1L);
        }
        addOption(activity, labels, durations, R.string.mute_1h, HOUR);
        addOption(activity, labels, durations, R.string.mute_8h, 8 * HOUR);
        addOption(activity, labels, durations, R.string.mute_1d, DAY);
        addOption(activity, labels, durations, R.string.mute_1w, 7 * DAY);
        addOption(activity, labels, durations, R.string.mute_1m, 30 * DAY);
        addOption(activity, labels, durations, R.string.mute_forever, 0L);

        AlertDialog dialog = AppDialogs.builder(activity)
                .setTitle(R.string.mute_dialog_title)
                .setItems(labels.toArray(new String[0]), (d, which) -> {
                    long duration = durations.get(which);
                    if (duration < 0) {
                        MuteStore.setMuted(activity, peer, false);
                    } else if (duration == 0) {
                        MuteStore.setMuted(activity, peer, true);
                    } else {
                        MuteStore.muteFor(activity, peer, duration);
                    }
                    if (onChanged != null) onChanged.run();
                    boolean nowMuted = MuteStore.isMuted(activity, peer);
                    Toast.makeText(activity, nowMuted ? R.string.chat_muted : R.string.chat_unmuted,
                            Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .create();
        dialog.show();
        if (dialog.getWindow() != null) {
            int screenWidth = activity.getResources().getDisplayMetrics().widthPixels;
            int maxWidth = ModalUi.dp(activity, 320);
            int sideMargin = ModalUi.dp(activity, 48);
            dialog.getWindow().setLayout(Math.min(maxWidth, screenWidth - sideMargin),
                    ViewGroup.LayoutParams.WRAP_CONTENT);
        }
    }

    private static void addOption(Activity activity, List<String> labels, List<Long> durations,
                                  int labelRes, long durationMs) {
        labels.add(activity.getString(labelRes));
        durations.add(durationMs);
    }
}
