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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Hashtable;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.eclipse.core.resources.IFile;
import org.eclipse.core.resources.IFolder;
import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.IProjectDescription;
import org.eclipse.core.resources.IncrementalProjectBuilder;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.jdt.core.IClasspathEntry;
import org.eclipse.jdt.core.IJavaProject;
import org.eclipse.jdt.core.JavaCore;
import org.eclipse.jdt.launching.JavaRuntime;
import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

public class JavaDebugEndToEndFunctionalTest {
    private static final String PROJECT_NAME = "e2e-debug-project";
    private static final String SAMPLE_SOURCE = String.join("\n",
            "public class SampleDebuggee {",
            "    public static void main(String[] args) {",
            "        int counter = 42;",
            "        String greeting = \"Hello \\u65e5\\u672c\\u8a9e\";",
            "        int doubled = compute(counter);",
            "        int sum = 0;",
            "        for (int i = 0; i < 4; i++) {",
            "            sum += i;",
            "        }",
            "        System.out.println(\"RESULT:\" + doubled + \":\" + greeting + \":\" + sum);",
            "    }",
            "    private static int compute(int value) {",
            "        return value * 2;",
            "    }",
            "}",
            "");

    private static Hashtable<String, String> initialJavaCoreOptions;

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    private JavaDebugServer server;
    private IProject workspaceProject;
    private Path sourceFilePath;
    private Path classesDir;

    @BeforeClass
    public static void captureInitialJavaCoreOptions() {
        initialJavaCoreOptions = JavaCore.getOptions();
    }

    @Before
    public void setUp() throws Exception {
        server = new JavaDebugServer(JdtProviderContextFactory::createProviderContext, 10_000, 1_500);
        setUpSampleJavaProject();
    }

    @After
    public void tearDown() throws Exception {
        if (server != null) {
            server.stop();
        }
        if (workspaceProject != null && workspaceProject.exists()) {
            workspaceProject.delete(true, true, null);
        }
        if (initialJavaCoreOptions != null) {
            JavaCore.setOptions(new Hashtable<>(initialJavaCoreOptions));
        }
    }

    @Test
    public void unauthenticatedOrInvalidTokenLaunchRequestIsRejected() throws Exception {
        Path sentinelFile = temporaryFolder.getRoot().toPath().resolve("unauth-marker.txt");
        Path markerDir = temporaryFolder.newFolder("marker-classes").toPath();
        Path markerJava = markerDir.resolve("LaunchMarker.java");
        String escapedSentinel = sentinelFile.toAbsolutePath().toString().replace("\\", "\\\\");
        String markerSource = String.join("\n",
                "import java.nio.file.*;",
                "public class LaunchMarker {",
                "    public static void main(String[] args) throws Exception {",
                "        Files.writeString(Paths.get(\"" + escapedSentinel + "\"), \"UNAUTH_MARKER\");",
                "    }",
                "}",
                "");
        Files.writeString(markerJava, markerSource, StandardCharsets.UTF_8);
        compileWithJavac(markerJava, markerDir);

        Map<String, Object> descriptor = server.startDebugSession();
        String host = (String) descriptor.get("host");
        int port = ((Number) descriptor.get("port")).intValue();
        String validToken = (String) descriptor.get("authToken");

        JsonObject launchArgs = new JsonObject();
        launchArgs.addProperty("mainClass", "LaunchMarker");
        launchArgs.addProperty("noDebug", true);
        JsonArray cp = new JsonArray();
        cp.add(markerDir.toAbsolutePath().toString());
        launchArgs.add("classPaths", cp);

        byte[] initFrame = buildDapFrame(buildRequestJson(1, "initialize", new JsonObject()));
        byte[] launchFrame = buildDapFrame(buildRequestJson(2, "launch", launchArgs));

        // 1. Raw initialize + launch with no JavaDebug-Auth header.
        sendAndAssertRejectedWithoutResponse(host, port, initFrame, launchFrame);
        Thread.sleep(200);
        assertFalse("Unauthenticated launch request must never execute.", Files.exists(sentinelFile));

        // 2. Wrong 64-hex token + initialize + launch.
        String wrongToken = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        byte[] wrongHeader = (JavaDebugServer.AUTH_HEADER_PREFIX + wrongToken + "\r\n\r\n")
                .getBytes(StandardCharsets.US_ASCII);
        sendAndAssertRejectedWithoutResponse(host, port, wrongHeader, initFrame, launchFrame);
        Thread.sleep(200);
        assertFalse("Wrong-token launch payload must never execute.", Files.exists(sentinelFile));

        // 3. Legitimate client with valid token still connects cleanly afterward.
        try (DapTestClient client = new DapTestClient(host, port, validToken)) {
            JsonObject initResp = client.sendRequest("initialize", createInitializeArgs());
            assertTrue(initResp.get("success").getAsBoolean());
            JsonObject disconnectResp = client.sendRequest("disconnect", new JsonObject());
            assertTrue(disconnectResp.get("success").getAsBoolean());
        }
        assertFalse(Files.exists(sentinelFile));
    }

