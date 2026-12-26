package com.haligali.messenger;

import com.haligali.messenger.miniapp.MiniAppCatalog;
import com.haligali.messenger.miniapp.MiniAppManifest;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class MiniAppCatalogTest {
    @Test
    public void parsesAppsAndPermissions() {
        String json = "{\"apps\":["
                + "{\"id\":\"weather\",\"title\":\"Погода\",\"permissions\":[\"network\"],\"featured\":true},"
                + "{\"id\":\"notes\",\"title\":\"Заметки\"}"
                + "]}";
        List<MiniAppManifest> apps = MiniAppCatalog.INSTANCE.parse(json);
        // VPN-индикатор встраивается в клиент, даже если его нет в старом каталоге.
        assertEquals(3, apps.size());
        assertEquals("weather", apps.get(0).getId());
        assertTrue(apps.get(0).getPermissions().contains("network"));
        assertTrue(apps.stream().anyMatch(a -> "vpn_indicator".equals(a.getId())));
    }

    @Test
    public void fallsBackOnBadJson() {
        List<MiniAppManifest> apps = MiniAppCatalog.INSTANCE.parse("not json");
        assertTrue(!apps.isEmpty());
    }
}
