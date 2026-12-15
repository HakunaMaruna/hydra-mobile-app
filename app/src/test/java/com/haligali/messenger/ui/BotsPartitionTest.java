package com.haligali.messenger.ui;

import static org.junit.Assert.assertEquals;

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
        return b;
    }

    private static List<String> names(List<BotsActivity.BotEntry> in) {
        return in.stream().map(b -> b.name).collect(Collectors.toList());
    }

    @Test public void priorityCreatedSystemShelfCatalog() {
        List<BotsActivity.BotEntry> all = Arrays.asList(
                e("plain_bot", "bob@localhost", false),
                e("botfather", "system", true),
                e("chat_bot", "bob@localhost", false),
                e("mine_bot", "alice@localhost", false),
                e("fav_bot", "bob@localhost", false),
                e("updates_bot", "alice@localhost", true));
        BotsActivity.Sections s = BotsActivity.partition(all, "alice@localhost",
                new HashSet<>(Arrays.asList("mine_bot", "fav_bot")),
                new HashSet<>(Arrays.asList("botfather@localhost", "chat_bot@localhost")));
        // Owned beats everything (even favorite/system), system beats shelf.
        assertEquals(Arrays.asList("mine_bot", "updates_bot"), names(s.created));
        assertEquals(Arrays.asList("botfather"), names(s.system));
        assertEquals(Arrays.asList("chat_bot", "fav_bot"), names(s.shelf));
        assertEquals(Arrays.asList("plain_bot"), names(s.catalog));
    }

    @Test public void favoriteSystemBotGoesToShelf() {
        // Regression: long-press pinning BotFather toasted "added" but the
        // system check ran before favorites, so it never left "Сервисные".
        List<BotsActivity.BotEntry> all = Arrays.asList(
                e("botfather", "system", true),
                e("support", "system", true));
        BotsActivity.Sections s = BotsActivity.partition(all, "alice@localhost",
                new HashSet<>(Arrays.asList("botfather")), null);
        assertEquals(Arrays.asList("botfather"), names(s.shelf));
        assertEquals(Arrays.asList("support"), names(s.system));
    }

    @Test public void nullSetsAreSafe() {
        List<BotsActivity.BotEntry> all = Arrays.asList(e("a_bot", "bob@localhost", false));
        BotsActivity.Sections s = BotsActivity.partition(all, "alice@localhost", null, null);
        assertEquals(Arrays.asList("a_bot"), names(s.catalog));
    }
}
