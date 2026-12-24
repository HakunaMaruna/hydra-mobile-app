package com.haligali.messenger.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

import org.junit.Test;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.stream.Collectors;

public class BotsPartitionTest {
    private static BotsActivity.BotEntry e(String name, String owner, boolean system) {
        BotsActivity.BotEntry b = new BotsActivity.BotEntry();
        b.name = name;
        b.jid = name + "@localhost";
        b.owner = owner;
        b.system = system;
        // Catalog entries are published unless a test says otherwise; the
        // field default itself is private (fail-closed), see below.
        b.pub = true;
        return b;
    }

    private static List<String> names(List<BotsActivity.BotEntry> in) {
        return in.stream().map(b -> b.name).collect(Collectors.toList());
    }

    @Test public void priorityCreatedSystemShelfCatalog() {
        List<BotsActivity.BotEntry> all = Arrays.asList(
                e("plain_bot", "bob@localhost", false),
                e("botfather_bot", "system", true),
                e("chat_bot", "bob@localhost", false),
                e("mine_bot", "alice@localhost", false),
                e("fav_bot", "bob@localhost", false),
                e("updates_bot", "alice@localhost", true));
        BotsActivity.Sections s = BotsActivity.partition(all, "alice@localhost",
                new HashSet<>(Arrays.asList("mine_bot", "fav_bot")),
                new HashSet<>(Arrays.asList("botfather_bot@localhost", "chat_bot@localhost")));
        // Owned beats everything (even favorite/system), system beats shelf.
        assertEquals(Arrays.asList("mine_bot", "updates_bot"), names(s.created));
        assertEquals(Arrays.asList("botfather_bot"), names(s.system));
        assertEquals(Arrays.asList("chat_bot", "fav_bot"), names(s.shelf));
        assertEquals(Arrays.asList("plain_bot"), names(s.catalog));
    }

    @Test public void favoriteSystemBotGoesToShelf() {
        // Regression: long-press pinning BotFather toasted "added" but the
        // system check ran before favorites, so it never left "Сервисные".
        List<BotsActivity.BotEntry> all = Arrays.asList(
                e("botfather_bot", "system", true),
                e("support", "system", true));
        BotsActivity.Sections s = BotsActivity.partition(all, "alice@localhost",
                new HashSet<>(Arrays.asList("botfather_bot")), null);
        assertEquals(Arrays.asList("botfather_bot"), names(s.shelf));
        assertEquals(Arrays.asList("support"), names(s.system));
    }

    @Test public void nullSetsAreSafe() {
        List<BotsActivity.BotEntry> all = Arrays.asList(e("a_bot", "bob@localhost", false));
        BotsActivity.Sections s = BotsActivity.partition(all, "alice@localhost", null, null);
        assertEquals(Arrays.asList("a_bot"), names(s.catalog));
    }

    @Test public void privateForeignBotHiddenEverywhere() {
        // A bot published=false owned by someone else must not leak into
        // shelf/system/catalog for other accounts (alice's test bots were
        // visible to everyone because snapshots/missing flags defaulted
        // to public and partition never checked the flag).
        BotsActivity.BotEntry secret = e("secret_bot", "bob@localhost", false);
        secret.pub = false;
        BotsActivity.BotEntry secretSys = e("secret_sys_bot", "bob@localhost", true);
        secretSys.pub = false;
        List<BotsActivity.BotEntry> all = Arrays.asList(secret, secretSys);
        BotsActivity.Sections s = BotsActivity.partition(all, "alice@localhost",
                new HashSet<>(Arrays.asList("secret_bot")),
                new HashSet<>(Arrays.asList("secret_bot@localhost", "secret_sys_bot@localhost")));
        assertEquals(0, s.created.size() + s.shelf.size() + s.system.size() + s.catalog.size());
    }

    @Test public void pubDefaultsToPrivate() {
        // Regression guard for the hydra_updates_bot leak: a BotEntry that
        // never had "public" set (missing key in a snapshot) must start
        // private, never public-by-default.
        assertFalse(new BotsActivity.BotEntry().pub);
    }

    @Test public void privateOwnBotStillVisibleInCreated() {
        BotsActivity.BotEntry mine = e("mine_secret_bot", "alice@localhost", false);
        mine.pub = false;
        List<BotsActivity.BotEntry> all = Arrays.asList(mine);
        BotsActivity.Sections s = BotsActivity.partition(all, "alice@localhost", null, null);
        assertEquals(Arrays.asList("mine_secret_bot"), names(s.created));
        assertEquals(0, s.catalog.size());
    }
}
