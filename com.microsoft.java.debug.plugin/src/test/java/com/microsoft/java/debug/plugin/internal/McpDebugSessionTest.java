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

import static com.microsoft.java.debug.plugin.internal.McpTestClient.getError;
import static com.microsoft.java.debug.plugin.internal.McpTestClient.json;
import static com.microsoft.java.debug.plugin.internal.McpTestClient.waitUntil;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Hashtable;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.eclipse.core.resources.IFolder;
import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.IProjectDescription;
import org.eclipse.core.resources.IncrementalProjectBuilder;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.jdt.core.IClasspathEntry;
import org.eclipse.jdt.core.JavaCore;
import org.eclipse.jdt.launching.JavaRuntime;
import org.junit.After;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.microsoft.java.debug.core.DebugSession;
import com.microsoft.java.debug.core.DebugSettings;
import com.microsoft.java.debug.core.IEvaluatableBreakpoint;
import com.microsoft.java.debug.core.adapter.IEvaluationProvider;
import com.microsoft.java.debug.core.adapter.IProviderContext;
import com.sun.jdi.BooleanValue;
import com.sun.jdi.ClassType;
import com.sun.jdi.StringReference;
import com.sun.jdi.ThreadReference;
import com.sun.jdi.Value;
import com.sun.jdi.VirtualMachine;

/**
 * Tests the endpoint with real programs: in the session of a DAP client, and in sessions that are started through the endpoint.
 */
public class McpDebugSessionTest {
    private static final String PROJECT_NAME = "mcp-test-project";
    private static final String WORKERS_SOURCE = String.join("\n",
            "public class Workers {",
            "    static volatile int total;",
            "    static volatile boolean stop;",
            "    static volatile boolean firstCallRuns;",
            "    static volatile boolean secondCallRuns;",
            "    static volatile boolean secondCallMayEnd;",
            "",
            "    public static void main(String[] args) throws Exception {",
            "        Thread first = new Thread(Workers::work, \"first\");",
            "        Thread second = new Thread(Workers::work, \"second\");",
            "        first.start();",
            "        second.start();",
            "        first.join();",
            "        second.join();",
            "        System.out.println(\"stopped\");",
            "        System.exit(3);",
            "    }",
            "",
            "    private static void work() {",
            "        for (int i = 0; i < 6000 && !stop; i++) {",
            "            int square = i * i; // line: square",
            "            add(square); // line: add",
            "            pause(); // line: pause",
            "        }",
            "    }",
            "",
            "    private static synchronized void add(int value) {",
            "        total += value;",
            "    }",
            "",
            "    private static void pause() {",
            "        try {",
            "            Thread.sleep(10);",
            "        } catch (InterruptedException e) {",
            "            stop = true;",
            "        }",
            "    }",
            "",
            "    // The rest is for evaluations. The first call ends while the second one runs.",
            "    Workers() {",
            "        firstCallRuns = true;",
            "        while (!secondCallRuns) {",
            "            pause();",
            "        }",
            "    }",
            "",
            "    static void failLater() {",
            "        secondCallRuns = true;",
            "        while (!secondCallMayEnd) {",
            "            pause();",
            "        }",
            "        throw new IllegalStateException(\"expected\");",
            "    }",
            "",
            "    static void loadLateAgainAndAgain() {",
            "        Thread loader = new Thread(() -> {",
            "            java.net.URL[] classPath = {Workers.class.getProtectionDomain().getCodeSource().getLocation()};",
            "            while (!stop) {",
            "                try (java.net.URLClassLoader classLoader = new java.net.URLClassLoader(classPath, null)) {",
            "                    Class.forName(\"Workers$Late\", true, classLoader);",
            "                    Thread.sleep(5);",
            "                } catch (Exception e) {",
            "                    throw new IllegalStateException(e);",
            "                }",
            "            }",
            "        }, \"loader\");",
            "        loader.setDaemon(true);",
            "        loader.start();",
            "    }",
            "",
            "    static class Late {",
            "        static void run() {",
            "            System.out.println(\"late\"); // line: late",
            "        }",
            "    }",
            "}",
            "");
    private static final String HELLO_SOURCE = String.join("\n",
            "package hello;",
            "",
            "public class Hello {",
            "    public static void main(String[] args) throws Exception {",
            "        System.out.println(\"args=\" + String.join(\",\", args));",
            "        System.out.println(\"cwd=\" + System.getProperty(\"user.dir\"));",
            "        System.out.println(\"env=\" + System.getenv(\"MCP_TEST\") + \" property=\" + System.getProperty(\"mcp.test\"));",
            "        System.out.println(\"Gr\\u00fc\\u00dfe \\u65e5\\u672c\");",
            "        System.err.println(\"error\");",
            "        if (System.getenv(\"MCP_FILE\") != null) {",
            "            new java.io.File(System.getenv(\"MCP_FILE\")).createNewFile();",
            "        }",
            "        System.exit(4);",
            "    }",
            "}",
            "");

