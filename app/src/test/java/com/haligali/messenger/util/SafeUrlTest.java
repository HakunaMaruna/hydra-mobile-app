package com.haligali.messenger.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class SafeUrlTest {
    @Test public void allowsWebAndContactSchemes() {
        assertEquals("https://example.com/a", SafeUrl.normalizeExternal("https://example.com/a"));
        assertEquals("http://example.com", SafeUrl.normalizeExternal(" http://example.com "));
        assertEquals("mailto:user@example.com", SafeUrl.normalizeExternal("mailto:user@example.com"));
        assertEquals("tel:+12345", SafeUrl.normalizeExternal("tel:+12345"));
        assertTrue(SafeUrl.isAllowedExternal("https://example.com"));
    }

    @Test public void prefixesBareHosts() {
        assertEquals("https://www.example.com/x", SafeUrl.normalizeExternal("www.example.com/x"));
        assertEquals("https://example.com", SafeUrl.normalizeExternal("example.com"));
    }

    @Test public void rejectsDangerousSchemes() {
        assertNull(SafeUrl.normalizeExternal("javascript:alert(1)"));
        assertNull(SafeUrl.normalizeExternal("file:///etc/passwd"));
        assertNull(SafeUrl.normalizeExternal("content://provider/secret"));
        assertNull(SafeUrl.normalizeExternal("intent://scan/#Intent;scheme=zxing;end"));
        assertNull(SafeUrl.normalizeExternal("hydra://c/secret"));
        assertNull(SafeUrl.normalizeExternal("data:text/html,<script>alert(1)</script>"));
        assertNull(SafeUrl.normalizeExternal("custom-app://open"));
        assertNull(SafeUrl.normalizeExternal(""));
        assertNull(SafeUrl.normalizeExternal("   "));
        assertNull(SafeUrl.normalizeExternal("https://example.com/a b"));
        assertNull(SafeUrl.normalizeExternal("https://"));
    }

    @Test public void isAllowedDoesNotAddScheme() {
        assertFalse(SafeUrl.isAllowedExternal("example.com"));
        assertFalse(SafeUrl.isAllowedExternal("javascript:alert(1)"));
        assertFalse(SafeUrl.isAllowedExternal(null));
    }
}
