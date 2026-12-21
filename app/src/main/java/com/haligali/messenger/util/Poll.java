package com.haligali.messenger.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * Poll carried inside one plain message body:
 *
 * <pre>HGPOLL1
 * {"q":"Question","o":["A","B"],"m":0}</pre>
 *
 * Same idea as {@link Article}: no schema change and no new stanza type.
 */
public final class Poll {

    public static final String MARK = "HGPOLL1\n";
    public static final int MAX_OPTIONS = 10;

    public static final class Data {
        public final String question;
        public final List<String> options;
        public final boolean multi;

        Data(String question, List<String> options, boolean multi) {
            this.question = question;
            this.options = options;
            this.multi = multi;
        }
    }

    private Poll() {}

    @NonNull public static String build(@Nullable String question, @Nullable List<String> options, boolean multi) {
        String q = question == null ? "" : question.replace('\n', ' ').replace('\r', ' ').trim();
        JSONArray arr = new JSONArray();
        if (options != null) {
            for (String o : options) {
                if (o == null) continue;
                String t = o.replace('\n', ' ').replace('\r', ' ').trim();
                if (!t.isEmpty() && arr.length() < MAX_OPTIONS) arr.put(t);
            }
        }
        JSONObject o = new JSONObject();
        try {
            o.put("q", q);
            o.put("o", arr);
            o.put("m", multi ? 1 : 0);
        } catch (Throwable ignored) {}
        return MARK + o.toString();
    }

    public static boolean isPoll(@Nullable String text) {
        return text != null && text.startsWith(MARK);
    }

    @Nullable public static Data parse(@NonNull String text) {
        if (!isPoll(text)) return null;
        try {
            JSONObject o = new JSONObject(text.substring(MARK.length()).trim());
            String q = o.optString("q", "").trim();
            JSONArray arr = o.optJSONArray("o");
            if (q.isEmpty() || arr == null) return null;
            List<String> opts = new ArrayList<>();
            for (int i = 0; i < arr.length() && opts.size() < MAX_OPTIONS; i++) {
                String v = arr.optString(i, "").trim();
                if (!v.isEmpty()) opts.add(v);
            }
            if (opts.size() < 2) return null;
            return new Data(q, opts, o.optInt("m", 0) == 1);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Question for previews, or the original text when it is not a poll. */
    @NonNull public static String preview(@NonNull String text) {
        Data d = parse(text);
        return d != null ? d.question : text;
    }
}
