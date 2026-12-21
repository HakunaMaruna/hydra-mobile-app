package com.haligali.messenger.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;

import java.io.IOException;
import java.io.StringReader;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * Strict schema validation for incoming API JSON (remediation 2.3.2).
 *
 * <p>Uses Gson to parse JSON with {@code lenient=false} and validates required
 * fields and field types before the rest of the app touches the payload.
 * Failures are reported as {@link AppException} with code {@code PARSE}.</p>
 */
public final class ApiJson {
    private ApiJson() {}

    /** Parse a strict JSON object; rejects malformed/lenient JSON. */
    @NonNull public static JsonObject parseObjectStrict(@Nullable String text, @NonNull String what) throws AppException {
        if (text == null || text.trim().isEmpty()) {
            throw new AppException(AppException.Code.PARSE, what + ": empty body");
        }
        try {
            JsonReader reader = new JsonReader(new StringReader(text));
            reader.setLenient(false);
            JsonElement el = readStrict(reader);
            if (reader.peek() != JsonToken.END_DOCUMENT) {
                throw new AppException(AppException.Code.PARSE, what + ": trailing data");
            }
            if (el == null || !el.isJsonObject()) {
                throw new AppException(AppException.Code.PARSE, what + ": expected JSON object");
            }
            return el.getAsJsonObject();
        } catch (AppException e) {
            throw e;
        } catch (Throwable t) {
            throw new AppException(AppException.Code.PARSE, what + ": invalid JSON", t);
        }
    }

    /**
     * Parse one JSON value with a strict {@link JsonReader} (unquoted names,
     * single quotes, comments and trailing commas are rejected).
     */
    private static JsonElement readStrict(JsonReader r) throws IOException {
        JsonToken token = r.peek();
        switch (token) {
            case BEGIN_OBJECT: {
                JsonObject obj = new JsonObject();
                r.beginObject();
                while (r.hasNext()) {
                    String name = r.nextName();
                    if (obj.has(name)) {
                        throw new IOException("duplicate key: " + name);
                    }
                    obj.add(name, readStrict(r));
                }
                r.endObject();
                return obj;
            }
            case BEGIN_ARRAY: {
                JsonArray arr = new JsonArray();
                r.beginArray();
                while (r.hasNext()) arr.add(readStrict(r));
                r.endArray();
                return arr;
            }
            case STRING:
                return new JsonPrimitive(r.nextString());
            case NUMBER:
                return new JsonPrimitive(new BigDecimal(r.nextString()));
            case BOOLEAN:
                return new JsonPrimitive(r.nextBoolean());
            case NULL:
                r.nextNull();
                return JsonNull.INSTANCE;
            default:
                throw new IOException("unexpected token: " + token);
        }
    }

    /** Validate the public bot metadata object returned under {@code {"bot": ...}}. */
    @NonNull public static JsonObject validateBot(@Nullable JsonObject bot) throws AppException {
        if (bot == null) throw new AppException(AppException.Code.PARSE, "bot: missing object");
        requireString(bot, "name", "bot", true);
        optString(bot, "jid", "bot");
        optString(bot, "username", "bot");
        optString(bot, "displayName", "bot");
        optString(bot, "owner", "bot");
        optString(bot, "description", "bot");
        optString(bot, "about", "bot");
        optString(bot, "created", "bot");
        optBoolean(bot, "system", "bot");
        optBoolean(bot, "featured", "bot");
        optBoolean(bot, "public", "bot");
        optStringArray(bot, "commands", "bot");
        optStringArray(bot, "tags", "bot");
        return bot;
    }

    /** Validate a public/private space object returned by the spaces API. */
    @NonNull public static JsonObject validateSpace(@Nullable JsonObject space) throws AppException {
        if (space == null) throw new AppException(AppException.Code.PARSE, "space: missing object");
        requireString(space, "slug", "space", true);
        optString(space, "name", "space");
        optString(space, "description", "space");
        optString(space, "visibility", "space");
        optString(space, "joinMode", "space");
        optString(space, "owner", "space");
        optString(space, "pinnedPost", "space");
        optBoolean(space, "listed", "space");
        optBoolean(space, "archived", "space");
        optBoolean(space, "pending", "space");
        optLong(space, "photoUpdatedAt", "space");
        optLong(space, "updatedAt", "space");
        optStringArray(space, "members", "space");
        optStringArray(space, "admins", "space");
        optStringArray(space, "moderators", "space");
        optStringArray(space, "banned", "space");
        optStringArray(space, "joinRequests", "space");
        optStringArray(space, "peers", "space");
        optStringMap(space, "peerCategories", "space");
        optObjectArray(space, "events", "space");
        return space;
    }

