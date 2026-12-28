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

import static com.microsoft.java.debug.core.adapter.sharing.PrimaryClient.json;
import static com.microsoft.java.debug.core.adapter.sharing.WorkersProgram.call;
import static com.microsoft.java.debug.core.adapter.sharing.WorkersProgram.line;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.microsoft.java.debug.core.adapter.IEvaluationProvider;
import com.microsoft.java.debug.core.adapter.IProviderContext;
import com.microsoft.java.debug.core.protocol.Messages;
import com.sun.jdi.ThreadReference;

/**
 * Breakpoints in a file that changes while the program runs. For the program, the lines stay the same.
 */
public class EditedFileTest {
    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();
    private Path file;
    private WorkersProgram program;
    private PrimaryClient primary;
    private Guest guest;

    @Before
    public void startProgram() throws Exception {
        program = WorkersProgram.launch(WatchedServer::new, 2);
        primary = program.primary;
        file = Files.copy(WorkersProgram.getSource(), folder.getRoot().toPath().toRealPath().resolve("Workers.java"));
        guest = program.getSession().join("Claude Code");
    }

    @After
    public void endProgram() throws Exception {
        program.close();
    }

    @Test
    public void primaryClientHearsWhereBreakpointsAre() throws Exception {
        int userId = getIds(setUserBreakpoints(false, line("check"))).get(0);
        program.run();
        program.awaitStops(2);
        // The debug adapter has told the client the line again when the class was loaded.
        primary.awaitEvent(0, "breakpoint", body -> isPlaced(body, userId));
        int guestId = setBreakpoint(line("total"));
        insertLine();

        // Now there is one more, and that must not make the client put the others back to the lines that it was told before.
        int position = primary.count();
        final int newId = setBreakpoint(line("sleep"));
        primary.awaitEvent(position, "breakpoint", body -> "new".equals(body.get("reason").getAsString()));
        List<JsonObject> events = primary.getEvents(position, "breakpoint");
        assertEquals(events.toString(), 3, events.size());
        for (int i = 0; i < 2; i++) {
            JsonObject breakpoint = events.get(i).getAsJsonObject("breakpoint");
            assertEquals("changed", events.get(i).get("reason").getAsString());
            assertEquals(i == 0 ? userId : guestId, breakpoint.get("id").getAsInt());
            assertFalse("The client knows the line: " + breakpoint, breakpoint.has("line") || breakpoint.has("source"));
            assertEquals(i == 1, breakpoint.has("message") && breakpoint.get("message").getAsString().contains("Claude Code"));
        }

        // No editor has the file, so the client sends the same lines as before.
        position = primary.count();
        List<Integer> ids = getIds(setUserBreakpoints(true, line("total"), line("check"), line("sleep")));
        assertTrue("The client has it in the wrong place", ids.get(0) < 0);
        JsonObject moved = primary.awaitEvent(position, "breakpoint", body -> "new".equals(body.get("reason").getAsString())).getAsJsonObject("breakpoint");
        assertEquals(line("total") + 1, moved.get("line").getAsInt());

        List<String> messages = primary.getMessages(position).stream().map(EditedFileTest::describe).filter(text -> !text.isEmpty()).collect(Collectors.toList());
        int response = messages.indexOf("response");
        assertTrue(messages.toString(), response >= 0);
        assertEquals("The client must know the id before", List.of("removed " + ids.get(0), "new " + moved.get("id")),
                messages.subList(response + 1, messages.size()));
        assertEquals(List.of(line("total") + 1 + " mcp", line("check") + " user", line("sleep") + " mcp"), listBreakpoints());
        assertEquals("The debug adapter gives it a new id if the file was changed", 1, getIds(call(guest, "listBreakpoints")).stream()
                .filter(id -> id == ids.get(2)).count());
        assertTrue(ids.get(2) != newId);
    }

    @Test
    public void linesBelongToTheTextThatTheClientHadWhenItSentThem() throws Exception {
        program.setUserBreakpoints("finish");
        program.run();
        Long[] threadIds = program.awaitStops(2);
        int guestId = setBreakpoint(line("total"));

        // The debug adapter is busy when the list arrives, and then the user changes the file.
        JsonObject frame = primary.request("stackTrace", "threadId", threadIds[0], "levels", 1).getAsJsonArray("stackFrames").get(0).getAsJsonObject();
        final int evaluation = primary.send("evaluate", json("expression", "waitForGate()", "frameId", frame.get("id").getAsInt()));
        ((WatchedServer) program.server).awaitArrival("evaluate");
        final int position = primary.count();
        final int request = primary.send("setBreakpoints", createArguments(false, line("total"), line("check")));
        ((WatchedServer) program.server).awaitArrival("setBreakpoints");
        insertLine();
        openGate(threadIds[1]);

        assertTrue(primary.awaitResponse(evaluation).get("success").getAsBoolean());
        JsonObject response = primary.awaitResponse(request);
        assertEquals(guestId, (int) getIds(response.getAsJsonObject("body")).get(0));
        assertEquals(List.of(line("total") + " mcp", line("check") + " user"), listBreakpoints());
        assertEquals("Nothing is in the wrong place", 0, primary.getEvents(position, "breakpoint").stream()
                .filter(event -> !"changed".equals(event.get("reason").getAsString())).count());
    }

    @Test
    public void userDoesNotInheritSettingsOfGuestWhoseBreakpointMovesAway() throws Exception {
        setUserBreakpoints(false, line("total"));
        program.run();
        long threadId = program.awaitStops(1)[0];
        call(guest, "setBreakpoint", "path", file.toString(), "line", line("finish"), "hitCount", 50_000);
        insertLine();
        // The editor has moved the breakpoint of the guest, and the user adds one on the line where that one was.
        setUserBreakpoints(false, line("finish"), line("finish") + 1);
        assertEquals(List.of(line("finish") + " user", line("finish") + 1 + " mcp"), listBreakpoints());

        int position = primary.count();
        primary.request("continue", "threadId", threadId);
        primary.awaitEvent(position, "stopped", body -> body.get("threadId").getAsLong() == threadId);
    }

