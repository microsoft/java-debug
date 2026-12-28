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

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/**
 * The debugger could not carry out a request. The message has the reason that the debugger gave, and an advice for each kind of failure.
 */
final class EndpointException extends ToolException {
    static final String CONNECTION_LOST = "connectionLost";
    static final String NO_ANSWER = "noAnswer";
    static final String NO_SUCH_PROJECT = "noSuchProject";
    static final String PROJECT_ADVICE = "Correct projectName or leave it out, then call the tool again.";

    private static final long serialVersionUID = 1L;
    private static final int MAX_REASON_BYTES = 3_000;
    private static final int MAX_FIELD_BYTES = 300;
    private static final int MAX_LIST_SIZE = 7_000;
    private static final String INTERNAL_ERROR = "internalError";

    /** What the language model can do about a failure, by error code. The last two are failures of the connection itself. */
    private static final Map<String, String> ADVICE = Map.ofEntries(
            Map.entry("invalidRequest", "Correct the arguments and call the tool again."),
            Map.entry("unsupportedVersion", "The debugger in VS Code and this MCP server do not fit together. Tell the user to install both from the same "
                    + "release."),
            Map.entry("noSuchSession", "Call list_sessions to see which sessions there are."),
            Map.entry("sessionStarting", "Wait a few seconds, then call the tool again."),
            Map.entry("sessionEnded", "get_output still shows what the program printed, for a few minutes. To debug it again, use launch or ask the user to "
                    + "start it in VS Code."),
            Map.entry("notInspectable", "Only get_output works with this session. To debug the program, use launch, or ask the user to start it with F5 "
                    + "instead of Ctrl+F5."),
            Map.entry("noSuchThread", "Call list_threads to see which threads there are."),
            Map.entry("threadRunning", "Perhaps the user or another agent has continued it. To stop it again, set a breakpoint and call wait_for_stop, or "
                    + "call pause to stop it where it is now."),
            Map.entry("threadBusy", "Call list_threads to see when it is no longer 'evaluating'. If the evaluation waits for a lock that another stopped "
                    + "thread holds, continue that thread."),
            Map.entry("claimed", "If the claim is yours, pass its claimId. list_threads shows all claims."),
            Map.entry("noSuchClaim", "Call claim_thread if you still need the thread for yourself, or go on without claimId."),
            Map.entry("staleHandle", "Call get_variables with threadId and frame to get new handles."),
            Map.entry("staleStop", "Call wait_for_stop with this threadId to get the report about the new stop. Then decide whether to continue it, and "
                    + "pass its stopId."),
            Map.entry("noSuchFrame", "Call get_stack to see the frames with their numbers."),
            Map.entry("noSuchBreakpoint", "Call list_breakpoints to see the breakpoints with their ids."),
            Map.entry("breakpointConflict", "Use the breakpoint that is there, or set yours on another line. list_breakpoints shows all of them."),
            Map.entry("breakpointInvalid", "Read the file and choose a line with a statement, not a comment, a blank line or a declaration without a value."),
            Map.entry("evaluationFailed", "If the cause is not clear, evaluate the parts of the expression one by one. It works best in a frame of the "
                    + "program's own code."),
            Map.entry("timeout", "Go on with other threads. list_threads shows when this one is no longer 'evaluating'. If the expression waits for a lock "
                    + "that another stopped thread holds, continue that thread."),
            Map.entry("cancelled", "Call the tool again if you still need the answer."),
            Map.entry("busy", "Let other calls finish, then call the tool again."),
            Map.entry("ambiguous", "Call launch again with the mainClass and projectName of the program you want."),
            Map.entry(NO_SUCH_PROJECT, PROJECT_ADVICE),
            Map.entry("buildFailed", "Correct the errors and call launch again. With build=false the program runs as it was compiled last."),
            Map.entry("launchFailed", "Check mainClass, projectName, args, vmArgs and cwd, then call launch again."),
            Map.entry("attachFailed", "Check host and port, and that the program was started with "
                    + "-agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=<port>. It accepts only one debugger at a time: if the user debugs it "
                    + "already, list_sessions shows that session."),
            Map.entry("notAllowed", "If it is really necessary, ask the user to do it in VS Code."),
            Map.entry(INTERNAL_ERROR, "This is a problem of the debugger, not of your call. Call get_state to see how things are. Tell the user if it happens "
                    + "again."),
            Map.entry(CONNECTION_LOST, "Probably VS Code was closed or reloaded, or its Java language server was restarted. Your breakpoints, your claims and "
                    + "the programs you launched are gone. Call list_sessions to see what is there now."),
            Map.entry(NO_ANSWER, "The request was cancelled. Perhaps the computer is busy, or the debugger executes code of the program that hangs, for "
                    + "example a toString method that waits for a lock. list_threads shows such a thread as 'evaluating'. It can't be used until that is "
                    + "done."));

    private final String code;
    private final String reason;

    /**
     * Constructor.
     *
     * @param code   one of the error codes of the endpoint protocol, or a constant of this class
     * @param reason a sentence that says what happened
     * @param body   the rest of the answer, which can have a list of candidates or problems
     */
    EndpointException(String code, String reason, JsonObject body) {
        super(describe(code, reason, body));
        this.code = code;
        this.reason = Text.clean(reason, MAX_REASON_BYTES);
    }

    String getCode() {
        return code;
    }

    /**
     * Gets what happened, without the advice.
     */
    String getReason() {
        return reason;
    }

    /**
     * Gives another advice for one kind of failure, which has a special cause in some tool.
     *
     * @return the exception to throw. It is the same one if the failure is of another kind.
     */
    ToolException withAdvice(String failureCode, String advice) {
        return code.equals(failureCode) ? new ToolException(reason + '\n' + advice) : this;
    }

    private static String describe(String code, String reason, JsonObject body) {
        TextBuilder text = new TextBuilder().add(Text.clean(reason, MAX_REASON_BYTES));
        for (String name : new String[] {"candidates", "problems"}) {
            JsonElement list = body.get(name);
            if (list != null && list.isJsonArray()) {
                List<String> items = new ArrayList<>();
                list.getAsJsonArray().forEach(item -> items.add(describeItem(item)));
                text.addList(items, MAX_LIST_SIZE, "");
            }
        }
        return text.add(ADVICE.getOrDefault(code, ADVICE.get(INTERNAL_ERROR))).toString();
    }

    /**
     * Shows a candidate or a problem on one line. Its fields have the names of the arguments that "launch" takes.
     */
    private static String describeItem(JsonElement item) {
        if (!item.isJsonObject()) {
            return toLine(item);
        }
        List<String> fields = new ArrayList<>();
        item.getAsJsonObject().entrySet().forEach(field -> fields.add(field.getKey() + ": " + toLine(field.getValue())));
        return String.join(", ", fields);
    }

    private static String toLine(JsonElement value) {
        return Text.oneLine(value.isJsonPrimitive() ? value.getAsString() : value.toString(), MAX_FIELD_BYTES);
    }
}
