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

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.LongPredicate;

import com.microsoft.java.debug.core.protocol.Events.StoppedEvent;

/**
 * Knows which threads are stopped, why, and who caused it. It follows the events and responses that the primary client gets,
 * so a thread that is only suspended for a moment, for example to evaluate a breakpoint condition, is not stopped here.
 *
 * <p>It is guarded by the lock of the session.</p>
 */
final class StopTracker {
    private final Map<Long, Stop> stopsByThread = new LinkedHashMap<>();
    /** The stop that suspended the whole program, if there is one. */
    private Stop programStop;
    private final Set<Long> resumedSinceProgramStop = new HashSet<>();
    /** Who asked for the step that is under way in a thread. */
    private final Map<Long, Stepper> steppers = new HashMap<>();
    private final Map<Long, Guest> pausers = new HashMap<>();
    /** The threads that guests continued, and that did not stop since. */
    private final Set<Long> continuedByGuests = new HashSet<>();
    private final List<Waiter> waiters = new ArrayList<>();
    private long lastStopId;
    private final LongPredicate isStepPending;

    /**
     * Constructor.
     *
     * @param isStepPending whether a step has begun in a thread that is not finished yet
     */
    StopTracker(LongPredicate isStepPending) {
        this.isStepPending = isStepPending;
    }

    /**
     * Records a stop before the primary client hears of it. Guests see it after {@link #publish(Stop)} only. If they saw it at once,
     * a quick guest could continue the thread before the primary client knows that it stopped.
     */
    Stop record(StoppedEvent event, Cause cause) {
        continuedByGuests.remove(event.threadId);
        Stop current = stopsByThread.get(event.threadId);
        if (current != null) {
            // Another breakpoint at the same place, or another client that paused a stopped thread. The thread did not run in between.
            current.cause.add(cause);
            current.allThreadsStopped |= event.allThreadsStopped;
        } else {
            current = new Stop(++lastStopId, event, cause);
            stopsByThread.put(event.threadId, current);
        }
        if (event.allThreadsStopped) {
            programStop = current;
            resumedSinceProgramStop.clear();
            continuedByGuests.clear();
        }
        return current;
    }

    /**
     * Makes a recorded stop visible to guests.
     *
     * @return the waiters that were waiting for it
     */
    List<Waiter> publish(Stop stop) {
        List<Waiter> satisfied = new ArrayList<>();
        if (stopsByThread.get(stop.threadId) != stop) {
            // The primary client was quick, the thread is running again.
            return satisfied;
        }
        stop.published = true;
        for (Waiter waiter : new ArrayList<>(waiters)) {
            if (waiter.accepts(stop)) {
                satisfied.add(waiter);
                waiters.remove(waiter);
            }
        }
        return satisfied;
    }

    /**
     * Gets the current stop of a thread, or null if it is running as far as guests know.
     */
    Stop get(long threadId) {
        Stop stop = stopsByThread.get(threadId);
        if (stop == null && programStop != null && !resumedSinceProgramStop.contains(threadId)) {
            stop = programStop;
        }
        return stop != null && stop.published ? stop : null;
    }

    /**
     * Whether a thread has stopped, even if guests don't see that yet.
     */
    boolean isStopped(long threadId) {
        return stopsByThread.containsKey(threadId) || programStop != null && !resumedSinceProgramStop.contains(threadId);
    }

    /**
     * Whether somebody is interested in the stop of another thread.
     */
    boolean isNeededElsewhere(long threadId) {
        return stopsByThread.values().stream().anyMatch(stop -> stop.threadId != threadId && !stop.cause.isAbandoned());
    }