    @Test
    public void rejectsPreInitializeLaunchAndAttachEvenAfterValidTransportAuth() throws Exception {
        Map<String, Object> descriptor = server.startDebugSession();
        String host = (String) descriptor.get("host");
        int port = ((Number) descriptor.get("port")).intValue();
        String authToken = (String) descriptor.get("authToken");

        try (DapTestClient client = new DapTestClient(host, port, authToken)) {
            JsonObject preInitLaunch = client.sendRequest("launch", createLaunchArgs(false));
            assertFalse(preInitLaunch.get("success").getAsBoolean());

            JsonObject attachArgs = new JsonObject();
            attachArgs.addProperty("hostName", "127.0.0.1");
            attachArgs.addProperty("port", 9);
            JsonObject preInitAttach = client.sendRequest("attach", attachArgs);
            assertFalse(preInitAttach.get("success").getAsBoolean());

            JsonObject initResp = client.sendRequest("initialize", createInitializeArgs());
            assertTrue(initResp.get("success").getAsBoolean());

            JsonObject duplicateInit = client.sendRequest("initialize", createInitializeArgs());
            assertFalse(duplicateInit.get("success").getAsBoolean());

            JsonObject disconnectResp = client.sendRequest("disconnect", new JsonObject());
            assertTrue(disconnectResp.get("success").getAsBoolean());
        }
    }

