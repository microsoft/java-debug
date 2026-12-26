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

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.ProtocolException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.eclipse.core.runtime.IPath;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.NullProgressMonitor;

import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.microsoft.java.debug.core.Configuration;
import com.microsoft.java.debug.core.adapter.sharing.Guest;
import com.microsoft.java.debug.core.adapter.sharing.GuestArguments;
import com.microsoft.java.debug.core.adapter.sharing.GuestException;
import com.microsoft.java.debug.core.protocol.JsonUtils;
import com.microsoft.java.debug.core.protocol.Messages;

/**
 * A client of the {@link McpEndpoint}, usually the MCP server process of one AI agent.
 *
 * <p>One thread reads the requests. Whatever takes time runs elsewhere, so answers come in any order and a request can be cancelled. A client
 * that does not read its answers only stops itself: its requests are not read any more, and other clients have their own threads.</p>
 */
final class McpConnection {
    private static final Logger logger = Logger.getLogger(Configuration.LOGGER_NAME);
    private static final int MAX_PENDING_REQUESTS = 32;
    private static final int MAX_CONTENT_LENGTH = 1024 * 1024;
    private static final int MAX_HEADER_LENGTH = 64;
    private static final Pattern HEADER = Pattern.compile("Content-Length: (\\d{1,9})\r\n\r\n");

    private final McpEndpoint endpoint;
    private final Socket socket;
    /** The requests without an answer, by their sequence number. */
    private final Map<Long, CompletableFuture<Object>> pendingRequests = new ConcurrentHashMap<>();
    private final Object outputLock = new Object();
    private final AtomicInteger sequenceNumber = new AtomicInteger();
    private boolean greeted;
    private volatile String name;
    private volatile boolean closed;

    McpConnection(McpEndpoint endpoint, Socket socket) {
        this.endpoint = endpoint;
        this.socket = socket;
    }

    /**
     * Gets the name that the client has given itself, or null.
     */
    String getName() {
        return name;
    }

    boolean isClosed() {
        return closed;
    }

    /**
     * Carries out the requests of the client until it goes away.
     */
    void run() {
        try {
            InputStream input = new BufferedInputStream(socket.getInputStream());
            Messages.Request request = readRequest(input);
            while (request != null) {
                handle(request);
                request = readRequest(input);
            }
        } catch (ProtocolException e) {
            logger.warning("The connection to an MCP server is closed, because it sent a message that " + e.getMessage() + ".");
        } catch (IOException e) {
            // The client is gone, or the endpoint has closed the connection.
        }
    }

    /**
     * Ends the connection and everything that was there only for this client.
     */
    void close() {
        closed = true;
        JavaDebugServer.closeQuietly(socket);
        // This comes first, so that nothing that still waits for its turn is done for a client that has left.
        pendingRequests.values().forEach(answer -> answer.cancel(false));
        endpoint.getSessions().leaveAll(this);
    }

    /**
     * Reads the next request.
     *
     * @return the request, or null if the client has closed the connection
     */
    private static Messages.Request readRequest(InputStream input) throws IOException {
        StringBuilder header = new StringBuilder();
        while (header.indexOf("\r\n\r\n") < 0) {
            int next = input.read();
            if (next < 0) {
                return null;
            }
            header.append((char) next);
            if (header.length() > MAX_HEADER_LENGTH) {
                throw new ProtocolException("has no valid header");
            }
        }
        Matcher matcher = HEADER.matcher(header);
        if (!matcher.matches()) {
            throw new ProtocolException("has no valid header");
        }
        int length = Integer.parseInt(matcher.group(1));
        if (length > MAX_CONTENT_LENGTH) {
            throw new ProtocolException("is too large");
        }
        byte[] content = input.readNBytes(length);
        if (content.length < length) {
            return null;
        }

        try {
            Messages.Request request = JsonUtils.fromJson(new String(content, StandardCharsets.UTF_8), Messages.Request.class);
            if (request != null && "request".equals(request.type) && request.command != null) {
                return request;
            }
        } catch (JsonParseException e) {
            // The exception may quote the message, which can contain anything, so it is not logged.
        }
        throw new ProtocolException("is not a request");
    }

    private void handle(Messages.Request request) {
        CompletableFuture<Object> answer = start(request);
        if (answer.isDone()) {
            answer.whenComplete((body, error) -> respond(request, body, error));
            return;
        }
        pendingRequests.put((long) request.seq, answer);
        answer.whenCompleteAsync((body, error) -> {
            respond(request, body, error);
            pendingRequests.remove((long) request.seq, answer);
        }, endpoint.getExecutor());
    }

