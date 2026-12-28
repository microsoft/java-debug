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

import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.IPath;
import org.eclipse.jdt.ls.core.internal.JDTEnvironmentUtils;
import org.eclipse.jdt.ls.core.internal.JavaLanguageServerPlugin;
import org.osgi.framework.FrameworkUtil;

import com.google.gson.JsonObject;
import com.microsoft.java.debug.core.Configuration;
import com.microsoft.java.debug.core.adapter.IProviderContext;
import com.microsoft.java.debug.core.adapter.ProtocolServer;
import com.microsoft.java.debug.core.adapter.sharing.SharedProtocolServer;
import com.microsoft.java.debug.core.protocol.JsonUtils;

/**
 * Lets MCP servers, and through them AI agents, work with the debug sessions of this process. It listens on the loopback interface only, and a
 * client has to know the token that is in the {@link McpDiscoveryFile}. It is off unless jdt.ls runs with {@code -Djava.debug.mcp.enabled=true}.
 */
final class McpEndpoint {
    static final int PROTOCOL_VERSION = 1;

    private static final Logger logger = Logger.getLogger(Configuration.LOGGER_NAME);
    private static final int MAX_CONNECTIONS = 16;
    private static final int RETRY_DELAY_MS = 1_000;
    /** A program that does not end by itself is killed after 5 seconds, see SharedSession. */
    private static final int STOP_TIMEOUT_MS = 6_000;
    private static final AtomicInteger THREAD_COUNT = new AtomicInteger();

    private static volatile McpEndpoint current;

    private final long startTime = System.currentTimeMillis();
    private final McpDiscoveryFile discoveryFile;
    private final McpSessions sessions = new McpSessions();
    private final Set<McpConnection> connections = ConcurrentHashMap.newKeySet();
    private final ExecutorService executor = Executors.newCachedThreadPool(McpEndpoint::createThread);
    private final Thread shutdownHook = new Thread(this::stop, "Java Debug MCP shutdown");
    private ServerSocket listener;
    private boolean stopped;

    private McpEndpoint(Path directory) {
        this.discoveryFile = new McpDiscoveryFile(directory, startTime);
    }

    /**
     * Starts the endpoint if the user wants it. It doesn't throw, because debugging must work without it as well.
     */
    static void startIfEnabled() {
        if (!Boolean.getBoolean("java.debug.mcp.enabled") || JDTEnvironmentUtils.isSyntaxServer()) {
            return;
        }
        try {
            start(McpDiscoveryFile.getDefaultDirectory());
        } catch (RuntimeException e) {
            logger.log(Level.WARNING, "Failed to start the MCP endpoint: " + e, e);
        }
    }

    static McpEndpoint start(Path directory) {
        McpEndpoint endpoint = new McpEndpoint(directory);
        current = endpoint;
        // The user is waiting for a debug session, and the home directory may be on a slow drive.
        endpoint.executor.execute(endpoint::listen);
        return endpoint;
    }

    /**
     * Stops the endpoint if it runs. Debug sessions that were started through it end.
     */
    static void stopCurrent() {
        McpEndpoint endpoint = current;
        if (endpoint != null) {
            endpoint.stop();
        }
    }

    /**
     * Gets the running endpoint, or null if it is off.
     */
    static McpEndpoint getCurrent() {
        return current;
    }

    /**
     * Creates the server for a DAP client. Its debug session can be seen by the clients of this endpoint as long as the server runs.
     */
    ProtocolServer createProtocolServer(Socket dapClient, IProviderContext providers) throws IOException {
        return new SharedProtocolServer(dapClient.getInputStream(), dapClient.getOutputStream(), providers) {
            @Override
            public void run() {
                sessions.add(getSession());
                super.run();
            }
        };
    }

    McpSessions getSessions() {
        return sessions;
    }

    ExecutorService getExecutor() {
        return executor;
    }

    static String getServerVersion() {
        return FrameworkUtil.getBundle(McpEndpoint.class).getVersion().toString();
    }

    /**
     * Gets the folders that are open in the editor.
     */
    static List<IPath> getWorkspaceFolders() {
        Collection<IPath> folders = JavaLanguageServerPlugin.getPreferencesManager().getPreferences().getRootPaths();
        // If no folder is open, jdt.ls takes the directory of its own data instead.
        IPath dataDirectory = ResourcesPlugin.getWorkspace().getRoot().getLocation();
        return folders == null ? List.of() : folders.stream().filter(folder -> !folder.equals(dataDirectory)).toList();
    }

