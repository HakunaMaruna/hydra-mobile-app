package com.haligali.messenger.ui;

import com.haligali.messenger.miniapp.CatalogApi;

import org.json.JSONObject;
import org.junit.Test;

import java.util.Arrays;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class BotsCatalogMappingTest {

    @Test
    public void mapsServerCatalogItemToBotEntry() throws Exception {
        JSONObject o = new JSONObject();
        o.put("id", "weather_app");
        o.put("type", "miniapp");
        o.put("title", "Погода");
        o.put("subtitle", "Город и температура");
        o.put("description", "Полное описание возможностей");
        o.put("owner", "hydra");
        o.put("category", "utilities");
        o.put("created_at", "2026-12-01T12:00:00Z");
        o.put("photo", "https://hydrachat.online/p.png");
        o.put("url", "https://hydrachat.online/miniapps/weather/index.html");
        o.put("badges", new org.json.JSONArray(Arrays.asList("featured")));
        o.put("is_featured", true);
        o.put("tags", new org.json.JSONArray(Arrays.asList("погода", "прогноз")));
        o.put("screenshots", new org.json.JSONArray(Arrays.asList("s1.png", "s2.png", "s3.png")));
        JSONObject stats = new JSONObject();
        stats.put("installs_count", 981);
        stats.put("users_count", 781);
        stats.put("rating_avg", 4.28);
        stats.put("rating_count", 66);
        stats.put("comments_count", 11);
        o.put("stats", stats);
        JSONObject viewer = new JSONObject();
        viewer.put("installed", true);
        viewer.put("my_rating", 4);
        o.put("viewer", viewer);

        CatalogApi.CatalogItem it = CatalogApi.parseItem(o);
        BotsActivity.BotEntry e = BotsActivity.fromCatalogItem(it);
        assertEquals("weather_app", e.name);
        assertEquals("miniapp", e.type);
        assertEquals("Погода", e.displayName);
        assertEquals("Полное описание возможностей", e.description);
        assertEquals("https://hydrachat.online/p.png", e.photoUrl);
        assertEquals("https://hydrachat.online/miniapps/weather/index.html", e.url);
        assertEquals("utilities", e.category);
        assertEquals("2026-12-01T12:00:00Z", e.created);
        assertEquals(2, e.tags.size());
        assertEquals(3, e.screenshots.size());
        assertTrue(e.featured);
        assertTrue(e.installed);
        assertEquals(981, e.installsCount);
        assertEquals(66, e.ratingCount);
        assertEquals(4.28, e.ratingAvg, 0.0001);
        assertEquals(11, e.commentsCount);
        assertEquals(4.0, e.myRating, 0.0001);
    }

    @Test
    public void mapsServerBotItemWithTypeBotAndSystemFlag() throws Exception {
        JSONObject o = new JSONObject();
        o.put("id", "botfather_bot");
        o.put("type", "bot");
        o.put("title", "BotFather");
        o.put("description", "Создаёт ботов Hydra");
        o.put("owner", "system");
        o.put("photo", "https://hydrachat.online/api/public/bots/botfather_bot/avatar");
        o.put("badges", new org.json.JSONArray(Arrays.asList("featured")));
        o.put("is_featured", true);
        JSONObject viewer = new JSONObject();
        viewer.put("installed", true);
        viewer.put("my_rating", 5);
        o.put("viewer", viewer);

        CatalogApi.CatalogItem it = CatalogApi.parseItem(o);
        BotsActivity.BotEntry e = BotsActivity.fromCatalogItem(it);
        assertEquals("botfather_bot", e.name);
        assertEquals("bot", e.type);
        assertEquals("botfather_bot@localhost", e.jid);
        assertEquals("BotFather", e.displayName);
        assertEquals("Создаёт ботов Hydra", e.description);
        assertEquals("system", e.owner);
        assertTrue(e.system);
        assertTrue(e.featured);
        assertTrue(e.installed);
        assertEquals(5.0, e.myRating, 0.0001);
        assertEquals("https://hydrachat.online/api/public/bots/botfather_bot/avatar", e.photoUrl);
    }
}
