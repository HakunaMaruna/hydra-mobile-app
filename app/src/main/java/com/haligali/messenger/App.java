package com.haligali.messenger;

import androidx.annotation.Nullable;

import android.app.Application;

import com.haligali.messenger.util.DiagLog;
import com.haligali.messenger.util.ThemePrefs;
import com.haligali.messenger.util.Str;

public class App extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        DiagLog.init(this); // on-device diagnostic log (Settings -> Diagnostics)
        com.haligali.messenger.util.Str.init(this); // строки для статических утилит без Context
        com.haligali.messenger.util.Notifier.init(this); // incoming message notifications
        com.haligali.messenger.util.ProfileNameStore.preload(this); // cached profile display names
        ThemePrefs.apply(this); // apply persisted "Noir" dark theme
        // Security hardening (audit): block screenshots and screen recording of
        // every app window — chats, media and OMEMO fingerprints are sensitive.
        registerActivityLifecycleCallbacks(new ActivityLifecycleCallbacks() {
            @Override public void onActivityCreated(android.app.Activity activity, android.os.Bundle savedInstanceState) {
                try {
                    activity.getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE);
                } catch (RuntimeException ignored) {}
            }
            @Override public void onActivityStarted(android.app.Activity activity) {}
            @Override public void onActivityResumed(android.app.Activity activity) {}
            @Override public void onActivityPaused(android.app.Activity activity) {}
            @Override public void onActivityStopped(android.app.Activity activity) {}
            @Override public void onActivitySaveInstanceState(android.app.Activity activity, android.os.Bundle outState) {}
            @Override public void onActivityDestroyed(android.app.Activity activity) {}
        });
        // FCM: ручная инициализация Firebase только для поддерживаемого flavor/package.
        try { com.haligali.messenger.push.HydraFirebase.init(this); } catch (Throwable t) { DiagLog.w("APP", "Firebase init failed: " + t); }
        // Smack on Android needs a Base64 encoder. Its own
        // AndroidSmackInitializer tries to use Apache HttpClient's StrictHostnameVerifier,
        // which is not on the classpath at minSdk 26, so it throws before setting the
        // encoder and breaks SASL login. Set it up here with android.util.Base64.
        try { org.jivesoftware.smack.android.AndroidSmackInitializer.initialize(this); } catch (Throwable t) { DiagLog.w("APP", "AndroidSmackInitializer failed: " + t); }
        // No global hostname verifier (audit #1): XmppManager.buildConnection
        // pins a per-connection verifier to the TLS host name. The previous
        // always-true default accepted any certificate; connections without
        // an explicit verifier now fail closed instead.
        try {
            org.jivesoftware.smack.util.stringencoder.Base64.setEncoder(new org.jivesoftware.smack.util.stringencoder.Base64.Encoder() {
                public byte[] decode(@Nullable String s) {
                    if (s == null) return null;
                    return android.util.Base64.decode(s, android.util.Base64.DEFAULT);
                }
                @Nullable public String encodeToString(byte[] b) {
                    if (b == null) return null;
                    return android.util.Base64.encodeToString(b, android.util.Base64.NO_WRAP);
                }
                @Nullable public String encodeToStringWithoutPadding(byte[] b) {
                    if (b == null) return null;
                    return android.util.Base64.encodeToString(b, android.util.Base64.NO_WRAP | android.util.Base64.NO_PADDING);
                }
                public byte[] encode(byte[] b) {
                    if (b == null) return null;
                    return android.util.Base64.encode(b, android.util.Base64.NO_WRAP);
                }
            });
        } catch (Throwable t) { DiagLog.w("APP", "Base64 encoder setup failed: " + t); }
        try {
            org.jivesoftware.smack.util.stringencoder.Base64UrlSafeEncoder.setEncoder(new org.jivesoftware.smack.util.stringencoder.StringEncoder<String>() {
                @Nullable public String encode(@Nullable String s) {
                    if (s == null) return null;
                    return android.util.Base64.encodeToString(s.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                            android.util.Base64.URL_SAFE | android.util.Base64.NO_WRAP | android.util.Base64.NO_PADDING);
                }
                @Nullable public String decode(@Nullable String s) {
                    if (s == null) return null;
                    byte[] b = android.util.Base64.decode(s, android.util.Base64.URL_SAFE | android.util.Base64.NO_WRAP | android.util.Base64.NO_PADDING);
                    return b == null ? null : new String(b, java.nio.charset.StandardCharsets.UTF_8);
                }
            });
        } catch (Throwable t) { DiagLog.w("APP", "Base64UrlSafe encoder setup failed: " + t); }
        // Smack on Android registers its providers via smack-android's initializer.
        try { com.haligali.messenger.util.ResendWorker.enqueue(this); } catch (Throwable t) { DiagLog.w("APP", "ResendWorker enqueue failed: " + t); }
        try { com.haligali.messenger.util.UpdateManager.schedule(this); } catch (Throwable t) { DiagLog.w("APP", "UpdateManager schedule failed: " + t); }
        try { com.haligali.messenger.util.ScheduledSender.start(this); } catch (Throwable t) { DiagLog.w("APP", "ScheduledSender start failed: " + t); }
        try { com.haligali.messenger.util.ReminderScheduler.rescheduleAll(this); } catch (Throwable t) { DiagLog.w("APP", "Reminder reschedule failed: " + t); }
        try { com.haligali.messenger.util.PollStore.init(this); } catch (Throwable t) { DiagLog.w("APP", "PollStore init failed: " + t); }
        // Не блокируем старт UI тяжёлой инициализацией.
        final android.content.Context appCtx = this;
        new Thread(() -> {
            try { XmppManager.get(appCtx).restoreAutoDeleteTimers(); } catch (Throwable t) { DiagLog.w("APP", "auto-delete restore failed: " + t); }
        }, "app-init").start();
    }
}
