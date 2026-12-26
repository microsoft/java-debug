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
import static com.microsoft.java.debug.core.adapter.sharing.WorkersProgram.assertFails;
import static com.microsoft.java.debug.core.adapter.sharing.WorkersProgram.call;
import static com.microsoft.java.debug.core.adapter.sharing.WorkersProgram.line;
import static com.microsoft.java.debug.core.adapter.sharing.WorkersProgram.setBreakpoint;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import org.junit.After;
import org.junit.Test;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.microsoft.java.debug.core.DebugSettings;
import com.microsoft.java.debug.core.adapter.ProtocolServer;
import com.microsoft.java.debug.core.protocol.JsonUtils;

/**
 * A user and guests in one debug session of a running program.
 */
public class SharedSessionTest {
    private WorkersProgram program;

    @After
    public void endProgram() throws Exception {
        if (program != null) {
            program.close();
        }
    }

    @Test
    public void nothingChangesForThePrimaryClientWithoutGuests() throws Exception {
        List<String> expected = recordSession(ProtocolServer::new);
        List<String> actual = recordSession(SharedProtocolServer::new);

        assertEquals(String.join("\n", expected), String.join("\n", actual));
    }

    /**
     * Records what the primary client gets, without what is different each time.
     */
    private List<String> recordSession(WorkersProgram.ServerFactory factory) throws Exception {
        try (WorkersProgram recorded = WorkersProgram.launch(factory, 1)) {
            PrimaryClient primary = recorded.primary;
            recorded.setUserBreakpoints("total", "count");
            recorded.run();
            long threadId = primary.awaitEvent(0, "stopped").get("threadId").getAsLong();
            primary.request("threads");
            JsonObject frame = primary.request("stackTrace", "threadId", threadId).getAsJsonArray("stackFrames").get(0).getAsJsonObject();
            JsonObject scope = primary.request("scopes", "frameId", frame.get("id")).getAsJsonArray("scopes").get(0).getAsJsonObject();
            primary.request("variables", "variablesReference", scope.get("variablesReference"));
            primary.request("evaluate", "expression", "round", "frameId", frame.get("id"));
            for (String command : new String[]{"continue", "stepOut", "next", "continue"}) {
                int position = primary.count();
                primary.request(command, "threadId", threadId);
                primary.awaitEvent(position, "stopped");
            }
            recorded.setUserBreakpoints("finish");
            primary.request("disconnect", "terminateDebuggee", true);
            primary.awaitEvent(0, "terminated");

            // These come at any time, or are different each time.
            Set<String> ignored = new HashSet<>(Arrays.asList("telemetry", "thread", "processid", "exited", "output", "terminated"));
            return primary.getMessages(0).stream()
                    .filter(message -> !message.has("event") || !ignored.contains(message.get("event").getAsString()))
                    .map(message -> message.toString().replaceAll("\"seq\":\\d+", "").replaceAll("@\\d+", "@")
                            .replaceAll("Lambda/0x[0-9a-f]+", "Lambda").replaceAll("(\"deadline\",\"value\":)\"\\d+\"", "$1")
                            .replaceAll("\"(threadId|id|frameId|variablesReference)\":\\d+", "\"$1\":0"))
                    .collect(Collectors.toList());
        }
    }

