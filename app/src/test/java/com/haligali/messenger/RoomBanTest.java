package com.haligali.messenger;

import org.junit.Test;
import org.junit.Assume;

import org.jivesoftware.smack.AbstractXMPPConnection;
import org.jivesoftware.smack.SmackException;
import org.jivesoftware.smack.XMPPException;
import org.jivesoftware.smack.iqrequest.IQRequestHandler;
import org.jivesoftware.smack.packet.IQ;
import org.jivesoftware.smack.packet.Message;
import org.jivesoftware.smack.packet.Stanza;
import org.jivesoftware.smack.packet.IQ.Type;
import org.jivesoftware.smack.filter.AndFilter;
import org.jivesoftware.smack.filter.StanzaTypeFilter;
import org.jivesoftware.smack.filter.StanzaFilter;
import org.jivesoftware.smack.StanzaListener;
import org.jivesoftware.smack.tcp.XMPPTCPConnection;
import org.jivesoftware.smack.tcp.XMPPTCPConnectionConfiguration;
import org.jivesoftware.smackx.muc.MultiUserChat;
import org.jivesoftware.smackx.muc.MultiUserChatManager;
import org.jxmpp.jid.EntityBareJid;
import org.jxmpp.jid.impl.JidCreate;
import org.jxmpp.jid.parts.Resourcepart;

import org.json.JSONObject;

