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

import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * The tools to look at a stopped thread, and to run and change something in it.
 */
final class InspectionTools {
    private static final String FRAME = "Number of the frame, from get_stack. Default: 0, where the thread stopped.";
    private static final String HANDLE = "Handle of an object, from a list of variables or from evaluate. It is good until the thread continues.";
    private static final String COMPILATION_ADVICE = "Only what is visible in the frame can be used: get_variables shows the variables, and classes that the "
            + "source file does not import need their full name. If that is not the cause, it often helps to assign the value to a variable and return it, for "
            + "example String text = a > b ? \"x\" : \"y\"; return text;";

    private static final int MAX_SIZE = 9_500;
    private static final int MAX_FRAMES = 200;
    private static final int MAX_VARIABLES = 200;
    private static final int MAX_NAME_BYTES = 200;
    private static final int MAX_LISTED_VALUE_BYTES = 300;
    private static final int MAX_VALUE_BYTES = 6_000;
    private static final int MAX_EVALUATION_SECONDS = 100;

    private final Sessions sessions;

    InspectionTools(Sessions sessions) {
        this.sessions = sessions;
    }

    List<Tool> create() {
        return Arrays.asList(
                new Tool("get_stack",
                        "Shows the call stack of a stopped thread: the number, the method and the source line of each frame. Use it to find out how the "
                        + "thread got there.",
                        ThreadTools.addThread(Sessions.createSchema())
                                .integer("startFrame", "The first frame to show. Default: 0.")
                                .integer("levels", "How many frames to show. Default: 20.")
                                .require("threadId"),
                        this::getStack).readOnly(),
                new Tool("get_variables",
                        "Shows the variables of a frame of a stopped thread ('this', parameters and local variables), or the fields or elements of an "
                        + "object. Pass threadId and frame for the former, handle for the latter.",
                        ThreadTools.addThread(Sessions.createSchema())
                                .integer("frame", FRAME)
                                .string("handle", HANDLE)
                                .integer("start", "The first variable or element to show. Default: 0.")
                                .integer("count", "How many to show. Default: 50, at most 200."),
                        this::getVariables).readOnly(),
                new Tool("evaluate",
                        "Evaluates a Java expression in a frame of a stopped thread and shows the value. It can use everything that is visible at that line. "
                        + "This runs code in the real program: methods and assignments have their real effects. If a method that it calls throws an exception, "
                        + "that is no error of this tool: the value is then the exception.",
                        ThreadTools.addClaim(ThreadTools.addThread(Sessions.createSchema())
                                .integer("frame", FRAME)
                                .string("expression", "Java expression, for example order.getItems().size() > 3. Several statements with a return at "
                                        + "the end work too, for example a loop that adds up values.")
                                .integer("timeoutSeconds", "How long it may take: 1 to 100. Default: 30. After that it goes on running, and the thread can't "
                                        + "be used until it is done."))
                                .require("threadId", "expression"),
                        this::evaluate),
                new Tool("set_variable",
                        "Changes a local variable, a field or an array element in the running program. Pass threadId and frame for a local variable, or the "
                        + "handle of the object that has the field or element.",
                        ThreadTools.addClaim(ThreadTools.addThread(Sessions.createSchema())
                                .integer("frame", FRAME)
                                .string("handle", HANDLE)
                                .string("name", "Name of the variable, as get_variables shows it.")
                                .string("value", "The new value as in Java source: a number, true, false, null, a character like 'x', or a text in double "
                                        + "quotes, with \\\\ for a backslash. For anything else, evaluate an assignment."))
                                .require("name", "value"),
                        this::setVariable),
                new Tool("get_exception_info",
                        "Shows the exception at which a thread stopped: its type, its message, and whether the program catches it. A stop report has that "
                        + "too, but shortens a long message.",
                        ThreadTools.addThread(Sessions.createSchema()).require("threadId"),
                        this::getExceptionInfo).readOnly());
    }

