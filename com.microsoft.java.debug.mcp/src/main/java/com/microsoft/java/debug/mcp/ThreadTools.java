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
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/**
 * The tools that control threads.
 */
final class ThreadTools {
    private static final String WAIT_SECONDS = "How long to wait for the next stop: 0 to 100. Default: 30. 0 returns at once.";
    private static final int DEFAULT_WAIT_SECONDS = 30;
    /** A thread stops at once when it is paused. */
    private static final int PAUSE_SECONDS = 10;
    private static final int MAX_SIZE = 9_500;
    /** Finding out where a thread stopped takes a request for each. */
    private static final int MAX_THREADS = 100;

    private final Sessions sessions;

    ThreadTools(Sessions sessions) {
        this.sessions = sessions;
    }

    static Schema addThread(Schema schema) {
        return schema.integer("threadId", "Id of the thread, from a stop report or list_threads.");
    }

    static Schema addClaim(Schema schema) {
        return schema.string("claimId", "The id from claim_thread, if you claimed the thread.");
    }

    private static Schema addStop(Schema schema) {
        return schema.integer("stopId", "The stopId from the stop report that you have read. Pass it whenever you know it: the user or another agent can have "
                + "continued the thread in the meantime, and then the call fails instead of continuing a stop that you have not seen.");
    }

    List<Tool> create() {
        return Arrays.asList(
                new Tool("wait_for_stop",
                        "Waits until a thread stops, for example at a breakpoint, and reports where, why and with which variables. Use it when something "
                        + "else makes the program get there, such as the user or a request. A thread that is stopped already is reported at once; pass "
                        + "afterStopId to get newer stops only.",
                        addClaim(Sessions.createSchema()
                                .integer("threadId", "Wait only for this thread. Default: all threads that no other agent has claimed.")
                                .integer("afterStopId", "The last stopId that you have seen. Only newer stops count then.")
                                .integer("timeoutSeconds", "How long to wait: 0 to 100. Default: 30. 0 only looks whether there is such a stop.")),
                        this::waitForStop).readOnly(),
                new Tool("continue",
                        "Lets a stopped thread run on, waits until any thread stops the next time, and reports that. Threads that other agents have claimed "
                        + "don't count.",
                        addClaim(addStop(addThread(Sessions.createSchema())).integer("waitSeconds", WAIT_SECONDS)).require("threadId"),
                        this::continueThread),
                new Tool("step",
                        "Executes the next line in a stopped thread, and reports where the thread is then. Use it to follow the program line by line.",
                        addClaim(addStop(addThread(Sessions.createSchema()))
                                .choice("kind", "over (the default): run the whole line. into: go into the method that the line calls. out: run until the "
                                        + "method returns to its caller.", "over", "into", "out")
                                .integer("waitSeconds", WAIT_SECONDS))
                                .require("threadId"),
                        this::step),
                new Tool("pause",
                        "Stops a running thread where it is now, and reports that. Use it to see what a thread is doing, for example if the program hangs. "
                        + "The thread stays stopped until somebody continues it.",
                        addClaim(addThread(Sessions.createSchema())).require("threadId"),
                        this::pause),
                new Tool("list_threads",
                        "Lists the threads of the program with their ids: which are stopped and where, which are running, and which are claimed by an agent. "
                        + "Use it to find a thread, for example to pause it.",
                        Sessions.createSchema().integer("start", "The first thread of the list to show. Default: 0."),
                        this::listThreads).readOnly(),
                new Tool("claim_thread",
                        "Reserves a thread for one agent, for example the thread that stopped at your breakpoint. Only needed if several agents debug the "
                        + "same program at the same time: the others can't continue this thread and don't get its stops. The user can still continue it, "
                        + "which ends the claim.",
                        addThread(Sessions.createSchema())
                                .string("label", "Your name, the same as for your breakpoints. The other agents see it.")
                                .integer("ttlSeconds", "After this time without a call that has the claimId, the claim ends and the thread continues: 1 to "
                                        + "3600. Default: 600.")
                                .require("threadId"),
                        this::claimThread),
                new Tool("release_thread",
                        "Ends your claim on a thread. If the thread is stopped, it stays stopped until somebody continues it.",
                        Sessions.createSchema().string("claimId", "The id from claim_thread.").require("claimId"),
                        this::releaseThread));
    }

    private String waitForStop(Arguments arguments) throws ToolException, InterruptedException {
        Long afterStopId = arguments.getLong("afterStopId");
        int seconds = Waiting.getSeconds(arguments, "timeoutSeconds", DEFAULT_WAIT_SECONDS);
        TextBuilder text = new TextBuilder();
        Waiting.addReport(text, sessions.find(arguments), arguments.getLong("threadId"), afterStopId == null ? 0 : afterStopId, seconds,
                arguments.getString("claimId"));
        return text.toString();
    }

    private String continueThread(Arguments arguments) throws ToolException, InterruptedException {
        long threadId = arguments.getLong("threadId");
        String claimId = arguments.getString("claimId");
        int seconds = Waiting.getSeconds(arguments, "waitSeconds", DEFAULT_WAIT_SECONDS);
        Session session = sessions.find(arguments);
        EndpointTypes.ThreadChange change = session.request(EndpointTypes.ThreadChange.class, "continue", "threadId", threadId,
                "stopId", arguments.getLong("stopId"), "claimId", claimId);
        TextBuilder text = new TextBuilder().add(change.allThreadsContinued ? "All threads continue." : String.format("Thread %d continues.", threadId));
        Waiting.addReport(text, session, null, change.afterStopId, seconds, claimId);
        return text.toString();
    }

