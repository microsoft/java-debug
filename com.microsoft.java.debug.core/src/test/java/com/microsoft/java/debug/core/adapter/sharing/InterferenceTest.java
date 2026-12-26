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
import static com.microsoft.java.debug.core.adapter.sharing.WorkersProgram.await;
import static com.microsoft.java.debug.core.adapter.sharing.WorkersProgram.call;
import static com.microsoft.java.debug.core.adapter.sharing.WorkersProgram.line;
import static com.microsoft.java.debug.core.adapter.sharing.WorkersProgram.setBreakpoint;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.google.gson.JsonObject;
import com.sun.jdi.ThreadReference;

/**
 * The user and guests do different things in one program at the same time. None of it may get in the way of the others.
 */
public class InterferenceTest {
    private WorkersProgram program;
    private PrimaryClient primary;
    private Guest guest;

    @Before
    public void launchProgram() throws Exception {
        program = WorkersProgram.launch(2);
        primary = program.primary;
        guest = program.getSession().join("Claude Code");
    }

    @After
    public void endProgram() throws Exception {
        program.close();
    }

    /**
     * Runs the program until both threads are stopped at the first of the user's breakpoints.
     *
     * @param comments the comments on the lines of the breakpoints, in the order in which a thread gets there
     * @return the ids of the threads
     */
    private Long[] runTo(String... comments) throws Exception {
        program.setUserBreakpoints(comments);
        program.run();
        return program.awaitStops(2);
    }

    /**
     * Lets the user continue threads, and waits until they are stopped again.
     *
     * @return the position of the first new message
     */
    private int goOn(Long... threadIds) throws Exception {
        int position = primary.count();
        for (long threadId : threadIds) {
            primary.request("continue", "threadId", threadId);
        }
        for (long threadId : threadIds) {
            awaitStop(position, threadId);
        }
        return position;
    }

    private JsonObject awaitStop(int position, long threadId) throws Exception {
        return primary.awaitEvent(position, "stopped", body -> body.get("threadId").getAsLong() == threadId);
    }

    private void assertHolds(long threadId) throws Exception {
        TimeUnit.MILLISECONDS.sleep(200);
        ThreadReference thread = program.getSession().getThreadOperations().findThread(threadId);
        assertTrue("The thread runs although it was reported as stopped", thread.isSuspended());
        assertTrue(thread.frameCount() > 0);
    }

    // ------------------------------------------------------------------------------------------------------------ steps

    @Test
    public void breakpointThatDoesNotStopLetsStepGoOn() throws Exception {
        long threadId = runTo("total")[0];
        setBreakpoint(guest, "count", "condition", "isNever()");
        setBreakpoint(guest, "check", "logMessage", "checked");

        assertEquals("step " + line("finish"), stepOver(threadId));
        assertEquals("step", stepOver(threadId).split(" ")[0]);
        assertTrue(call(guest, "output").toString().contains("checked"));
    }

    @Test
    public void breakpointThatStopsEndsStep() throws Exception {
        long threadId = runTo("total")[0];
        JsonObject breakpoint = setBreakpoint(guest, "count", "condition", "isAlways()").getAsJsonObject("breakpoint");

        assertEquals("breakpoint " + line("count"), stepOver(threadId));
        call(guest, "removeBreakpoint", "breakpointId", breakpoint.get("id"));
        int position = primary.count();
        primary.request("continue", "threadId", threadId);
        assertEquals("Nothing is left of the step", "breakpoint " + line("total"), describeNextStop(position, threadId));
    }

    private String stepOver(long threadId) throws Exception {
        int position = primary.count();
        primary.request("next", "threadId", threadId);
        return describeNextStop(position, threadId);
    }

    private String describeNextStop(int position, long threadId) throws Exception {
        return awaitStop(position, threadId).get("reason").getAsString() + " " + getLine(threadId);
    }

    private int getLine(long threadId) throws Exception {
        return primary.request("stackTrace", "threadId", threadId).getAsJsonArray("stackFrames").get(0).getAsJsonObject().get("line").getAsInt();
    }

    @Test
    public void breakpointInClassThatStepsSkipLetsStepIntoGoOn() throws Exception {
        long threadId = runWithFilters(null, "total", "skipClasses", new String[]{"java.*", "jdk.*", "sun.*", "Workers$Order"});
        guest = program.getSession().join("Claude Code");
        setBreakpoint(guest, "count", "condition", "isNever()");
        assertEquals("step " + line("finish"), stepInto(threadId));

        goTo("total", threadId);
        setBreakpoint(guest, "count", "logMessage", "counted");
        assertEquals("step " + line("finish"), stepInto(threadId));
        assertTrue(call(guest, "output").toString().contains("counted"));

        goTo("total", threadId);
        setBreakpoint(guest, "count", "condition", "isAlways()");
        assertEquals("breakpoint " + line("count"), stepInto(threadId));
        assertHolds(threadId);
    }