    /**
     * Whether another thread is stopped because of the user.
     */
    boolean isUserStoppedElsewhere(long threadId) {
        for (Stop stop : stopsByThread.values()) {
            if (stop.threadId != threadId && stop.cause.isByUser()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Notes that the user wants the stopped threads to stay where they are, whoever stopped them.
     *
     * @param exceptThreadId a thread to which that does not apply, or null
     */
    void keepForUser(Long exceptThreadId) {
        for (Stop stop : stopsByThread.values()) {
            if (exceptThreadId == null || stop.threadId != exceptThreadId) {
                stop.cause.add(Cause.user());
            }
        }
    }

    /** The stops that guests know, the oldest first. */
    List<Stop> getAll() {
        List<Stop> result = new ArrayList<>();
        for (Stop stop : stopsByThread.values()) {
            if (stop.published) {
                result.add(stop);
            }
        }
        return result;
    }

    void resumed(long threadId, boolean allThreads) {
        if (allThreads) {
            stopsByThread.clear();
            new ArrayList<>(steppers.keySet()).forEach(this::forgetFinishedStep);
            pausers.clear();
            programStop = null;
            resumedSinceProgramStop.clear();
            continuedByGuests.clear();
        } else {
            stopsByThread.remove(threadId);
            forgetFinishedStep(threadId);
            pausers.remove(threadId);
            continuedByGuests.remove(threadId);
            if (programStop != null) {
                resumedSinceProgramStop.add(threadId);
            }
        }
    }

    /**
     * Notes that a guest continued one thread. The primary client may not know that yet.
     */
    void continuedByGuest(long threadId) {
        continuedByGuests.add(threadId);
    }

    boolean isContinuedByGuest(long threadId) {
        return continuedByGuests.contains(threadId);
    }

    void threadEnded(long threadId) {
        resumed(threadId, false);
        steppers.remove(threadId);
    }

    /**
     * Remembers who started a step.
     *
     * @param guest the guest, or null for the primary client
     */
    void stepStarted(long threadId, Guest guest, String label) {
        steppers.put(threadId, new Stepper(guest, label));
    }

    /**
     * Gets who started the step that was under way in a thread when it stopped.
     */
    Stepper takeStepper(long threadId) {
        Stepper stepper = steppers.get(threadId);
        forgetFinishedStep(threadId);
        return stepper;
    }

    /**
     * Forgets who started a step, unless it is a guest's that was only interrupted, for example by a pause. That one goes on when the thread does,
     * and its end must not be taken for the user's.
     */
    private void forgetFinishedStep(long threadId) {
        steppers.computeIfPresent(threadId, (id, stepper) -> stepper.guest != null && isStepPending.test(id) ? stepper : null);
    }

    void pauseRequested(long threadId, Guest guest) {
        pausers.put(threadId, guest);
    }

    Guest removePauser(long threadId) {
        return pausers.remove(threadId);
    }

    long getLastStopId() {
        return lastStopId;
    }

    /**
     * Finds a stop that a waiter would accept, the most recent one first.
     */
    Stop findFor(Waiter waiter) {
        if (waiter.threadId != null) {
            Stop stop = get(waiter.threadId);
            return stop != null && waiter.accepts(stop) ? stop : null;
        }
        Stop latest = null;
        for (Stop stop : getAll()) {
            if (waiter.accepts(stop) && (latest == null || stop.stopId > latest.stopId)) {
                latest = stop;
            }
        }
        return latest;
    }

    void addWaiter(Waiter waiter) {
        waiters.add(waiter);
    }

    void removeWaiter(Waiter waiter) {
        waiters.remove(waiter);
    }

    /**
     * Removes the waiters that wait for a certain thread only.
     */
    List<Waiter> removeWaitersFor(long threadId) {
        List<Waiter> result = new ArrayList<>();
        for (Waiter waiter : new ArrayList<>(waiters)) {
            if (waiter.threadId != null && waiter.threadId == threadId) {
                result.add(waiter);
                waiters.remove(waiter);
            }
        }
        return result;
    }

    List<Waiter> removeWaiters(Guest guest) {
        List<Waiter> result = new ArrayList<>();
        for (Waiter waiter : new ArrayList<>(waiters)) {
            if (waiter.guest == guest) {
                result.add(waiter);
                waiters.remove(waiter);
            }
        }
        return result;
    }

    List<Waiter> removeAllWaiters() {
        List<Waiter> result = new ArrayList<>(waiters);
        waiters.clear();
        return result;
    }

    /** Who made a thread stop. */
    static final class Cause {
        private boolean byUser;
        private final Set<Guest> guests = new LinkedHashSet<>();
        private String label;

        static Cause user() {
            Cause cause = new Cause();
            cause.byUser = true;
            return cause;
        }

        static Cause guests(Collection<Guest> guests, String label) {
            Cause cause = new Cause();
            cause.guests.addAll(guests);
            cause.label = label;
            return cause;
        }

        void add(Cause other) {
            byUser |= other.byUser;
            guests.addAll(other.guests);
            if (label == null) {
                label = other.label;
            }
        }

        boolean isByUser() {
            return byUser;
        }

        String getLabel() {
            return byUser ? null : label;
        }

        /**
         * Takes a guest that leaves out of the cause.
         *
         * @return true if nobody else who is still there has a part in it
         */
        boolean removeGuest(Guest guest) {
            return guests.remove(guest) && isAbandoned();
        }

        /**
         * Whether nobody is left who is interested in the stop.
         */
        boolean isAbandoned() {
            return !byUser && guests.stream().allMatch(Guest::hasLeft);
        }
    }

    static final class Stop {
        final long stopId;
        final long threadId;
        final String reason;
        final String description;
        final String text;
        final int[] hitBreakpointIds;
        final Cause cause;
        private boolean allThreadsStopped;
        private boolean published;

        private Stop(long stopId, StoppedEvent event, Cause cause) {
            this.stopId = stopId;
            this.threadId = event.threadId;
            this.reason = event.reason;
            this.description = event.description;
            this.text = event.text;
            this.hitBreakpointIds = event.hitBreakpointIds == null ? new int[0] : event.hitBreakpointIds;
            this.cause = cause;
            this.allThreadsStopped = event.allThreadsStopped;
        }

        boolean isAllThreadsStopped() {
            return allThreadsStopped;
        }
    }

    static final class Stepper {
        final Guest guest;
        final String label;

        private Stepper(Guest guest, String label) {
            this.guest = guest;
            this.label = label;
        }
    }

    interface ThreadFilter {
        boolean accepts(long threadId);
    }

    /** A guest that waits for a stop. */
    static final class Waiter {
        final CompletableFuture<Object> result = new CompletableFuture<>();
        private final Guest guest;
        private final Long threadId;
        private final long afterStopId;
        private final ThreadFilter filter;

        /**
         * Constructor.
         *
         * @param threadId    the thread to wait for, or null for any thread that the filter accepts
         * @param afterStopId only later stops count
         */
        Waiter(Guest guest, Long threadId, long afterStopId, ThreadFilter filter) {
            this.guest = guest;
            this.threadId = threadId;
            this.afterStopId = afterStopId;
            this.filter = filter;
        }

        private boolean accepts(Stop candidate) {
            if (candidate.stopId <= afterStopId) {
                return false;
            }
            if (threadId != null) {
                return threadId == candidate.threadId || candidate.allThreadsStopped;
            }
            return filter.accepts(candidate.threadId);
        }
    }
}
