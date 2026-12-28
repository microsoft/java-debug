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
import java.util.concurrent.Semaphore;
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
    public static final String HANDSHAKE_TIMEOUT_PROPERTY = "java.debug.dap.handshakeTimeoutMs";
    public static final int PROTOCOL_VERSION = 2;
    static final int DEFAULT_HANDSHAKE_TIMEOUT_MS = 5_000;

    private static final Logger logger = Logger.getLogger(Configuration.LOGGER_NAME);
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final int AUTH_TOKEN_BYTES = 32;
    private static final int DEFAULT_ACCEPT_TIMEOUT_MS = 30_000;
    private static final int MAX_AUTH_FRAME_BYTES = 256;
    private static final int SESSION_BACKLOG = 8;
    private static final int DEFAULT_MAX_CONCURRENT_LISTENERS = 64;
    private static final int DEFAULT_MAX_CONCURRENT_HANDSHAKES = 64;
    private static final int DEFAULT_MAX_CANDIDATES_PER_LISTENER = 8;
    private static final int DEFAULT_MAX_CONCURRENT_SESSIONS = 128;
    private static final AtomicInteger THREAD_COUNTER = new AtomicInteger(1);

    private static JavaDebugServer singletonInstance;

    private final Supplier<IProviderContext> providerContextFactory;
    private final int acceptTimeoutMs;
    private final int handshakeTimeoutMs;
    private final int maxConcurrentListeners;
    private final int maxConcurrentHandshakes;
    private final int maxCandidatesPerListener;
    private final int maxConcurrentSessions;
    private final Set<ServerSocket> pendingListeners = ConcurrentHashMap.newKeySet();
    private final Set<ActiveSession> activeSessions = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean stopped = new AtomicBoolean(false);
    private ExecutorService listenerExecutor;
    private ExecutorService handshakeExecutor;
    private ExecutorService sessionExecutor;

    private JavaDebugServer() {
        this(JdtProviderContextFactory::createProviderContext, DEFAULT_ACCEPT_TIMEOUT_MS, 0);
    }

    JavaDebugServer(Supplier<IProviderContext> providerContextFactory, int acceptTimeoutMs, int handshakeTimeoutMs) {
        this(
                providerContextFactory,
                acceptTimeoutMs,
                handshakeTimeoutMs,
                DEFAULT_MAX_CONCURRENT_LISTENERS,
                DEFAULT_MAX_CONCURRENT_HANDSHAKES,
                DEFAULT_MAX_CANDIDATES_PER_LISTENER,
                DEFAULT_MAX_CONCURRENT_SESSIONS);
    }

    JavaDebugServer(
            Supplier<IProviderContext> providerContextFactory,
            int acceptTimeoutMs,
            int handshakeTimeoutMs,
            int maxConcurrentListeners) {
        this(
                providerContextFactory,
                acceptTimeoutMs,
                handshakeTimeoutMs,
                maxConcurrentListeners,
                DEFAULT_MAX_CONCURRENT_HANDSHAKES,
                DEFAULT_MAX_CANDIDATES_PER_LISTENER,
                DEFAULT_MAX_CONCURRENT_SESSIONS);
    }

    JavaDebugServer(
            Supplier<IProviderContext> providerContextFactory,
            int acceptTimeoutMs,
            int handshakeTimeoutMs,
            int maxConcurrentListeners,
            int maxConcurrentHandshakes,
            int maxCandidatesPerListener,
            int maxConcurrentSessions) {
        this.providerContextFactory = providerContextFactory;
        this.acceptTimeoutMs = acceptTimeoutMs;
        this.handshakeTimeoutMs = handshakeTimeoutMs;
        this.maxConcurrentListeners = maxConcurrentListeners;
        this.maxConcurrentHandshakes = maxConcurrentHandshakes;
        this.maxCandidatesPerListener = maxCandidatesPerListener;
        this.maxConcurrentSessions = maxConcurrentSessions;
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
            getOrCreateListenerExecutor().execute(() -> acceptAuthenticatedClientLoop(sessionListener, expectedHandshake));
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
            getOrCreateListenerExecutor().execute(() -> acceptLegacySingleClient(sessionListener));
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

        shutdownExecutor(this.listenerExecutor);
        this.listenerExecutor = null;
        shutdownExecutor(this.handshakeExecutor);
        this.handshakeExecutor = null;
        shutdownExecutor(this.sessionExecutor);
        this.sessionExecutor = null;
    }

    int getPendingListenerCount() {
        return pendingListeners.size();
    }

    int getActiveSessionCount() {
        return activeSessions.size();
    }

    private synchronized void ensureRunning() {
        stopped.set(false);
        getOrCreateListenerExecutor();
        getOrCreateHandshakeExecutor();
        getOrCreateSessionExecutor();
    }

    private synchronized ExecutorService getOrCreateListenerExecutor() {
        if (this.listenerExecutor == null || this.listenerExecutor.isShutdown()) {
            this.listenerExecutor = createBoundedExecutor("Java Debug Listener-", this.maxConcurrentListeners);
        }
        return this.listenerExecutor;
    }

    private synchronized ExecutorService getOrCreateHandshakeExecutor() {
        if (this.handshakeExecutor == null || this.handshakeExecutor.isShutdown()) {
            this.handshakeExecutor = createBoundedExecutor("Java Debug Handshake-", this.maxConcurrentHandshakes);
        }
        return this.handshakeExecutor;
    }

    private synchronized ExecutorService getOrCreateSessionExecutor() {
        if (this.sessionExecutor == null || this.sessionExecutor.isShutdown()) {
            this.sessionExecutor = createBoundedExecutor("Java Debug Session-", this.maxConcurrentSessions);
        }
        return this.sessionExecutor;
    }

    private static ExecutorService createBoundedExecutor(String threadPrefix, int maxThreads) {
        ThreadFactory threadFactory = runnable -> {
            Thread thread = new Thread(runnable, threadPrefix + THREAD_COUNTER.getAndIncrement());
            thread.setDaemon(true);
            return thread;
        };
        return new ThreadPoolExecutor(
                0,
                maxThreads,
                30L,
                TimeUnit.SECONDS,
                new SynchronousQueue<>(),
                threadFactory);
    }

    private static void shutdownExecutor(ExecutorService pool) {
        if (pool != null) {
            pool.shutdownNow();
        }
    }

    private void acceptAuthenticatedClientLoop(ServerSocket sessionListener, byte[] expectedHandshake) {
        Semaphore candidateSlots = new Semaphore(maxCandidatesPerListener);
        AtomicBoolean claimed = new AtomicBoolean(false);
        Set<Socket> pendingCandidates = ConcurrentHashMap.newKeySet();
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(acceptTimeoutMs);
        try {
            while (!claimed.get() && !stopped.get() && !sessionListener.isClosed()) {
                long remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0) {
                    break;
                }
                long acquireWaitMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNanos));
                boolean acquired;
                try {
                    acquired = candidateSlots.tryAcquire(acquireWaitMs, TimeUnit.MILLISECONDS);
                } catch (InterruptedException interruptedEx) {
                    Thread.currentThread().interrupt();
                    break;
                }
                if (!acquired) {
                    break;
                }
                if (claimed.get() || stopped.get() || sessionListener.isClosed()) {
                    candidateSlots.release();
                    break;
                }

                remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0) {
                    candidateSlots.release();
                    break;
                }
                int waitMs = (int) Math.min(Integer.MAX_VALUE, Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNanos)));
                Socket candidate;
                try {
                    sessionListener.setSoTimeout(waitMs);
                    candidate = sessionListener.accept();
                } catch (SocketTimeoutException timeoutEx) {
                    candidateSlots.release();
                    break;
                } catch (IOException acceptEx) {
                    candidateSlots.release();
                    if (!claimed.get() && !stopped.get() && !sessionListener.isClosed()) {
                        logger.log(Level.WARNING, String.format("Debug session accept failed: %s", acceptEx.toString()), acceptEx);
                    }
                    break;
                }

                if (candidate.getInetAddress() == null || !candidate.getInetAddress().isLoopbackAddress()) {
                    logger.warning("Rejected non-loopback debug connection from " + candidate.getInetAddress());
                    closeQuietly(candidate);
                    candidateSlots.release();
                    continue;
                }

                pendingCandidates.add(candidate);
                if (claimed.get() || stopped.get()) {
                    pendingCandidates.remove(candidate);
                    closeQuietly(candidate);
                    candidateSlots.release();
                    break;
                }
                try {
                    getOrCreateHandshakeExecutor().execute(() ->
                            handleAuthenticatedCandidate(
                                    sessionListener,
                                    candidate,
                                    expectedHandshake,
                                    claimed,
                                    pendingCandidates,
                                    candidateSlots));
                } catch (RuntimeException rejectedEx) {
                    pendingCandidates.remove(candidate);
                    closeQuietly(candidate);
                    candidateSlots.release();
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
            Set<Socket> pendingCandidates,
            Semaphore candidateSlots) {
        boolean handedOffToSession = false;
        boolean permitReleased = false;
        try {
            if (claimed.get() || stopped.get()) {
                return;
            }
            candidate.setTcpNoDelay(true);
            if (!verifyAuthHandshake(candidate, expectedHandshake, effectiveHandshakeTimeoutMs())) {
                logger.warning("Rejected unauthenticated or invalid-token connection to Java Debug Server.");
                return;
            }
            if (!claimed.compareAndSet(false, true) || stopped.get()) {
                return;
            }
            pendingCandidates.remove(candidate);
            pendingListeners.remove(sessionListener);
            closeQuietly(sessionListener);
            for (Socket other : pendingCandidates) {
                closeQuietly(other);
            }
            pendingCandidates.clear();

            candidate.setSoTimeout(0);
            candidateSlots.release();
            permitReleased = true;

            getOrCreateSessionExecutor().execute(() -> runProtocolSession(candidate));
            handedOffToSession = true;
        } catch (IOException | RuntimeException e) {
            if (claimed.get() && !stopped.get()) {
                logger.log(Level.SEVERE, String.format("Authenticated debug session failed: %s", e.toString()), e);
            }
        } finally {
            pendingCandidates.remove(candidate);
            if (!permitReleased) {
                candidateSlots.release();
            }
            if (!handedOffToSession) {
                closeQuietly(candidate);
            }
        }
    }

    private void acceptLegacySingleClient(ServerSocket sessionListener) {
        Socket client = null;
        boolean handedOffToSession = false;
        try {
            sessionListener.setSoTimeout(acceptTimeoutMs);
            client = sessionListener.accept();
            pendingListeners.remove(sessionListener);
            closeQuietly(sessionListener);
            if (client.getInetAddress() == null || !client.getInetAddress().isLoopbackAddress()) {
                logger.warning("Rejected non-loopback connection to legacy Java Debug Server.");
                return;
            }
            client.setTcpNoDelay(true);
            client.setSoTimeout(0);
            Socket acceptedClient = client;
            getOrCreateSessionExecutor().execute(() -> runProtocolSession(acceptedClient));
            handedOffToSession = true;
        } catch (SocketTimeoutException timeoutEx) {
            logger.warning("Timed out waiting for client connection on legacy loopback debug session.");
        } catch (IOException | RuntimeException e) {
            if (!stopped.get()) {
                logger.log(Level.WARNING, String.format("Legacy debug session socket error: %s", e.toString()), e);
            }
        } finally {
            pendingListeners.remove(sessionListener);
            closeQuietly(sessionListener);
            if (!handedOffToSession) {
                closeQuietly(client);
            }
        }
    }

    private void runProtocolSession(Socket connection) {
        ActiveSession activeSession = null;
        try {
            McpEndpoint mcpEndpoint = McpEndpoint.getCurrent();
            ProtocolServer protocolServer = mcpEndpoint == null
                    ? new ProtocolServer(connection.getInputStream(), connection.getOutputStream(), providerContextFactory.get())
                    : mcpEndpoint.createProtocolServer(connection, providerContextFactory.get());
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

    static int resolveHandshakeTimeoutMs() {
        Integer configured = Integer.getInteger(HANDSHAKE_TIMEOUT_PROPERTY);
        if (configured != null && configured > 0) {
            return configured;
        }
        return DEFAULT_HANDSHAKE_TIMEOUT_MS;
    }

    private int effectiveHandshakeTimeoutMs() {
        return handshakeTimeoutMs > 0 ? handshakeTimeoutMs : resolveHandshakeTimeoutMs();
    }

    static boolean verifyAuthHandshake(Socket candidate, byte[] expectedHandshake, int handshakeTimeoutMs) throws IOException {
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(handshakeTimeoutMs);
        return verifyAuthHandshake(
                candidate.getInputStream(),
                expectedHandshake,
                deadlineNanos,
                candidate::setSoTimeout);
    }

    static boolean verifyAuthHandshake(InputStream inputStream, byte[] expectedHandshake) throws IOException {
        return verifyAuthHandshake(inputStream, expectedHandshake, Long.MAX_VALUE, timeout -> {
            // Stream-only unit helper has no socket timeout hook.
        });
    }

    private static boolean verifyAuthHandshake(
            InputStream inputStream,
            byte[] expectedHandshake,
            long deadlineNanos,
            SocketTimeoutUpdater timeoutUpdater) throws IOException {
        ByteArrayOutputStream frameBuffer = new ByteArrayOutputStream(expectedHandshake.length);
        int state = 0;
        while (frameBuffer.size() < MAX_AUTH_FRAME_BYTES) {
            if (deadlineNanos != Long.MAX_VALUE) {
                long remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0) {
                    return false;
                }
                int remainingMs = (int) Math.max(1L, Math.min(Integer.MAX_VALUE, TimeUnit.NANOSECONDS.toMillis(remainingNanos)));
                timeoutUpdater.setSoTimeout(remainingMs);
            }
            int nextByte;
            try {
                nextByte = inputStream.read();
            } catch (SocketTimeoutException timeoutEx) {
                return false;
            }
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

    @FunctionalInterface
    private interface SocketTimeoutUpdater {
        void setSoTimeout(int timeoutMs) throws IOException;
    }

    static String generateAuthToken() {
        byte[] randomBytes = new byte[AUTH_TOKEN_BYTES];
        SECURE_RANDOM.nextBytes(randomBytes);
        return HexFormat.of().formatHex(randomBytes);
    }

    static InetAddress resolveLoopbackAddress() throws IOException {
        try {
            return InetAddress.getByName("127.0.0.1");
        } catch (IOException ex) {
            return InetAddress.getLoopbackAddress();
        }
    }

    static void closeQuietly(Closeable closeable) {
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
