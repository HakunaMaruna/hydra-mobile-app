package com.haligali.messenger.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.haligali.messenger.model.Msg;

import org.json.JSONObject;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Album descriptor limits and parsing (up to five photos, aligned comments). */
public class AlbumBodyTest {

    private static MediaStore.UploadResult up(String url) {
        return new MediaStore.UploadResult(url, "key-" + url);
    }

    @Test public void buildAlbumBodyCapsAtFivePhotos() throws Exception {
        List<MediaStore.UploadResult> ups = new ArrayList<>();
        List<String> mimes = new ArrayList<>();
        List<String> names = new ArrayList<>();
        for (int i = 0; i < 7; i++) {
            ups.add(up("u" + i));
            mimes.add("image/jpeg");
            names.add("p" + i + ".jpg");
        }
        String body = MediaStore.buildAlbumBody(ups, mimes, names, "caption", true,
                "reply-id", "reply preview");
        assertNotNull(body);
        assertTrue(body.startsWith("HGMEDIA1:"));
        JSONObject o = new JSONObject(body.substring("HGMEDIA1:".length()));
        assertEquals(5, o.getJSONArray("items").length());
        assertEquals("u0", o.getString("url"));
        assertEquals("key-u0", o.getString("key"));
        assertEquals("caption", o.getString("caption"));
        assertTrue(o.getBoolean("orig"));
        assertEquals("reply-id", o.getString("reply"));
    }

    @Test public void applyMediaBodyRestoresAlbumAndCaption() {
        List<MediaStore.UploadResult> ups = Arrays.asList(up("a"), up("b"), up("c"));
        List<String> mimes = Arrays.asList("image/jpeg", "image/jpeg", "image/jpeg");
        List<String> names = Arrays.asList("a.jpg", "b.jpg", "c.jpg");
        String body = MediaStore.buildAlbumBody(ups, mimes, names, "hi there", false);
        Msg m = new Msg();
        MediaStore.applyMediaBody(m, body);
        assertEquals(Arrays.asList("a", "b", "c"), m.albumMediaUrls);
        assertEquals(Arrays.asList("key-a", "key-b", "key-c"), m.albumMediaKeys);
        assertEquals("a", m.mediaUrl);
        assertEquals("key-a", m.mediaKey);
        assertEquals("hi there", m.text);
        assertEquals(MediaStore.KIND_IMAGE, m.mediaKind);
        assertFalse(m.original);
    }

    @Test public void missingKeyKeepsKeyListAligned() {
        String raw = "HGMEDIA1:{\"kind\":\"image\",\"items\":["
                + "{\"url\":\"one\",\"key\":\"k1\"},{\"url\":\"two\"}],\"url\":\"one\",\"key\":\"k1\"}";
        Msg m = new Msg();
        MediaStore.applyMediaBody(m, raw);
        assertEquals(Arrays.asList("one", "two"), m.albumMediaUrls);
        assertEquals(2, m.albumMediaKeys.size());
        assertEquals("k1", m.albumMediaKeys.get(0));
        assertEquals("", m.albumMediaKeys.get(1));
    }

    @Test public void singleItemStaysRegularPhoto() {
        String raw = "HGMEDIA1:{\"kind\":\"image\",\"items\":[{\"url\":\"only\",\"key\":\"k\"}],\"url\":\"only\",\"key\":\"k\"}";
        Msg m = new Msg();
        MediaStore.applyMediaBody(m, raw);
        assertNull(m.albumMediaUrls);
        assertEquals("only", m.mediaUrl);
        assertEquals("k", m.mediaKey);
    }

    @Test public void noCaptionAlbumKeepsEmptyText() {
        List<MediaStore.UploadResult> ups = Arrays.asList(up("x"), up("y"));
        String body = MediaStore.buildAlbumBody(ups, null, null, "", false);
        Msg m = new Msg();
        MediaStore.applyMediaBody(m, body);
        assertEquals("", m.text);
        assertEquals(2, m.albumMediaUrls.size());
    }
}
