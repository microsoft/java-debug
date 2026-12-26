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
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.junit.Test;

public class BreakpointToolsTest extends ToolTestBase {
    @Test
    public void testSetBreakpoint() throws Exception {
        endpoint.answer("setBreakpoint", "{'alreadySet':false,'breakpoint':" + breakpoint(3, "'owner':'mcp','mine':true,'label':'tester','condition':'a > 1',"
                + "'hitCount':2") + "}");
        assertEquals("The breakpoint is set: 3 at " + source + ":7 (set by agent \"tester\", condition: a > 1, stops once at hit number 2)",
                call("set_breakpoint", "'path':'src/../src/Counter.java','line':7,'condition':'a > 1','hitCount':2,'label':'tester'"));
        assertRequest("{'sessionId':'7-1','path':" + quote(source) + ",'line':7,'condition':'a > 1','hitCount':2,'label':'tester'}", getRequest("setBreakpoint"));
    }

    @Test
    public void testSetBreakpointThatIsThere() throws Exception {
        endpoint.answer("setBreakpoint", "{'alreadySet':true,'breakpoint':" + breakpoint(3, "'owner':'user','mine':false") + "}");
        assertEquals("There was such a breakpoint already: 3 at " + source + ":7 (set by the user)", call("set_breakpoint", "'path':'src/Counter.java','line':7"));
        endpoint.answer("setBreakpoint", "{'alreadySet':true,'breakpoint':" + breakpoint(3, "'owner':'mcp','mine':true,'label':'tester'") + "}");
        String text = "There was such a breakpoint already: 3 at " + source + ":7 (set by agent \"tester\")";
        assertEquals(text, call("set_breakpoint", "'path':'src/Counter.java','line':7,'label':'tester'"));
        for (String arguments : new String[] {"", ",'label':'other'"}) {
            assertEquals(text + "\nYou share it with that agent now. Remove it when you are done. It stays as long as the other one needs it.",
                    call("set_breakpoint", "'path':'src/Counter.java','line':7" + arguments));
        }
    }

    /**
     * Such a breakpoint would never stop the program again.
     */
    @Test
    public void testSetHitCountAgain() throws Exception {
        endpoint.answer("setBreakpoint", "{'alreadySet':true,'breakpoint':" + breakpoint(3, "'owner':'mcp','mine':true,'hitCount':2") + "}");
        assertEquals("There was such a breakpoint already: 3 at " + source + ":7 (set by an agent of this conversation, stops once at hit number 2)\nIt goes on "
                + "counting from when it was set first. To start again, remove it and then set it again.",
                call("set_breakpoint", "'path':'src/Counter.java','line':7,'hitCount':2"));
    }

    @Test
    public void testSetBreakpointThatMayNeverBeReached() throws Exception {
        endpoint.answer("setBreakpoint", "{'alreadySet':false,'breakpoint':" + breakpoint(3, "'owner':'mcp','mine':true,'requestedLine':5,'state':'pending'") + "}");
        assertEquals("The breakpoint is set: 3 at " + source + ":7 (set by an agent of this conversation), moved there because line 5 has no code, "
                + "waiting until the program loads the class",
                call("set_breakpoint", "'path':'src/Counter.java','line':5"));
        endpoint.answer("setBreakpoint", "{'alreadySet':false,'breakpoint':" + breakpoint(3, "'owner':'mcp','mine':true,'state':'pending',"
                + "'hint':'The line declares a method. Better choose the first statement.'") + "}");
        assertEquals("The breakpoint is set: 3 at " + source + ":7 (set by an agent of this conversation). The line declares a method. Better choose "
                + "the first statement.",
                call("set_breakpoint", "'path':'src/Counter.java','line':7"));
    }

    @Test
    public void testPathsStayWhatTheyAre() throws Exception {
        endpoint.answer("setBreakpoint", "{'alreadySet':false,'breakpoint':" + breakpoint(3, "'owner':'mcp','mine':true") + "}");
        call("set_breakpoint", "'path':'jdt://contents/java.base/Thread.class?=a','line':7");
        assertEquals("jdt://contents/java.base/Thread.class?=a", endpoint.getRequests("setBreakpoint").get(0).get("path").getAsString());
        call("set_breakpoint", "'path':" + quote(source) + ",'line':7");
        assertEquals(source.toString(), endpoint.getRequests("setBreakpoint").get(1).get("path").getAsString());
        assertContains(callAndFail("set_breakpoint", "'path':'a\\u0000b','line':7"), "\"a\\u0000b\" is not a valid path. Pass the path of a file, either complete or "
                + "relative to " + project);
    }

