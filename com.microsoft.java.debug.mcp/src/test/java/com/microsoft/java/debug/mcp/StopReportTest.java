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

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import org.junit.Test;

/**
 * Tests the reports about stopped threads. The tool that shows them is "get_state".
 */
public class StopReportTest extends ToolTestBase {
    private void setStops(String... stops) {
        endpoint.answer("listSessions", sessions(session("7-1", "'state':'stopped','stoppedThreads':[" + String.join(",", stops) + "]")));
    }

    private static String stop(String reason, String details) {
        return "{'stopId':5,'threadId':28,'threadName':'worker-counter','reason':'" + reason + "'," + details + "}";
    }

    private String getReport() throws Exception {
        String text = call("get_state", "");
        return text.substring(text.indexOf('\n') + 1);
    }

    private String getHeadline() throws Exception {
        return getReport().split("\n")[0];
    }

    @Test
    public void testWholeReport() throws Exception {
        setStops(OTHER_STOP, STOP);
        assertEquals("Thread 28 \"worker-counter\" stopped at breakpoint 3 (set by an agent of this conversation).\n"
                + "Session 7-1, stopId 5.\n"
                + "Counter.run() at " + source + ":7\n"
                + "\n"
                + "   4 | \tint count;\n"
                + "   5 | \n"
                + "   6 | \tvoid run() {\n"
                + ">  7 | \t\tint next = count + 1;\n"
                + "   8 | \t\tcount = next;\n"
                + "   9 | \t}\n"
                + "  10 | }\n"
                + "\n"
                + "Variables of frame 0:\n"
                + "this: Counter = Counter@33  [handle 28.5.1.0]\n"
                + "next: int = 12\n"
                + "\n"
                + "Other stopped threads:\n"
                + "- 29 \"worker-mailer\": stopped after a step by the user, stopId 4, Counter.run() at " + source + ":7", getReport());
    }

    @Test
    public void testReasons() throws Exception {
        setStops(stop("step", "'causedBy':'mcp','label':'tester'"));
        assertEquals("Thread 28 \"worker-counter\" stopped after a step by agent \"tester\".", getHeadline());
        setStops(stop("step", "'causedBy':'mcp'"));
        assertEquals("Thread 28 \"worker-counter\" stopped after a step.", getHeadline());
        setStops(stop("pause", "'causedBy':'user'"));
        assertEquals("Thread 28 \"worker-counter\" stopped because it was paused by the user.", getHeadline());
        setStops(stop("entry", "'causedBy':'mcp'"));
        assertEquals("Thread 28 \"worker-counter\" stopped at the start of the program.", getHeadline());
        setStops(stop("function breakpoint", "'causedBy':'user'"));
        assertEquals("Thread 28 \"worker-counter\" stopped at a function breakpoint set by the user.", getHeadline());
        setStops("{'stopId':5,'threadId':28,'reason':'step','causedBy':'mcp'}");
        assertEquals("Thread 28 stopped after a step.", getHeadline());
    }

    @Test
    public void testBreakpointsOfOthers() throws Exception {
        setStops(stop("breakpoint", "'causedBy':'user','hitBreakpointIds':[3,4,5,6]"));
        endpoint.answer("listBreakpoints", "{'breakpoints':[" + String.join(",", breakpoint(3, "'owner':'user','condition':'a > 1'"),
                breakpoint(4, "'owner':'mcp','mine':true,'label':'tester','hitCount':9"), breakpoint(5, "'owner':'mcp','mine':false")) + "]}");
        assertEquals("Thread 28 \"worker-counter\" stopped at breakpoint 3 (set by the user, condition: a > 1) and breakpoint 4 (set by agent \"tester\", "
                + "stops once at hit number 9) and breakpoint 5 (set by another agent) and breakpoint 6.", getHeadline());
    }

