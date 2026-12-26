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

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.function.BiConsumer;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;

/**
 * Speaks the Model Context Protocol over a pair of streams. Each line is a JSON-RPC message.
 *
 * <p>There are two styles. In the new one, every request names the revision of the protocol that it follows. In the old one, the client starts
 * with the request "initialize". A client can try the new style first and go on with the old one, so each request is looked at for itself.</p>
 */
final class McpServer {
    private static final String NEW_REVISION = "2026-07-28";
    /** The revisions with the old style, the latest first. */
    private static final List<String> OLD_REVISIONS = Arrays.asList("2025-11-25", "2025-06-18", "2025-03-26", "2024-11-05");
    private static final String META_PREFIX = "io.modelcontextprotocol/";

    private static final int PARSE_ERROR = -32700;
    private static final int INVALID_REQUEST = -32600;
    private static final int METHOD_NOT_FOUND = -32601;
    private static final int INVALID_PARAMS = -32602;
    private static final int UNSUPPORTED_REVISION = -32022;

    private final InputStream input;
    private final OutputStream output;
    private final String version;
    private final String instructions;
    private final Map<String, Tool> tools = new LinkedHashMap<>();
    private final BiConsumer<String, String> clientListener;
    private final ExecutorService executor = Executors.newCachedThreadPool(task -> {
        Thread thread = new Thread(task, "Tool call");
        thread.setDaemon(true);
        return thread;
    });
    /** The calls that were not answered yet, by the JSON text of their id. */
    private final Map<String, Future<?>> runningCalls = new ConcurrentHashMap<>();
    private boolean initialized;

    /**
     * Constructor.
     *
     * @param clientListener gets the name and the version of the client. Both can be null.
     */
    McpServer(InputStream input, OutputStream output, String version, String instructions, List<Tool> tools, BiConsumer<String, String> clientListener) {
        this.input = input;
        this.output = output;
        this.version = version;
        this.instructions = instructions;
        this.clientListener = clientListener;
        tools.forEach(tool -> this.tools.put(tool.getName(), tool));
    }