    @Test
    public void fullDapDebugSessionSupportsBreakpointsVariablesEvaluateSteppingAndUtf8Output() throws Exception {
        Map<String, Object> descriptor = server.startDebugSession();
        String host = (String) descriptor.get("host");
        int port = ((Number) descriptor.get("port")).intValue();
        String authToken = (String) descriptor.get("authToken");

        try (DapTestClient client = new DapTestClient(host, port, authToken)) {
            JsonObject initResp = client.sendRequest("initialize", createInitializeArgs());
            assertTrue(initResp.get("success").getAsBoolean());
            assertTrue(initResp.getAsJsonObject("body").get("supportsConfigurationDoneRequest").getAsBoolean());

            JsonObject launchResp = client.sendRequest("launch", createLaunchArgs(false));
            assertTrue("launch failed: " + launchResp, launchResp.get("success").getAsBoolean());
            assertNotNull(client.awaitEvent("initialized", 10_000));

            // Set unconditional breakpoint on line 5 and conditional breakpoint (i == 2) on line 8.
            JsonObject bpArgs = createBreakpointsArgs(sourceFilePath, 5, 8, "i == 2");
            JsonObject bpResp = client.sendRequest("setBreakpoints", bpArgs);
            assertTrue("setBreakpoints failed: " + bpResp, bpResp.get("success").getAsBoolean());
            JsonArray bps = bpResp.getAsJsonObject("body").getAsJsonArray("breakpoints");
            assertEquals(2, bps.size());
            assertTrue(bps.get(0).getAsJsonObject().get("verified").getAsBoolean());
            assertTrue(bps.get(1).getAsJsonObject().get("verified").getAsBoolean());

            JsonObject configDone = client.sendRequest("configurationDone", new JsonObject());
            assertTrue(configDone.get("success").getAsBoolean());

            // 1. Hit unconditional breakpoint at line 5.
            JsonObject stopped1 = client.awaitEvent("stopped", 15_000);
            assertEquals("breakpoint", stopped1.getAsJsonObject("body").get("reason").getAsString());
            int threadId = stopped1.getAsJsonObject("body").get("threadId").getAsInt();

            JsonObject threadsResp = client.sendRequest("threads", new JsonObject());
            assertTrue(threadsResp.get("success").getAsBoolean());
            assertTrue(threadsResp.getAsJsonObject("body").getAsJsonArray("threads").size() >= 1);

            int topFrameId = assertTopFrameLine(client, threadId, 5);
            Map<String, String> varsAtLine5 = fetchLocalVariables(client, topFrameId);
            assertEquals("42", varsAtLine5.get("counter"));
            assertTrue("Expected UTF-8 greeting variable, got: " + varsAtLine5.get("greeting"),
                    varsAtLine5.get("greeting") != null && varsAtLine5.get("greeting").contains("Hello \u65e5\u672c\u8a9e"));

            // Evaluate expressions via JdtEvaluationProvider.
            JsonObject evalMathArgs = new JsonObject();
            evalMathArgs.addProperty("expression", "counter + 8");
            evalMathArgs.addProperty("frameId", topFrameId);
            evalMathArgs.addProperty("context", "watch");
            JsonObject evalMathResp = client.sendRequest("evaluate", evalMathArgs);
            assertTrue("evaluate failed: " + evalMathResp, evalMathResp.get("success").getAsBoolean());
            assertEquals("50", evalMathResp.getAsJsonObject("body").get("result").getAsString());

            JsonObject evalUtf8Args = new JsonObject();
            evalUtf8Args.addProperty("expression", "greeting.length()");
            evalUtf8Args.addProperty("frameId", topFrameId);
            evalUtf8Args.addProperty("context", "repl");
            JsonObject evalUtf8Resp = client.sendRequest("evaluate", evalUtf8Args);
            assertTrue("UTF-8 evaluate failed: " + evalUtf8Resp, evalUtf8Resp.get("success").getAsBoolean());
            assertEquals("9", evalUtf8Resp.getAsJsonObject("body").get("result").getAsString());

            // 2. stepIn into compute(int value) at line 13.
            JsonObject stepArgs = new JsonObject();
            stepArgs.addProperty("threadId", threadId);
            assertTrue(client.sendRequest("stepIn", stepArgs).get("success").getAsBoolean());
            JsonObject stoppedStepIn = client.awaitEvent("stopped", 10_000);
            assertEquals("step", stoppedStepIn.getAsJsonObject("body").get("reason").getAsString());
            int computeFrameId = assertTopFrameLine(client, threadId, 13);
            assertEquals("42", fetchLocalVariables(client, computeFrameId).get("value"));

            // 3. stepOut back to line 5, then stepOver (next) to line 6 where doubled == 84.
            assertTrue(client.sendRequest("stepOut", stepArgs).get("success").getAsBoolean());
            assertEquals("step", client.awaitEvent("stopped", 10_000).getAsJsonObject("body").get("reason").getAsString());
            assertTrue(client.sendRequest("next", stepArgs).get("success").getAsBoolean());
            assertEquals("step", client.awaitEvent("stopped", 10_000).getAsJsonObject("body").get("reason").getAsString());
            int afterComputeFrameId = assertTopFrameLine(client, threadId, 6);
            assertEquals("84", fetchLocalVariables(client, afterComputeFrameId).get("doubled"));

            // 4. continue -> hits conditional breakpoint at line 8 only when i == 2.
            assertTrue(client.sendRequest("continue", stepArgs).get("success").getAsBoolean());
            JsonObject stoppedCond = client.awaitEvent("stopped", 10_000);
            assertEquals("breakpoint", stoppedCond.getAsJsonObject("body").get("reason").getAsString());
            int loopFrameId = assertTopFrameLine(client, threadId, 8);
            assertEquals("2", fetchLocalVariables(client, loopFrameId).get("i"));

            // 5. continue to program completion -> verify UTF-8 stdout output and terminated event.
            assertTrue(client.sendRequest("continue", stepArgs).get("success").getAsBoolean());
            assertNotNull(client.awaitEvent("terminated", 10_000));
            assertTrue("Expected program stdout in DAP output events, got: " + client.getCapturedStdout(),
                    client.getCapturedStdout().contains("RESULT:84:Hello \u65e5\u672c\u8a9e:6"));

            JsonObject disconnectResp = client.sendRequest("disconnect", new JsonObject());
            assertTrue(disconnectResp.get("success").getAsBoolean());
        }
    }