    @Test
    public void testOtherThreadsAtBreakpoints() throws Exception {
        setStops(STOP, OTHER_STOP.replace("'step'", "'breakpoint'").replace("[]", "[4,5]"));
        endpoint.answer("listBreakpoints", "{'breakpoints':[" + String.join(",", breakpoint(3, "'owner':'mcp','mine':true,'condition':'a > 1'"),
                breakpoint(4, "'owner':'user','condition':'b > 1'"), breakpoint(5, "'owner':'mcp','mine':true,'label':'tester','hitCount':9")) + "]}");
        String report = getReport();
        assertContains(report, "Thread 28 \"worker-counter\" stopped at breakpoint 3 (set by an agent of this conversation, condition: a > 1).\n");
        // There is a line for each of them, so it has only what is needed to continue it.
        assertContains(report, "\nOther stopped threads:\n- 29 \"worker-mailer\": stopped at breakpoint 4 (set by the user) and breakpoint 5 (set by agent "
                + "\"tester\"), stopId 4, Counter.run() at " + source + ":7");
    }

    @Test
    public void testWrongCondition() throws Exception {
        String wrong = stop("breakpoint", "'causedBy':'mcp','hitBreakpointIds':[3],'text':'Breakpoint condition \\'a >\\' error: Syntax\nerror'");
        endpoint.answer("listBreakpoints", "{'breakpoints':[" + breakpoint(3, "'owner':'mcp','mine':true,'condition':'a >'") + "]}");
        setStops(wrong);
        assertContains(getReport(), "Thread 28 \"worker-counter\" stopped at breakpoint 3 (set by an agent of this conversation, condition: a >).\n"
                + "Breakpoint condition 'a >' error: Syntax\\nerror\n"
                + "Until the condition is corrected, threads stop here every time. Evaluate it in this thread to see what is wrong with it. If the breakpoint is "
                + "yours, call set_breakpoint again for this line.\n"
                + "Session 7-1, stopId 5.\n");
        setStops(wrong, OTHER_STOP.replace("'stopId':4", "'stopId':6"));
        assertContains(getReport(), "\n- 28 \"worker-counter\": stopped at breakpoint 3 (set by an agent of this conversation), stopId 5, Counter.run() at " + source
                + ":7. Breakpoint condition 'a >' error: Syntax\\nerror");
    }

    @Test
    public void testException() throws Exception {
        setStops(stop("exception", "'causedBy':'mcp'"));
        endpoint.answer("exceptionInfo", "{'exceptionId':'java.lang.IllegalStateException','description':'java.lang.IllegalStateException: a\\nb',"
                + "'uncaught':true}");
        assertContains(getReport(), "Thread 28 \"worker-counter\" stopped at an exception.\n"
                + "java.lang.IllegalStateException: a\\nb (the program does not catch it)\nSession 7-1");
        endpoint.answer("exceptionInfo", "{'exceptionId':'demo.MyException','description':'my text','uncaught':false}");
        assertContains(getReport(), "\ndemo.MyException: my text (the program catches it)\n");
        endpoint.fail("exceptionInfo", "threadBusy", "An evaluation runs.");
        assertContains(getReport(), "\nThe exception can't be shown: An evaluation runs.\nSession 7-1");
    }

    @Test
    public void testAllThreadsStopped() throws Exception {
        setStops(stop("breakpoint", "'causedBy':'user','allThreadsStopped':true"));
        assertContains(getReport(), "Session 7-1, stopId 5. All threads are stopped.\n");
    }

    @Test
    public void testFirstLineOfFile() throws Exception {
        Files.write(source, "class A { int a = 1; }\n\u0007\u4e2d".getBytes(StandardCharsets.UTF_8));
        endpoint.answer("stackTrace", "{'totalFrames':1,'frames':[" + frame(0, "A.<init>()", 1) + "]}");
        assertContains(getReport(), "A.<init>() at " + source + ":1\n\n> 1 | class A { int a = 1; }\n  2 | \\u0007\u4e2d\n\nVariables");
    }

