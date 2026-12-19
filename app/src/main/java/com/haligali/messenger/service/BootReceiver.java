package com.haligali.messenger.service;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import androidx.core.content.ContextCompat;

/**
 * Restarts the connection service after a reboot or an app update so incoming
 * messages keep arriving when the app was not opened yet.
 */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        try {
            com.haligali.messenger.util.ReminderScheduler.rescheduleAll(context);
        } catch (Throwable ignored) {}
        try {
            if (!com.haligali.messenger.XmppManager.get(context).hasSavedAccount()) return;
            ContextCompat.startForegroundService(context,
                    new Intent(context, XmppForegroundService.class));
        } catch (Throwable ignored) {
            // Android may refuse a background foreground-service start; the
            // service still starts the next time the app is opened.
        }
    }
}