    @Test
    public void everyAnswerGoesToWhoeverAsked() throws Exception {
        program = WorkersProgram.launch(1);
        program.setUserBreakpoints("total");
        program.run();
        long threadId = program.primary.awaitEvent(0, "stopped").get("threadId").getAsLong();
        Guest guest = program.getSession().join("Claude Code");
        call(guest, "threads");

        int position = program.primary.count();
        List<Integer> requests = new ArrayList<>();
        List<CompletableFuture<Object>> guestAnswers = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            requests.add(program.primary.send(i % 2 == 0 ? "threads" : "stackTrace", json("threadId", threadId)));
            guestAnswers.add(guest.request(i % 2 == 0 ? "stackTrace" : "threads", json("threadId", threadId)));
        }
        for (int i = 0; i < 50; i++) {
            JsonObject response = program.primary.awaitResponse(requests.get(i));
            assertTrue(response.getAsJsonObject("body").has(i % 2 == 0 ? "threads" : "stackFrames"));
            assertTrue(WorkersProgram.await(guestAnswers.get(i)).has(i % 2 == 0 ? "frames" : "threads"));
        }
        assertEquals("Nobody but the primary client may get answers from its stream", 50,
                program.primary.getMessages(position).stream().filter(message -> message.has("request_seq")).count());
    }

    @Test
    public void primaryClientFollowsGuest() throws Exception {
        program = WorkersProgram.launch(1);
        program.setUserBreakpoints("total");
        program.run();
        long threadId = program.primary.awaitEvent(0, "stopped").get("threadId").getAsLong();
        Guest guest = program.getSession().join("Claude Code");
        JsonObject first = call(guest, "waitForStop").getAsJsonObject("stop");
        assertEquals("user", first.get("causedBy").getAsString());

        int position = program.primary.count();
        long afterStop = call(guest, "step", "threadId", threadId, "kind", "over").get("afterStopId").getAsLong();
        JsonObject step = call(guest, "waitForStop", "threadId", threadId, "afterStopId", afterStop).getAsJsonObject("stop");
        assertEquals("step", step.get("reason").getAsString());
        assertEquals("mcp", step.get("causedBy").getAsString());
        assertEquals(Arrays.asList("continued", "stopped step"), getThreadMoves(position, threadId));

        position = program.primary.count();
        JsonObject answer = call(guest, "continue", "threadId", threadId);
        assertFalse(answer.get("allThreadsContinued").getAsBoolean());
        JsonObject next = call(guest, "waitForStop", "afterStopId", answer.get("afterStopId")).getAsJsonObject("stop");
        assertEquals("breakpoint", next.get("reason").getAsString());
        assertEquals("user", next.get("causedBy").getAsString());
        assertEquals(Arrays.asList("continued", "stopped breakpoint"), getThreadMoves(position, threadId));
        assertFalse(program.primary.awaitEvent(position, "continued").get("allThreadsContinued").getAsBoolean());
    }

    private List<String> getThreadMoves(int position, long threadId) throws Exception {
        program.primary.awaitEvent(position, "stopped");
        List<String> moves = new ArrayList<>();
        for (JsonObject message : program.primary.getMessages(position)) {
            if (PrimaryClient.isEvent(message, "continued") || PrimaryClient.isEvent(message, "stopped")) {
                JsonObject body = message.getAsJsonObject("body");
                assertEquals(threadId, body.get("threadId").getAsLong());
                moves.add(message.get("event").getAsString() + (body.has("reason") ? " " + body.get("reason").getAsString() : ""));
            }
        }
        return moves;
    }

    @Test
    public void guestFollowsPrimaryClient() throws Exception {
        program = WorkersProgram.launch(1);
        program.setUserBreakpoints("total");
        program.run();
        long threadId = program.primary.awaitEvent(0, "stopped").get("threadId").getAsLong();
        Guest guest = program.getSession().join("Claude Code");
        long stopId = call(guest, "waitForStop").getAsJsonObject("stop").get("stopId").getAsLong();

        CompletableFuture<Object> waiting = guest.request("waitForStop", json("afterStopId", stopId));
        assertFalse(waiting.isDone());
        program.primary.request("next", "threadId", threadId);
        JsonObject stop = WorkersProgram.await(waiting).getAsJsonObject("stop");
        assertEquals("step", stop.get("reason").getAsString());
        assertEquals("user", stop.get("causedBy").getAsString());

        program.setUserBreakpoints();
        program.primary.request("continue", "threadId", threadId);
        JsonObject thread = findThread(call(guest, "threads"), threadId);
        assertEquals("running", thread.get("state").getAsString());
        assertEquals("worker-0", thread.get("name").getAsString());
        assertFails(GuestException.THREAD_RUNNING, guest, "stackTrace", "threadId", threadId);
        assertEquals("timeout", call(guest, "waitForStop", "timeoutMs", 200).get("outcome").getAsString());
    }

    private static JsonObject findThread(JsonObject threads, long threadId) {
        for (JsonElement thread : threads.getAsJsonArray("threads")) {
            if (thread.getAsJsonObject().get("threadId").getAsLong() == threadId) {
                return thread.getAsJsonObject();
            }
        }
        throw new AssertionError(threads);
    }

    @Test
    public void guestInspectsAndChangesStoppedThread() throws Exception {
        program = WorkersProgram.launch(1);
        program.setUserBreakpoints("finish");
        program.run();
        long threadId = program.primary.awaitEvent(0, "stopped").get("threadId").getAsLong();
        Guest guest = program.getSession().join("Claude Code");

        JsonObject stack = call(guest, "stackTrace", "threadId", threadId);
        JsonObject frame = stack.getAsJsonArray("frames").get(0).getAsJsonObject();
        assertEquals("Workers.work()", frame.get("name").getAsString());
        assertEquals(line("finish"), frame.get("line").getAsInt());
        assertEquals(WorkersProgram.getSource().toString(), frame.getAsJsonObject("source").get("path").getAsString());
        assertEquals(stack.get("totalFrames").getAsInt(), stack.getAsJsonArray("frames").size());

        JsonObject variables = call(guest, "variables", "threadId", threadId);
        assertEquals("2", find(variables, "total").get("value").getAsString());
        JsonObject order = find(variables, "order");
        assertEquals("1", find(call(guest, "variables", "handle", order.get("handle")), "count").get("value").getAsString());
        assertFalse("A list must not run code of the program", order.toString().contains("order 1"));
        assertTrue(call(guest, "evaluate", "threadId", threadId, "expression", "order").toString().contains("order 1"));

        int position = program.primary.count();
        call(guest, "evaluate", "threadId", threadId, "expression", "total");
        call(guest, "setVariable", "threadId", threadId, "name", "total", "value", "77");
        assertEquals("77", call(guest, "evaluate", "threadId", threadId, "expression", "total").getAsJsonObject("value").get("value").getAsString());
        assertEquals("Only the change matters to the primary client", 1, program.primary.getEvents(position, "invalidated").size());
        JsonObject refresh = program.primary.awaitEvent(position, "invalidated");
        assertEquals("variables", refresh.getAsJsonArray("areas").get(0).getAsString());

        assertTrue(assertFails(GuestException.EVALUATION_FAILED, guest, "evaluate", "threadId", threadId, "expression", "unknown")
                .contains("unknown cannot be resolved"));
        assertFails(GuestException.NO_SUCH_FRAME, guest, "evaluate", "threadId", threadId, "expression", "total", "frameIndex", 99);
        assertFails(GuestException.INVALID_REQUEST, guest, "evaluate", "threadId", threadId);
        assertFails(GuestException.INVALID_REQUEST, guest, "exceptionInfo", "threadId", threadId);

        long afterStop = call(guest, "continue", "threadId", threadId).get("afterStopId").getAsLong();
        call(guest, "waitForStop", "afterStopId", afterStop);
        assertFails(GuestException.STALE_HANDLE, guest, "variables", "handle", order.get("handle"));
    }

    private static JsonObject find(JsonObject variables, String name) {
        for (JsonElement variable : variables.getAsJsonArray("variables")) {
            if (variable.getAsJsonObject().get("name").getAsString().equals(name)) {
                return variable.getAsJsonObject();
            }
        }
        throw new AssertionError(name + " is not in " + variables);
    }

    @Test
    public void breakpointOfGuestKeepsItsCondition() throws Exception {
        program = WorkersProgram.launch(1);
        program.setUserBreakpoints("finish");
        Guest guest = program.getSession().join("Claude Code");
        program.run();
        long threadId = program.primary.awaitEvent(0, "stopped").get("threadId").getAsLong();

        int position = program.primary.count();
        JsonObject breakpoint = setBreakpoint(guest, "total", "condition", "round == 4").getAsJsonObject("breakpoint");
        JsonObject announced = program.primary.awaitEvent(position, "breakpoint", body -> "new".equals(body.get("reason").getAsString()))
                .getAsJsonObject("breakpoint");
        assertEquals(breakpoint.get("id"), announced.get("id"));
        assertEquals(line("total"), announced.get("line").getAsInt());
        assertTrue(announced.toString(), announced.get("message").getAsString().contains("round == 4"));

        // Now the user removes the other breakpoint. The client sends what is left, without the condition.
        JsonObject response = program.setUserBreakpoints("total");
        assertEquals(breakpoint.get("id"), response.getAsJsonArray("breakpoints").get(0).getAsJsonObject().get("id"));
        long afterStop = call(guest, "continue", "threadId", threadId).get("afterStopId").getAsLong();
        JsonObject stop = call(guest, "waitForStop", "afterStopId", afterStop).getAsJsonObject("stop");

        assertEquals("mcp", stop.get("causedBy").getAsString());
        assertEquals(breakpoint.get("id"), stop.getAsJsonArray("hitBreakpointIds").get(0));
        assertEquals("4", call(guest, "evaluate", "threadId", threadId, "expression", "round").getAsJsonObject("value").get("value").getAsString());

        position = program.primary.count();
        assertTrue(call(guest, "removeBreakpoint", "breakpointId", breakpoint.get("id")).get("removed").getAsBoolean());
        program.primary.awaitEvent(position, "breakpoint", body -> "removed".equals(body.get("reason").getAsString())
                && body.getAsJsonObject("breakpoint").get("id").equals(breakpoint.get("id")));
        assertEquals(0, call(guest, "listBreakpoints").getAsJsonArray("breakpoints").size());
    }

    @Test
    public void breakpointMustBeOnCode() throws Exception {
        program = WorkersProgram.launch(1);
        Guest guest = program.getSession().join("Claude Code");
        program.run();

        assertFails(GuestException.BREAKPOINT_INVALID, guest, "setBreakpoint", "path", WorkersProgram.getSource().toString(), "line", 1);
        assertFails(GuestException.INVALID_REQUEST, guest, "setBreakpoint", "path", WorkersProgram.getSource() + "x", "line", 1);
        assertFails(GuestException.INVALID_REQUEST, guest, "setBreakpoint", "path", "Workers.java", "line", 1);
        assertEquals(0, program.getSession().context.getBreakpointManager().getBreakpoints().length);
    }

    @Test
    public void guestHearsWhyBreakpointMayNeverBeHit() throws Exception {
        program = WorkersProgram.launch(1);
        program.setUserBreakpoints("finish");
        Guest guest = program.getSession().join("Claude Code");
        program.run();
        program.primary.awaitEvent(0, "stopped");

        JsonObject breakpoint = setBreakpoint(guest, "total").getAsJsonObject("breakpoint");
        assertEquals("active", breakpoint.get("state").getAsString());
        assertFalse(breakpoint.toString(), breakpoint.has("hint"));

        breakpoint = setBreakpoint(guest, "comment").getAsJsonObject("breakpoint");
        assertEquals("pending", breakpoint.get("state").getAsString());
        assertTrue(breakpoint.toString(), breakpoint.get("hint").getAsString().contains("no code on this line"));

        breakpoint = setBreakpoint(guest, "constructor").getAsJsonObject("breakpoint");
        assertEquals("pending", breakpoint.get("state").getAsString());
        assertTrue(breakpoint.toString(), breakpoint.get("hint").getAsString().contains("first statement"));
    }

    @Test
    public void endlessEvaluationHoldsUpNobody() throws Exception {
        program = WorkersProgram.launch(2);
        program.setUserBreakpoints("finish");
        program.run();
        long threadId = program.primary.awaitEvent(0, "stopped").get("threadId").getAsLong();
        long otherThreadId = program.primary.awaitEvent(0, "stopped", body -> body.get("threadId").getAsLong() != threadId).get("threadId").getAsLong();
        Guest guest = program.getSession().join("Claude Code");

        CompletableFuture<Object> evaluation = guest.request("evaluate",
                json("threadId", threadId, "expression", "waitForGate()", "timeoutMs", 20_000));
        CompletableFuture<Object> impatient = guest.request("evaluate",
                json("threadId", otherThreadId, "expression", "total", "timeoutMs", 20_000));
        assertTrue(WorkersProgram.await(impatient).has("value"));

        // The primary client goes on with the other thread.
        long start = System.nanoTime();
        program.primary.request("stackTrace", "threadId", otherThreadId);
        int position = program.primary.count();
        program.primary.request("next", "threadId", otherThreadId);
        program.primary.awaitEvent(position, "stopped", body -> body.get("threadId").getAsLong() == otherThreadId);
        assertTrue("The primary client must not wait for the guest", TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start) < 10);

        // The thread itself can't be used.
        assertFalse(evaluation.isDone());
        assertEquals("evaluating", findThread(call(guest, "threads"), threadId).get("state").getAsString());
        assertFails(GuestException.THREAD_BUSY, guest, "variables", "threadId", threadId);
        JsonObject refused = program.primary.awaitResponse(program.primary.send("stackTrace", json("threadId", threadId)));
        assertFalse(refused.get("success").getAsBoolean());

        // When it is done, the primary client hears of the stop again, because it could not load the stack.
        position = program.primary.count();
        call(guest, "evaluate", "threadId", otherThreadId, "expression", "openGate()");
        assertEquals("42", WorkersProgram.await(evaluation).getAsJsonObject("value").get("value").getAsString());
        program.primary.awaitEvent(position, "stopped", body -> body.get("threadId").getAsLong() == threadId);
        program.primary.request("stackTrace", "threadId", threadId);
        assertEquals(1, program.getSession().stops.getAll().stream().filter(stop -> stop.threadId == threadId).count());
    }

    @Test
    public void userContinuesThreadDuringEvaluation() throws Exception {
        program = WorkersProgram.launch(2);
        program.setUserBreakpoints("finish");
        program.run();
        long threadId = program.primary.awaitEvent(0, "stopped").get("threadId").getAsLong();
        long otherThreadId = program.primary.awaitEvent(0, "stopped", body -> body.get("threadId").getAsLong() != threadId).get("threadId").getAsLong();
        Guest guest = program.getSession().join("Claude Code");
        String message = assertFails(GuestException.TIMEOUT, guest, "evaluate", "threadId", threadId, "expression", "waitForGate()", "timeoutMs", 200);
        assertTrue(message, message.contains("still runs"));

        int position = program.primary.count();
        assertFalse(program.primary.request("continue", "threadId", threadId).get("allThreadsContinued").getAsBoolean());
        assertEquals("evaluating", findThread(call(guest, "threads"), threadId).get("state").getAsString());
        call(guest, "evaluate", "threadId", otherThreadId, "expression", "openGate()");

        // It runs into the breakpoint again.
        program.primary.awaitEvent(position, "stopped", body -> body.get("threadId").getAsLong() == threadId);
        assertEquals("4", call(guest, "evaluate", "threadId", threadId, "expression", "total").getAsJsonObject("value").get("value").getAsString());
    }

    @Test
    public void claimKeepsOtherAgentsOut() throws Exception {
        program = WorkersProgram.launch(2);
        program.setUserBreakpoints("finish");
        program.run();
        long threadId = program.primary.awaitEvent(0, "stopped").get("threadId").getAsLong();
        Guest guest = program.getSession().join("Claude Code");
        String claimId = call(guest, "claimThread", "threadId", threadId, "label", "agent 1").get("claimId").getAsString();

        assertTrue(assertFails(GuestException.CLAIMED, guest, "continue", "threadId", threadId).contains("agent 1"));
        assertFails(GuestException.CLAIMED, guest, "step", "threadId", threadId);
        assertFails(GuestException.CLAIMED, guest, "evaluate", "threadId", threadId, "expression", "total");
        assertFails(GuestException.CLAIMED, guest, "claimThread", "threadId", threadId);
        assertTrue("Everybody may look", call(guest, "variables", "threadId", threadId).has("variables"));
        long stoppedThreadId = call(guest, "waitForStop").getAsJsonObject("stop").get("threadId").getAsLong();
        assertNotEquals("The claimed thread is of no interest to others", threadId, stoppedThreadId);

        long afterStop = call(guest, "step", "threadId", threadId, "claimId", claimId).get("afterStopId").getAsLong();
        JsonObject stop = call(guest, "waitForStop", "threadId", threadId, "claimId", claimId, "afterStopId", afterStop).getAsJsonObject("stop");
        assertEquals("agent 1", stop.get("label").getAsString());

        // The user is the boss.
        program.primary.request("next", "threadId", threadId);
        String message = assertFails(GuestException.NO_SUCH_CLAIM, guest, "continue", "threadId", threadId, "claimId", claimId);
        assertTrue(message, message.contains("The user stepped this thread."));
        assertFalse(findThread(call(guest, "threads"), threadId).has("claim"));
    }

    @Test
    public void forgottenClaimExpires() throws Exception {
        program = WorkersProgram.launch(1);
        program.setUserBreakpoints("finish");
        program.run();
        long threadId = program.primary.awaitEvent(0, "stopped").get("threadId").getAsLong();
        Guest guest = program.getSession().join("Claude Code");
        program.setUserBreakpoints();

        int position = program.primary.count();
        String claimId = call(guest, "claimThread", "threadId", threadId, "ttlSeconds", 1).get("claimId").getAsString();
        program.primary.awaitEvent(position, "continued", body -> body.get("threadId").getAsLong() == threadId);
        String message = assertFails(GuestException.NO_SUCH_CLAIM, guest, "releaseThread", "claimId", claimId);
        assertTrue(message, message.contains("expired"));
    }

    @Test
    public void claimDoesNotExpireWhileItIsUsed() throws Exception {
        program = WorkersProgram.launch(2);
        program.setUserBreakpoints("finish");
        program.run();
        Long[] threadIds = program.awaitStops(2);
        Guest guest = program.getSession().join("Claude Code");

        String claimId = call(guest, "claimThread", "threadId", threadIds[0], "ttlSeconds", 1).get("claimId").getAsString();
        CompletableFuture<Object> evaluation = guest.request("evaluate",
                json("threadId", threadIds[0], "expression", "waitForGate()", "claimId", claimId));
        TimeUnit.MILLISECONDS.sleep(1_500);
        call(guest, "evaluate", "threadId", threadIds[1], "expression", "openGate()");
        WorkersProgram.await(evaluation);

        CompletableFuture<Object> waiting = guest.request("waitForStop",
                json("threadId", threadIds[0], "afterStopId", 1000, "timeoutMs", 1_500, "claimId", claimId));
        call(guest, "evaluate", "threadId", threadIds[0], "expression", "total", "claimId", claimId);
        assertEquals("timeout", WorkersProgram.await(waiting).get("outcome").getAsString());
        assertEquals("stopped", findThread(call(guest, "threads"), threadIds[0]).get("state").getAsString());
        call(guest, "releaseThread", "claimId", claimId);
    }

    @Test
    public void nothingStandsStillAfterGuestLeft() throws Exception {
        program = WorkersProgram.launch(3);
        program.setUserBreakpoints("finish");
        program.run();
        Set<Long> threadIds = new HashSet<>();
        while (threadIds.size() < 3) {
            threadIds.add(program.primary.awaitEvent(0, "stopped", body -> !threadIds.contains(body.get("threadId").getAsLong()))
                    .get("threadId").getAsLong());
        }
        Long[] threads = threadIds.toArray(new Long[0]);
        Guest guest = program.getSession().join("Claude Code");
        Guest other = program.getSession().join("Another agent");

        // One thread is at the user's breakpoint, one is claimed, and one is at the breakpoint of the guest.
        call(guest, "claimThread", "threadId", threads[1]);
        setBreakpoint(guest, "total");
        setBreakpoint(other, "sleep", "condition", "total == 0");
        long afterStop = call(guest, "continue", "threadId", threads[2]).get("afterStopId").getAsLong();
        assertEquals("mcp", call(guest, "waitForStop", "threadId", threads[2], "afterStopId", afterStop).getAsJsonObject("stop")
                .get("causedBy").getAsString());
        // The user removes the own breakpoint. The client also sends those that it knows from the guests.
        program.setUserBreakpoints("total", "sleep");
        CompletableFuture<Object> waiting = guest.request("waitForStop", json("afterStopId", 1000));

        int position = program.primary.count();
        guest.leave().get(30, TimeUnit.SECONDS);
        program.primary.awaitEvent(position, "output", body -> body.get("output").getAsString().contains("Claude Code left this debug session"));

        Set<Long> continued = new HashSet<>();
        program.primary.getEvents(position, "continued").forEach(body -> continued.add(body.get("threadId").getAsLong()));
        assertEquals(new HashSet<>(Arrays.asList(threads[1], threads[2])), continued);
        assertEquals("stopped", findThread(call(other, "threads"), threads[0]).get("state").getAsString());
        assertEquals("running", findThread(call(other, "threads"), threads[1]).get("state").getAsString());
        assertEquals("running", findThread(call(other, "threads"), threads[2]).get("state").getAsString());
        assertEquals("Only the breakpoint of the other guest is left", 1, call(other, "listBreakpoints").getAsJsonArray("breakpoints").size());
        assertTrue(waiting.isDone());
        assertFails(GuestException.NOT_ALLOWED, guest, "threads");
        guest.leave().get(30, TimeUnit.SECONDS);
    }

    @Test
    public void interruptedStepOfGuestStopsNothingAfterItLeft() throws Exception {
        program = WorkersProgram.launch(SharedProtocolServer::new, 1, "-Dpause=600");
        program.setUserBreakpoints("finish");
        program.run();
        long threadId = program.awaitStops(1)[0];

        leaveDuringStep(threadId, guest -> pause(guest, threadId));
        leaveDuringStep(threadId, guest -> {
            pause(guest, threadId);
            call(guest, "continue", "threadId", threadId);
        });
        leaveDuringStep(threadId, guest -> {
            pause(guest, threadId);
            long afterStop = call(guest, "continue", "threadId", threadId).get("afterStopId").getAsLong();
            JsonObject stop = call(guest, "waitForStop", "threadId", threadId, "afterStopId", afterStop).getAsJsonObject("stop");
            assertEquals("step", stop.get("reason").getAsString());
            assertEquals("mcp", stop.get("causedBy").getAsString());
        });
        leaveDuringStep(threadId, guest -> {
            int position = program.primary.count();
            program.primary.request("pause", "threadId", threadId);
            program.primary.awaitEvent(position, "stopped");
            program.primary.request("continue", "threadId", threadId);
        });
        program.primary.request("setFunctionBreakpoints", "breakpoints", new JsonObject[]{json("name", "Workers#finish")});
        leaveDuringStep(threadId, guest -> {
            assertEquals("user", call(guest, "waitForStop", "threadId", threadId).getAsJsonObject("stop").get("causedBy").getAsString());
            program.primary.request("setFunctionBreakpoints", "breakpoints", new JsonObject[0]);
            program.primary.request("continue", "threadId", threadId);
        });
    }

    @Test
    public void stepOfFormerGuestHoldsNoThreadOfAnotherOne() throws Exception {
        program = WorkersProgram.launch(SharedProtocolServer::new, 1, "-Dpause=600");
        program.setUserBreakpoints("finish");
        program.run();
        long threadId = program.awaitStops(1)[0];
        for (boolean interrupted : new boolean[]{false, true}) {
            program.setUserBreakpoints();
            Guest former = program.getSession().join("Former agent");
            call(former, "step", "threadId", threadId);
            TimeUnit.MILLISECONDS.sleep(100);
            if (interrupted) {
                pause(former, threadId);
                call(former, "continue", "threadId", threadId);
            }
            former.leave().get(30, TimeUnit.SECONDS);

            Guest guest = program.getSession().join("Claude Code");
            int position = program.primary.count();
            setBreakpoint(guest, "awake");
            assertEquals("breakpoint", program.primary.awaitEvent(position, "stopped").get("reason").getAsString());
            position = program.primary.count();
            guest.leave().get(30, TimeUnit.SECONDS);
            program.primary.awaitEvent(position, "continued");

            position = program.primary.count();
            program.setUserBreakpoints("finish");
            program.primary.awaitEvent(position, "stopped");
        }
    }

    @Test
    public void breakpointAfterInterruptedStepOfUserIsStillOfGuest() throws Exception {
        program = WorkersProgram.launch(SharedProtocolServer::new, 1, "-Dpause=600");
        program.setUserBreakpoints("finish");
        program.run();
        long threadId = program.awaitStops(1)[0];
        program.setUserBreakpoints();
        program.primary.request("next", "threadId", threadId);
        TimeUnit.MILLISECONDS.sleep(200);
        int position = program.primary.count();
        program.primary.request("pause", "threadId", threadId);
        program.primary.awaitEvent(position, "stopped");
        Guest guest = program.getSession().join("Claude Code");
        setBreakpoint(guest, "awake");

        position = program.primary.count();
        program.primary.request("continue", "threadId", threadId);
        assertEquals("breakpoint", program.primary.awaitEvent(position, "stopped").get("reason").getAsString());
        assertEquals("mcp", call(guest, "waitForStop", "threadId", threadId).getAsJsonObject("stop").get("causedBy").getAsString());
        guest.leave().get(30, TimeUnit.SECONDS);
        program.primary.awaitEvent(position, "continued");
    }

    @Test
    public void interruptedStepOfGuestStopsNothingIfAllThreadsWereContinued() throws Exception {
        DebugSettings.getCurrent().suspendAllThreads = true;
        try {
            program = WorkersProgram.launch(SharedProtocolServer::new, 1, "-Dpause=600");
        } finally {
            DebugSettings.getCurrent().suspendAllThreads = false;
        }
        program.setUserBreakpoints("finish");
        program.run();
        long threadId = program.awaitStops(1)[0];
        leaveDuringStep(threadId, guest -> {
            pause(guest, threadId);
            assertTrue(call(guest, "continue", "threadId", threadId).get("allThreadsContinued").getAsBoolean());
        });
    }

    private static void pause(Guest guest, long threadId) throws Exception {
        long afterStop = call(guest, "pause", "threadId", threadId).get("afterStopId").getAsLong();
        call(guest, "waitForStop", "threadId", threadId, "afterStopId", afterStop);
    }

    /**
     * A guest steps over a long call. Something happens during that step, and then the guest leaves. The thread must get to the user's breakpoint.
     */
    private void leaveDuringStep(long threadId, Interruption interruption) throws Exception {
        program.setUserBreakpoints();
        Guest guest = program.getSession().join("Claude Code");
        call(guest, "step", "threadId", threadId);
        TimeUnit.MILLISECONDS.sleep(200);
        interruption.happen(guest);
        guest.leave().get(30, TimeUnit.SECONDS);
        int position = program.primary.count();
        program.setUserBreakpoints("finish");
        program.primary.awaitEvent(position, "stopped", body -> "breakpoint".equals(body.get("reason").getAsString()));
    }

    private interface Interruption {
        void happen(Guest guest) throws Exception;
    }

    @Test
    public void guestLeavesAfterUserPausedAllThreads() throws Exception {
        leaveAfterPause("pauseAll", 0);
    }

    @Test
    public void guestLeavesAfterUserPausedProgram() throws Exception {
        // That happens if the thread has ended in the meantime.
        leaveAfterPause("pause", null);
    }

    @Test
    public void guestLeavesAfterUserPausedOtherThreads() throws Exception {
        leaveAfterPause("pauseOthers", 0);
    }

    @Test
    public void guestLeavesAfterUserPausedAllButItsThread() throws Exception {
        leaveAfterPause("pauseOthers", 2, 2);
    }

    /**
     * One thread is at a breakpoint of the user, one runs and is claimed, and one is at a breakpoint of a guest. Then the user pauses several
     * threads, and the guest leaves.
     *
     * @param selected  the number of the thread that the user has selected, or null for a thread that does not exist
     * @param continued the numbers of the threads that go on after that
     */
    private void leaveAfterPause(String command, Integer selected, Integer... continued) throws Exception {
        program = WorkersProgram.launch(SharedProtocolServer::new, 3, "-Dpause=50");
        program.setUserBreakpoints("finish");
        program.run();
        Long[] threadIds = program.awaitStops(3);
        program.setUserBreakpoints();
        Guest guest = program.getSession().join("Claude Code");
        Object breakpointId = setBreakpoint(guest, "total").getAsJsonObject("breakpoint").get("id");
        long afterStop = call(guest, "continue", "threadId", threadIds[2]).get("afterStopId").getAsLong();
        call(guest, "waitForStop", "threadId", threadIds[2], "afterStopId", afterStop);
        call(guest, "removeBreakpoint", "breakpointId", breakpointId);
        String claimId = call(guest, "claimThread", "threadId", threadIds[1]).get("claimId").getAsString();
        int position = program.primary.count();
        call(guest, "continue", "threadId", threadIds[1], "claimId", claimId);
        program.primary.awaitEvent(position, "continued");

        position = program.primary.count();
        program.primary.request(command, "threadId", selected == null ? Integer.MAX_VALUE : threadIds[selected]);
        program.primary.awaitEvent(position, "stopped");
        String message = assertFails(GuestException.NO_SUCH_CLAIM, guest, "releaseThread", "claimId", claimId);
        assertTrue(message, message.contains("The user paused this thread."));
        guest.leave().get(30, TimeUnit.SECONDS);
        TimeUnit.MILLISECONDS.sleep(200);

        List<Long> expected = Arrays.stream(continued).map(number -> threadIds[number]).collect(Collectors.toList());
        assertEquals(expected, program.primary.getEvents(position, "continued").stream().map(body -> body.get("threadId").getAsLong())
                .collect(Collectors.toList()));
        JsonObject threads = call(program.getSession().join("Another agent"), "threads");
        for (long threadId : threadIds) {
            assertEquals(expected.contains(threadId) ? "running" : "stopped", findThread(threads, threadId).get("state").getAsString());
        }
    }

    @Test
    public void guestDisappearsWhileThreadsRunIntoItsBreakpoints() throws Exception {
        program = WorkersProgram.launch(4);
        program.setUserBreakpoints();
        program.run();
        SharedSession session = program.getSession();

        for (int i = 0; i < 15; i++) {
            Guest guest = session.join("Agent " + i);
            setBreakpoint(guest, "total");
            setBreakpoint(guest, "finish");
            call(guest, "waitForStop");
            for (int round = 0; round < i % 4; round++) {
                for (JsonElement thread : call(guest, "threads").getAsJsonArray("threads")) {
                    if (thread.getAsJsonObject().get("state").getAsString().equals("stopped")) {
                        guest.request("continue", json("threadId", thread.getAsJsonObject().get("threadId")));
                    }
                }
            }
            guest.leave().get(30, TimeUnit.SECONDS);
        }

        // All threads still run, and breakpoints still work.
        int position = program.primary.count();
        program.setUserBreakpoints("total");
        Set<Long> threadIds = new HashSet<>();
        while (threadIds.size() < 4) {
            threadIds.add(program.primary.awaitEvent(position, "stopped", body -> !threadIds.contains(body.get("threadId").getAsLong()))
                    .get("threadId").getAsLong());
        }
    }

    @Test
    public void guestDisappearsWhileExceptionsAreThrown() throws Exception {
        program = WorkersProgram.launch(SharedProtocolServer::new, 2, "-Dthrowing=true");
        Long[] threadIds = program.runFreely(2);
        for (int i = 0; i < 12; i++) {
            Guest guest = program.getSession().join("Agent " + i);
            call(guest, "setExceptionFilters", "caught", true);
            guest.leave().get(30, TimeUnit.SECONDS);
        }

        int position = program.primary.count();
        program.setUserBreakpoints("total");
        Set<Long> stopped = new HashSet<>();
        while (stopped.size() < 2) {
            stopped.add(program.primary.awaitEvent(position, "stopped", body -> body.get("reason").getAsString().equals("breakpoint")
                    && !stopped.contains(body.get("threadId").getAsLong())).get("threadId").getAsLong());
        }
        assertEquals("No thread stands still at an exception", new HashSet<>(Arrays.asList(threadIds)), stopped);
    }

    @Test
    public void exceptionBreakpointsAddUp() throws Exception {
        program = WorkersProgram.launch(2);
        program.setUserBreakpoints("total");
        program.run();
        long threadId = program.primary.awaitEvent(0, "stopped").get("threadId").getAsLong();
        Guest guest = program.getSession().join("Claude Code");
        assertEquals("[\"uncaught\"]", call(guest, "setExceptionFilters", "uncaught", true).get("effective").toString());
        // The user changes something else.
        program.primary.request("setExceptionBreakpoints", "filters", new String[0]);
        program.setUserBreakpoints();
        call(guest, "evaluate", "threadId", threadId, "expression", "breakDown()");

        call(guest, "continue", "threadId", threadId);
        JsonObject stop = call(guest, "waitForStop", "threadId", threadId).getAsJsonObject("stop");
        assertEquals("exception", stop.get("reason").getAsString());
        assertEquals("mcp", stop.get("causedBy").getAsString());
        JsonObject exception = call(guest, "exceptionInfo", "threadId", threadId);
        assertEquals("java.lang.IllegalStateException", exception.get("exceptionId").getAsString());
        assertTrue(exception.toString(), exception.get("uncaught").getAsBoolean() && exception.get("description").getAsString().contains("broken at"));

        call(guest, "setExceptionFilters");
        long afterStop = call(guest, "continue", "threadId", threadId).get("afterStopId").getAsLong();
        assertEquals("threadEnded", call(guest, "waitForStop", "threadId", threadId, "afterStopId", afterStop).get("outcome").getAsString());
        assertFails(GuestException.NO_SUCH_THREAD, guest, "stackTrace", "threadId", threadId);
    }

    @Test
    public void guestPausesOneThread() throws Exception {
        program = WorkersProgram.launch(2);
        long threadId = program.runFreely(2)[1];
        Guest guest = program.getSession().join("Claude Code");

        assertFails(GuestException.NO_SUCH_THREAD, guest, "pause", "threadId", 987_654);
        JsonObject answer = call(guest, "pause", "threadId", threadId);
        assertFalse(answer.get("alreadyStopped").getAsBoolean());
        JsonObject stop = call(guest, "waitForStop", "threadId", threadId, "afterStopId", answer.get("afterStopId")).getAsJsonObject("stop");
        assertEquals("pause", stop.get("reason").getAsString());
        assertEquals("mcp", stop.get("causedBy").getAsString());
        assertTrue(call(guest, "stackTrace", "threadId", threadId).toString().contains("Workers.work()"));
        assertTrue(call(guest, "pause", "threadId", threadId).get("alreadyStopped").getAsBoolean());

        assertFails(GuestException.NO_SUCH_THREAD, guest, "continue", "threadId", 987_654);
        assertEquals(1, call(guest, "waitForStop").getAsJsonArray("stoppedThreads").size());
        guest.leave().get(30, TimeUnit.SECONDS);
        program.primary.awaitEvent(0, "continued", body -> body.get("threadId").getAsLong() == threadId);
    }

    @Test
    public void guestPausesVirtualThread() throws Exception {
        program = WorkersProgram.launch(SharedProtocolServer::new, 2, "-Dvirtual=true");
        program.setUserBreakpoints("total");
        program.run();
        Long[] threadIds = program.awaitStops(2);
        program.setUserBreakpoints();
        program.primary.request("threads");
        Guest guest = program.getSession().join("Claude Code");
        for (int i = 0; i < 2; i++) {
            call(guest, "continue", "threadId", threadIds[0]);
            JsonObject answer = call(guest, "pause", "threadId", threadIds[0]);
            call(guest, "waitForStop", "threadId", threadIds[0], "afterStopId", answer.get("afterStopId"));
            assertTrue("The user must see it", program.primary.request("threads").toString().contains("\"id\":" + threadIds[0] + ","));
        }

        int position = program.primary.count();
        guest.leave().get(30, TimeUnit.SECONDS);
        JsonObject continued = program.primary.awaitEvent(position, "continued");
        assertEquals(threadIds[0].longValue(), continued.get("threadId").getAsLong());
        assertFalse("The other thread is at a breakpoint of the user", continued.get("allThreadsContinued").getAsBoolean());
    }

    /**
     * Launches a program whose threads all stop together, and lets one of them stop at the first of the user's breakpoints.
     *
     * @return the ids of that thread and of the other one
     */
    private Long[] runToCommonStop(String... comments) throws Exception {
        return runToCommonStop(SharedProtocolServer::new, null, comments);
    }

    private Long[] runToCommonStop(WorkersProgram.ServerFactory factory, String vmArgs, String... comments) throws Exception {
        boolean suspendAllThreads = DebugSettings.getCurrent().suspendAllThreads;
        DebugSettings.getCurrent().suspendAllThreads = true;
        try {
            program = WorkersProgram.launch(factory, 2, vmArgs);
        } finally {
            DebugSettings.getCurrent().suspendAllThreads = suspendAllThreads;
        }
        program.setUserBreakpoints(comments);
        program.run();
        long threadId = program.awaitStops(1)[0];
        for (JsonElement thread : program.primary.request("threads").getAsJsonArray("threads")) {
            long otherId = thread.getAsJsonObject().get("id").getAsLong();
            if (otherId != threadId && thread.getAsJsonObject().get("name").getAsString().contains("worker-")) {
                return new Long[]{threadId, otherId};
            }
        }
        throw new AssertionError("There should be a second worker");
    }

    @Test
    public void guestLeavesWhileAllThreadsAreStopped() throws Exception {
        Long[] threadIds = runToCommonStop("total");
        program.setUserBreakpoints();
        Guest guest = program.getSession().join("Claude Code");
        long afterStop = call(guest, "step", "threadId", threadIds[1]).get("afterStopId").getAsLong();
        assertEquals("step", call(guest, "waitForStop", "threadId", threadIds[1], "afterStopId", afterStop).getAsJsonObject("stop")
                .get("reason").getAsString());

        int position = program.primary.count();
        guest.leave().get(30, TimeUnit.SECONDS);
        assertEquals("The user is still at a breakpoint", 0, program.primary.getEvents(position, "continued").size());
        assertTrue(program.getSession().getThreadOperations().findThread(threadIds[0]).isSuspended());
    }

    @Test
    public void commonStopLetsEvaluationGoOn() throws Exception {
        Long[] threadIds = runToCommonStop("total", "count", "finish");
        Guest guest = program.getSession().join("Claude Code");
        CompletableFuture<Object> evaluation = guest.request("evaluate", json("threadId", threadIds[0], "expression", "waitForGate()"));
        program.primary.request("stepOut", "threadId", threadIds[1]);
        assertEquals("stopped", call(guest, "waitForStop", "threadId", threadIds[1]).get("outcome").getAsString());
        call(guest, "evaluate", "threadId", threadIds[1], "expression", "openGate()");
        assertEquals("42", WorkersProgram.await(evaluation).getAsJsonObject("value").get("value").getAsString());
    }

    @Test
    public void secondStepComesTooEarly() throws Exception {
        program = WorkersProgram.launch(ProtocolServer::new, 1, "-Dpause=1000");
        program.setUserBreakpoints("finish");
        program.run();
        long threadId = program.awaitStops(1)[0];
        program.setUserBreakpoints();
        int position = program.primary.count();
        program.primary.request("next", "threadId", threadId);
        // The user has pressed the key twice.
        assertFalse(isAccepted(program.primary.send("next", json("threadId", threadId))));
        assertEquals("step", program.primary.awaitEvent(position, "stopped").get("reason").getAsString());

        position = program.primary.count();
        program.primary.request("stepOut", "threadId", threadId);
        program.primary.request("pause", "threadId", threadId);
        assertEquals("pause", program.primary.awaitEvent(position, "stopped").get("reason").getAsString());
        position = program.primary.count();
        assertTrue("another step after the first one was interrupted", isAccepted(program.primary.send("stepOut", json("threadId", threadId))));
        assertEquals("step", program.primary.awaitEvent(position, "stopped").get("reason").getAsString());
    }

    @Test
    public void stepAfterCommonPauseReplacesUnfinishedStep() throws Exception {
        program = WorkersProgram.launch(ProtocolServer::new, 2, "-Dpause=1000");
        program.setUserBreakpoints("finish");
        program.run();
        Long[] threadIds = program.awaitStops(2);
        startLongStep(threadIds[0]);
        int position = program.primary.count();
        program.primary.request("pauseAll", "threadId", threadIds[1]);
        assertEquals("pause", program.primary.awaitEvent(position, "stopped").get("reason").getAsString());
        assertAnotherStepReplacesLongStep(threadIds[0]);
    }

    @Test
    public void stepAfterCommonStopReplacesUnfinishedStep() throws Exception {
        Long[] threadIds = runToCommonStop(ProtocolServer::new, "-Dpause=1000", "finish");
        startLongStep(threadIds[0]);
        program.setUserBreakpoints("sleep"); // Only the other thread has not been there yet.
        int position = program.primary.count();
        program.primary.request("continue", "threadId", threadIds[1]);
        assertEquals("The other thread stops", threadIds[1].longValue(), program.primary.awaitEvent(position, "stopped").get("threadId").getAsLong());
        assertAnotherStepReplacesLongStep(threadIds[0]);
    }

    /**
     * Steps over a call that takes a second.
     */
    private void startLongStep(long threadId) throws Exception {
        program.setUserBreakpoints();
        program.primary.request("next", "threadId", threadId);
        TimeUnit.MILLISECONDS.sleep(200);
        assertFalse("while the thread is running", isAccepted(program.primary.send("stepOut", json("threadId", threadId))));
    }

    /**
     * All threads are stopped, so VS Code lets the user do a step with each of them. That thread is still inside of the long call.
     */
    private void assertAnotherStepReplacesLongStep(long threadId) throws Exception {
        int position = program.primary.count();
        assertTrue(isAccepted(program.primary.send("stepOut", json("threadId", threadId))));
        assertEquals("step", program.primary.awaitEvent(position, "stopped").get("reason").getAsString());
        String method = program.primary.request("stackTrace", "threadId", threadId).getAsJsonArray("stackFrames").get(0).getAsJsonObject()
                .get("name").getAsString();
        assertFalse("This is where the first step wanted to go: " + method, method.contains("work"));

        program.setUserBreakpoints("total");
        position = program.primary.count();
        program.primary.request("continue", "threadId", threadId);
        assertEquals("The first step no longer stops the thread", "breakpoint", program.primary.awaitEvent(position, "stopped").get("reason").getAsString());
    }

    @Test
    public void quickStepsLoseNothing() throws Exception {
        program = WorkersProgram.launch(ProtocolServer::new, 1);
        program.setUserBreakpoints("total");
        program.run();
        long threadId = program.awaitStops(1)[0];
        program.setUserBreakpoints();
        for (int i = 0; i < 100; i++) {
            int position = program.primary.count();
            int first = program.primary.send("next", json("threadId", threadId));
            int second = program.primary.send("next", json("threadId", threadId));
            assertTrue(isAccepted(first));
            boolean both = isAccepted(second);
            int[] stops = new int[1];
            program.primary.awaitEvent(position, "stopped", stop -> ++stops[0] == (both ? 2 : 1));
            assertNotEquals("the thread is really stopped", 0,
                    program.primary.request("stackTrace", "threadId", threadId).getAsJsonArray("stackFrames").size());
        }
    }

    private boolean isAccepted(int seq) throws Exception {
        return program.primary.awaitResponse(seq).get("success").getAsBoolean();
    }

    @Test
    public void allThreadsStopTogether() throws Exception {
        long threadId = runToCommonStop("total")[0];
        Guest guest = program.getSession().join("Claude Code");

        JsonObject threads = call(guest, "threads");
        assertTrue(threads.get("suspendAllThreads").getAsBoolean());
        for (JsonElement thread : threads.getAsJsonArray("threads")) {
            assertEquals(thread.toString(), "stopped", thread.getAsJsonObject().get("state").getAsString());
        }
        assertFails(GuestException.NOT_ALLOWED, guest, "claimThread", "threadId", threadId);
        int position = program.primary.count();
        JsonObject answer = call(guest, "continue", "threadId", threadId);
        assertTrue(answer.get("allThreadsContinued").getAsBoolean());
        assertTrue(program.primary.awaitEvent(position, "continued").get("allThreadsContinued").getAsBoolean());
        JsonObject stop = call(guest, "waitForStop", "afterStopId", answer.get("afterStopId")).getAsJsonObject("stop");
        assertTrue(stop.get("allThreadsStopped").getAsBoolean());
    }

    @Test
    public void userEndsSession() throws Exception {
        program = WorkersProgram.launch(1);
        program.setUserBreakpoints();
        Guest guest = program.getSession().join("Claude Code");
        assertEquals("starting", toJson(program.getSession().describe(guest)).get("state").getAsString());
        program.run();
        JsonObject breakpoint = setBreakpoint(guest, "total", "condition", "round == 0").getAsJsonObject("breakpoint");
        CompletableFuture<Void> ended = new CompletableFuture<>();
        program.getSession().onEnded(() -> ended.complete(null));
        CompletableFuture<Object> waiting = guest.request("waitForStop", null);
        program.primary.awaitEvent(0, "output", body -> body.get("output").getAsString().contains("Workers start"));

        int position = program.primary.count();
        program.primary.request("disconnect", "terminateDebuggee", true);

        List<String> messages = program.primary.getMessages(position).stream().map(JsonObject::toString).collect(Collectors.toList());
        messages.subList(messages.indexOf(messages.stream().filter(message -> message.contains("request_seq")).findFirst().get()),
                messages.size()).clear();
        assertTrue("The primary client would keep the breakpoint of the guest: " + messages, messages.stream().anyMatch(
                message -> message.contains("\"reason\":\"removed\"") && message.contains("\"id\":" + breakpoint.get("id"))));
        assertEquals("ended", WorkersProgram.await(waiting).get("outcome").getAsString());
        ended.get(30, TimeUnit.SECONDS);
        assertFails(GuestException.SESSION_ENDED, guest, "threads");
        assertEquals("ended", call(guest, "waitForStop").get("outcome").getAsString());
        assertTrue(call(guest, "output").toString().contains("Workers start"));
        assertEquals("ended", toJson(program.getSession().describe(guest)).get("state").getAsString());
        guest.leave().get(30, TimeUnit.SECONDS);
    }

    private static JsonObject toJson(Object object) {
        return JsonUtils.toJsonTree(object, Object.class).getAsJsonObject();
    }

    @Test
    public void programWithoutDebuggerCanOnlyBeRead() throws Exception {
        JsonObject arguments = WorkersProgram.createLaunchArguments(0, 0);
        arguments.addProperty("noDebug", true);
        program = WorkersProgram.launch(SharedProtocolServer::new, arguments);
        Guest guest = program.getSession().join("Claude Code");

        assertFails(GuestException.NOT_INSPECTABLE, guest, "threads");
        assertFalse(program.getSession().describe(guest).inspectable);
        program.primary.awaitEvent(0, "terminated");
        assertEquals("ended", call(guest, "waitForStop").get("outcome").getAsString());
        assertTrue(call(guest, "output").toString().contains("Workers end"));
    }

    @Test
    public void wrongRequestsAreRefused() throws Exception {
        program = WorkersProgram.launch(1);
        program.setUserBreakpoints();
        program.run();
        Guest guest = program.getSession().join(null);
        assertFails(GuestException.INVALID_REQUEST, guest, "disconnect");
        assertFails(GuestException.INVALID_REQUEST, guest, "waitForStop", "timeoutMs", -1);
        assertFails(GuestException.NO_SUCH_THREAD, guest, "waitForStop", "threadId", 987_654);
        assertFails(GuestException.INVALID_REQUEST, guest, "variables", "handle", "abc");
        assertFails(GuestException.INVALID_REQUEST, guest, "step", "threadId", "x");
        assertFails(GuestException.NOT_ALLOWED, guest.end());
        assertFails(GuestException.NOT_ALLOWED, guest.start("launch", WorkersProgram.createLaunchArguments(1, 0), new JsonObject()));
        assertEquals("running", program.getSession().describe(guest).state);
    }
}
