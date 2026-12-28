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
import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/**
 * An endpoint like the one of the debugger in VS Code. The test decides how it answers. JSON in tests has single quotes, which this library
 * can read.
 */
final class FakeEndpoint implements Closeable {
    /** Everything in the tests that has to happen gets this much time. */
    static final long TIMEOUT_MS = 20_000;

    final String token = UUID.randomUUID().toString();
    final Path file;
    private final ServerSocket server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
    private final Map<String, Operation> operations = new ConcurrentHashMap<>();
    private final List<JsonObject> requests = new CopyOnWriteArrayList<>();
    private final List<Socket> connections = new CopyOnWriteArrayList<>();

    /** Answers a request with a JSON body. If it throws anything but a {@link Failure}, the request is never answered. */
    interface Operation {
        String run(JsonObject arguments) throws Exception;
    }

    static final class Failure extends Exception {
        private static final long serialVersionUID = 1L;

        private final transient JsonObject body;

        /**
         * Constructor.
         *
         * @param details the body of the answer without the code, as JSON
         */
        Failure(String code, String message, String details) {
            super(message);
            body = JsonParser.parseString(details).getAsJsonObject();
            body.addProperty("code", code);
        }
    }

    /**
     * Starts an endpoint and makes it known.
     *
     * @param folder           where the files of the endpoints are
     * @param workspaceFolders the folders that are open in VS Code
     */
    FakeEndpoint(Path folder, String... workspaceFolders) throws IOException {
        file = folder.resolve("java-debug-" + server.getLocalPort() + "-1.json");
        JsonObject hello = new JsonObject();
        JsonArray folders = new JsonArray();
        List.of(workspaceFolders).forEach(folders::add);
        hello.add("workspaceFolders", folders);
        answer("hello", hello.toString());
        answer("cancel", "{'cancelled':true}");
        startThread(this::accept);
        writeFile(ProcessHandle.current().pid(), System.currentTimeMillis());
    }

    void writeFile(long pid, long startedAt) throws IOException {
        JsonObject info = new JsonObject();
        info.addProperty("protocolVersion", 1);
        info.addProperty("pid", pid);
        info.addProperty("host", "127.0.0.1");
        info.addProperty("port", server.getLocalPort());
        info.addProperty("token", token);
        info.addProperty("startedAt", startedAt);
        info.addProperty("serverVersion", "1.0");
        Files.write(file, info.toString().getBytes(StandardCharsets.UTF_8));
    }

    void answer(String command, String body) {
        answer(command, arguments -> body);
    }

    void answer(String command, Operation operation) {
        operations.put(command, operation);
    }

    void fail(String command, String code, String message) {
        answer(command, arguments -> {
            throw new Failure(code, message, "{}");
        });
    }

    /**
     * Gets the arguments of all requests with a command.
     */
    List<JsonObject> getRequests(String command) {
        return requests.stream().filter(request -> command.equals(request.get("command").getAsString())).map(request -> request.getAsJsonObject("arguments"))
                .collect(Collectors.toList());
    }

    /**
     * Waits for a request and gets its arguments.
     */
    JsonObject waitForRequest(String command) throws Exception {
        long end = System.currentTimeMillis() + TIMEOUT_MS;
        while (getRequests(command).isEmpty()) {
            if (System.currentTimeMillis() > end) {
                throw new TimeoutException("There was no request " + command);
            }
            Thread.sleep(5);
        }
        return getRequests(command).get(0);
    }

    int countConnections() {
        return (int) connections.stream().filter(connection -> !connection.isClosed()).count();
    }

    void breakConnections() throws IOException {
        for (Socket connection : connections) {
            connection.close();
        }
    }

    @Override
    public void close() throws IOException {
        server.close();
        breakConnections();
        Files.deleteIfExists(file);
    }

    private static void startThread(Task task) {
        Thread thread = new Thread(() -> {
            try {
                task.run();
            } catch (IOException e) {
                // The connection was closed.
            }
        });
        thread.setDaemon(true);
        thread.start();
    }

    private interface Task {
        void run() throws IOException;
    }

    private void accept() throws IOException {
        while (true) {
            Socket socket = server.accept();
            connections.add(socket);
            startThread(() -> serve(socket));
        }
    }

    private void serve(Socket socket) throws IOException {
        try (InputStream input = new BufferedInputStream(socket.getInputStream())) {
            if (!readHeader(input).equals("JavaDebug-Auth: " + token)) {
                return;
            }
            while (true) {
                int length = Integer.parseInt(readHeader(input).substring("Content-Length: ".length()));
                JsonObject request = JsonParser.parseString(new String(input.readNBytes(length), StandardCharsets.UTF_8)).getAsJsonObject();
                requests.add(request);
                startThread(() -> answer(socket, request));
            }
        } finally {
            socket.close();
        }
    }

    private static String readHeader(InputStream input) throws IOException {
        StringBuilder header = new StringBuilder();
        while (header.indexOf("\r\n\r\n") < 0) {
            int next = input.read();
            if (next < 0) {
                throw new EOFException();
            }
            header.append((char) next);
        }
        return header.substring(0, header.length() - 4);
    }

    private void answer(Socket socket, JsonObject request) throws IOException {
        String command = request.get("command").getAsString();
        JsonObject response = new JsonObject();
        response.addProperty("type", "response");
        response.addProperty("command", command);
        response.add("request_seq", request.get("seq"));
        try {
            Operation operation = operations.get(command);
            if (operation == null) {
                throw new Failure("invalidRequest", "The test has no answer for " + command, "{}");
            }
            JsonElement body = JsonParser.parseString(operation.run(request.getAsJsonObject("arguments")));
            response.addProperty("success", true);
            response.add("body", body);
        } catch (Failure e) {
            response.addProperty("success", false);
            response.addProperty("message", e.getMessage());
            response.add("body", e.body);
        } catch (Exception e) {
            return;
        }
        byte[] content = new Gson().toJson(response).getBytes(StandardCharsets.UTF_8);
        synchronized (socket) {
            socket.getOutputStream().write(("Content-Length: " + content.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().write(content);
        }
    }
}
