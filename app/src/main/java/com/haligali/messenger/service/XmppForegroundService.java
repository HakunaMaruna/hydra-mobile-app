package com.haligali.messenger.service;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;

import com.haligali.messenger.R;
import com.haligali.messenger.XmppManager;
import com.haligali.messenger.ui.ChatsActivity;

/**
 * Keeps the XMPP connection (and therefore incoming-message notifications)
 * alive while the app is in the background. Shows a quiet ongoing notification
 * so Android does not kill the process.
 */
public class XmppForegroundService extends Service {
    private static final String CHANNEL = "hg_connection";
    private static final int ID = 900;

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
        try { startForeground(ID, buildNotification()); } catch (Throwable t) { com.haligali.messenger.util.DiagLog.w("FGS", "startForeground failed: " + t); }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        try { startForeground(ID, buildNotification()); } catch (Throwable t) { com.haligali.messenger.util.DiagLog.w("FGS", "startForeground failed: " + t); }
        new Thread(() -> {
            try { XmppManager.get(this).ensureConnected(); } catch (Throwable t) { com.haligali.messenger.util.DiagLog.w("FGS", "ensureConnected failed: " + t); }
        }, "fgs-connect").start();
        return START_STICKY;
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm == null) return;
            NotificationChannel ch = new NotificationChannel(CHANNEL,
                    getString(R.string.notify_service_channel),
                    NotificationManager.IMPORTANCE_LOW);
            ch.setDescription(getString(R.string.notify_service_desc));
            ch.setShowBadge(false);
            ch.enableVibration(false);
            ch.setSound(null, null);
            nm.createNotificationChannel(ch);
        } catch (Throwable ignored) {}
    }

    private Notification buildNotification() {
        Intent intent = new Intent(this, ChatsActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_CLEAR_TOP
                | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 0, intent,
                PendingIntent.FLAG_UPDATE_CURRENT
                        | (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0));
        return new NotificationCompat.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_hy)
                .setContentTitle(getString(R.string.notify_service_title))
                .setContentText(getString(R.string.notify_service_text))
                .setContentIntent(pi)
                .setOngoing(true)
                .setSilent(true)
                .setShowWhen(false)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .build();
    }
}
