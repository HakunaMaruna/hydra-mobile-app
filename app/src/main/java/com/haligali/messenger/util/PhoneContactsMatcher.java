package com.haligali.messenger.util;

import androidx.annotation.NonNull;

import android.content.Context;
import android.database.Cursor;
import android.provider.ContactsContract;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Privacy-preserving phone-book matching.
 *
 * <p>Reads local contacts (name + phone), normalizes numbers, hashes them locally, and sends only:
 * own account jid + own phone hash + contact hashes to the matching endpoint over HTTPS.
 * Raw phone numbers and contact names are never uploaded.
 *
 * <p>Server returns JIDs of opted-in users whose match is mutual (both sides have each other),
 * which matches the product requirement ("у меня есть Вася, у Васи есть я").
 */
public final class PhoneContactsMatcher {
    // Default endpoint (can be moved to config). Kept explicit and HTTPS-only.
    private static final String DEFAULT_ENDPOINT = "https://hydra.h2onetwork.pro/phonebook/sync";

    public static final class Match {
        public final String jid;
        public final String localName;
        public Match(String jid, String localName) { this.jid = jid; this.localName = localName; }
    }

    private PhoneContactsMatcher() {}

    @NonNull
    public static List<Match> syncAndMatch(@NonNull Context ctx, @NonNull String ownJid,
                                           @NonNull String ownPhoneNormalized) throws Exception {
        String myHash = ProfilePrefs.phoneHash(ownPhoneNormalized);
        if (myHash.isEmpty()) throw new IllegalArgumentException("empty phone hash");

        // Read local contacts: number hash -> best local display name.
        LinkedHashMap<String, String> hashToName = new LinkedHashMap<>();
        readContacts(ctx, hashToName);
        if (hashToName.isEmpty()) return new ArrayList<>();

        // Upload hashes and get mutual matches.
        Set<String> matchedJids = queryServer(ownJid, myHash, new ArrayList<>(hashToName.keySet()));
        List<Match> out = new ArrayList<>();
        for (String jid : matchedJids) {
            if (jid == null || jid.trim().isEmpty()) continue;
            String bare = bare(jid);
            if (bare.isEmpty() || bare.equalsIgnoreCase(bare(ownJid))) continue;
            // We don't know which hash matched (server returns jid only) — show jid; local name
            // is unavailable per-hash by design. Use display name fallback.
            out.add(new Match(bare, ""));
        }
        return out;
    }

    private static void readContacts(Context ctx, Map<String, String> hashToName) {
        Cursor c = null;
        try {
            c = ctx.getContentResolver().query(
                    ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                    new String[]{ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME_PRIMARY,
                            ContactsContract.CommonDataKinds.Phone.NUMBER},
                    null, null,
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME_PRIMARY + " ASC");
            if (c == null) return;
            int nameIdx = c.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME_PRIMARY);
            int numIdx = c.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER);
            while (c.moveToNext()) {
                String name = nameIdx >= 0 ? c.getString(nameIdx) : "";
                String num = numIdx >= 0 ? c.getString(numIdx) : "";
                String norm = ProfilePrefs.normalizePhone(num);
                if (norm.isEmpty()) continue;
                String hash = ProfilePrefs.phoneHash(norm);
                if (hash.isEmpty()) continue;
                if (!hashToName.containsKey(hash)) {
                    hashToName.put(hash, name == null ? "" : name.trim());
                }
            }
        } catch (SecurityException se) {
            throw se;
        } catch (Throwable ignored) {
        } finally {
            if (c != null) try { c.close(); } catch (Throwable ignored) {}
        }
    }

    @NonNull
    private static Set<String> queryServer(String ownJid, String myHash, List<String> contactHashes) throws Exception {
        JSONObject body = new JSONObject();
        body.put("jid", bare(ownJid));
        body.put("phone_hash", myHash);
        JSONArray arr = new JSONArray();
        // Limit payload to avoid abuse / huge uploads.
        int max = Math.min(contactHashes.size(), 5000);
        for (int i = 0; i < max; i++) arr.put(contactHashes.get(i));
        body.put("contacts", arr);

        HttpURLConnection conn = (HttpURLConnection) new URL(DEFAULT_ENDPOINT).openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(20000);
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        conn.setRequestProperty("Accept", "application/json");
        byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
        conn.setFixedLengthStreamingMode(payload.length);
        OutputStream os = conn.getOutputStream();
        try { os.write(payload); } finally { try { os.close(); } catch (Throwable ignored) {} }

        int code = conn.getResponseCode();
        java.io.InputStream is = (code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream();
        StringBuilder sb = new StringBuilder();
        if (is != null) {
            BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8));
            try {
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
            } finally { try { br.close(); } catch (Throwable ignored) {} }
        }
        if (code < 200 || code >= 300) {
            throw new IllegalStateException("phonebook sync HTTP " + code);
        }
        JSONObject resp = new JSONObject(sb.toString());
        JSONArray matches = resp.optJSONArray("matches");
        LinkedHashSet<String> out = new LinkedHashSet<>();
        if (matches != null) {
            for (int i = 0; i < matches.length(); i++) {
                String jid = matches.optString(i, "");
                if (jid != null && !jid.trim().isEmpty()) out.add(bare(jid));
            }
        }
        return out;
    }

    private static String bare(String jid) {
        if (jid == null) return "";
        String s = jid.trim().toLowerCase(Locale.ROOT);
        int slash = s.indexOf('/');
        if (slash >= 0) s = s.substring(0, slash);
        return s;
    }
}
