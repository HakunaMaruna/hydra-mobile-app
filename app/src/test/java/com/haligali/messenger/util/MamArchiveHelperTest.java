package com.haligali.messenger.util;

import org.junit.Test;
import static org.junit.Assert.*;

/**
 * JVM contract tests for P2-X5 MAM helper.
 */
public class MamArchiveHelperTest {

    @Test
    public void stanzaKey_nullSafe() {
        assertNull(MamArchiveHelper.stanzaKey(null));
    }
}
