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
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Syncs personal chat folders with the panel server ({@code /api/me/folders})
 * using the signed-in account's Basic credentials. Same pattern as
 * {@link PinnedSync}: the local store stays usable offline; a pull/push pass
 * runs on login and when the chats screen resumes. Concurrent edits are
 * resolved by revision: the server answers 409 + its snapshot when the base
 * revision is stale, and the client adopts the server state (last write wins).
 * No credentials or folder contents are ever logged.
 */
public final class FoldersSync {
    private static final String ENDPOINT = "https://panel.hydrachat.online/api/me/folders";
    private static final ExecutorService EXEC = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "folders-sync");
        t.setDaemon(true);
        return t;
    });
    private static final AtomicBoolean SYNCING = new AtomicBoolean(false);

    private FoldersSync() {}

    /** Push local changes / pull remote changes. Safe to call often. */
    public static void syncAllAsync(@NonNull Context ctx, @Nullable Runnable onDone) {
        final Context app = ctx.getApplicationContext();
        if (!SYNCING.compareAndSet(false, true)) {
            if (onDone != null) new Handler(Looper.getMainLooper()).post(onDone);
            return;
        }
        EXEC.execute(() -> {
            try {
                syncBlocking(app);
            } catch (Throwable t) {
                DiagLog.w("FOLDERS", "sync failed: " + t);
            } finally {
                SYNCING.set(false);
                if (onDone != null) new Handler(Looper.getMainLooper()).post(onDone);
            }
        });
    }

    /** Fire-and-forget push after a local folder edit. */
    public static void pushAsync(@NonNull Context ctx) {
        syncAllAsync(ctx, null);
    }

    private static void syncBlocking(@NonNull Context app) {
        String[] creds = credentials(app);
        if (creds == null) return;
        JSONObject remote = fetch(creds);
        if (remote == null) return; // offline/auth failure: keep local state

        List<ChatFolder> local = FoldersStore.list(app);
        boolean dirty = FoldersStore.isDirty(app);
        int localRev = FoldersStore.rev(app);

        if (dirty) {
            JSONArray arr = new JSONArray();
            for (ChatFolder f : local) arr.put(f.toJson());
            JSONObject resp = post(creds, localRev, arr);
            if (resp == null) return; // keep dirty for retry
            // Both 200 (saved) and 409 (conflict) carry the authoritative snapshot.
            applySnapshot(app, resp);
            return;
        }

        int remoteRev = remote.optInt("rev", 0);
        List<ChatFolder> remoteFolders = parseFolders(remote.optJSONArray("folders"));
        boolean adopt = remoteRev != localRev || (local.isEmpty() && !remoteFolders.isEmpty());
        if (adopt) {
            FoldersStore.applyServer(app, remoteFolders, remoteRev);
        }
    }

    private static void applySnapshot(Context app, JSONObject resp) {
        List<ChatFolder> folders = parseFolders(resp.optJSONArray("folders"));
        int rev = resp.optInt("rev", FoldersStore.rev(app));
        FoldersStore.applyServer(app, folders, rev);
    }

    private static List<ChatFolder> parseFolders(@Nullable JSONArray arr) {
        List<ChatFolder> out = new ArrayList<>();
        if (arr == null) return out;
        for (int i = 0; i < arr.length() && out.size() < ChatFolder.MAX_FOLDERS; i++) {
            ChatFolder f = ChatFolder.fromJson(arr.optJSONObject(i));
            if (f != null) out.add(f);
        }
        return out;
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
        } catch (RuntimeException e) {
            // Not signed in yet: skip silently.
            DiagLog.w("FOLDERS", "credentials unavailable: " + e);
        }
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
    private static JSONObject fetch(String[] creds) {
        HttpURLConnection conn = null;
        try {
            conn = open("GET", creds);
            int code = conn.getResponseCode();
            if (code != 200) {
                DiagLog.w("FOLDERS", "get failed code=" + code);
                return null;
            }
            return readJson(conn.getInputStream());
        } catch (Throwable t) {
            DiagLog.w("FOLDERS", "get failed: " + t);
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    @Nullable
    private static JSONObject post(String[] creds, int baseRev, JSONArray folders) {
        HttpURLConnection conn = null;
        try {
            conn = open("POST", creds);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            String body = new JSONObject().put("rev", baseRev).put("folders", folders).toString();
            try (OutputStream out = conn.getOutputStream()) {
                out.write(body.getBytes(StandardCharsets.UTF_8));
            }
            int code = conn.getResponseCode();
            InputStream in = code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream();
            JSONObject resp = in == null ? null : readJson(in);
            if (code == 409) {
                // Stale revision: server snapshot wins; adopt it locally.
                return resp != null && resp.has("folders") ? resp : null;
            }
            if (code < 200 || code >= 300) {
                DiagLog.w("FOLDERS", "post failed code=" + code);
                return null;
            }
            return resp;
        } catch (Throwable t) {
            DiagLog.w("FOLDERS", "post failed: " + t);
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    @Nullable
    private static JSONObject readJson(InputStream in) throws Exception {
        try (InputStream src = in; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = src.read(buf)) >= 0) {
                if (out.size() + n > 512 * 1024) return null;
                out.write(buf, 0, n);
            }
            return new JSONObject(out.toString("UTF-8"));
        }
    }
}