    private static Hashtable<String, String> initialJavaCoreOptions;
    private static IProject project;
    private static Path workersFile;
    private static Path helloFile;

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    private JavaDebugServer server;
    private volatile IProviderContext providers;
    private McpTestClient client;

    @BeforeClass
    public static void createProject() throws Exception {
        initialJavaCoreOptions = JavaCore.getOptions();
        project = ResourcesPlugin.getWorkspace().getRoot().getProject(PROJECT_NAME);
        project.create(null);
        project.open(null);
        project.setDefaultCharset(StandardCharsets.UTF_8.name(), null);
        IProjectDescription description = project.getDescription();
        description.setNatureIds(new String[] {JavaCore.NATURE_ID});
        project.setDescription(description, null);
        IFolder sourceFolder = project.getFolder("src");
        sourceFolder.create(true, true, null);
        IFolder outputFolder = project.getFolder("bin");
        outputFolder.create(true, true, null);
        IClasspathEntry[] classPath = {JavaCore.newSourceEntry(sourceFolder.getFullPath()), JavaRuntime.getDefaultJREContainerEntry()};
        JavaCore.create(project).setRawClasspath(classPath, outputFolder.getFullPath(), null);

        sourceFolder.getFolder("hello").create(true, true, null);
        workersFile = createSource("src/Workers.java", WORKERS_SOURCE);
        helloFile = createSource("src/hello/Hello.java", HELLO_SOURCE);
        project.build(IncrementalProjectBuilder.FULL_BUILD, null);
    }

    private static Path createSource(String path, String source) throws Exception {
        project.getFile(path).create(new ByteArrayInputStream(source.getBytes(StandardCharsets.UTF_8)), true, null);
        return project.getFile(path).getLocation().toPath();
    }

    @AfterClass
    public static void deleteProject() throws Exception {
        project.delete(true, true, null);
        JavaCore.setOptions(new Hashtable<>(initialJavaCoreOptions));
    }

    @Before
    public void setUp() throws Exception {
        server = new JavaDebugServer(() -> {
            providers = JdtProviderContextFactory.createProviderContext();
            return providers;
        }, 10_000, 5_000);
        Path directory = temporaryFolder.getRoot().toPath().resolve("endpoints");
        McpEndpoint.start(directory);
        client = McpTestClient.connect(directory, "test");
    }

    @After
    public void tearDown() throws Exception {
        client.close();
        McpEndpoint.stopCurrent();
        server.stop();
        try {
            waitUntil("no program is left", () -> findPrograms().isEmpty());
        } finally {
            // The next tests count programs as well.
            findPrograms().forEach(ProcessHandle::destroyForcibly);
        }
    }

    /**
     * Finds the programs that were started by this process, that is by a debug session.
     */
    private static List<ProcessHandle> findPrograms() {
        return ProcessHandle.current().children().filter(process -> process.info().command().orElse("").contains("java")).toList();
    }

    // ----------------------------------------------------------------------------------------- the session of a DAP client

    @Test
    public void clientWorksInTheSessionOfTheUser() throws Exception {
        try (McpTestClient user = startWorkers()) {
            String sessionId = awaitSession("running");
            JsonObject breakpoint = client.call("setBreakpoint", json("sessionId", sessionId, "path", workersFile.toString(), "line", findLine("add"),
                    "condition", "i % 2 == 1 && Thread.currentThread().getName().equals(\"first\")")).getAsJsonObject("breakpoint");
            JsonObject stop = awaitStop(sessionId, 0);
            long threadId = stop.get("threadId").getAsLong();
            assertEquals("breakpoint", stop.get("reason").getAsString());
            assertEquals("first", stop.get("threadName").getAsString());
            assertEquals("mcp", stop.get("causedBy").getAsString());
            assertEquals(breakpoint.get("id"), stop.getAsJsonArray("hitBreakpointIds").get(0));
            assertEquals(threadId, user.awaitEvent("stopped").get("threadId").getAsLong());
            assertTrue(user.getOutput(), user.getOutput().contains("[MCP] test joined this debug session."));

            JsonObject thread = json("sessionId", sessionId, "threadId", threadId);
            JsonObject frame = client.call("stackTrace", thread).getAsJsonArray("frames").get(0).getAsJsonObject();
            assertEquals(findLine("add"), frame.get("line").getAsInt());
            assertEquals(workersFile, Path.of(frame.getAsJsonObject("source").get("path").getAsString()));
            Map<String, String> variables = readVariables(client.call("variables", thread));
            int i = Integer.parseInt(variables.get("i"));
            assertEquals(1, i % 2);
            assertEquals(Map.of("i", String.valueOf(i), "square", String.valueOf(i * i)), variables);
            assertEquals(String.valueOf(i * i + 1), evaluate(thread, "square + 1"));

            JsonObject change = thread.deepCopy();
            change.addProperty("name", "square");
            change.addProperty("value", "-1");
            client.call("setVariable", change);
            assertEquals(threadId, user.awaitEvent("invalidated").get("threadId").getAsLong());
            assertEquals("-1", readTopFrameAsUser(user, threadId).get("square"));

            JsonObject step = thread.deepCopy();
            step.addProperty("kind", "over");
            step.addProperty("stopId", stop.get("stopId").getAsLong());
            long afterStopId = client.call("step", step).get("afterStopId").getAsLong();
            JsonObject secondStop = awaitStop(sessionId, afterStopId);
            assertEquals("step", secondStop.get("reason").getAsString());
            assertEquals(threadId, user.awaitEvent("continued").get("threadId").getAsLong());
            assertEquals("step", user.awaitEvent("stopped").get("reason").getAsString());
            assertEquals(findLine("pause"), client.call("stackTrace", thread).getAsJsonArray("frames").get(0).getAsJsonObject().get("line").getAsInt());

            assertEquals("true", evaluate(thread, "stop = true"));
            assertEquals("staleStop", client.fail("step", step));
            JsonObject resume = thread.deepCopy();
            resume.addProperty("stopId", stop.get("stopId").getAsLong());
            assertEquals("staleStop", client.fail("continue", resume));
            resume.addProperty("stopId", secondStop.get("stopId").getAsLong());
            client.call("continue", resume);
            assertEquals(threadId, user.awaitEvent("continued").get("threadId").getAsLong());
            JsonObject outcome = client.call("waitForStop", json("sessionId", sessionId, "afterStopId", secondStop.get("stopId").getAsLong()));
            assertEquals("ended", outcome.get("outcome").getAsString());
            assertEquals(3, outcome.get("exitCode").getAsInt());
            user.awaitEvent("terminated");
        }
    }