    @Test
    public void testWithoutSourceFile() throws Exception {
        for (int line : new int[] {0, 11}) {
            // The line is not known, or the file has been changed.
            endpoint.answer("stackTrace", "{'totalFrames':1,'frames':[" + frame(0, "A.a()", line) + "]}");
            assertContains(getReport(), "A.a() at " + source + (line == 0 ? "" : ":11") + "\n\nVariables");
        }
        Files.delete(source);
        endpoint.answer("stackTrace", "{'totalFrames':1,'frames':[" + frame(0, "A.a()", 3) + "]}");
        assertContains(getReport(), "A.a() at " + source + ":3\n\nVariables");
        endpoint.answer("stackTrace", "{'totalFrames':1,'frames':[{'index':0,'name':'A.a()','line':3}]}");
        assertContains(getReport(), "A.a() at unknown source:3\n\nVariables");
        endpoint.answer("stackTrace", "{'totalFrames':0,'frames':[]}");
        assertContains(getReport(), "stopId 5.\n\nVariables");
    }

    @Test
    public void testLibraryMethodShowsItsCaller() throws Exception {
        String sleep = "{'index':0,'name':'Thread.sleep(long)','line':0,'source':{'name':'Thread.java','path':'jdt://contents/java.base/Thread.class'}}";
        endpoint.answer("stackTrace", arguments -> "{'totalFrames':3,'frames':[" + sleep
                + (arguments.get("levels").getAsInt() == 1 ? "" : "," + frame(1, "Counter.run()", 8) + "," + frame(2, "Counter.start()", 3)) + "]}");
        assertContains(getReport(), "Thread.sleep(long) at Thread.java\nCalled by frame 1: Counter.run() at " + source + ":8\n\n");
        assertContains(getReport(), "\n>  8 | \t\tcount = next;\n");
    }

    @Test
    public void testNoVariables() throws Exception {
        endpoint.answer("variables", "{'stopId':5,'start':0,'total':0,'variables':[]}");
        assertContains(getReport(), "\nFrame 0 has no variables.");
    }

    @Test
    public void testMoreVariables() throws Exception {
        endpoint.answer("variables", "{'stopId':5,'start':0,'total':42,'variables':[{'name':'a','type':'int','value':'1'},{'name':'b','value':'2'}]}");
        assertContains(getReport(), "\nVariables of frame 0:\na: int = 1\nb = 2\n... 40 more: get_variables with threadId=28, start=2");
        assertRequest("{'sessionId':'7-1','threadId':28,'count':20}", endpoint.getRequests("variables").get(0));
    }

    @Test
    public void testThreadContinuedInTheMeantime() throws Exception {
        endpoint.fail("stackTrace", "threadRunning", "Thread 28 is running.");
        String report = getReport();
        assertContains(report, "Session 7-1, stopId 5.\nThe rest can't be shown: Thread 28 is running.");
        assertFalse(report, report.contains("Variables"));
        endpoint.answer("stackTrace", "{'totalFrames':1,'frames':[" + frame(0, "A.a()", 1) + "]}");
        endpoint.fail("variables", "threadRunning", "Thread 28 is running.");
        assertContains(getReport(), "\nThe rest can't be shown: Thread 28 is running.");
        endpoint.fail("listBreakpoints", "busy", "Busy.");
        assertEquals("Thread 28 \"worker-counter\" stopped at breakpoint 3.", getHeadline());
    }

    @Test
    public void testManyOtherThreads() throws Exception {
        String[] stops = new String[31];
        for (int i = 0; i < stops.length; i++) {
            stops[i] = String.format("{'stopId':%d,'threadId':%d,'threadName':'pool-%d','reason':'step','causedBy':'mcp'}", i + 1, i + 100, i);
        }
        setStops(stops);
        String report = getReport();
        assertContains(report, "Thread 130 \"pool-30\" stopped after a step.\n");
        assertContains(report, "\nOther stopped threads:\n- 100 \"pool-0\": stopped after a step, stopId 1, Counter.run() at ");
        assertContains(report, "\n- 109 \"pool-9\": ");
        assertContains(report, "\n- and 20 more, see list_threads");
        assertFalse(report, report.contains("pool-10"));
    }
}
