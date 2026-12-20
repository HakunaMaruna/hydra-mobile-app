package com.haligali.messenger.util;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class SpaceLinkPreviewTest {
    @Test public void canonicalPhotoUrlHasNoTokenForPublicSpace() {
        assertEquals("https://panel.hydrachat.online/api/public/spaces/auto_space/photo",
                SpaceLinkPreview.photoUrl("auto", ""));
    }

    @Test public void photoUrlCarriesInviteTokenForPrivateSpace() {
        assertEquals("https://panel.hydrachat.online/api/public/spaces/auto_space/photo?t=token_123-abc",
                SpaceLinkPreview.photoUrl("auto_space", "token_123-abc"));
    }

    @Test public void invalidSlugProducesNoPhotoUrl() {
        assertEquals("", SpaceLinkPreview.photoUrl("", "token"));
    }
}
