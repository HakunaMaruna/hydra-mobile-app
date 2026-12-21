package com.haligali.messenger.util;

import androidx.annotation.Nullable;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

/** Schedules message reminders with AlarmManager. */
public final class ReminderScheduler {

    private ReminderScheduler() {}

    public static void schedule(@Nullable Context ctx, @Nullable ReminderStore.Item it) {
        if (ctx == null || it == null || it.id == null || it.id.isEmpty()) return;
        try {
            AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            PendingIntent pi = pending(ctx, it.id);
            long at = Math.max(it.at, System.currentTimeMillis() + 1000L);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && am.canScheduleExactAlarms()) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
            } else {
                am.set(AlarmManager.RTC_WAKEUP, at, pi);
            }
        } catch (Throwable ignored) {}
    }

    public static void cancel(@Nullable Context ctx, @Nullable String id) {
        if (ctx == null || id == null || id.isEmpty()) return;
        try {
            AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
            if (am != null) am.cancel(pending(ctx, id));
        } catch (Throwable ignored) {}
    }

    /** Re-arm every stored reminder (after reboot, app update or process start). */
    public static void rescheduleAll(@Nullable Context ctx) {
        if (ctx == null) return;
        try {
            for (ReminderStore.Item it : ReminderStore.all(ctx)) schedule(ctx, it);
        } catch (Throwable ignored) {}
    }

    private static PendingIntent pending(Context ctx, String id) {
        Intent intent = new Intent(ctx, ReminderReceiver.class);
        intent.putExtra(ReminderReceiver.EXTRA_ID, id);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT
                | (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0);
        return PendingIntent.getBroadcast(ctx, 9000 + Math.abs(id.hashCode() % 10000), intent, flags);
    }
}
