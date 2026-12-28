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

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/**
 * A client of the {@link McpEndpoint} or of a debug session. Both use the same handshake and the same messages.
 */
final class McpTestClient implements AutoCloseable {
    /**
     * Longer than the timeouts of the endpoint, so that a test gets its answer. The first evaluation takes about 20 seconds on a slow computer.
     */
    static final int TIMEOUT_SECONDS = 60;

    private final Socket socket = new Socket();
    private final AtomicInteger sequenceNumber = new AtomicInteger();
    private final Map<Integer, CompletableFuture<JsonObject>> pendingRequests = new ConcurrentHashMap<>();
    private final CompletableFuture<Void> end = new CompletableFuture<>();
    private final List<JsonObject> events = new ArrayList<>();
    private final StringBuilder output = new StringBuilder();
    private boolean endsProgram;

    McpTestClient(String host, int port, String token) throws IOException {
        socket.connect(new InetSocketAddress(host, port), 5_000);
        sendRaw("JavaDebug-Auth: " + token + "\r\n\r\n");
        Thread reader = new Thread(this::readMessages, "McpTestClient");
        reader.setDaemon(true);
        reader.start();
    }

    /**
     * Connects to the endpoint that has its discovery file in the given directory.
     */
    static McpTestClient connect(Path directory) throws Exception {
        JsonObject info = readDiscoveryFile(directory);
        return new McpTestClient(info.get("host").getAsString(), info.get("port").getAsInt(), info.get("token").getAsString());
    }

    /**
     * Connects to the endpoint and introduces the client.
     */
    static McpTestClient connect(Path directory, String name) throws Exception {
        McpTestClient client = connect(directory);
        client.call("hello", json("protocolVersion", 1, "clientName", name));
        return client;
    }

    /**
     * Connects a DAP client to a new debug session and does what VS Code does first.
     */
    static McpTestClient startDebugSession(JavaDebugServer server) throws Exception {
        Map<String, Object> descriptor = server.startDebugSession();
        McpTestClient client = new McpTestClient((String) descriptor.get("host"), (Integer) descriptor.get("port"), (String) descriptor.get("authToken"));
        client.call("initialize", json("clientID", "vscode", "adapterID", "java", "pathFormat", "path", "linesStartAt1", true,
                "columnsStartAt1", true, "supportsInvalidatedEvent", true));
        return client;
    }

    static JsonObject readDiscoveryFile(Path directory) throws Exception {
        waitUntil("the endpoint is open", () -> findDiscoveryFile(directory) != null);
        return JsonParser.parseString(Files.readString(findDiscoveryFile(directory))).getAsJsonObject();
    }

    /**
     * Gets the discovery file of the endpoint of this process, or null if there is none.
     */
    static Path findDiscoveryFile(Path directory) throws IOException {
        if (!Files.isDirectory(directory)) {
            return null;
        }
        try (DirectoryStream<Path> files = Files.newDirectoryStream(directory, "java-debug-" + ProcessHandle.current().pid() + "-*.json")) {
            Iterator<Path> iterator = files.iterator();
            return iterator.hasNext() ? iterator.next() : null;
        }
    }

    static void waitUntil(String what, Condition condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
        while (!condition.isTrue()) {
            assertTrue("Waited too long until " + what, System.nanoTime() < deadline);
            Thread.sleep(20);
        }
    }

    /**
     * Creates a JSON object from names and values that take turns.
     */
    static JsonObject json(Object... namesAndValues) {
        JsonObject json = new JsonObject();
        for (int i = 0; i < namesAndValues.length; i += 2) {
            json.add((String) namesAndValues[i], new Gson().toJsonTree(namesAndValues[i + 1]));
        }
        return json;
    }

    int getSequenceNumber() {
        return sequenceNumber.get();
    }

    /**
     * Sends a request.
     *
     * @return the complete response
     */
    CompletableFuture<JsonObject> send(String command, JsonObject arguments) throws IOException {
        CompletableFuture<JsonObject> response = new CompletableFuture<>();
        JsonObject request = json("seq", sequenceNumber.incrementAndGet(), "type", "request", "command", command);
        request.add("arguments", arguments);
        pendingRequests.put(sequenceNumber.get(), response);
        sendMessage(request.toString());
        return response;
    }

    /**
     * Sends a request and waits for the complete response.
     */
    JsonObject request(String command, JsonObject arguments) throws Exception {
        return send(command, arguments).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }

    void sendMessage(String content) throws IOException {
        sendRaw("Content-Length: " + content.getBytes(StandardCharsets.UTF_8).length + "\r\n\r\n" + content);
    }

    void sendRaw(String text) throws IOException {
        socket.getOutputStream().write(text.getBytes(StandardCharsets.UTF_8));
    }

    void stopSending() throws IOException {
        socket.shutdownOutput();
    }

    /**
     * Sends a request that must succeed.
     *
     * @return the body of the response
     */
    JsonObject call(String command, JsonObject arguments) throws Exception {
        return getBody(send(command, arguments));
    }

    static JsonObject getBody(CompletableFuture<JsonObject> pendingResponse) throws Exception {
        JsonObject response = pendingResponse.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        assertTrue("The request failed: " + response, response.get("success").getAsBoolean());
        return response.getAsJsonObject("body");
    }

    /**
     * Sends a request that must fail.
     *
     * @return the code of the error
     */
    String fail(String command, JsonObject arguments) throws Exception {
        return getError(send(command, arguments));
    }

    static String getError(CompletableFuture<JsonObject> pendingResponse) throws Exception {
        JsonObject response = pendingResponse.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        assertFalse("The request succeeded: " + response, response.get("success").getAsBoolean());
        assertFalse(response.get("message").getAsString().isBlank());
        return response.getAsJsonObject("body").get("code").getAsString();
    }

    /**
     * Waits until the other side has closed the connection.
     */
    void awaitEnd() throws Exception {
        end.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }

    /**
     * Waits for an event of the debug session. An event is found only once.
     *
     * @return the body of the event
     */
    JsonObject awaitEvent(String name, Predicate<JsonObject> condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
        synchronized (events) {
            while (true) {
                for (Iterator<JsonObject> iterator = events.iterator(); iterator.hasNext();) {
                    JsonObject event = iterator.next();
                    JsonObject body = event.has("body") ? event.getAsJsonObject("body") : new JsonObject();
                    if (name.equals(event.get("event").getAsString()) && condition.test(body)) {
                        iterator.remove();
                        return body;
                    }
                }
                long remainingMillis = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                assertTrue("The event '" + name + "' did not come. There are only " + events, remainingMillis > 0);
                events.wait(remainingMillis);
            }
        }
    }

    JsonObject awaitEvent(String name) throws InterruptedException {
        return awaitEvent(name, body -> true);
    }

    /**
     * Gets everything that came in output events.
     */
    String getOutput() {
        synchronized (events) {
            return output.toString();
        }
    }

    private void readMessages() {
        try {
            InputStream input = socket.getInputStream();
            JsonObject message = readMessage(input);
            while (message != null) {
                if ("response".equals(message.get("type").getAsString())) {
                    pendingRequests.remove(message.get("request_seq").getAsInt()).complete(message);
                } else {
                    synchronized (events) {
                        events.add(message);
                        if ("output".equals(message.get("event").getAsString())) {
                            output.append(message.getAsJsonObject("body").get("output").getAsString());
                        }
                        events.notifyAll();
                    }
                }
                message = readMessage(input);
            }
        } catch (IOException e) {
            // The connection has been closed.
        } finally {
            end.complete(null);
            pendingRequests.values().forEach(response -> response.completeExceptionally(new IOException("The connection has been closed.")));
        }
    }

    private static JsonObject readMessage(InputStream input) throws IOException {
        StringBuilder header = new StringBuilder();
        while (header.indexOf("\r\n\r\n") < 0) {
            int next = input.read();
            if (next < 0) {
                return null;
            }
            header.append((char) next);
        }
        int length = Integer.parseInt(header.substring("Content-Length: ".length()).trim());
        return JsonParser.parseString(new String(input.readNBytes(length), StandardCharsets.UTF_8)).getAsJsonObject();
    }

    /**
     * Makes a DAP client end its program at the end, as VS Code does it. Otherwise the program would survive a test that fails.
     */
    void endProgramWhenClosed() {
        endsProgram = true;
    }

    @Override
    public void close() throws Exception {
        if (endsProgram && !end.isDone()) {
            try {
                CompletableFuture.anyOf(end, send("disconnect", json("terminateDebuggee", true))).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            } catch (IOException e) {
                // The other side has just closed the connection.
            }
        }
        socket.close();
    }

    interface Condition {
        boolean isTrue() throws Exception;
    }
}
