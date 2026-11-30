/*******************************************************************************
* Copyright (c) 2017 Microsoft Corporation and others.
* All rights reserved. This program and the accompanying materials
* are made available under the terms of the Eclipse Public License v1.0
* which accompanies this distribution, and is available at
* http://www.eclipse.org/legal/epl-v10.html
*
* Contributors:
*     Microsoft Corporation - initial API and implementation
*******************************************************************************/

package com.microsoft.java.debug.plugin.internal;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

import com.microsoft.java.debug.core.Configuration;
import com.microsoft.java.debug.core.adapter.IProviderContext;
import com.microsoft.java.debug.core.adapter.ProtocolServer;

public class JavaDebugServer implements IDebugServer {
    public static final String AUTH_HEADER_PREFIX = "JavaDebug-Auth: ";
    public static final String ALLOW_UNAUTHENTICATED_LOOPBACK_PROPERTY = "java.debug.allowUnauthenticatedLoopback";
    public static final int PROTOCOL_VERSION = 2;

    private static final Logger logger = Logger.getLogger(Configuration.LOGGER_NAME);
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final int AUTH_TOKEN_BYTES = 32;
    private static final int DEFAULT_ACCEPT_TIMEOUT_MS = 30_000;
    private static final int DEFAULT_HANDSHAKE_TIMEOUT_MS = 5_000;
    private static final int MAX_AUTH_FRAME_BYTES = 256;
    private static final int SESSION_BACKLOG = 8;
    private static final int MAX_CONCURRENT_TASKS = 128;
    private static final AtomicInteger THREAD_COUNTER = new AtomicInteger(1);

    private static JavaDebugServer singletonInstance;

    private final Supplier<IProviderContext> providerContextFactory;
    private final int acceptTimeoutMs;
    private final int handshakeTimeoutMs;
    private final int maxConcurrentTasks;
    private final Set<ServerSocket> pendingListeners = ConcurrentHashMap.newKeySet();
    private final Set<ActiveSession> activeSessions = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean stopped = new AtomicBoolean(false);
    private ExecutorService executor;

    private JavaDebugServer() {
        this(JdtProviderContextFactory::createProviderContext, DEFAULT_ACCEPT_TIMEOUT_MS, DEFAULT_HANDSHAKE_TIMEOUT_MS);
    }

    JavaDebugServer(Supplier<IProviderContext> providerContextFactory, int acceptTimeoutMs, int handshakeTimeoutMs) {
        this(providerContextFactory, acceptTimeoutMs, handshakeTimeoutMs, MAX_CONCURRENT_TASKS);
    }

    JavaDebugServer(
            Supplier<IProviderContext> providerContextFactory,
            int acceptTimeoutMs,
            int handshakeTimeoutMs,
            int maxConcurrentTasks) {
        this.providerContextFactory = providerContextFactory;
        this.acceptTimeoutMs = acceptTimeoutMs;
        this.handshakeTimeoutMs = handshakeTimeoutMs;
        this.maxConcurrentTasks = maxConcurrentTasks;
    }

    /**
     * Gets the single instance of JavaDebugServer.
     * @return the JavaDebugServer instance
     */
    public static synchronized JavaDebugServer getInstance() {
        if (singletonInstance == null) {
            singletonInstance = new JavaDebugServer();
        }
        return singletonInstance;
    }

    /**
     * Shuts down the singleton debug server if it has been initialized.
     */
    public static synchronized void shutdownInstance() {
        if (singletonInstance != null) {
            singletonInstance.stop();
            singletonInstance = null;
        }
    }

    /**
     * Starts an ephemeral loopback-only DAP session protected by a single-use 256-bit pre-DAP auth token.
     */
    @Override
    public Map<String, Object> startDebugSession() throws IOException {
        ensureRunning();
        String authToken = generateAuthToken();
        byte[] expectedHandshake = (AUTH_HEADER_PREFIX + authToken + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII);

        InetAddress bindAddress = resolveLoopbackAddress();
        ServerSocket sessionListener = new ServerSocket(0, SESSION_BACKLOG, bindAddress);
        pendingListeners.add(sessionListener);
        int port = sessionListener.getLocalPort();
        String host = bindAddress.getHostAddress();

        try {
            getOrCreateExecutor().execute(() -> acceptAuthenticatedClientLoop(sessionListener, expectedHandshake));
        } catch (RuntimeException ex) {
            pendingListeners.remove(sessionListener);
            closeQuietly(sessionListener);
            throw ex;
        }

        Map<String, Object> descriptor = new LinkedHashMap<>();
        descriptor.put("host", host);
        descriptor.put("port", port);
        descriptor.put("authToken", authToken);
        descriptor.put("protocolVersion", PROTOCOL_VERSION);
        return Collections.unmodifiableMap(descriptor);
    }

