package com.haligali.messenger.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** SSRF guard checks for literal addresses; no DNS/network is required. */
public class LinkPreviewFetcherTest {

    @Test public void blocksLocalAndPrivateTargets() {
        assertTrue(LinkPreviewFetcher.isLocalAddress("http://localhost/"));
        assertTrue(LinkPreviewFetcher.isLocalAddress("http://127.0.0.1/"));
        assertTrue(LinkPreviewFetcher.isLocalAddress("http://127.0.0.1:8081/files/x"));
        assertTrue(LinkPreviewFetcher.isLocalAddress("http://10.0.0.5/"));
        assertTrue(LinkPreviewFetcher.isLocalAddress("http://172.16.0.1/"));
        assertTrue(LinkPreviewFetcher.isLocalAddress("http://172.31.255.255/"));
        assertTrue(LinkPreviewFetcher.isLocalAddress("http://192.168.1.1/"));
        assertTrue(LinkPreviewFetcher.isLocalAddress("http://169.254.169.254/latest/meta-data/"));
        assertTrue(LinkPreviewFetcher.isLocalAddress("http://100.64.0.1/"));
        assertTrue(LinkPreviewFetcher.isLocalAddress("http://0.0.0.0/"));
        assertTrue(LinkPreviewFetcher.isLocalAddress("http://2130706433/"));
        assertTrue(LinkPreviewFetcher.isLocalAddress("http://[::1]/"));
        assertTrue(LinkPreviewFetcher.isLocalAddress("http://[fe80::1]/"));
        assertTrue(LinkPreviewFetcher.isLocalAddress("http://[fc00::1]/"));
        assertTrue(LinkPreviewFetcher.isLocalAddress("http://[::ffff:127.0.0.1]/"));
        assertTrue(LinkPreviewFetcher.isLocalAddress("http://[::ffff:10.0.0.1]/"));
        assertTrue(LinkPreviewFetcher.isLocalAddress("http://[2001:db8::1]/"));
    }

    @Test public void rejectsNonHttpSchemes() {
        assertTrue(LinkPreviewFetcher.isLocalAddress("file:///etc/passwd"));
        assertTrue(LinkPreviewFetcher.isLocalAddress("javascript:alert(1)"));
        assertTrue(LinkPreviewFetcher.isLocalAddress("ftp://example.com/x"));
        assertTrue(LinkPreviewFetcher.isLocalAddress("not a url"));
    }

    @Test public void allowsPublicLiteralAddresses() {
        assertFalse(LinkPreviewFetcher.isLocalAddress("https://8.8.8.8/"));
        assertFalse(LinkPreviewFetcher.isLocalAddress("https://1.1.1.1/"));
        assertFalse(LinkPreviewFetcher.isLocalAddress("https://[2001:4860:4860::8888]/"));
    }

    @Test public void resultTypeClassifiesInvalidAndBlockedUrls() {
        Result<LinkPreviewFetcher.Preview> empty = LinkPreviewFetcher.fetchResult("");
        assertTrue(empty.isFailure());
        assertNotNull(empty.getError());
        assertEquals(AppException.Code.NOT_FOUND, empty.getError().getCode());

        Result<LinkPreviewFetcher.Preview> blocked = LinkPreviewFetcher.fetchResult("http://127.0.0.1/x");
        assertTrue(blocked.isFailure());
        assertNotNull(blocked.getError());
        assertEquals(AppException.Code.FORBIDDEN, blocked.getError().getCode());

        Result<LinkPreviewFetcher.Preview> scheme = LinkPreviewFetcher.fetchResult("file:///etc/passwd");
        assertTrue(scheme.isFailure());
        assertEquals(AppException.Code.FORBIDDEN, scheme.getError().getCode());
    }
}