    /**
     * Handles messages until the client closes the input. Tools run in threads of their own, so that a call that waits holds up nobody.
     */
    void run() throws IOException {
        BufferedReader reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8));
        for (String line = reader.readLine(); line != null; line = reader.readLine()) {
            if (!line.isBlank()) {
                receive(line);
            }
        }
    }

    private void receive(String line) {
        JsonElement message;
        try {
            message = parse(line);
        } catch (IOException | RuntimeException | StackOverflowError e) {
            sendError(JsonNull.INSTANCE, new RpcException(PARSE_ERROR, "This line is not valid JSON."));
            return;
        }
        if (message.isJsonArray() && message.getAsJsonArray().size() > 0) {
            // Only the revision 2025-03-26 allows several messages in a line.
            message.getAsJsonArray().forEach(this::handle);
        } else {
            handle(message);
        }
    }

    private static JsonElement parse(String line) throws IOException {
        // The simpler ways to parse with this library accept a lot of text that is not JSON.
        JsonReader reader = new JsonReader(new StringReader(line));
        JsonElement message = new Gson().getAdapter(JsonElement.class).read(reader);
        if (reader.peek() != JsonToken.END_DOCUMENT) {
            throw new JsonParseException("There is something after the message.");
        }
        return message;
    }

    private void handle(JsonElement message) {
        JsonObject request = message.isJsonObject() ? message.getAsJsonObject() : new JsonObject();
        if (!request.has("method") && (request.has("result") || request.has("error"))) {
            // An answer. This server never asks, so nobody waits for it.
            return;
        }
        JsonElement id = request.has("id") ? request.get("id") : null;
        boolean isValidId = id != null && id.isJsonPrimitive() && !id.getAsJsonPrimitive().isBoolean();
        String method = getString(request, "method");
        if (method == null || id != null && !isValidId) {
            sendError(isValidId ? id : JsonNull.INSTANCE, new RpcException(INVALID_REQUEST, "This is not a request of JSON-RPC 2.0."));
        } else if (id != null) {
            try {
                answer(id, method, getObject(request, "params"));
            } catch (RpcException e) {
                sendError(id, e);
            }
        } else if (method.equals("notifications/cancelled")) {
            cancel(request.get("params"));
        }
    }

    private void answer(JsonElement id, String method, JsonObject params) throws RpcException {
        if (method.equals("initialize")) {
            initialized = true;
            noteClient(getObject(params, "clientInfo"));
            sendResult(id, initialize(params));
            return;
        }

        boolean isNewStyle = isNewStyle(method, params);
        if (method.equals("tools/call")) {
            startCall(id, params, isNewStyle);
        } else if (method.equals("tools/list")) {
            sendResult(id, isNewStyle ? toCacheable(listTools()) : listTools());
        } else if (method.equals("server/discover") && isNewStyle) {
            sendResult(id, toCacheable(discover()));
        } else if (method.equals("ping") && !isNewStyle) {
            sendResult(id, new JsonObject());
        } else {
            throw new RpcException(METHOD_NOT_FOUND, "Method not found: " + method);
        }
    }

    /**
     * Finds out which style a request has, and checks what the new style demands of every request.
     */
    private boolean isNewStyle(String method, JsonObject params) throws RpcException {
        JsonObject meta = getObject(params, "_meta");
        String revision = getString(meta, META_PREFIX + "protocolVersion");
        if (revision == null && (initialized || method.equals("ping"))) {
            return false;
        }
        if (revision == null || !meta.has(META_PREFIX + "clientCapabilities")) {
            throw new RpcException(INVALID_PARAMS, String.format("Send 'initialize' first, or put '%1$sprotocolVersion' and '%1$sclientCapabilities' into "
                    + "params._meta.", META_PREFIX));
        }
        if (!revision.equals(NEW_REVISION)) {
            JsonObject data = new JsonObject();
            data.add("supported", createNewRevisions());
            data.addProperty("requested", revision);
            throw new RpcException(UNSUPPORTED_REVISION, "Unsupported protocol version", data);
        }
        noteClient(getObject(meta, META_PREFIX + "clientInfo"));
        return true;
    }

    private void noteClient(JsonObject clientInfo) {
        String title = getString(clientInfo, "title");
        clientListener.accept(title == null ? getString(clientInfo, "name") : title, getString(clientInfo, "version"));
    }

    private JsonObject initialize(JsonObject params) {
        String revision = getString(params, "protocolVersion");
        JsonObject result = new JsonObject();
        // The client decides whether it can live with another revision than it asked for.
        result.addProperty("protocolVersion", OLD_REVISIONS.contains(revision) ? revision : OLD_REVISIONS.get(0));
        result.add("serverInfo", describeServer());
        addCapabilities(result);
        return result;
    }

    private JsonObject discover() {
        JsonObject meta = new JsonObject();
        meta.add(META_PREFIX + "serverInfo", describeServer());
        JsonObject result = new JsonObject();
        result.add("supportedVersions", createNewRevisions());
        result.add("_meta", meta);
        addCapabilities(result);
        return result;
    }

    private static JsonArray createNewRevisions() {
        JsonArray revisions = new JsonArray();
        revisions.add(NEW_REVISION);
        return revisions;
    }

    private JsonObject describeServer() {
        JsonObject server = new JsonObject();
        server.addProperty("name", "java-debug");
        server.addProperty("version", version);
        return server;
    }

    private void addCapabilities(JsonObject result) {
        JsonObject capabilities = new JsonObject();
        capabilities.add("tools", new JsonObject());
        result.add("capabilities", capabilities);
        result.addProperty("instructions", instructions);
    }

    private JsonObject listTools() {
        JsonArray list = new JsonArray();
        tools.values().forEach(tool -> list.add(tool.toJson()));
        JsonObject result = new JsonObject();
        result.add("tools", list);
        return result;
    }

    private void startCall(JsonElement id, JsonObject params, boolean isNewStyle) throws RpcException {
        String name = getString(params, "name");
        Tool tool = tools.get(name);
        if (tool == null) {
            throw new RpcException(INVALID_PARAMS, "Unknown tool: " + name);
        }
        JsonObject arguments = getObject(params, "arguments");
        String key = id.toString();
        FutureTask<Void> call = new FutureTask<>(() -> {
            JsonObject result = tool.call(arguments);
            // A call that was cancelled must not be answered any more.
            if (runningCalls.remove(key) != null) {
                sendResult(id, isNewStyle ? toNewStyle(result) : result);
            }
            return null;
        });
        runningCalls.put(key, call);
        executor.execute(call);
    }

    private void cancel(JsonElement params) {
        // Nobody would get an error, so anything strange is ignored.
        JsonElement id = params != null && params.isJsonObject() ? params.getAsJsonObject().get("requestId") : null;
        Future<?> call = id == null ? null : runningCalls.remove(id.toString());
        if (call != null) {
            call.cancel(true);
        }
    }

    private static JsonObject toNewStyle(JsonObject result) {
        result.addProperty("resultType", "complete");
        return result;
    }

    private static JsonObject toCacheable(JsonObject result) {
        // It is the same as long as this process lives, but the client may remember it for longer.
        result.addProperty("ttlMs", 0);
        result.addProperty("cacheScope", "private");
        return toNewStyle(result);
    }

    /**
     * Gets a field that must be an object if it is there. It is empty if it is missing.
     */
    private static JsonObject getObject(JsonObject json, String name) throws RpcException {
        JsonElement value = json.get(name);
        if (value == null || value.isJsonNull()) {
            return new JsonObject();
        }
        if (!value.isJsonObject()) {
            throw new RpcException(INVALID_PARAMS, "'" + name + "' must be an object.");
        }
        return value.getAsJsonObject();
    }

    private static String getString(JsonObject json, String name) {
        JsonElement value = json.get(name);
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString() ? value.getAsString() : null;
    }

    private void sendResult(JsonElement id, JsonObject result) {
        send(id, "result", result);
    }

    private void sendError(JsonElement id, RpcException e) {
        JsonObject error = new JsonObject();
        error.addProperty("code", e.code);
        error.addProperty("message", e.getMessage());
        if (e.data != null) {
            error.add("data", e.data);
        }
        send(id, "error", error);
    }

    private void send(JsonElement id, String kind, JsonObject content) {
        JsonObject message = new JsonObject();
        message.addProperty("jsonrpc", "2.0");
        message.add("id", id);
        message.add(kind, content);
        // The JSON text has no line breaks, because they are escaped in strings.
        byte[] line = (message + "\n").getBytes(StandardCharsets.UTF_8);
        synchronized (output) {
            try {
                output.write(line);
                output.flush();
            } catch (IOException e) {
                // The client is gone. Then the input ends too, and with it this process.
            }
        }
    }

    /** A request that is not even good enough for a result that reports a failure. */
    private static final class RpcException extends Exception {
        private static final long serialVersionUID = 1L;

        private final int code;
        private final transient JsonObject data;

        private RpcException(int code, String message) {
            this(code, message, null);
        }

        private RpcException(int code, String message, JsonObject data) {
            super(message);
            this.code = code;
            this.data = data;
        }
    }
}
