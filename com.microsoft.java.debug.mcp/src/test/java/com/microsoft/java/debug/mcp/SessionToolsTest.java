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

import java.util.List;
import java.util.concurrent.TimeUnit;

import org.junit.Test;

import com.google.gson.JsonObject;

public class SessionToolsTest extends ToolTestBase {
    private static final String NO_PROGRAM = "No program is being debugged right now. That is normal until somebody starts one: use launch, or ask the user to "
            + "press F5 in VS Code.";
    private static final String ENDED = "'state':'ended','stoppedThreads':[]";

    @Test
    public void testStateOfStoppedProgram() throws Exception {
        assertTrue(call("get_state", "").startsWith("Session 7-1: demo.WorkersMain, project \"sample\", started by the user, stopped threads: 1\n"
                + "Thread 28 \"worker-counter\" stopped at breakpoint 3 (set by an agent of this conversation).\n"));
    }

    @Test
    public void testStateOfRunningProgram() throws Exception {
        endpoint.answer("listSessions", sessions(session("7-1", RUNNING)));
        assertEquals("Session 7-1: demo.WorkersMain, project \"sample\", started by the user, running\n"
                + "No thread is stopped. To look into the program, set a breakpoint and call wait_for_stop, or pause a thread from list_threads.",
                call("get_state", ""));
    }

    @Test
    public void testStateOfEndedProgram() throws Exception {
        endpoint.answer("listSessions", sessions(session("7-1", ENDED + ",'exitCode':1")));
        assertEquals("Session 7-1: demo.WorkersMain, project \"sample\", started by the user, ended with exit code 1\n"
                + "The program has ended with exit code 1.\nout| ok", call("get_state", "'sessionId':'7-1'"));
    }

    @Test
    public void testStateOfProgramWithoutDebugging() throws Exception {
        endpoint.answer("listSessions", sessions("{'sessionId':'7-1','kind':'launch','startedBy':'user','state':'running','inspectable':false}"));
        assertEquals("Session 7-1: a Java program, started by the user, running without debugging, so only get_output works", call("get_state", ""));
        assertContains(call("get_output", ""), "out| ok");
        // It is no candidate for the tools that need a debugger.
        assertContains(callAndFail("list_threads", ""), NO_PROGRAM);
    }

    @Test
    public void testListSessions() throws Exception {
        endpoint.answer("listSessions", sessions(session("7-1", STOPPED), session("7-2", ENDED),
                "{'sessionId':'7-3','kind':'attach','hostName':'localhost','port':5005,'startedBy':'mcp','mine':true,'inspectable':true," + RUNNING + "}",
                "{'sessionId':'7-4','kind':'unknown','startedBy':'mcp','mine':false,'inspectable':true,'state':'starting'}"));
        assertEquals("Debug sessions:\n"
                + "- 7-1: demo.WorkersMain, project \"sample\", started by the user, stopped threads: 1\n"
                + "- 7-2: demo.WorkersMain, project \"sample\", started by the user, ended\n"
                + "- 7-3: the program at localhost:5005, started by an agent of this conversation, running\n"
                + "- 7-4: a Java program, started by another agent, starting", call("list_sessions", ""));
        endpoint.answer("listSessions", sessions());
        assertEquals(NO_PROGRAM, call("list_sessions", ""));
    }

    @Test
    public void testNoSession() throws Exception {
        endpoint.answer("listSessions", sessions());
        assertEquals(NO_PROGRAM, callAndFail("get_state", ""));
        assertEquals("There is no debug session \"7-9\" any more. " + NO_PROGRAM, callAndFail("get_state", "'sessionId':'7-9'"));
    }

    @Test
    public void testChoiceOfSession() throws Exception {
        endpoint.answer("listSessions", sessions(session("7-1", STOPPED), session("7-2", RUNNING), session("7-3", ENDED)));
        String text = callAndFail("get_state", "");
        assertContains(text, "There are several debug sessions. Pass the sessionId of the one you mean:\n- 7-1: ");
        assertContains(text, "\n- 7-2: ");
        assertContains(call("get_state", "'sessionId':'7-2'"), "Session 7-2: ");
        assertContains(call("get_output", "'sessionId':'7-3'"), "ok");
        text = callAndFail("get_state", "'sessionId':'7-9'");
        assertContains(text, "There is no debug session \"7-9\". These sessions are known:\n- 7-1: ");

        // One that has ended does not count.
        endpoint.answer("listSessions", sessions(session("7-2", RUNNING), session("7-3", ENDED)));
        assertContains(call("get_state", ""), "Session 7-2: ");
        endpoint.answer("listSessions", sessions(session("7-3", ENDED)));
        assertContains(callAndFail("get_output", ""), NO_PROGRAM + " These sessions are known:\n- 7-3: ");
    }

