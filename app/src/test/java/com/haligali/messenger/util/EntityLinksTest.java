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

    @Test public void bareSpaceNameUsesCanonicalSpaceSuffix() {
        assertEquals("auto_space", Usernames.spaceSlug("auto"));
        assertEquals("auto_space", Usernames.spaceSlug("@auto"));
        assertEquals("auto_space", Usernames.spaceSlug("auto_space"));
        assertEquals("hydra://@auto_space",
                SpaceCloudSync.deeplink("auto", null));
        EntityLinks.Entity entity = EntityLinks.find("hydra://my_space/auto?t=tok");
        assertNotNull(entity);
        assertEquals("auto_space", entity.name);
    }

    @Test public void canonicalChannelHandleParsesAsRoom() {
        EntityLinks.Entity entity = EntityLinks.find("https://hydrachat.online/mychannel_channel");
        assertNotNull(entity);
        assertEquals("c", entity.section);
        assertEquals("mychannel", entity.name);
        assertEquals("mychannel@conference.localhost", entity.jid);
    }

    @Test public void canonicalBotAndAppHandlesParse() {
        EntityLinks.Entity bot = EntityLinks.find("https://hydrachat.online/mybot_bot");
        assertNotNull(bot);
        assertEquals("b", bot.section);
        assertEquals("mybot_bot", bot.name);

        EntityLinks.Entity app = EntityLinks.find("https://hydrachat.online/myapp_app");
        assertNotNull(app);
        assertEquals("a", app.section);
        assertEquals("myapp_app", app.name);
    }

    @Test public void canonicalUserAndAtHandleParse() {
        EntityLinks.Entity user = EntityLinks.find("https://hydrachat.online/myname");
        assertNotNull(user);
        assertEquals("u", user.section);
        assertEquals("myname", user.name);

        EntityLinks.Entity channel = EntityLinks.find("hydra://@mychannel_channel");
        assertNotNull(channel);
        assertEquals("c", channel.section);
        assertEquals("mychannel", channel.name);
    }

    @Test public void publicLinksUseCanonicalTopLevelHandles() {
        assertEquals("https://hydrachat.online/mychannel_channel",
                ChannelAddress.publicLink("mychannel@conference.localhost"));
        assertEquals("https://hydrachat.online/mybot_bot",
                ChannelAddress.botLink("mybot_bot"));
        assertEquals("https://hydrachat.online/myapp_app",
                ChannelAddress.appLink("myapp_app"));
        assertEquals("https://hydrachat.online/weather_app",
                ChannelAddress.appLink("weather_app"));
        assertEquals("https://hydrachat.online/auto_space",
                SpaceCloudSync.webLink("auto", null));
        assertEquals("hydra://@mychannel_channel",
                ChannelAddress.deeplink("mychannel@conference.localhost"));
    }
}
