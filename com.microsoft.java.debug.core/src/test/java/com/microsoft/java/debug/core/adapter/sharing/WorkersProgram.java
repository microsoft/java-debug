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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import com.google.gson.JsonObject;
import com.microsoft.java.debug.core.CompileUtils;
import com.microsoft.java.debug.core.adapter.IProviderContext;
import com.microsoft.java.debug.core.adapter.ProtocolServer;
import com.microsoft.java.debug.core.protocol.JsonUtils;

/**
 * Runs the program "Workers" with a primary client.
 */
final class WorkersProgram implements AutoCloseable {
    private static final File PROJECT = new File("../com.microsoft.java.debug.test/project/6.sharing");
    private static List<String> lines;

    final PrimaryClient primary;
    final ProtocolServer server;

    private WorkersProgram(ServerFactory factory) throws IOException {
        try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            this.primary = new PrimaryClient(new Socket(listener.getInetAddress(), listener.getLocalPort()));
            Socket socket = listener.accept();
            this.server = factory.create(socket.getInputStream(), socket.getOutputStream(), createProviders());
            Thread thread = new Thread(() -> {
                server.run();
                try {
                    socket.close();
                } catch (IOException e) {
                    // Then it is closed.
                }
            }, "Debug session");
            thread.setDaemon(true);
            thread.start();
        }
    }

    /**
     * Starts a session that guests can join. The program runs after the request "configurationDone".
     *
     * @param threads the number of threads that the program will have
     */
    static WorkersProgram launch(int threads) throws Exception {
        return launch(SharedProtocolServer::new, threads);
    }

    static WorkersProgram launch(ServerFactory factory, int threads) throws Exception {
        return launch(factory, threads, null);
    }

    /**
     * Starts a session with a program that behaves in a special way.
     *
     * @param vmArgs the system property for that: "virtual" for virtual threads, "pause" for the length of a round, "throwing" for exceptions, or "callback"
     *               for a library that calls back
     */
    static WorkersProgram launch(ServerFactory factory, int threads, String vmArgs) throws Exception {
        JsonObject arguments = createLaunchArguments(threads, 0);
        arguments.addProperty("vmArgs", vmArgs);
        WorkersProgram program = launch(factory, arguments);
        program.primary.awaitEvent(0, "initialized");
        return program;
    }

    static WorkersProgram launch(ServerFactory factory, JsonObject launchArguments) throws Exception {
        WorkersProgram program = new WorkersProgram(factory);
        program.primary.request("initialize", "clientID", "vscode", "adapterID", "java", "pathFormat", "path", "linesStartAt1", true,
                "columnsStartAt1", true, "supportsRunInTerminalRequest", true, "supportsInvalidatedEvent", true);
        JsonObject response = program.primary.awaitResponse(program.primary.send("launch", launchArguments));
        assertTrue(response.toString(), response.get("success").getAsBoolean());
        return program;
    }

    static JsonObject createLaunchArguments(int threads, int exitCode) {
        return PrimaryClient.json("name", "Workers", "mainClass", "Workers", "projectName", "sharing", "args", threads + " " + exitCode,
                "classPaths", new String[]{new File(PROJECT, "bin").getAbsolutePath()}, "console", "internalConsole");
    }

    static synchronized IProviderContext createProviders() throws IOException {
        Path source = getSource();
        if (lines == null) {
            CompileUtils.compileFiles(PROJECT, Collections.singletonList(source.toString()));
            lines = Files.readAllLines(source);
        }
        return TestProviders.create(source, lines);
    }

    static Path getSource() throws IOException {
        return new File(PROJECT, "src/Workers.java").toPath().toRealPath();
    }

    /**
     * Gets the number of the line that ends with a comment.
     */
    static int line(String comment) {
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).endsWith(" // " + comment)) {
                return i + 1;
            }
        }
        throw new IllegalArgumentException(comment);
    }

    SharedSession getSession() {
        return ((SharedProtocolServer) server).getSession();
    }

    /**
     * Sets the breakpoints of the user.
     *
     * @param comments the comments on the lines, see {@link #line(String)}
     */
    JsonObject setUserBreakpoints(String... comments) throws Exception {
        JsonObject[] breakpoints = new JsonObject[comments.length];
        for (int i = 0; i < comments.length; i++) {
            breakpoints[i] = PrimaryClient.json("line", line(comments[i]));
        }
        return primary.request("setBreakpoints", "source", primary.createSource(getSource().toString()), "breakpoints", breakpoints);
    }

    void run() throws Exception {
        primary.request("setExceptionBreakpoints", "filters", new String[0]);
        primary.request("configurationDone");
    }

    /**
     * Runs the program without breakpoints. Its threads are in the middle of their work afterwards.
     *
     * @param threads the number of threads that it was started with
     * @return their ids
     */
    Long[] runFreely(int threads) throws Exception {
        setUserBreakpoints("total");
        run();
        Long[] threadIds = awaitStops(threads);
        setUserBreakpoints();
        for (long threadId : threadIds) {
            primary.request("continue", "threadId", threadId);
        }
        return threadIds;
    }

    /**
     * Waits until a number of threads are stopped at breakpoints of the user.
     *
     * @return their ids
     */
    Long[] awaitStops(int count) throws Exception {
        Set<Long> threadIds = new LinkedHashSet<>();
        while (threadIds.size() < count) {
            threadIds.add(primary.awaitEvent(0, "stopped", body -> !threadIds.contains(body.get("threadId").getAsLong())).get("threadId").getAsLong());
        }
        return threadIds.toArray(new Long[0]);
    }

    /**
     * Carries out an operation for a guest that must succeed.
     */
    static JsonObject call(Guest guest, String operation, Object... namesAndValues) throws Exception {
        return await(guest.request(operation, PrimaryClient.json(namesAndValues)));
    }

    static JsonObject await(CompletableFuture<Object> answer) throws Exception {
        try {
            return JsonUtils.toJsonTree(answer.get(30, TimeUnit.SECONDS), Object.class).getAsJsonObject();
        } catch (ExecutionException e) {
            throw e.getCause() instanceof GuestException ? (GuestException) e.getCause() : e;
        }
    }

    /**
     * Expects that an operation fails.
     *
     * @return the message for the guest
     */
    static String assertFails(String code, Guest guest, String operation, Object... namesAndValues) throws Exception {
        return assertFails(code, guest.request(operation, PrimaryClient.json(namesAndValues)));
    }

    static String assertFails(String code, CompletableFuture<Object> answer) throws Exception {
        try {
            throw new AssertionError("It should fail with " + code + ", but it answered " + await(answer));
        } catch (GuestException e) {
            assertEquals(e.getMessage(), code, e.getCode());
            return e.getMessage();
        }
    }

    static JsonObject setBreakpoint(Guest guest, String comment, Object... settings) throws Exception {
        JsonObject arguments = PrimaryClient.json(settings);
        arguments.addProperty("path", getSource().toString());
        arguments.addProperty("line", line(comment));
        return await(guest.request("setBreakpoint", arguments));
    }

    @Override
    public void close() throws Exception {
        try {
            primary.awaitResponse(primary.send("disconnect", PrimaryClient.json("terminateDebuggee", true)));
        } catch (IOException e) {
            // The session has ended before.
        }
        primary.close();
    }

    interface ServerFactory {
        ProtocolServer create(InputStream input, OutputStream output, IProviderContext providers);
    }
}