    private void listen() {
        String token = JavaDebugServer.generateAuthToken();
        try {
            open(token);
        } catch (IOException | RuntimeException e) {
            logger.log(Level.WARNING, "AI agents can't use the debugger, because the MCP endpoint could not be opened: " + e, e);
            stop();
            return;
        }

        byte[] handshake = (JavaDebugServer.AUTH_HEADER_PREFIX + token + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
        // Whoever does not know the token can take one of these places for a few seconds, but not one of the real connections.
        Semaphore handshakeSlots = new Semaphore(MAX_CONNECTIONS);
        while (!isStopped()) {
            handshakeSlots.acquireUninterruptibly();
            try {
                Socket client = listener.accept();
                executor.execute(() -> {
                    boolean isValid = shakeHands(client, handshake);
                    handshakeSlots.release();
                    if (isValid) {
                        serve(client);
                    } else {
                        JavaDebugServer.closeQuietly(client);
                    }
                });
            } catch (IOException e) {
                handshakeSlots.release();
                if (!isStopped()) {
                    logger.log(Level.WARNING, "The MCP endpoint failed to accept a client: " + e, e);
                    pause();
                }
            }
        }
    }

    private synchronized void open(String token) throws IOException {
        if (stopped) {
            return;
        }
        listener = new ServerSocket(0, MAX_CONNECTIONS, JavaDebugServer.resolveLoopbackAddress());
        Runtime.getRuntime().addShutdownHook(shutdownHook);

        JsonObject content = new JsonObject();
        content.addProperty("protocolVersion", PROTOCOL_VERSION);
        content.addProperty("pid", ProcessHandle.current().pid());
        content.addProperty("host", listener.getInetAddress().getHostAddress());
        content.addProperty("port", listener.getLocalPort());
        content.addProperty("token", token);
        content.addProperty("startedAt", startTime);
        content.addProperty("serverVersion", getServerVersion());
        discoveryFile.write(JsonUtils.toJson(content));
    }

    /**
     * Keeps a failure that persists, for example because there are too many open files, from becoming a busy loop.
     */
    private static void pause() {
        try {
            Thread.sleep(RETRY_DELAY_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static boolean shakeHands(Socket client, byte[] handshake) {
        try {
            if (JavaDebugServer.verifyAuthHandshake(client, handshake, JavaDebugServer.DEFAULT_HANDSHAKE_TIMEOUT_MS)) {
                client.setSoTimeout(0);
                client.setTcpNoDelay(true);
                return true;
            }
            logger.warning("The MCP endpoint refused a connection without a valid token.");
        } catch (IOException e) {
            // The client is gone.
        }
        return false;
    }

    private void serve(Socket client) {
        McpConnection connection = new McpConnection(this, client);
        if (add(connection)) {
            connection.run();
        }
        connection.close();
        connections.remove(connection);
    }

    private synchronized boolean add(McpConnection connection) {
        if (stopped) {
            return false;
        }
        if (connections.size() >= MAX_CONNECTIONS) {
            logger.warning("The MCP endpoint refused a connection, because it has " + MAX_CONNECTIONS + " already.");
            return false;
        }
        return connections.add(connection);
    }

    private synchronized boolean isStopped() {
        return stopped;
    }

    /**
     * Closes everything. If two threads call it, both return when it is done.
     */
    private synchronized void stop() {
        if (stopped) {
            return;
        }
        stopped = true;
        if (current == this) {
            current = null;
        }
        JavaDebugServer.closeQuietly(listener);
        discoveryFile.delete();
        connections.forEach(McpConnection::close);
        try {
            sessions.whenStartedProgramsEnded().get(STOP_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (ExecutionException | TimeoutException e) {
            logger.warning("Not all programs that were started through the MCP endpoint could be ended.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        try {
            Runtime.getRuntime().removeShutdownHook(shutdownHook);
        } catch (IllegalStateException e) {
            // The JVM is shutting down already.
        }
    }

    private static Thread createThread(Runnable task) {
        Thread thread = new Thread(task, "Java Debug MCP-" + THREAD_COUNT.incrementAndGet());
        thread.setDaemon(true);
        return thread;
    }
}
