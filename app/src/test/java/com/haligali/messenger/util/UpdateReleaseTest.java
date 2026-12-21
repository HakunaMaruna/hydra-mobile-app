package com.haligali.messenger.util;

import org.junit.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class UpdateReleaseTest {
    private static UpdateRelease release(long code, String pkg, String url) {
        return new UpdateRelease(code, "1.0-" + code, pkg, url,
                "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                1024L, "", false, url);
    }

    @Test public void picksHighestNewerForOwnPackage() {
        List<UpdateRelease> releases = Arrays.asList(
                release(750, "com.haligali.messenger.alice", "https://backup.example/750.apk"),
                release(753, "com.haligali.messenger.bob", "https://backup.example/753.apk"),
                release(752, "com.haligali.messenger.alice", "https://github.example/752.apk"),
                release(749, "com.haligali.messenger.alice", "https://backup.example/749.apk"));
        UpdateRelease best = UpdateRelease.pickBest(
                releases, "com.haligali.messenger.alice", 751);
        assertEquals(752, best.versionCode);
        assertEquals(1, UpdateRelease.newerCandidates(
                releases, "com.haligali.messenger.alice", 751).size());
    }

    @Test public void ignoresCurrentOlderWrongPackageAndInvalidUrls() {
        List<UpdateRelease> releases = Arrays.asList(
                release(753, "com.haligali.messenger.alice", "https://backup.example/753.apk"),
                release(754, "com.haligali.messenger.bob", "https://backup.example/754.apk"),
                release(755, "com.haligali.messenger.alice", "http://backup.example/755.apk"));
        assertNull(UpdateRelease.pickBest(
                releases, "com.haligali.messenger.alice", 753));
    }

    @Test public void keepsSourceOrderForSameVersionFallback() {
        List<UpdateRelease> releases = Arrays.asList(
                release(760, "com.haligali.messenger.alice", "https://backup.example/760.apk"),
                release(760, "com.haligali.messenger.alice", "https://github.example/760.apk"));
        List<UpdateRelease> newer = UpdateRelease.newerCandidates(
                releases, "com.haligali.messenger.alice", 759);
        assertEquals(2, newer.size());
        assertTrue(newer.get(0).apkUrl.startsWith("https://backup.example/"));
        assertTrue(newer.get(1).apkUrl.startsWith("https://github.example/"));
    }

    @Test public void manifestParserReturnsResult() {
        Result<UpdateRelease> empty = UpdateManager.parseReleaseResult("", "pkg", "src");
        assertTrue(empty.isFailure());
        assertEquals(AppException.Code.PARSE, empty.getError().getCode());

        Result<UpdateRelease> badSchema = UpdateManager.parseReleaseResult(
                "{\"schema\":2}", "pkg", "src");
        assertTrue(badSchema.isFailure());
        assertEquals(AppException.Code.PARSE, badSchema.getError().getCode());

        String valid = "{\"schema\":1,\"versionCode\":5,\"versionName\":\"1.0.5\","
                + "\"packageName\":\"pkg\",\"apkUrl\":\"https://example.com/a.apk\","
                + "\"sha256\":\"0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef\","
                + "\"sizeBytes\":1024}";
        Result<UpdateRelease> ok = UpdateManager.parseReleaseResult(valid, "pkg", "src");
        assertTrue(ok.isSuccess());
        assertNotNull(ok.getData());
        assertEquals(5, ok.getData().versionCode);
    }
}
