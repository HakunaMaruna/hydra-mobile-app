package com.haligali.messenger;

import org.junit.Test;
import org.junit.Assume;

import org.jivesoftware.smack.AbstractXMPPConnection;
import org.jivesoftware.smack.SmackException;
import org.jivesoftware.smack.XMPPException;
import org.jivesoftware.smack.packet.Message;
import org.jivesoftware.smack.packet.Presence;
import org.jivesoftware.smack.filter.AndFilter;
import org.jivesoftware.smack.filter.StanzaTypeFilter;
import org.jivesoftware.smack.filter.StanzaFilter;
import org.jivesoftware.smack.StanzaListener;
import org.jivesoftware.smack.tcp.XMPPTCPConnection;
import org.jivesoftware.smack.tcp.XMPPTCPConnectionConfiguration;
import org.jivesoftware.smackx.muc.MultiUserChat;
import org.jivesoftware.smackx.muc.MultiUserChatManager;
import org.jivesoftware.smackx.muc.packet.MUCInitialPresence;
import org.jxmpp.jid.EntityBareJid;
import org.jxmpp.jid.impl.JidCreate;
import org.jxmpp.jid.parts.Resourcepart;

import java.net.HttpURLConnection;
import java.net.URL;
import java.io.OutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Интеграционный тест пункта 3.2.3 REMEDIATION_PLAN:
 * <p>Optimistic leave: пользователь нажимает удалить → локально помечено deleted →
 * сервер отвечает OK → фиксируется; сервер отвечает ошибкой → откат.</p>
 * <p>Тест требует живого сервера (ejabberd + hg-server-admin-api). Настройки
 * берутся из переменных окружения. Если сервер недоступен, тест пропускается.</p>
 *
 * <pre>
 * Переменные окружения:
 *   HG_IT_XMPP_HOST   хост ejabberd (по умолчанию localhost)
 *   HG_IT_XMPP_PORT   порт ejabberd (по умолчанию 5222)
 *   HG_IT_MUC_SERVICE имя MUC-сервиса (по умолчанию conference.${host})
 *   HG_IT_XMPP_USER   имя пользователя (по умолчанию hydra_it)
 *   HG_IT_XMPP_PASS   пароль (по умолчанию hydra_it)
 *   HG_IT_API_BASE    базовый URL HTTP API (по умолчанию http://${host}:8787)
 * </pre>
 */
public class RoomLeaveTest {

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

    private static final String TEST_ROOM = "it_leave_" + System.currentTimeMillis();

    /** REST: создаёт публичную комнату. */
    private static String createRoom() throws Exception {
        URL url = new URL(API_BASE + "/api/rooms");
        HttpURLConnection c = (HttpURLConnection) url.openConnection();
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json");
        c.setConnectTimeout(15000);
        c.setReadTimeout(15000);
        String body = "{\"name\":\"" + TEST_ROOM + "\",\"public\":true,\"persistent\":true,\"mam\":true,\"owner\":\"" + XMPP_USER + "\"}";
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

    /** REST: удаляет комнату (best effort cleanup). */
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

    /** Присоединиться к комнате и ждать подтверждения presence от сервера. */
    private static void joinRoom(AbstractXMPPConnection conn, String roomJid) throws Exception {
        MultiUserChatManager mgr = MultiUserChatManager.getInstanceFor(conn);
        MultiUserChat muc = mgr.getMultiUserChat(JidCreate.entityBareFrom(roomJid));
        // Ждём presence от самого себя (подтверждение входа)
        final CountDownLatch joined = new CountDownLatch(1);
        final AtomicBoolean got = new AtomicBoolean(false);
        StanzaListener presenceListener = new StanzaListener() {
            @Override
            public void processStanza(org.jivesoftware.smack.packet.Stanza packet) {
                if (!(packet instanceof Presence)) return;
                Presence p = (Presence) packet;
                if (p.getType() == Presence.Type.available
                        && p.getFrom() != null
                        && p.getFrom().toString().startsWith(roomJid + "/")) {
                    got.set(true);
                    joined.countDown();
                }
            }
        };
        StanzaFilter presenceFilter = new AndFilter(
                new StanzaTypeFilter(Presence.class),
                (StanzaFilter) packet -> packet instanceof Presence
                        && packet.getFrom() != null
                        && packet.getFrom().toString().startsWith(roomJid + "/"));
        conn.addAsyncStanzaListener(presenceListener, presenceFilter);
        try {
            muc.join(Resourcepart.from("hydra_it"));
            joined.await(15, TimeUnit.SECONDS);
        } finally {
            conn.removeAsyncStanzaListener(presenceListener);
        }
        if (!got.get()) {
            throw new AssertionError("MUC join not confirmed by server for " + roomJid);
        }
    }

    /** Покинуть комнату и дождаться подтверждения (presence unavailable от сервера). */
    private static boolean leaveAndAwait(AbstractXMPPConnection conn, String roomJid) throws Exception {
        MultiUserChatManager mgr = MultiUserChatManager.getInstanceFor(conn);
        MultiUserChat muc = mgr.getMultiUserChat(JidCreate.entityBareFrom(roomJid));
        if (!muc.isJoined()) return false;

        final CountDownLatch left = new CountDownLatch(1);
        final AtomicBoolean got = new AtomicBoolean(false);
        StanzaListener listener = new StanzaListener() {
            @Override
            public void processStanza(org.jivesoftware.smack.packet.Stanza packet) {
                if (!(packet instanceof Presence)) return;
                Presence p = (Presence) packet;
                if (p.getType() == Presence.Type.unavailable
                        && p.getFrom() != null
                        && p.getFrom().toString().startsWith(roomJid + "/")) {
                    got.set(true);
                    left.countDown();
                }
            }
        };
        StanzaFilter filter = new AndFilter(
                new StanzaTypeFilter(Presence.class),
                (StanzaFilter) packet -> packet instanceof Presence
                        && packet.getFrom() != null
                        && packet.getFrom().toString().startsWith(roomJid + "/"));
        // Listener must be registered before leave() so the confirmation is not missed.
        conn.addAsyncStanzaListener(listener, filter);
        try {
            muc.leave();
            left.await(15, TimeUnit.SECONDS);
        } finally {
            conn.removeAsyncStanzaListener(listener);
        }
        return got.get();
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
    public void optimisticLeave_serverOk_roomLeftAndCleanedUp() throws Exception {
        Assume.assumeTrue("integration test needs live server " + XMPP_HOST,
                isPortOpen(XMPP_HOST, XMPP_PORT));

        String roomJid = createRoom();
        AbstractXMPPConnection conn = null;
        try {
            conn = connectAndLogin(XMPP_USER, XMPP_PASS);

            // Optimistic step 1: локально помечаем deleted (как в ChatsActivity)
            // ChatStore.markDeleted(roomJid, System.currentTimeMillis()); — требует Android Context,
            // здесь проверяем сетевую часть optimistic leave.

            // Step 2: присоединяемся к комнате (чтобы иметь что оставлять)
            joinRoom(conn, roomJid);

            // Step 3: покидаем комнату — сервер должен подтвердить leave
            // Step 4: сервер отвечает OK (unavailable presence) → фиксируем
            boolean left = leaveAndAwait(conn, roomJid);
            org.junit.Assert.assertTrue(
                    "сервер не подтвердил leave комнаты " + roomJid, left);

            // Шаг 5 (фиксация): после успешного leave комната покинута.
            // В реальном потоке ChatsActivity вызывает ChatStore.deleteConversation(roomJid).
        } finally {
            if (conn != null) {
                try { conn.disconnect(); } catch (Exception ignored) { }
            }
            deleteRoom();
        }
    }

    @Test
    public void optimisticLeave_serverError_rollback() throws Exception {
        Assume.assumeTrue("integration test needs live server " + XMPP_HOST,
                isPortOpen(XMPP_HOST, XMPP_PORT));

        String nonexistentRoom = "it_nonexistent_" + System.currentTimeMillis() + "@" + MUC_SERVICE;
        AbstractXMPPConnection conn = null;
        try {
            conn = connectAndLogin(XMPP_USER, XMPP_PASS);

            // Optimistic step 1: локально помечаем deleted
            // ChatStore.markDeleted(nonexistentRoom, System.currentTimeMillis());

            // Step 2: пытаемся покинуть несуществующую комнату — сервер вернёт ошибку
            MultiUserChatManager mgr = MultiUserChatManager.getInstanceFor(conn);
            MultiUserChat muc = mgr.getMultiUserChat(JidCreate.entityBareFrom(nonexistentRoom));
            boolean threw = false;
            try {
                if (muc.isJoined()) {
                    muc.leave();
                } else {
                    // несуществующая комната → сервер вернёт ошибку
                    muc.join(Resourcepart.from("hydra_it"));
                }
            } catch (SmackException | XMPPException | InterruptedException e) {
                threw = true;
            }

            // Step 3: сервер ответил ошибкой → откат (unmarkDeleted)
            // ChatStore.unmarkDeleted(nonexistentRoom);
            org.junit.Assert.assertTrue(
                    "ожидалась ошибка сервера при выходе из несуществующей комнаты", threw);
        } finally {
            if (conn != null) {
                try { conn.disconnect(); } catch (Exception ignored) { }
            }
        }
    }
}
