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

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;
import java.util.function.IntFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.junit.Test;

/**
 * Tests that no result is too long for a client, no matter what the debugged program contains, and that everything that the next call needs is still
 * in it: ids, states and line numbers.
 */
public class LimitsTest extends ToolTestBase {
    /** One of these takes six bytes, three bytes or one byte when it is shown. */
    private static final List<String> CHARACTERS = List.of("\u0001", "\u4e2d", "n");
    /** The number of items in each list. */
    private static final int COUNT = 40;

    // Regular expressions for the lines of the results.
    private static final String AGENT = "set by agent \".+\"";
    private static final String SETTINGS = "\\(" + AGENT + ", condition: .+, stops once at hit number 7, only prints: .+\\)";
    private static final String BREAKPOINT = "\\d+ at .+:50 " + SETTINGS + ", moved there because line 49 has no code";
    private static final String AT_BREAKPOINT = "stopped at breakpoint 3 \\(" + AGENT + "\\) and breakpoint 4 \\(" + AGENT + "\\), stopId \\d, .+ at .+:50\\. wrong.+";
    private static final String VARIABLE = ".+: .+ = .+  \\[handle 28\\.5\\.1\\.\\d+\\]";
    private static final String OUTPUT = "out\\| [\\\\u01\u4e2dn]+";
    private static final String[] REPORT = {"Session 7-1, stopId 5\\.", ".+ at .+:50", "Called by frame 1: .+ at .+:50", "", "[> ] \\d+ \\| .+", "> 50 \\| .+",
        "Variables of frame 0:", "\\.\\.\\. \\d+ more: get_variables with threadId=28, start=\\d+", "Other stopped threads:", "- \\d+ \".+\": " + AT_BREAKPOINT,
        "- and \\d+ more, see list_threads"};
    private static final String[] BREAKPOINT_REPORT = concat(REPORT, "Thread 28 \".+\" stopped at breakpoint 3 " + SETTINGS + " and breakpoint 4 " + SETTINGS
            + "\\.", "wrong.+", "Until the condition is corrected, .+");
    private static final String[] EXCEPTION_REPORT = concat(REPORT, "Thread 28 \".+\" stopped at an exception\\.", ".+ \\(the program does not catch it\\)");

    /** All stopped threads, as JSON. */
    private String stops;

    private static String[] concat(String[] lines, String... more) {
        return Stream.concat(Arrays.stream(lines), Arrays.stream(more)).toArray(String[]::new);
    }

    private static void checkSize(String text) {
        assertTrue(Text.countBytes(text) + " bytes: " + text, Text.countBytes(text) <= Text.MAX_BYTES);
        assertFalse(text, text.contains(HelpersTest.CUT_NOTE));
    }

    /**
     * Checks that each line of a text matches one of the regular expressions, and that there is a line for each of them.
     */
    private static void checkLines(String text, String... patterns) {
        for (String line : text.split("\n")) {
            assertTrue("Not expected: " + line + "\nin " + text, Arrays.stream(patterns).anyMatch(line::matches));
        }
        for (String pattern : patterns) {
            assertTrue("No line like " + pattern + "\nin " + text, Arrays.stream(text.split("\n")).anyMatch(line -> line.matches(pattern)));
        }
    }

    private static void check(String text, String... patterns) {
        checkSize(text);
        checkLines(text, patterns);
    }

    /**
     * Calls a tool that shows a part of a list, and then makes the calls that the results suggest, until it has seen the whole list.
     *
     * @param id a regular expression for the start of a line, up to the number that is different for each item
     */
    private void checkPages(String tool, String arguments, String id, String... patterns) throws Exception {
        StringBuilder text = new StringBuilder();
        String next = arguments;
        while (next != null) {
            String page = call(tool, next);
            checkSize(page);
            text.append(page).append('\n');
            Matcher more = Pattern.compile("\\.\\.\\. \\d+ more: " + tool + " with (.+)").matcher(page);
            next = more.find() ? more.group(1).replaceAll("(\\w+)=([^,]+)", "'$1':'$2'") : null;
        }
        checkLines(text.toString(), concat(patterns, "\\.\\.\\. \\d+ more: " + tool + " with .+"));
        List<Integer> ids = Pattern.compile("(?m)^" + id + "(\\d+)").matcher(text).results().map(match -> Integer.valueOf(match.group(1))).sorted()
                .collect(Collectors.toList());
        assertEquals(IntStream.range(0, COUNT).boxed().collect(Collectors.toList()), ids);
    }