    private CompletableFuture<Object> start(Messages.Request request) {
        try {
            if (!greeted && !"hello".equals(request.command)) {
                throw new GuestException(GuestException.INVALID_REQUEST, "The first request must be 'hello'.");
            }
            if (pendingRequests.size() >= MAX_PENDING_REQUESTS && !"cancel".equals(request.command)) {
                throw new GuestException(GuestException.BUSY,
                        "This connection has " + MAX_PENDING_REQUESTS + " requests without an answer. Wait for one, or cancel one.");
            }
            GuestArguments arguments = new GuestArguments(request.arguments);
            switch (request.command) {
                case "hello":
                    return CompletableFuture.completedFuture(greet(arguments));
                case "listSessions":
                    return CompletableFuture.completedFuture(listSessions());
                case "launch":
                case "attach":
                    return startProgram(request);
                case "cancel":
                    return CompletableFuture.completedFuture(cancel(arguments));
                default:
                    return requestFromSession(request, arguments);
            }
        } catch (GuestException | RuntimeException e) {
            return CompletableFuture.failedFuture(e);
        }
    }

    private Object greet(GuestArguments arguments) throws GuestException {
        long version = arguments.requireLong("protocolVersion");
        if (version != McpEndpoint.PROTOCOL_VERSION) {
            throw new McpException(McpException.UNSUPPORTED_VERSION, String.format("The java-debug plugin %s speaks version %d of the protocol, "
                    + "not version %d. Use an MCP server of the same version.", McpEndpoint.getServerVersion(), McpEndpoint.PROTOCOL_VERSION, version));
        }
        name = arguments.getString("clientName");
        greeted = true;

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("protocolVersion", McpEndpoint.PROTOCOL_VERSION);
        body.put("serverVersion", McpEndpoint.getServerVersion());
        body.put("pid", ProcessHandle.current().pid());
        body.put("workspaceFolders", getWorkspaceFolders());
        return body;
    }

    private static List<String> getWorkspaceFolders() {
        return McpEndpoint.getWorkspaceFolders().stream().map(IPath::toOSString).toList();
    }

    private Object listSessions() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("workspaceFolders", getWorkspaceFolders());
        body.put("sessions", endpoint.getSessions().describeAll(this));
        return body;
    }

    private Object cancel(GuestArguments arguments) throws GuestException {
        CompletableFuture<Object> answer = pendingRequests.get(arguments.requireLong("requestSeq"));
        return Collections.singletonMap("cancelled", answer != null && answer.cancel(false));
    }

    private CompletableFuture<Object> startProgram(Messages.Request request) {
        CompletableFuture<Object> answer = new CompletableFuture<>();
        IProgressMonitor monitor = new NullProgressMonitor() {
            @Override
            public boolean isCanceled() {
                return answer.isDone();
            }
        };
        endpoint.getExecutor().execute(() -> {
            try {
                JsonObject dapArguments = new McpLaunchResolver(monitor).resolve(request.command, request.arguments);
                endpoint.getSessions().start(this, request.command, dapArguments, request.arguments, answer);
            } catch (GuestException | RuntimeException e) {
                answer.completeExceptionally(e);
            }
        });
        return answer;
    }

    private CompletableFuture<Object> requestFromSession(Messages.Request request, GuestArguments arguments) throws GuestException {
        if (!arguments.has("sessionId")) {
            throw new GuestException(GuestException.INVALID_REQUEST,
                    "There is no operation '" + request.command + "', or it needs the argument 'sessionId'.");
        }
        Guest guest = endpoint.getSessions().getGuest(arguments.requireString("sessionId"), this);
        boolean worksAfterEnd = "output".equals(request.command) || "waitForStop".equals(request.command);
        if (guest.getSession().isEnded() && !worksAfterEnd) {
            throw new GuestException(GuestException.SESSION_ENDED, "The program or its debug session has ended. Only its output can be read.");
        }
        return "endSession".equals(request.command) ? guest.end() : guest.request(request.command, request.arguments);
    }

    private void respond(Messages.Request request, Object body, Throwable error) {
        Messages.Response response = new Messages.Response(request.seq, request.command, error == null);
        response.seq = sequenceNumber.incrementAndGet();
        response.body = body;
        if (error != null) {
            GuestException failure = toGuestException(request.command, error);
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("code", failure.getCode());
            if (failure instanceof McpException && ((McpException) failure).getListName() != null) {
                details.put(((McpException) failure).getListName(), ((McpException) failure).getList());
            }
            response.message = failure.getMessage();
            response.body = details;
        }

        byte[] content = JsonUtils.toJson(response).getBytes(StandardCharsets.UTF_8);
        byte[] header = ("Content-Length: " + content.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
        byte[] message = Arrays.copyOf(header, header.length + content.length);
        System.arraycopy(content, 0, message, header.length, content.length);
        try {
            synchronized (outputLock) {
                socket.getOutputStream().write(message);
            }
        } catch (IOException e) {
            // The client is gone. Now the thread that reads its requests notices it too.
            JavaDebugServer.closeQuietly(socket);
        }
    }

    private static GuestException toGuestException(String command, Throwable error) {
        Throwable cause = error instanceof CompletionException && error.getCause() != null ? error.getCause() : error;
        if (cause instanceof GuestException) {
            return (GuestException) cause;
        }
        if (cause instanceof CancellationException) {
            return new McpException(McpException.CANCELLED, "The request was cancelled.");
        }
        logger.log(Level.WARNING, String.format("The operation '%s' of an MCP server failed: %s", command, cause), cause);
        return new GuestException(GuestException.INTERNAL_ERROR, "The debugger failed to do this: " + cause);
    }
}