    @Test
    public void testSessionsOfSeveralWindows() throws Exception {
        try (FakeEndpoint other = new FakeEndpoint(files, project.getParent().toString())) {
            other.answer("listSessions", sessions(session("8-1", RUNNING)));
            assertContains(callAndFail("get_state", ""), "There are several debug sessions.");
            assertContains(call("get_state", "'sessionId':'8-1'"), "Session 8-1: ");
            assertContains(call("get_state", "'sessionId':'7-1'"), "Session 7-1: ");
            // A window that does not answer properly is no reason to give up.
            other.fail("listSessions", "internalError", "Something is wrong.");
            assertContains(call("get_state", ""), "Session 7-1: ");
            String note = "\nThose of the VS Code window with " + project.getParent() + " are missing. Something is wrong.";
            assertTrue(call("list_sessions", "").endsWith(note));
            assertTrue(callAndFail("get_state", "'sessionId':'8-1'").endsWith(note));
        }
    }

    @Test
    public void testDebuggerThatHangsDoesNotDelayEveryCall() throws Exception {
        try (FakeEndpoint other = new FakeEndpoint(files, project.getParent().toString())) {
            other.answer("listSessions", arguments -> {
                throw new IllegalStateException("It hangs.");
            });
            call("get_state", "");
            long start = System.nanoTime();
            assertContains(call("list_sessions", ""), " are missing. The debugger did not answer within 1 s.");
            long duration = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertTrue(duration + " ms", duration < 4_000);

            // It is asked at each call, so nothing is missed when it comes back.
            other.answer("listSessions", sessions(session("8-1", RUNNING)));
            assertContains(call("get_state", "'sessionId':'8-1'"), "Session 8-1: ");
        }
    }

    @Test
    public void testDebuggerWithoutSessionsFails() throws Exception {
        endpoint.fail("listSessions", "busy", "Too many requests.");
        assertEquals("Too many requests.\nLet other calls finish, then call the tool again.", callAndFail("get_state", ""));
    }

    @Test
    public void testNoDebugger() throws Exception {
        endpoint.close();
        for (String tool : List.of("get_state", "list_sessions", "launch", "get_output")) {
            assertContains(callAndFail(tool, ""), "No Java debugger is running for this project.");
        }
    }

    private void answerLaunch(String breakpoints, String waitResult) {
        endpoint.answer("launch", "{'sessionId':'7-2','session':{'sessionId':'7-2','kind':'launch','startedBy':'mcp','mine':true,'mainClass':'demo.Main',"
                + "'projectName':'sample','inspectable':true," + RUNNING + "},'breakpoints':[" + breakpoints + "]}");
        endpoint.answer("waitForStop", waitResult);
    }

    @Test
    public void testLaunchStopsAtBreakpoint() throws Exception {
        answerLaunch(breakpoint(3, "'owner':'mcp','mine':true,'requestedLine':6"), "{'outcome':'stopped','stop':" + STOP + ",'stoppedThreads':[" + STOP + "]}");
        String text = call("launch", "'mainClass':'demo.Main','projectName':'sample','args':'a \\\"b c\\\"','vmArgs':'-Xmx1g','cwd':'sub','env':{'A':'1','B':2},"
                + "'build':false,'breakOnUncaught':true,'breakOnCaught':false,'label':'tester',"
                + "'breakpoints':[{'path':'src/Counter.java','line':6,'condition':'a > 1','hitCount':2},{'path':" + quote(source) + ",'line':'8','logMessage':'x'}]");
        assertTrue(text, text.startsWith("Started demo.Main, project \"sample\" as session 7-2.\n"
                + "Breakpoints:\n"
                + "- 3 at " + source + ":7 (set by an agent of this conversation), moved there because line 6 has no code\n"
                + "\n"
                + "Thread 28 \"worker-counter\" stopped at breakpoint 3 (set by an agent of this conversation).\n"
                + "Session 7-2, stopId 5.\n"));
        assertRequest("{'mainClass':'demo.Main','projectName':'sample','args':'a \\\"b c\\\"','vmArgs':'-Xmx1g','cwd':" + quote(project.resolve("sub"))
                + ",'env':{'A':'1','B':'2'},'build':false,'breakpoints':[{'path':" + quote(source) + ",'line':6,'condition':'a > 1','hitCount':2},"
                + "{'path':" + quote(source) + ",'line':8,'logMessage':'x'}],'label':'tester','caught':false,'uncaught':true}", getRequest("launch"));
        assertRequest("{'sessionId':'7-2','afterStopId':0,'timeoutMs':30000}", getRequest("waitForStop"));
    }

