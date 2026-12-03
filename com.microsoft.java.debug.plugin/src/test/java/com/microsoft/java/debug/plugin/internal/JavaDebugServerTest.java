/*******************************************************************************
 * Copyright (c) 2026 Microsoft Corporation and others.
 * All rights reserved. This program and the accompanying materials
 * are made available under the terms of the Eclipse Public License v1.0
 * which accompanies this distribution, and is available at
 * http://www.eclipse.org/legal/epl-v10.html
 *
 * Contributors:
 *     Microsoft Corporation - initial API and implementation
 *******************************************************************************/

package com.microsoft.java.debug.plugin.internal;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.microsoft.java.debug.core.DebugException;

public class JavaDebugServerTest {
    private JavaDebugServer server;

    @Before
    public void setUp() {
        server = new JavaDebugServer(JdtProviderContextFactory::createProviderContext, 2_000, 500);
    }

    @After
    public void tearDown() {
        if (server != null) {
            server.stop();
        }
        System.clearProperty(JavaDebugServer.ALLOW_UNAUTHENTICATED_LOOPBACK_PROPERTY);
        System.clearProperty(JavaDebugServer.HANDSHAKE_TIMEOUT_PROPERTY);
    }

    @Test
    public void rejectsUnauthenticatedRawDapConnectionAndStillAcceptsValidClient() throws Exception {
        Map<String, Object> descriptor = server.startDebugSession();
        String host = (String) descriptor.get("host");
        int port = ((Number) descriptor.get("port")).intValue();
        String authToken = (String) descriptor.get("authToken");

        assertEquals("127.0.0.1", host);
        assertTrue(port > 0);
        assertNotNull(authToken);
        assertEquals(64, authToken.length());

        // 1. Rogue unauthenticated client sends raw DAP initialize without token.
        byte[] rawInit = buildDapFrame("{\"seq\":1,\"type\":\"request\",\"command\":\"initialize\",\"arguments\":{}}");
        sendAndAssertRejectedWithoutResponse(host, port, rawInit);

        // 2. Rogue stalled scanner holds an open socket without sending anything.
        try (Socket stalledScanner = new Socket()) {
            stalledScanner.connect(new InetSocketAddress(host, port), 1_000);

            // 3. Legitimate client connects concurrently with auth header + initialize in one write.
            try (Socket validClient = new Socket()) {
                validClient.connect(new InetSocketAddress(host, port), 1_000);
                validClient.setSoTimeout(2_000);

                byte[] authBytes = (JavaDebugServer.AUTH_HEADER_PREFIX + authToken + "\r\n\r\n")
                        .getBytes(StandardCharsets.US_ASCII);
                byte[] initFrame = buildDapFrame(
                        "{\"seq\":1,\"type\":\"request\",\"command\":\"initialize\",\"arguments\":{\"adapterID\":\"java\"}}");
                byte[] disconnectFrame = buildDapFrame(
                        "{\"seq\":2,\"type\":\"request\",\"command\":\"disconnect\",\"arguments\":{}}");

                OutputStream out = validClient.getOutputStream();
                ByteArrayOutputStream combined = new ByteArrayOutputStream();
                combined.write(authBytes);
                combined.write(initFrame);
                out.write(combined.toByteArray());
                out.flush();

                String firstMessage = readSingleDapBody(validClient.getInputStream());
                assertTrue("Expected initialize response/event, got: " + firstMessage,
                        firstMessage.contains("\"initialize\"") || firstMessage.contains("\"initialized\""));

                // Verify serverSocket closed immediately: even replaying the valid token on a 2nd connection fails.
                assertPortClosed(host, port);

                out.write(disconnectFrame);
                out.flush();
            }
        }
    }

    @Test
    public void closesUnusedSessionListenerAfterAcceptTimeout() throws Exception {
        JavaDebugServer shortServer = new JavaDebugServer(JdtProviderContextFactory::createProviderContext, 250, 150);
        try {
            Map<String, Object> descriptor = shortServer.startDebugSession();
            int port = ((Number) descriptor.get("port")).intValue();
            Thread.sleep(500);
            assertEquals(0, shortServer.getPendingListenerCount());
            assertPortClosed("127.0.0.1", port);
        } finally {
            shortServer.stop();
        }
    }

