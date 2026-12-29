package com.haligali.messenger.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import com.haligali.messenger.XmppManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Syncs personal pinned-message IDs with the panel server
 * ({@code /api/me/pins}) using the signed-in account's Basic credentials.
 * Local changes are pushed immediately; a full pull/merge runs on login and
 * when a chat screen resumes. Failures keep local state and stay dirty for
 * the next attempt. No credentials or message text are ever logged.
 */
public final class PinnedSync {
    private static final String ENDPOINT = "https://panel.hydrachat.online/api/me/pins";
    private static final ExecutorService EXEC = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "pinned-sync");
        t.setDaemon(true);
        return t;
    });
    private static final AtomicBoolean SYNCING = new AtomicBoolean(false);

    private PinnedSync() {}

    /** Push one peer's current local list after a local pin/unpin/clear. */
    public static void pushPeerAsync(@NonNull Context ctx, @Nullable String peer) {
        final Context app = ctx.getApplicationContext();
        final String p = PinnedStore.normPeer(peer);
        if (p.isEmpty()) return;
        EXEC.execute(() -> {
            try {
                int ver = PinnedStore.version(app, p);
                List<String> ids = PinnedStore.list(app, p);
                if (postPeer(app, p, ids)) {
                    PinnedStore.clearDirtyIfVersion(app, p, ver);
                }
            } catch (Throwable t) {
                try { DiagLog.w("PINS", "push failed peer=" + p + ": " + t); } catch (Throwable ignored) {}
            }
        });
    }

    /**
     * Pull server pins, migrate legacy local-only pins once, push pending
     * local edits, then apply the server snapshot to non-dirty peers.
     * {@code onDone} (if any) runs on the main thread after completion.
     */
    public static void syncAllAsync(@NonNull Context ctx, @Nullable Runnable onDone) {
        final Context app = ctx.getApplicationContext();
        if (!SYNCING.compareAndSet(false, true)) {
            if (onDone != null) new Handler(Looper.getMainLooper()).post(onDone);
            return;
        }
        EXEC.execute(() -> {
            try {
                syncAllBlocking(app);
            } catch (Throwable t) {
                try { DiagLog.w("PINS", "sync failed: " + t); } catch (Throwable ignored) {}
            } finally {
                SYNCING.set(false);
                if (onDone != null) new Handler(Looper.getMainLooper()).post(onDone);
            }
        });
    }

    private static void syncAllBlocking(@NonNull Context app) {
        Map<String, List<String>> server = fetchAll(app);
        if (server == null) return; // network/auth failure: keep local state intact

        // First sync after upgrading from local-only pins: upload non-empty
        // local pins for chats the server doesn't know yet. Chats already on
        // the server stay server-authoritative so another device isn't clobbered.
        if (!PinnedStore.isMigrated(app)) {
            for (String peer : PinnedStore.localPeers(app)) {
                List<String> local = PinnedStore.list(app, peer);
                if (local.isEmpty()) continue;
                List<String> remote = server.get(peer);
                if (remote == null || remote.isEmpty()) PinnedStore.markDirty(app, peer);
            }
            PinnedStore.markMigrated(app);
        }

        // Push dirty peers (including migrated and offline edits). Peers whose
        // push fails remain dirty and are skipped by replaceFromServer below.
        Set<String> check = new HashSet<>(PinnedStore.localPeers(app));
        for (String peer : check) {
            if (!PinnedStore.isDirty(app, peer)) continue;
            int ver = PinnedStore.version(app, peer);
            List<String> ids = PinnedStore.list(app, peer);
            if (postPeer(app, peer, ids)) {
                PinnedStore.clearDirtyIfVersion(app, peer, ver);
                if (ids.isEmpty()) server.remove(peer);
                else server.put(peer, ids);
            }
        }
        PinnedStore.replaceFromServer(app, server);
    }

    @Nullable
    private static String[] credentials(Context ctx) {
        try {
            XmppManager xm = XmppManager.get(ctx);
            String user = xm.ownLocalpart();
            String pw = xm.savedPassword();
            if (user != null && !user.isEmpty() && pw != null && !pw.isEmpty()) {
                return new String[]{user, pw};
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static HttpURLConnection open(String method, String[] creds) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(ENDPOINT).openConnection();
        conn.setRequestMethod(method);
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(20000);
        conn.setRequestProperty("Accept", "application/json");
        String basic = Base64.getEncoder().encodeToString(
                (creds[0] + ":" + creds[1]).getBytes(StandardCharsets.UTF_8));
        conn.setRequestProperty("Authorization", "Basic " + basic);
        return conn;
    }

    @Nullable
    private static Map<String, List<String>> fetchAll(Context ctx) {
        String[] creds = credentials(ctx);
        if (creds == null) return null;
        HttpURLConnection conn = null;
        try {
            conn = open("GET", creds);
            int code = conn.getResponseCode();
            if (code != 200) {
                DiagLog.w("PINS", "get failed code=" + code);
                return null;
            }
            String text;
            try (InputStream in = conn.getInputStream();
                 ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) >= 0) {
                    if (out.size() + n > 512 * 1024) return null;
                    out.write(buf, 0, n);
                }
                text = out.toString("UTF-8");
            }
            JSONObject pins = new JSONObject(text).optJSONObject("pins");
            if (pins == null) return null;
            Map<String, List<String>> out = new HashMap<>();
            java.util.Iterator<String> rawIt = pins.keys();
            while (rawIt.hasNext()) {
                String rawPeer = rawIt.next();
                JSONArray arr = pins.optJSONArray(rawPeer);
                String peer = PinnedStore.normPeer(rawPeer);
                if (peer.isEmpty() || arr == null) continue;
                List<String> ids = new ArrayList<>();
                for (int i = 0; i < arr.length(); i++) {
                    String id = arr.optString(i, "");
                    if (!id.isEmpty() && !ids.contains(id)) ids.add(id);
                }
                out.put(peer, ids);
            }
            return out;
        } catch (Throwable t) {
            try { DiagLog.w("PINS", "get failed: " + t); } catch (Throwable ignored) {}
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static boolean postPeer(Context ctx, String peer, List<String> ids) {
        String[] creds = credentials(ctx);
        if (creds == null) return false;
        HttpURLConnection conn = null;
        try {
            conn = open("POST", creds);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            JSONArray arr = new JSONArray();
            for (String id : ids) if (id != null) arr.put(id);
            String body = new JSONObject().put("peer", peer).put("ids", arr).toString();
            try (OutputStream out = conn.getOutputStream()) {
                out.write(body.getBytes(StandardCharsets.UTF_8));
            }
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                DiagLog.w("PINS", "post failed code=" + code);
                return false;
            }
            return true;
        } catch (Throwable t) {
            try { DiagLog.w("PINS", "post failed: " + t); } catch (Throwable ignored) {}
            return false;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }
}
