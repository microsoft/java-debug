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
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * The tools for breakpoints.
 */
final class BreakpointTools {
    /** The breakpoints that "launch" and "attach" set have the same arguments as the tool for one breakpoint. */
    private static final Schema LIST_ITEM = addSettings(new Schema()).require("path", "line");
    private static final String LABEL = "Your name, if several agents debug at the same time. A breakpoint with a label can only be changed or removed with "
            + "the same label.";
    private static final int MAX_SETTING_BYTES = 200;
    private static final int MAX_HINT_BYTES = 400;
    private static final int MAX_LAUNCH_SIZE = 2_000;
    private static final int MAX_LIST_SIZE = 6_500;
    private static final int MAX_SIZE = 9_500;

    private final Sessions sessions;
    private final WorkingFolder workingFolder;

    BreakpointTools(Sessions sessions, WorkingFolder workingFolder) {
        this.sessions = sessions;
        this.workingFolder = workingFolder;
    }

    private static Schema addSettings(Schema schema) {
        return schema.string("path", "Path of the Java file, either complete or relative to the working folder.")
                .integer("line", "Line number, starting with 1. The line must have code.")
                .string("condition", "Java expression, for example i > 100. It can use what is visible at that line. A thread only stops if it is true.")
                .integer("hitCount", "Stop once, when the line is reached for the n-th time, and never again. A condition is only checked at that time.")
                .string("logMessage", "Do not stop, but print this text. {expression} in it is replaced by a value. get_output shows it.");
    }

    /**
     * Adds the arguments for the breakpoints that are set before a program runs.
     */
    static Schema addList(Schema schema) {
        return schema.list("breakpoints", "Breakpoints to set before the program goes on.", LIST_ITEM).string("label", LABEL);
    }

    /**
     * Reads the breakpoints from the arguments that {@link #addList(Schema)} adds.
     */
    static List<EndpointTypes.NewBreakpoint> readList(Arguments arguments, WorkingFolder workingFolder) throws ToolException {
        List<EndpointTypes.NewBreakpoint> breakpoints = new ArrayList<>();
        for (Arguments item : arguments.getList("breakpoints", LIST_ITEM)) {
            breakpoints.add(read(item, workingFolder));
        }
        return breakpoints;
    }

    private static EndpointTypes.NewBreakpoint read(Arguments arguments, WorkingFolder workingFolder) throws ToolException {
        EndpointTypes.NewBreakpoint breakpoint = new EndpointTypes.NewBreakpoint();
        breakpoint.path = workingFolder.resolve(arguments.getString("path"));
        breakpoint.line = arguments.getInt("line", 1, 1);
        breakpoint.condition = arguments.getString("condition");
        breakpoint.hitCount = arguments.has("hitCount") ? arguments.getInt("hitCount", 1, 1) : null;
        breakpoint.logMessage = arguments.getString("logMessage");
        return breakpoint;
    }

    List<Tool> create() {
        return Arrays.asList(
                new Tool("set_breakpoint",
                        "Sets a breakpoint on a line of a Java file, so that a thread stops before it executes that line. The user sees it in VS Code. "
                        + "After that, wait_for_stop or continue reports when a thread gets there. To change the settings of your breakpoint, set it again. "
                        + "Your breakpoints go away when this conversation or the debug session ends.",
                        addSettings(Sessions.createSchema()).string("label", LABEL).require("path", "line"),
                        this::set),
                new Tool("remove_breakpoint",
                        "Removes a breakpoint that you set, when you don't need it any more. The user's breakpoints can't be removed.",
                        Sessions.createSchema()
                                .integer("breakpointId", "Id of the breakpoint, from set_breakpoint or list_breakpoints.")
                                .string("label", "The label with which you set it, if there was one.")
                                .require("breakpointId"),
                        this::remove),
                new Tool("list_breakpoints",
                        "Lists all breakpoints with their ids, places and settings, and who set them. The ids change when the user edits the file. Also "
                        + "shows at which exceptions threads stop, and which of your breakpoints are gone because of something that the user did.",
                        Sessions.createSchema().integer("start", "The first breakpoint of the list to show. Default: 0."),
                        this::list).readOnly(),
                new Tool("set_exception_breakpoints",
                        "Chooses whether threads stop when an exception is thrown. This replaces the earlier choice, which all agents of this conversation "
                        + "share. What the user chose in VS Code stays as it is.",
                        Sessions.createSchema()
                                .flag("uncaught", "Stop at exceptions that the program does not catch.")
                                .flag("caught", "Stop at exceptions that the program catches. There can be a lot of them.")
                                .require("uncaught", "caught"),
                        this::setExceptions));
    }

    private String set(Arguments arguments) throws ToolException, InterruptedException {
        EndpointTypes.NewBreakpoint breakpoint = read(arguments, workingFolder);
        String label = arguments.getString("label");
        EndpointTypes.BreakpointResult result = sessions.find(arguments).request(EndpointTypes.BreakpointResult.class, "setBreakpoint",
                "path", breakpoint.path, "line", breakpoint.line, "condition", breakpoint.condition, "hitCount", breakpoint.hitCount,
                "logMessage", breakpoint.logMessage, "label", label);
        String description = describeWithState(result.breakpoint);
        if (!result.alreadySet) {
            return "The breakpoint is set: " + description;
        }
        TextBuilder text = new TextBuilder().add("There was such a breakpoint already: " + description);
        if ("mcp".equals(result.breakpoint.owner)) {
            if (!Objects.equals(label, result.breakpoint.label)) {
                text.add("You share it with that agent now. Remove it when you are done. It stays as long as the other one needs it.");
            }
            if (result.breakpoint.hitCount != null) {
                text.add("It goes on counting from when it was set first. To start again, remove it and then set it again.");
            }
        }
        return text.toString();
    }