    private static String list(int start, int count, IntFunction<String> item) {
        return "[" + IntStream.range(start, Math.min(COUNT, start + count)).mapToObj(item).collect(Collectors.joining(",")) + "]";
    }

    private static String list(IntFunction<String> item) {
        return list(0, COUNT, item);
    }

    /**
     * Makes everything long that the program, the user or an agent can choose.
     *
     * @param reason why the first of the stopped threads has stopped. The others are at a breakpoint with a wrong condition.
     */
    private void makeAllLong(String character, String reason) throws Exception {
        String text = quote(character.repeat(1_000));
        String longText = quote(character.repeat(7_000));
        String wrong = quote("wrong" + character.repeat(1_000));
        Files.write(source, (character.repeat(1_000) + "\n").repeat(100).getBytes(StandardCharsets.UTF_8));

        String stop = "{'stopId':5,'threadId':28,'threadName':" + text + ",'reason':'" + reason + "','causedBy':'mcp','label':" + text
                + (reason.equals("exception") ? "" : ",'hitBreakpointIds':[3,4],'text':" + wrong) + "}";
        IntFunction<String> otherStop = id -> "{'stopId':4,'threadId':" + (id + 100) + ",'threadName':" + text + ",'reason':'breakpoint','causedBy':'mcp','label':"
                + text + ",'hitBreakpointIds':[3,4],'text':" + wrong + "}";
        stops = "[" + stop + "," + list(otherStop).substring(1);
        String program = "'sessionId':'7-1','kind':'launch','startedBy':'user','mainClass':" + text + ",'projectName':" + text + ",'inspectable':true";
        endpoint.answer("listSessions", sessions("{" + program + ",'state':'stopped','stoppedThreads':" + stops + "}"));
        endpoint.answer("waitForStop", "{'outcome':'stopped','stop':" + stop + ",'stoppedThreads':" + stops + "}");

        IntFunction<String> breakpoint = id -> "{'id':" + id + ",'path':" + text + ",'line':50,'requestedLine':49,'state':'pending','owner':'mcp','label':" + text
                + ",'condition':" + text + ",'hitCount':7,'logMessage':" + text + "}";
        endpoint.answer("listBreakpoints", "{'breakpoints':" + list(breakpoint) + ",'removedByUser':" + list(id -> breakpoint.apply(id + 100)) + "}");
        IntFunction<String> newBreakpoint = id -> breakpoint.apply(id).replace("'state'", "'hint':" + text + ",'state'");
        endpoint.answer("setBreakpoint", "{'breakpoint':" + newBreakpoint.apply(3) + "}");
        endpoint.answer("launch", "{'session':{" + program + "},'breakpoints':" + list(newBreakpoint) + "}");

        // The method at the top belongs to a library, so the report also has the one that called it.
        endpoint.answer("stackTrace", arguments -> "{'stopId':5,'threadName':" + text + ",'totalFrames':" + COUNT + ",'frames':"
                + list(arguments.has("startFrame") ? arguments.get("startFrame").getAsInt() : 0, arguments.get("levels").getAsInt(), index -> "{'index':" + index
                        + ",'name':" + text + ",'line':50,'source':{'name':" + text + (index == 0 ? "" : ",'path':" + quote(source)) + "}}") + "}");
        IntFunction<String> variable = index -> "{'name':" + text + ",'type':" + text + ",'value':" + longText + ",'handle':'28.5.1." + index + "'}";
        endpoint.answer("variables", arguments -> {
            int start = arguments.has("start") ? arguments.get("start").getAsInt() : 0;
            return "{'stopId':5,'start':" + start + ",'total':" + COUNT + ",'variables':" + list(start, arguments.get("count").getAsInt(), variable) + "}";
        });
        endpoint.answer("evaluate", "{'stopId':5,'value':" + variable.apply(1) + "}");
        endpoint.answer("setVariable", "{'value':" + variable.apply(1) + "}");
        endpoint.answer("exceptionInfo", "{'exceptionId':" + text + ",'description':" + longText + ",'uncaught':true}");
        endpoint.answer("threads", "{'threads':" + list(id -> "{'threadId':" + id + ",'name':" + text + ",'claim':{'label':" + text + ",'expiresInSeconds':600},"
                + new String[] {"'state':'running'", "'state':'evaluating'", "'state':'stopped','stop':" + stop,
                    "'state':'stopped','stop':" + otherStop.apply(id - 100)}[id % 4] + "}") + "}");
        endpoint.answer("output", arguments -> "{'cursor':9,'from':7,'captured':true,'chunks':[{'category':'stdout','text':"
                + quote(character.repeat(arguments.get("maxChars").getAsInt())) + "}]}");
    }