import java.net.HttpURLConnection;
import java.net.URL;
import java.io.OutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Интеграционный тест пункта 3.2.2 REMEDIATION_PLAN:
 * <p>Владелец банит пользователя в комнате → ejabberd шлёт событие {@code op=ban}
 * самому забаненному → клиент получает его.</p>
 * <p>Тест требует живого сервера (ejabberd + hg-server-admin-api). Настройки
 * берутся из переменных окружения. Если сервер недоступен, тест пропускается.</p>
 *
 * <pre>
 * Переменные окружения:
 *   HG_IT_XMPP_HOST   хост ejabberd (по умолчанию localhost)
 *   HG_IT_XMPP_PORT   порт ejabberd (по умолчанию 5222)
 *   HG_IT_MUC_SERVICE имя MUC-сервиса (по умолчанию conference.${host})
 *   HG_IT_XMPP_USER   имя владельца комнаты (по умолчанию hydra_it)
 *   HG_IT_XMPP_PASS   пароль владельца (по умолчанию hydra_it)
 *   HG_IT_VICTIM_USER имя жертвы бана (по умолчанию hydra_victim)
 *   HG_IT_VICTIM_PASS пароль жертвы (по умолчанию hydra_victim)
 *   HG_IT_API_BASE    базовый URL HTTP API (по умолчанию http://${host}:8787)
 * </pre>
 */
public class RoomBanTest {

    private static String env(String name, String def) {
        String v = System.getenv(name);
        return (v != null && !v.isEmpty()) ? v : def;
    }

    private static final String XMPP_HOST = env("HG_IT_XMPP_HOST", "localhost");
    private static final int XMPP_PORT = Integer.parseInt(env("HG_IT_XMPP_PORT", "5222"));
    private static final String MUC_SERVICE = env("HG_IT_MUC_SERVICE", "conference." + XMPP_HOST);
    private static final String OWNER_USER = env("HG_IT_XMPP_USER", "hydra_it");
    private static final String OWNER_PASS = env("HG_IT_XMPP_PASS", "hydra_it");
    private static final String VICTIM_USER = env("HG_IT_VICTIM_USER", "hydra_victim");
    private static final String VICTIM_PASS = env("HG_IT_VICTIM_PASS", "hydra_victim");
    private static final String API_BASE = env("HG_IT_API_BASE", "http://" + XMPP_HOST + ":8787");

    private static final String TEST_ROOM = "it_ban_" + System.currentTimeMillis();

    /** REST: создаёт публичную комнату с владельцем. */
    private static String createRoom() throws Exception {
        URL url = new URL(API_BASE + "/api/rooms");
        HttpURLConnection c = (HttpURLConnection) url.openConnection();
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json");
        c.setConnectTimeout(15000);
        c.setReadTimeout(15000);
        String body = "{\"name\":\"" + TEST_ROOM + "\",\"public\":true,\"persistent\":true,\"mam\":true,\"owner\":\"" + OWNER_USER + "\"}";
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

    /** REST: удаляет комнату после теста (best effort). */
    private static void deleteRoom() throws Exception {
        try {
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
        } catch (Exception ignored) {
        }
    }

    /** IQ для установки affiliation=outcast (бан) в MUC комнате. */
    private static class BanIQ extends IQ {
        private final String victimJid;

        BanIQ(String roomJid, String victimJid) throws Exception {
            super("query", "http://jabber.org/protocol/muc#admin");
            setType(Type.set);
            setTo(JidCreate.entityBareFrom(roomJid));
            this.victimJid = victimJid;
        }

        @Override
        protected IQChildElementXmlStringBuilder getIQChildElementBuilder(
                IQChildElementXmlStringBuilder xml) {
            // Smack 4.5: the builder already holds the half-open <query> element.
            xml.rightAngleBracket();
            xml.halfOpenElement("item")
                    .attribute("jid", victimJid)
                    .attribute("affiliation", "outcast")
                    .rightAngleBracket();
            xml.halfOpenElement("reason").rightAngleBracket();
            xml.escape("integration test ban");
            xml.closeElement("reason");
            xml.closeElement("item");
            return xml;
        }
    }

    /** Подключение и логин. */
    private static AbstractXMPPConnection connectAndLogin(String user, String pass) throws Exception {
        XMPPTCPConnectionConfiguration cfg = XMPPTCPConnectionConfiguration.builder()
                .setHost(XMPP_HOST)
                .setPort(XMPP_PORT)
                .setXmppDomain(XMPP_HOST)
                .setUsernameAndPassword(user, pass)
                .setCompressionEnabled(false)
                .build();
        AbstractXMPPConnection conn = new XMPPTCPConnection(cfg);
        conn.connect();
        conn.login();
        return conn;
    }

    /** Присоединиться к комнате через MUC. */
    private static void joinRoom(AbstractXMPPConnection conn, String roomJid) throws Exception {
        MultiUserChatManager mgr = MultiUserChatManager.getInstanceFor(conn);
        MultiUserChat muc = mgr.getMultiUserChat(JidCreate.entityBareFrom(roomJid));
        // Smack 4.5 requires an explicit resourcepart for joining a MUC.
        muc.join(Resourcepart.from("hydra_it"));
    }

    /** Ждать событие {@code op=ban} для комнаты в headline-сообщениях. */
    private static boolean awaitBanEvent(String roomJid, AbstractXMPPConnection conn)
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
                    if ("ban".equals(evt.optString("op", ""))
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

    /** Проверка доступности TCP-порта (для пропуска теста без сервера). */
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

    @Test
    public void roomBan_victimReceivesBanEvent() throws Exception {
        Assume.assumeTrue("integration test needs live server " + XMPP_HOST,
                isPortOpen(XMPP_HOST, XMPP_PORT));

        String roomJid = createRoom();
        AbstractXMPPConnection ownerConn = null;
        AbstractXMPPConnection victimConn = null;
        try {
            ownerConn = connectAndLogin(OWNER_USER, OWNER_PASS);
            victimConn = connectAndLogin(VICTIM_USER, VICTIM_PASS);

            // Оба заходят в комнату
            joinRoom(ownerConn, roomJid);
            joinRoom(victimConn, roomJid);

            // Владелец банит жертву через MUC admin IQ (affiliation=outcast)
            BanIQ banIQ = new BanIQ(roomJid, VICTIM_USER + "@" + XMPP_HOST);
            ownerConn.sendStanza(banIQ);

            // Жертва получает событие op=ban
            boolean gotBan = awaitBanEvent(roomJid, victimConn);
            org.junit.Assert.assertTrue(
                    "ожидалось событие op=ban для комнаты " + roomJid, gotBan);

        } finally {
            if (victimConn != null) {
                try { victimConn.disconnect(); } catch (Exception ignored) { }
            }
            if (ownerConn != null) {
                try { ownerConn.disconnect(); } catch (Exception ignored) { }
            }
            deleteRoom();
        }
    }
}
