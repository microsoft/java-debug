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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Describes stopped threads. The report about one of them is so complete that often no other call is needed: why and where it stopped, the
 * source code there, the variables, and which other threads are stopped.
 */
final class StopReport {
    /** Some details execute code of the program, which can hang. The report is useful without them. */
    private static final long DETAIL_TIMEOUT_MS = 10_000;
    private static final int LINES_AROUND = 3;
    private static final int MAX_VARIABLES = 20;
    private static final int MAX_OTHER_THREADS = 10;
    private static final int MAX_LINE_BYTES = 200;
    private static final int MAX_METHOD_BYTES = 250;
    private static final int MAX_FILE_BYTES = 400;
    private static final int MAX_MESSAGE_BYTES = 600;
    private static final int MAX_EXCEPTION_BYTES = 1_000;
    // The sizes that the whole text may have after these parts. They leave room for what comes then.
    private static final int SIZE_WITH_VARIABLES = 6_800;
    private static final int SIZE_WITH_THREADS = 9_300;

    private final Session session;
    private final EndpointTypes.StopInfo[] stops;
    private final Map<Integer, EndpointTypes.BreakpointInfo> breakpoints = new HashMap<>();

    /**
     * Constructor.
     *
     * @param stops all threads that are stopped
     */
    StopReport(Session session, EndpointTypes.StopInfo... stops) throws InterruptedException {
        this.session = session;
        this.stops = stops;
        if (Arrays.stream(stops).anyMatch(stop -> stop.hitBreakpointIds.length > 0)) {
            try {
                for (EndpointTypes.BreakpointInfo breakpoint : session.request(EndpointTypes.BreakpointList.class, "listBreakpoints").breakpoints) {
                    breakpoints.put(breakpoint.id, breakpoint);
                }
            } catch (EndpointException e) {
                // Then the report only has their ids.
            }
        }
    }

    /**
     * Adds the complete report about one thread, and a line about each of the others.
     */
    void add(TextBuilder text, EndpointTypes.StopInfo stop) throws InterruptedException {
        text.add(String.format("Thread %s stopped %s.", describeThread(stop.threadId, stop.threadName),
                describeReason(stop, BreakpointTools::describeSettings)));
        if (stop.text != null) {
            text.add(Text.oneLine(stop.text, MAX_MESSAGE_BYTES));
            text.add("Until the condition is corrected, threads stop here every time. Evaluate it in this thread to see what is wrong with it. If the "
                    + "breakpoint is yours, call set_breakpoint again for this line.");
        }
        if ("exception".equals(stop.reason)) {
            try {
                text.add(describeException(session.requestWithin(DETAIL_TIMEOUT_MS, EndpointTypes.ExceptionInfo.class, "exceptionInfo",
                        "threadId", stop.threadId), MAX_EXCEPTION_BYTES));
            } catch (EndpointException e) {
                text.add("The exception can't be shown: " + Text.oneLine(e.getReason(), MAX_MESSAGE_BYTES));
            }
        }
        text.add(String.format("Session %s, stopId %d.%s", session.info.sessionId, stop.stopId, stop.allThreadsStopped ? " All threads are stopped." : ""));
        try {
            addPlace(text, stop.threadId);
            EndpointTypes.VariableList variables = session.requestWithin(DETAIL_TIMEOUT_MS, EndpointTypes.VariableList.class, "variables",
                    "threadId", stop.threadId, "count", MAX_VARIABLES);
            text.add("");
            text.add(variables.total == 0 ? "Frame 0 has no variables." : "Variables of frame 0:");
            InspectionTools.addVariables(text, variables, SIZE_WITH_VARIABLES, "get_variables with threadId=" + stop.threadId);
        } catch (EndpointException e) {
            // Perhaps the user has continued the thread in the meantime.
            text.add("The rest can't be shown: " + Text.oneLine(e.getReason(), MAX_MESSAGE_BYTES));
        }

        EndpointTypes.StopInfo[] others = Arrays.stream(stops).filter(other -> other.threadId != stop.threadId).toArray(EndpointTypes.StopInfo[]::new);
        if (others.length > 0) {
            text.add("");
            text.add("Other stopped threads:");
            addLines(text, others);
        }
    }

    /**
     * Adds a line about each stopped thread.
     */
    void addAll(TextBuilder text) throws InterruptedException {
        if (stops.length > 0) {
            text.add("Stopped threads:");
            addLines(text, stops);
        }
    }

    private void addLines(TextBuilder text, EndpointTypes.StopInfo[] threads) throws InterruptedException {
        List<String> lines = new ArrayList<>();
        for (EndpointTypes.StopInfo stop : Arrays.copyOf(threads, Math.min(threads.length, MAX_OTHER_THREADS))) {
            lines.add(String.format("- %s: %s", describeThread(stop.threadId, stop.threadName), describeStop(stop)));
        }
        int shown = text.addWhileRoom(lines, SIZE_WITH_THREADS);
        if (shown < threads.length) {
            text.add(String.format("- and %d more, see list_threads", threads.length - shown));
        }
    }

    /**
     * Describes on one line why and where a thread stopped.
     */
    String describeStop(EndpointTypes.StopInfo stop) throws InterruptedException {
        String place;
        try {
            EndpointTypes.FrameInfo[] frames = loadFrames(stop.threadId, 1);
            place = frames.length == 0 ? "" : ", " + describeFrame(frames[0]);
        } catch (EndpointException e) {
            place = "";
        }
        return String.format("stopped %s, stopId %d%s%s", describeReason(stop, BreakpointTools::describeOwner), stop.stopId, place,
                stop.text == null ? "" : ". " + Text.oneLine(stop.text, MAX_LINE_BYTES));
    }

