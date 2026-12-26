package com.haligali.messenger;

import com.haligali.messenger.miniapp.MiniAppCatalog;
import com.haligali.messenger.miniapp.MiniAppManifest;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class MiniAppCatalogTest {
    @Test
    public void parsesApiPageAndPermissions() {
        String json = "{\"items\":["
                + "{\"id\":\"weather_app\",\"type\":\"miniapp\",\"title\":\"Погода\",\"permissions\":[\"network\"],\"is_featured\":true},"
                + "{\"id\":\"notes_app\",\"type\":\"miniapp\",\"title\":\"Заметки\"},"
                + "{\"id\":\"vpn_widget\",\"type\":\"widget\",\"title\":\"VPN\",\"url\":\"https://hydrachat.online/widgets/vpn/index.html\"}"
                + "]}";
        List<MiniAppManifest> apps = MiniAppCatalog.INSTANCE.parse(json);
        // Виджеты — отдельная сущность и в список мини-приложений не попадают.
        assertEquals(2, apps.size());
        assertEquals("weather_app", apps.get(0).getId());
        assertEquals("web", apps.get(0).getType());
        assertTrue(apps.get(0).getPermissions().contains("network"));
        assertTrue(apps.get(0).getFeatured());
    }

    @Test
    public void badJsonReturnsEmptyInsteadOfNativeFallback() {
        List<MiniAppManifest> apps = MiniAppCatalog.INSTANCE.parse("not json");
        assertTrue(apps.isEmpty());
    }
}
