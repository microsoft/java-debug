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

import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;

import com.google.gson.JsonObject;
import com.microsoft.java.debug.core.adapter.DebugAdapter;
import com.microsoft.java.debug.core.protocol.Messages;
import com.microsoft.java.debug.core.protocol.Requests.Command;
import com.sun.jdi.ObjectCollectedException;
import com.sun.jdi.VMDisconnectedException;

/**
 * Sends requests of guests to the debug adapter, in the same form as those of the primary client.
 */
final class AdapterClient {
    private static final ThreadLocal<Boolean> ACTIVE = new ThreadLocal<>();

    private final DebugAdapter adapter;

    AdapterClient(DebugAdapter adapter) {
        this.adapter = adapter;
    }

    /**
     * Whether the current thread handles a request that did not come from the primary client.
     */
    static boolean isActive() {
        return ACTIVE.get() != null;
    }

    /**
     * Sends a request that has a body in its answer.
     *
     * @param errorCode the code of the {@link GuestException} if the debug adapter refuses
     */
    <T> T call(Command command, JsonObject arguments, Class<T> bodyType, String errorCode) throws GuestException {
        Object body = call(command, arguments, errorCode).body;
        if (!bodyType.isInstance(body)) {
            // Once the program has ended, the debug adapter answers everything with an empty success.
            throw SharedSession.createEndedException();
        }
        return bodyType.cast(body);
    }

    Messages.Response call(Command command, JsonObject arguments, String errorCode) throws GuestException {
        Messages.Response response;
        ACTIVE.set(true);
        try {
            response = adapter.dispatchRequest(new Messages.Request(command.getName(), arguments)).join();
        } catch (RuntimeException | Error e) {
            throw toGuestException(e, errorCode);
        } finally {
            ACTIVE.remove();
        }
        if (!response.success) {
            throw new GuestException(errorCode, response.message);
        }
        return response;
    }

    /**
     * Does something with the debug session that is not a request, but is not the wish of the primary client either.
     */
    void run(Runnable work) {
        ACTIVE.set(true);
        try {
            work.run();
        } finally {
            ACTIVE.remove();
        }
    }

    /**
     * Turns any failure into one that a guest understands.
     *
     * @param errorCode the code if the failure has no better one
     */
    static GuestException toGuestException(Throwable error, String errorCode) {
        Throwable cause = error;
        while ((cause instanceof CompletionException || cause instanceof ExecutionException) && cause.getCause() != null) {
            cause = cause.getCause();
        }
        if (cause instanceof GuestException) {
            return (GuestException) cause;
        }
        for (Throwable reason = cause; reason != null; reason = reason.getCause()) {
            if (reason instanceof VMDisconnectedException) {
                return SharedSession.createEndedException();
            }
        }
        if (cause instanceof ObjectCollectedException) {
            return new GuestException(GuestException.NO_SUCH_THREAD, "The thread or the object no longer exists in the program.", cause);
        }
        return new GuestException(errorCode, cause.getMessage() != null ? cause.getMessage() : cause.toString(), cause);
    }
}
