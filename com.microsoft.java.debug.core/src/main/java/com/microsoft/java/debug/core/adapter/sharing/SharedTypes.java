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

/**
 * The data that guests of a {@link SharedSession} receive. The names of the fields are part of the guest protocol. A field
 * without a value is null, and is left out when it is written as JSON.
 */
public final class SharedTypes {
    private SharedTypes() {
    }

    public static class SessionInfo {
        /** Set by whoever keeps the list of sessions. */
        public String sessionId;
        public String name;
        /** "launch", "attach", or "unknown" while the client has not said. */
        public String kind;
        /** "user" or "mcp". */
        public String startedBy;
        /** Started by the guest that asks. */
        public boolean mine;
        public String mainClass;
        public String projectName;
        public String hostName;
        public Integer port;
        /** "starting", "running", "stopped" or "ended". */
        public String state;
        /** False if the program was started without debugging. */
        public boolean inspectable;
        /** False if the output of the program doesn't pass through the debugger. */
        public boolean outputCaptured;
        public boolean suspendAllThreads;
        public Integer exitCode;
        public StopInfo[] stoppedThreads;
    }

    public static class StopInfo {
        /** Grows with every stop in a session. */
        public long stopId;
        public long threadId;
        public String threadName;
        public String reason;
        public String description;
        public String text;
        public boolean allThreadsStopped;
        /** "user" or "mcp". */
        public String causedBy;
        public String label;
        public int[] hitBreakpointIds;
    }

    public static class ThreadInfo {
        public long threadId;
        public String name;
        /** "running", "stopped", or "evaluating" while an expression is still running in it. */
        public String state;
        public StopInfo stop;
        public ClaimInfo claim;
    }

    public static class ClaimInfo {
        public String label;
        public boolean mine;
        public long expiresInSeconds;
    }

    public static class SourceInfo {
        public String name;
        public String path;
        public int sourceReference;
    }

    public static class FrameInfo {
        public int index;
        public String name;
        public int line;
        public int column;
        public SourceInfo source;
    }

    public static class VariableInfo {
        public String name;
        public String value;
        public String type;
        /** Pass it back to see the fields or elements. It is good until the thread continues. */
        public String handle;
        public Integer indexedCount;
        public String evaluateName;
    }

    public static class BreakpointInfo {
        public int id;
        public String path;
        public int line;
        public Integer requestedLine;
        public boolean verified;
        /** "active", or "pending" until a class with this line is loaded. */
        public String state;
        /** Why the program may never stop there. Only the answer to whoever sets the breakpoint has it. */
        public String hint;
        /** "user" or "mcp". */
        public String owner;
        public String label;
        public boolean mine;
        public String condition;
        public Integer hitCount;
        public String logMessage;
    }

    public static class OutputChunk {
        /** "stdout", "stderr" or "console". */
        public String category;
        public String text;

        public OutputChunk(String category, String text) {
            this.category = category;
            this.text = text;
        }
    }
}
