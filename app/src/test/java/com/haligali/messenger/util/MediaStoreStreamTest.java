package com.haligali.messenger.util;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.atomic.AtomicInteger;

/** Streaming download + size limit checks, using a tiny local HTTP server. */
public class MediaStoreStreamTest {

    private ServerSocket server;
    private Thread serverThread;
    private File dir;
    private final byte[] key = new byte[32];

    private volatile byte[] okBody;
    private volatile byte[] bigBody;
    private volatile long bigContentLength = -1;

    @Before public void setUp() throws Exception {
        for (int i = 0; i < key.length; i++) key[i] = (byte) (i + 1);
        byte[] plain = "streamed media payload".getBytes(StandardCharsets.UTF_8);
        okBody = MediaStore.encrypt(key, plain);
        bigBody = MediaStore.encrypt(key, new byte[2048]);

        server = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
        serverThread = new Thread(() -> {
            while (!server.isClosed()) {
                try (Socket s = server.accept()) {
                    BufferedReader r = new BufferedReader(new InputStreamReader(
                            s.getInputStream(), StandardCharsets.ISO_8859_1));
                    String request = r.readLine();
                    String line;
                    while ((line = r.readLine()) != null && !line.isEmpty()) {}
                    String path = "/";
                    if (request != null) {
                        String[] parts = request.split(" ");
                        if (parts.length > 1) path = parts[1];
                    }
                    OutputStream out = s.getOutputStream();
                    if ("/ok".equals(path)) {
                        byte[] b = okBody;
                        out.write(("HTTP/1.1 200 OK\r\nContent-Length: " + b.length
                                + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
                        out.write(b);
                    } else if ("/big-cl".equals(path)) {
                        out.write(("HTTP/1.1 200 OK\r\nContent-Length: " + bigContentLength
                                + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
                    } else if ("/big-eof".equals(path)) {
                        byte[] b = bigBody;
                        out.write(("HTTP/1.1 200 OK\r\nConnection: close\r\n\r\n")
                                .getBytes(StandardCharsets.ISO_8859_1));
                        out.write(b);
                    } else if ("/bad-tag".equals(path)) {
                        byte[] b = okBody.clone();
                        b[b.length - 1] ^= 0x01;
                        out.write(("HTTP/1.1 200 OK\r\nContent-Length: " + b.length
                                + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
                        out.write(b);
                    } else {
                        out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                                .getBytes(StandardCharsets.ISO_8859_1));
                    }
                    out.flush();
                } catch (IOException ignored) {}
            }
        }, "media-test-server");
        serverThread.setDaemon(true);
        serverThread.start();
        dir = Files.createTempDirectory("media-stream-test").toFile();
    }

    @After public void tearDown() throws Exception {
        try { server.close(); } catch (IOException ignored) {}
        File[] files = dir.listFiles();
        if (files != null) for (File f : files) f.delete();
        dir.delete();
    }

    private String url(String path) {
        return "http://127.0.0.1:" + server.getLocalPort() + path;
    }

    @Test public void decryptsStreamingAndReportsProgress() throws Exception {
        File tmp = new File(dir, "ok.tmp");
        final AtomicInteger lastProgress = new AtomicInteger(-1);
        MediaStore.Progress progress = p -> lastProgress.set(p);
        long total = MediaStore.decryptStream(url("/ok"), key, tmp, progress, 85,
                MediaStore.MAX_DOWNLOAD_BYTES);
        assertEquals(okBody.length, total);
        assertArrayEquals("streamed media payload".getBytes(StandardCharsets.UTF_8),
                Files.readAllBytes(tmp.toPath()));
        assertTrue(lastProgress.get() >= 0 && lastProgress.get() <= 85);
    }

    @Test public void rejectsOversizedContentLengthBeforeReading() throws Exception {
        bigContentLength = 4096;
        File tmp = new File(dir, "big-cl.tmp");
        try {
            MediaStore.decryptStream(url("/big-cl"), key, tmp, null, 85, 1024);
            fail("expected size limit rejection");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("too large"));
        }
    }

    @Test public void rejectsOversizedStreamWithUnknownLength() throws Exception {
        File tmp = new File(dir, "big-eof.tmp");
        try {
            MediaStore.decryptStream(url("/big-eof"), key, tmp, null, 85, 1024);
            fail("expected size limit rejection");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("limit"));
        }
    }

    @Test public void rejectsTamperedCiphertext() throws Exception {
        File tmp = new File(dir, "bad-tag.tmp");
        try {
            MediaStore.decryptStream(url("/bad-tag"), key, tmp, null, 85, 1024 * 1024);
            fail("expected GCM tag verification failure");
        } catch (Exception expected) {
            // AEADBadTagException (or a provider wrapper) proves doFinal rejected it.
            assertTrue(expected instanceof javax.crypto.AEADBadTagException
                    || expected.getCause() instanceof javax.crypto.AEADBadTagException);
        }
    }

    @Test public void rejectsNonHttpSchemes() throws Exception {
        File tmp = new File(dir, "scheme.tmp");
        try {
            MediaStore.decryptStream("file:///etc/passwd", key, tmp, null, 85, 1024);
            fail("expected scheme rejection");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("scheme"));
        }
    }
}