    @Test
    public void closesListenerWhenExecutorSubmissionIsRejected() throws Exception {
        JavaDebugServer singleSlotServer = new JavaDebugServer(
                JdtProviderContextFactory::createProviderContext, 5_000, 1_000, 1);
        try {
            singleSlotServer.startDebugSession();
            assertEquals(1, singleSlotServer.getPendingListenerCount());

            try {
                singleSlotServer.startDebugSession();
                fail("Expected RejectedExecutionException when executor capacity is saturated.");
            } catch (RejectedExecutionException expected) {
                assertEquals(1, singleSlotServer.getPendingListenerCount());
            }

            try {
                singleSlotServer.startLegacyLoopbackSession();
                fail("Expected RejectedExecutionException when legacy submission is saturated.");
            } catch (RejectedExecutionException expected) {
                assertEquals(1, singleSlotServer.getPendingListenerCount());
            }
        } finally {
            singleSlotServer.stop();
        }
    }

    @Test
    public void enforcesAbsoluteAuthHandshakeDeadlineAgainstSlowDripClient() throws Exception {
        JavaDebugServer deadlineServer = new JavaDebugServer(
                JdtProviderContextFactory::createProviderContext, 5_000, 200);
        try {
            Map<String, Object> descriptor = deadlineServer.startDebugSession();
            String host = (String) descriptor.get("host");
            int port = ((Number) descriptor.get("port")).intValue();
            String authToken = (String) descriptor.get("authToken");

            long startNanos = System.nanoTime();
            try (Socket slowClient = new Socket()) {
                slowClient.connect(new InetSocketAddress(host, port), 1_000);
                slowClient.setSoTimeout(1_000);
                byte[] authBytes = (JavaDebugServer.AUTH_HEADER_PREFIX + authToken + "\r\n\r\n")
                        .getBytes(StandardCharsets.US_ASCII);
                try {
                    for (byte b : authBytes) {
                        slowClient.getOutputStream().write(b);
                        slowClient.getOutputStream().flush();
                        Thread.sleep(60);
                    }
                } catch (SocketException ignored) {
                    // Expected once server closes socket at absolute handshake deadline.
                }
                try {
                    int next = slowClient.getInputStream().read();
                    assertEquals(-1, next);
                } catch (SocketException ignored) {
                    // Expected TCP RST on platforms with unread bytes buffered.
                }
            }
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            assertTrue("Expected slow-drip auth handshake to fail near 200ms, took " + elapsedMs + "ms",
                    elapsedMs < 1_200);

            // Listener is still open within its 5s accept window and accepts a fast valid client.
            authenticateAndDisconnect(host, port, authToken);
        } finally {
            deadlineServer.stop();
        }
    }

    @Test
    public void stalledClientsOnOneSessionCannotStarveOtherSessionsOrPool() throws Exception {
        JavaDebugServer isolatedServer = new JavaDebugServer(
                JdtProviderContextFactory::createProviderContext, 5_000, 1_500, 4, 4, 2, 4);
        List<Socket> stalledSockets = new ArrayList<>();
        try {
            Map<String, Object> floodedSession = isolatedServer.startDebugSession();
            String host1 = (String) floodedSession.get("host");
            int port1 = ((Number) floodedSession.get("port")).intValue();

            // Open more stalled sockets on session 1 than both per-listener (2) and total handshake (4) caps.
            for (int i = 0; i < 5; i++) {
                Socket s = new Socket();
                s.connect(new InetSocketAddress(host1, port1), 1_000);
                stalledSockets.add(s);
            }
            Thread.sleep(100);

            // Creating and authenticating an unrelated session 2 must still succeed without starvation.
            Map<String, Object> healthySession = isolatedServer.startDebugSession();
            authenticateAndDisconnect(
                    (String) healthySession.get("host"),
                    ((Number) healthySession.get("port")).intValue(),
                    (String) healthySession.get("authToken"));
        } finally {
            for (Socket s : stalledSockets) {
                try {
                    s.close();
                } catch (IOException ignored) {
                    // Ignore
                }
            }
            isolatedServer.stop();
        }
    }