    @Test
    public void breakpointsDoNotChangeWhereStepIntoEnds() throws Exception {
        long threadId = runWithFilters("-Dcallback=true", "listen", "skipClasses", new String[]{"java.*", "jdk.*", "sun.*", "Workers$Library"});
        guest = program.getSession().join("Claude Code");
        for (String command : Arrays.asList("stepIn", "next")) {
            setBreakpoint(guest, "listen", "condition", "isNever()");
            setBreakpoint(guest, "after", "logMessage", "after");
            int position = primary.count();
            primary.request(command, "threadId", threadId);
            assertEquals("The step does not end before the loop in that line does", "step " + line("listened"), describeNextStop(position, threadId));
            goTo("listen", threadId);
        }

        // This method and the one that the library calls after it are called by the same method.
        goTo("listened", threadId);
        assertEquals("step " + (line("listened") + 1), stepInto(threadId));
        String expected = stepInto(threadId);
        for (String[] setting : new String[][]{{"condition", "isNever()"}, {"logMessage", "after"}}) {
            goTo("listened", threadId);
            stepInto(threadId);
            setBreakpoint(guest, "after", setting);
            assertEquals(setting[0], expected, stepInto(threadId));
        }
        assertHolds(threadId);
    }

    @Test
    public void stepIntoDoesNotEndInConditionOfFunctionBreakpoint() throws Exception {
        long threadId = runWithFilters("-Dcallback=true", "listen", "skipClasses", new String[]{"java.*", "jdk.*", "sun.*", "Workers$Library"});
        primary.request("setFunctionBreakpoints", "breakpoints", new JsonObject[]{json("name", "Workers$Library#after", "condition", "isNever()")});
        assertEquals("step " + line("listened"), stepInto(threadId));
        goTo("listen", threadId);
        primary.request("setFunctionBreakpoints", "breakpoints", new JsonObject[]{json("name", "Workers$Library#after", "condition", "isAlways()")});
        assertEquals("function breakpoint " + line("after"), stepInto(threadId));
        assertHolds(threadId);
    }

    /**
     * Lets a thread run to a line. No breakpoint is left after that.
     */
    private void goTo(String comment, long threadId) throws Exception {
        // Otherwise a guest's breakpoint on that line would be taken for the one that the client sends.
        program.setUserBreakpoints();
        program.setUserBreakpoints(comment);
        goOn(threadId);
        program.setUserBreakpoints();
    }

    private String stepInto(long threadId) throws Exception {
        int position = primary.count();
        primary.request("stepIn", "threadId", threadId);
        return describeNextStop(position, threadId);
    }

    @Test
    public void stepIntoTargetLetsOtherThreadsStop() throws Exception {
        Long[] threadIds = runTo("total");
        setBreakpoint(guest, "finish");
        setBreakpoint(guest, "check");
        CompletableFuture<Object> steps = new CompletableFuture<>();
        Thread otherAgent = new Thread(() -> {
            try {
                for (int i = 0; i < 100; i++) {
                    long afterStop = call(guest, "continue", "threadId", threadIds[1]).get("afterStopId").getAsLong();
                    JsonObject answer = call(guest, "waitForStop", "threadId", threadIds[1], "afterStopId", afterStop);
                    ThreadReference thread = program.getSession().getThreadOperations().findThread(threadIds[1]);
                    assertTrue("Stop " + i + " did not hold: " + answer, thread.isSuspended());
                }
                steps.complete(new JsonObject());
            } catch (Exception | AssertionError e) {
                steps.completeExceptionally(e);
            }
        });
        otherAgent.start();
        while (!steps.isDone()) {
            int frameId = primary.request("stackTrace", "threadId", threadIds[0]).getAsJsonArray("stackFrames").get(0).getAsJsonObject().get("id").getAsInt();
            JsonObject target = primary.request("stepInTargets", "frameId", frameId).getAsJsonArray("targets").get(0).getAsJsonObject();
            int position = primary.count();
            primary.request("stepIn", "threadId", threadIds[0], "targetId", target.get("id"));
            assertEquals("step " + line("count"), describeNextStop(position, threadIds[0]));
            for (String expected : Arrays.asList("finish", "check", "total")) {
                position = primary.count();
                primary.request("continue", "threadId", threadIds[0]);
                assertEquals("breakpoint " + line(expected), describeNextStop(position, threadIds[0]));
            }
        }
        await(steps);
    }

