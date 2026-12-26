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
import static org.junit.Assert.assertTrue;

import java.util.List;

import org.junit.Test;

import com.google.gson.JsonObject;

public class InspectionToolsTest extends ToolTestBase {
    @Test
    public void testStack() throws Exception {
        assertEquals("Stack of thread 28 \"worker-counter\", stopId 5, 2 frames:\n"
                + "0 Counter.run() at " + source + ":7\n"
                + "1 Thread.run() at Thread.java:833", call("get_stack", "'threadId':28"));
        assertRequest("{'sessionId':'7-1','threadId':28,'startFrame':0,'levels':20}", getRequest("stackTrace"));
        endpoint.answer("stackTrace", "{'stopId':5,'totalFrames':3000,'frames':[" + frame(40, "Counter.run()", 7) + "]}");
        assertEquals("Stack of thread 28, stopId 5, 3000 frames:\n40 Counter.run() at " + source + ":7\n"
                + "... 2959 more: get_stack with threadId=28, startFrame=41", call("get_stack", "'threadId':28,'startFrame':40,'levels':1"));
    }

    @Test
    public void testVariablesOfFrame() throws Exception {
        assertEquals("Variables of threadId=28, frame=1:\nthis: Counter = Counter@33  [handle 28.5.1.0]\nnext: int = 12",
                call("get_variables", "'threadId':28,'frame':1"));
        assertRequest("{'sessionId':'7-1','threadId':28,'frameIndex':1,'start':0,'count':50}", getRequest("variables"));
    }

    @Test
    public void testVariablesOfObject() throws Exception {
        endpoint.answer("variables", "{'stopId':5,'start':100,'total':5000,'variables':[{'name':'100','type':'String','value':'\\\"a\\\"'}]}");
        assertEquals("Variables of handle=28.5.7.5000:\n100: String = \"a\"\n... 4899 more: get_variables with handle=28.5.7.5000, start=101",
                call("get_variables", "'handle':'28.5.7.5000','start':100,'count':1000"));
        assertRequest("{'sessionId':'7-1','handle':'28.5.7.5000','start':100,'count':200}", getRequest("variables"));
        endpoint.answer("variables", "{'stopId':5,'start':0,'total':0,'variables':[]}");
        assertEquals("There is nothing in handle=28.5.7.0.", call("get_variables", "'handle':'28.5.7.0'"));
    }

    @Test
    public void testVariablesNeedFrameOrObject() throws Exception {
        assertContains(callAndFail("get_variables", ""), "Pass threadId, and frame if it is not the top one, for the variables of a frame. Pass handle for");
        assertContains(callAndFail("set_variable", "'name':'a','value':'1'"), "Pass threadId, and frame");
    }

    @Test
    public void testStrangeValues() throws Exception {
        endpoint.answer("variables", "{'stopId':5,'start':0,'total':4,'variables':[{'name':'text','type':'String','value':'\\\"a\\r\\n\\tb\\\\c \\u0007\\\"'},"
                + "{'name':'long','type':'String','value':'" + "x".repeat(1_000) + "'},{'name':'nothing','type':'String'},{'name':'a\\nb','value':'\u4e2d'}]}");
        assertEquals("Variables of threadId=28, frame=0:\n"
                + "text: String = \"a\\r\\n\\tb\\\\c \\u0007\"\n"
                + "long: String = " + "x".repeat(136) + "... (728 characters cut) ..." + "x".repeat(136) + "\n"
                + "nothing: String = null\n"
                + "a\\nb = \u4e2d", call("get_variables", "'threadId':28"));
    }

    @Test
    public void testStaleHandle() throws Exception {
        endpoint.fail("variables", "staleHandle", "The handle is no longer good.");
        assertEquals("The handle is no longer good.\nCall get_variables with threadId and frame to get new handles.",
                callAndFail("get_variables", "'handle':'28.4.7.0'"));
    }

