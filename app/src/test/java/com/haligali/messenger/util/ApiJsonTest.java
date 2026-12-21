package com.haligali.messenger.util;

import com.google.gson.JsonObject;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** Strict JSON schema validation checks (remediation 2.3.2). */
public class ApiJsonTest {

    @Test public void strictParserRejectsLenientJson() {
        try {
            ApiJson.parseObjectStrict("{name:'x'}", "test");
            fail("lenient JSON must be rejected");
        } catch (AppException e) {
            assertEquals(AppException.Code.PARSE, e.getCode());
        }
    }

    @Test public void botSchemaRequiresNameAndTypes() throws Exception {
        JsonObject ok = ApiJson.parseObjectStrict(
                "{\"name\":\"news_bot\",\"description\":\"d\",\"commands\":[\"/start\"],"
                        + "\"tags\":[\"news\"],\"public\":true,\"system\":false}",
                "bot");
        assertNotNull(ApiJson.validateBot(ok));

        JsonObject noName = ApiJson.parseObjectStrict("{\"description\":\"d\"}", "bot");
        try {
            ApiJson.validateBot(noName);
            fail("missing name must be rejected");
        } catch (AppException e) {
            assertEquals(AppException.Code.PARSE, e.getCode());
        }

        JsonObject badType = ApiJson.parseObjectStrict(
                "{\"name\":\"b\",\"commands\":\"not-an-array\"}", "bot");
        try {
            ApiJson.validateBot(badType);
            fail("wrong field type must be rejected");
        } catch (AppException e) {
            assertEquals(AppException.Code.PARSE, e.getCode());
        }
    }

    @Test public void spaceSchemaValidatesSlugAndCollections() throws Exception {
        JsonObject ok = ApiJson.parseObjectStrict(
                "{\"slug\":\"auto_space\",\"name\":\"Auto\",\"visibility\":\"public\","
                        + "\"peers\":[\"a@localhost\"],\"photoUpdatedAt\":123}",
                "space");
        assertNotNull(ApiJson.validateSpace(ok));

        JsonObject noSlug = ApiJson.parseObjectStrict("{\"name\":\"Auto\"}", "space");
        try {
            ApiJson.validateSpace(noSlug);
            fail("missing slug must be rejected");
        } catch (AppException e) {
            assertEquals(AppException.Code.PARSE, e.getCode());
        }

        JsonObject badPeers = ApiJson.parseObjectStrict(
                "{\"slug\":\"auto_space\",\"peers\":[1,2]}", "space");
        try {
            ApiJson.validateSpace(badPeers);
            fail("non-string peers must be rejected");
        } catch (AppException e) {
            assertEquals(AppException.Code.PARSE, e.getCode());
        }
    }

    @Test public void emptyBodyIsRejected() {
        try {
            ApiJson.parseObjectStrict("  ", "test");
            fail("empty body must be rejected");
        } catch (AppException e) {
            assertTrue(e.getCode() == AppException.Code.PARSE);
        }
    }
}
