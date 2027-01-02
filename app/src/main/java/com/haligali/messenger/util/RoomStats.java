package com.haligali.messenger.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.haligali.messenger.model.Msg;

import java.util.List;

/**
 * Local channel/group statistics computed from already loaded messages.
 * <p>
 * The app has no server-side analytics endpoint, so the numbers reflect the
 * posts, views, reactions and comments visible in this client's history.
 * Kept Android-free so the aggregation rules are unit-testable.
 */
public final class RoomStats {
    public final int posts;
    public final int views;
    public final int avgViews;
    public final int reactions;
    public final int comments;
    public final int media;
    public final long lastPostAt;
    /** Posts per day for the last 7 days, index 6 is today. */
    public final int[] weekPosts;

    private RoomStats(int posts, int views, int reactions, int comments, int media,
                      long lastPostAt, int[] weekPosts) {
        this.posts = posts;
        this.views = views;
        this.avgViews = posts > 0 ? views / posts : 0;
        this.reactions = reactions;
        this.comments = comments;
        this.media = media;
        this.lastPostAt = lastPostAt;
        this.weekPosts = weekPosts;
    }

    /**
     * @param messages live posts of the room (deleted ones are ignored here)
     * @param views    view count for each message, same order
     * @param comments comment count for each message, same order
     * @param now      current wall clock, used for the 7-day window
     */
    @NonNull public static RoomStats compute(@Nullable List<Msg> messages,
                                             @Nullable List<Integer> views,
                                             @Nullable List<Integer> comments,
                                             long now) {
        int posts = 0, totalViews = 0, reactions = 0, totalComments = 0, media = 0;
        long lastPostAt = 0L;
        int[] week = new int[7];
        long dayMs = 24L * 60L * 60L * 1000L;
        long todayStart = now - Math.floorMod(now, dayMs);
        if (messages != null) {
            for (int i = 0; i < messages.size(); i++) {
                Msg m = messages.get(i);
                if (m == null || m.deletedForAll) continue;
                posts++;
                totalViews += Math.max(0, at(views, i));
                reactions += parseReactionCount(m.reactionUsers);
                totalComments += Math.max(0, at(comments, i));
                if (m.hasMedia() || (m.albumMediaUrls != null && !m.albumMediaUrls.isEmpty())) media++;
                if (m.timestamp > lastPostAt) lastPostAt = m.timestamp;
                if (m.timestamp > 0L && m.timestamp < todayStart + dayMs) {
                    long day = Math.floorDiv(m.timestamp - todayStart, dayMs);
                    // day is <= 0 for today and -6..0 for the visible week.
                    int index = (int) (6 + day);
                    if (index >= 0 && index < 7) week[index]++;
                }
            }
        }
        return new RoomStats(posts, totalViews, reactions, totalComments, media, lastPostAt, week);
    }

    private static int at(@Nullable List<Integer> list, int index) {
        if (list == null || index < 0 || index >= list.size()) return 0;
        Integer v = list.get(index);
        return v == null ? 0 : v;
    }

    /**
     * Count reactions stored as "sender\u0001emoji;sender\u0001emoji".
     * A plain liked flag is not persisted in reactionUsers, so it is not counted.
     */
    public static int parseReactionCount(@Nullable String reactionUsers) {
        if (reactionUsers == null || reactionUsers.isEmpty()) return 0;
        int count = 0;
        int start = 0;
        while (start <= reactionUsers.length()) {
            int end = reactionUsers.indexOf(';', start);
            if (end < 0) end = reactionUsers.length();
            if (end > start) count++;
            start = end + 1;
        }
        return count;
    }
}
