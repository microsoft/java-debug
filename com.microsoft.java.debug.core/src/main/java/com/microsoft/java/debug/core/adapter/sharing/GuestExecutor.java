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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.logging.Logger;

import com.microsoft.java.debug.core.Configuration;

/**
 * Threads for whatever must not hold up a debug session: answers to guests, timers, and code that runs in the program for a guest.
 */
final class GuestExecutor {
    private static final Logger logger = Logger.getLogger(Configuration.LOGGER_NAME);
    private static final AtomicInteger THREAD_COUNT = new AtomicInteger();
    private static final ExecutorService POOL = Executors.newCachedThreadPool(GuestExecutor::createNumberedThread);
    private static final ScheduledThreadPoolExecutor TIMER = createTimer();

    private GuestExecutor() {
    }

    static void execute(Runnable task) {
        POOL.execute(() -> {
            try {
                task.run();
            } catch (RuntimeException | Error e) {
                logger.log(Level.WARNING, "Work for a guest of a debug session failed: " + e, e);
            }
        });
    }

    static Future<?> schedule(Runnable task, long delayMillis) {
        return TIMER.schedule(() -> execute(task), delayMillis, TimeUnit.MILLISECONDS);
    }

    static CompletableFuture<Void> delay(long millis) {
        CompletableFuture<Void> future = new CompletableFuture<>();
        schedule(() -> future.complete(null), millis);
        return future;
    }

    private static ScheduledThreadPoolExecutor createTimer() {
        ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1, task -> createThread(task, "Java Debug Guest Timer"));
        timer.setRemoveOnCancelPolicy(true);
        return timer;
    }

    private static Thread createNumberedThread(Runnable task) {
        return createThread(task, "Java Debug Guest-" + THREAD_COUNT.incrementAndGet());
    }

    private static Thread createThread(Runnable task, String name) {
        Thread thread = new Thread(task, name);
        thread.setDaemon(true);
        return thread;
    }
}