    @Test
    public void nothingStandsStillWhenTheClientIsGone() throws Exception {
        try (McpTestClient user = startWorkers(); McpTestClient observer = McpTestClient.connect(getDirectory(), "observer")) {
            String sessionId = awaitSession("running");
            client.call("setBreakpoint", json("sessionId", sessionId, "path", workersFile.toString(), "line", findLine("add"),
                    "condition", "Thread.currentThread().getName().equals(\"second\")"));
            long clientsThread = user.awaitEvent("stopped").get("threadId").getAsLong();
            JsonObject breakpoint = json("line", findLine("square"), "condition", "Thread.currentThread().getName().equals(\"first\")");
            user.call("setBreakpoints", json("source", json("path", workersFile.toString()), "breakpoints", List.of(breakpoint)));
            long usersThread = user.awaitEvent("stopped").get("threadId").getAsLong();
            assertEquals(2, getSession(sessionId).getAsJsonArray("stoppedThreads").size());

            client.close();
            assertEquals(clientsThread, user.awaitEvent("continued").get("threadId").getAsLong());
            user.awaitEvent("output", body -> body.get("output").getAsString().contains("[MCP] test left this debug session."));
            client = observer;
            JsonObject session = getSession(sessionId);
            assertEquals(1, session.getAsJsonArray("stoppedThreads").size());
            assertEquals(usersThread, session.getAsJsonArray("stoppedThreads").get(0).getAsJsonObject().get("threadId").getAsLong());
            JsonObject breakpoints = client.call("listBreakpoints", json("sessionId", sessionId));
            assertEquals(1, breakpoints.getAsJsonArray("breakpoints").size());
            assertEquals("user", breakpoints.getAsJsonArray("breakpoints").get(0).getAsJsonObject().get("owner").getAsString());

            JsonObject thread = json("sessionId", sessionId, "threadId", usersThread);
            int total = Integer.parseInt(evaluate(thread, "total"));
            waitUntil("the thread of the client that left goes on", () -> Integer.parseInt(evaluate(thread, "total")) != total);
            user.call("continue", json("threadId", usersThread));
            assertEquals(usersThread, user.awaitEvent("stopped").get("threadId").getAsLong());
            user.call("disconnect", json("terminateDebuggee", true));
            waitUntil("the session has ended", () -> "ended".equals(getSession(sessionId).get("state").getAsString()));
        }
    }

    @Test
    public void claimEndsWhenNobodyUsesIt() throws Exception {
        try (McpTestClient user = startWorkers(); McpTestClient other = McpTestClient.connect(getDirectory(), "other")) {
            String sessionId = awaitSession("running");
            long threadId = setBreakpointAndWait(sessionId, "add").get("threadId").getAsLong();
            assertEquals("invalidRequest", client.fail("claimThread", json("sessionId", sessionId, "threadId", threadId, "ttlSeconds", 0)));
            JsonObject claim = client.call("claimThread", json("sessionId", sessionId, "threadId", threadId, "ttlSeconds", 1, "label", "agent"));
            assertEquals(1, claim.get("expiresInSeconds").getAsInt());
            assertEquals("claimed", other.fail("continue", json("sessionId", sessionId, "threadId", threadId)));

            assertEquals(threadId, user.awaitEvent("continued").get("threadId").getAsLong());
            assertEquals("noSuchClaim", client.fail("releaseThread", json("sessionId", sessionId, "claimId", claim.get("claimId").getAsString())));
        }
    }