    @Test
    public void stepFromNativeMethodEnds() throws Exception {
        long threadId = program.runFreely(2)[0];
        while (true) {
            JsonObject answer = call(guest, "pause", "threadId", threadId);
            call(guest, "waitForStop", "threadId", threadId, "afterStopId", answer.get("afterStopId"));
            if (program.getSession().getThreadOperations().findThread(threadId).frame(0).location().method().isNative()) {
                break;
            }
            call(guest, "continue", "threadId", threadId);
        }

        long afterStop = call(guest, "step", "threadId", threadId, "kind", "over").get("afterStopId").getAsLong();
        JsonObject stop = call(guest, "waitForStop", "threadId", threadId, "afterStopId", afterStop, "timeoutMs", 20_000).getAsJsonObject("stop");
        assertEquals("step", stop.get("reason").getAsString());
    }

    // ------------------------------------------------------------------------------------------- breakpoints in one place

    @Test
    public void conditionDoesNotUndoStopInSamePlace() throws Exception {
        // For the JVM, the declaration of a method is the same place as the first line in it.
        Long[] threadIds = runTo("total", "declaration");
        setBreakpoint(guest, "check", "condition", "isNever()");
        int position = goOn(threadIds);
        for (long threadId : threadIds) {
            assertHolds(threadId);
            JsonObject stop = call(guest, "waitForStop", "threadId", threadId).getAsJsonObject("stop");
            assertEquals("user", stop.get("causedBy").getAsString());
            assertEquals("Both breakpoints were hit", 2, stop.getAsJsonArray("hitBreakpointIds").size());
        }
        assertEquals("Every thread stopped once", 2, primary.getEvents(position, "stopped").size());
    }

    @Test
    public void messageIsLoggedAlthoughThreadStops() throws Exception {
        long threadId = runTo("total", "declaration")[0];
        setBreakpoint(guest, "check", "logMessage", "checked");
        goOn(threadId);
        assertHolds(threadId);
        assertTrue(call(guest, "output").toString().contains("checked"));
    }

    @Test
    public void messageIsLoggedWhateverStopsThread() throws Exception {
        long threadId = runTo("total")[0];
        program.setUserBreakpoints();
        setBreakpoint(guest, "check", "logMessage", "checked");
        setFunctionBreakpoint(null);
        assertEquals("function breakpoint", logAndStop(threadId));
        setFunctionBreakpoint("isAlways()");
        assertEquals("function breakpoint", logAndStop(threadId));

        primary.request("setFunctionBreakpoints", "breakpoints", new JsonObject[0]);
        setUserCondition("declaration");
        setBreakpoint(guest, "check", "logMessage", "checked");
        assertEquals("A breakpoint on a declaration is called that, too", "function breakpoint", logAndStop(threadId));
        setUserCondition("check");
        setBreakpoint(guest, "declaration", "logMessage", "checked");
        assertEquals("breakpoint", logAndStop(threadId));
        assertHolds(threadId);
    }

    /**
     * Sets the only breakpoint of the user. Its condition is always met.
     */
    private void setUserCondition(String comment) throws Exception {
        primary.request("setBreakpoints", "source", primary.createSource(WorkersProgram.getSource().toString()),
                "breakpoints", new JsonObject[]{json("line", line(comment), "condition", "isAlways()")});
    }

    /**
     * Continues a thread that writes a message to the debug console and stops then.
     *
     * @return the reason of the stop
     */
    private String logAndStop(long threadId) throws Exception {
        int position = goOn(threadId);
        assertEquals("[checked]", primary.getEvents(position, "output").stream().map(body -> body.get("output").getAsString().trim())
                .collect(Collectors.toList()).toString());
        assertEquals(1, primary.getEvents(position, "stopped").size());
        return awaitStop(position, threadId).get("reason").getAsString();
    }

    @Test
    public void functionBreakpointAndLineBreakpointStopOnce() throws Exception {
        long threadId = runTo("total", "check")[0];
        setFunctionBreakpoint(null);
        int position = goOn(threadId);
        assertHolds(threadId);
        assertEquals(1, primary.getEvents(position, "stopped").size());
        assertEquals("breakpoint", awaitStop(position, threadId).get("reason").getAsString());
        assertEquals(2, call(guest, "waitForStop", "threadId", threadId).getAsJsonObject("stop").getAsJsonArray("hitBreakpointIds").size());
    }

