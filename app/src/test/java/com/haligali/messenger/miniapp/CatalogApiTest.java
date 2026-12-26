package com.haligali.messenger.miniapp;

import org.json.JSONObject;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class CatalogApiTest {

    @Test
    public void parsesCatalogPageWithStatsAndViewer() {
        String body = "{\"items\":[{\"id\":\"weather_app\",\"type\":\"miniapp\",\"title\":\"Погода\","
                + "\"subtitle\":\"Город и температура\",\"description\":\"Полное описание\","
                + "\"icon\":\"weather\",\"photo\":\"https://hydrachat.online/p.png\","
                + "\"url\":\"https://hydrachat.online/app\",\"owner\":\"hydra\","
                + "\"status\":\"published\",\"category\":\"utilities\","
                + "\"tags\":[\"погода\",\"город\",\"\"],\"badges\":[\"featured\",\"featured\"],"
                + "\"is_recommended\":true,\"is_featured\":true,"
                + "\"permissions\":[\"network\",\"vpn_status\"],"
                + "\"screenshots\":[\"https://hydrachat.online/s1.png\",\"https://hydrachat.online/s2.png\"],"
                + "\"stats\":{\"installs_count\":981,\"users_count\":781,\"rating_avg\":4.28,"
                + "\"rating_count\":66,\"comments_count\":11},"
                + "\"viewer\":{\"installed\":true,\"my_rating\":5,\"can_install\":false}}],"
                + "\"total\":3,\"limit\":20,\"offset\":0}";

        CatalogApi.CatalogPage page = CatalogApi.parsePage(body);
        assertNotNull(page);
        assertEquals(3, page.total);
        assertEquals(1, page.items.size());
        CatalogApi.CatalogItem it = page.items.get(0);
        assertEquals("weather_app", it.id);
        assertEquals("Погода", it.title);
        assertEquals("Полное описание", it.description);
        assertEquals("utilities", it.category);
        assertEquals(2, it.tags.size());
        assertEquals(1, it.badges.size());
        assertEquals(2, it.screenshots.size());
        assertEquals(2, it.permissions.size());
        assertTrue(it.permissions.contains("vpn_status"));
        assertEquals(981, it.installsCount);
        assertEquals(781, it.usersCount);
        assertEquals(4.28, it.ratingAvg, 0.0001);
        assertEquals(66, it.ratingCount);
        assertEquals(11, it.commentsCount);
        assertTrue(it.installed);
        assertEquals(5, it.myRating);
        assertFalse(it.canInstall);
        assertTrue(it.isRecommended);
    }

    @Test
    public void parsesBotItemsWithTypeBot() {
        String body = "{\"items\":[{\"id\":\"echo_bot\",\"type\":\"bot\",\"title\":\"Эхо\","
                + "\"description\":\"Повторяет сообщения\",\"owner\":\"alice@localhost\","
                + "\"badges\":[\"featured\"],\"is_featured\":true,"
                + "\"viewer\":{\"installed\":true,\"my_rating\":4}}],\"total\":1}";
        CatalogApi.CatalogPage page = CatalogApi.parsePage(body);
        assertNotNull(page);
        CatalogApi.CatalogItem it = page.items.get(0);
        assertEquals("echo_bot", it.id);
        assertEquals("bot", it.type);
        assertEquals("Эхо", it.title);
        assertEquals("alice@localhost", it.owner);
        assertTrue(it.isFeatured);
        assertTrue(it.installed);
        assertEquals(4, it.myRating);
    }

    @Test
    public void missingStatsAndNullsDoNotCrash() {
        String body = "{\"items\":[{\"id\":\"Xytor_VPS\",\"title\":\"VPS\","
                + "\"stats\":{\"rating_avg\":null},\"viewer\":{\"my_rating\":null}}],\"total\":1}";
        CatalogApi.CatalogPage page = CatalogApi.parsePage(body);
        assertNotNull(page);
        CatalogApi.CatalogItem it = page.items.get(0);
        assertEquals("xytor_vps", it.id);
        assertEquals(-1.0, it.ratingAvg, 0.0001);
        assertEquals(0, it.myRating);
        assertEquals(0, it.installsCount);
        assertFalse(it.installed);
        assertEquals(1, page.total);
    }

    @Test
    public void invalidPageReturnsNull() {
        assertNull(CatalogApi.parsePage("not json"));
        assertNull(CatalogApi.parsePage("{\"total\":1}"));
    }

    @Test
    public void parsesDetailWithCommentsAndDistribution() {
        String body = "{\"item\":{\"id\":\"weather_app\",\"title\":\"Погода\","
                + "\"stats\":{\"rating_avg\":4.3,\"rating_count\":66}},"
                + "\"screenshots\":[\"s1.png\",\"s2.png\",\"s3.png\"],"
                + "\"comments\":[{\"id\":\"c1\",\"user_name\":\"alice\",\"text\":\"Класс\","
                + "\"rating\":5,\"created_at\":\"2026-12-23T09:00:00Z\"},"
                + "{\"id\":\"c2\",\"user_name\":\"bob\",\"text\":\"\",\"rating\":4}],"
                + "\"comments_total\":4,\"rating_distribution\":{\"4\":1,\"5\":3}}";

        CatalogApi.CatalogDetail detail = CatalogApi.parseDetail(body);
        assertNotNull(detail);
        assertEquals("weather_app", detail.item.id);
        assertEquals(3, detail.screenshots.size());
        assertEquals(1, detail.comments.size());
        assertEquals("alice", detail.comments.get(0).userName);
        assertEquals(5, detail.comments.get(0).rating);
        assertEquals(4, detail.commentsTotal);
        assertEquals(Integer.valueOf(3), detail.ratingDistribution.get(5));
        assertEquals(Integer.valueOf(1), detail.ratingDistribution.get(4));
    }

    @Test
    public void parsesCommentsList() {
        String body = "{\"comments\":[{\"text\":\"Отлично\",\"rating\":5},"
                + "{\"text\":\"   \"}],\"total\":2}";
        List<CatalogApi.CatalogComment> list = CatalogApi.parseComments(body);
        assertEquals(1, list.size());
        assertEquals("Отлично", list.get(0).text);
        assertTrue(CatalogApi.parseComments("bad").isEmpty());
    }

    @Test
    public void queryParamEncodesSpacesAndCyrillic() throws Exception {
        assertEquals("a+b", CatalogApi.queryParam("a b"));
        assertTrue(CatalogApi.queryParam("погода").contains("%D0"));
        JSONObject o = new JSONObject();
        o.put("x", 1);
        assertEquals(1, o.optInt("x"));
    }
}
