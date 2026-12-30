package com.haligali.messenger.util;

import android.content.Context;
import android.util.Base64;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.haligali.messenger.XmppManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * Thin HTTPS client for Hydra account-security endpoints (password change,
 * recovery email, TOTP 2FA). Blocking calls: run them off the main thread.
 * Never logs request bodies, passwords, codes or tokens.
 */
public final class AccountSecurityApi {
    private static final String PANEL_BASE = "https://panel.hydrachat.online";
    private static final String PUBLIC_BASE = "https://hydrachat.online";
    private static final int CONNECT_TIMEOUT_MS = 15000;
    private static final int READ_TIMEOUT_MS = 15000;

    private AccountSecurityApi() {}

    /** Result of one API call. {@code status == 0} means a network failure. */
    public static final class Result {
        public final boolean ok;
        public final boolean parsed;
        public final int status;
        @NonNull public final String error;
        @NonNull public final JSONObject json;

        Result(boolean ok, boolean parsed, int status, @NonNull String error, @NonNull JSONObject json) {
            this.ok = ok;
            this.parsed = parsed;
            this.status = status;
            this.error = error;
            this.json = json;
        }

        public boolean isNetworkError() { return status == 0; }
    }

    // ---------------- authenticated account security (/api/me/security) ----------------

    public static Result status(@NonNull Context ctx) {
        return authed(ctx, "GET", "/api/me/security", null);
    }

    public static Result changePassword(@NonNull Context ctx, @NonNull String current,
                                        @NonNull String next, boolean logoutOther) {
        JSONObject body = new JSONObject();
        try {
            body.put("currentPassword", current);
            body.put("newPassword", next);
            body.put("logoutOther", logoutOther);
        } catch (Throwable ignored) {}
        return authed(ctx, "POST", "/api/me/security/password/change", body);
    }

    public static Result sendEmailCode(@NonNull Context ctx, @NonNull String email) {
        JSONObject body = new JSONObject();
        try { body.put("email", email); } catch (Throwable ignored) {}
        return authed(ctx, "POST", "/api/me/security/email/send", body);
    }

    public static Result verifyEmailCode(@NonNull Context ctx, @NonNull String code) {
        JSONObject body = new JSONObject();
        try { body.put("code", code); } catch (Throwable ignored) {}
        return authed(ctx, "POST", "/api/me/security/email/verify", body);
    }

    public static Result totpSetup(@NonNull Context ctx) {
        return authed(ctx, "POST", "/api/me/security/totp/setup", new JSONObject());
    }

    public static Result totpEnable(@NonNull Context ctx, @NonNull String code) {
        JSONObject body = new JSONObject();
        try { body.put("code", code); } catch (Throwable ignored) {}
        return authed(ctx, "POST", "/api/me/security/totp/enable", body);
    }

    public static Result totpDisable(@NonNull Context ctx, @NonNull String password,
                                     @NonNull String code) {
        JSONObject body = new JSONObject();
        try {
            body.put("password", password);
            body.put("code", code);
        } catch (Throwable ignored) {}
        return authed(ctx, "POST", "/api/me/security/totp/disable", body);
    }

    public static Result regenerateBackupCodes(@NonNull Context ctx, @NonNull String password) {
        JSONObject body = new JSONObject();
        try { body.put("password", password); } catch (Throwable ignored) {}
        return authed(ctx, "POST", "/api/me/security/backup-codes/regenerate", body);
    }

    // ---------------- public auth endpoints (/api/auth/*) ----------------

    public static Result loginCheck(@NonNull String username, @NonNull String password) {
        JSONObject body = new JSONObject();
        try {
            body.put("username", username);
            body.put("password", password);
        } catch (Throwable ignored) {}
        return request("POST", PUBLIC_BASE + "/api/auth/login/check", null, body);
    }

    public static Result loginVerify(@NonNull String username, @NonNull String password,
                                     @NonNull String code) {
        JSONObject body = new JSONObject();
        try {
            body.put("username", username);
            body.put("password", password);
            body.put("code", code);
        } catch (Throwable ignored) {}
        return request("POST", PUBLIC_BASE + "/api/auth/login/verify", null, body);
    }

    public static Result forgotPassword(@NonNull String identifier) {
        JSONObject body = new JSONObject();
        try { body.put("identifier", identifier); } catch (Throwable ignored) {}
        return request("POST", PUBLIC_BASE + "/api/auth/password/forgot", null, body);
    }

    public static Result resetPassword(@NonNull String identifier, @NonNull String code,
                                       @NonNull String newPassword) {
        JSONObject body = new JSONObject();
        try {
            body.put("identifier", identifier);
            body.put("code", code);
            body.put("newPassword", newPassword);
        } catch (Throwable ignored) {}
        return request("POST", PUBLIC_BASE + "/api/auth/password/reset", null, body);
    }

    // ---------------- transport ----------------

    private static Result authed(Context ctx, String method, String path, @Nullable JSONObject body) {
        String[] creds = credentials(ctx);
        if (creds == null) {
            return new Result(false, false, 401, "unauthorized", new JSONObject());
        }
        return request(method, PANEL_BASE + path, creds, body);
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
        } catch (Throwable t) {
            // Not signed in or keystore unavailable: caller shows a generic error.
        }
        return null;
    }

    private static Result request(String method, String url, @Nullable String[] creds,
                                  @Nullable JSONObject body) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setRequestMethod(method);
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setUseCaches(false);
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("Cache-Control", "no-store");
            if (creds != null) {
                String raw = creds[0] + ":" + creds[1];
                String basic = Base64.encodeToString(raw.getBytes(StandardCharsets.UTF_8),
                        Base64.NO_WRAP);
                conn.setRequestProperty("Authorization", "Basic " + basic);
            }
            if (body != null) {
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(bytes);
                }
            }
            int status = conn.getResponseCode();
            InputStream in = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
            String text = readAll(in);
            JSONObject json = null;
            boolean parsed = false;
            if (text != null && !text.trim().isEmpty()) {
                try {
                    json = new JSONObject(text);
                    parsed = true;
                } catch (Throwable ignored) {}
            }
            if (json == null) json = new JSONObject();
            // Fail closed: empty/non-JSON/2xx without an explicit ok are never success.
            boolean ok = parsed && status >= 200 && status < 300
                    && !json.has("error")
                    && (!json.has("ok") || json.optBoolean("ok", false));
            String error;
            if (ok) {
                error = "";
            } else if (parsed && json.has("error")) {
                error = json.optString("error", "http_" + status);
            } else if (!parsed && status >= 200 && status < 300) {
                error = "invalid_response";
            } else {
                error = "http_" + status;
            }
            return new Result(ok, parsed, status, error, json);
        } catch (Throwable t) {
            // Network/parse failure: do not include URL query or payload in logs.
            DiagLog.w("SECURITY_API", "request failed: " + t.getClass().getSimpleName());
            return new Result(false, false, 0, "network", new JSONObject());
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    @Nullable
    private static String readAll(@Nullable InputStream in) {
        if (in == null) return null;
        try (InputStream stream = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = stream.read(buf)) > 0) out.write(buf, 0, n);
            return out.toString("UTF-8");
        } catch (Throwable t) {
            return null;
        }
    }

    @NonNull
    public static String[] backupCodes(@NonNull Result result) {
        JSONArray arr = result.json.optJSONArray("backupCodes");
        if (arr == null) return new String[0];
        String[] out = new String[arr.length()];
        for (int i = 0; i < arr.length(); i++) out[i] = arr.optString(i, "");
        return out;
    }
}