    /**
     * Starts a single-client ephemeral loopback-only DAP session without token authentication.
     * Intended strictly for explicit compatibility opt-in when {@link #ALLOW_UNAUTHENTICATED_LOOPBACK_PROPERTY} is enabled.
     */
    @Override
    public int startLegacyLoopbackSession() throws IOException {
        ensureRunning();
        InetAddress bindAddress = resolveLoopbackAddress();
        ServerSocket sessionListener = new ServerSocket(0, 1, bindAddress);
        pendingListeners.add(sessionListener);
        int port = sessionListener.getLocalPort();

        try {
            getOrCreateExecutor().execute(() -> acceptLegacySingleClient(sessionListener));
        } catch (RuntimeException ex) {
            pendingListeners.remove(sessionListener);
            closeQuietly(sessionListener);
            throw ex;
        }
        return port;
    }

    @Override
    public int getPort() {
        return -1;
    }

    @Override
    public void start() {
        ensureRunning();
    }

    @Override
    public synchronized void stop() {
        stopped.set(true);
        for (ServerSocket listener : pendingListeners) {
            closeQuietly(listener);
        }
        pendingListeners.clear();

        for (ActiveSession session : activeSessions) {
            session.close();
        }
        activeSessions.clear();

        if (this.executor != null) {
            this.executor.shutdownNow();
            this.executor = null;
        }
    }

    int getPendingListenerCount() {
        return pendingListeners.size();
    }

    int getActiveSessionCount() {
        return activeSessions.size();
    }

    private synchronized void ensureRunning() {
        stopped.set(false);
        getOrCreateExecutor();
    }

    private synchronized ExecutorService getOrCreateExecutor() {
        if (this.executor == null || this.executor.isShutdown()) {
            ThreadFactory threadFactory = runnable -> {
                Thread thread = new Thread(runnable, "Java Debug Session-" + THREAD_COUNTER.getAndIncrement());
                thread.setDaemon(true);
                return thread;
            };
            this.executor = new ThreadPoolExecutor(
                    0,
                    this.maxConcurrentTasks,
                    30L,
                    TimeUnit.SECONDS,
                    new SynchronousQueue<>(),
                    threadFactory);
        }
        return this.executor;
    }

    private void acceptAuthenticatedClientLoop(ServerSocket sessionListener, byte[] expectedHandshake) {
        AtomicBoolean claimed = new AtomicBoolean(false);
        Set<Socket> pendingCandidates = ConcurrentHashMap.newKeySet();
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(acceptTimeoutMs);
        try {
            while (!claimed.get() && !stopped.get() && !sessionListener.isClosed()) {
                long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
                if (remainingMs <= 0) {
                    break;
                }
                int waitMs = (int) Math.min(Integer.MAX_VALUE, Math.max(1L, remainingMs));
                Socket candidate;
                try {
                    sessionListener.setSoTimeout(waitMs);
                    candidate = sessionListener.accept();
                } catch (SocketTimeoutException timeoutEx) {
                    break;
                } catch (IOException acceptEx) {
                    if (!claimed.get() && !stopped.get() && !sessionListener.isClosed()) {
                        logger.log(Level.WARNING, String.format("Debug session accept failed: %s", acceptEx.toString()), acceptEx);
                    }
                    break;
                }

                if (candidate.getInetAddress() == null || !candidate.getInetAddress().isLoopbackAddress()) {
                    logger.warning("Rejected non-loopback debug connection from " + candidate.getInetAddress());
                    closeQuietly(candidate);
                    continue;
                }

                pendingCandidates.add(candidate);
                try {
                    getOrCreateExecutor().execute(() ->
                            handleAuthenticatedCandidate(sessionListener, candidate, expectedHandshake, claimed, pendingCandidates));
                } catch (RuntimeException rejectedEx) {
                    pendingCandidates.remove(candidate);
                    closeQuietly(candidate);
                }
            }
        } finally {
            pendingListeners.remove(sessionListener);
            closeQuietly(sessionListener);
            if (!claimed.get()) {
                for (Socket candidate : pendingCandidates) {
                    closeQuietly(candidate);
                }
                pendingCandidates.clear();
            }
        }
    }