    @Test
    public void codeRunsInAThreadThatIsSuspendedTwice() throws Exception {
        try (McpTestClient user = startWorkers()) {
            String sessionId = awaitSession("running");
            JsonObject stop = setBreakpointAndWait(sessionId, "add");
            long threadId = stop.get("threadId").getAsLong();
            user.call("pauseAll", json("threadId", threadId));
            JsonObject list = client.call("evaluate", json("sessionId", sessionId, "threadId", threadId,
                    "expression", "java.util.Arrays.asList(new java.math.BigInteger(\"12\"))")).getAsJsonObject("value");

            user.call("pauseAll", json("threadId", threadId));
            JsonObject elements = client.call("variables", json("sessionId", sessionId, "handle", list.get("handle").getAsString()));
            assertEquals("They come from the method toArray() of the list.", Set.of("0"), readVariables(elements).keySet());

            user.call("pauseAll", json("threadId", threadId));
            ThreadReference thread = findThread(threadId);
            Value name = providers.getProvider(IEvaluationProvider.class).evaluate("getName()", thread, thread)
                    .get(McpTestClient.TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertEquals(stop.get("threadName").getAsString(), ((StringReference) name).value());

            user.call("continueAll", json("threadId", threadId));
            awaitStop(sessionId, stop.get("stopId").getAsLong());
        }
    }

    @Test
    public void conditionOfABreakpointDoesNotEndAPause() throws Exception {
        try (McpTestClient user = startWorkers()) {
            long threadId = setBreakpointAndWait(awaitSession("running"), "add").get("threadId").getAsLong();
            IEvaluatableBreakpoint breakpoint = (IEvaluatableBreakpoint) new DebugSession(getProgram()).createBreakpoint("Workers", findLine("add"), 0,
                    "String.valueOf(i).isEmpty()", null);
            getProgram().suspend();
            CompletableFuture<Value> condition = providers.getProvider(IEvaluationProvider.class).evaluateForBreakpoint(breakpoint, findThread(threadId));
            Thread.sleep(1_000);
            assertFalse("The program is still paused.", condition.isDone());
            getProgram().resume();
            assertFalse(((BooleanValue) condition.get(McpTestClient.TIMEOUT_SECONDS, TimeUnit.SECONDS)).value());
        }
    }

    @Test
    public void evaluationDoesNotResumeWhatAnEventHasSuspended() throws Exception {
        try (McpTestClient user = startWorkers()) {
            String sessionId = awaitSession("running");
            JsonObject thread = json("sessionId", sessionId, "threadId", setBreakpointAndWait(sessionId, "add").get("threadId").getAsLong());
            // Because of this breakpoint all threads are suspended for a moment whenever the class is loaded.
            client.call("setBreakpoint", json("sessionId", sessionId, "path", workersFile.toString(), "line", findLine("late")));
            evaluate(thread, "loadLateAgainAndAgain()");
            String round = evaluate(thread, "String.valueOf(i)");
            for (int i = 0; i < 20; i++) {
                assertEquals("The thread must stay at its breakpoint.", round, evaluate(thread, "String.valueOf(i)"));
            }
        }
    }

    @Test
    public void evaluationWaitsForConditionInAnotherThread() throws Exception {
        DebugSettings.getCurrent().suspendAllThreads = true;
        try (McpTestClient user = startWorkers()) {
            String sessionId = awaitSession("running");
            long threadId = setBreakpointAndWait(sessionId, "add").get("threadId").getAsLong();
            String round = evaluate(json("sessionId", sessionId, "threadId", threadId), "i");
            ThreadReference thread = findThread(threadId);
            ThreadReference otherThread = getProgram().allThreads().stream()
                    .filter(candidate -> Set.of("first", "second").contains(candidate.name()) && candidate.uniqueID() != threadId).findFirst().get();
            int suspendCount = thread.suspendCount();
            // It is suspended twice if both threads got to the breakpoint at the same time.
            for (int count = otherThread.suspendCount(); count > 0; count--) {
                otherThread.resume();
            }
            waitUntil("the other thread has suspended all threads as well", () -> thread.suspendCount() == suspendCount + 1);

            IEvaluationProvider provider = providers.getProvider(IEvaluationProvider.class);
            IEvaluatableBreakpoint breakpoint = (IEvaluatableBreakpoint) new DebugSession(getProgram()).createBreakpoint("Workers", findLine("add"), 0,
                    "failLater()", null);
            CompletableFuture<Value> condition = provider.evaluateForBreakpoint(breakpoint, otherThread);
            ClassType workers = (ClassType) getProgram().classesByName("Workers").get(0);
            waitUntil("the condition is evaluated", () -> ((BooleanValue) workers.getValue(workers.fieldByName("secondCallRuns"))).value());
            CompletableFuture<Value> evaluation = CompletableFuture.supplyAsync(() -> provider.evaluate("String.valueOf(i)", thread, 0))
                    .thenCompose(value -> value);
            Thread.sleep(1_000);
            assertFalse(evaluation.isDone());
            assertEquals("The breakpoint of the other thread will remove one of them.", suspendCount + 1, thread.suspendCount());

            workers.setValue(workers.fieldByName("secondCallMayEnd"), getProgram().mirrorOf(true));
            condition.get(McpTestClient.TIMEOUT_SECONDS, TimeUnit.SECONDS);
            // Otherwise the other thread would suspend all threads again while the expression is evaluated.
            getProgram().eventRequestManager().deleteAllBreakpoints();
            getProgram().resume();
            assertEquals("The thread must stay at its breakpoint.", round,
                    ((StringReference) evaluation.get(McpTestClient.TIMEOUT_SECONDS, TimeUnit.SECONDS)).value());
            assertTrue(thread.isSuspended());
        } finally {
            DebugSettings.getCurrent().suspendAllThreads = false;
        }
    }

    @Test
    public void requestTimeoutIsBackAfterOverlappingEvaluations() throws Exception {
        try (McpTestClient user = startWorkers()) {
            String sessionId = awaitSession("running");
            setBreakpointAndWait(sessionId, "add");
            waitUntil("both threads have stopped", () -> getSession(sessionId).getAsJsonArray("stoppedThreads").size() == 2);
            List<Long> threadIds = new ArrayList<>();
            getSession(sessionId).getAsJsonArray("stoppedThreads").forEach(stop -> threadIds.add(stop.getAsJsonObject().get("threadId").getAsLong()));
            org.eclipse.jdi.VirtualMachine program = (org.eclipse.jdi.VirtualMachine) getProgram();
            assertEquals(DebugSettings.getCurrent().jdwpRequestTimeout, program.getRequestTimeout());

            ClassType workers = (ClassType) getProgram().classesByName("Workers").get(0);
            CompletableFuture<JsonObject> firstCall = client.send("evaluate",
                    json("sessionId", sessionId, "threadId", threadIds.get(0), "expression", "new Workers()"));
            waitUntil("the first call runs", () -> ((BooleanValue) workers.getValue(workers.fieldByName("firstCallRuns"))).value());
            CompletableFuture<JsonObject> secondCall = client.send("evaluate",
                    json("sessionId", sessionId, "threadId", threadIds.get(1), "expression", "failLater()"));
            McpTestClient.getBody(firstCall);
            assertEquals("The second call still runs.", Integer.MAX_VALUE, program.getRequestTimeout());

            workers.setValue(workers.fieldByName("secondCallMayEnd"), getProgram().mirrorOf(true));
            String exception = McpTestClient.getBody(secondCall).getAsJsonObject("value").get("value").getAsString();
            assertTrue(exception, exception.contains("expected"));
            assertEquals(DebugSettings.getCurrent().jdwpRequestTimeout, program.getRequestTimeout());
        }
    }

    @Test
    public void programWithoutDebuggingHasOnlyOutput() throws Exception {
        try (McpTestClient user = startDebugSession("hello.Hello", true)) {
            user.awaitEvent("terminated");
            JsonObject session = client.call("listSessions", json()).getAsJsonArray("sessions").get(0).getAsJsonObject();
            String sessionId = session.get("sessionId").getAsString();
            assertFalse(session.get("inspectable").getAsBoolean());
            assertTrue(readOutput(sessionId).contains("args="));
        }
    }

    // ------------------------------------------------------------------------------------------------- launch and attach

    @Test
    public void launchRunsTheProgramAsWanted() throws Exception {
        Path directory = temporaryFolder.newFolder("work").toPath().toRealPath();
        JsonObject body = client.call("launch", json("mainClass", "hello.Hello", "projectName", PROJECT_NAME, "args", "one \"two three\"",
                "vmArgs", "-Dmcp.test=yes", "cwd", directory.toString(), "env", json("MCP_TEST", 5), "name", "greeting"));
        String sessionId = body.get("sessionId").getAsString();
        JsonObject session = body.getAsJsonObject("session");
        assertEquals(sessionId, session.get("sessionId").getAsString());
        assertEquals("greeting", session.get("name").getAsString());
        assertEquals("launch", session.get("kind").getAsString());
        assertEquals("mcp", session.get("startedBy").getAsString());
        assertTrue(session.get("mine").getAsBoolean());
        assertEquals(0, body.getAsJsonArray("breakpoints").size());

        JsonObject outcome = client.call("waitForStop", json("sessionId", sessionId));
        assertEquals("ended", outcome.get("outcome").getAsString());
        assertEquals(4, outcome.get("exitCode").getAsInt());
        String output = readOutput(sessionId);
        for (String expected : List.of("args=one,two three", "cwd=" + directory, "env=5 property=yes", "Gr\u00fc\u00dfe \u65e5\u672c", "error")) {
            assertTrue("'" + expected + "' is missing in: " + output, output.contains(expected));
        }
        assertEquals("ended", getSession(sessionId).get("state").getAsString());
        assertEquals(4, getSession(sessionId).get("exitCode").getAsInt());
    }

    @Test
    public void launchStopsAtBreakpointsAndEnds() throws Exception {
        JsonObject breakpoint = json("path", workersFile.toString(), "line", findLine("add"), "condition", "i == 3");
        JsonObject body = client.call("launch", json("mainClass", "Workers", "breakpoints", List.of(breakpoint)));
        String sessionId = body.get("sessionId").getAsString();
        assertEquals(findLine("add"), body.getAsJsonArray("breakpoints").get(0).getAsJsonObject().get("line").getAsInt());
        JsonObject thread = json("sessionId", sessionId, "threadId", awaitStop(sessionId, 0).get("threadId").getAsLong());
        assertEquals("9", readVariables(client.call("variables", thread)).get("square"));
        assertEquals("The default is the directory of the project.", project.getLocation().toOSString(),
                evaluate(thread, "System.getProperty(\"user.dir\")").replace("\"", ""));

        try (McpTestClient other = McpTestClient.connect(getDirectory(), "other")) {
            assertEquals("notAllowed", other.fail("endSession", json("sessionId", sessionId)));
        }
        JsonObject end = client.call("endSession", json("sessionId", sessionId));
        assertTrue(end.get("ended").getAsBoolean());
        assertEquals("terminated", end.get("how").getAsString());
        waitUntil("the program is gone", () -> findPrograms().isEmpty());
    }

    @Test
    public void launchNeedsOneMainClass() throws Exception {
        JsonObject response = client.request("launch", json("projectName", PROJECT_NAME));
        assertEquals("ambiguous", response.getAsJsonObject("body").get("code").getAsString());
        assertEquals(List.of("Workers", "hello.Hello"), readCandidates(response));
        JsonObject candidate = response.getAsJsonObject("body").getAsJsonArray("candidates").get(1).getAsJsonObject();
        assertEquals(PROJECT_NAME, candidate.get("projectName").getAsString());
        assertEquals(helloFile, Path.of(candidate.get("filePath").getAsString()));

        assertEquals(List.of("Workers", "hello.Hello"), readCandidates(client.request("launch", json("mainClass", "Unknown"))));

        String sessionId = client.call("launch", json("mainClass", "Hello")).get("sessionId").getAsString();
        assertEquals("hello.Hello", getSession(sessionId).get("mainClass").getAsString());

        JsonObject library = json("mainClass", "com.sun.tools.javac.Main", "projectName", PROJECT_NAME, "args", "-version");
        String librarySessionId = client.call("launch", library).get("sessionId").getAsString();
        assertEquals("ended", client.call("waitForStop", json("sessionId", librarySessionId)).get("outcome").getAsString());
        assertTrue(readOutput(librarySessionId).contains("javac "));
    }

    private static List<String> readCandidates(JsonObject response) {
        List<String> names = new ArrayList<>();
        for (JsonElement candidate : response.getAsJsonObject("body").getAsJsonArray("candidates")) {
            names.add(candidate.getAsJsonObject().get("mainClass").getAsString());
        }
        return names;
    }

    @Test
    public void compileErrorsPreventTheLaunch() throws Exception {
        // The files are written the way an agent does it, so nobody tells the workspace about them.
        Path brokenFile = workersFile.resolveSibling("Broken.java");
        JsonObject launch = json("mainClass", "hello.Hello");
        try {
            Files.writeString(brokenFile, "public class Broken {\n    int number = \"text\";\n}\n");
            JsonObject response = client.request("launch", launch);
            assertEquals(response.toString(), "buildFailed", response.getAsJsonObject("body").get("code").getAsString());
            assertEquals(1, response.getAsJsonObject("body").getAsJsonArray("problems").size());
            JsonObject problem = response.getAsJsonObject("body").getAsJsonArray("problems").get(0).getAsJsonObject();
            assertEquals(brokenFile, Path.of(problem.get("path").getAsString()));
            assertEquals(2, problem.get("line").getAsInt());
            assertTrue(problem.get("message").getAsString().contains("cannot convert from String to int"));

            JsonObject withoutBuild = launch.deepCopy();
            withoutBuild.addProperty("build", false);
            client.call("launch", withoutBuild);

            Files.writeString(brokenFile, "public class Broken {\n    int number = 1;\n}\n");
            client.call("launch", launch);
        } finally {
            Files.delete(brokenFile);
            project.refreshLocal(org.eclipse.core.resources.IResource.DEPTH_INFINITE, null);
        }
    }

    @Test
    public void failedLaunchLeavesNothingBehind() throws Exception {
        JsonObject impossible = json("mainClass", "hello.Hello", "vmArgs", "-Xmx1k");
        JsonObject response = client.request("launch", impossible);
        assertEquals("launchFailed", response.getAsJsonObject("body").get("code").getAsString());
        assertTrue(response.toString(), response.get("message").getAsString().contains("Too small maximum heap"));

        File file = new File(temporaryFolder.getRoot(), "the-program-ran");
        JsonObject withWrongBreakpoint = json("mainClass", "hello.Hello", "env", json("MCP_FILE", file.toString()),
                "breakpoints", List.of(json("path", helloFile.toString(), "line", 2)));
        assertEquals("breakpointInvalid", client.fail("launch", withWrongBreakpoint));
        withWrongBreakpoint.add("breakpoints", json("list", List.of(json("line", 5))).get("list"));
        assertEquals("invalidRequest", client.fail("launch", withWrongBreakpoint));

        assertEquals(0, client.call("listSessions", json()).getAsJsonArray("sessions").size());
        waitUntil("no program is left", () -> findPrograms().isEmpty());
        assertFalse(file.exists());
        withWrongBreakpoint.remove("breakpoints");
        client.call("launch", withWrongBreakpoint);
        waitUntil("the program can run without the breakpoint", file::exists);
    }

    @Test
    public void cancelledLaunchLeavesNothingBehind() throws Exception {
        // Each round cancels at a later moment: while the launch is prepared, while the program starts, or when it runs already.
        File file = new File(temporaryFolder.getRoot(), "the-program-ran");
        int cancelled = 0;
        for (int delay = 0; delay < 800; delay += 50) {
            int request = client.getSequenceNumber() + 1;
            CompletableFuture<JsonObject> response = client.send("launch", json("mainClass", "Workers", "env", json("MCP_FILE", file.toString())));
            Thread.sleep(delay);
            if (client.call("cancel", json("requestSeq", request)).get("cancelled").getAsBoolean()) {
                assertEquals("cancelled", getError(response));
                cancelled++;
            } else {
                client.call("endSession", json("sessionId", McpTestClient.getBody(response).get("sessionId").getAsString()));
            }
            waitUntil("the program is gone", () -> findPrograms().isEmpty());
            for (JsonElement session : client.call("listSessions", json()).getAsJsonArray("sessions")) {
                assertEquals("ended", session.getAsJsonObject().get("state").getAsString());
            }
        }
        assertTrue(cancelled > 0);
    }

    @Test
    public void programsEndWithTheirClient() throws Exception {
        try (McpTestClient starter = McpTestClient.connect(getDirectory(), "starter")) {
            String sessionId = starter.call("launch", json("mainClass", "Workers")).get("sessionId").getAsString();
            assertEquals(1, findPrograms().size());
            starter.close();
            waitUntil("the session has ended", () -> "ended".equals(getSession(sessionId).get("state").getAsString()));
            waitUntil("the program is gone", () -> findPrograms().isEmpty());
        }

        client.call("launch", json("mainClass", "Workers"));
        assertEquals(1, findPrograms().size());
        McpEndpoint.stopCurrent();
        assertEquals("The programs must be gone when stop() returns, because the process may end then.", List.of(), findPrograms());
    }

    @Test
    public void attachedProgramGoesOnAfterTheEnd() throws Exception {
        Process program = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=127.0.0.1:0", "-cp", project.getFolder("bin").getLocation().toOSString(),
                "Workers").redirectErrorStream(true).start();
        try {
            BufferedReader output = program.inputReader();
            int port = readPort(output);
            JsonObject body = client.call("attach", json("port", port, "projectName", PROJECT_NAME));
            String sessionId = body.get("sessionId").getAsString();
            assertEquals("attach", body.getAsJsonObject("session").get("kind").getAsString());
            assertEquals(port, body.getAsJsonObject("session").get("port").getAsInt());
            assertFalse(body.getAsJsonObject("session").get("outputCaptured").getAsBoolean());
            client.call("setBreakpoint", json("sessionId", sessionId, "path", workersFile.toString(), "line", findLine("add")));
            long threadId = awaitStop(sessionId, 0).get("threadId").getAsLong();
            assertTrue(readVariables(client.call("variables", json("sessionId", sessionId, "threadId", threadId))).containsKey("square"));
            assertEquals("detached", client.call("endSession", json("sessionId", sessionId)).get("how").getAsString());

            // The loops must go on, although threads stood at a breakpoint.
            int secondPort = readPort(output);
            String secondId = client.call("attach", json("port", secondPort, "projectName", PROJECT_NAME)).get("sessionId").getAsString();
            client.call("setBreakpoint", json("sessionId", secondId, "path", workersFile.toString(), "line", findLine("pause")));
            JsonObject thread = json("sessionId", secondId, "threadId", awaitStop(secondId, 0).get("threadId").getAsLong());
            evaluate(thread, "stop = true");
            client.call("endSession", json("sessionId", secondId));
            assertTrue(program.waitFor(McpTestClient.TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertEquals(3, program.exitValue());
            assertEquals("attachFailed", client.fail("attach", json("port", secondPort, "timeoutMs", 1_000)));
        } finally {
            program.destroyForcibly();
        }
    }

    /**
     * Reads the port at which a program waits for a debugger. After each debugger it waits at another port, and prints that as well.
     */
    private static int readPort(BufferedReader output) throws IOException {
        String line = output.readLine();
        Matcher matcher = Pattern.compile("(\\d+)\\s*$").matcher(String.valueOf(line));
        assertTrue(line, matcher.find());
        return Integer.parseInt(matcher.group(1));
    }

    // ------------------------------------------------------------------------------------------------------------ helpers

    private Path getDirectory() {
        return temporaryFolder.getRoot().toPath().resolve("endpoints");
    }

    private McpTestClient startWorkers() throws Exception {
        return startDebugSession("Workers", false);
    }

    private McpTestClient startDebugSession(String mainClass, boolean noDebug) throws Exception {
        McpTestClient user = McpTestClient.startDebugSession(server);
        user.endProgramWhenClosed();
        user.call("launch", json("mainClass", mainClass, "projectName", PROJECT_NAME, "noDebug", noDebug, "console", "internalConsole",
                "classPaths", List.of(project.getFolder("bin").getLocation().toOSString())));
        if (!noDebug) {
            user.awaitEvent("initialized");
            user.call("configurationDone", json());
        }
        return user;
    }

    /**
     * Gets the program that was started last.
     */
    private static VirtualMachine getProgram() {
        List<VirtualMachine> programs = ((AdvancedVirtualMachineManager) new JdtVirtualMachineManagerProvider().getVirtualMachineManager()).connectedVMs;
        return programs.get(programs.size() - 1);
    }

    private static ThreadReference findThread(long threadId) {
        return getProgram().allThreads().stream().filter(thread -> thread.uniqueID() == threadId).findFirst().get();
    }

    private static int findLine(String name) throws IOException {
        List<String> lines = Files.readAllLines(workersFile);
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).endsWith("// line: " + name)) {
                return i + 1;
            }
        }
        throw new AssertionError("There is no line " + name);
    }

    private String awaitSession(String state) throws Exception {
        waitUntil("there is a session that is " + state, () -> client.call("listSessions", json()).toString().contains("\"state\":\"" + state + "\""));
        return client.call("listSessions", json()).getAsJsonArray("sessions").get(0).getAsJsonObject().get("sessionId").getAsString();
    }

    private JsonObject getSession(String sessionId) throws Exception {
        for (JsonElement session : client.call("listSessions", json()).getAsJsonArray("sessions")) {
            if (sessionId.equals(session.getAsJsonObject().get("sessionId").getAsString())) {
                return session.getAsJsonObject();
            }
        }
        throw new AssertionError("There is no session " + sessionId);
    }

    private JsonObject setBreakpointAndWait(String sessionId, String line) throws Exception {
        client.call("setBreakpoint", json("sessionId", sessionId, "path", workersFile.toString(), "line", findLine(line)));
        return awaitStop(sessionId, 0);
    }

    private JsonObject awaitStop(String sessionId, long afterStopId) throws Exception {
        JsonObject outcome = client.call("waitForStop", json("sessionId", sessionId, "afterStopId", afterStopId, "timeoutMs", 45_000));
        assertEquals("stopped", outcome.get("outcome").getAsString());
        return outcome.getAsJsonObject("stop");
    }

    private String evaluate(JsonObject thread, String expression) throws Exception {
        JsonObject arguments = thread.deepCopy();
        arguments.addProperty("expression", expression);
        return client.call("evaluate", arguments).getAsJsonObject("value").get("value").getAsString();
    }

    private String readOutput(String sessionId) throws Exception {
        StringBuilder text = new StringBuilder();
        for (JsonElement chunk : client.call("output", json("sessionId", sessionId)).getAsJsonArray("chunks")) {
            text.append(chunk.getAsJsonObject().get("text").getAsString());
        }
        return text.toString();
    }

    private static Map<String, String> readVariables(JsonObject body) {
        Map<String, String> values = new HashMap<>();
        for (JsonElement variable : body.getAsJsonArray("variables")) {
            values.put(variable.getAsJsonObject().get("name").getAsString(), variable.getAsJsonObject().get("value").getAsString());
        }
        return values;
    }

    private static Map<String, String> readTopFrameAsUser(McpTestClient user, long threadId) throws Exception {
        JsonObject frame = user.call("stackTrace", json("threadId", threadId)).getAsJsonArray("stackFrames").get(0).getAsJsonObject();
        JsonObject scope = user.call("scopes", json("frameId", frame.get("id").getAsInt())).getAsJsonArray("scopes").get(0).getAsJsonObject();
        return readVariables(user.call("variables", json("variablesReference", scope.get("variablesReference").getAsInt())));
    }
}
