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
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.google.gson.Gson;
import com.google.gson.JsonObject;

public class EndpointConnectionTest {
    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    private final CountDownLatch release = new CountDownLatch(1);
    private FakeEndpoint endpoint;
    private EndpointConnection connection;

    @Before
    public void connect() throws Exception {
        endpoint = new FakeEndpoint(folder.getRoot().toPath(), "/project");
        endpoint.answer("block", arguments -> {
            release.await();
            return "{'cursor':1}";
        });
        connection = EndpointConnection.open(readInfo(), "Claude Code", "2.1");
    }

    @After
    public void close() throws Exception {
        release.countDown();
        connection.close();
        endpoint.close();
    }

    private EndpointTypes.EndpointInfo readInfo() throws Exception {
        return new Gson().fromJson(new String(Files.readAllBytes(endpoint.file), StandardCharsets.UTF_8), EndpointTypes.EndpointInfo.class);
    }

    private EndpointTypes.Output request(long timeoutMs, String command, Object... arguments) throws EndpointException, InterruptedException {
        return connection.request(EndpointTypes.Output.class, timeoutMs, command, arguments);
    }

    private EndpointException requestFailure(long timeoutMs, String command) throws InterruptedException {
        try {
            request(timeoutMs, command);
        } catch (EndpointException e) {
            return e;
        }
        fail("The request succeeded.");
        return null;
    }

    @Test
    public void testHello() throws Exception {
        JsonObject hello = endpoint.getRequests("hello").get(0);
        assertEquals("{\"protocolVersion\":1,\"clientName\":\"Claude Code\",\"clientVersion\":\"2.1\"}", hello.toString());
        assertEquals("/project", connection.getWorkspaceFolders()[0]);
    }

    @Test
    public void testArguments() throws Exception {
        endpoint.answer("output", arguments -> "{'cursor':7,'chunks':[{'category':'stdout','text':'Gr\u00f6\u00dfe \u4e2d \ud83d\ude00'}]}");
        EndpointTypes.Output output = request(FakeEndpoint.TIMEOUT_MS, "output", "text", "\u4e2d\u6587 \ud83d\ude00", "missing", null, "number", 28L, "flag", true);
        assertEquals("Gr\u00f6\u00dfe \u4e2d \ud83d\ude00", output.chunks[0].text);
        assertEquals("{\"text\":\"\u4e2d\u6587 \ud83d\ude00\",\"number\":28,\"flag\":true}", endpoint.getRequests("output").get(0).toString());
    }

    @Test
    public void testAnswersInAnyOrder() throws Exception {
        endpoint.answer("output", arguments -> "{'cursor':2}");
        CompletableFuture<Long> blocked = CompletableFuture.supplyAsync(() -> {
            try {
                return request(FakeEndpoint.TIMEOUT_MS, "block").cursor;
            } catch (EndpointException | InterruptedException e) {
                throw new IllegalStateException(e);
            }
        });
        endpoint.waitForRequest("block");
        assertEquals(2, request(FakeEndpoint.TIMEOUT_MS, "output").cursor);
        assertFalse(blocked.isDone());
        release.countDown();
        assertEquals(1L, (long) blocked.get(FakeEndpoint.TIMEOUT_MS, TimeUnit.MILLISECONDS));
    }

    @Test
    public void testFailure() throws Exception {
        endpoint.answer("launch", arguments -> {
            throw new FakeEndpoint.Failure("ambiguous", "Several classes match.",
                    "{'candidates':[{'mainClass':'a.Main','projectName':'one'},{'mainClass':'b.Main','projectName':'two','filePath':'C:\\\\b\\\\Main.java'}]}");
        });
        EndpointException e = requestFailure(FakeEndpoint.TIMEOUT_MS, "launch");
        assertEquals("ambiguous", e.getCode());
        assertEquals("Several classes match.", e.getReason());
        assertEquals("Several classes match.\n"
                + "- mainClass: a.Main, projectName: one\n"
                + "- mainClass: b.Main, projectName: two, filePath: C:\\b\\Main.java\n"
                + "Call launch again with the mainClass and projectName of the program you want.", e.getMessage());
    }

    @Test
    public void testProblemsCanBeTexts() throws Exception {
        endpoint.answer("launch", arguments -> {
            throw new FakeEndpoint.Failure("buildFailed", "There are compile errors.", "{'problems':['App.java:3: ; expected\\nint a',{'line':7,'message':'x'}]}");
        });
        assertEquals("There are compile errors.\n- App.java:3: ; expected\\nint a\n- line: 7, message: x\n"
                + "Correct the errors and call launch again. With build=false the program runs as it was compiled last.",
                requestFailure(FakeEndpoint.TIMEOUT_MS, "launch").getMessage());
    }

