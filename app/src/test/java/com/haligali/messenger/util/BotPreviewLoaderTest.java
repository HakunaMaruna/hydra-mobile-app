package com.haligali.messenger.util;

import org.json.JSONObject;
import org.junit.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

/**
 * Pure-JVM checks for the bot preview policy: cache keying, the 24 h cache
 * TTL, the 10 s rate limit, success-code handling, the 1 MB body cap and the
 * 5 s connect timeout. No Android runtime or network is required.
 */
public class BotPreviewLoaderTest {

    private static final long NOW = 1_700_000_000_000L;
    private static final long DAY = 24L * 60L * 60L * 1000L;

    @Test public void cacheKeyIsPerUserAndCaseInsensitive() {
        assertEquals("alice:news_bot", BotPreviewLoader.cacheKey("alice", "News_Bot"));
        assertEquals("bob:news_bot", BotPreviewLoader.cacheKey("bob", "news_bot"));
        assertNotEquals(BotPreviewLoader.cacheKey("alice", "news_bot"),
                BotPreviewLoader.cacheKey("bob", "news_bot"));
        // Missing user falls back to a single anonymous bucket.
        assertEquals("anon:news_bot", BotPreviewLoader.cacheKey(null, "  news_bot "));
        assertEquals("anon:news_bot", BotPreviewLoader.cacheKey("", "news_bot"));
    }

    @Test public void cacheIsFreshFor24Hours() {
        assertTrue(BotPreviewLoader.isCacheFresh(NOW - 1_000L, NOW));
        assertTrue(BotPreviewLoader.isCacheFresh(NOW - DAY + 1L, NOW));
        assertFalse(BotPreviewLoader.isCacheFresh(NOW - DAY, NOW));
        assertFalse(BotPreviewLoader.isCacheFresh(NOW - DAY - 1L, NOW));
    }

    @Test public void requestsAreRateLimitedFor10Seconds() {
        assertTrue(BotPreviewLoader.isThrottled(NOW - 1L, NOW));
        assertTrue(BotPreviewLoader.isThrottled(NOW - 9_999L, NOW));
        assertFalse(BotPreviewLoader.isThrottled(NOW - 10_000L, NOW));
        assertFalse(BotPreviewLoader.isThrottled(NOW - 11_000L, NOW));
    }

    @Test public void only200IsSuccess() {
        assertTrue(BotPreviewLoader.isSuccessResponse(200));
        // 404 means "bot not found": the loader must fall back to a miss.
        assertFalse(BotPreviewLoader.isSuccessResponse(404));
        assertFalse(BotPreviewLoader.isSuccessResponse(500));
        assertFalse(BotPreviewLoader.isSuccessResponse(-1));
    }

    @Test public void responseBodyIsCappedAtOneMegabyte() {
        assertTrue(BotPreviewLoader.isWithinBodyLimit(0));
        assertTrue(BotPreviewLoader.isWithinBodyLimit(1_048_576));
        assertFalse(BotPreviewLoader.isWithinBodyLimit(1_048_577));
    }

    @Test public void connectTimeoutStaysFiveSeconds() {
        // REMMEDIATION 3.1.1: connect timeout must stay 5 s.
        assertEquals(5000, BotPreviewLoader.connectTimeoutMs);
        assertEquals(15000, BotPreviewLoader.readTimeoutMs);
    }

    @Test public void httpStatusMapsToCategorizedError() {
        assertEquals(AppException.Code.NOT_FOUND, BotPreviewLoader.httpFailure(404).getCode());
        assertEquals(AppException.Code.AUTH, BotPreviewLoader.httpFailure(401).getCode());
        assertEquals(AppException.Code.FORBIDDEN, BotPreviewLoader.httpFailure(403).getCode());
        assertEquals(AppException.Code.SERVER, BotPreviewLoader.httpFailure(500).getCode());
    }

    private static ServerSocket startLocalHttp() throws IOException {
        final ServerSocket ss = new ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"));
        Thread t = new Thread(() -> {
            while (!ss.isClosed()) {
                try (Socket s = ss.accept()) {
                    BufferedReader r = new BufferedReader(new InputStreamReader(
                            s.getInputStream(), StandardCharsets.UTF_8));
                    String requestLine = r.readLine();
                    String line;
                    while ((line = r.readLine()) != null && !line.isEmpty()) { /* drain */ }
                    String path = requestLine == null ? "" : requestLine.split(" ")[1];
                    int code;
                    String body;
                    if ("/ok".equals(path)) {
                        code = 200;
                        body = "{\"bot\":{\"name\":\"news_bot\"}}";
                    } else if ("/missing".equals(path)) {
                        code = 404;
                        body = "";
                    } else if ("/broken".equals(path)) {
                        code = 200;
                        body = "not json";
                    } else if ("/badbot".equals(path)) {
                        code = 200;
                        body = "{\"bot\":{\"name\":123}}";
                    } else {
                        code = 500;
                        body = "";
                    }
                    byte[] b = body.getBytes(StandardCharsets.UTF_8);
                    String status = code == 200 ? "OK" : code == 404 ? "Not Found" : "Internal Server Error";
                    String headers = "HTTP/1.1 " + code + " " + status
                            + "\r\nContent-Type: application/json\r\nContent-Length: " + b.length
                            + "\r\nConnection: close\r\n\r\n";
                    OutputStream os = s.getOutputStream();
                    os.write(headers.getBytes(StandardCharsets.US_ASCII));
                    os.write(b);
                    os.flush();
                } catch (IOException ignored) {
                    // server socket closed or client disconnected
                }
            }
        }, "bot-preview-test-server");
        t.setDaemon(true);
        t.start();
        return ss;
    }

    @Test public void fetchNowReturnsResultForSuccessAndErrors() throws Exception {
        ServerSocket server = startLocalHttp();
        String oldBase = BotPreviewLoader.baseUrl;
        BotPreviewLoader.baseUrl = "http://127.0.0.1:" + server.getLocalPort() + "/";
        try {
            Result<JSONObject> ok = BotPreviewLoader.fetchNow("ok");
            assertTrue(ok.isSuccess());
            assertNotNull(ok.getData());
            assertEquals("news_bot", ok.getData().optString("name"));

            Result<JSONObject> missing = BotPreviewLoader.fetchNow("missing");
            assertTrue(missing.isFailure());
            assertEquals(AppException.Code.NOT_FOUND, missing.getError().getCode());

            Result<JSONObject> broken = BotPreviewLoader.fetchNow("broken");
            assertTrue(broken.isFailure());
            assertEquals(AppException.Code.PARSE, broken.getError().getCode());

            Result<JSONObject> badBot = BotPreviewLoader.fetchNow("badbot");
            assertTrue(badBot.isFailure());
            assertEquals(AppException.Code.PARSE, badBot.getError().getCode());

            Result<JSONObject> error = BotPreviewLoader.fetchNow("error");
            assertTrue(error.isFailure());
            assertEquals(AppException.Code.SERVER, error.getError().getCode());
        } finally {
            BotPreviewLoader.baseUrl = oldBase;
            server.close();
        }
    }
}