    @NonNull public static String requireString(@NonNull JsonObject obj, @NonNull String key, @NonNull String what, boolean nonEmpty)
            throws AppException {
        JsonElement el = obj.get(key);
        if (el == null || el.isJsonNull() || !el.isJsonPrimitive()
                || !el.getAsJsonPrimitive().isString()) {
            throw new AppException(AppException.Code.PARSE,
                    what + ": field '" + key + "' must be a string");
        }
        String value = el.getAsString();
        if (nonEmpty && value.trim().isEmpty()) {
            throw new AppException(AppException.Code.PARSE,
                    what + ": field '" + key + "' must not be empty");
        }
        return value;
    }

    @Nullable public static String optString(@NonNull JsonObject obj, @NonNull String key, @NonNull String what) throws AppException {
        JsonElement el = obj.get(key);
        if (el == null || el.isJsonNull()) return null;
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isString()) {
            throw new AppException(AppException.Code.PARSE,
                    what + ": field '" + key + "' must be a string");
        }
        return el.getAsString();
    }

    @Nullable public static Boolean optBoolean(@NonNull JsonObject obj, @NonNull String key, @NonNull String what) throws AppException {
        JsonElement el = obj.get(key);
        if (el == null || el.isJsonNull()) return null;
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isBoolean()) {
            throw new AppException(AppException.Code.PARSE,
                    what + ": field '" + key + "' must be a boolean");
        }
        return el.getAsBoolean();
    }

    @Nullable public static Long optLong(@NonNull JsonObject obj, @NonNull String key, @NonNull String what) throws AppException {
        JsonElement el = obj.get(key);
        if (el == null || el.isJsonNull()) return null;
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isNumber()) {
            throw new AppException(AppException.Code.PARSE,
                    what + ": field '" + key + "' must be a number");
        }
        try {
            return el.getAsLong();
        } catch (Throwable t) {
            throw new AppException(AppException.Code.PARSE,
                    what + ": field '" + key + "' is not a valid number", t);
        }
    }

    @Nullable public static List<String> optStringArray(@NonNull JsonObject obj, @NonNull String key, @NonNull String what)
            throws AppException {
        List<String> out = new ArrayList<>();
        JsonElement el = obj.get(key);
        if (el == null || el.isJsonNull()) return out;
        if (!el.isJsonArray()) {
            throw new AppException(AppException.Code.PARSE,
                    what + ": field '" + key + "' must be an array");
        }
        JsonArray arr = el.getAsJsonArray();
        for (JsonElement item : arr) {
            if (item == null || item.isJsonNull() || !item.isJsonPrimitive()
                    || !item.getAsJsonPrimitive().isString()) {
                throw new AppException(AppException.Code.PARSE,
                        what + ": field '" + key + "' must contain strings");
            }
            out.add(item.getAsString());
        }
        return out;
    }

    public static void optStringMap(@NonNull JsonObject obj, @NonNull String key, @NonNull String what) throws AppException {
        JsonElement el = obj.get(key);
        if (el == null || el.isJsonNull()) return;
        if (!el.isJsonObject()) {
            throw new AppException(AppException.Code.PARSE,
                    what + ": field '" + key + "' must be an object");
        }
        JsonObject map = el.getAsJsonObject();
        for (String k : map.keySet()) {
            JsonElement v = map.get(k);
            if (v == null || v.isJsonNull() || !v.isJsonPrimitive()
                    || !v.getAsJsonPrimitive().isString()) {
                throw new AppException(AppException.Code.PARSE,
                        what + ": field '" + key + "' must map to strings");
            }
        }
    }

    public static void optObjectArray(@NonNull JsonObject obj, @NonNull String key, @NonNull String what) throws AppException {
        JsonElement el = obj.get(key);
        if (el == null || el.isJsonNull()) return;
        if (!el.isJsonArray()) {
            throw new AppException(AppException.Code.PARSE,
                    what + ": field '" + key + "' must be an array");
        }
        for (JsonElement item : el.getAsJsonArray()) {
            if (item == null || item.isJsonNull() || !item.isJsonObject()) {
                throw new AppException(AppException.Code.PARSE,
                        what + ": field '" + key + "' must contain objects");
            }
        }
    }
}
