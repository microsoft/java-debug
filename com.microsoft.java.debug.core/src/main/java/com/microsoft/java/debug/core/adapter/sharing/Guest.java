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

import java.util.concurrent.CompletableFuture;

import com.google.gson.JsonObject;

/**
 * Somebody who takes part in the debug session of another client. None of the methods blocks, and none throws: a failure is in the returned
 * future, as a {@link GuestException}.
 */
public final class Guest {
    private final SharedSession session;
    private final String name;
    /** Whether the user has been told that this guest is here. It is used by the request thread of the session only. */
    private boolean introduced;
    private volatile boolean left;

    Guest(SharedSession session, String name) {
        this.session = session;
        this.name = name;
    }

    public SharedSession getSession() {
        return session;
    }

    public String getName() {
        return name;
    }

    /**
     * Carries out an operation, for example "evaluate" or "continue".
     *
     * @return the body of the answer, which can be written with JsonUtils
     */
    public CompletableFuture<Object> request(String operation, JsonObject arguments) {
        return session.request(this, String.valueOf(operation), arguments);
    }

    /**
     * Starts the program of a session that has no primary client. Whoever does it owns the session.
     *
     * @param command      "launch" or "attach"
     * @param dapArguments the complete arguments of that DAP request
     * @param options      what to set up before the program runs: "breakpoints", "caught", "uncaught" and "label"
     * @return the breakpoints that were set
     */
    public CompletableFuture<Object> start(String command, JsonObject dapArguments, JsonObject options) {
        return session.start(this, command, dapArguments, options);
    }

    /**
     * Ends a session that this guest started. A launched program is terminated, an attached one goes on without the debugger.
     */
    public CompletableFuture<Object> end() {
        return session.end(this);
    }

    /**
     * Leaves the session and undoes what would get in the way of others: breakpoints and claims go away, and threads that stand still because of
     * this guest continue. A session that this guest started ends. It can be called more than once.
     */
    public CompletableFuture<Void> leave() {
        return session.leave(this);
    }

    boolean hasLeft() {
        return left;
    }

    /**
     * Notes that the guest is gone.
     *
     * @return false if it was gone already
     */
    synchronized boolean markLeft() {
        boolean first = !left;
        left = true;
        return first;
    }

    /**
     * Notes that the user knows about this guest.
     *
     * @return false if the user knew already
     */
    boolean introduce() {
        boolean first = !introduced;
        introduced = true;
        return first;
    }

    boolean isIntroduced() {
        return introduced;
    }
}