    private EndpointTypes.FrameInfo[] loadFrames(long threadId, int levels) throws EndpointException, InterruptedException {
        return session.request(EndpointTypes.Stack.class, "stackTrace", "threadId", threadId, "levels", levels).frames;
    }

    private void addPlace(TextBuilder text, long threadId) throws EndpointException, InterruptedException {
        EndpointTypes.FrameInfo[] frames = loadFrames(threadId, 1);
        if (frames.length == 0) {
            return;
        }
        text.add(describeFrame(frames[0]));
        if (getFile(frames[0]) == null) {
            // A thread that was paused is often in a method like Thread.sleep. What called it says more.
            for (EndpointTypes.FrameInfo caller : loadFrames(threadId, 20)) {
                if (getFile(caller) != null) {
                    text.add(String.format("Called by frame %d: %s", caller.index, describeFrame(caller)));
                    addSource(text, caller);
                    return;
                }
            }
        }
        addSource(text, frames[0]);
    }

    private static void addSource(TextBuilder text, EndpointTypes.FrameInfo frame) {
        List<String> lines = readLines(frame);
        if (frame.line < 1 || frame.line > lines.size()) {
            return;
        }
        int last = Math.min(lines.size(), frame.line + LINES_AROUND);
        String format = "%s %" + String.valueOf(last).length() + "d | %s";
        text.add("");
        for (int line = Math.max(1, frame.line - LINES_AROUND); line <= last; line++) {
            text.add(String.format(format, line == frame.line ? ">" : " ", line, Text.clean(lines.get(line - 1), MAX_LINE_BYTES)));
        }
    }

    private static List<String> readLines(EndpointTypes.FrameInfo frame) {
        String file = getFile(frame);
        if (file != null) {
            try {
                return new String(Files.readAllBytes(Path.of(file)), StandardCharsets.UTF_8).lines().collect(Collectors.toList());
            } catch (IOException | InvalidPathException e) {
                // Then there is only the location.
            }
        }
        return Collections.emptyList();
    }

    /**
     * Describes why a thread stopped.
     *
     * @param describer says as much about a breakpoint as there is room for
     */
    private String describeReason(EndpointTypes.StopInfo stop, Function<EndpointTypes.BreakpointInfo, String> describer) {
        String who = stop.label != null ? " by agent " + Text.quote(stop.label) : "user".equals(stop.causedBy) ? " by the user" : "";
        switch (stop.reason) {
            case "step":
                return "after a step" + who;
            case "pause":
                return "because it was paused" + who;
            case "entry":
                return "at the start of the program";
            case "exception":
                return "at an exception";
            default:
                return stop.hitBreakpointIds.length == 0 ? "at a " + stop.reason + (who.isEmpty() ? "" : " set" + who)
                        : "at " + Arrays.stream(stop.hitBreakpointIds).mapToObj(id -> describeBreakpoint(id, describer)).collect(Collectors.joining(" and "));
        }
    }

    private String describeBreakpoint(int id, Function<EndpointTypes.BreakpointInfo, String> describer) {
        EndpointTypes.BreakpointInfo breakpoint = breakpoints.get(id);
        return "breakpoint " + id + (breakpoint == null ? "" : " (" + describer.apply(breakpoint) + ")");
    }

    static String describeThread(long threadId, String name) {
        return name == null ? String.valueOf(threadId) : threadId + " " + Text.quote(name);
    }

    /**
     * Names an agent. Several agents can share this server, so "you" would be wrong for some of them.
     *
     * @param label  the name that the agent chose, or null
     * @param isHere whether it uses this server
     */
    static String describeAgent(String label, boolean isHere) {
        return label != null ? "agent " + Text.quote(label) : isHere ? "an agent of this conversation" : "another agent";
    }

    /**
     * Describes a stack frame on one line.
     */
    static String describeFrame(EndpointTypes.FrameInfo frame) {
        String file = getFile(frame);
        if (file == null) {
            file = frame.source == null || frame.source.name == null ? "unknown source" : frame.source.name;
        }
        return Text.oneLine(frame.name, MAX_METHOD_BYTES) + " at " + describePlace(file, frame.line);
    }

    /**
     * Describes a line of a file.
     *
     * @param line the number of the line, or 0 if it is not known
     */
    static String describePlace(String file, int line) {
        return Text.oneLine(file, MAX_FILE_BYTES) + (line > 0 ? ":" + line : "");
    }

    /**
     * Gets the source file on disk, or null if there is none, for example for a class of a library.
     */
    private static String getFile(EndpointTypes.FrameInfo frame) {
        return frame.source == null || frame.source.path == null || WorkingFolder.isUri(frame.source.path) ? null : frame.source.path;
    }

    /**
     * Describes an exception on one line.
     */
    static String describeException(EndpointTypes.ExceptionInfo exception, int maxBytes) {
        // The description is what toString() returned.
        String type = exception.exceptionId;
        return Text.escape(exception.description.startsWith(type) ? exception.description : type + ": " + exception.description, maxBytes)
                + (exception.uncaught ? " (the program does not catch it)" : " (the program catches it)");
    }
}
