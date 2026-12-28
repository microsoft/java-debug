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

package com.microsoft.java.debug.mcp;

import java.io.BufferedInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.google.gson.Gson;
import com.google.gson.JsonObject;

/**
 * A connection to the debugger of one VS Code window. Several threads can use it at the same time.
 *
 * <p>It stays open as long as this process lives. When it closes, the debugger removes the breakpoints and claims that were made
 * through it.</p>
 */
final class EndpointConnection {
    /** The debugger lets a request wait for up to 30 seconds while it is busy, and then says so. */
    static final long REQUEST_TIMEOUT_MS = 40_000;

    private static final int PROTOCOL_VERSION = 1;
    private static final int CONNECT_TIMEOUT_MS = 1_000;
    private static final long HELLO_TIMEOUT_MS = 5_000;
    private static final int MAX_HEADER_LENGTH = 1_000;
    private static final int MAX_FOLDER_BYTES = 500;
    private static final Pattern CONTENT_LENGTH = Pattern.compile("Content-Length: *(\\d{1,9})\r\n", Pattern.CASE_INSENSITIVE);
    private static final Gson GSON = new Gson();

    private final EndpointTypes.EndpointInfo info;
    private final Socket socket = new Socket();
    private final AtomicInteger lastSeq = new AtomicInteger();
    private final Map<Integer, CompletableFuture<JsonObject>> pendingAnswers = new ConcurrentHashMap<>();
    private volatile boolean closed;
    private volatile boolean silent;
    private String[] workspaceFolders;

    private EndpointConnection(EndpointTypes.EndpointInfo info) {
        this.info = info;
    }

    /**
     * Connects to a debugger and introduces the client.
     *
     * @param clientName    who uses this server, for messages to the user. It can be null.
     * @param clientVersion its version, or null
     */
    static EndpointConnection open(EndpointTypes.EndpointInfo info, String clientName, String clientVersion)
            throws IOException, EndpointException, InterruptedException {
        EndpointConnection connection = new EndpointConnection(info);
        try {
            connection.socket.connect(new InetSocketAddress(info.host, info.port), CONNECT_TIMEOUT_MS);
            connection.socket.setTcpNoDelay(true);
            connection.write("JavaDebug-Auth: " + info.token + "\r\n\r\n");
            Thread reader = new Thread(connection::readAnswers, "Debugger " + info.pid);
            reader.setDaemon(true);
            reader.start();
            connection.workspaceFolders = connection.request(EndpointTypes.Hello.class, HELLO_TIMEOUT_MS, "hello",
                    "protocolVersion", PROTOCOL_VERSION, "clientName", clientName, "clientVersion", clientVersion).workspaceFolders;
            return connection;
        } finally {
            if (connection.workspaceFolders == null) {
                connection.close();
            }
        }
    }

    EndpointTypes.EndpointInfo getInfo() {
        return info;
    }

    /**
     * Gets the folders that were open in the VS Code window when the connection was made.
     */
    String[] getWorkspaceFolders() {
        return workspaceFolders;
    }

    /**
     * Describes the VS Code window on one line.
     */
    String describeFolders() {
        return Text.oneLine(String.join(", ", workspaceFolders), MAX_FOLDER_BYTES);
    }

    boolean isClosed() {
        return closed;
    }

    /**
     * Tells whether the debugger did not even answer a simple request the last time. Perhaps it hangs, or the computer is busy.
     */
    boolean isSilent() {
        return silent;
    }

    void setSilent(boolean silent) {
        this.silent = silent;
    }

    /**
     * Sends a request and waits for the answer. If the thread is interrupted, the debugger stops working on the request.
     *
     * @param arguments names and values in turn. An argument without a value is left out.
     */
    <T> T request(Class<T> answerType, long timeoutMs, String command, Object... arguments) throws EndpointException, InterruptedException {
        int seq = lastSeq.incrementAndGet();
        CompletableFuture<JsonObject> pendingAnswer = new CompletableFuture<>();
        pendingAnswers.put(seq, pendingAnswer);
        try {
            if (closed) {
                throw createLostException();
            }
            send(seq, command, arguments);
            JsonObject answer = pendingAnswer.get(timeoutMs, TimeUnit.MILLISECONDS);
            JsonObject body = answer.has("body") ? answer.getAsJsonObject("body") : new JsonObject();
            if (!answer.get("success").getAsBoolean()) {
                throw new EndpointException(body.has("code") ? body.get("code").getAsString() : "internalError",
                        answer.has("message") ? answer.get("message").getAsString() : "The debugger refused '" + command + "'.", body);
            }
            return GSON.fromJson(body, answerType);
        } catch (IOException | ExecutionException e) {
            close();
            throw createLostException();
        } catch (TimeoutException e) {
            cancel(seq);
            throw new EndpointException(EndpointException.NO_ANSWER, String.format("The debugger did not answer within %d s.", timeoutMs / 1000),
                    new JsonObject());
        } catch (InterruptedException e) {
            cancel(seq);
            throw e;
        } finally {
            pendingAnswers.remove(seq);
        }
    }

    private void cancel(int seq) {
        try {
            send(lastSeq.incrementAndGet(), "cancel", "requestSeq", seq);
        } catch (IOException e) {
            // Then there is nothing left to cancel.
        }
    }

    private void send(int seq, String command, Object... arguments) throws IOException {
        JsonObject request = new JsonObject();
        request.addProperty("seq", seq);
        request.addProperty("type", "request");
        request.addProperty("command", command);
        JsonObject json = new JsonObject();
        for (int i = 0; i < arguments.length; i += 2) {
            if (arguments[i + 1] != null) {
                json.add((String) arguments[i], GSON.toJsonTree(arguments[i + 1]));
            }
        }
        request.add("arguments", json);
        String content = request.toString();
        write("Content-Length: " + Text.countBytes(content) + "\r\n\r\n" + content);
    }

    private synchronized void write(String text) throws IOException {
        socket.getOutputStream().write(text.getBytes(StandardCharsets.UTF_8));
    }

    private void readAnswers() {
        try (InputStream input = new BufferedInputStream(socket.getInputStream())) {
            while (true) {
                JsonObject answer = GSON.fromJson(readMessage(input), JsonObject.class);
                CompletableFuture<JsonObject> pendingAnswer = pendingAnswers.get(answer.get("request_seq").getAsInt());
                if (pendingAnswer != null) {
                    pendingAnswer.complete(answer);
                }
            }
        } catch (IOException | RuntimeException e) {
            // The debugger is gone, or something else listens on its port now.
        } finally {
            close();
        }
    }

    private static String readMessage(InputStream input) throws IOException {
        StringBuilder header = new StringBuilder();
        while (!header.toString().endsWith("\r\n\r\n")) {
            int next = input.read();
            if (next < 0 || header.length() > MAX_HEADER_LENGTH) {
                throw new EOFException();
            }
            header.append((char) next);
        }
        Matcher matcher = CONTENT_LENGTH.matcher(header);
        if (!matcher.find()) {
            throw new IOException("There is no content length.");
        }
        byte[] content = input.readNBytes(Integer.parseInt(matcher.group(1)));
        return new String(content, StandardCharsets.UTF_8);
    }

    void close() {
        closed = true;
        try {
            socket.close();
        } catch (IOException e) {
            // Nobody uses it any more.
        }
        pendingAnswers.values().forEach(pendingAnswer -> pendingAnswer.completeExceptionally(new EOFException()));
    }

    private static EndpointException createLostException() {
        return new EndpointException(EndpointException.CONNECTION_LOST, "The connection to the debugger broke.", new JsonObject());
    }
}