    private String getStack(Arguments arguments) throws ToolException, InterruptedException {
        long threadId = arguments.getLong("threadId");
        int start = arguments.getInt("startFrame", 0, 0);
        int levels = Math.min(arguments.getInt("levels", 20, 1), MAX_FRAMES);
        EndpointTypes.Stack stack = sessions.find(arguments).request(EndpointTypes.Stack.class, "stackTrace", "threadId", threadId, "startFrame", start,
                "levels", levels);
        TextBuilder text = new TextBuilder().add(String.format("Stack of thread %s, stopId %d, %d frames:",
                StopReport.describeThread(threadId, stack.threadName), stack.stopId, stack.totalFrames));
        List<String> lines = Arrays.stream(stack.frames).map(frame -> frame.index + " " + StopReport.describeFrame(frame)).collect(Collectors.toList());
        int next = start + text.addWhileRoom(lines, MAX_SIZE);
        if (next < stack.totalFrames) {
            text.add(String.format("... %d more: get_stack with threadId=%d, startFrame=%d", stack.totalFrames - next, threadId, next));
        }
        return text.toString();
    }

    private String getVariables(Arguments arguments) throws ToolException, InterruptedException {
        Long threadId = arguments.getLong("threadId");
        String handle = arguments.getString("handle");
        int frame = arguments.getInt("frame", 0, 0);
        int start = arguments.getInt("start", 0, 0);
        int count = Math.min(arguments.getInt("count", 50, 1), MAX_VARIABLES);
        checkContainer(threadId, handle);
        EndpointTypes.VariableList variables = sessions.find(arguments).request(EndpointTypes.VariableList.class, "variables",
                "threadId", handle == null ? threadId : null, "frameIndex", handle == null ? frame : null, "handle", handle, "start", start, "count", count);
        String container = handle == null ? String.format("threadId=%d, frame=%d", threadId, frame) : "handle=" + handle;
        TextBuilder text = new TextBuilder().add(variables.total == 0 ? "There is nothing in " + container + "." : "Variables of " + container + ":");
        addVariables(text, variables, MAX_SIZE, "get_variables with " + container);
        return text.toString();
    }

    private static void checkContainer(Long threadId, String handle) throws ToolException {
        if (threadId == null && handle == null) {
            throw new ToolException("Pass threadId, and frame if it is not the top one, for the variables of a frame. Pass handle for the fields or elements "
                    + "of an object.");
        }
    }

    /**
     * Adds a line for each variable as long as there is room.
     *
     * @param maxSize the size that the text may have then
     * @param command the call that shows the rest, without the argument "start"
     */
    static void addVariables(TextBuilder text, EndpointTypes.VariableList list, int maxSize, String command) {
        List<String> lines = Arrays.stream(list.variables)
                .map(variable -> describe(variable, variable.name, Text.escape(String.valueOf(variable.value), MAX_LISTED_VALUE_BYTES)))
                .collect(Collectors.toList());
        int next = list.start + text.addWhileRoom(lines, maxSize);
        if (next < list.total) {
            text.add(String.format("... %d more: %s, start=%d", list.total - next, command, next));
        }
    }

    private static String describe(EndpointTypes.VariableInfo variable, String name, String shownValue) {
        return Text.oneLine(name, MAX_NAME_BYTES)
                + (variable.type == null ? "" : ": " + Text.oneLine(variable.type, MAX_NAME_BYTES))
                + " = " + shownValue
                + (variable.handle == null ? "" : "  [handle " + variable.handle + "]");
    }

