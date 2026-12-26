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

import static com.microsoft.java.debug.plugin.internal.McpTestClient.getBody;
import static com.microsoft.java.debug.plugin.internal.McpTestClient.getError;
import static com.microsoft.java.debug.plugin.internal.McpTestClient.json;
import static com.microsoft.java.debug.plugin.internal.McpTestClient.waitUntil;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.net.ConnectException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/**
 * Tests everything about the endpoint that needs no program.
 */
public class McpEndpointTest {
    private static final long NO_SUCH_PROCESS = 999_999_999_999L;

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    private final JavaDebugServer server = new JavaDebugServer(JdtProviderContextFactory::createProviderContext, 10_000, 5_000);
    private final long pid = ProcessHandle.current().pid();
    private Path directory;

    @Before
    public void setUp() {
        directory = temporaryFolder.getRoot().toPath().resolve("endpoints");
    }

    @After
    public void tearDown() {
        McpEndpoint.stopCurrent();
        server.stop();
    }

    // ------------------------------------------------------------------------------------ start, stop, discovery file

    @Test
    public void endpointIsOffByDefault() {
        McpEndpoint.startIfEnabled();
        assertNull(McpEndpoint.getCurrent());
    }

    @Test
    public void systemPropertiesTurnTheEndpointOn() throws Exception {
        System.setProperty("java.debug.mcp.enabled", "true");
        System.setProperty("java.debug.mcp.dir", directory.toString());
        try {
            McpEndpoint.startIfEnabled();
        } finally {
            System.clearProperty("java.debug.mcp.enabled");
            System.clearProperty("java.debug.mcp.dir");
        }
        try (McpTestClient client = McpTestClient.connect(directory)) {
            JsonObject body = client.call("hello", json("protocolVersion", 1, "clientName", "test", "clientVersion", "1.0"));
            assertEquals(1, body.get("protocolVersion").getAsInt());
            assertEquals(pid, body.get("pid").getAsLong());
            assertEquals(McpEndpoint.getServerVersion(), body.get("serverVersion").getAsString());
            assertTrue(body.get("workspaceFolders").isJsonArray());
        }
    }

    @Test
    public void discoveryFileIsCompleteAndPrivate() throws Exception {
        long before = System.currentTimeMillis();
        McpEndpoint.start(directory);
        JsonObject info = McpTestClient.readDiscoveryFile(directory);

        assertEquals(Set.of("protocolVersion", "pid", "host", "port", "token", "startedAt", "serverVersion"), info.keySet());
        assertEquals(1, info.get("protocolVersion").getAsInt());
        assertEquals(pid, info.get("pid").getAsLong());
        assertEquals("127.0.0.1", info.get("host").getAsString());
        assertTrue(info.get("token").getAsString().matches("[0-9a-f]{64}"));
        assertTrue(info.get("startedAt").getAsLong() >= before);
        assertEquals(McpEndpoint.getServerVersion(), info.get("serverVersion").getAsString());

        String fileName = getFileName(pid, info.get("startedAt").getAsLong());
        assertEquals(Set.of(fileName), listFiles());
        assertOnlyUserHasAccess(directory, "rwx------");
        assertOnlyUserHasAccess(directory.resolve(fileName), "rw-------");
    }

    private static String getFileName(long pid, long startedAt) {
        return "java-debug-" + pid + "-" + startedAt + ".json";
    }

    private static void assertOnlyUserHasAccess(Path path, String posixPermissions) throws IOException {
        PosixFileAttributeView posix = Files.getFileAttributeView(path, PosixFileAttributeView.class);
        if (posix != null) {
            assertEquals(posixPermissions, PosixFilePermissions.toString(posix.readAttributes().permissions()));
            return;
        }
        List<AclEntry> entries = Files.getFileAttributeView(path, AclFileAttributeView.class).getAcl();
        assertEquals(entries.toString(), 1, entries.size());
        String user = entries.get(0).principal().getName().toLowerCase(Locale.ROOT);
        assertTrue(user, user.endsWith("\\" + System.getProperty("user.name").toLowerCase(Locale.ROOT)));
    }

