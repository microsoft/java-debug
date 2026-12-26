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
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * Finds the debug session that a tool call is about.
 */
final class Sessions {
    private static final long LIST_TIMEOUT_MS = 5_000;
    /** For a debugger that did not answer the last time, if there is another one. A call can't wait for it again and again. */
    private static final long SHORT_LIST_TIMEOUT_MS = 1_000;
    private static final int MAX_LIST_SIZE = 7_000;
    private static final int MAX_FAILURE_BYTES = 300;
    static final String NO_PROGRAM = "No program is being debugged right now. That is normal until somebody starts one: use launch, or ask the user to press "
            + "F5 in VS Code.";

    private final EndpointDirectory endpoints;

    Sessions(EndpointDirectory endpoints) {
        this.endpoints = endpoints;
    }

    /**
     * Creates the schema of a tool that is about one session.
     */
    static Schema createSchema() {
        return new Schema().string("sessionId", "Id of the debug session. Can be left out if only one is running.");
    }

    /**
     * Gets the sessions of all debuggers that belong to the working folder, with those that ended a short time ago.
     *
     * @param missing gets a line for each debugger that can't be asked at the moment
     */
    List<Session> list(List<String> missing) throws ToolException, InterruptedException {
        List<Session> sessions = new ArrayList<>();
        List<EndpointConnection> connections = endpoints.connect();
        EndpointException failure = null;
        for (EndpointConnection connection : connections) {
            long timeoutMs = connection.isSilent() && connections.size() > 1 ? SHORT_LIST_TIMEOUT_MS : LIST_TIMEOUT_MS;
            try {
                for (EndpointTypes.SessionInfo info : connection.request(EndpointTypes.SessionList.class, timeoutMs, "listSessions").sessions) {
                    sessions.add(new Session(connection, info));
                }
                connection.setSilent(false);
            } catch (EndpointException e) {
                // It only matters if there is no other debugger, for example because the window was reloaded a moment ago.
                failure = e;
                connection.setSilent(e.getCode().equals(EndpointException.NO_ANSWER));
                missing.add(String.format("Those of the VS Code window with %s are missing. %s", connection.describeFolders(),
                        Text.oneLine(e.getReason(), MAX_FAILURE_BYTES)));
            }
        }
        if (sessions.isEmpty() && failure != null) {
            throw failure;
        }
        return sessions;
    }

    /**
     * Finds the session for a tool that inspects or controls the program.
     */
    Session find(Arguments arguments) throws ToolException, InterruptedException {
        return choose(arguments, session -> !session.hasEnded() && session.info.inspectable);
    }

    /**
     * Finds the session for a tool that also works if the program runs without debugging.
     */
    Session findAny(Arguments arguments) throws ToolException, InterruptedException {
        return choose(arguments, session -> !session.hasEnded());
    }

    /**
     * Finds the session with the id in the arguments, no matter in which state it is, or else the only usable one.
     */
    private Session choose(Arguments arguments, Predicate<Session> isUsable) throws ToolException, InterruptedException {
        String sessionId = arguments.getString("sessionId");
        List<String> missing = new ArrayList<>();
        List<Session> sessions = list(missing);
        List<Session> matches = sessions.stream().filter(session -> sessionId == null ? isUsable.test(session) : sessionId.equals(session.info.sessionId))
                .collect(Collectors.toList());
        if (matches.size() == 1) {
            return matches.get(0);
        }

        TextBuilder text = new TextBuilder();
        if (matches.size() > 1) {
            text.add("There are several debug sessions. Pass the sessionId of the one you mean:");
        } else if (sessions.isEmpty()) {
            text.add((sessionId == null ? "" : "There is no debug session " + Text.quote(sessionId) + " any more. ") + NO_PROGRAM);
        } else {
            text.add((sessionId == null ? NO_PROGRAM : "There is no debug session " + Text.quote(sessionId) + ".") + " These sessions are known:");
        }
        throw new ToolException(addList(text, sessions, missing).toString());
    }

    static TextBuilder addList(TextBuilder text, List<Session> sessions, List<String> missing) {
        text.addList(sessions.stream().map(Session::describe).collect(Collectors.toList()), MAX_LIST_SIZE, "");
        missing.forEach(text::add);
        return text;
    }
}
