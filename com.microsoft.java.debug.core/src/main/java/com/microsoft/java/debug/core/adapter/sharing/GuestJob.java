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
import java.util.concurrent.atomic.AtomicBoolean;

import com.microsoft.java.debug.core.protocol.Messages;

/**
 * Work for a guest that takes its turn among the requests of the primary client.
 */
final class GuestJob extends Messages.Request {
    /**
     * The answer for the guest. It is completed on a thread of the {@link GuestExecutor}, so whoever waits for it can't hold up the session.
     */
    final CompletableFuture<Object> result = new CompletableFuture<>();
    /** Work of the session itself, which must be done even if it has to wait long or the session is over. */
    final boolean internal;
    private final Work work;
    private final AtomicBoolean taken = new AtomicBoolean();

    GuestJob(String name, boolean internal, Work work) {
        super(name, null);
        this.internal = internal;
        this.work = work;
    }

    /**
     * Claims the right to run or to give up the job. Only the first caller gets it.
     */
    boolean take() {
        return !result.isDone() && taken.compareAndSet(false, true);
    }

    CompletableFuture<Object> start() throws GuestException {
        return work.start();
    }

    /** Gives up the job if it did not start yet. */
    void abandon(GuestException reason) {
        if (take()) {
            finish(null, reason);
        }
    }

    void finish(Object value, Throwable error) {
        GuestExecutor.execute(() -> {
            if (error == null) {
                result.complete(value);
            } else {
                result.completeExceptionally(error);
            }
        });
    }

    interface Work {
        /**
         * Runs on the request thread of the session. It may return before the work is done if that goes on elsewhere.
         */
        CompletableFuture<Object> start() throws GuestException;
    }
}