    @Test
    public void testLongNamesAndValues() throws Exception {
        for (String character : CHARACTERS) {
            String expression = quote(character.repeat(1_000));
            makeAllLong(character, "exception");
            String session = "Session 7-1: .+, project \".+\", started by the user, stopped threads: 41";
            check(call("get_state", ""), concat(EXCEPTION_REPORT, session, VARIABLE));
            check(call("get_exception_info", "'threadId':28"), ".+ \\(the program does not catch it\\)");

            makeAllLong(character, "breakpoint");
            check(call("get_state", ""), concat(BREAKPOINT_REPORT, session, VARIABLE));
            check(call("wait_for_stop", ""), concat(BREAKPOINT_REPORT, VARIABLE));
            // Behind the breakpoints, there is not always room for a variable.
            check(call("launch", ""), concat(BREAKPOINT_REPORT, "Started .+, project \".+\" as session 7-1\\.", "Breakpoints:", "- " + BREAKPOINT + "\\. .+",
                    "- and \\d+ more, see list_breakpoints", "(" + VARIABLE + ")?"));
            check(call("list_sessions", ""), "Debug sessions:", session.replace("Session ", "- "));
            check(call("evaluate", "'threadId':28,'expression':" + expression), VARIABLE, "The middle of the value is missing\\. .+");
            check(call("set_variable", "'threadId':28,'name':" + expression + ",'value':'1'"), "The variable is changed: " + VARIABLE);
            check(call("set_breakpoint", "'path':'A.java','line':1"), "The breakpoint is set: " + BREAKPOINT + "\\. .+");
            check(call("get_output", ""), "This is the end of the output\\. .+", OUTPUT, "\\(To see what comes after this, pass cursor=9\\.\\)");

            checkPages("list_threads", "", "- ", "Session 7-1 has 40 threads\\.", "- \\d+ \".+\", claimed by agent \".+\" for 600 s more: running",
                    "- \\d+ \".+\", claimed by agent \".+\" for 600 s more: evaluating an expression, .+",
                    "- \\d+ \".+\", claimed by agent \".+\" for 600 s more: stopped together with thread 28, stopId 5",
                    "- \\d+ \".+\", claimed by agent \".+\" for 600 s more: " + AT_BREAKPOINT);
            checkPages("get_stack", "'threadId':28", "", "Stack of thread 28 \".+\", stopId 5, 40 frames:", "\\d+ .+ at .+:50");
            checkPages("get_variables", "'threadId':28", ".+  \\[handle 28\\.5\\.1\\.", "Variables of threadId=28, frame=0:", VARIABLE);
            checkPages("list_breakpoints", "", "- (?!1\\d\\d )", "Breakpoints:", "- " + BREAKPOINT + ", waiting until the program loads the class",
                    "Exceptions at which threads stop: none", "These breakpoints of yours are gone\\. .+", "- 1\\d\\d at .+:50 " + SETTINGS, "- and \\d+ more");

            endpoint.answer("waitForStop", "{'outcome':'timeout','stoppedThreads':" + stops + "}");
            check(call("wait_for_stop", "'claimId':'c1'"), "There was no new stop within 30 s\\. The program is still running\\.",
                    "The newer stops below are in threads that an agent has claimed\\. .+", "Stopped threads:", "- \\d+ \".+\": " + AT_BREAKPOINT,
                    "- and \\d+ more, see list_threads", "Next: wait_for_stop with afterStopId=0, claimId=c1 .+");
            endpoint.answer("waitForStop", "{'outcome':'ended','exitCode':1}");
            check(call("wait_for_stop", ""), "The program has ended with exit code 1\\.", "This is the end of the output\\. .+", OUTPUT);
        }
    }

