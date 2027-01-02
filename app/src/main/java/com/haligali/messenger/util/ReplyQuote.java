package com.haligali.messenger.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.haligali.messenger.model.Msg;

import java.util.Locale;

/**
 * Pure formatting rules for a compact Telegram-style reply quote.
 *
 * <p>Kept free of Android resources so the media-kind and preview decisions
 * can be unit tested on the JVM. The adapter supplies localized labels.</p>
 */
public final class ReplyQuote {

    public enum Kind { TEXT, DELETED, IMAGE, VIDEO, STICKER, VOICE, AUDIO, FILE }

    private ReplyQuote() {}

    @NonNull
    public static Kind kindOf(@Nullable Msg m) {
        if (m == null) return Kind.TEXT;
        if (m.deletedForAll) return Kind.DELETED;
        String kind = m.mediaKind;
        if ("image".equals(kind)) {
            return isStickerName(m.fileName) ? Kind.STICKER : Kind.IMAGE;
        }
        if ("video".equals(kind)) return Kind.VIDEO;
        if ("voice".equals(kind)) return Kind.VOICE;
        if ("audio".equals(kind)) return Kind.AUDIO;
        if ("file".equals(kind)) return Kind.FILE;
        if (m.imageUri != null && !m.imageUri.isEmpty()) return Kind.IMAGE;
        return Kind.TEXT;
    }

    /** Media kinds that render a square preview tile instead of a text-only card. */
    public static boolean hasSquare(@NonNull Kind kind) {
        switch (kind) {
            case IMAGE:
            case VIDEO:
            case STICKER:
            case VOICE:
            case AUDIO:
            case FILE:
                return true;
            default:
                return false;
        }
    }

    public static boolean isStickerName(@Nullable String fileName) {
        return fileName != null && fileName.startsWith("hgstk_");
    }

    @NonNull
    public static String formatDuration(long durationMs) {
        long totalSec = Math.max(0L, durationMs) / 1000L;
        long h = totalSec / 3600L;
        long m = (totalSec % 3600L) / 60L;
        long s = totalSec % 60L;
        if (h > 0) return String.format(Locale.US, "%d:%02d:%02d", h, m, s);
        return String.format(Locale.US, "%d:%02d", m, s);
    }

    /**
     * Single-line quote text (the TextView ellipsizes it to two lines).
     * Returns {@code null} when a media quote has no caption, so only the
     * author and the square thumbnail are shown.
     */
    @Nullable
    public static String previewText(@NonNull Kind kind, @Nullable String caption,
                                     @Nullable String fileName, @Nullable String label,
                                     long durationMs, @Nullable String deletedText) {
        String cap = clean(caption);
        switch (kind) {
            case DELETED:
                return deletedText;
            case VOICE:
            case AUDIO:
                return durationMs > 0 ? formatDuration(durationMs) : label;
            case FILE: {
                String name = clean(fileName);
                return name != null ? name : label;
            }
            case IMAGE:
            case VIDEO:
            case STICKER:
                return cap;
            case TEXT:
            default:
                return cap;
        }
    }

    @Nullable
    private static String clean(@Nullable String s) {
        if (s == null) return null;
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }
}