    @Test
    public void conditionDoesNotUndoFunctionBreakpoint() throws Exception {
        long threadId = runTo("total")[0];
        setBreakpoint(guest, "check", "condition", "isNever()");
        primary.request("setFunctionBreakpoints", "breakpoints", new JsonObject[]{json("name", "Workers#finish")});
        int position = primary.count();
        primary.request("continue", "threadId", threadId);
        assertEquals("function breakpoint " + line("check"), describeNextStop(position, threadId));
        assertHolds(threadId);
    }

    @Test
    public void conditionOfFunctionBreakpointDoesNotUndoStopInSamePlace() throws Exception {
        long threadId = runTo("total")[0];
        program.setUserBreakpoints();
        setBreakpoint(guest, "check");
        setFunctionBreakpoint("isNever()");
        for (int i = 0; i < 10; i++) {
            int position = goOn(threadId);
            assertEquals("breakpoint " + line("check"), describeNextStop(position, threadId));
        }
        assertHolds(threadId);
    }

    @Test
    public void conditionsInOnePlaceAreEvaluatedOneAfterTheOther() throws Exception {
        long threadId = runTo("total")[0];
        program.setUserBreakpoints();
        setBreakpoint(guest, "check", "condition", "isNever()");
        setFunctionBreakpoint("isAlways()");
        for (int i = 0; i < 10; i++) {
            int position = goOn(threadId);
            assertEquals("function breakpoint " + line("check"), describeNextStop(position, threadId));
            assertEquals("user", call(guest, "waitForStop", "threadId", threadId).getAsJsonObject("stop").get("causedBy").getAsString());
        }
        assertHolds(threadId);
    }

    @Test
    public void conditionOfFunctionBreakpointDoesNotUndoStep() throws Exception {
        long threadId = runTo("finish")[0];
        program.setUserBreakpoints();
        setFunctionBreakpoint("isNever()");
        int position = primary.count();
        primary.request("stepIn", "threadId", threadId);
        assertEquals("step " + line("check"), describeNextStop(position, threadId));
        assertHolds(threadId);
    }

    @Test
    public void functionBreakpointStopsInMethodThatStepsSkip() throws Exception {
        long threadId = runToConstructorThatStepsSkip("isAlways()");
        int position = primary.count();
        primary.request("stepIn", "threadId", threadId);
        assertEquals("function breakpoint " + line("constructor"), describeNextStop(position, threadId));
        assertHolds(threadId);
    }

    @Test
    public void conditionOfFunctionBreakpointLetsStepSkipMethod() throws Exception {
        long threadId = runToConstructorThatStepsSkip("isNever()");
        int position = primary.count();
        primary.request("stepIn", "threadId", threadId);
        assertEquals("step " + line("total"), describeNextStop(position, threadId));
        assertHolds(threadId);
    }

    /**
     * Stops a thread where it calls a constructor. The user doesn't want to step into those, but has a function breakpoint on it.
     */
    private long runToConstructorThatStepsSkip(String condition) throws Exception {
        long threadId = runWithFilters(null, "finish", "skipConstructors", true, "skipClasses", new String[]{"java.*", "jdk.*", "sun.*"});
        while (getLine(threadId) != line("total") - 1) {
            stepOver(threadId);
        }
        primary.request("setFunctionBreakpoints", "breakpoints", new JsonObject[]{json("name", "Workers$Order#<init>", "condition", condition)});
        return threadId;
    }

    /**
     * Runs another program with one thread until it is at a line.
     *
     * @param vmArgs      the system property that makes the program behave in a special way, or null
     * @param stepFilters the names and values of the filters
     */
    private long runWithFilters(String vmArgs, String comment, Object... stepFilters) throws Exception {
        program.close();
        JsonObject arguments = WorkersProgram.createLaunchArguments(1, 0);
        arguments.addProperty("vmArgs", vmArgs);
        arguments.add("stepFilters", json(stepFilters));
        program = WorkersProgram.launch(SharedProtocolServer::new, arguments);
        primary = program.primary;
        primary.awaitEvent(0, "initialized");
        program.setUserBreakpoints(comment);
        program.run();
        long threadId = program.awaitStops(1)[0];
        program.setUserBreakpoints();
        return threadId;
    }