    @Test
    public void testSetBreakpointFails() throws Exception {
        endpoint.fail("setBreakpoint", "breakpointInvalid", "The program can't stop on line 2.");
        assertEquals("The program can't stop on line 2.\n"
                + "Read the file and choose a line with a statement, not a comment, a blank line or a declaration without a value.",
                callAndFail("set_breakpoint", "'path':'src/Counter.java','line':2"));
        assertContains(callAndFail("set_breakpoint", "'line':2"), "The argument 'path' is missing.");
    }

    @Test
    public void testRemoveBreakpoint() throws Exception {
        endpoint.answer("removeBreakpoint", "{'removed':true}");
        assertEquals("Breakpoint 3 is removed.", call("remove_breakpoint", "'breakpointId':3,'label':'tester'"));
        assertRequest("{'sessionId':'7-1','breakpointId':3,'label':'tester'}", getRequest("removeBreakpoint"));
        endpoint.answer("removeBreakpoint", "{'removed':false,'keptFor':'Claude Code (other)'}");
        assertEquals("Breakpoint 3 is no longer yours, but it stays because it was also set by Claude Code (other).",
                call("remove_breakpoint", "'breakpointId':3"));
    }

    @Test
    public void testListBreakpoints() throws Exception {
        endpoint.answer("listBreakpoints", "{'breakpoints':[" + breakpoint(3, "'owner':'user'") + ","
                + breakpoint(4, "'owner':'mcp','mine':true,'state':'pending','logMessage':'n = {n}'") + "],"
                + "'exceptionFilters':{'user':['uncaught'],'mcp':['caught','uncaught']},'removedByUser':["
                + breakpoint(5, "'owner':'mcp','mine':true,'state':'pending'") + "," + breakpoint(6, "'owner':'mcp','mine':true,'label':'tester'") + "]}");
        assertEquals("Breakpoints:\n"
                + "- 3 at " + source + ":7 (set by the user)\n"
                + "- 4 at " + source + ":7 (set by an agent of this conversation, only prints: n = {n}), waiting until the program loads the class\n"
                + "Exceptions at which threads stop: uncaught (chosen by the user), caught (chosen by an agent), uncaught (chosen by an agent)\n"
                + "These breakpoints of yours are gone. The user removed or disabled them or set one in the same place, or an edit moved them to the line of "
                + "another one. Don't set them again without asking the user:\n"
                + "- 6 at " + source + ":7 (set by agent \"tester\")\n"
                + "- 5 at " + source + ":7 (set by an agent of this conversation)", call("list_breakpoints", ""));
        endpoint.answer("listBreakpoints", "{'breakpoints':[],'exceptionFilters':{'user':[],'mcp':[]},'removedByUser':[]}");
        assertEquals("There are no breakpoints.\nExceptions at which threads stop: none", call("list_breakpoints", ""));
    }

    @Test
    public void testListOfManyBreakpoints() throws Exception {
        List<String> breakpoints = IntStream.range(0, 100).mapToObj(id -> breakpoint(id, "'owner':'mcp','mine':true,'condition':'" + "x".repeat(100) + "'"))
                .collect(Collectors.toList());
        endpoint.answer("listBreakpoints", "{'breakpoints':" + breakpoints + ",'exceptionFilters':{'user':[],'mcp':[]},'removedByUser':" + breakpoints + "}");
        String text = call("list_breakpoints", "");
        assertContains(text, "Breakpoints:\n- 0 at ");
        // The latest of those that are gone matter most.
        assertContains(text, "asking the user:\n- 99 at ");
        assertTrue(text, text.matches("(?s).*\n- and \\d+ more"));
        Matcher matcher = Pattern.compile("\n\\.\\.\\. (\\d+) more: list_breakpoints with start=(\\d+)\nExceptions at which threads stop: none\n").matcher(text);
        assertTrue(text, matcher.find());
        assertEquals(100, Integer.parseInt(matcher.group(1)) + Integer.parseInt(matcher.group(2)));
        assertContains(call("list_breakpoints", "'start':" + matcher.group(2)), "Breakpoints:\n- " + matcher.group(2) + " at ");
        text = call("list_breakpoints", "'start':99");
        assertContains(text, "Breakpoints:\n- 99 at ");
        assertContains(text, "\nExceptions at which threads stop: none\n");
        assertFalse(text, text.contains("start="));
    }

    @Test
    public void testSetExceptionBreakpoints() throws Exception {
        endpoint.answer("setExceptionFilters", "{'user':['caught'],'mcp':['uncaught']}");
        assertEquals("Exceptions at which threads stop: caught (chosen by the user), uncaught (chosen by an agent)",
                call("set_exception_breakpoints", "'uncaught':true,'caught':false"));
        assertRequest("{'sessionId':'7-1','caught':false,'uncaught':true}", getRequest("setExceptionFilters"));
        assertContains(callAndFail("set_exception_breakpoints", "'uncaught':true"), "The argument 'caught' is missing.");
    }
}
