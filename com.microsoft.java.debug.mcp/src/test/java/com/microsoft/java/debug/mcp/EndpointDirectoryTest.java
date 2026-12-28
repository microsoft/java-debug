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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class EndpointDirectoryTest {
    @Rule
    public final TemporaryFolder root = new TemporaryFolder();

    private final List<FakeEndpoint> endpoints = new ArrayList<>();
    private Path files;
    private Path project;
    private EndpointDirectory directory;

    @Before
    public void createFolders() throws Exception {
        files = root.newFolder("endpoints").toPath();
        project = Files.createDirectories(root.getRoot().toPath().resolve("work/project"));
        directory = new EndpointDirectory(files, new WorkingFolder(project));
    }

    @After
    public void closeEndpoints() throws Exception {
        for (FakeEndpoint endpoint : endpoints) {
            endpoint.close();
        }
    }

    private FakeEndpoint start(Path... workspaceFolders) throws Exception {
        String[] folders = List.of(workspaceFolders).stream().map(Path::toString).toArray(String[]::new);
        FakeEndpoint endpoint = new FakeEndpoint(files, folders);
        endpoints.add(endpoint);
        return endpoint;
    }

    private List<String> connect() throws Exception {
        return directory.connect().stream().map(connection -> connection.getInfo().token).collect(Collectors.toList());
    }

    private String connectAndFail() throws Exception {
        try {
            directory.connect();
        } catch (ToolException e) {
            return e.getMessage();
        }
        fail("There was a debugger.");
        return null;
    }

    private static void assertContains(String text, String part) {
        assertTrue(text, text.contains(part));
    }

    @Test
    public void testNoEndpoint() throws Exception {
        String message = connectAndFail();
        assertContains(message, "No Java debugger is running for this project. That is normal until");
        assertContains(message, "a Java file with a main method, or press F5");
        assertContains(message, "java.jdt.ls.vmargs");
        assertContains(message, "-Djava.debug.mcp.enabled=true");
        assertContains(message, project.toString());
        assertContains(message, files.toString());
    }

    @Test
    public void testNoFolder() throws Exception {
        directory = new EndpointDirectory(files.resolve("missing"), new WorkingFolder(project));
        assertContains(connectAndFail(), "No Java debugger is running for this project.");
    }

    @Test
    public void testFileOfDeadProcess() throws Exception {
        Process process = new ProcessBuilder(ProcessHandle.current().info().command().get(), "-version").redirectErrorStream(true).start();
        process.getInputStream().readAllBytes();
        process.waitFor();
        start(project).writeFile(process.pid(), 0);
        assertContains(connectAndFail(), "No Java debugger is running for this project.");
    }

    @Test
    public void testPortWithoutAnswer() throws Exception {
        FakeEndpoint endpoint = start(project);
        byte[] file = Files.readAllBytes(endpoint.file);
        endpoint.close();
        Files.write(endpoint.file, file);
        assertContains(connectAndFail(), "No Java debugger can be used:\n- The debugger of process " + ProcessHandle.current().pid() + " can't be reached:");
    }

    @Test
    public void testPortOfSomethingElse() throws Exception {
        try (ServerSocket other = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            Files.write(files.resolve("java-debug-1-1.json"), String.format("{\"pid\":%d,\"host\":\"127.0.0.1\",\"port\":%d,\"token\":\"a\"}",
                    ProcessHandle.current().pid(), other.getLocalPort()).getBytes(StandardCharsets.UTF_8));
            Thread thread = new Thread(() -> {
                try {
                    other.accept().getOutputStream().write("HTTP/1.1 400 Bad Request\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                } catch (Exception e) {
                    // The test fails.
                }
            });
            thread.setDaemon(true);
            thread.start();
            assertContains(connectAndFail(), "refused the connection");
        }
    }

    @Test
    public void testFileThatIsNoJson() throws Exception {
        Files.write(files.resolve("java-debug-1-1.json"), "{\"pid\":".getBytes(StandardCharsets.UTF_8));
        Files.write(files.resolve("java-debug-2-1.json"), "{\"pid\":1}".getBytes(StandardCharsets.UTF_8));
        Files.write(files.resolve("java-debug-3-1.json"), new byte[0]);
        Files.write(files.resolve("java-debug-4-1.json.tmp"), "x".getBytes(StandardCharsets.UTF_8));
        Files.write(files.resolve("notes.json"), "x".getBytes(StandardCharsets.UTF_8));
        String message = connectAndFail();
        assertContains(message, "java-debug-1-1.json can't be read");
        assertContains(message, "java-debug-2-1.json is not complete");
        assertContains(message, "java-debug-3-1.json is not complete");
        assertFalse(message, message.contains("notes.json") || message.contains("java-debug-4"));
        // Broken files of others don't matter if there is a debugger.
        FakeEndpoint endpoint = start(project);
        assertEquals(List.of(endpoint.token), connect());
    }

    /**
     * What to do about it must be there, no matter how much is wrong.
     */
    @Test
    public void testManyProblems() throws Exception {
        for (int i = 0; i < 200; i++) {
            Files.write(files.resolve("java-debug-" + i + "-1.json"), "{".getBytes(StandardCharsets.UTF_8));
        }
        String message = connectAndFail();
        assertTrue(Text.countBytes(message) + " bytes", Text.countBytes(message) < Text.MAX_BYTES);
        assertTrue(message, message.matches("(?s)No Java debugger can be used:\n- .*\n- and \\d+ more\nAsk the user to do this in VS Code.*"));
        assertContains(message, "-Djava.debug.mcp.enabled=true");
        assertContains(message, files.toString());
    }

    @Test
    public void testFolderMayBeAboveOrBelow() throws Exception {
        FakeEndpoint below = start(Files.createDirectories(project.resolve("module/sub")));
        FakeEndpoint same = start(root.getRoot().toPath(), project);
        FakeEndpoint above = start(project.getParent());
        start(root.newFolder("other").toPath());
        start(project.resolveSibling("project2"));
        start();
        assertEquals(List.of(same.token, above.token, below.token), connect());
    }

    @Test
    public void testNoFolderMatches() throws Exception {
        FakeEndpoint other = start(root.newFolder("other").toPath());
        start();
        String message = connectAndFail();
        assertContains(message, "The Java debugger is running, but not for this project.");
        assertContains(message, "Working folder: " + project);
        assertContains(message, "- " + root.getRoot().toPath().resolve("other"));
        assertContains(message, "- a window without a folder");
        assertContains(message, "Ask the user to open the working folder in VS Code, and in it a Java file with a main method.");
        // It must not keep connections that it does not use.
        long end = System.currentTimeMillis() + FakeEndpoint.TIMEOUT_MS;
        while (other.countConnections() > 0 && System.currentTimeMillis() < end) {
            Thread.sleep(5);
        }
        assertEquals(0, other.countConnections());
    }

    @Test
    public void testOtherFolderAndFailure() throws Exception {
        Path other = root.newFolder("other").toPath();
        start(other);
        start(project).fail("hello", "unsupportedVersion", "Version 1 is not supported.");
        String message = connectAndFail();
        assertTrue(message, message.startsWith("No Java debugger that can be used has this project open.\n"
                + "These could not be used, and one of them may be the right one:\n- The debugger of process "));
        assertContains(message, "Version 1 is not supported. The debugger in VS Code and this MCP server do not fit together.");
        assertContains(message, "\nFolders that are open in VS Code:\n- " + other + "\nAsk the user to");
    }

    /**
     * Another process can get the id of a debugger that was killed. But if the clock was changed, the debugger can be there nevertheless.
     */
    @Test
    public void testProcessThatIsYoungerThanTheFile() throws Exception {
        long processStart = ProcessHandle.current().info().startInstant().get().toEpochMilli();
        FakeEndpoint old = start(project);
        old.writeFile(ProcessHandle.current().pid(), processStart - 1);
        assertEquals(List.of(old.token), connect());

        directory = new EndpointDirectory(files, new WorkingFolder(project));
        FakeEndpoint endpoint = start(project.getParent());
        assertEquals(List.of(endpoint.token), connect());
        assertEquals(1, old.getRequests("hello").size());

        endpoint.close();
        byte[] file = Files.readAllBytes(old.file);
        old.close();
        Files.write(old.file, file);
        directory = new EndpointDirectory(files, new WorkingFolder(project));
        assertContains(connectAndFail(), "No Java debugger is running for this project.");
    }

    /**
     * It takes seconds to find out that a debugger hangs, so that must not happen at each call.
     */
    @Test
    public void testDebuggerThatHangs() throws Exception {
        FakeEndpoint hanging = start(project);
        hanging.answer("hello", arguments -> {
            throw new InterruptedException();
        });
        assertContains(connectAndFail(), "The debugger did not answer within 5 s.");
        FakeEndpoint endpoint = start(project.getParent());
        assertEquals(List.of(endpoint.token), connect());
        assertEquals(1, hanging.getRequests("hello").size());

        // If there is no other, it is worth the time.
        hanging.answer("hello", "{'workspaceFolders':[" + ToolTestBase.quote(project) + "]}");
        endpoint.close();
        long end = System.currentTimeMillis() + FakeEndpoint.TIMEOUT_MS;
        while (!connect().contains(hanging.token) && System.currentTimeMillis() < end) {
            Thread.sleep(5);
        }
        assertEquals(List.of(hanging.token), connect());
    }

    @Test
    public void testPathsAreComparedLikeTheFileSystemDoes() throws Exception {
        boolean isWindows = System.getProperty("os.name").startsWith("Windows");
        FakeEndpoint endpoint = start(isWindows ? Path.of(project.toString().toUpperCase(Locale.ROOT)) : project.resolve("../project"));
        assertEquals(List.of(endpoint.token), connect());
    }

    @Test
    public void testConnectionStaysOpen() throws Exception {
        FakeEndpoint endpoint = start(project);
        EndpointConnection connection = directory.connect().get(0);
        assertSame(connection, directory.connect().get(0));
        assertEquals(1, endpoint.getRequests("hello").size());
    }

    @Test
    public void testConnectsAgainAfterBreak() throws Exception {
        FakeEndpoint endpoint = start(project);
        EndpointConnection connection = directory.connect().get(0);
        endpoint.breakConnections();
        long end = System.currentTimeMillis() + FakeEndpoint.TIMEOUT_MS;
        while (!connection.isClosed() && System.currentTimeMillis() < end) {
            Thread.sleep(5);
        }
        assertNotSame(connection, directory.connect().get(0));
        assertEquals(2, endpoint.getRequests("hello").size());
    }

    @Test
    public void testLatestOfTwoServersForOneFolder() throws Exception {
        FakeEndpoint latest = start(project);
        FakeEndpoint old = start(project);
        old.writeFile(ProcessHandle.current().pid(), ProcessHandle.current().info().startInstant().get().toEpochMilli());
        assertEquals(List.of(latest.token, old.token), connect());
    }

    @Test
    public void testNewServerIsFoundWhileAnotherIsConnected() throws Exception {
        FakeEndpoint first = start(project.getParent());
        assertEquals(List.of(first.token), connect());
        FakeEndpoint second = start(project);
        assertEquals(List.of(second.token, first.token), connect());
    }

    @Test
    public void testClientName() throws Exception {
        FakeEndpoint endpoint = start(project);
        directory.setClient("Claude Code", "2.1");
        directory.connect();
        assertEquals("Claude Code", endpoint.getRequests("hello").get(0).get("clientName").getAsString());
        assertEquals("2.1", endpoint.getRequests("hello").get(0).get("clientVersion").getAsString());
    }

    @Test
    public void testRefusedVersion() throws Exception {
        FakeEndpoint endpoint = start(project);
        endpoint.fail("hello", "unsupportedVersion", "Version 1 is not supported.");
        assertContains(connectAndFail(), "refused the connection: Version 1 is not supported. The debugger in VS Code and this MCP server do not fit together.");
    }
}
