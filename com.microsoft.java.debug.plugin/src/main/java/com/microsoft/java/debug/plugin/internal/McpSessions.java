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

package com.microsoft.java.debug.plugin.internal;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import com.google.gson.JsonObject;
import com.microsoft.java.debug.core.adapter.sharing.Guest;
import com.microsoft.java.debug.core.adapter.sharing.SharedProtocolServer;
import com.microsoft.java.debug.core.adapter.sharing.SharedSession;
import com.microsoft.java.debug.core.adapter.sharing.SharedTypes;

/**
 * The debug sessions that clients of the {@link McpEndpoint} can see, and who takes part in them. A session stays for a while after its end, so
 * that its output and exit code can be read.
 */
final class McpSessions {
    private static final int MAX_ENDED = 5;
    private static final int KEEP_ENDED_MINUTES = 5;

    private final Map<String, Entry> entries = new LinkedHashMap<>();
    /** The ended ones among the entries, the oldest first. */
    private final Deque<String> endedIds = new ArrayDeque<>();
    /** One for each program that a client has started, done when its session has ended. */
    private final Set<CompletableFuture<Void>> startedPrograms = ConcurrentHashMap.newKeySet();
    private int lastNumber;

    /**
     * Adds a session that has just begun.
     */
    synchronized void add(SharedSession session) {
        createEntry(session);
    }

    private Entry createEntry(SharedSession session) {
        lastNumber++;
        Entry entry = new Entry(ProcessHandle.current().pid() + "-" + lastNumber, session);
        entries.put(entry.id, entry);
        session.onEnded(() -> keepForAWhile(entry));
        return entry;
    }

    private synchronized void keepForAWhile(Entry entry) {
        if ("unknown".equals(entry.session.describe(null).kind)) {
            // The DAP client left before it started a program.
            entries.remove(entry.id);
        }
        if (!entries.containsKey(entry.id)) {
            return;
        }
        endedIds.add(entry.id);
        if (endedIds.size() > MAX_ENDED) {
            entries.remove(endedIds.remove());
        }
        String id = entry.id;
        CompletableFuture.delayedExecutor(KEEP_ENDED_MINUTES, TimeUnit.MINUTES).execute(() -> remove(id));
    }

    private synchronized void remove(String id) {
        entries.remove(id);
        endedIds.remove(id);
    }

    /**
     * Describes all sessions. The client does not join them by asking for that.
     */
    synchronized List<SharedTypes.SessionInfo> describeAll(McpConnection client) {
        return entries.values().stream().map(entry -> describe(entry, client)).toList();
    }

    private synchronized SharedTypes.SessionInfo describe(Entry entry, McpConnection client) {
        SharedTypes.SessionInfo info = entry.session.describe(entry.guests.get(client));
        info.sessionId = entry.id;
        return info;
    }

    /**
     * Gets the guest through which a client works with a session. The client joins the session when it needs that for the first time.
     */
    synchronized Guest getGuest(String sessionId, McpConnection client) throws McpException {
        Entry entry = entries.get(sessionId);
        if (entry == null) {
            throw new McpException(McpException.NO_SUCH_SESSION, "There is no debug session '" + sessionId + "', or it ended a while ago.");
        }
        if (client.isClosed()) {
            // Nobody would let the guest leave again.
            throw new McpException(McpException.CANCELLED, "The connection has been closed.");
        }
        return entry.guests.computeIfAbsent(client, ignored -> entry.session.join(client.getName()));
    }

    /**
     * Starts a program for a client, in a session that has no DAP client.
     *
     * @param options the arguments of the client's request
     * @param answer  gets the answer to the request. The session ends if it is cancelled.
     */
    void start(McpConnection client, String command, JsonObject dapArguments, JsonObject options, CompletableFuture<Object> answer) {
        Entry entry;
        Guest guest;
        CompletableFuture<Object> started;
        synchronized (this) {
            if (answer.isDone() || client.isClosed()) {
                return;
            }
            entry = createEntry(SharedProtocolServer.createHeadless(JdtProviderContextFactory.createProviderContext()).getSession());
            CompletableFuture<Void> end = new CompletableFuture<>();
            startedPrograms.add(end);
            entry.session.onEnded(() -> {
                startedPrograms.remove(end);
                end.complete(null);
            });
            guest = entry.session.join(client.getName());
            entry.guests.put(client, guest);
            started = guest.start(command, dapArguments, options);
        }
        answer.whenComplete((body, error) -> {
            if (error != null) {
                remove(entry.id);
                guest.leave();
            }
        });
        started.whenComplete((body, error) -> {
            if (error != null) {
                answer.completeExceptionally(error);
                return;
            }
            Map<String, Object> answerBody = new LinkedHashMap<>();
            answerBody.put("sessionId", entry.id);
            answerBody.put("session", describe(entry, client));
            answerBody.put("breakpoints", ((Map<?, ?>) body).get("breakpoints"));
            answer.complete(answerBody);
        });
    }

    /**
     * Lets a client leave all sessions. That ends those it has started.
     */
    synchronized void leaveAll(McpConnection client) {
        for (Entry entry : entries.values()) {
            Guest guest = entry.guests.remove(client);
            if (guest != null) {
                guest.leave();
            }
        }
    }

    /**
     * Gets a future that is done when all programs that clients have started are gone, or run on without the debugger.
     */
    CompletableFuture<Void> whenStartedProgramsEnded() {
        return CompletableFuture.allOf(startedPrograms.toArray(new CompletableFuture[0]));
    }

    private static final class Entry {
        private final String id;
        private final SharedSession session;
        private final Map<McpConnection, Guest> guests = new HashMap<>();

        private Entry(String id, SharedSession session) {
            this.id = id;
            this.session = session;
        }
    }
}
