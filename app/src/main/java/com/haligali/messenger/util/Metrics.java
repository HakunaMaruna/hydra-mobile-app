package com.haligali.messenger.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONObject;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Lightweight in-process metrics (remediation 9.2.1).
 *
 * <p>Counters/timings are kept in memory and mirrored to {@link DiagLog} so they
 * are visible in diagnostics exports. Not a full telemetry pipeline.</p>
 */
public final class Metrics {
    private Metrics() {}

    private static final AtomicLong OMEMO_DECRYPT_OK = new AtomicLong();
    private static final AtomicLong OMEMO_DECRYPT_FAIL = new AtomicLong();
    private static final AtomicLong MSG_SENT = new AtomicLong();
    private static final AtomicLong MSG_DELIVERED = new AtomicLong();
    private static final AtomicLong CATALOG_OPEN_COUNT = new AtomicLong();
    private static final AtomicLong CATALOG_OPEN_TOTAL_MS = new AtomicLong();
    private static final AtomicLong CATALOG_OPEN_LAST_MS = new AtomicLong();

    public static void omemoDecryptOk() {
        OMEMO_DECRYPT_OK.incrementAndGet();
    }

    public static void omemoDecryptFail(@NonNull String peer, @NonNull String reason) {
        long fail = OMEMO_DECRYPT_FAIL.incrementAndGet();
        long ok = OMEMO_DECRYPT_OK.get();
        long total = ok + fail;
        long pctFail = total == 0 ? 0 : (fail * 100 / total);
        DiagLog.w("METRIC", "omemo_decrypt_fail peer=" + peer + " reason=" + reason
                + " fail=" + fail + " ok=" + ok + " failPct=" + pctFail);
    }

    public static void messageSent() { MSG_SENT.incrementAndGet(); }

    public static void messageDelivered(long sentAtMs) {
        long delivered = MSG_DELIVERED.incrementAndGet();
        if (sentAtMs > 0) {
            long ms = Math.max(0, System.currentTimeMillis() - sentAtMs);
            DiagLog.i("METRIC", "msg_delivery ms=" + ms + " deliveredCount=" + delivered);
        } else {
            DiagLog.i("METRIC", "msg_delivery deliveredCount=" + delivered);
        }
    }

    public static void catalogOpened(long durationMs) {
        long count = CATALOG_OPEN_COUNT.incrementAndGet();
        long total = CATALOG_OPEN_TOTAL_MS.addAndGet(Math.max(0, durationMs));
        CATALOG_OPEN_LAST_MS.set(durationMs);
        long avg = count == 0 ? 0 : (total / count);
        DiagLog.i("METRIC", "catalog_open ms=" + durationMs + " avgMs=" + avg + " count=" + count);
    }

    @Nullable public static String snapshot() {
        long ok = OMEMO_DECRYPT_OK.get();
        long fail = OMEMO_DECRYPT_FAIL.get();
        long total = ok + fail;
        long pctFail = total == 0 ? 0 : (fail * 100 / total);
        long catCount = CATALOG_OPEN_COUNT.get();
        long catAvg = catCount == 0 ? 0 : (CATALOG_OPEN_TOTAL_MS.get() / catCount);
        return "omemo_ok=" + ok
                + " omemo_fail=" + fail
                + " omemo_fail_pct=" + pctFail
                + " msg_sent=" + MSG_SENT.get()
                + " msg_delivered=" + MSG_DELIVERED.get()
                + " catalog_open_count=" + catCount
                + " catalog_open_avg_ms=" + catAvg
                + " catalog_open_last_ms=" + CATALOG_OPEN_LAST_MS.get();
    }

    /** JSON snapshot for panel telemetry (no PII, no message content). */
    @NonNull public static JSONObject snapshotJson() {
        JSONObject o = new JSONObject();
        try {
            long ok = OMEMO_DECRYPT_OK.get();
            long fail = OMEMO_DECRYPT_FAIL.get();
            long total = ok + fail;
            long pctFail = total == 0 ? 0 : (fail * 100 / total);
            long catCount = CATALOG_OPEN_COUNT.get();
            long catAvg = catCount == 0 ? 0 : (CATALOG_OPEN_TOTAL_MS.get() / catCount);
            o.put("omemo_decrypt_ok", ok);
            o.put("omemo_decrypt_fail", fail);
            o.put("omemo_decrypt_fail_pct", pctFail);
            o.put("msg_sent", MSG_SENT.get());
            o.put("msg_delivered", MSG_DELIVERED.get());
            o.put("catalog_open_count", catCount);
            o.put("catalog_open_avg_ms", catAvg);
            o.put("catalog_open_last_ms", CATALOG_OPEN_LAST_MS.get());
        } catch (Throwable ignored) {}
        return o;
    }
}
