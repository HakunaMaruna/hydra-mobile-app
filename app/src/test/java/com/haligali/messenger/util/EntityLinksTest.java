package com.haligali.messenger.util;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;

public class EntityLinksTest {
    @Test public void sharedSpaceHydraLinkKeepsInviteToken() {
        EntityLinks.Entity entity = EntityLinks.find("hydra://my_space/auto_space?t=token_123-abc");
        assertNotNull(entity);
        assertEquals("space", entity.section);
        assertEquals("auto_space", entity.name);
        assertEquals("token_123-abc", entity.token);
        assertEquals("", entity.jid);
    }

    @Test public void sharedSpaceWebLinkParsesAsSpace() {
        EntityLinks.Entity entity = EntityLinks.find(
                "https://hydrachat.online/my_space/auto_space?t=token_123-abc");
        assertNotNull(entity);
        assertEquals("space", entity.section);
        assertEquals("auto_space", entity.name);
        assertEquals("token_123-abc", entity.token);
    }

    @Test public void shortChannelLinkParsesAsRoom() {
        EntityLinks.Entity entity = EntityLinks.find("https://hydrachat.online/hynews_channel");
        assertNotNull(entity);
        assertEquals("c", entity.section);
        assertEquals("hynews", entity.name);
        assertEquals("hynews@conference.localhost", entity.jid);
    }

    @Test public void shortGroupLinkParsesAsRoom() {
        EntityLinks.Entity entity = EntityLinks.find("https://hydrachat.online/news_group");
        assertNotNull(entity);
        assertEquals("c", entity.section);
        assertEquals("news", entity.name);
    }

    @Test public void shortBotLinkParsesAsBot() {
        EntityLinks.Entity entity = EntityLinks.find("https://hydrachat.online/botfather_bot");
        assertNotNull(entity);
        assertEquals("b", entity.section);
        assertEquals("botfather_bot", entity.name);
    }

    @Test public void shortUserAndAppLinksParse() {
        EntityLinks.Entity user = EntityLinks.find("https://hydrachat.online/alice");
        assertNotNull(user);
        assertEquals("u", user.section);
        assertEquals("alice", user.name);
        EntityLinks.Entity app = EntityLinks.find("https://hydrachat.online/weather_app");
        assertNotNull(app);
        assertEquals("app", app.section);
        assertEquals("weather_app", app.name);
    }

    @Test public void legacyPathsStillParse() {
        EntityLinks.Entity channel = EntityLinks.find("https://hydrachat.online/c/hynews");
        assertNotNull(channel);
        assertEquals("c", channel.section);
        assertEquals("hynews", channel.name);
        EntityLinks.Entity bot = EntityLinks.find("https://hydrachat.online/b/botfather");
        assertNotNull(bot);
        assertEquals("b", bot.section);
        assertEquals("botfather", bot.name);
    }

    @Test public void bareSpaceNameUsesCanonicalSpaceSuffix() {
        assertEquals("auto_space", Usernames.spaceSlug("auto"));
        assertEquals("auto_space", Usernames.spaceSlug("@auto"));
        assertEquals("auto_space", Usernames.spaceSlug("auto_space"));
        assertEquals("hydra://my_space/auto_space",
                SpaceCloudSync.deeplink("auto", null));
        EntityLinks.Entity entity = EntityLinks.find("hydra://my_space/auto?t=tok");
        assertNotNull(entity);
        assertEquals("auto_space", entity.name);
    }
}