    /**
     * The directory can be one that the user has for other things as well.
     */
    @Test
    public void oldFilesOfDeadProcessesAreDeleted() throws Exception {
        long recently = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(29);
        long longAgo = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(31);
        long parentPid = ProcessHandle.current().parent().orElseThrow().pid();
        Set<String> filesToDelete = Set.of(getFileName(NO_SUCH_PROCESS, longAgo), getFileName(NO_SUCH_PROCESS, longAgo) + ".tmp");
        // A process that isn't here can be one of another computer with the same home directory.
        Set<String> filesToKeep = Set.of(getFileName(NO_SUCH_PROCESS, recently), getFileName(parentPid, longAgo), "java-debug-notes.json",
                getFileName(NO_SUCH_PROCESS, longAgo) + ".bak", NO_SUCH_PROCESS + ".json", "2024.json", "1.txt");
        Files.createDirectories(directory);
        for (Set<String> files : List.of(filesToDelete, filesToKeep)) {
            for (String file : files) {
                Files.writeString(directory.resolve(file), "{}");
            }
        }

        McpEndpoint.start(directory);
        McpTestClient.readDiscoveryFile(directory);
        Set<String> files = listFiles();
        assertTrue(files.remove(McpTestClient.findDiscoveryFile(directory).getFileName().toString()));
        assertEquals(filesToKeep, files);

        McpEndpoint.stopCurrent();
        assertEquals(filesToKeep, listFiles());
    }

    private Set<String> listFiles() throws IOException {
        try (Stream<Path> files = Files.list(directory)) {
            return files.map(file -> file.getFileName().toString()).collect(Collectors.toSet());
        }
    }

    @Test
    public void failureToStartDoesNoHarm() throws Exception {
        Files.writeString(directory, "This is not a directory.");
        McpEndpoint.start(directory);
        waitUntil("the endpoint has given up", () -> McpEndpoint.getCurrent() == null);
        try (McpTestClient dapClient = McpTestClient.startDebugSession(server)) {
            dapClient.call("disconnect", json());
        }
    }

    @Test
    public void stopClosesEverything() throws Exception {
        McpEndpoint.start(directory);
        JsonObject info = McpTestClient.readDiscoveryFile(directory);
        try (McpTestClient client = McpTestClient.connect(directory, "test")) {
            McpEndpoint.stopCurrent();
            client.awaitEnd();
        }
        assertNull(McpEndpoint.getCurrent());
        assertEquals(Set.of(), listFiles());
        assertThrows(ConnectException.class, () -> new Socket(info.get("host").getAsString(), info.get("port").getAsInt()));
    }

    // ----------------------------------------------------------------------------------------------------- connection

    @Test
    public void clientWithoutTokenIsRefused() throws Exception {
        McpEndpoint.start(directory);
        JsonObject info = McpTestClient.readDiscoveryFile(directory);
        String host = info.get("host").getAsString();
        int port = info.get("port").getAsInt();
        String token = info.get("token").getAsString();
        String wrongToken = (token.startsWith("0") ? "1" : "0") + token.substring(1);

        try (Socket silent = new Socket(host, port); McpTestClient client = new McpTestClient(host, port, wrongToken)) {
            client.awaitEnd();
            silent.setSoTimeout(McpTestClient.TIMEOUT_SECONDS * 1_000);
            assertEquals("A client has 5 seconds to send the token.", -1, silent.getInputStream().read());
        }
        assertTrue("The token must be good for more than one connection.", canConnect() && canConnect());
    }

