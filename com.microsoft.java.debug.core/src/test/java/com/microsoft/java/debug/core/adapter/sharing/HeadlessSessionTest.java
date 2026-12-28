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
import static com.microsoft.java.debug.core.adapter.sharing.WorkersProgram.createLaunchArguments;
import static com.microsoft.java.debug.core.adapter.sharing.WorkersProgram.line;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.util.concurrent.TimeUnit;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.google.gson.JsonObject;

/**
 * Debug sessions that a guest starts, so that they have no primary client.
 */
public class HeadlessSessionTest {
    private SharedSession session;
    private Guest guest;

    @Before
    public void createSession() throws Exception {
        session = SharedProtocolServer.createHeadless(WorkersProgram.createProviders()).getSession();
        guest = session.join("Claude Code");
    }

    @After
    public void endSession() throws Exception {
        guest.leave().get(30, TimeUnit.SECONDS);
    }

    private static JsonObject createBreakpoint(int line, Object... settings) throws Exception {
        JsonObject breakpoint = json(settings);
        breakpoint.addProperty("path", WorkersProgram.getSource().toString());
        breakpoint.addProperty("line", line);
        return breakpoint;
    }

    @Test
    public void guestLaunchesProgram() throws Exception {
        JsonObject options = json("label", "agent 1", "breakpoints",
                new JsonObject[]{createBreakpoint(line("total"), "condition", "round == 3")});
        JsonObject breakpoint = await(guest.start("launch", createLaunchArguments(1, 7), options)).getAsJsonArray("breakpoints").get(0)
                .getAsJsonObject();
        assertEquals("agent 1", breakpoint.get("label").getAsString());

        JsonObject stop = call(guest, "waitForStop").getAsJsonObject("stop");
        assertEquals("breakpoint", stop.get("reason").getAsString());
        assertEquals("mcp", stop.get("causedBy").getAsString());
        assertEquals(breakpoint.get("id"), stop.getAsJsonArray("hitBreakpointIds").get(0));
        long threadId = stop.get("threadId").getAsLong();
        assertEquals("3", call(guest, "evaluate", "threadId", threadId, "expression", "round").getAsJsonObject("value").get("value").getAsString());
        SharedTypes.SessionInfo info = session.describe(guest);
        assertEquals("stopped", info.state);
        assertEquals("mcp", info.startedBy);
        assertTrue(info.mine && info.outputCaptured && info.inspectable);
        assertFalse(session.describe(session.join("Another agent")).mine);

        call(guest, "evaluate", "threadId", threadId, "expression", "finishAll()");
        long afterStop = call(guest, "continue", "threadId", threadId).get("afterStopId").getAsLong();
        JsonObject end = call(guest, "waitForStop", "afterStopId", afterStop);
        assertEquals("ended", end.get("outcome").getAsString());
        assertEquals(7, end.get("exitCode").getAsInt());
        String output = call(guest, "output").toString();
        assertTrue(output, output.contains("Workers start") && output.contains("Workers end"));
        assertFails(GuestException.SESSION_ENDED, guest, "threads");
    }

    @Test
    public void ownerEndsProgram() throws Exception {
        await(guest.start("launch", createLaunchArguments(1, 0), new JsonObject()));
        Process process = session.context.getDebuggeeProcess();
        assertTrue(process.isAlive());
        assertFails(GuestException.NOT_ALLOWED, session.join("Another agent").end());
        assertFails(GuestException.NOT_ALLOWED, guest.start("launch", createLaunchArguments(1, 0), new JsonObject()));

        assertEquals("terminated", await(guest.end()).get("how").getAsString());
        assertTrue("The program must end", process.waitFor(30, TimeUnit.SECONDS));
        assertTrue(session.isEnded());
        assertTrue(await(guest.end()).get("ended").getAsBoolean());
    }

    @Test
    public void programEndsWhenItsOwnerLeaves() throws Exception {
        await(guest.start("launch", createLaunchArguments(1, 0), json("breakpoints", new JsonObject[]{createBreakpoint(line("total"))})));
        call(guest, "waitForStop");
        Process process = session.context.getDebuggeeProcess();

        guest.leave().get(30, TimeUnit.SECONDS);
        assertTrue("The program must end", process.waitFor(30, TimeUnit.SECONDS));
        assertTrue(session.isEnded());
    }

    @Test
    public void programDoesNotRunWithWrongBreakpoint() throws Exception {
        String message = assertFails(GuestException.BREAKPOINT_INVALID, guest.start("launch", createLaunchArguments(1, 0),
                json("breakpoints", new JsonObject[]{createBreakpoint(line("total")), createBreakpoint(1)})));
        assertTrue(message, message.contains("line 1 "));
        assertTrue("The program must end", session.context.getDebuggeeProcess().waitFor(30, TimeUnit.SECONDS));
        assertFalse(call(guest, "output").toString().contains("Workers start"));
        assertTrue(session.isEnded());
    }

    @Test
    public void failureToStartIsExplained() throws Exception {
        JsonObject arguments = createLaunchArguments(1, 0);
        arguments.addProperty("vmArgs", "-XX:NoSuchOption");
        String message = assertFails(GuestException.LAUNCH_FAILED, guest.start("launch", arguments, new JsonObject()));
        assertTrue(message, message.contains("Unrecognized VM option"));
        assertTrue(session.isEnded());

        // Here the virtual machine starts, so it is up to the guest to read what happened.
        SharedSession other = SharedProtocolServer.createHeadless(WorkersProgram.createProviders()).getSession();
        Guest otherGuest = other.join("Claude Code");
        arguments = createLaunchArguments(1, 0);
        arguments.addProperty("mainClass", "Missing");
        await(otherGuest.start("launch", arguments, new JsonObject()));
        JsonObject end = call(otherGuest, "waitForStop");
        assertEquals("ended", end.get("outcome").getAsString());
        assertEquals(1, end.get("exitCode").getAsInt());
        assertTrue(call(otherGuest, "output").toString().contains("Missing"));
    }

    @Test
    public void attachedProgramGoesOnAfterTheSession() throws Exception {
        JsonObject arguments = createLaunchArguments(2, 0);
        Process process = new ProcessBuilder(new File(System.getProperty("java.home"), "bin/java").toString(),
                "-agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=127.0.0.1:0", "-cp",
                arguments.getAsJsonArray("classPaths").get(0).getAsString(), "Workers", "2", "0").redirectErrorStream(true).start();
        try {
            BufferedReader output = new BufferedReader(new InputStreamReader(process.getInputStream()));
            // Listening for transport dt_socket at address: 12345
            String port = output.readLine().replaceAll(".*:\\s*", "");
            await(guest.start("attach", json("hostName", "localhost", "port", Integer.valueOf(port)),
                    json("breakpoints", new JsonObject[]{createBreakpoint(line("total"))})));
            SharedTypes.SessionInfo info = session.describe(guest);
            assertEquals("attach", info.kind);
            assertFalse(info.outputCaptured);
            long threadId = call(guest, "waitForStop").getAsJsonObject("stop").get("threadId").getAsLong();
            assertTrue(call(guest, "stackTrace", "threadId", threadId).toString().contains("Workers.work()"));

            assertEquals("detached", await(guest.end()).get("how").getAsString());
            assertFalse("The program must go on", process.waitFor(1, TimeUnit.SECONDS));
        } finally {
            process.destroyForcibly();
        }
    }

    @Test
    public void attachToNothingFails() throws Exception {
        assertFails(GuestException.ATTACH_FAILED, guest.start("attach", json("hostName", "localhost", "port", 1, "timeout", 1000), new JsonObject()));
        assertTrue(session.isEnded());
    }
}
