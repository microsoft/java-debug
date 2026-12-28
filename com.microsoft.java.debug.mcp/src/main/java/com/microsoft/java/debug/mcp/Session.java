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

/**
 * A debug session, and the debugger that knows it.
 */
final class Session {
    /** The debugger answers by itself when the time of a wait is up. This is how late that answer may be. */
    private static final long MARGIN_MS = 20_000;
    private static final int MAX_PROGRAM_BYTES = 200;

    final EndpointConnection connection;
    final EndpointTypes.SessionInfo info;

    Session(EndpointConnection connection, EndpointTypes.SessionInfo info) {
        this.connection = connection;
        this.info = info;
    }

    /**
     * Sends a request about this session and waits for the answer.
     *
     * @param arguments names and values in turn
     */
    <T> T request(Class<T> answerType, String command, Object... arguments) throws EndpointException, InterruptedException {
        return requestWithin(EndpointConnection.REQUEST_TIMEOUT_MS, answerType, command, arguments);
    }

    <T> T requestWithin(long timeoutMs, Class<T> answerType, String command, Object... arguments) throws EndpointException, InterruptedException {
        Object[] allArguments = new Object[arguments.length + 2];
        allArguments[0] = "sessionId";
        allArguments[1] = info.sessionId;
        System.arraycopy(arguments, 0, allArguments, 2, arguments.length);
        return connection.request(answerType, timeoutMs, command, allArguments);
    }

    /**
     * Waits until a thread stops, the program ends, or the time is up.
     *
     * @param threadId    the thread to wait for, or null for any that no other agent has claimed
     * @param afterStopId the last stop that is known already
     */
    EndpointTypes.WaitResult waitForStop(Long threadId, long afterStopId, int seconds, String claimId) throws EndpointException, InterruptedException {
        return requestWithin(seconds * 1000L + MARGIN_MS, EndpointTypes.WaitResult.class, "waitForStop", "threadId", threadId, "afterStopId", afterStopId,
                "timeoutMs", seconds * 1000, "claimId", claimId);
    }

    /**
     * Describes the session on one line.
     */
    String describe() {
        String who = "mcp".equals(info.startedBy) ? StopReport.describeAgent(null, info.mine) : "the user";
        return String.format("%s: %s, started by %s, %s", info.sessionId, describeProgram(), who, describeState());
    }

    String describeProgram() {
        String program = "attach".equals(info.kind) ? "the program at " + info.hostName + ":" + info.port
                : info.mainClass == null ? "a Java program" : info.mainClass;
        return Text.oneLine(program, MAX_PROGRAM_BYTES) + (info.projectName == null ? "" : ", project " + Text.quote(info.projectName));
    }

    private String describeState() {
        if ("ended".equals(info.state)) {
            return "ended" + (info.exitCode == null ? "" : " with exit code " + info.exitCode);
        } else if (!info.inspectable) {
            return "running without debugging, so only get_output works";
        } else if ("stopped".equals(info.state)) {
            return "stopped threads: " + info.stoppedThreads.length;
        }
        return info.state;
    }

    boolean hasEnded() {
        return "ended".equals(info.state);
    }
}