    @Test
    public void saturatingPendingListenersDoesNotStarveAuthenticationOfExistingSessions() throws Exception {
        JavaDebugServer cappedServer = new JavaDebugServer(
                JdtProviderContextFactory::createProviderContext, 5_000, 1_500, 2, 4, 2, 4);
        try {
            Map<String, Object> s1 = cappedServer.startDebugSession();
            Map<String, Object> s2 = cappedServer.startDebugSession();
            assertEquals(2, cappedServer.getPendingListenerCount());

            try {
                cappedServer.startDebugSession();
                fail("Expected RejectedExecutionException when listener pool is full.");
            } catch (RejectedExecutionException expected) {
                assertEquals(2, cappedServer.getPendingListenerCount());
            }

            // Even with listener pool 100% full before connecting, both pending sessions authenticate cleanly.
            authenticateAndDisconnect(
                    (String) s1.get("host"),
                    ((Number) s1.get("port")).intValue(),
                    (String) s1.get("authToken"));
            authenticateAndDisconnect(
                    (String) s2.get("host"),
                    ((Number) s2.get("port")).intValue(),
                    (String) s2.get("authToken"));
        } finally {
            cappedServer.stop();
        }
    }

    @Test
    public void legacyZeroArgStartSessionIsDisabledByDefault() throws Exception {
        try {
            JavaDebugDelegateCommandHandler.startDebugSession(Collections.emptyList());
            fail("Expected DebugException when calling startDebugSession without protocolVersion >= 2.");
        } catch (DebugException ex) {
            assertTrue(ex.getMessage().contains("disabled"));
        }
    }

    @Test
    public void protocolVersionTwoCommandReturnsAuthenticatedSessionMap() throws Exception {
        Object result = JavaDebugDelegateCommandHandler.startDebugSession(
                Collections.singletonList("{\"protocolVersion\":2}"));
        try {
            assertTrue(result instanceof Map<?, ?>);
            Map<?, ?> map = (Map<?, ?>) result;
            assertEquals(2, ((Number) map.get("protocolVersion")).intValue());
            assertEquals(64, ((String) map.get("authToken")).length());
            assertTrue(((Number) map.get("port")).intValue() > 0);
        } finally {
            JavaDebugServer.shutdownInstance();
        }
    }

    @Test
    public void resolvesAuthHandshakeTimeoutFromSystemPropertyWithFallback() {
        System.clearProperty(JavaDebugServer.HANDSHAKE_TIMEOUT_PROPERTY);
        assertEquals(JavaDebugServer.DEFAULT_HANDSHAKE_TIMEOUT_MS, JavaDebugServer.resolveHandshakeTimeoutMs());

        System.setProperty(JavaDebugServer.HANDSHAKE_TIMEOUT_PROPERTY, "12345");
        assertEquals(12_345, JavaDebugServer.resolveHandshakeTimeoutMs());

        System.setProperty(JavaDebugServer.HANDSHAKE_TIMEOUT_PROPERTY, "0");
        assertEquals(JavaDebugServer.DEFAULT_HANDSHAKE_TIMEOUT_MS, JavaDebugServer.resolveHandshakeTimeoutMs());

        System.setProperty(JavaDebugServer.HANDSHAKE_TIMEOUT_PROPERTY, "-100");
        assertEquals(JavaDebugServer.DEFAULT_HANDSHAKE_TIMEOUT_MS, JavaDebugServer.resolveHandshakeTimeoutMs());

        System.setProperty(JavaDebugServer.HANDSHAKE_TIMEOUT_PROPERTY, "not-a-number");
        assertEquals(JavaDebugServer.DEFAULT_HANDSHAKE_TIMEOUT_MS, JavaDebugServer.resolveHandshakeTimeoutMs());
    }

    @Test
    public void appliesAuthHandshakeTimeoutSystemPropertyOverrideWhenUsingDefaultTimeout() throws Exception {
        System.setProperty(JavaDebugServer.HANDSHAKE_TIMEOUT_PROPERTY, "200");
        JavaDebugServer dynamicTimeoutServer = new JavaDebugServer(
                JdtProviderContextFactory::createProviderContext, 5_000, 0);
        try {
            Map<String, Object> descriptor = dynamicTimeoutServer.startDebugSession();
            String host = (String) descriptor.get("host");
            int port = ((Number) descriptor.get("port")).intValue();
            String authToken = (String) descriptor.get("authToken");

            long startNanos = System.nanoTime();
            try (Socket stalledClient = new Socket()) {
                stalledClient.connect(new InetSocketAddress(host, port), 1_000);
                stalledClient.setSoTimeout(1_500);
                int read = stalledClient.getInputStream().read();
                assertEquals(-1, read);
            } catch (SocketException ignored) {
                // Expected TCP RST on platforms with unread bytes.
            }
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            assertTrue("Expected auth handshake property override near 200ms, took " + elapsedMs + "ms",
                    elapsedMs < 1_200);

            authenticateAndDisconnect(host, port, authToken);
        } finally {
            dynamicTimeoutServer.stop();
        }
    }

