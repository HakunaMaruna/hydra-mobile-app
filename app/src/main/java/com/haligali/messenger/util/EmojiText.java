package com.haligali.messenger.util;

import androidx.annotation.Nullable;

/** Small helper that detects messages made only of emoji (Telegram large emoji). */
public final class EmojiText {
    private EmojiText() {}

    /**
     * Returns the number of emoji (1..3) when {@code text} contains only emoji
     * (with optional spaces, skin tones, variation selectors and ZWJ joins).
     * Returns 0 for any normal text.
     */
    public static int emojiOnlyCount(@Nullable String text) {
        if (text == null) return 0;
        String s = text.trim();
        if (s.isEmpty() || s.length() > 32) return 0;
        int count = 0;
        int i = 0;
        int len = s.length();
        while (i < len) {
            int cp = s.codePointAt(i);
            int step = Character.charCount(cp);
            if (cp == ' ' || cp == '\n' || cp == '\t') { i += step; continue; }
            if (cp == 0x200D || cp == 0xFE0F || cp == 0x20E3
                    || (cp >= 0x1F3FB && cp <= 0x1F3FF)) {
                i += step;
                continue;
            }
            if ((cp >= 0x1F000 && cp <= 0x1FAFF) || (cp >= 0x2600 && cp <= 0x27BF)
                    || cp == 0x2764 || cp == 0x2B50 || cp == 0x2B55
                    || cp == 0x2934 || cp == 0x2935
                    || cp == 0x25AA || cp == 0x25AB || cp == 0x25B6 || cp == 0x25C0
                    || cp == 0x25FB || cp == 0x25FC || cp == 0x25FD || cp == 0x25FE
                    || cp == 0x2122 || cp == 0x2139 || cp == 0x3030 || cp == 0x303D
                    || cp == 0x3297 || cp == 0x3299 || cp == 0x203C || cp == 0x2049
                    || cp == 0x00A9 || cp == 0x00AE) {
                count++;
                i += step;
                continue;
            }
            return 0;
        }
        return (count >= 1 && count <= 3) ? count : 0;
    }
}
