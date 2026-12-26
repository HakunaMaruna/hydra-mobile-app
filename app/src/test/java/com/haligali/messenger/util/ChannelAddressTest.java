package com.haligali.messenger.util;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class ChannelAddressTest {
    @Test public void channelWebLinkUsesShortRootForm() {
        assertEquals("https://hydrachat.online/hynews_channel",
                ChannelAddress.publicLink("hynews@conference.localhost"));
    }

    @Test public void botWebLinkUsesShortRootForm() {
        assertEquals("https://hydrachat.online/botfather_bot",
                ChannelAddress.botLink("botfather@localhost"));
    }

    @Test public void botWebLinkDoesNotDoubleSuffix() {
        assertEquals("https://hydrachat.online/echo_bot",
                ChannelAddress.botLink("echo_bot@localhost"));
    }

    @Test public void userWebLinkUsesShortRootForm() {
        assertEquals("https://hydrachat.online/alice",
                ChannelAddress.userLink("alice@localhost"));
    }
}
