package com.haligali.messenger.util;

import android.content.Context;
import android.text.format.Formatter;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.haligali.messenger.model.Msg;

import java.net.URI;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Pure helpers for the group/channel shared-media sections.
 * Kept free of Android UI types so filtering and formatting stay unit-testable.
 */
public final class SharedMediaUtils {
    public static final String TAB_MEDIA = "media";
    public static final String TAB_FILES = "files";
    public static final String TAB_LINKS = "links";
    public static final String TAB_MUSIC = "music";
    public static final String TAB_VOICE = "voice";
    public static final String TAB_GIF = "gif";

    private SharedMediaUtils() {}

    public static boolean isGif(@Nullable Msg m) {
        if (m == null) return false;
        String mime = m.mime == null ? "" : m.mime.toLowerCase(Locale.ROOT);
        String name = m.fileName == null ? "" : m.fileName.toLowerCase(Locale.ROOT);
        return mime.contains("gif") || name.endsWith(".gif");
    }

    /** True when the message is a photo/video entry or an image album. */
    public static boolean isMedia(@Nullable Msg m) {
        if (m == null || isGif(m)) return false;
        if (m.albumMediaUrls != null && !m.albumMediaUrls.isEmpty()) return true;
        String kind = m.mediaKind == null ? "" : m.mediaKind;
        return "image".equals(kind) || "video".equals(kind);
    }

    /** Newest-first filtering for one shared-media tab. */
    @NonNull
    public static List<Msg> filterForTab(@Nullable List<Msg> messages, @Nullable String key) {
        List<Msg> out = new ArrayList<>();
        if (messages == null || key == null) return out;
        for (int i = messages.size() - 1; i >= 0; i--) {
            Msg m = messages.get(i);
            if (m == null || m.deletedForAll) continue;
            String kind = m.mediaKind == null ? "" : m.mediaKind;
            boolean match;
            switch (key) {
                case TAB_MEDIA:
                    match = isMedia(m);
                    break;
                case TAB_GIF:
                    match = isGif(m);
                    break;
                case TAB_FILES:
                    match = "file".equals(kind);
                    break;
                case TAB_MUSIC:
                    match = "audio".equals(kind);
                    break;
                case TAB_VOICE:
                    match = "voice".equals(kind);
                    break;
                case TAB_LINKS:
                    match = LinkPreviewFetcher.firstLink(m.text) != null;
                    break;
                default:
                    match = false;
            }
            if (match) out.add(m);
        }
        return out;
    }

    /** "m:ss" or "h:mm:ss"; empty for unknown durations. */
    @NonNull
    public static String formatDuration(long ms) {
        if (ms <= 0) return "";
        long totalSec = ms / 1000;
        long h = totalSec / 3600;
        long m = (totalSec % 3600) / 60;
        long s = totalSec % 60;
        if (h > 0) return String.format(Locale.ROOT, "%d:%02d:%02d", h, m, s);
        return String.format(Locale.ROOT, "%d:%02d", m, s);
    }

    /** Lower-case extension without the dot, or "" when absent. */
    @NonNull
    public static String fileExtension(@Nullable String name) {
        if (name == null) return "";
        String trimmed = name.trim();
        int slash = Math.max(trimmed.lastIndexOf('/'), trimmed.lastIndexOf('\\'));
        int dot = trimmed.lastIndexOf('.');
        if (dot <= slash + 0 || dot >= trimmed.length() - 1) return "";
        return trimmed.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    @NonNull
    public static String stripExtension(@Nullable String name) {
        if (name == null) return "";
        String trimmed = name.trim();
        int dot = trimmed.lastIndexOf('.');
        int slash = Math.max(trimmed.lastIndexOf('/'), trimmed.lastIndexOf('\\'));
        if (dot > slash) return trimmed.substring(0, dot);
        return trimmed;
    }

    /** Host name without a leading "www."; falls back to the cleaned URL. */
    @NonNull
    public static String domainFromUrl(@Nullable String url) {
        if (url == null) return "";
        String value = url.trim();
        if (value.isEmpty()) return "";
        try {
            URI uri = new URI(value);
            String host = uri.getHost();
            if (host != null && !host.isEmpty()) return stripWww(host);
        } catch (Throwable ignored) {}
        String rest = value.replaceFirst("^[a-zA-Z][a-zA-Z0-9+.-]*://", "");
        int slash = rest.indexOf('/');
        if (slash >= 0) rest = rest.substring(0, slash);
        int query = rest.indexOf('?');
        if (query >= 0) rest = rest.substring(0, query);
        return stripWww(rest);
    }

    private static String stripWww(String host) {
        return host.startsWith("www.") ? host.substring(4) : host;
    }

    @NonNull
    public static String formatSize(@NonNull Context ctx, long bytes) {
        if (bytes <= 0) return "";
        try {
            return Formatter.formatShortFileSize(ctx, bytes);
        } catch (Throwable ignored) {
            return "";
        }
    }

    @NonNull
    public static String formatDate(long timestamp) {
        if (timestamp <= 0) return "";
        return new SimpleDateFormat("d MMM, HH:mm", Locale.getDefault()).format(new Date(timestamp));
    }

    @NonNull
    public static String formatDateShort(long timestamp) {
        if (timestamp <= 0) return "";
        return new SimpleDateFormat("d MMM", Locale.getDefault()).format(new Date(timestamp));
    }
}