    @Test
    public void testEvaluate() throws Exception {
        endpoint.answer("evaluate", "{'stopId':5,'value':{'type':'ArrayList','value':'ArrayList@40 size=2','handle':'28.5.9.2'}}");
        assertEquals("order.getItems(): ArrayList = ArrayList@40 size=2  [handle 28.5.9.2]",
                call("evaluate", "'threadId':28,'frame':2,'expression':'order.getItems()','timeoutSeconds':5,'claimId':'c1'"));
        assertRequest("{'sessionId':'7-1','threadId':28,'frameIndex':2,'expression':'order.getItems()','timeoutMs':5000,'claimId':'c1'}", getRequest("evaluate"));
        call("evaluate", "'threadId':28,'expression':'1'");
        assertEquals(30_000, endpoint.getRequests("evaluate").get(1).get("timeoutMs").getAsInt());
        call("evaluate", "'threadId':28,'expression':'1','timeoutSeconds':999");
        assertEquals(100_000, endpoint.getRequests("evaluate").get(2).get("timeoutMs").getAsInt());
        assertEquals("'timeoutSeconds' must be at least 1, not 0.", callAndFail("evaluate", "'threadId':28,'expression':'1','timeoutSeconds':0"));
    }

    @Test
    public void testEvaluateLongText() throws Exception {
        for (String part : new String[] {"xx", "\u4e2d\\n"}) {
            endpoint.answer("evaluate", "{'stopId':5,'value':{'type':'String','value':'" + part.repeat(20_000) + "'}}");
            String text = call("evaluate", "'threadId':28,'expression':'text'");
            assertTrue(Text.countBytes(text) + " bytes", Text.countBytes(text) > 5_000 && Text.countBytes(text) < 6_500);
            assertTrue(text, text.startsWith("text: String = " + part));
            assertTrue(text, text.endsWith(part + "\nThe middle of the value is missing. To see a part of a text, evaluate for example "
                    + "(expression).substring(2900, 7900)."));
        }
    }

    private void checkException(boolean isException, String type, String value) throws Exception {
        endpoint.answer("evaluate", "{'stopId':5,'value':{'type':" + type + ",'value':'" + value + "','handle':'28.5.9.0'}}");
        String text = call("evaluate", "'threadId':28,'expression':'a()'");
        assertEquals(text, isException, text.endsWith("  [handle 28.5.9.0]\nThe value is an exception. Unless the expression returns one anyway, this one was "
                + "thrown, and the expression did not finish."));
        assertEquals(text, isException, text.contains("\n"));
    }

    /**
     * An exception that an expression throws arrives like one that it returns.
     */
    @Test
    public void testEvaluateThrows() throws Exception {
        checkException(true, "'IllegalStateException'", "IllegalStateException@45 \"java.lang.IllegalStateException: a \\\"b\\\"\\nc\"");
        checkException(true, "'java.lang.StackOverflowError'", "java.lang.StackOverflowError@45 \"java.lang.StackOverflowError\"");
        checkException(true, "'App$MyException'", "App$MyException@45 \"demo.App$MyException\"");
        // These could be anything.
        checkException(false, "'MyException'", "MyException@45 \"something\"");
        checkException(false, "'MyException'", "MyException@45 \"java.lang.IllegalStateException: a\"");
        checkException(false, "'Result'", "Result@45 \"demo.Result: a\"");
        checkException(false, "'String'", "\"java.lang.IllegalStateException: a\"");
        checkException(false, "null", "java.lang.IllegalStateException: a");
    }