    @Test
    public void guestReachesFileByAnotherPath() throws Exception {
        List<Integer> userIds = getIds(setUserBreakpoints(false, line("finish")));
        program.run();
        Path linkedFile = Files.createLink(folder.newFolder("linked").toPath().resolve("Workers.java"), file);

        JsonObject answer = call(guest, "setBreakpoint", "path", linkedFile.toString(), "line", line("finish"));
        assertTrue(answer.toString(), answer.get("alreadySet").getAsBoolean());
        assertEquals((int) userIds.get(0), answer.getAsJsonObject("breakpoint").get("id").getAsInt());
        call(guest, "setBreakpoint", "path", linkedFile.toString(), "line", line("total"));
        assertEquals(List.of(line("total") + " mcp", line("finish") + " user"), listBreakpoints());
    }

    @Test
    public void classesInLibraryCanHaveNamesThatDifferInCaseOnly() throws Exception {
        for (String name : List.of("a.class", "A.class")) {
            JsonObject arguments = createArguments(false, "a.class".equals(name) ? line("total") : line("finish"));
            arguments.add("source", primary.createSource("jdt://contents/library.jar/x/" + name + "?=sharing/library.jar"));
            assertTrue(primary.awaitResponse(primary.send("setBreakpoints", arguments)).get("success").getAsBoolean());
        }
        program.run();
        assertEquals(2, call(guest, "listBreakpoints").getAsJsonArray("breakpoints").size());
    }

    private static boolean isPlaced(JsonObject body, int breakpointId) {
        JsonObject breakpoint = body.getAsJsonObject("breakpoint");
        return breakpoint.get("id").getAsInt() == breakpointId && breakpoint.has("line") && breakpoint.get("verified").getAsBoolean()
                && "changed".equals(body.get("reason").getAsString());
    }

    /** The test can't ask the debug adapter, because that is busy. */
    private void openGate(long threadId) throws Exception {
        ThreadReference thread = null;
        for (ThreadReference candidate : program.getSession().context.getDebugSession().getAllThreads()) {
            thread = candidate.uniqueID() == threadId ? candidate : thread;
        }
        assertNotNull(thread);
        program.getSession().context.getProvider(IEvaluationProvider.class).evaluate("openGate()", thread, 0).get(30, TimeUnit.SECONDS);
    }

    private void insertLine() throws IOException {
        List<String> lines = Files.readAllLines(file);
        lines.add(0, "// new");
        Files.write(file, lines);
    }

    private int setBreakpoint(int line) throws Exception {
        return call(guest, "setBreakpoint", "path", file.toString(), "line", line).getAsJsonObject("breakpoint").get("id").getAsInt();
    }

    private JsonObject setUserBreakpoints(boolean isFileChanged, int... lines) throws Exception {
        JsonObject response = primary.awaitResponse(primary.send("setBreakpoints", createArguments(isFileChanged, lines)));
        assertTrue(response.toString(), response.get("success").getAsBoolean());
        return response.getAsJsonObject("body");
    }

    private JsonObject createArguments(boolean isFileChanged, int... lines) {
        JsonArray breakpoints = new JsonArray();
        for (int line : lines) {
            breakpoints.add(json("line", line));
        }
        JsonObject arguments = json("sourceModified", isFileChanged);
        arguments.add("source", primary.createSource(file.toString()));
        arguments.add("breakpoints", breakpoints);
        return arguments;
    }

    private static List<Integer> getIds(JsonObject body) {
        List<Integer> ids = new ArrayList<>();
        body.getAsJsonArray("breakpoints").forEach(breakpoint -> ids.add(breakpoint.getAsJsonObject().get("id").getAsInt()));
        return ids;
    }

    private List<String> listBreakpoints() throws Exception {
        List<String> result = new ArrayList<>();
        call(guest, "listBreakpoints").getAsJsonArray("breakpoints").forEach(element -> {
            JsonObject breakpoint = element.getAsJsonObject();
            if (breakpoint.get("path").getAsString().equals(file.toString())) {
                result.add(breakpoint.get("line").getAsInt() + " " + breakpoint.get("owner").getAsString());
            }
        });
        return result;
    }

    private static String describe(JsonObject message) {
        if ("response".equals(message.get("type").getAsString())) {
            return "response";
        }
        JsonObject body = message.getAsJsonObject("body");
        return PrimaryClient.isEvent(message, "breakpoint") && !"changed".equals(body.get("reason").getAsString())
                ? body.get("reason").getAsString() + " " + body.getAsJsonObject("breakpoint").get("id") : "";
    }

    /** Tells when a request has arrived, even if it has to wait. */
    private static final class WatchedServer extends SharedProtocolServer {
        private final BlockingQueue<String> arrivedCommands = new LinkedBlockingQueue<>();

        private WatchedServer(InputStream input, OutputStream output, IProviderContext providers) {
            super(input, output, providers);
        }

        /** Waits for a request that was sent after the last one that this was called for. */
        private void awaitArrival(String command) throws InterruptedException {
            for (String arrived = ""; !command.equals(arrived);) {
                arrived = arrivedCommands.poll(30, TimeUnit.SECONDS);
                assertNotNull(command, arrived);
            }
        }

        @Override
        protected boolean enqueueRequest(Messages.Request request) {
            boolean isAccepted = super.enqueueRequest(request);
            arrivedCommands.add(request.command);
            return isAccepted;
        }
    }
}