    private void setFunctionBreakpoint(String condition) throws Exception {
        primary.request("setFunctionBreakpoints", "breakpoints", new JsonObject[]{json("name", "Workers#finish", "condition", condition)});
    }

    @Test
    public void errorInConditionIsForWhoeverWroteIt() throws Exception {
        long threadId = runTo("total")[0];
        setBreakpoint(guest, "finish", "condition", "unknown == 1");
        long afterStop = call(guest, "continue", "threadId", threadId).get("afterStopId").getAsLong();
        JsonObject stop = call(guest, "waitForStop", "threadId", threadId, "afterStopId", afterStop).getAsJsonObject("stop");
        assertTrue(stop.toString(), stop.get("text").getAsString().contains("unknown cannot be resolved"));
        assertEquals("mcp", stop.get("causedBy").getAsString());
        assertTrue(call(guest, "output").toString().contains("unknown cannot be resolved"));
        assertEquals("Nothing may pop up", 0, primary.getEvents(0, "usernotification").size());

        primary.request("setBreakpoints", "source", primary.createSource(WorkersProgram.getSource().toString()),
                "breakpoints", new JsonObject[]{json("line", line("check"), "condition", "mistake == 1")});
        primary.request("continue", "threadId", threadId);
        assertTrue(primary.awaitEvent(0, "usernotification").get("message").getAsString().contains("mistake cannot be resolved"));
    }

    @Test
    public void errorOfHostStopsNothing() throws Exception {
        Long[] threadIds = runTo("total");
        assertFails(GuestException.EVALUATION_FAILED, guest, "evaluate", "threadId", threadIds[0], "expression", "fail()");
        int frameId = primary.request("stackTrace", "threadId", threadIds[0]).getAsJsonArray("stackFrames").get(0).getAsJsonObject().get("id").getAsInt();
        JsonObject answer = primary.awaitResponse(primary.send("evaluate", json("frameId", frameId, "expression", "fail()")));
        assertFalse(answer.get("success").getAsBoolean());

        setBreakpoint(guest, "finish", "condition", "fail()");
        int position = primary.count();
        primary.request("continue", "threadId", threadIds[1]);
        assertEquals("breakpoint " + line("finish"), describeNextStop(position, threadIds[1]));
    }

    // ------------------------------------------------------------------------------------------------------ evaluations

    @Test
    public void userPausesEverythingDuringEvaluation() throws Exception {
        Long[] threadIds = runTo("finish");
        CompletableFuture<Object> evaluation = guest.request("evaluate", json("threadId", threadIds[0], "expression", "waitForGate()"));
        primary.request("pauseAll", "threadId", threadIds[1]);
        call(guest, "evaluate", "threadId", threadIds[1], "expression", "openGate()");
        assertEquals("42", await(evaluation).getAsJsonObject("value").get("value").getAsString());
        assertHolds(threadIds[0]);
    }

    @Test
    public void userPausesEverythingAfterContinuing() throws Exception {
        Long[] threadIds = runTo("finish");
        program.setUserBreakpoints();
        CompletableFuture<Object> evaluation = guest.request("evaluate", json("threadId", threadIds[0], "expression", "waitForGate()"));
        primary.request("continue", "threadId", threadIds[0]);
        primary.request("pauseAll", "threadId", threadIds[1]);
        call(guest, "evaluate", "threadId", threadIds[1], "expression", "openGate()");
        await(evaluation);
        assertHolds(threadIds[0]);
    }

    @Test
    public void userPausesThreadAfterContinuingIt() throws Exception {
        Long[] threadIds = runTo("finish");
        program.setUserBreakpoints();
        CompletableFuture<Object> evaluation = guest.request("evaluate", json("threadId", threadIds[0], "expression", "waitForGate()"));
        primary.request("continue", "threadId", threadIds[0]);
        int position = primary.count();
        primary.request("pause", "threadId", threadIds[0]);
        assertEquals("pause", awaitStop(position, threadIds[0]).get("reason").getAsString());
        int request = primary.send("stackTrace", json("threadId", threadIds[0]));
        assertFalse("The evaluation goes on", primary.awaitResponse(request).get("success").getAsBoolean());

        position = primary.count();
        call(guest, "evaluate", "threadId", threadIds[1], "expression", "openGate()");
        assertEquals("42", await(evaluation).getAsJsonObject("value").get("value").getAsString());
        assertTrue("The client loads the stack again", awaitStop(position, threadIds[0]).get("preserveFocusHint").getAsBoolean());
        assertHolds(threadIds[0]);
    }

