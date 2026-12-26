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
import java.util.stream.Collectors;

/**
 * The tools for whole debug sessions: to find, start and end them, and to see what the program does and prints.
 */
final class SessionTools {
    private static final String PROJECT_NAME = "Name of the Java project, for example the artifactId of a Maven project.";

    /** The project is compiled first, which can take minutes. */
    private static final long LAUNCH_TIMEOUT_MS = 600_000;
    private static final long ATTACH_TIMEOUT_MS = 60_000;
    private static final int DEFAULT_WAIT_SECONDS = 30;
    /** Enough to see that a program fails at once. */
    private static final int SHORT_WAIT_SECONDS = 2;
    private static final int MAX_REFUSAL_BYTES = 1_000;
    private static final int MAX_REFUSALS_SIZE = 7_000;
    private static final int MAX_OUTPUT_CHARS = 9_000;
    private static final int MAX_OUTPUT_SIZE = 9_300;

    private final EndpointDirectory endpoints;
    private final Sessions sessions;
    private final WorkingFolder workingFolder;

    SessionTools(EndpointDirectory endpoints, Sessions sessions, WorkingFolder workingFolder) {
        this.endpoints = endpoints;
        this.sessions = sessions;
        this.workingFolder = workingFolder;
    }

    List<Tool> create() {
        return Arrays.asList(
                new Tool("get_state",
                        "Shows what the program that is being debugged does right now. Call this first. If a thread is stopped, you get a stop report: why "
                        + "and where it stopped, the source lines, the variables, and the other stopped threads. If several are stopped, it is about the "
                        + "latest one. Call wait_for_stop with a threadId to get the report about another one.",
                        Sessions.createSchema(),
                        this::getState).readOnly(),
                new Tool("list_sessions",
                        "Lists the debug sessions with their ids: which program, who started it, and what it is doing. Use it if there may be several, or to "
                        + "find one that has just ended.",
                        new Schema(),
                        this::listSessions).readOnly(),
                new Tool("launch",
                        "Compiles a Java program of the project that is open in VS Code, starts it under the debugger, and waits until it stops at a "
                        + "breakpoint or ends. Use it if the user has not started the program. You get a stop report, or the exit code with the output. The "
                        + "program is terminated by end_session, or when this conversation ends.",
                        addExceptions(BreakpointTools.addList(new Schema()
                                .string("mainClass", "Full name of the class with the main method, for example com.example.App. Can be left out if there is "
                                        + "only one.")
                                .string("projectName", PROJECT_NAME + " Only needed if several projects have this class, or several VS Code windows are open.")
                                .string("args", "Arguments of the program, in one string as on a command line. One with spaces needs double quotes.")
                                .string("vmArgs", "Arguments of the JVM, in one string, for example -Xmx1g -Dkey=value.")
                                .string("cwd", "Folder in which the program runs. Default: the folder that is open in VS Code.")
                                .stringMap("env", "Environment variables to add.")
                                .flag("stopOnEntry", "Stop at the first line of the main method.")))
                                .flag("build", "Compile what has changed first. Default: true.")
                                .integer("waitSeconds", "How long to wait until the program stops or ends: 0 to 100. Default: 30, or 2 if nothing could stop "
                                        + "it."),
                        this::launch),
                new Tool("attach",
                        "Connects the debugger to a Java program that is running already and has a debug port (JDWP), for example a server. Only one "
                        + "debugger can be connected at a time, so look at list_sessions first. The program goes on running.",
                        addExceptions(BreakpointTools.addList(new Schema()
                                .integer("port", "The debug port of the program.")
                                .string("host", "The computer on which it runs. Default: localhost.")
                                .string("projectName", PROJECT_NAME + " It has the source code. Only needed if several projects have the same classes.")))
                                .require("port"),
                        this::attach),
                new Tool("end_session",
                        "Ends a debug session that you started: terminates a launched program, or disconnects from one that you attached to, which then goes "
                        + "on running. Sessions of the user can't be ended.",
                        new Schema().string("sessionId", "Id of the debug session.").require("sessionId"),
                        this::endSession).destructive(),
                new Tool("get_output",
                        "Shows what the program printed to stdout (lines with out|) and stderr (err|), and what the debugger printed, for example for "
                        + "breakpoints with a logMessage (log|). This also works for a few minutes after the program has ended.",
                        Sessions.createSchema()
                                .integer("cursor", "Where to start. Each result has the cursor for the next call, which then shows only what is new. Without "
                                        + "it you get the end of the output.")
                                .integer("maxChars", "How many characters to show. Default and limit: " + MAX_OUTPUT_CHARS + "."),
                        this::getOutput).readOnly());
    }

