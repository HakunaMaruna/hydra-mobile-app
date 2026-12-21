package com.haligali.messenger.util;

import androidx.annotation.Nullable;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import com.haligali.messenger.XmppManager;

import java.util.List;

/** Sends messages from {@link ScheduledStore} when their time comes. */
public final class ScheduledSender {

    private static final long TICK_MS = 15000L;
    private static Handler handler;
    private static Context appCtx;
    private static boolean running;
    private static boolean busy;

    private ScheduledSender() {}

    /** Start the ticker once per process; safe to call from every screen start. */
    public static synchronized void start(@Nullable Context ctx) {
        if (ctx != null) appCtx = ctx.getApplicationContext();
        if (running || appCtx == null) return;
        running = true;
        handler = new Handler(Looper.getMainLooper());
        handler.postDelayed(new Runnable() {
            @Override public void run() {
                flush();
                handler.postDelayed(this, TICK_MS);
            }
        }, 3000L);
    }

    /** Send every due item now; a failed send stays queued for the next tick. */
    public static void flush() {
        final Context ctx = appCtx;
        if (ctx == null || busy) return;
        List<ScheduledStore.Item> due = ScheduledStore.due(ctx, System.currentTimeMillis());
        if (due.isEmpty()) return;
        busy = true;
        new Thread(() -> {
            try {
                XmppManager xmpp = XmppManager.get(ctx);
                for (ScheduledStore.Item it : due) {
                    boolean ok = false;
                    try {
                        ok = xmpp.sendMessage(it.peer, it.text);
                    } catch (Throwable ignored) {}
                    if (ok) ScheduledStore.remove(ctx, it.id);
                }
            } finally {
                busy = false;
            }
        }, "scheduled-send").start();
    }
}