    private static void authenticateAndDisconnect(String host, int port, String authToken) throws IOException {
        try (Socket validClient = new Socket()) {
            validClient.connect(new InetSocketAddress(host, port), 1_000);
            validClient.setSoTimeout(2_000);

            byte[] authBytes = (JavaDebugServer.AUTH_HEADER_PREFIX + authToken + "\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII);
            byte[] initFrame = buildDapFrame(
                    "{\"seq\":1,\"type\":\"request\",\"command\":\"initialize\",\"arguments\":{\"adapterID\":\"java\"}}");
            byte[] disconnectFrame = buildDapFrame(
                    "{\"seq\":2,\"type\":\"request\",\"command\":\"disconnect\",\"arguments\":{}}");

            OutputStream out = validClient.getOutputStream();
            ByteArrayOutputStream combined = new ByteArrayOutputStream();
            combined.write(authBytes);
            combined.write(initFrame);
            out.write(combined.toByteArray());
            out.flush();

            String firstMessage = readSingleDapBody(validClient.getInputStream());
            assertTrue("Expected initialize response/event, got: " + firstMessage,
                    firstMessage.contains("\"initialize\"") || firstMessage.contains("\"initialized\""));

            out.write(disconnectFrame);
            out.flush();
        }
    }

    private static void sendAndAssertRejectedWithoutResponse(String host, int port, byte[] payload) throws IOException {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), 1_000);
            socket.setSoTimeout(1_000);
            try {
                socket.getOutputStream().write(payload);
                socket.getOutputStream().flush();
            } catch (SocketException ignored) {
                // Server may reset the socket immediately once the invalid prefix is detected.
            }
            try {
                int read = socket.getInputStream().read();
                assertEquals("Unauthenticated socket must be closed without emitting any DAP response.", -1, read);
            } catch (SocketException expectedReset) {
                // Closing a socket with unread bytes in SO_RCVBUF sends TCP RST on BSD/macOS.
            }
        }
    }

    private static void assertPortClosed(String host, int port) throws InterruptedException {
        for (int attempt = 0; attempt < 10; attempt++) {
            try (Socket replay = new Socket()) {
                replay.connect(new InetSocketAddress(host, port), 200);
                Thread.sleep(50);
            } catch (ConnectException expected) {
                return;
            } catch (IOException other) {
                return;
            }
        }
        fail("Expected session ServerSocket on port " + port + " to be closed.");
    }

    private static byte[] buildDapFrame(String json) {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        byte[] header = ("Content-Length: " + body.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
        byte[] full = new byte[header.length + body.length];
        System.arraycopy(header, 0, full, 0, header.length);
        System.arraycopy(body, 0, full, header.length, body.length);
        return full;
    }

    private static String readSingleDapBody(InputStream in) throws IOException {
        ByteArrayOutputStream headerBuf = new ByteArrayOutputStream();
        int state = 0;
        while (state < 4) {
            int b = in.read();
            if (b < 0) {
                throw new IOException("Unexpected EOF while reading DAP response header.");
            }
            headerBuf.write(b);
            if (b == '\r' && (state == 0 || state == 2)) {
                state++;
            } else if (b == '\n' && (state == 1 || state == 3)) {
                state++;
            } else if (b == '\r') {
                state = 1;
            } else {
                state = 0;
            }
        }
        String header = headerBuf.toString(StandardCharsets.US_ASCII);
        String prefix = "Content-Length: ";
        int idx = header.indexOf(prefix);
        int end = header.indexOf("\r\n", idx);
        int length = Integer.parseInt(header.substring(idx + prefix.length(), end).trim());
        byte[] body = in.readNBytes(length);
        return new String(body, StandardCharsets.UTF_8);
    }
}