    private static Schema addExceptions(Schema schema) {
        return schema.flag("breakOnUncaught", "Stop when an exception is thrown that the program does not catch.")
                .flag("breakOnCaught", "Stop when an exception is thrown that the program catches. There can be a lot of them.");
    }

    private String getState(Arguments arguments) throws ToolException, InterruptedException {
        Session session = sessions.findAny(arguments);
        TextBuilder text = new TextBuilder().add("Session " + session.describe());
        EndpointTypes.StopInfo[] stops = session.info.stoppedThreads;
        if (session.hasEnded()) {
            Waiting.addEnd(text, session, session.info.exitCode);
        } else if (stops.length > 0) {
            EndpointTypes.StopInfo latest = Arrays.stream(stops).max(Comparator.comparingLong(stop -> stop.stopId)).get();
            new StopReport(session, stops).add(text, latest);
        } else if (session.info.inspectable) {
            text.add("No thread is stopped. To look into the program, set a breakpoint and call wait_for_stop, or pause a thread from list_threads.");
        }
        return text.toString();
    }

    private String listSessions(Arguments arguments) throws ToolException, InterruptedException {
        List<String> missing = new ArrayList<>();
        List<Session> list = sessions.list(missing);
        TextBuilder text = new TextBuilder().add(list.isEmpty() ? Sessions.NO_PROGRAM : "Debug sessions:");
        return Sessions.addList(text, list, missing).toString();
    }

    private String launch(Arguments arguments) throws ToolException, InterruptedException {
        List<EndpointTypes.NewBreakpoint> breakpoints = BreakpointTools.readList(arguments, workingFolder);
        Boolean stopOnEntry = arguments.getBoolean("stopOnEntry");
        Boolean uncaught = arguments.getBoolean("breakOnUncaught");
        Boolean caught = arguments.getBoolean("breakOnCaught");
        String cwd = arguments.getString("cwd");
        boolean canStop = breakpoints.stream().anyMatch(breakpoint -> breakpoint.logMessage == null) || Boolean.TRUE.equals(stopOnEntry)
                || Boolean.TRUE.equals(uncaught) || Boolean.TRUE.equals(caught);
        int seconds = Waiting.getSeconds(arguments, "waitSeconds", canStop ? DEFAULT_WAIT_SECONDS : SHORT_WAIT_SECONDS);

        String projectName = arguments.getString("projectName");
        Start started = start(projectName, LAUNCH_TIMEOUT_MS, "launch",
                "mainClass", arguments.getString("mainClass"), "projectName", projectName, "args", arguments.getString("args"),
                "vmArgs", arguments.getString("vmArgs"), "cwd", cwd == null ? null : workingFolder.resolve(cwd), "env", arguments.getStringMap("env"),
                "stopOnEntry", stopOnEntry, "build", arguments.getBoolean("build"), "breakpoints", breakpoints,
                "label", arguments.getString("label"), "caught", caught, "uncaught", uncaught);
        Session session = started.session;
        TextBuilder text = new TextBuilder().add(String.format("Started %s as session %s.", session.describeProgram(), session.info.sessionId));
        BreakpointTools.addReport(text, started.breakpoints);
        text.add("");
        Waiting.addReport(text, session, null, 0, seconds, null);
        return text.toString();
    }

