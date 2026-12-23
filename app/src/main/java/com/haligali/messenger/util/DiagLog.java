package com.haligali.messenger.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

import com.haligali.messenger.R;

/**
 * Tiny on-device diagnostic log.
 *
 * <p>Android does not let a normal app read logcat from other processes, so we keep our own
 * append-only file. Settings -> Diagnostics can share it or save it to a user picked file.</p>
 */
public final class DiagLog {

    private static final String TAG = "Hydra";
    private static final long MAX_BYTES = 2L * 1024L * 1024L;
    private static final Object LOCK = new Object();
    private static final SimpleDateFormat TS =
            new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US);

    private static File logFile;
    private static volatile boolean installedCrashHandler;

    private DiagLog() {}

    public static void init(@Nullable Context context) {
        if (context == null) return;
        Context ctx = context.getApplicationContext();
        synchronized (LOCK) {
            if (logFile != null) return;
            try {
                // Internal storage first (audit #22): the log holds peer
                // identifiers and event details and must not sit in the
                // shared external-files area readable by other apps/tools.
                File dir = new File(ctx.getFilesDir(), "logs");
                if (!dir.exists() && !dir.mkdirs()) {
                    File ext = ctx.getExternalFilesDir("logs");
                    if (ext != null) {
                        ext.mkdirs();
                        dir = ext;
                    }
                }
                logFile = new File(dir, "hydra.log");
            } catch (Throwable ignored) {
                try {
                    File dir = new File(ctx.getFilesDir(), "logs");
                    if (!dir.exists()) dir.mkdirs();
                    logFile = new File(dir, "hydra.log");
                } catch (Throwable ignored2) {
                    logFile = null;
                }
            }
        }
        if (logFile == null) return;

        String version = "?";
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            version = pi.versionName + " (" + pi.versionCode + ")";
        } catch (Throwable ignored) {}
        i("APP", "===== start " + ctx.getPackageName() + " v" + version
                + " / " + android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL
                + " / Android " + android.os.Build.VERSION.RELEASE + " =====");
        installCrashHandler();
    }

    private static void installCrashHandler() {
        if (installedCrashHandler) return;
        installedCrashHandler = true;
        try {
            final Thread.UncaughtExceptionHandler previous =
                    Thread.getDefaultUncaughtExceptionHandler();
            Thread.setDefaultUncaughtExceptionHandler((thread, throwable) -> {
                try {
                    StringWriter sw = new StringWriter();
                    throwable.printStackTrace(new PrintWriter(sw));
                    String msg = "thread=" + thread.getName() + "\n" + sw;
                    e("CRASH", msg);
                    // Дублируем в отдельный файл и fsync: при внезапной смерти процесса
                    // буфер обычного лога может не успеть попасть на диск.
                    writeCrashFileLocked(msg);
                } catch (Throwable ignored) {}
                if (previous != null) previous.uncaughtException(thread, throwable);
            });
        } catch (Throwable ignored) {}
    }

    /** Отдельный crash-файл (перезаписывается последним крэшем) для надёжной диагностики. */
    private static void writeCrashFileLocked(@NonNull String message) {
        try {
            File dir = logFile != null ? logFile.getParentFile() : null;
            if (dir == null) return;
            File crash = new File(dir, "crash_last.txt");
            java.io.FileOutputStream fos = new java.io.FileOutputStream(crash, false);
            try {
                String payload = TS.format(new Date()) + " E/CRASH: " + message + "\n";
                fos.write(payload.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                fos.getFD().sync();
            } finally {
                fos.close();
            }
        } catch (Throwable ignored) {}
    }

    public static void d(@NonNull String tag, @NonNull String message) { write('D', tag, message); }
    public static void i(@NonNull String tag, @NonNull String message) { write('I', tag, message); }
    public static void w(@NonNull String tag, @NonNull String message) { write('W', tag, message); }
    public static void e(@NonNull String tag, @NonNull String message) { write('E', tag, message); }

    /** Log a warning with full stack trace (centralized for 9.1.1 / 1.1.4). */
    public static void w(@NonNull String tag, @NonNull String message, @NonNull Throwable t) {
        write('W', tag, message + "\n" + stackOf(t));
    }

    /** Log an error with full stack trace (centralized for 9.1.1 / 1.1.4). */
    public static void e(@NonNull String tag, @NonNull String message, @NonNull Throwable t) {
        write('E', tag, message + "\n" + stackOf(t));
    }

    private static String stackOf(Throwable t) {
        if (t == null) return "(no throwable)";
        try {
            StringWriter sw = new StringWriter();
            t.printStackTrace(new PrintWriter(sw));
            return sw.toString();
        } catch (Throwable ignored) {
            return String.valueOf(t);
        }
    }

    private static void write(char level, String tag, String message) {
        try {
            Log.println(level == 'E' ? Log.ERROR : level == 'W' ? Log.WARN : Log.INFO,
                    TAG + "/" + tag, String.valueOf(message));
        } catch (Throwable ignored) {}

        synchronized (LOCK) {
            if (logFile == null) return;
            try {
                if (logFile.length() > MAX_BYTES) rotateLocked();
                FileWriter fw = new FileWriter(logFile, true);
                try {
                    fw.write(TS.format(new Date()));
                    fw.write(' ');
                    fw.write(level);
                    fw.write('/');
                    fw.write(tag);
                    fw.write(": ");
                    fw.write(String.valueOf(message));
                    fw.write('\n');
                } finally {
                    fw.close();
                }
            } catch (Throwable ignored) {}
        }
    }

    private static void rotateLocked() {
        try {
            File old = new File(logFile.getParentFile(), "hydra.old.log");
            if (old.exists()) old.delete();
            logFile.renameTo(old);
            logFile = new File(logFile.getParentFile(), "hydra.log");
        } catch (Throwable ignored) {}
    }

    /**
     * Return the last {@code maxChars} characters of the log (newest lines).
     * The rotated previous file is included too: a noisy burst can rotate the
     * log within seconds and would otherwise drop the lines we are looking for.
     */
    @NonNull public static String readTail(int maxChars) {
        synchronized (LOCK) {
            if (logFile == null) return Str.get(R.string.diag_log_empty);
            File old = new File(logFile.getParentFile(), "hydra.old.log");
            File crash = new File(logFile.getParentFile(), "crash_last.txt");
            if (!logFile.exists() && !old.exists() && !crash.exists()) return Str.get(R.string.diag_log_empty);
            StringBuilder sb = new StringBuilder();
            // crash_last.txt первым: последний крэш важнее обычного хвоста.
            for (File f : new File[]{crash, old, logFile}) {
                if (f == null || !f.exists()) continue;
                try (BufferedReader r = new BufferedReader(new FileReader(f))) {
                    String line;
                    while ((line = r.readLine()) != null) {
                        sb.append(line).append('\n');
                    }
                } catch (Throwable t) {
                    return Str.get(R.string.diag_log_unreadable, t);
                }
            }
            if (sb.length() > maxChars) {
                return Str.get(R.string.diag_log_truncated) + "\n" + sb.substring(sb.length() - maxChars);
            }
            return sb.toString();
        }
    }

    public static long size() {
        synchronized (LOCK) {
            return logFile == null ? 0L : logFile.length();
        }
    }

    @NonNull public static String fileName() {
        synchronized (LOCK) {
            return logFile == null ? "" : logFile.getName();
        }
    }

    public static void clear() {
        synchronized (LOCK) {
            if (logFile == null) return;
            try {
                if (logFile.exists()) {
                    FileWriter fw = new FileWriter(logFile, false);
                    fw.close();
                }
                File old = new File(logFile.getParentFile(), "hydra.old.log");
                if (old.exists()) old.delete();
            } catch (Throwable ignored) {}
        }
        i("APP", "log cleared");
    }
}