    private boolean canConnect() {
        try (McpTestClient client = McpTestClient.connect(directory, "test")) {
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    @Test
    public void malformedMessagesEndTheConnection() throws Exception {
        McpEndpoint.start(directory);
        for (String message : List.of(
                "\r\n\r\n",
                "x".repeat(100),
                "Content-Length: -5\r\n\r\n",
                "Content-Length: 2\r\nContent-Type: json\r\n\r\n{}",
                "Content-Length: 1048577\r\n\r\n",
                "Content-Length: 99999999999\r\n\r\n",
                "Content-Length: 1\r\n\r\n{",
                "Content-Length: 2\r\n\r\n[]",
                "Content-Length: 4\r\n\r\nnull",
                "Content-Length: 28\r\n\r\n{\"seq\":2,\"type\":\"request\"   }",
                "Content-Length: 57\r\n\r\n{\"seq\":2,\"type\":\"response\",\"command\":\"hello\",\"request_seq\"")) {
            try (McpTestClient client = McpTestClient.connect(directory, "test")) {
                client.sendRaw(message);
                client.awaitEnd();
            }
        }

        try (McpTestClient client = McpTestClient.connect(directory, "test")) {
            client.call("listSessions", json("ignored", "x".repeat(1_000_000)));
            client.stopSending();
            client.awaitEnd();
        }
    }

    @Test
    public void firstRequestMustBeHello() throws Exception {
        McpEndpoint.start(directory);
        try (McpTestClient client = McpTestClient.connect(directory)) {
            assertEquals("invalidRequest", client.fail("listSessions", json()));
            assertEquals("invalidRequest", client.fail("hello", json()));
            assertEquals("unsupportedVersion", client.fail("hello", json("protocolVersion", 2)));
            assertEquals("invalidRequest", client.fail("listSessions", json()));
            client.call("hello", json("protocolVersion", 1));
            client.call("listSessions", json());
        }
    }

    @Test
    public void wrongRequestsGetAnError() throws Exception {
        McpEndpoint.start(directory);
        try (McpTestClient client = McpTestClient.connect(directory, "test")) {
            assertEquals("invalidRequest", client.fail("fly", json()));
            assertEquals("invalidRequest", client.fail("threads", json()));
            assertEquals("noSuchSession", client.fail("threads", json("sessionId", "1-1")));
            assertEquals("invalidRequest", client.fail("endSession", json()));
            assertEquals("noSuchSession", client.fail("endSession", json("sessionId", "1-1")));
            assertEquals("invalidRequest", client.fail("cancel", json()));
            assertEquals("invalidRequest", client.fail("attach", json()));
            assertEquals("invalidRequest", client.fail("attach", json("port", 70_000)));
            assertEquals("noSuchProject", client.fail("attach", json("port", 5005, "projectName", "no-such-project")));
            assertEquals("noSuchProject", client.fail("launch", json("projectName", "no-such-project")));
            assertEquals("invalidRequest", client.fail("launch", json("cwd", "no-such-directory")));
            assertEquals("invalidRequest", client.fail("launch", json("env", json("NAME", json()))));
            assertEquals("invalidRequest", client.fail("launch", json("env", "NAME=value")));
            assertEquals(0, listSessions(client).size());
        }
    }

    @Test
    public void numberOfConnectionsIsLimited() throws Exception {
        McpEndpoint.start(directory);
        List<McpTestClient> clients = new ArrayList<>();
        try {
            for (int i = 0; i < 16; i++) {
                clients.add(McpTestClient.connect(directory, "test"));
            }
            try (McpTestClient client = McpTestClient.connect(directory)) {
                client.awaitEnd();
            }
            clients.get(0).close();
            waitUntil("the place of the closed connection is free", this::canConnect);
        } finally {
            for (McpTestClient client : clients) {
                client.close();
            }
        }
    }

    @Test
    public void numberOfPendingRequestsIsLimited() throws Exception {
        McpEndpoint.start(directory);
        try (McpTestClient dapClient = McpTestClient.startDebugSession(server); McpTestClient client = McpTestClient.connect(directory, "test")) {
            JsonObject arguments = json("sessionId", awaitOnlySession(client).get("sessionId").getAsString(), "timeoutMs", 600_000);
            int firstRequest = client.getSequenceNumber() + 1;
            List<CompletableFuture<JsonObject>> responses = new ArrayList<>();
            for (int i = 0; i < 32; i++) {
                responses.add(client.send("waitForStop", arguments));
            }
            assertEquals("busy", client.fail("listSessions", json()));
            assertTrue(client.call("cancel", json("requestSeq", firstRequest)).get("cancelled").getAsBoolean());
            assertEquals("cancelled", getError(responses.get(0)));
            waitUntil("there is room for another request", () -> client.request("listSessions", json()).get("success").getAsBoolean());
            assertFalse(responses.get(1).isDone());
        }
    }

    @Test
    public void answersComeInAnyOrder() throws Exception {
        McpEndpoint.start(directory);
        try (McpTestClient dapClient = McpTestClient.startDebugSession(server); McpTestClient client = McpTestClient.connect(directory, "test")) {
            JsonObject arguments = json("sessionId", awaitOnlySession(client).get("sessionId").getAsString(), "timeoutMs", 2_000);
            int request = client.getSequenceNumber() + 1;
            CompletableFuture<JsonObject> response = client.send("waitForStop", arguments);
            client.call("listSessions", json());
            assertFalse(response.isDone());
            assertEquals("timeout", getBody(response).get("outcome").getAsString());
            assertFalse(client.call("cancel", json("requestSeq", request)).get("cancelled").getAsBoolean());
        }
    }

    @Test
    public void clientThatDoesNotReadStopsOnlyItself() throws Exception {
        McpEndpoint.start(directory);
        JsonObject info = McpTestClient.readDiscoveryFile(directory);
        try (Socket socket = new Socket(info.get("host").getAsString(), info.get("port").getAsInt())) {
            String hello = "{\"seq\":1,\"type\":\"request\",\"command\":\"hello\",\"arguments\":{\"protocolVersion\":1}}";
            String start = "JavaDebug-Auth: " + info.get("token").getAsString() + "\r\n\r\nContent-Length: " + hello.length() + "\r\n\r\n" + hello;
            socket.getOutputStream().write(start.getBytes(StandardCharsets.US_ASCII));
            String list = "{\"seq\":2,\"type\":\"request\",\"command\":\"listSessions\"}";
            byte[] request = ("Content-Length: " + list.length() + "\r\n\r\n" + list).getBytes(StandardCharsets.US_ASCII);
            AtomicInteger sent = new AtomicInteger();
            Thread sender = new Thread(() -> {
                try {
                    while (true) {
                        socket.getOutputStream().write(request);
                        sent.incrementAndGet();
                    }
                } catch (IOException e) {
                    // The test is over.
                }
            });
            sender.setDaemon(true);
            sender.start();
            waitUntil("the endpoint reads no more requests", () -> {
                int before = sent.get();
                Thread.sleep(500);
                return before > 0 && sent.get() == before;
            });
            assertTrue(canConnect());
        }
    }

    // -------------------------------------------------------------------------------------------------- debug sessions

    @Test
    public void sessionsAreListed() throws Exception {
        McpEndpoint.start(directory);
        try (McpTestClient client = McpTestClient.connect(directory, "test")) {
            assertEquals(List.of(), listSessions(client));
            try (McpTestClient dapClient = McpTestClient.startDebugSession(server)) {
                JsonObject session = awaitOnlySession(client);
                assertTrue(session.get("sessionId").getAsString().matches(pid + "-\\d+"));
                assertEquals("unknown", session.get("kind").getAsString());
                assertEquals("user", session.get("startedBy").getAsString());
                assertEquals("starting", session.get("state").getAsString());
                assertFalse(session.get("mine").getAsBoolean());
                assertEquals("notAllowed", client.fail("endSession", json("sessionId", session.get("sessionId").getAsString())));
                assertEquals("Nobody joins by looking.", "", dapClient.getOutput());
            }
            waitUntil("the session that never started a program is forgotten", () -> listSessions(client).isEmpty());
        }
    }

    @Test
    public void lastEndedSessionsAreKept() throws Exception {
        McpEndpoint.start(directory);
        try (McpTestClient client = McpTestClient.connect(directory, "test")) {
            String oldestId = null;
            for (int i = 1; i <= 7; i++) {
                String name = "run " + i;
                try (McpTestClient dapClient = McpTestClient.startDebugSession(server)) {
                    // It fails, because it has no class path. What counts is that the client wanted to start a program.
                    dapClient.send("launch", json("name", name, "mainClass", "Main"));
                    waitUntil(name + " is there", () -> hasSession(client, name, "starting"));
                    oldestId = oldestId == null ? awaitOnlySession(client).get("sessionId").getAsString() : oldestId;
                }
                waitUntil(name + " has ended", () -> hasSession(client, name, "ended"));
            }

            List<JsonObject> sessions = listSessions(client);
            assertEquals(List.of("run 3", "run 4", "run 5", "run 6", "run 7"),
                    sessions.stream().map(session -> session.get("name").getAsString()).toList());
            assertEquals("noSuchSession", client.fail("output", json("sessionId", oldestId)));
            JsonObject arguments = json("sessionId", sessions.get(0).get("sessionId").getAsString());
            assertEquals("ended", client.call("waitForStop", arguments).get("outcome").getAsString());
            assertTrue(client.call("output", arguments).has("chunks"));
            assertEquals("sessionEnded", client.fail("threads", arguments));
            assertEquals("sessionEnded", client.fail("endSession", arguments));
        }
    }

    private static boolean hasSession(McpTestClient client, String name, String state) throws Exception {
        return listSessions(client).stream().anyMatch(session ->
                session.has("name") && name.equals(session.get("name").getAsString()) && state.equals(session.get("state").getAsString()));
    }

    private static List<JsonObject> listSessions(McpTestClient client) throws Exception {
        List<JsonObject> sessions = new ArrayList<>();
        for (JsonElement session : client.call("listSessions", json()).getAsJsonArray("sessions")) {
            sessions.add(session.getAsJsonObject());
        }
        return sessions;
    }

    private static JsonObject awaitOnlySession(McpTestClient client) throws Exception {
        waitUntil("there is one session", () -> listSessions(client).size() == 1);
        return listSessions(client).get(0);
    }
}