    @Test
    public void testEvaluateFails() throws Exception {
        endpoint.fail("evaluate", "timeout", "The expression was not finished after 30000 ms.");
        assertContains(callAndFail("evaluate", "'threadId':28,'expression':'a()'"), "The expression was not finished after 30000 ms.\nGo on with other threads.");
        endpoint.fail("evaluate", "evaluationFailed", "Cannot evaluate because of compilation error(s): a cannot be resolved to a variable.");
        assertEquals("Cannot evaluate because of compilation error(s): a cannot be resolved to a variable.\nOnly what is visible in the frame can be used: "
                + "get_variables shows the variables, and classes that the source file does not import need their full name. If that is not the cause, it often "
                + "helps to assign the value to a variable and return it, for example String text = a > b ? \"x\" : \"y\"; return text;",
                callAndFail("evaluate", "'threadId':28,'expression':'a'"));
        endpoint.fail("evaluate", "evaluationFailed", "Cannot evaluate because of DebugException: java.lang.NullPointerException at length().");
        assertEquals("Cannot evaluate because of DebugException: java.lang.NullPointerException at length().\nIf the cause is not clear, evaluate the parts of "
                + "the expression one by one. It works best in a frame of the program's own code.", callAndFail("evaluate", "'threadId':28,'expression':'a'"));
    }

    @Test
    public void testSetVariable() throws Exception {
        endpoint.answer("setVariable", "{'value':{'name':'next','type':'int','value':'5'}}");
        assertEquals("The variable is changed: next: int = 5", call("set_variable", "'threadId':28,'name':'next','value':5"));
        assertRequest("{'sessionId':'7-1','threadId':28,'frameIndex':0,'name':'next','value':'5'}", getRequest("setVariable"));
        call("set_variable", "'handle':'28.5.1.0','name':'count','value':'5','claimId':'c1'");
        assertRequest("{'sessionId':'7-1','handle':'28.5.1.0','name':'count','value':'5','claimId':'c1'}", endpoint.getRequests("setVariable").get(1));
    }

    @Test
    public void testSetTextAndCharacter() throws Exception {
        String[][] values = {{"\"C:\\\\temp\\n\"", "\"C:\\temp\n\""}, {"'\\t'", "'\t'"}, {"'x'", "'x'"}, {"C:\\temp", "C:\\temp"}, {"null", "null"}};
        endpoint.answer("setVariable", "{'value':{'name':'a','value':'b'}}");
        for (String[] value : values) {
            call("set_variable", "'threadId':28,'name':'a','value':" + quote(value[0]));
            List<JsonObject> requests = endpoint.getRequests("setVariable");
            assertEquals(value[1], requests.get(requests.size() - 1).get("value").getAsString());
        }
        for (String wrong : List.of("\"\\d+\"", "'ab'", "''", "\"a\" + b", "\"say \"hi\"\"")) {
            assertEquals(wrong + " is no character and no text in Java. A text needs double quotes. Between them, write \\\\ for a backslash and \\\" for a "
                    + "quote. For an expression, evaluate an assignment.", callAndFail("set_variable", "'threadId':28,'name':'a','value':" + quote(wrong)));
        }
        assertEquals(values.length, endpoint.getRequests("setVariable").size());
    }

    @Test
    public void testSetVariableFails() throws Exception {
        endpoint.fail("setVariable", "evaluationFailed", "Set value is not supported yet for type java.util.List.");
        assertEquals("Set value is not supported yet for type java.util.List.\nThis tool can only assign simple values. For anything else, evaluate an assignment, "
                + "for example names = new java.util.ArrayList<>().", callAndFail("set_variable", "'threadId':28,'name':'a','value':'b'"));
        endpoint.fail("setVariable", "claimed", "Thread 28 is claimed.");
        assertContains(callAndFail("set_variable", "'threadId':28,'name':'a','value':'b'"), "Thread 28 is claimed.\nIf the claim is yours");
    }

    @Test
    public void testExceptionInfo() throws Exception {
        endpoint.answer("exceptionInfo", "{'exceptionId':'java.lang.Error','description':'java.lang.Error: x','uncaught':false}");
        assertEquals("java.lang.Error: x (the program catches it)", call("get_exception_info", "'threadId':28"));
        endpoint.fail("exceptionInfo", "invalidRequest", "Thread 28 did not stop because of an exception.");
        assertEquals("Thread 28 did not stop because of an exception.\nlist_threads shows why each thread stopped. To make threads stop at exceptions, call "
                + "set_exception_breakpoints.", callAndFail("get_exception_info", "'threadId':28"));
    }
}
