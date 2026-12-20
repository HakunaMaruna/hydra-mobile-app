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
}