    @Test
    public void testLongListOfProblems() throws Exception {
        endpoint.answer("launch", arguments -> {
            throw new FakeEndpoint.Failure("buildFailed", "There are compile errors.",
                    "{'problems':[" + String.join(",", Collections.nCopies(100, "'App.java:3: " + "\u0001".repeat(400) + " expected'")) + "]}");
        });
        String message = requestFailure(FakeEndpoint.TIMEOUT_MS, "launch").getMessage();
        assertTrue(Text.countBytes(message) + " bytes", Text.countBytes(message) < Text.MAX_BYTES);
        Matcher matcher = Pattern.compile("There are compile errors\\.\n((- App\\.java:3: .* characters cut\\) .* expected\n)+)- and (\\d+) more\n"
                + "Correct the errors .*").matcher(message);
        assertTrue(message, matcher.matches());
        assertEquals(100, matcher.group(1).lines().count() + Integer.parseInt(matcher.group(3)));
    }

    /**
     * Each error code of the endpoint protocol must have an advice of its own.
     */
    @Test
    public void testAdviceForEachCode() throws Exception {
        String[] codes = {"invalidRequest", "unsupportedVersion", "noSuchSession", "sessionStarting", "sessionEnded", "notInspectable", "noSuchThread",
            "threadRunning", "threadBusy", "claimed", "noSuchClaim", "staleHandle", "staleStop", "noSuchFrame", "noSuchBreakpoint", "breakpointConflict",
            "breakpointInvalid", "evaluationFailed", "timeout", "cancelled", "busy", "ambiguous", "buildFailed", "launchFailed", "attachFailed", "notAllowed",
            "internalError", EndpointException.CONNECTION_LOST, EndpointException.NO_ANSWER};
        long advices = List.of(codes).stream().map(code -> new EndpointException(code, "Reason.", new JsonObject()).getMessage())
                .peek(message -> assertTrue(message, message.matches("Reason\\.\n.{20,400}"))).peek(DebugToolsTest::checkToolNames).distinct().count();
        assertEquals(codes.length, advices);
        assertEquals(new EndpointException("internalError", "Reason.", new JsonObject()).getMessage(),
                new EndpointException("somethingNew", "Reason.", new JsonObject()).getMessage());
    }

    @Test
    public void testTimeoutCancelsRequest() throws Exception {
        EndpointException e = requestFailure(200, "block");
        assertEquals(EndpointException.NO_ANSWER, e.getCode());
        assertTrue(endpoint.waitForRequest("cancel").get("requestSeq").getAsInt() > 1);
        assertFalse(connection.isClosed());
    }

    @Test
    public void testInterruptCancelsRequest() throws Exception {
        CompletableFuture<Throwable> failure = new CompletableFuture<>();
        Thread caller = new Thread(() -> {
            try {
                request(FakeEndpoint.TIMEOUT_MS, "block");
                failure.complete(null);
            } catch (EndpointException | InterruptedException e) {
                failure.complete(e);
            }
        });
        caller.start();
        endpoint.waitForRequest("block");
        caller.interrupt();
        assertTrue(failure.get(FakeEndpoint.TIMEOUT_MS, TimeUnit.MILLISECONDS) instanceof InterruptedException);
        endpoint.waitForRequest("cancel");
        // Others can go on using the connection.
        endpoint.answer("output", arguments -> "{'cursor':2}");
        assertEquals(2, request(FakeEndpoint.TIMEOUT_MS, "output").cursor);
    }

    @Test
    public void testConnectionBreaksDuringRequest() throws Exception {
        endpoint.answer("break", arguments -> {
            endpoint.breakConnections();
            return "{}";
        });
        assertEquals(EndpointException.CONNECTION_LOST, requestFailure(FakeEndpoint.TIMEOUT_MS, "break").getCode());
        assertTrue(connection.isClosed());
        assertEquals(EndpointException.CONNECTION_LOST, requestFailure(FakeEndpoint.TIMEOUT_MS, "output").getCode());
    }

    @Test
    public void testWrongToken() throws Exception {
        EndpointTypes.EndpointInfo info = readInfo();
        info.token = "wrong";
        try {
            EndpointConnection.open(info, null, null);
            fail("The endpoint accepted a wrong token.");
        } catch (EndpointException e) {
            assertEquals(EndpointException.CONNECTION_LOST, e.getCode());
        }
    }
}