    @Test
    public void userOvertakesWaitingGuests() throws Exception {
        Long[] threadIds = runTo("finish");
        CompletableFuture<Object> first = guest.request("evaluate", json("threadId", threadIds[0], "expression", "waitForGate()"));
        CompletableFuture<Object> second = guest.request("evaluate", json("threadId", threadIds[1], "expression", "isAlways()"));
        CompletableFuture<Object> third = guest.request("evaluate", json("threadId", threadIds[1], "expression", "openGate()"));
        primary.request("threads");
        assertFalse("The user must not have to wait for more than one guest", second.isDone());
        assertEquals("true", await(second).getAsJsonObject("value").get("value").getAsString());
        await(third);
        await(first);
    }

    @Test
    public void nothingIsDoneForGuestThatLeft() throws Exception {
        Long[] threadIds = runTo("finish");
        guest.request("evaluate", json("threadId", threadIds[0], "expression", "waitForGate()"));
        JsonObject arguments = json("path", WorkersProgram.getSource().toString(), "line", line("total"));
        CompletableFuture<Object> late = guest.request("setBreakpoint", arguments);
        guest.leave().get(30, TimeUnit.SECONDS);

        assertFails(GuestException.NOT_ALLOWED, late);
        Guest other = program.getSession().join("Another agent");
        assertEquals("Only the breakpoint of the user is left", 1, call(other, "listBreakpoints").getAsJsonArray("breakpoints").size());
        call(other, "evaluate", "threadId", threadIds[1], "expression", "openGate()");
    }

    // ---------------------------------------------------------------------------------------------- pausing and continuing

    @Test
    public void pauseDoesNotStopInCondition() throws Exception {
        long threadId = program.runFreely(2)[0];
        int position = primary.count();
        setBreakpoint(guest, "sleep", "condition", "isNever()");
        for (int i = 0; i < 5; i++) {
            JsonObject answer = call(guest, "pause", "threadId", threadId);
            JsonObject stop = call(guest, "waitForStop", "threadId", threadId, "afterStopId", answer.get("afterStopId")).getAsJsonObject("stop");
            assertEquals("pause", stop.get("reason").getAsString());
            String stack = call(guest, "stackTrace", "threadId", threadId).toString();
            assertTrue(stack, stack.contains("Workers.work()") && !stack.contains("isNever"));
            call(guest, "continue", "threadId", threadId, "stopId", stop.get("stopId"));
        }
        assertEquals(0, primary.getEvents(position, "usernotification").size());
        assertEquals(5, primary.getEvents(position, "stopped").size());
    }

    @Test
    public void guestContinuesOnlyWhatItSaw() throws Exception {
        long threadId = runTo("total")[0];
        long stopId = call(guest, "waitForStop", "threadId", threadId).getAsJsonObject("stop").get("stopId").getAsLong();
        goOn(threadId);

        String message = assertFails(GuestException.STALE_STOP, guest, "continue", "threadId", threadId, "stopId", stopId);
        assertTrue(message, message.contains("not at stop " + stopId));
        assertFails(GuestException.STALE_STOP, guest, "step", "threadId", threadId, "stopId", stopId);
        JsonObject current = call(guest, "waitForStop", "threadId", threadId).getAsJsonObject("stop");
        call(guest, "step", "threadId", threadId, "stopId", current.get("stopId"));
    }

    @Test
    public void userIsTooLate() throws Exception {
        long threadId = runTo("total")[0];
        program.setUserBreakpoints();
        int position = primary.count();
        call(guest, "continue", "threadId", threadId);

        // The user could not see that yet.
        primary.request("next", "threadId", threadId);
        assertFalse(primary.request("continue", "threadId", threadId).get("allThreadsContinued").getAsBoolean());
        TimeUnit.MILLISECONDS.sleep(200);
        assertEquals("The other thread stays where it is", 1, call(guest, "waitForStop").getAsJsonArray("stoppedThreads").size());
        assertEquals(0, primary.getEvents(position, "stopped").size());
    }

    @Test
    public void userPausesAndContinuesThreadThatGuestContinued() throws Exception {
        Long[] threadIds = runTo("total");
        program.setUserBreakpoints();
        call(guest, "continue", "threadId", threadIds[0]);
        primary.request("pauseAll", "threadId", threadIds[1]);
        assertHolds(threadIds[0]);
        primary.request("continue", "threadId", threadIds[0]);
        TimeUnit.MILLISECONDS.sleep(200);
        assertFalse(program.getSession().getThreadOperations().findThread(threadIds[0]).isSuspended());
    }
}