    private String step(Arguments arguments) throws ToolException, InterruptedException {
        long threadId = arguments.getLong("threadId");
        String claimId = arguments.getString("claimId");
        int seconds = Waiting.getSeconds(arguments, "waitSeconds", DEFAULT_WAIT_SECONDS);
        Session session = sessions.find(arguments);
        EndpointTypes.ThreadChange change = session.request(EndpointTypes.ThreadChange.class, "step", "threadId", threadId,
                "kind", arguments.getString("kind"), "stopId", arguments.getLong("stopId"), "claimId", claimId);
        TextBuilder text = new TextBuilder();
        Waiting.addReport(text, session, threadId, change.afterStopId, seconds, claimId);
        return text.toString();
    }

    private String pause(Arguments arguments) throws ToolException, InterruptedException {
        long threadId = arguments.getLong("threadId");
        String claimId = arguments.getString("claimId");
        Session session = sessions.find(arguments);
        EndpointTypes.ThreadChange change;
        try {
            change = session.request(EndpointTypes.ThreadChange.class, "pause", "threadId", threadId, "claimId", claimId);
        } catch (EndpointException e) {
            throw e.withAdvice("timeout", "list_breakpoints shows the conditions and log messages. If it is your breakpoint that keeps the thread busy, "
                    + "remove it first.");
        }
        TextBuilder text = new TextBuilder();
        if (change.alreadyStopped) {
            text.add(String.format("Thread %d was stopped already.", threadId));
        }
        Waiting.addReport(text, session, threadId, change.afterStopId, PAUSE_SECONDS, claimId);
        return text.toString();
    }

    private String listThreads(Arguments arguments) throws ToolException, InterruptedException {
        int start = arguments.getInt("start", 0, 0);
        Session session = sessions.find(arguments);
        EndpointTypes.ThreadList list = session.request(EndpointTypes.ThreadList.class, "threads");
        TextBuilder text = new TextBuilder().add(String.format("Session %s has %d threads.%s", session.info.sessionId, list.threads.length,
                list.suspendAllThreads ? " When one stops, all stop." : ""));
        EndpointTypes.ThreadInfo[] threads = Arrays.stream(list.threads).sorted(Comparator.comparingInt(ThreadTools::getRank)).skip(start).limit(MAX_THREADS)
                .toArray(EndpointTypes.ThreadInfo[]::new);
        StopReport report = new StopReport(session, Arrays.stream(threads).map(thread -> thread.stop).filter(Objects::nonNull)
                .toArray(EndpointTypes.StopInfo[]::new));
        List<String> lines = new ArrayList<>();
        for (EndpointTypes.ThreadInfo thread : threads) {
            lines.add(String.format("- %s%s: %s", StopReport.describeThread(thread.threadId, thread.name), describeClaim(thread.claim),
                    describeState(thread, report)));
        }
        int next = start + text.addWhileRoom(lines, MAX_SIZE);
        if (next < list.threads.length) {
            text.add(String.format("... %d more: list_threads with start=%d", list.threads.length - next, next));
        }
        return text.toString();
    }

    /**
     * Gets the place of a thread in the list. The interesting ones come first.
     */
    private static int getRank(EndpointTypes.ThreadInfo thread) {
        if (thread.state.equals("evaluating")) {
            return 1;
        } else if (thread.stop == null) {
            return 3;
        }
        return thread.stop.threadId == thread.threadId ? 0 : 2;
    }

    private static String describeState(EndpointTypes.ThreadInfo thread, StopReport report) throws InterruptedException {
        if (thread.state.equals("evaluating")) {
            return "evaluating an expression, can't be used until that is done";
        } else if (thread.stop == null) {
            return thread.state;
        }
        return thread.stop.threadId == thread.threadId ? report.describeStop(thread.stop)
                : String.format("stopped together with thread %d, stopId %d", thread.stop.threadId, thread.stop.stopId);
    }

    private static String describeClaim(EndpointTypes.ClaimInfo claim) {
        if (claim == null) {
            return "";
        }
        return String.format(", claimed by %s for %d s more", StopReport.describeAgent(claim.label, claim.mine), claim.expiresInSeconds);
    }

    private String claimThread(Arguments arguments) throws ToolException, InterruptedException {
        long threadId = arguments.getLong("threadId");
        EndpointTypes.Claim claim;
        try {
            claim = sessions.find(arguments).request(EndpointTypes.Claim.class, "claimThread", "threadId", threadId,
                    "label", arguments.getString("label"), "ttlSeconds", arguments.getLong("ttlSeconds"));
        } catch (EndpointException e) {
            throw e.withAdvice("notAllowed", "Go on without a claim. Whoever continues a thread continues the whole program, so pass stopId to continue "
                    + "and step.");
        }
        return String.format("Thread %d is reserved for you. claimId: %s\nPass it in every call for this thread. After %d s without such a call, the "
                + "claim ends and the thread continues. Call release_thread when you are done.", threadId, claim.claimId, claim.expiresInSeconds);
    }

    private String releaseThread(Arguments arguments) throws ToolException, InterruptedException {
        sessions.find(arguments).request(Object.class, "releaseThread", "claimId", arguments.getString("claimId"));
        return "The claim has ended. If the thread is stopped, it stays stopped until somebody continues it.";
    }
}