    @Test
    public void testLaunchOfShortProgram() throws Exception {
        answerLaunch("", "{'outcome':'ended','stoppedThreads':[],'exitCode':3}");
        endpoint.answer("output", "{'cursor':20,'from':0,'captured':true,'chunks':[{'category':'stdout','text':'one'},{'category':'stderr','text':'two\\r\\n'},"
                + "{'category':'stderr','text':'three\\n'}]}");
        assertEquals("Started demo.Main, project \"sample\" as session 7-2.\n\nThe program has ended with exit code 3.\nout| one\nerr| two\nerr| three",
                call("launch", ""));
        assertRequest("{'breakpoints':[]}", getRequest("launch"));
        // Nothing can stop it, so there is no point in waiting for long.
        assertEquals(2_000, getRequest("waitForStop").get("timeoutMs").getAsInt());
    }

    @Test
    public void testLaunchWaitsOnlyIfSomethingCanStopTheProgram() throws Exception {
        String breakpoint = "'breakpoints':[{'path':'A.java','line':1%s}]";
        assertEquals(30, getWaitOfLaunch(String.format(breakpoint, "")));
        assertEquals(2, getWaitOfLaunch(String.format(breakpoint, ",'logMessage':'x'")));
        assertEquals(30, getWaitOfLaunch("'stopOnEntry':true"));
        assertEquals(2, getWaitOfLaunch("'stopOnEntry':false"));
        assertEquals(30, getWaitOfLaunch("'breakOnUncaught':true"));
        assertEquals(30, getWaitOfLaunch("'breakOnCaught':'true'"));
        assertEquals(7, getWaitOfLaunch("'waitSeconds':7"));
        assertEquals(0, getWaitOfLaunch("'waitSeconds':0,'stopOnEntry':true"));
        assertEquals(100, getWaitOfLaunch("'waitSeconds':1000"));
    }

    private int getWaitOfLaunch(String arguments) throws Exception {
        answerLaunch("", "{'outcome':'timeout','stoppedThreads':[]}");
        assertContains(call("launch", arguments), "The program is still running.");
        List<JsonObject> requests = endpoint.getRequests("waitForStop");
        return requests.get(requests.size() - 1).get("timeoutMs").getAsInt() / 1000;
    }

    @Test
    public void testLaunchUsesNearestWindow() throws Exception {
        answerLaunch("", "{'outcome':'timeout','stoppedThreads':[]}");
        try (FakeEndpoint other = new FakeEndpoint(files, project.getParent().toString())) {
            call("launch", "");
            assertEquals(1, other.getRequests("hello").size());
            assertEquals(0, other.getRequests("launch").size());
        }
    }

    /**
     * If the working folder contains the folders of several windows, only the name of the project can tell which one is meant.
     */
    @Test
    public void testWindowThatHasTheProject() throws Exception {
        endpoint.answer("attach", "{}");
        try (FakeEndpoint other = new FakeEndpoint(files, project.getParent().toString())) {
            for (String tool : List.of("launch", "attach")) {
                String arguments = "'port':5005,'projectName':'b'".substring(tool.equals("launch") ? 12 : 0);
                endpoint.fail(tool, "noSuchProject", "There is no Java project 'b'. The workspace has: a.");
                other.answer(tool, "{'session':{'sessionId':'8-1','mainClass':'b.Main'}}");
                other.answer("waitForStop", "{'outcome':'timeout'}");
                assertContains(call(tool, arguments), "as session 8-1.");
                assertEquals("b", other.waitForRequest(tool).get("projectName").getAsString());

                // This is the right window, so its answer counts.
                other.fail(tool, "buildFailed", "The build found 2 errors.");
                assertContains(callAndFail(tool, arguments), "The build found 2 errors.\nCorrect the errors");
                other.fail(tool, "invalidRequest", "There is no file b/App.java.");
                assertEquals("There is no file b/App.java.\nCorrect the arguments and call the tool again.", callAndFail(tool, arguments));

                other.fail(tool, "noSuchProject", "There is no Java project 'b'. The workspace has none.");
                assertEquals("No VS Code window has this project:\n- " + project + ": There is no Java project 'b'. The workspace has: a.\n- " + project.getParent()
                        + ": There is no Java project 'b'. The workspace has none.\nCorrect projectName or leave it out, then call the tool again.",
                        callAndFail(tool, arguments));
                assertEquals(4, endpoint.getRequests(tool).size());
                assertEquals(4, other.getRequests(tool).size());
            }
        }
    }

