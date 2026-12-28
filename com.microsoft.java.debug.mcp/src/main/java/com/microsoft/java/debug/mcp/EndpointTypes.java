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
 * The data that an endpoint sends. A field that it leaves out keeps the value it has here.
 */
final class EndpointTypes {
    private EndpointTypes() {
    }

    /** The file by which an endpoint makes itself known. */
    static final class EndpointInfo {
        long pid;
        String host;
        int port;
        String token;
        long startedAt;
        /** Whether the process is younger than the file. Then it is another process that has got the same id, or the clock was changed. */
        transient boolean isOutdated;
    }

    static final class Hello {
        String[] workspaceFolders = {};
    }

    static final class SessionList {
        SessionInfo[] sessions = {};
    }

    static final class SessionInfo {
        String sessionId;
        String kind;
        String startedBy;
        boolean mine;
        String mainClass;
        String projectName;
        String hostName;
        Integer port;
        String state;
        boolean inspectable;
        Integer exitCode;
        StopInfo[] stoppedThreads = {};
    }

    static final class StopInfo {
        long stopId;
        long threadId;
        String threadName;
        String reason;
        /** What is wrong with the condition of the breakpoint. */
        String text;
        boolean allThreadsStopped;
        String causedBy;
        String label;
        int[] hitBreakpointIds = {};
    }

    /** The answer to "launch" and "attach". */
    static final class StartedSession {
        SessionInfo session;
        BreakpointInfo[] breakpoints = {};
    }

    static final class EndedSession {
        String how;
    }

    static final class ThreadList {
        boolean suspendAllThreads;
        ThreadInfo[] threads = {};
    }

    static final class ThreadInfo {
        long threadId;
        String name;
        String state;
        StopInfo stop;
        ClaimInfo claim;
    }

    static final class ClaimInfo {
        String label;
        boolean mine;
        long expiresInSeconds;
    }

    static final class Claim {
        String claimId;
        long expiresInSeconds;
    }

    /** The answer to "continue", "step" and "pause". */
    static final class ThreadChange {
        boolean allThreadsContinued;
        boolean alreadyStopped;
        long afterStopId;
    }

    static final class WaitResult {
        String outcome;
        StopInfo stop;
        StopInfo[] stoppedThreads = {};
        Integer exitCode;
    }

    static final class Stack {
        long stopId;
        String threadName;
        int totalFrames;
        FrameInfo[] frames = {};
    }

    static final class FrameInfo {
        int index;
        String name;
        /** 0 if it is not known. */
        int line;
        SourceInfo source;
    }

    static final class SourceInfo {
        String name;
        String path;
    }

    static final class VariableList {
        VariableInfo[] variables = {};
        int start;
        int total;
    }

    static final class VariableInfo {
        String name;
        String value;
        String type;
        String handle;
    }

    /** The answer to "evaluate" and "setVariable". */
    static final class ValueResult {
        VariableInfo value;
    }

    static final class ExceptionInfo {
        String exceptionId;
        String description;
        boolean uncaught;
    }

    /** What a breakpoint consists of, for requests. */
    static final class NewBreakpoint {
        String path;
        int line;
        String condition;
        Integer hitCount;
        String logMessage;
    }

    static final class BreakpointInfo {
        int id;
        String path;
        int line;
        Integer requestedLine;
        String state;
        /** Why the program may never stop there. Only whoever sets the breakpoint gets this. */
        String hint;
        String owner;
        String label;
        boolean mine;
        String condition;
        Integer hitCount;
        String logMessage;
    }

    static final class BreakpointResult {
        BreakpointInfo breakpoint;
        boolean alreadySet;
    }

    static final class BreakpointRemoval {
        boolean removed;
        String keptFor;
    }

    static final class BreakpointList {
        BreakpointInfo[] breakpoints = {};
        ExceptionFilters exceptionFilters = new ExceptionFilters();
        BreakpointInfo[] removedByUser = {};
    }

    static final class ExceptionFilters {
        String[] user = {};
        String[] mcp = {};
    }

    static final class Output {
        long cursor;
        long from;
        OutputChunk[] chunks = {};
        long lostChars;
        boolean captured;
    }

    static final class OutputChunk {
        String category;
        String text;
    }
}