    private String evaluate(Arguments arguments) throws ToolException, InterruptedException {
        String expression = arguments.getString("expression");
        int seconds = Math.min(arguments.getInt("timeoutSeconds", 30, 1), MAX_EVALUATION_SECONDS);
        EndpointTypes.VariableInfo result;
        try {
            result = sessions.find(arguments).requestWithin(EndpointConnection.REQUEST_TIMEOUT_MS + seconds * 1000L, EndpointTypes.ValueResult.class,
                    "evaluate", "threadId", arguments.getLong("threadId"), "frameIndex", arguments.getInt("frame", 0, 0), "expression", expression,
                    "timeoutMs", seconds * 1000, "claimId", arguments.getString("claimId")).value;
        } catch (EndpointException e) {
            // The error code is the same if the expression is right, but for example calls a method of null.
            throw e.getReason().contains("compilation error") ? e.withAdvice("evaluationFailed", COMPILATION_ADVICE) : e;
        }
        String value = String.valueOf(result.value);
        String shownValue = Text.escape(value, MAX_VALUE_BYTES);
        TextBuilder text = new TextBuilder().add(describe(result, expression, shownValue));
        if (isException(value, result.type)) {
            text.add("The value is an exception. Unless the expression returns one anyway, this one was thrown, and the expression did not finish.");
        }
        if (!shownValue.equals(Text.escape(value, Integer.MAX_VALUE))) {
            text.add("The middle of the value is missing. To see a part of a text, evaluate for example (expression).substring(2900, 7900).");
        }
        return text.toString();
    }

    /**
     * Whether a value is surely an exception. The debugger does not say so, but it sends the type, an id, and in quotes what the toString method returned.
     * For most exceptions, that is the full name of the class and the message.
     */
    private static boolean isException(String value, String type) {
        return type != null && type.matches(".*(Exception|Error|Throwable)")
                && value.matches(String.format("(?s)%1$s@\\w+ \"(\\S+\\.)?%1$s(: .*)?\"", Pattern.quote(type)));
    }

    private String setVariable(Arguments arguments) throws ToolException, InterruptedException {
        Long threadId = arguments.getLong("threadId");
        String handle = arguments.getString("handle");
        String name = arguments.getString("name");
        checkContainer(threadId, handle);
        String value = readValue(arguments.getString("value"));
        try {
            EndpointTypes.VariableInfo result = sessions.find(arguments).request(EndpointTypes.ValueResult.class, "setVariable",
                    "threadId", handle == null ? threadId : null, "frameIndex", handle == null ? arguments.getInt("frame", 0, 0) : null, "handle", handle,
                    "name", name, "value", value, "claimId", arguments.getString("claimId")).value;
            return "The variable is changed: " + describe(result, name, Text.escape(String.valueOf(result.value), MAX_VALUE_BYTES));
        } catch (EndpointException e) {
            throw e.withAdvice("evaluationFailed", "This tool can only assign simple values. For anything else, evaluate an assignment, for example "
                    + "names = new java.util.ArrayList<>().");
        }
    }

    /**
     * The debugger takes what is between the quotes as it is, and of a text in single quotes only the first character.
     */
    private static String readValue(String value) throws ToolException {
        boolean isCharacter = value.startsWith("'");
        if (!isCharacter && !value.startsWith("\"")) {
            return value;
        }
        String result = Text.unescape(value);
        if (result == null || isCharacter && result.length() != 3) {
            throw new ToolException(Text.oneLine(value, MAX_LISTED_VALUE_BYTES) + " is no character and no text in Java. A text needs double quotes. Between "
                    + "them, write \\\\ for a backslash and \\\" for a quote. For an expression, evaluate an assignment.");
        }
        return result;
    }

    private String getExceptionInfo(Arguments arguments) throws ToolException, InterruptedException {
        try {
            return StopReport.describeException(sessions.find(arguments).request(EndpointTypes.ExceptionInfo.class, "exceptionInfo",
                    "threadId", arguments.getLong("threadId")), MAX_VALUE_BYTES);
        } catch (EndpointException e) {
            throw e.withAdvice("invalidRequest", "list_threads shows why each thread stopped. To make threads stop at exceptions, call "
                    + "set_exception_breakpoints.");
        }
    }
}
