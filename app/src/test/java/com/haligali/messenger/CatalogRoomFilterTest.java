package com.haligali.messenger;

import com.haligali.messenger.model.Channel;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** Catalog must contain channels/groups, never a channel's comment thread. */
public class CatalogRoomFilterTest {

    private static Channel room(String jid) {
        Channel ch = new Channel();
        ch.jid = jid;
        return ch;
    }

    @Test public void catalogHidesCommentThreadsButKeepsChannelsAndGroups() {
        Channel news = room("news@conference.localhost");
        Channel newsComments = room("news_comments@conference.localhost");
        Channel newsCommentsFullJid = room("news_comments@conference.localhost/alice");
        Channel other = room("other@conference.localhost");
        Channel notComment = room("notcomments@conference.localhost");

        List<Channel> filtered = XmppManager.filterCatalogRooms(new ArrayList<>(Arrays.asList(
                news, newsComments, newsCommentsFullJid, other, notComment, null)));

        assertEquals(3, filtered.size());
        assertTrue(filtered.contains(news));
        assertTrue(filtered.contains(other));
        assertTrue(filtered.contains(notComment));
        assertFalse(filtered.contains(newsComments));
        assertFalse(filtered.contains(newsCommentsFullJid));
    }

    @Test public void emptyInputYieldsEmptyCatalog() {
        assertTrue(XmppManager.filterCatalogRooms(new ArrayList<Channel>()).isEmpty());
    }
}