    private void handleAuthenticatedCandidate(
            ServerSocket sessionListener,
            Socket candidate,
            byte[] expectedHandshake,
            AtomicBoolean claimed,
            Set<Socket> pendingCandidates) {
        boolean wonSession = false;
        try {
            candidate.setTcpNoDelay(true);
            candidate.setSoTimeout(handshakeTimeoutMs);
            if (!verifyAuthHandshake(candidate.getInputStream(), expectedHandshake)) {
                logger.warning("Rejected unauthenticated or invalid-token connection to Java Debug Server.");
                return;
            }
            if (!claimed.compareAndSet(false, true) || stopped.get()) {
                return;
            }
            wonSession = true;
            pendingCandidates.remove(candidate);
            pendingListeners.remove(sessionListener);
            closeQuietly(sessionListener);
            for (Socket other : pendingCandidates) {
                closeQuietly(other);
            }
            pendingCandidates.clear();

            candidate.setSoTimeout(0);
            runProtocolSession(candidate);
        } catch (IOException e) {
            if (wonSession && !stopped.get()) {
                logger.log(Level.SEVERE, String.format("Authenticated debug session failed: %s", e.toString()), e);
            }
        } finally {
            pendingCandidates.remove(candidate);
            if (!wonSession) {
                closeQuietly(candidate);
            }
        }
    }

    private void acceptLegacySingleClient(ServerSocket sessionListener) {
        Socket client = null;
        try {
            sessionListener.setSoTimeout(acceptTimeoutMs);
            client = sessionListener.accept();
            pendingListeners.remove(sessionListener);
            closeQuietly(sessionListener);
            if (client.getInetAddress() == null || !client.getInetAddress().isLoopbackAddress()) {
                logger.warning("Rejected non-loopback connection to legacy Java Debug Server.");
                closeQuietly(client);
                return;
            }
            client.setTcpNoDelay(true);
            client.setSoTimeout(0);
            runProtocolSession(client);
        } catch (SocketTimeoutException timeoutEx) {
            logger.warning("Timed out waiting for client connection on legacy loopback debug session.");
            closeQuietly(client);
        } catch (IOException e) {
            if (!stopped.get()) {
                logger.log(Level.WARNING, String.format("Legacy debug session socket error: %s", e.toString()), e);
            }
            closeQuietly(client);
        } finally {
            pendingListeners.remove(sessionListener);
            closeQuietly(sessionListener);
        }
    }

    private void runProtocolSession(Socket connection) {
        ActiveSession activeSession = null;
        try {
            ProtocolServer protocolServer = new ProtocolServer(
                    connection.getInputStream(),
                    connection.getOutputStream(),
                    providerContextFactory.get());
            activeSession = new ActiveSession(connection, protocolServer);
            activeSessions.add(activeSession);
            if (stopped.get()) {
                activeSession.close();
                return;
            }
            protocolServer.run();
        } catch (IOException e) {
            if (!stopped.get()) {
                logger.log(Level.SEVERE, String.format("Socket connection exception: %s", e.toString()), e);
            }
        } finally {
            if (activeSession != null) {
                activeSessions.remove(activeSession);
            }
            closeQuietly(connection);
            logger.info("Debug connection closed");
        }
    }

    static boolean verifyAuthHandshake(InputStream inputStream, byte[] expectedHandshake) throws IOException {
        ByteArrayOutputStream frameBuffer = new ByteArrayOutputStream(expectedHandshake.length);
        int state = 0;
        while (frameBuffer.size() < MAX_AUTH_FRAME_BYTES) {
            int nextByte = inputStream.read();
            if (nextByte < 0) {
                return false;
            }
            frameBuffer.write(nextByte);
            if (nextByte == '\r' && (state == 0 || state == 2)) {
                state++;
            } else if (nextByte == '\n' && (state == 1 || state == 3)) {
                state++;
                if (state == 4) {
                    return MessageDigest.isEqual(expectedHandshake, frameBuffer.toByteArray());
                }
            } else if (nextByte == '\r') {
                state = 1;
            } else {
                state = 0;
            }
        }
        return false;
    }

    private static String generateAuthToken() {
        byte[] randomBytes = new byte[AUTH_TOKEN_BYTES];
        SECURE_RANDOM.nextBytes(randomBytes);
        return HexFormat.of().formatHex(randomBytes);
    }

    private static InetAddress resolveLoopbackAddress() throws IOException {
        try {
            return InetAddress.getByName("127.0.0.1");
        } catch (IOException ex) {
            return InetAddress.getLoopbackAddress();
        }
    }

    private static void closeQuietly(Closeable closeable) {
        if (closeable != null) {
            try {
                closeable.close();
            } catch (IOException ex) {
                // ignore cleanup failure
            }
        }
    }

    private static final class ActiveSession {
        private final Socket socket;
        private final ProtocolServer protocolServer;

        ActiveSession(Socket socket, ProtocolServer protocolServer) {
            this.socket = socket;
            this.protocolServer = protocolServer;
        }

        void close() {
            protocolServer.stop();
            closeQuietly(socket);
        }
    }
}
