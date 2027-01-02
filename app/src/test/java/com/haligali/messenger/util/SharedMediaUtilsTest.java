package com.haligali.messenger.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.haligali.messenger.model.Msg;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

public class SharedMediaUtilsTest {
    private static Msg msg(String id, String kind) {
        Msg m = new Msg();
        m.id = id;
        m.mediaKind = kind;
        return m;
    }

    @Test public void filterMediaExcludesGifsAndIncludesAlbums() {
        Msg photo = msg("1", "image");
        Msg gif = msg("2", "image");
        gif.mime = "image/gif";
        Msg video = msg("3", "video");
        Msg album = msg("4", "image");
        album.albumMediaUrls = Arrays.asList("https://a/1", "https://a/2");
        Msg file = msg("5", "file");

        List<Msg> out = SharedMediaUtils.filterForTab(
                Arrays.asList(photo, gif, video, album, file), SharedMediaUtils.TAB_MEDIA);
        // newest first
        assertEquals(3, out.size());
        assertEquals("4", out.get(0).id);
        assertEquals("3", out.get(1).id);
        assertEquals("1", out.get(2).id);
    }

    @Test public void filterGifFindsByMimeOrName() {
        Msg byMime = msg("1", "image");
        byMime.mime = "image/gif";
        Msg byName = msg("2", "image");
        byName.fileName = "cat.GIF";
        Msg photo = msg("3", "image");

        List<Msg> out = SharedMediaUtils.filterForTab(
                Arrays.asList(byMime, byName, photo), SharedMediaUtils.TAB_GIF);
        assertEquals(2, out.size());
    }

    @Test public void filterLinksUsesFirstLinkIncludingSchemeLess() {
        Msg schemeLess = msg("1", "file");
        schemeLess.text = "look at example.com/page";
        Msg explicit = msg("2", null);
        explicit.text = "https://hydra.example/x";
        Msg plain = msg("3", null);
        plain.text = "just text";

        List<Msg> out = SharedMediaUtils.filterForTab(
                Arrays.asList(schemeLess, explicit, plain), SharedMediaUtils.TAB_LINKS);
        assertEquals(2, out.size());
        assertEquals("2", out.get(0).id);
        assertEquals("1", out.get(1).id);
    }

    @Test public void filterSkipsDeletedMessages() {
        Msg deleted = msg("1", "file");
        deleted.deletedForAll = true;
        Msg ok = msg("2", "file");
        List<Msg> out = SharedMediaUtils.filterForTab(
                Arrays.asList(deleted, ok), SharedMediaUtils.TAB_FILES);
        assertEquals(1, out.size());
        assertEquals("2", out.get(0).id);
    }

    @Test public void filterEmptyInputIsSafe() {
        assertTrue(SharedMediaUtils.filterForTab(null, SharedMediaUtils.TAB_MEDIA).isEmpty());
        assertTrue(SharedMediaUtils.filterForTab(Collections.emptyList(), "unknown").isEmpty());
    }

    @Test public void formatDurationHandlesMinutesAndHours() {
        assertEquals("", SharedMediaUtils.formatDuration(0));
        assertEquals("", SharedMediaUtils.formatDuration(-5));
        assertEquals("0:05", SharedMediaUtils.formatDuration(5_000));
        assertEquals("2:03", SharedMediaUtils.formatDuration(123_000));
        assertEquals("1:01:01", SharedMediaUtils.formatDuration(3_661_000));
    }

    @Test public void extensionAndStripExtension() {
        assertEquals("pdf", SharedMediaUtils.fileExtension("Report.PDF"));
        assertEquals("", SharedMediaUtils.fileExtension("README"));
        assertEquals("", SharedMediaUtils.fileExtension("folder/file."));
        assertEquals("Report", SharedMediaUtils.stripExtension("Report.PDF"));
        assertEquals("noext", SharedMediaUtils.stripExtension("noext"));
        assertEquals("", SharedMediaUtils.stripExtension(null));
    }

    @Test public void domainFromUrlStripsSchemeWwwAndPath() {
        assertEquals("example.com", SharedMediaUtils.domainFromUrl("https://www.example.com/a/b?q=1"));
        assertEquals("example.com", SharedMediaUtils.domainFromUrl("example.com/page"));
        assertEquals("", SharedMediaUtils.domainFromUrl(null));
    }

    @Test public void isGifAndIsMedia() {
        Msg gif = msg("1", "image");
        gif.fileName = "x.gif";
        assertTrue(SharedMediaUtils.isGif(gif));
        assertFalse(SharedMediaUtils.isMedia(gif));
        Msg album = msg("2", "image");
        album.albumMediaUrls = Collections.singletonList("https://a/1");
        assertTrue(SharedMediaUtils.isMedia(album));
    }
}