    private String attach(Arguments arguments) throws ToolException, InterruptedException {
        List<EndpointTypes.NewBreakpoint> breakpoints = BreakpointTools.readList(arguments, workingFolder);
        String projectName = arguments.getString("projectName");
        Start started = start(projectName, ATTACH_TIMEOUT_MS, "attach",
                "hostName", arguments.getString("host"), "port", arguments.getLong("port"), "projectName", projectName,
                "breakpoints", breakpoints, "label", arguments.getString("label"), "caught", arguments.getBoolean("breakOnCaught"),
                "uncaught", arguments.getBoolean("breakOnUncaught"));
        Session session = started.session;
        TextBuilder text = new TextBuilder().add(String.format("Attached to %s as session %s. The program goes on running.", session.describeProgram(),
                session.info.sessionId));
        BreakpointTools.addReport(text, started.breakpoints);
        return text.toString();
    }

    /**
     * Starts a session in the nearest window. If that window does not have the project, the others are asked too.
     *
     * @param projectName the project that the caller wants, or null
     * @param arguments   names and values in turn
     */
    private Start start(String projectName, long timeoutMs, String command, Object... arguments) throws ToolException, InterruptedException {
        List<EndpointConnection> connections = endpoints.connect();
        List<String> refusals = new ArrayList<>();
        for (EndpointConnection connection : connections) {
            try {
                return new Start(connection, connection.request(EndpointTypes.StartedSession.class, timeoutMs, command, arguments));
            } catch (EndpointException e) {
                if (connections.size() > 1 && e.getCode().equals(EndpointException.NO_SUCH_PROJECT)) {
                    refusals.add(connection.describeFolders() + ": " + Text.oneLine(e.getReason(), MAX_REFUSAL_BYTES));
                } else if (connections.size() > 1 && projectName == null && List.of("invalidRequest", "ambiguous").contains(e.getCode())) {
                    // The others are not asked, because what they have can fit by chance, but be another program.
                    throw new ToolException(String.format("%s\nOnly the VS Code window with %s was asked. There are others, with %s. To use one of them, pass "
                            + "the projectName of a project there.", e.getMessage(), connection.describeFolders(), connections.stream().skip(1)
                                    .map(EndpointConnection::describeFolders).collect(Collectors.joining(" and "))));
                } else {
                    throw e;
                }
            }
        }
        throw new ToolException(new TextBuilder().add("No VS Code window has this project:").addList(refusals, MAX_REFUSALS_SIZE, "")
                .add(EndpointException.PROJECT_ADVICE).toString());
    }

    private static final class Start {
        final Session session;
        final EndpointTypes.BreakpointInfo[] breakpoints;

        Start(EndpointConnection connection, EndpointTypes.StartedSession answer) {
            session = new Session(connection, answer.session);
            breakpoints = answer.breakpoints;
        }
    }

    private String endSession(Arguments arguments) throws ToolException, InterruptedException {
        Session session = sessions.find(arguments);
        EndpointTypes.EndedSession ended = session.request(EndpointTypes.EndedSession.class, "endSession");
        return String.format("Session %s has ended. The program %s.", session.info.sessionId,
                "detached".equals(ended.how) ? "goes on running" : "was terminated");
    }

    private String getOutput(Arguments arguments) throws ToolException, InterruptedException {
        Long cursor = arguments.getLong("cursor");
        int maxChars = Math.min(arguments.getInt("maxChars", MAX_OUTPUT_CHARS, 1), MAX_OUTPUT_CHARS);
        TextBuilder text = new TextBuilder();
        long next = OutputReport.add(text, sessions.findAny(arguments), cursor, maxChars, MAX_OUTPUT_SIZE);
        return text.add(String.format("(To see what comes after this, pass cursor=%d.)", next)).toString();
    }
}
