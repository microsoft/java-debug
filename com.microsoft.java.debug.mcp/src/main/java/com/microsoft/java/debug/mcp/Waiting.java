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

/**
 * Waits for what a program does next and reports it: a thread stops, the program ends, or neither happens in time.
 */
final class Waiting {
    /** Claude Code moves a call that takes two minutes to the background. */
    private static final int MAX_SECONDS = 100;
    private static final int MAX_OUTPUT_SIZE = 7_000;

    private Waiting() {
    }

    /**
     * Gets how long a tool should wait. 0 means that it only looks how things are.
     */
    static int getSeconds(Arguments arguments, String name, int defaultSeconds) throws ToolException {
        return Math.min(arguments.getInt(name, defaultSeconds, 0), MAX_SECONDS);
    }

    /**
     * Waits and adds a report to a text.
     *
     * @param threadId    the thread to wait for, or null for any that no other agent has claimed
     * @param afterStopId the last stop that is known already
     */
    static void addReport(TextBuilder text, Session session, Long threadId, long afterStopId, int seconds, String claimId)
            throws EndpointException, InterruptedException {
        EndpointTypes.WaitResult result = session.waitForStop(threadId, afterStopId, seconds, claimId);
        if (result.outcome.equals("ended")) {
            addEnd(text, session, result.exitCode);
            return;
        }
        StopReport report = new StopReport(session, result.stoppedThreads);
        if (result.outcome.equals("stopped")) {
            report.add(text, result.stop);
        } else if (result.outcome.equals("threadEnded")) {
            text.add(String.format("Thread %d has ended.", threadId));
            report.addAll(text);
        } else {
            boolean isStopped = Arrays.stream(result.stoppedThreads)
                    .anyMatch(stop -> stop.allThreadsStopped || threadId != null && stop.threadId == threadId);
            text.add(String.format("There was no new stop%s%s. %s", threadId == null ? "" : " of thread " + threadId,
                    seconds == 0 ? "" : " within " + seconds + " s",
                    isStopped ? describeBlocker(threadId) : "The program is still running."));
            if (threadId == null && Arrays.stream(result.stoppedThreads).anyMatch(stop -> stop.stopId > afterStopId)) {
                text.add("The newer stops below are in threads that an agent has claimed. If it is your claim, pass its claimId.");
            }
            report.addAll(text);
            if (!isStopped) {
                text.add(String.format("Next: wait_for_stop with afterStopId=%d%s%s goes on waiting, pause stops a thread where it is now, and get_output "
                        + "shows what was printed.", afterStopId, threadId == null ? "" : ", threadId=" + threadId,
                        claimId == null ? "" : ", claimId=" + claimId));
            }
        }
    }

    private static String describeBlocker(Long threadId) {
        return threadId == null ? "All threads are still stopped, so they have to be continued first."
                : "The thread is still stopped, so it has to be continued first.";
    }

    /**
     * Reports that a program has ended, with the end of its output.
     */
    static void addEnd(TextBuilder text, Session session, Integer exitCode) throws EndpointException, InterruptedException {
        text.add(exitCode == null ? "The debug session has ended." : "The program has ended with exit code " + exitCode + ".");
        OutputReport.add(text, session, null, MAX_OUTPUT_SIZE, MAX_OUTPUT_SIZE);
    }
}
