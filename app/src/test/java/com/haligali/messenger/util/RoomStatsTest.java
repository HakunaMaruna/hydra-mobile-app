package com.haligali.messenger.util;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

import com.haligali.messenger.model.Msg;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public class RoomStatsTest {

    private static Msg msg(long ts, String reactionUsers) {
        Msg m = new Msg("room@conference.hydra", true, "text", false);
        m.id = "m" + ts;
        m.timestamp = ts;
        m.reactionUsers = reactionUsers;
        return m;
    }

    @Test public void countsPostsViewsReactionsCommentsAndMedia() {
        long day = 24L * 60L * 60L * 1000L;
        long now = 1_000L * day + 12L * 60L * 60L * 1000L; // local-day independent bucket math
        Msg a = msg(now, "u1\u0001👍;u2\u0001👍");
        a.mediaKind = "image";
        Msg b = msg(now - 2 * day - 60_000L, null);
        Msg deleted = msg(now, "u1\u0001👍");
        deleted.deletedForAll = true;

        List<Msg> messages = Arrays.asList(a, b, deleted, null);
        List<Integer> views = Arrays.asList(10, 20, 99);
        List<Integer> comments = Arrays.asList(3, 0, 5);

        RoomStats s = RoomStats.compute(messages, views, comments, now);
        assertEquals(2, s.posts);
        assertEquals(30, s.views);
        assertEquals(15, s.avgViews);
        assertEquals(2, s.reactions);
        assertEquals(3, s.comments);
        assertEquals(1, s.media);
        assertEquals(now, s.lastPostAt);
        int[] expected = new int[7];
        expected[6] = 1; // today
        expected[4] = 1; // two days ago
        assertArrayEquals(expected, s.weekPosts);
    }

    @Test public void emptyRoomHasZeros() {
        RoomStats s = RoomStats.compute(null, null, null, System.currentTimeMillis());
        assertEquals(0, s.posts);
        assertEquals(0, s.avgViews);
        assertEquals(0, s.reactions);
        assertEquals(0, s.comments);
        assertEquals(0, s.media);
        assertEquals(0L, s.lastPostAt);
        assertArrayEquals(new int[7], s.weekPosts);
    }

    @Test public void oldPostsDoNotEnterWeekWindow() {
        long day = 24L * 60L * 60L * 1000L;
        long now = 100L * day;
        RoomStats s = RoomStats.compute(Arrays.asList(msg(now - 8 * day, null)), null, null, now);
        assertEquals(1, s.posts);
        for (int v : s.weekPosts) assertEquals(0, v);
    }

    @Test public void parsesReactionCountAndIgnoresEmptySegments() {
        assertEquals(0, RoomStats.parseReactionCount(null));
        assertEquals(0, RoomStats.parseReactionCount(""));
        assertEquals(0, RoomStats.parseReactionCount(";;"));
        assertEquals(1, RoomStats.parseReactionCount("u1\u0001❤"));
        assertEquals(3, RoomStats.parseReactionCount("u1\u0001❤;u2\u0001🔥;u3\u0001👍"));
        assertEquals(2, RoomStats.parseReactionCount("u1\u0001❤;;u2\u0001🔥"));
    }

    @Test public void albumCountsAsMedia() {
        Msg m = msg(1000L, null);
        m.albumMediaUrls = new ArrayList<>(Arrays.asList("a", "b"));
        RoomStats s = RoomStats.compute(Arrays.asList(m), Arrays.asList(0), Arrays.asList(0), 1000L);
        assertEquals(1, s.media);
    }
}