    @Test
    public void noDebugLaunchAndLoopbackJdwpAttachSessionsSucceedEndToEnd() throws Exception {
        // Part A: Run without debugging (noDebug: true; LaunchWithoutDebuggingDelegate skips initialized event)
        Map<String, Object> noDebugDesc = server.startDebugSession();
        try (DapTestClient client = new DapTestClient(
                (String) noDebugDesc.get("host"),
                ((Number) noDebugDesc.get("port")).intValue(),
                (String) noDebugDesc.get("authToken"))) {
            assertTrue(client.sendRequest("initialize", createInitializeArgs()).get("success").getAsBoolean());
            assertTrue(client.sendRequest("launch", createLaunchArgs(true)).get("success").getAsBoolean());

            assertNotNull(client.awaitEvent("terminated", 10_000));
            assertTrue("Expected noDebug stdout in DAP output events, got: " + client.getCapturedStdout(),
                    client.getCapturedStdout().contains("RESULT:84:Hello \u65e5\u672c\u8a9e:6"));
            assertTrue(client.sendRequest("disconnect", new JsonObject()).get("success").getAsBoolean());
        }

        // Part B: Loopback JDWP attach (matching no-config debugjava address=127.0.0.1:0)
        Process debuggee = startLoopbackJdwpDebuggee();
        try {
            int jdwpPort = readJdwpListeningPort(debuggee.getInputStream());
            Map<String, Object> attachDesc = server.startDebugSession();
            try (DapTestClient client = new DapTestClient(
                    (String) attachDesc.get("host"),
                    ((Number) attachDesc.get("port")).intValue(),
                    (String) attachDesc.get("authToken"))) {
                assertTrue(client.sendRequest("initialize", createInitializeArgs()).get("success").getAsBoolean());

                JsonObject attachArgs = new JsonObject();
                attachArgs.addProperty("hostName", "127.0.0.1");
                attachArgs.addProperty("port", jdwpPort);
                attachArgs.addProperty("projectName", PROJECT_NAME);
                JsonObject attachResp = client.sendRequest("attach", attachArgs);
                assertTrue("attach failed: " + attachResp, attachResp.get("success").getAsBoolean());
                assertNotNull(client.awaitEvent("initialized", 10_000));

                JsonObject bpArgs = createBreakpointsArgs(sourceFilePath, 5, -1, null);
                assertTrue(client.sendRequest("setBreakpoints", bpArgs).get("success").getAsBoolean());
                assertTrue(client.sendRequest("configurationDone", new JsonObject()).get("success").getAsBoolean());

                JsonObject stopped = client.awaitEvent("stopped", 15_000);
                assertEquals("breakpoint", stopped.getAsJsonObject("body").get("reason").getAsString());
                int threadId = stopped.getAsJsonObject("body").get("threadId").getAsInt();
                int frameId = assertTopFrameLine(client, threadId, 5);
                assertEquals("42", fetchLocalVariables(client, frameId).get("counter"));

                JsonObject continueArgs = new JsonObject();
                continueArgs.addProperty("threadId", threadId);
                assertTrue(client.sendRequest("continue", continueArgs).get("success").getAsBoolean());
                assertNotNull(client.awaitEvent("terminated", 10_000));
                assertTrue(debuggee.waitFor(10, TimeUnit.SECONDS));
                assertEquals(0, debuggee.exitValue());
                assertTrue(client.sendRequest("disconnect", new JsonObject()).get("success").getAsBoolean());
            }
        } finally {
            if (debuggee.isAlive()) {
                debuggee.destroyForcibly();
            }
        }
    }

    private void setUpSampleJavaProject() throws Exception {
        workspaceProject = ResourcesPlugin.getWorkspace().getRoot().getProject(PROJECT_NAME);
        if (workspaceProject.exists()) {
            workspaceProject.delete(true, true, null);
        }
        workspaceProject.create(null);
        workspaceProject.open(null);
        workspaceProject.setDefaultCharset(StandardCharsets.UTF_8.name(), null);

        IProjectDescription description = workspaceProject.getDescription();
        description.setNatureIds(new String[] {JavaCore.NATURE_ID});
        workspaceProject.setDescription(description, null);

        IFolder srcFolder = workspaceProject.getFolder("src");
        srcFolder.create(true, true, null);
        IFolder binFolder = workspaceProject.getFolder("bin");
        binFolder.create(true, true, null);

        IJavaProject javaProject = JavaCore.create(workspaceProject);
        IClasspathEntry[] classpath = new IClasspathEntry[] {
            JavaCore.newSourceEntry(srcFolder.getFullPath()),
            JavaRuntime.getDefaultJREContainerEntry()
        };
        javaProject.setRawClasspath(classpath, binFolder.getFullPath(), null);

        IFile sourceFile = srcFolder.getFile("SampleDebuggee.java");
        sourceFile.create(new ByteArrayInputStream(SAMPLE_SOURCE.getBytes(StandardCharsets.UTF_8)), true, null);
        sourceFile.setCharset(StandardCharsets.UTF_8.name(), null);
        workspaceProject.build(IncrementalProjectBuilder.FULL_BUILD, null);

        sourceFilePath = Paths.get(sourceFile.getLocationURI());
        classesDir = Paths.get(binFolder.getLocationURI());
        if (!Files.exists(classesDir.resolve("SampleDebuggee.class"))) {
            compileWithJavac(sourceFilePath, classesDir);
        }
    }