    @Test
    public void testOtherWindowsAreMentioned() throws Exception {
        try (FakeEndpoint other = new FakeEndpoint(files, project.getParent().toString())) {
            for (String code : List.of("invalidRequest", "ambiguous")) {
                endpoint.fail("launch", code, "That is not clear.");
                String text = callAndFail("launch", "");
                assertTrue(text, text.startsWith("That is not clear.\n") && text.endsWith("\nOnly the VS Code window with " + project + " was asked. There are others, "
                        + "with " + project.getParent() + ". To use one of them, pass the projectName of a project there."));
            }
            // The other window can't help if this one has the project.
            assertFalse(callAndFail("launch", "'projectName':'a'").contains("window"));
            endpoint.fail("launch", "launchFailed", "It does not start.");
            assertFalse(callAndFail("launch", "").contains("window"));
            assertEquals(0, other.getRequests("launch").size());
        }
    }

    @Test
    public void testLaunchWithWrongArguments() throws Exception {
        assertEquals("The argument 'line' is missing. Line number, starting with 1. The line must have code.",
                callAndFail("launch", "'breakpoints':[{'path':'A.java'}]"));
        assertEquals("There is no argument \"lines\". Use only these: path, line, condition, hitCount, logMessage.",
                callAndFail("launch", "'breakpoints':[{'path':'A.java','line':1,'lines':2}]"));
        assertEquals("'breakpoints' must be a list of objects, not \"A.java:1\".", callAndFail("launch", "'breakpoints':'A.java:1'"));
        assertEquals("'env' must be an object with names and strings, not [1].", callAndFail("launch", "'env':[1]"));
        assertEquals("'line' must be at least 1, not 0.", callAndFail("launch", "'breakpoints':[{'path':'A.java','line':0}]"));
        assertEquals("'stopOnEntry' must be true or false, not 1.", callAndFail("launch", "'stopOnEntry':1"));
        assertEquals(0, endpoint.getRequests("launch").size());
    }

    @Test
    public void testLaunchFails() throws Exception {
        endpoint.fail("launch", "launchFailed", "The program can't start.\nError: Could not find or load main class demo.Main");
        assertEquals("The program can't start.\nError: Could not find or load main class demo.Main\n"
                + "Check mainClass, projectName, args, vmArgs and cwd, then call launch again.", callAndFail("launch", ""));
    }

    @Test
    public void testAttach() throws Exception {
        endpoint.answer("attach", "{'sessionId':'7-2','session':{'sessionId':'7-2','kind':'attach','hostName':'server','port':5005,'startedBy':'mcp','mine':true,"
                + "'inspectable':true," + RUNNING + "},'breakpoints':[" + breakpoint(4, "'owner':'mcp','mine':true,'state':'pending'") + "]}");
        assertEquals("Attached to the program at server:5005 as session 7-2. The program goes on running.\n"
                + "Breakpoints:\n- 4 at " + source + ":7 (set by an agent of this conversation), waiting until the program loads the class",
                call("attach", "'host':'server','port':5005,'projectName':'sample','breakpoints':[{'path':'src/Counter.java','line':7}],'label':'tester'"));
        assertRequest("{'hostName':'server','port':5005,'projectName':'sample','breakpoints':[{'path':" + quote(source) + ",'line':7}],'label':'tester'}",
                getRequest("attach"));
        assertContains(callAndFail("attach", ""), "The argument 'port' is missing.");
    }

