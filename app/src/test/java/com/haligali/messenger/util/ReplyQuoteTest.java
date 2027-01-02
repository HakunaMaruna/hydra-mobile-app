package com.haligali.messenger.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.haligali.messenger.model.Msg;

import org.junit.Test;

/** Pure JVM tests for the compact reply quote formatting rules. */
public class ReplyQuoteTest {

    private static Msg msg(String kind) {
        Msg m = new Msg();
        m.mediaKind = kind;
        return m;
    }

    @Test public void shouldClassifyMediaKindsForReplyQuotes() {
        assertEquals(ReplyQuote.Kind.IMAGE, ReplyQuote.kindOf(msg("image")));
        assertEquals(ReplyQuote.Kind.VIDEO, ReplyQuote.kindOf(msg("video")));
        assertEquals(ReplyQuote.Kind.VOICE, ReplyQuote.kindOf(msg("voice")));
        assertEquals(ReplyQuote.Kind.AUDIO, ReplyQuote.kindOf(msg("audio")));
        assertEquals(ReplyQuote.Kind.FILE, ReplyQuote.kindOf(msg("file")));
        assertEquals(ReplyQuote.Kind.TEXT, ReplyQuote.kindOf(msg(null)));
        assertEquals(ReplyQuote.Kind.TEXT, ReplyQuote.kindOf(null));
    }

    @Test public void shouldTreatStickerFileNameAsSticker() {
        Msg m = msg("image");
        m.fileName = "hgstk_abc.webp";
        assertEquals(ReplyQuote.Kind.STICKER, ReplyQuote.kindOf(m));
        assertTrue(ReplyQuote.hasSquare(ReplyQuote.kindOf(m)));
    }

    @Test public void shouldPreferDeletedForAllOverMediaKind() {
        Msg m = msg("image");
        m.mediaKind = "video";
        m.deletedForAll = true;
        assertEquals(ReplyQuote.Kind.DELETED, ReplyQuote.kindOf(m));
        assertFalse(ReplyQuote.hasSquare(ReplyQuote.kindOf(m)));
    }

    @Test public void shouldTreatLegacyImageUriAsImage() {
        Msg m = new Msg();
        m.imageUri = "content://photo/1";
        assertEquals(ReplyQuote.Kind.IMAGE, ReplyQuote.kindOf(m));
    }

    @Test public void shouldFormatDurations() {
        assertEquals("0:00", ReplyQuote.formatDuration(0));
        assertEquals("0:05", ReplyQuote.formatDuration(5000));
        assertEquals("1:05", ReplyQuote.formatDuration(65000));
        assertEquals("1:00:00", ReplyQuote.formatDuration(3600000));
        assertEquals("2:03:04", ReplyQuote.formatDuration(7384000));
        assertEquals("0:00", ReplyQuote.formatDuration(-100));
    }

    @Test public void shouldHidePreviewForMediaWithoutCaption() {
        assertNull(ReplyQuote.previewText(ReplyQuote.Kind.IMAGE, null, "a.jpg", "Фото", 0, "Удалено"));
        assertNull(ReplyQuote.previewText(ReplyQuote.Kind.VIDEO, "  ", "a.mp4", "Видео", 5000, "Удалено"));
    }

    @Test public void shouldKeepShortCaptionForMedia() {
        assertEquals("look", ReplyQuote.previewText(ReplyQuote.Kind.IMAGE, " look ", "a.jpg", "Фото", 0, "Удалено"));
    }

    @Test public void shouldShowDurationForVoiceAndAudio() {
        assertEquals("0:07", ReplyQuote.previewText(ReplyQuote.Kind.VOICE, null, null, "Голосовое", 7000, "Удалено"));
        assertEquals("1:05", ReplyQuote.previewText(ReplyQuote.Kind.AUDIO, "song", "song.mp3", "Аудио", 65000, "Удалено"));
        assertEquals("Голосовое", ReplyQuote.previewText(ReplyQuote.Kind.VOICE, null, null, "Голосовое", 0, "Удалено"));
    }

    @Test public void shouldUseFileNameForFileQuotes() {
        assertEquals("report.pdf", ReplyQuote.previewText(ReplyQuote.Kind.FILE, "caption", "report.pdf", "Файл", 0, "Удалено"));
        assertEquals("Файл", ReplyQuote.previewText(ReplyQuote.Kind.FILE, "caption", null, "Файл", 0, "Удалено"));
    }

    @Test public void shouldShowDeletedTextAndTextPreview() {
        assertEquals("Сообщение удалено",
                ReplyQuote.previewText(ReplyQuote.Kind.DELETED, "hidden", null, "Медиа", 0, "Сообщение удалено"));
        assertEquals("hello", ReplyQuote.previewText(ReplyQuote.Kind.TEXT, " hello ", null, "Медиа", 0, "Сообщение удалено"));
        assertNull(ReplyQuote.previewText(ReplyQuote.Kind.TEXT, "", null, "Медиа", 0, "Сообщение удалено"));
    }
}