    private static void sendAndAssertRejectedWithoutResponse(String host, int port, byte[]... chunks)
            throws IOException {
        ByteArrayOutputStream combined = new ByteArrayOutputStream();
        for (byte[] chunk : chunks) {
            combined.write(chunk);
        }
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), 2_000);
            socket.setSoTimeout(2_000);
            try {
                socket.getOutputStream().write(combined.toByteArray());
                socket.getOutputStream().flush();
            } catch (SocketException ignored) {
                // Server may reset the socket immediately once the invalid header is detected.
            }
            try {
                int read = socket.getInputStream().read();
                assertEquals(-1, read);
            } catch (SocketException expectedReset) {
                // Closing a socket with unread bytes in SO_RCVBUF sends TCP RST on BSD/macOS.
            }
        }
    }

    private static void compileWithJavac(Path javaSource, Path outputDir) throws Exception {
        String javacBin = Paths.get(System.getProperty("java.home"), "bin",
                File.separatorChar == '\\' ? "javac.exe" : "javac").toString();
        Process proc = new ProcessBuilder(
                javacBin, "-g", "-encoding", "UTF-8", "-d", outputDir.toAbsolutePath().toString(),
                javaSource.toAbsolutePath().toString())
                .redirectErrorStream(true)
                .start();
        CompletableFuture<String> outputFuture = new CompletableFuture<>();
        Thread drainThread = new Thread(() -> {
            try (InputStream in = proc.getInputStream()) {
                outputFuture.complete(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            } catch (IOException ex) {
                outputFuture.complete(ex.toString());
            }
        }, "JavaDebugTest-JavacDrain");
        drainThread.setDaemon(true);
        drainThread.start();
        boolean finished = proc.waitFor(15, TimeUnit.SECONDS);
        if (!finished) {
            proc.destroyForcibly();
            proc.waitFor(5, TimeUnit.SECONDS);
            proc.getInputStream().close();
        }
        String output = outputFuture.get(5, TimeUnit.SECONDS);
        assertTrue("javac timed out: " + output, finished);
        assertEquals("javac failed: " + output, 0, proc.exitValue());
    }

    private Process startLoopbackJdwpDebuggee() throws IOException {
        String javaBin = Paths.get(System.getProperty("java.home"), "bin",
                File.separatorChar == '\\' ? "java.exe" : "java").toString();
        return new ProcessBuilder(
                javaBin,
                "-Dfile.encoding=UTF-8",
                "-agentlib:jdwp=transport=dt_socket,server=y,suspend=y,address=127.0.0.1:0",
                "-cp",
                classesDir.toAbsolutePath().toString(),
                "SampleDebuggee")
                .redirectErrorStream(true)
                .start();
    }

    private static int readJdwpListeningPort(InputStream processOut) throws Exception {
        Pattern pattern = Pattern.compile(
                "Listening for transport dt_socket at address:\\s*(?:127\\.0\\.0\\.1:|localhost:)?(\\d+)");
        CompletableFuture<Integer> portFuture = CompletableFuture.supplyAsync(() -> {
            try {
                BufferedReader reader = new BufferedReader(new InputStreamReader(processOut, StandardCharsets.UTF_8));
                String line;
                while ((line = reader.readLine()) != null) {
                    Matcher matcher = pattern.matcher(line);
                    if (matcher.find()) {
                        return Integer.parseInt(matcher.group(1));
                    }
                }
                throw new IllegalStateException("Process exited without printing JDWP listening port.");
            } catch (IOException ex) {
                throw new RuntimeException(ex);
            }
        });
        return portFuture.get(10, TimeUnit.SECONDS);
    }

    private static int assertTopFrameLine(DapTestClient client, int threadId, int expectedLine) throws Exception {
        JsonObject stackArgs = new JsonObject();
        stackArgs.addProperty("threadId", threadId);
        JsonObject stackResp = client.sendRequest("stackTrace", stackArgs);
        assertTrue(stackResp.get("success").getAsBoolean());
        JsonArray frames = stackResp.getAsJsonObject("body").getAsJsonArray("stackFrames");
        assertTrue(frames.size() >= 1);
        JsonObject topFrame = frames.get(0).getAsJsonObject();
        assertEquals(expectedLine, topFrame.get("line").getAsInt());
        return topFrame.get("id").getAsInt();
    }

    private static Map<String, String> fetchLocalVariables(DapTestClient client, int frameId) throws Exception {
        JsonObject scopesArgs = new JsonObject();
        scopesArgs.addProperty("frameId", frameId);
        JsonObject scopesResp = client.sendRequest("scopes", scopesArgs);
        assertTrue(scopesResp.get("success").getAsBoolean());
        JsonArray scopes = scopesResp.getAsJsonObject("body").getAsJsonArray("scopes");
        int localRef = scopes.get(0).getAsJsonObject().get("variablesReference").getAsInt();

        JsonObject varsArgs = new JsonObject();
        varsArgs.addProperty("variablesReference", localRef);
        JsonObject varsResp = client.sendRequest("variables", varsArgs);
        assertTrue(varsResp.get("success").getAsBoolean());
        Map<String, String> result = new HashMap<>();
        for (JsonElement elem : varsResp.getAsJsonObject("body").getAsJsonArray("variables")) {
            JsonObject obj = elem.getAsJsonObject();
            result.put(obj.get("name").getAsString(), obj.get("value").getAsString());
        }
        return result;
    }

    private static JsonObject createInitializeArgs() {
        JsonObject args = new JsonObject();
        args.addProperty("adapterID", "java");
        args.addProperty("linesStartAt1", true);
        args.addProperty("columnsStartAt1", true);
        args.addProperty("pathFormat", "path");
        return args;
    }

    private JsonObject createLaunchArgs(boolean noDebug) {
        JsonObject args = new JsonObject();
        args.addProperty("mainClass", "SampleDebuggee");
        args.addProperty("projectName", PROJECT_NAME);
        args.addProperty("encoding", "UTF-8");
        args.addProperty("vmArgs", "-Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8");
        args.addProperty("noDebug", noDebug);
        JsonArray cp = new JsonArray();
        cp.add(classesDir.toAbsolutePath().toString());
        args.add("classPaths", cp);
        return args;
    }

    private static JsonObject createBreakpointsArgs(Path file, int line1, int line2, String line2Condition) {
        JsonObject source = new JsonObject();
        source.addProperty("path", file.toAbsolutePath().toString());
        source.addProperty("name", file.getFileName().toString());

        JsonArray breakpoints = new JsonArray();
        JsonObject bp1 = new JsonObject();
        bp1.addProperty("line", line1);
        breakpoints.add(bp1);
        if (line2 > 0) {
            JsonObject bp2 = new JsonObject();
            bp2.addProperty("line", line2);
            if (line2Condition != null) {
                bp2.addProperty("condition", line2Condition);
            }
            breakpoints.add(bp2);
        }

        JsonObject args = new JsonObject();
        args.add("source", source);
        args.add("breakpoints", breakpoints);
        return args;
    }

    private static String buildRequestJson(int seq, String command, JsonObject args) {
        JsonObject req = new JsonObject();
        req.addProperty("seq", seq);
        req.addProperty("type", "request");
        req.addProperty("command", command);
        req.add("arguments", args);
        return req.toString();
    }

    private static byte[] buildDapFrame(String json) {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        byte[] header = ("Content-Length: " + body.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
        byte[] frame = new byte[header.length + body.length];
        System.arraycopy(header, 0, frame, 0, header.length);
        System.arraycopy(body, 0, frame, header.length, body.length);
        return frame;
    }

    private static final class DapTestClient implements Closeable {
        private final Socket socket;
        private final OutputStream out;
        private final AtomicInteger nextSeq = new AtomicInteger(1);
        private final Map<Integer, CompletableFuture<JsonObject>> pendingResponses = new HashMap<>();
        private final BlockingQueue<JsonObject> eventQueue = new LinkedBlockingQueue<>();
        private final StringBuilder stdoutBuffer = new StringBuilder();
        private final Thread readerThread;

        DapTestClient(String host, int port, String authToken) throws IOException {
            this.socket = new Socket();
            this.socket.connect(new InetSocketAddress(host, port), 5_000);
            this.out = this.socket.getOutputStream();
            byte[] handshake = (JavaDebugServer.AUTH_HEADER_PREFIX + authToken + "\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII);
            this.out.write(handshake);
            this.out.flush();

            this.readerThread = new Thread(this::readLoop, "DapTestClient-Reader");
            this.readerThread.setDaemon(true);
            this.readerThread.start();
        }

        JsonObject sendRequest(String command, JsonObject arguments) throws Exception {
            int seq = nextSeq.getAndIncrement();
            CompletableFuture<JsonObject> responseFuture = new CompletableFuture<>();
            synchronized (pendingResponses) {
                pendingResponses.put(seq, responseFuture);
            }
            byte[] frame = buildDapFrame(buildRequestJson(seq, command, arguments));
            synchronized (out) {
                out.write(frame);
                out.flush();
            }
            return responseFuture.get(15, TimeUnit.SECONDS);
        }

        JsonObject awaitEvent(String eventName, long timeoutMs) throws Exception {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
            List<JsonObject> unmatched = new ArrayList<>();
            try {
                while (true) {
                    long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                    if (remainingMs <= 0) {
                        throw new AssertionError("Timed out waiting for DAP event '" + eventName + "'");
                    }
                    JsonObject evt = eventQueue.poll(remainingMs, TimeUnit.MILLISECONDS);
                    if (evt == null) {
                        throw new AssertionError("Timed out waiting for DAP event '" + eventName + "'");
                    }
                    if (eventName.equals(evt.get("event").getAsString())) {
                        return evt;
                    }
                    unmatched.add(evt);
                }
            } finally {
                for (JsonObject evt : unmatched) {
                    eventQueue.offer(evt);
                }
            }
        }

        String getCapturedStdout() {
            synchronized (stdoutBuffer) {
                return stdoutBuffer.toString();
            }
        }

        private void readLoop() {
            try {
                InputStream in = socket.getInputStream();
                while (!socket.isClosed()) {
                    JsonObject msg = readNextMessage(in);
                    if (msg == null) {
                        break;
                    }
                    String type = msg.get("type").getAsString();
                    if ("response".equals(type)) {
                        int reqSeq = msg.get("request_seq").getAsInt();
                        CompletableFuture<JsonObject> pending;
                        synchronized (pendingResponses) {
                            pending = pendingResponses.remove(reqSeq);
                        }
                        if (pending != null) {
                            pending.complete(msg);
                        }
                    } else if ("event".equals(type)) {
                        if ("output".equals(msg.get("event").getAsString())) {
                            JsonObject body = msg.getAsJsonObject("body");
                            if (body != null && body.has("output")) {
                                synchronized (stdoutBuffer) {
                                    stdoutBuffer.append(body.get("output").getAsString());
                                }
                            }
                        }
                        eventQueue.offer(msg);
                    }
                }
            } catch (IOException ex) {
                // Socket closed at end of test
            } finally {
                synchronized (pendingResponses) {
                    for (CompletableFuture<JsonObject> future : pendingResponses.values()) {
                        future.completeExceptionally(new IOException("DAP socket closed"));
                    }
                    pendingResponses.clear();
                }
            }
        }

        private static JsonObject readNextMessage(InputStream in) throws IOException {
            ByteArrayOutputStream headerBuf = new ByteArrayOutputStream();
            int state = 0;
            while (state < 4) {
                int b = in.read();
                if (b < 0) {
                    return null;
                }
                headerBuf.write(b);
                if (b == '\r' && (state == 0 || state == 2)) {
                    state++;
                } else if (b == '\n' && (state == 1 || state == 3)) {
                    state++;
                } else if (b == '\r') {
                    state = 1;
                } else {
                    state = 0;
                }
            }
            String header = headerBuf.toString(StandardCharsets.US_ASCII);
            String prefix = "Content-Length: ";
            int start = header.indexOf(prefix);
            int end = header.indexOf("\r\n", start);
            int contentLength = Integer.parseInt(header.substring(start + prefix.length(), end).trim());
            byte[] bodyBytes = in.readNBytes(contentLength);
            if (bodyBytes.length < contentLength) {
                return null;
            }
            return JsonParser.parseString(new String(bodyBytes, StandardCharsets.UTF_8)).getAsJsonObject();
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }
}
