package com.haligali.messenger.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;

import com.haligali.messenger.R;

import org.junit.Test;

/**
 * Бренд-аватар BotFather должен быть одинаковым у бота botfather_bot и
 * mini app botfather_app, чтобы каталог показывал одну картинку.
 */
public class AvatarStoreSystemBotTest {
    @Test
    public void botfatherAndAppShareBrandAvatar() {
        int expected = R.drawable.bot_avatar_botfather;
        assertEquals(expected, AvatarStore.systemBotAvatarRes("botfather_bot@localhost"));
        assertEquals(expected, AvatarStore.systemBotAvatarRes("botfather_app@localhost"));
        assertEquals(expected, AvatarStore.systemBotAvatarRes("botfather"));
        assertEquals(expected, AvatarStore.systemBotAvatarRes("botfather_app"));
    }

    @Test
    public void unknownBotHasNoSystemAvatar() {
        assertNotEquals(R.drawable.bot_avatar_botfather,
                AvatarStore.systemBotAvatarRes("some_other_bot@localhost"));
    }
}
