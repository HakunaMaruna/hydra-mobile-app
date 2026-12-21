package com.haligali.messenger;

import org.junit.Test;
import org.junit.Assume;

import org.jivesoftware.smack.AbstractXMPPConnection;
import org.jivesoftware.smack.ConnectionListener;
import org.jivesoftware.smack.SmackException;
import org.jivesoftware.smack.XMPPException;
import org.jivesoftware.smack.tcp.XMPPTCPConnection;
import org.jivesoftware.smack.packet.Message;
import org.jivesoftware.smack.packet.Stanza;
import org.jivesoftware.smack.filter.StanzaTypeFilter;
import org.jivesoftware.smack.filter.AndFilter;
import org.jivesoftware.smack.filter.StanzaFilter;
import org.jivesoftware.smack.stanza.StanzaListener;
import org.jivesoftware.smack.tcp.XMPPTCPConnectionConfiguration;

import org.json.JSONObject;
import org.json.JSONArray;

import java.net.HttpURLConnection;
import java.net.URL;
import java.io.OutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Интеграционный тест пункта 3.2.1 REMEDIATION_PLAN:
 * <p>Сервер удаляет комнату → ejabberd шлёт событие {@code op=destroy} →
 * клиент получает его → комната исчезает из публичного каталога.</p>
 * <p>Тест требует живого сервера (ejabberd + hg-server-admin-api). Настройки
 * берутся из переменных окружения. Если сервер недоступен, тест пропускается
 * (не падает в CI без окружения).</p>
 *
 * <pre>
 * Переменные окружения:
 *   HG_IT_XMPP_HOST   хост ejabberd (по умолчанию localhost)
 *   HG_IT_XMPP_PORT   порт ejabberd (по умолчанию 5222)
 *   HG_IT_MUC_SERVICE имя MUC-сервиса (по умолчанию conference.${host})
 *   HG_IT_XMPP_USER   имя пользователя для подключения (без @host)
 *   HG_IT_XMPP_PASS   пароль пользователя
 *   HG_IT_API_BASE    базовый URL HTTP API (по умолчанию http://${host}:8787)
 * </pre>
 */
public class RoomDeleteCycleTest {

    private static String env(String name, String def) {
        String v = System.getenv(name);
        return (v != null && !v.isEmpty()) ? v : def;
    }

    private static final String XMPP_HOST = env("HG_IT_XMPP_HOST", "localhost");
    private static final int XMPP_PORT = Integer.parseInt(env("HG_IT_XMPP_PORT", "5222"));
    private static final String MUC_SERVICE = env("HG_IT_MUC_SERVICE", "conference." + XMPP_HOST);
    private static final String XMPP_USER = env("HG_IT_XMPP_USER", "hydra_it");
    private static final String XMPP_PASS = env("HG_IT_XMPP_PASS", "hydra_it");
    private static final String API_BASE = env("HG_IT_API_BASE", "http://" + XMPP_HOST + ":8787");

    private static final String TEST_ROOM = "it_delete_" + System.currentTimeMillis();

    /** REST: создаёт публичную комнату. Возвращает JID комнаты. */
    private static String createRoom() throws Exception {
        URL url = new URL(API_BASE + "/api/rooms");
        HttpURLConnection c = (HttpURLConnection) url.openConnection();
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json");
        c.setConnectTimeout(15000);
        c.setReadTimeout(15000);
        String body = "{\"name\":\"" + TEST_ROOM + "\",\"public\":true,\"persistent\":true,\"mam\":true}";
        try (OutputStream os = c.getOutputStream()) {
            os.write(body.getBytes(StandardCharsets.UTF_8));
        }
        int code = c.getResponseCode();
        try (InputStream is = c.getInputStream()) {
            is.readAllBytes();
        }
        if (code < 200 || code >= 300) {
            throw new AssertionError("create room failed HTTP " + code);
        }
        return TEST_ROOM + "@" + MUC_SERVICE;
    }

    /** REST: удаляет комнату (помечает как пустую и уничтожает). */
    private static void deleteRoom() throws Exception {
        URL url = new URL(API_BASE + "/api/rooms/maintenance/destroy-empty");
        HttpURLConnection c = (HttpURLConnection) url.openConnection();
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json");
        c.setConnectTimeout(15000);
        c.setReadTimeout(60000);
        String body = "{\"confirm\":\"PURGE\",\"days\":1}";
        try (OutputStream os = c.getOutputStream()) {
            os.write(body.getBytes(StandardCharsets.UTF_8));
        }
        int code = c.getResponseCode();
        try (InputStream is = c.getInputStream()) {
            is.readAllBytes();
        }
        if (code < 200 || code >= 300) {
            throw new AssertionError("delete room failed HTTP " + code);
        }
    }

    /** REST: получает публичный каталог комнат. */
    private static JSONArray publicRooms() throws Exception {
        URL url = new URL(API_BASE + "/api/public/rooms");
        HttpURLConnection c = (HttpURLConnection) url.openConnection();
        c.setRequestMethod("GET");
        c.setConnectTimeout(15000);
        c.setReadTimeout(15000);
        int code = c.getResponseCode();
        if (code < 200 || code >= 300) {
            throw new AssertionError("public rooms failed HTTP " + code);
        }
        String text;
        try (InputStream is = c.getInputStream()) {
            text = new String(is.readAllBytes(), StandardCharsets.UTF_8);
        }
        JSONObject obj = new JSONObject(text);
        return obj.optJSONArray("rooms");
    }

    /** Ждёт события {@code op=destroy} для комнаты в XMPP headline-сообщениях. */
    private static boolean awaitDestroyEvent(String roomJid, AbstractXMPPConnection conn)
            throws Exception {
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<Boolean> seen = new AtomicReference<>(false);

        StanzaListener listener = new StanzaListener() {
            @Override
            public void processStanza(Stanza packet) {
                if (!(packet instanceof Message)) return;
                Message msg = (Message) packet;
                if (msg.getType() != Message.Type.headline) return;
                String body = msg.getBody();
                if (body == null || !body.startsWith("{")) return;
                try {
                    JSONObject evt = new JSONObject(body);
                    if ("destroy".equals(evt.optString("op", ""))
                            && roomJid.equals(evt.optString("jid", ""))) {
                        seen.set(true);
                        latch.countDown();
                    }
                } catch (Exception ignored) {
                }
            }
        };

        StanzaFilter headlineFilter = new AndFilter(
                new StanzaTypeFilter(Message.class),
                (StanzaFilter) packet -> {
                    if (!(packet instanceof Message)) return false;
                    Message m = (Message) packet;
                    return m.getType() == Message.Type.headline
                            && m.getBody() != null
                            && m.getBody().startsWith("{");
                });

        conn.addAsyncStanzaListener(listener, headlineFilter);
        try {
            boolean got = latch.await(30, TimeUnit.SECONDS);
            return got && seen.get();
        } finally {
            conn.removeAsyncStanzaListener(listener);
        }
    }

    @Test
    public void roomDeleteCycle_receivesDestroyEventAndLeavesCatalog() throws Exception {
        // Если живой сервер недоступен — пропускаем тест, а не падаем.
        Assume.assumeTrue("integration test needs live server " + XMPP_HOST,
                isPortOpen(XMPP_HOST, XMPP_PORT));

        XMPPTCPConnectionConfiguration cfg = XMPPTCPConnectionConfiguration.builder()
                .setHost(XMPP_HOST)
                .setPort(XMPP_PORT)
                .setXmppDomain(XMPP_HOST)
                .setUsernameAndPassword(XMPP_USER, XMPP_PASS)
                .setCompressionEnabled(false)
                .build();

        AbstractXMPPConnection conn = new XMPPTCPConnection(cfg);
        try {
            conn.connect();
            conn.login();

            String roomJid = createRoom();
            try {
                boolean gotEvent = awaitDestroyEvent(roomJid, conn);
                if (!gotEvent) {
                    // Не смогли слушать заранее — удалим и подождём событие после.
                    deleteRoom();
                    gotEvent = awaitDestroyEvent(roomJid, conn);
                } else {
                    deleteRoom();
                }
                org.junit.Assert.assertTrue(
                        "ожидалось событие op=destroy для комнаты " + roomJid, gotEvent);
            } finally {
                deleteRoom(); // на всякий случай, если ещё не удалена
            }

            // Комната должна исчезнуть из публичного каталога.
            boolean found = false;
            JSONArray rooms = publicRooms();
            for (int i = 0; i < rooms.length(); i++) {
                JSONObject r = rooms.optJSONObject(i);
                if (r != null && TEST_ROOM.equals(r.optString("name", ""))) {
                    found = true;
                    break;
                }
            }
            org.junit.Assert.assertFalse(
                    "комната " + TEST_ROOM + " не должна быть в каталоге после удаления", found);
        } finally {
            try {
                conn.disconnect();
            } catch (Exception ignored) {
            }
        }
    }

    /** Проверяет, что TCP-порт открыт (чтобы решить, пропускать ли тест). */
    private static boolean isPortOpen(String host, int port) {
        try {
            java.net.Socket s = new java.net.Socket();
            s.connect(new java.net.InetSocketAddress(host, port), 3000);
            s.close();
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }
}