    @Test
    public void testEndSession() throws Exception {
        endpoint.answer("endSession", "{'ended':true,'how':'terminated'}");
        assertEquals("Session 7-1 has ended. The program was terminated.", call("end_session", "'sessionId':'7-1'"));
        assertRequest("{'sessionId':'7-1'}", getRequest("endSession"));
        endpoint.answer("endSession", "{'ended':true,'how':'detached'}");
        assertEquals("Session 7-1 has ended. The program goes on running.", call("end_session", "'sessionId':'7-1'"));
        assertContains(callAndFail("end_session", ""), "The argument 'sessionId' is missing.");
        endpoint.fail("endSession", "notAllowed", "Only a session that you started yourself can be ended.");
        assertContains(callAndFail("end_session", "'sessionId':'7-1'"), "Only a session that you started yourself can be ended.\n");
    }

    @Test
    public void testOutput() throws Exception {
        assertEquals("out| ok\n(To see what comes after this, pass cursor=3.)", call("get_output", ""));
        assertRequest("{'sessionId':'7-1','maxChars':9000}", getRequest("output"));
        endpoint.answer("output", "{'cursor':700,'from':600,'captured':true,'chunks':[{'category':'console','text':'a\\tb\\u001b[31m'}]}");
        assertEquals("This is the end of the output. 600 characters came before it: get_output with cursor=0 starts at the beginning.\n"
                + "log| a\tb\\u001b[31m\n(To see what comes after this, pass cursor=700.)", call("get_output", "'maxChars':100"));
        assertEquals("log| a\tb\\u001b[31m\n(To see what comes after this, pass cursor=700.)", call("get_output", "'cursor':600"));
        assertRequest("{'sessionId':'7-1','cursor':600,'maxChars':9000}", endpoint.getRequests("output").get(2));
    }

    @Test
    public void testSpecialOutput() throws Exception {
        endpoint.answer("output", "{'cursor':0,'from':0,'captured':true,'chunks':[]}");
        assertEquals("Nothing was printed.\n(To see what comes after this, pass cursor=0.)", call("get_output", ""));
        assertEquals("Nothing was printed since then.\n(To see what comes after this, pass cursor=0.)", call("get_output", "'cursor':0"));
        endpoint.answer("output", "{'cursor':300000,'from':40000,'lostChars':40000,'captured':true,'chunks':[{'category':'stdout','text':'x'}]}");
        assertContains(call("get_output", "'cursor':0"), "40000 characters after the cursor are lost, because only the latest output is kept.\nout| x");
        endpoint.answer("output", "{'cursor':1,'from':0,'captured':false,'chunks':[{'category':'console','text':'x'}]}");
        String text = call("get_output", "");
        assertContains(text, "What the program prints can't be read here");
        assertContains(text, "log| x");
    }

    /**
     * A program can print what looks like a message of this server.
     */
    @Test
    public void testEachLineOfOutputIsMarked() throws Exception {
        endpoint.answer("output", "{'cursor':90,'from':0,'captured':true,'chunks':[{'category':'stdout','text':'one\\r'},{'category':'stdout','text':'\\n\\ntw'},"
                + "{'category':'stdout','text':'o'},{'category':'stderr','text':'(To see what comes after this, pass cursor=1.)\\n'},"
                + "{'category':'important','text':'\\n'},{'category':'stdout','text':'\\rthree\\n\\n'}]}");
        assertEquals("out| one\nout| \nout| two\nerr| (To see what comes after this, pass cursor=1.)\nlog| \nout| \\rthree\n"
                + "(To see what comes after this, pass cursor=90.)", call("get_output", ""));
    }

    /**
     * The debugger counts characters, but a result has a limit in bytes.
     */
    @Test
    public void testOutputWithLongCharacters() throws Exception {
        String line = "\u4e2d".repeat(99) + "\\n";
        endpoint.answer("output", arguments -> {
            int count = arguments.get("maxChars").getAsInt();
            return "{'cursor':" + count + ",'from':0,'captured':true,'chunks':[{'category':'stdout','text':'" + line.repeat(count / 100) + "'}]}";
        });
        String text = call("get_output", "'cursor':0");
        assertTrue(Text.countBytes(text) + " bytes", Text.countBytes(text) > 8_000 && Text.countBytes(text) < Text.MAX_BYTES);
        List<JsonObject> requests = endpoint.getRequests("output");
        int lastCount = requests.get(requests.size() - 1).get("maxChars").getAsInt();
        assertTrue(text, text.endsWith("\u4e2d\n(To see what comes after this, pass cursor=" + lastCount + ".)"));
        assertFalse(text.contains("cut"));
    }
}