    /**
     * What to do about a failure must be there, no matter how much the debugger says about it.
     */
    @Test
    public void testLongFailures() throws Exception {
        String thread = "'threadId':28";
        String[][] calls = {{"launch", "launch", ""}, {"attach", "attach", "'port':1"}, {"end_session", "endSession", "'sessionId':'7-1'"},
            {"wait_for_stop", "waitForStop", ""}, {"get_output", "output", ""}, {"get_exception_info", "exceptionInfo", thread}, {"list_threads", "threads", ""},
            {"get_stack", "stackTrace", thread}, {"get_variables", "variables", thread}, {"evaluate", "evaluate", thread + ",'expression':'a'"},
            {"set_variable", "setVariable", thread + ",'name':'a','value':'1'"}, {"set_breakpoint", "setBreakpoint", "'path':'A.java','line':1"},
            {"remove_breakpoint", "removeBreakpoint", "'breakpointId':1"}, {"list_breakpoints", "listBreakpoints", ""},
            {"set_exception_breakpoints", "setExceptionFilters", "'caught':true,'uncaught':true"}, {"continue", "continue", thread}, {"step", "step", thread},
            {"pause", "pause", thread}, {"claim_thread", "claimThread", thread}, {"release_thread", "releaseThread", "'claimId':'a'"},
            {"get_state", "listSessions", ""}};
        for (String[] call : calls) {
            // Some tools have an advice of their own for one of these.
            for (String code : List.of("invalidRequest", "evaluationFailed", "timeout", "notAllowed", "claimed")) {
                endpoint.fail(call[1], code, "x");
                String advice = callAndFail(call[0], call[2]).substring(1);
                assertTrue(advice, advice.matches("\n.{20,}"));
                DebugToolsTest.checkToolNames(advice);
                for (String character : CHARACTERS) {
                    endpoint.fail(call[1], code, character.repeat(4_000));
                    String text = callAndFail(call[0], call[2]);
                    checkSize(text);
                    assertTrue(text, text.endsWith(advice));
                }
            }
        }
    }

    @Test
    public void testLongListOfCandidates() throws Exception {
        for (String character : CHARACTERS) {
            String text = quote(character.repeat(2_000));
            endpoint.answer("launch", arguments -> {
                throw new FakeEndpoint.Failure("ambiguous", character.repeat(10_000), "{'candidates':" + list(id -> "{'mainClass':" + text + ",'projectName':" + text
                        + "}") + "}");
            });
            check(callAndFail("launch", ""), ".+ \\(\\d+ characters cut\\) .+", "- mainClass: .+, projectName: .+", "- and \\d+ more", "Call launch again with .+");
        }
    }

    @Test
    public void testLongArguments() throws Exception {
        for (String character : CHARACTERS) {
            String text = quote(character.repeat(10_000));
            check(callAndFail("continue", "'threadId':" + text), "'threadId' must be a whole number, not .+\\.");
            check(callAndFail("continue", text + ":1"), "There is no argument \".+\"\\. Use only these: .*threadId.*\\.");
            check(callAndFail("launch", "'breakpoints':" + text), "'breakpoints' must be a list of objects, not .+\\.");
            check(callAndFail("get_state", "'sessionId':" + text), "There is no debug session \".+\"\\. These sessions are known:", "- 7-1: .+");
        }
        check(callAndFail("set_breakpoint", "'path':" + quote("\u0000".repeat(10_000)) + ",'line':1"), "\".+\" is not a valid path\\. .+ relative to .+");
    }

    @Test
    public void testManySessions() throws Exception {
        for (String character : CHARACTERS) {
            String text = quote(character.repeat(2_000));
            endpoint.answer("listSessions", "{'sessions':" + list(id -> "{'sessionId':'7-" + id + "','kind':'attach','hostName':" + text + ",'port':5005,'projectName':"
                    + text + ",'startedBy':'user','inspectable':true,'state':'running'}") + "}");
            String[] sessions = {"- 7-\\d+: the program at .+:5005, project \".+\", started by the user, running", "- and \\d+ more"};
            check(call("list_sessions", ""), concat(sessions, "Debug sessions:"));
            check(callAndFail("get_state", ""), concat(sessions, "There are several debug sessions\\. Pass the sessionId of the one you mean:"));
        }
    }
}
