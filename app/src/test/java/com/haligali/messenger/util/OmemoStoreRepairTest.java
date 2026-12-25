package com.haligali.messenger.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.jivesoftware.smackx.omemo.signal.SignalFileBasedOmemoStore;
import org.jxmpp.jid.BareJid;
import org.jxmpp.jid.impl.JidCreate;
import org.junit.Test;

import java.io.File;
import java.io.FileOutputStream;

public class OmemoStoreRepairTest {

    @Test
    public void quarantinesDirectoryWithoutIdentity() throws Exception {
        File base = tempDir();
        SignalFileBasedOmemoStore store = new SignalFileBasedOmemoStore(base);
        BareJid jid = JidCreate.bareFrom("alice@localhost");
        File userDir = userDir(store, base, jid);
        assertTrue(new File(userDir, "42").mkdirs());

        int repaired = OmemoSupport.repairBrokenLocalStores(base, jid, store);
        assertEquals(1, repaired);
        assertFalse(store.localDeviceIdsOf(jid).contains(42));
        assertTrue(hasNonNumericBackupFor(userDir, 42));
    }

    @Test
    public void quarantinesCorruptIdentityFile() throws Exception {
        File base = tempDir();
        SignalFileBasedOmemoStore store = new SignalFileBasedOmemoStore(base);
        BareJid jid = JidCreate.bareFrom("alice@localhost");
        File userDir = userDir(store, base, jid);
        File devDir = new File(userDir, "43");
        assertTrue(devDir.mkdirs());
        try (FileOutputStream out = new FileOutputStream(new File(devDir, "identityKeyPair"))) {
            out.write(new byte[]{1, 2, 3});
        }

        int repaired = OmemoSupport.repairBrokenLocalStores(base, jid, store);
        assertEquals(1, repaired);
        assertFalse(store.localDeviceIdsOf(jid).contains(43));
        assertTrue(hasNonNumericBackupFor(userDir, 43));
    }

    private static File userDir(SignalFileBasedOmemoStore store, File base, BareJid jid) {
        store.localDeviceIdsOf(jid); // creates OMEMO_Store/<encoded jid>/
        File storeRoot = new File(base, "OMEMO_Store");
        File[] users = storeRoot.listFiles();
        assertTrue(users != null && users.length > 0);
        return users[0];
    }

    private static boolean hasNonNumericBackupFor(File userDir, int id) {
        File[] children = userDir.listFiles();
        if (children == null) return false;
        for (File child : children) {
            if (child.getName().startsWith(id + ".broken-")) return true;
        }
        return false;
    }

    private static File tempDir() throws Exception {
        File dir = File.createTempFile("omemo-repair", "");
        assertTrue(dir.delete());
        assertTrue(dir.mkdirs());
        return dir;
    }
}
