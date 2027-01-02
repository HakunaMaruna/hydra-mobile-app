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
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Syncs personal chat folders, archive and favorites with the panel server
 * ({@code /api/me/folders}) using the signed-in account's Basic credentials.
 * Same pattern as {@link PinnedSync}: the local store stays usable offline; a
 * pull/push pass runs on login and when the chats screen resumes.
 *
 * Payload: {@code {rev, folders, deleted, archive, favorites}}. Deleted folder
 * ids are kept as server-side tombstones so a stale device cannot resurrect a
 * folder that another device deleted.
 *
 * Concurrency:
 *  - revision conflict (409): the pending local edit is rebased onto the fresh
 *    server snapshot (local folders win by id, server-only folders are kept,
 *    server tombstones and local pending deletions remove folders) and pushed
 *    once more with the new base revision;
 *  - a local edit made while a push is in flight bumps the store stamp, so the
 *    in-flight response never overwrites it — the store stays dirty and the
 *    next pass sends the newer snapshot.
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
        boolean dirty = FoldersStore.isDirty(app);

        if (!dirty) {
            JSONObject remote = fetch(creds);
            if (remote == null) return; // offline/auth failure: keep local state
            int remoteRev = remote.optInt("rev", 0);
            int localRev = FoldersStore.rev(app);
            List<ChatFolder> local = FoldersStore.list(app);
            List<ChatFolder> remoteFolders = parseFolders(remote.optJSONArray("folders"));
            if (remoteRev != localRev || (local.isEmpty() && !remoteFolders.isEmpty())) {
                applySnapshot(app, remote);
            }
            return;
        }

        // Dirty path: push local snapshot based on the last known revision.
        List<ChatFolder> local = FoldersStore.list(app);
        List<String> pendingDeleted = FoldersStore.pendingDeleted(app);
        List<String> archive = ChatFolders.archivedPeers(app);
        JSONArray favorites = ChatFolders.favoritesJson(app);
        long stampBefore = FoldersStore.stamp(app);
        int baseRev = FoldersStore.rev(app);
        JSONObject resp = post(creds, baseRev, local, pendingDeleted, archive, favorites);
        if (resp == null) return; // transport failure: keep dirty for retry

        String error = resp.optString("error", "");
        if ("conflict".equals(error)) {
            // Another device moved the revision. Rebase: fresh server list as the
            // base, drop tombstoned ids, overlay the newest local folders by id.
            List<ChatFolder> serverFolders = parseFolders(resp.optJSONArray("folders"));
            int serverRev = resp.optInt("rev", 0);
            Set<String> serverDeleted = new HashSet<>(parseStringList(resp.optJSONArray("deleted")));
            List<ChatFolder> merged = merge(serverFolders, FoldersStore.list(app), pendingDeleted, serverDeleted);
            FoldersStore.applyRebased(app, merged, serverRev);
            FoldersStore.markConflict(app);
            long stampAfterRebase = FoldersStore.stamp(app);
            JSONObject retry = post(creds, serverRev, merged, pendingDeleted, archive, favorites);
            if (retry == null) return; // still dirty with merged snapshot; next pass retries
            String retryError = retry.optString("error", "");
            if (!retryError.isEmpty()) {
                DiagLog.w("FOLDERS", "rebase push rejected: " + retryError);
                return;
            }
            if (FoldersStore.stamp(app) == stampAfterRebase) {
                applySnapshot(app, retry);
            } else {
                // A newer local edit landed meanwhile: keep it, advance base rev.
                FoldersStore.setRev(app, retry.optInt("rev", serverRev + 1));
                FoldersStore.markDirty(app);
            }
            return;
        }
        if (!error.isEmpty()) {
            // Server-side validation error: keep the payload dirty (it will be
            // retried) but surface the reason in diagnostics.
            DiagLog.w("FOLDERS", "push rejected: " + error);
            return;
        }
        if (FoldersStore.stamp(app) != stampBefore) {
            // Local edit during the in-flight POST: never overwrite it; just move
            // the base revision forward so the next push is accepted.
            FoldersStore.setRev(app, resp.optInt("rev", baseRev + 1));
            FoldersStore.markDirty(app);
            return;
        }
        applySnapshot(app, resp);
    }

    /**
     * Merge: server order as the base, tombstones/pending deletions remove ids,
     * local folders override matching ids, local-only ones are appended.
     */
    @NonNull
    private static List<ChatFolder> merge(@NonNull List<ChatFolder> server, @NonNull List<ChatFolder> local,
                                          @NonNull List<String> pendingDeleted, @NonNull Set<String> serverDeleted) {
        Set<String> removed = new HashSet<>(pendingDeleted);
        Map<String, ChatFolder> byId = new LinkedHashMap<>();
        for (ChatFolder f : server) {
            if (removed.contains(f.id) || serverDeleted.contains(f.id)) continue;
            byId.put(f.id, f);
        }
        for (ChatFolder f : local) {
            if (removed.contains(f.id) || serverDeleted.contains(f.id)) continue;
            byId.put(f.id, f);
        }
        List<ChatFolder> out = new ArrayList<>(byId.values());
        if (out.size() > ChatFolder.MAX_FOLDERS) out = new ArrayList<>(out.subList(0, ChatFolder.MAX_FOLDERS));
        return out;
    }

    /** Applies a server snapshot (folders, archive, favorites) and clears pending deletions. */
    private static void applySnapshot(Context app, JSONObject snapshot) {
        List<ChatFolder> folders = parseFolders(snapshot.optJSONArray("folders"));
        int rev = snapshot.optInt("rev", FoldersStore.rev(app));
        FoldersStore.applyServer(app, folders, rev);
        ChatFolders.replaceArchived(app, parseStringList(snapshot.optJSONArray("archive")));
        JSONArray favs = snapshot.optJSONArray("favorites");
        ChatFolders.replaceFavorites(app, favs == null ? new JSONArray() : favs);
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

    private static List<String> parseStringList(@Nullable JSONArray arr) {
        List<String> out = new ArrayList<>();
        if (arr == null) return out;
        for (int i = 0; i < arr.length() && out.size() < 1000; i++) {
            String v = arr.optString(i, "");
            if (!v.isEmpty() && !out.contains(v)) out.add(v);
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
    private static JSONObject post(String[] creds, int baseRev, List<ChatFolder> folders,
                                   List<String> deleted, List<String> archive, JSONArray favorites) {
        HttpURLConnection conn = null;
        try {
            conn = open("POST", creds);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            JSONArray arr = new JSONArray();
            for (ChatFolder f : folders) arr.put(f.toJson());
            String body = new JSONObject()
                    .put("rev", baseRev)
                    .put("folders", arr)
                    .put("deleted", new JSONArray(deleted))
                    .put("archive", new JSONArray(archive))
                    .put("favorites", favorites)
                    .toString();
            try (OutputStream out = conn.getOutputStream()) {
                out.write(body.getBytes(StandardCharsets.UTF_8));
            }
            int code = conn.getResponseCode();
            InputStream in = code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream();
            JSONObject resp = in == null ? null : readJson(in);
            if (code == 409) {
                return resp != null && resp.has("folders") ? resp : null;
            }
            if (code >= 400 && code < 500) {
                // Validation/rate-limit error body carries a machine-readable reason.
                return resp != null ? resp : null;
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