    private String remove(Arguments arguments) throws ToolException, InterruptedException {
        int id = arguments.getInt("breakpointId", 0, 0);
        EndpointTypes.BreakpointRemoval removal = sessions.find(arguments).request(EndpointTypes.BreakpointRemoval.class, "removeBreakpoint",
                "breakpointId", id, "label", arguments.getString("label"));
        return removal.removed ? String.format("Breakpoint %d is removed.", id)
                : String.format("Breakpoint %d is no longer yours, but it stays because it was also set by %s.", id,
                        Text.oneLine(removal.keptFor, MAX_SETTING_BYTES));
    }

    private String list(Arguments arguments) throws ToolException, InterruptedException {
        int start = arguments.getInt("start", 0, 0);
        EndpointTypes.BreakpointList list = sessions.find(arguments).request(EndpointTypes.BreakpointList.class, "listBreakpoints");
        int count = list.breakpoints.length;
        TextBuilder text = new TextBuilder().add(count == 0 ? "There are no breakpoints." : "Breakpoints:");
        int next = start + text.addWhileRoom(Arrays.stream(list.breakpoints).skip(start).map(breakpoint -> "- " + describeWithState(breakpoint))
                .collect(Collectors.toList()), MAX_LIST_SIZE);
        if (next < count) {
            text.add(String.format("... %d more: list_breakpoints with start=%d", count - next, next));
        }
        text.add(describeFilters(list.exceptionFilters));
        if (list.removedByUser.length > 0) {
            text.add("These breakpoints of yours are gone. The user removed or disabled them or set one in the same place, or an edit moved them to the "
                    + "line of another one. Don't set them again without asking the user:");
            List<String> removed = Arrays.stream(list.removedByUser).map(BreakpointTools::describe).collect(Collectors.toList());
            // If there is no room for all, the latest matter most.
            Collections.reverse(removed);
            text.addList(removed, MAX_SIZE, "");
        }
        return text.toString();
    }

    private String setExceptions(Arguments arguments) throws ToolException, InterruptedException {
        return describeFilters(sessions.find(arguments).request(EndpointTypes.ExceptionFilters.class, "setExceptionFilters",
                "caught", arguments.getBoolean("caught"), "uncaught", arguments.getBoolean("uncaught")));
    }

    private static String describeFilters(EndpointTypes.ExceptionFilters filters) {
        List<String> choices = new ArrayList<>();
        Arrays.stream(filters.user).forEach(filter -> choices.add(filter + " (chosen by the user)"));
        Arrays.stream(filters.mcp).forEach(filter -> choices.add(filter + " (chosen by an agent)"));
        return "Exceptions at which threads stop: " + (choices.isEmpty() ? "none" : String.join(", ", choices));
    }

    /**
     * Reports the breakpoints that were set when a program was started.
     */
    static void addReport(TextBuilder text, EndpointTypes.BreakpointInfo[] breakpoints) {
        if (breakpoints.length > 0) {
            text.add("Breakpoints:");
            text.addList(Arrays.stream(breakpoints).map(BreakpointTools::describeWithState).collect(Collectors.toList()), MAX_LAUNCH_SIZE,
                    ", see list_breakpoints");
        }
    }

    private static String describeWithState(EndpointTypes.BreakpointInfo breakpoint) {
        StringBuilder text = new StringBuilder(describe(breakpoint));
        if (breakpoint.requestedLine != null) {
            text.append(String.format(", moved there because line %d has no code", breakpoint.requestedLine));
        }
        if (breakpoint.hint != null) {
            text.append(". ").append(Text.oneLine(breakpoint.hint, MAX_HINT_BYTES));
        } else if ("pending".equals(breakpoint.state)) {
            text.append(", waiting until the program loads the class");
        }
        return text.toString();
    }

    private static String describe(EndpointTypes.BreakpointInfo breakpoint) {
        return String.format("%d at %s (%s)", breakpoint.id, StopReport.describePlace(breakpoint.path, breakpoint.line), describeSettings(breakpoint));
    }

    /**
     * Describes who set a breakpoint, and what makes it special.
     */
    static String describeSettings(EndpointTypes.BreakpointInfo breakpoint) {
        StringBuilder text = new StringBuilder(describeOwner(breakpoint));
        if (breakpoint.condition != null) {
            text.append(", condition: ").append(Text.oneLine(breakpoint.condition, MAX_SETTING_BYTES));
        }
        if (breakpoint.hitCount != null) {
            text.append(", stops once at hit number ").append(breakpoint.hitCount);
        }
        if (breakpoint.logMessage != null) {
            text.append(", only prints: ").append(Text.oneLine(breakpoint.logMessage, MAX_SETTING_BYTES));
        }
        return text.toString();
    }

    static String describeOwner(EndpointTypes.BreakpointInfo breakpoint) {
        return "set by " + ("user".equals(breakpoint.owner) ? "the user" : StopReport.describeAgent(breakpoint.label, breakpoint.mine));
    }
}
