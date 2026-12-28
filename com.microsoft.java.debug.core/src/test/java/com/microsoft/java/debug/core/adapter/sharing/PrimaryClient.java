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

package com.microsoft.java.debug.core.adapter.sharing;

import static org.junit.Assert.assertTrue;

import java.io.DataInputStream;
import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.microsoft.java.debug.core.protocol.JsonUtils;

/**
 * Plays the part of VS Code. It keeps every message that it gets, in the order in which they came.
 */
final class PrimaryClient implements AutoCloseable {
    private static final long TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(30);

    private final Socket socket;
    private final List<JsonObject> messages = new ArrayList<>();
    private int lastSeq;
    /** What came with the source of the last event about it. VS Code sends it back whenever it mentions the source. */
    private JsonElement adapterData;
    private boolean closed;

    PrimaryClient(Socket socket) {
        this.socket = socket;
        Thread reader = new Thread(this::read, "Primary client");
        reader.setDaemon(true);
        reader.start();
    }

    /**
     * Creates an object from names and values.
     */
    static JsonObject json(Object... namesAndValues) {
        JsonObject object = new JsonObject();
        for (int i = 0; i < namesAndValues.length; i += 2) {
            object.add((String) namesAndValues[i], JsonUtils.toJsonTree(namesAndValues[i + 1], Object.class));
        }
        return object;
    }

    synchronized int send(String command, JsonObject arguments) throws IOException {
        int seq = ++lastSeq;
        JsonObject request = json("seq", seq, "type", "request", "command", command);
        request.add("arguments", arguments);
        byte[] content = request.toString().getBytes(StandardCharsets.UTF_8);
        socket.getOutputStream().write(("Content-Length: " + content.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        socket.getOutputStream().write(content);
        return seq;
    }

    /**
     * Sends a request that must succeed.
     *
     * @return the body of the answer
     */
    JsonObject request(String command, Object... namesAndValues) throws Exception {
        JsonObject response = awaitResponse(send(command, json(namesAndValues)));
        assertTrue(response.toString(), response.get("success").getAsBoolean());
        return response.getAsJsonObject("body");
    }

    synchronized JsonObject createSource(String path) {
        JsonObject source = json("path", path);
        source.add("adapterData", adapterData);
        return source;
    }

    JsonObject awaitResponse(int seq) throws Exception {
        return await(0, "the response to request " + seq, message -> "response".equals(message.get("type").getAsString())
                && message.get("request_seq").getAsInt() == seq);
    }

    /**
     * Waits for an event.
     *
     * @param from only messages from this position on count, see {@link #count()}
     * @return the body of the event
     */
    JsonObject awaitEvent(int from, String event, Predicate<JsonObject> filter) throws Exception {
        return await(from, "the event " + event, message -> isEvent(message, event) && filter.test(message.getAsJsonObject("body")))
                .getAsJsonObject("body");
    }

    JsonObject awaitEvent(int from, String event) throws Exception {
        return awaitEvent(from, event, body -> true);
    }

    static boolean isEvent(JsonObject message, String event) {
        return "event".equals(message.get("type").getAsString()) && event.equals(message.get("event").getAsString());
    }

    private synchronized JsonObject await(int from, String description, Predicate<JsonObject> filter) throws InterruptedException {
        long deadline = System.nanoTime() + TIMEOUT_NANOS;
        int next = from;
        while (true) {
            for (; next < messages.size(); next++) {
                if (filter.test(messages.get(next))) {
                    return messages.get(next);
                }
            }
            long millisLeft = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            if (closed || millisLeft <= 0) {
                throw new AssertionError(String.format("%s did not come. Messages from %d on: %s", description, from,
                        messages.subList(Math.min(from, messages.size()), messages.size())));
            }
            wait(millisLeft);
        }
    }

    /**
     * The number of messages up to now. It marks the position where later ones begin.
     */
    synchronized int count() {
        return messages.size();
    }

    synchronized List<JsonObject> getMessages(int from) {
        return new ArrayList<>(messages.subList(from, messages.size()));
    }

    /**
     * Gets the bodies of all events with a name.
     */
    List<JsonObject> getEvents(int from, String event) {
        List<JsonObject> events = new ArrayList<>();
        for (JsonObject message : getMessages(from)) {
            if (isEvent(message, event)) {
                events.add(message.getAsJsonObject("body"));
            }
        }
        return events;
    }

    private void read() {
        try {
            DataInputStream input = new DataInputStream(socket.getInputStream());
            while (true) {
                int length = Integer.parseInt(readLine(input).substring("Content-Length: ".length()));
                readLine(input);
                byte[] content = new byte[length];
                input.readFully(content);
                JsonObject message = new JsonParser().parse(new String(content, StandardCharsets.UTF_8)).getAsJsonObject();
                synchronized (this) {
                    noteAdapterData(message);
                    messages.add(message);
                    notifyAll();
                }
            }
        } catch (IOException e) {
            synchronized (this) {
                closed = true;
                notifyAll();
            }
        }
    }

    private void noteAdapterData(JsonObject message) {
        JsonObject body = "event".equals(message.get("type").getAsString()) ? message.getAsJsonObject("body") : new JsonObject();
        JsonObject owner = body.has("breakpoint") ? body.getAsJsonObject("breakpoint") : body;
        if (owner.has("source") && owner.getAsJsonObject("source").has("adapterData")) {
            adapterData = owner.getAsJsonObject("source").get("adapterData");
        }
    }

    private static String readLine(DataInputStream input) throws IOException {
        StringBuilder line = new StringBuilder();
        for (int character = input.readUnsignedByte(); character != '\n'; character = input.readUnsignedByte()) {
            if (character != '\r') {
                line.append((char) character);
            }
        }
        return line.toString();
    }

    @Override
    public void close() throws IOException {
        socket.close();
    }
}
