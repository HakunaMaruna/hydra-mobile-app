package com.haligali.messenger.util;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Fires a due message reminder: shows the notification and drops it from the store. */
public class ReminderReceiver extends BroadcastReceiver {

    public static final String EXTRA_ID = "reminder_id";

    @Override
    public void onReceive(Context context, Intent intent) {
        try {
            String id = intent == null ? null : intent.getStringExtra(EXTRA_ID);
            if (id == null || id.isEmpty()) return;
            ReminderStore.Item it = ReminderStore.get(context, id);
            if (it == null) return;
            ReminderStore.remove(context, id);
            Notifier.showReminder(context, it);
        } catch (Throwable ignored) {}
    }
}
