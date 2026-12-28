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
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;

import org.apache.commons.lang3.StringUtils;

import com.google.gson.JsonObject;
import com.microsoft.java.debug.core.DebugUtility;
import com.microsoft.java.debug.core.adapter.IDebugAdapterContext;
import com.microsoft.java.debug.core.adapter.IEvaluationProvider;
import com.microsoft.java.debug.core.adapter.ThreadCache;
import com.microsoft.java.debug.core.adapter.handler.ThreadsRequestHandler;
import com.microsoft.java.debug.core.protocol.Events;
import com.microsoft.java.debug.core.protocol.Requests.Command;
import com.microsoft.java.debug.core.protocol.Responses;
import com.microsoft.java.debug.core.protocol.Types;
import com.sun.jdi.IncompatibleThreadStateException;
import com.sun.jdi.ThreadReference;

/**
 * What guests do with threads: list, continue, step, pause and claim them, and wait until one stops.
 */
final class ThreadOperations {
    private static final int MAX_WAIT_MS = 600_000;
    private static final int MAX_CLAIM_SECONDS = 3_600;
    private static final long BREAKPOINT_REPORT_MS = 10;

    private final SharedSession session;

    ThreadOperations(SharedSession session) {
        this.session = session;
    }

    Object list(Guest viewer) throws GuestException {
        Types.Thread[] threads = session.adapter.call(Command.THREADS, new JsonObject(), Responses.ThreadsResponseBody.class,
                GuestException.INTERNAL_ERROR).threads;
        long now = System.currentTimeMillis();
        List<SharedTypes.ThreadInfo> infos = new ArrayList<>();
        synchronized (session.lock) {
            for (Types.Thread thread : threads) {
                StopTracker.Stop stop = session.stops.get(thread.id);
                SharedTypes.ThreadInfo info = new SharedTypes.ThreadInfo();
                info.threadId = thread.id;
                info.name = getName(thread);
                info.stop = stop == null ? null : session.describeStop(stop);
                if (session.isBusy(thread.id)) {
                    info.state = "evaluating";
                } else {
                    info.state = stop == null ? "running" : "stopped";
                }
                ThreadClaims.Claim claim = session.claims.get(thread.id);
                if (claim != null) {
                    info.claim = new SharedTypes.ClaimInfo();
                    info.claim.label = claim.label;
                    info.claim.mine = claim.guest == viewer;
                    info.claim.expiresInSeconds = claim.millisLeft(now) / 1000;
                }
                infos.add(info);
            }
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("suspendAllThreads", session.suspendsAllThreads());
        body.put("threads", infos);
        return body;
    }

    /** The threads response decorates the name for the call stack view of the client. */
    private String getName(Types.Thread thread) {
        String name = session.context.getThreadCache().getThreadName(thread.id);
        return StringUtils.isBlank(name) ? StringUtils.removeEnd(StringUtils.removeStart(thread.name, "Thread ["), "]") : name;
    }

    Object resume(GuestArguments arguments) throws GuestException {
        long threadId = arguments.requireLong("threadId");
        long lastStopId;
        findThread(threadId);
        synchronized (session.lock) {
            checkClaim(threadId, arguments.getString("claimId"));
            requireStop(threadId, arguments.getLong("stopId"));
            lastStopId = session.stops.getLastStopId();
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("allThreadsContinued", continueThread(threadId));
        body.put("afterStopId", lastStopId);
        return body;
    }

    /**
     * Continues a stopped thread and tells everybody.
     *
     * @return whether all threads were continued
     */
    private boolean continueThread(long threadId) throws GuestException {
        boolean allThreads = session.adapter.call(Command.CONTINUE, toArguments(threadId), Responses.ContinueResponseBody.class,
                GuestException.INTERNAL_ERROR).allThreadsContinued;
        synchronized (session.lock) {
            session.stops.resumed(threadId, allThreads);
            if (allThreads) {
                session.resumeAllWhenDone();
            } else {
                session.stops.continuedByGuest(threadId);
            }
        }
        session.tellPrimary(new Events.ContinuedEvent(threadId, allThreads));
        return allThreads;
    }

    /**
     * Continues a thread because nobody is left who would do it. It is called by the request thread.
     *
     * @return false if the thread is not stopped, or if somebody else would lose a stop
     */
    boolean resumeForNobody(long threadId) {
        boolean busy;
        synchronized (session.lock) {
            if (session.stops.get(threadId) == null || session.suspendsAllThreads() && session.stops.isNeededElsewhere(threadId)) {
                return false;
            }
            busy = session.resumeWhenDone(threadId);
            if (busy) {
                session.stops.resumed(threadId, false);
            }
        }
        if (busy) {
            session.tellPrimary(new Events.ContinuedEvent(threadId, false));
            return true;
        }
        try {
            findThread(threadId);
            continueThread(threadId);
            return true;
        } catch (GuestException e) {
            return false;
        }
    }

    /**
     * Carries out a request to continue a thread that came while an expression was evaluated in it. Everybody was told at that time.
     */
    void resumeAfterEvaluation(long threadId) {
        synchronized (session.lock) {
            if (session.stops.isStopped(threadId)) {
                // It is a later stop, for example because the user has paused the whole program in the meantime.
                return;
            }
        }
        IDebugAdapterContext context = session.context;
        ThreadReference thread;
        try {
            thread = findThread(threadId);
        } catch (GuestException e) {
            return;
        }
        context.getStepResultManager().removeMethodResult(threadId);
        context.getThreadCache().clearThreadStoppedState(threadId);
        session.adapter.run(() -> ThreadsRequestHandler.resumeThread(thread, context));
    }

    Object step(Guest guest, GuestArguments arguments) throws GuestException {
        long threadId = arguments.requireLong("threadId");
        Command command = toStepCommand(StringUtils.defaultString(arguments.getString("kind"), "over"));
        long lastStopId;
        String label;
        final ThreadReference thread = findThread(threadId);
        synchronized (session.lock) {
            checkClaim(threadId, arguments.getString("claimId"));
            requireStop(threadId, arguments.getLong("stopId"));
            ThreadClaims.Claim claim = session.claims.get(threadId);
            label = claim == null ? null : claim.label;
            lastStopId = session.stops.getLastStopId();
        }
        if (command == Command.NEXT && isInNativeMethod(thread)) {
            // The JVM never finishes a step over that starts there.
            command = Command.STEPOUT;
        }
        session.adapter.call(command, toArguments(threadId), GuestException.INTERNAL_ERROR);
        synchronized (session.lock) {
            session.stops.resumed(threadId, false);
            session.stops.continuedByGuest(threadId);
            session.stops.stepStarted(threadId, guest, label);
        }
        session.tellPrimary(new Events.ContinuedEvent(threadId, false));
        return Collections.singletonMap("afterStopId", lastStopId);
    }

    private static boolean isInNativeMethod(ThreadReference thread) {
        try {
            return thread.frame(0).location().method().isNative();
        } catch (IncompatibleThreadStateException | IndexOutOfBoundsException e) {
            return false;
        }
    }

    private static Command toStepCommand(String kind) throws GuestException {
        switch (kind) {
            case "over":
                return Command.NEXT;
            case "into":
                return Command.STEPIN;
            case "out":
                return Command.STEPOUT;
            default:
                throw new GuestException(GuestException.INVALID_REQUEST, "'kind' must be 'over', 'into' or 'out'.");
        }
    }

    /**
     * Pauses a thread.
     *
     * @return the answer, or null if it is not possible at this moment
     */
    Object pause(Guest guest, GuestArguments arguments) throws GuestException {
        long threadId = arguments.requireLong("threadId");
        ThreadReference thread = findThread(threadId);
        boolean alreadyStopped;
        long afterStopId;
        synchronized (session.lock) {
            checkClaim(threadId, arguments.getString("claimId"));
            checkNotBusy(threadId);
            StopTracker.Stop stop = session.stops.get(threadId);
            alreadyStopped = stop != null;
            // Waiting for a stop after this one finds the current stop as well.
            afterStopId = alreadyStopped ? stop.stopId - 1 : session.stops.getLastStopId();
        }
        if (!alreadyStopped) {
            if (thread.status() == ThreadReference.THREAD_STATUS_ZOMBIE) {
                throw createNoThreadException(threadId);
            }
            if (!suspend(thread)) {
                return null;
            }
            synchronized (session.lock) {
                session.stops.pauseRequested(threadId, guest);
            }
            // Otherwise nobody could find a virtual thread any more.
            session.context.getThreadCache().addEventThread(thread);
            // The pause request of the protocol would suspend the whole program if it didn't know the thread.
            ThreadsRequestHandler.reportPause(thread, session.context);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("alreadyStopped", alreadyStopped);
        body.put("afterStopId", afterStopId);
        return body;
    }

    /**
     * Suspends a thread, unless it is at a breakpoint of which nobody knows yet whether it stops the thread.
     */
    private boolean suspend(ThreadReference thread) {
        if (thread.isSuspended()) {
            return false;
        }
        thread.suspend();
        try {
            // The JVM may be about to report a breakpoint that the thread has just hit.
            Thread.sleep(BREAKPOINT_REPORT_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (thread.suspendCount() == 1 && !session.context.getProvider(IEvaluationProvider.class).isInEvaluation(thread)) {
            return true;
        }
        thread.resume();
        return false;
    }

    CompletableFuture<Object> waitForStop(Guest guest, GuestArguments arguments) throws GuestException {
        Long threadId = arguments.getLong("threadId");
        Long afterStopId = arguments.getLong("afterStopId");
        final int timeoutMs = arguments.getInt("timeoutMs", 30_000, 0, MAX_WAIT_MS);
        String claimId = arguments.getString("claimId");
        StopTracker.ThreadFilter isAllowed = candidate -> !session.claims.isClaimedByOther(candidate, claimId);
        StopTracker.Waiter waiter = new StopTracker.Waiter(guest, threadId, afterStopId == null ? 0 : afterStopId, isAllowed);
        boolean ended = session.isEnded();
        if (!ended && threadId != null) {
            checkKnown(threadId);
        }
        StopTracker.Stop stop = null;
        ThreadClaims.Claim claim = null;
        synchronized (session.lock) {
            if (!ended) {
                claim = claimId == null ? null : requireClaim(claimId);
                stop = session.stops.findFor(waiter);
            }
            if (ended || stop != null || threadId != null && session.context.getThreadCache().isDeathThread(threadId)) {
                String outcome = ended ? "ended" : stop == null ? "threadEnded" : "stopped";
                return CompletableFuture.completedFuture(describeOutcome(outcome, stop));
            }
            session.stops.addWaiter(waiter);
            if (claim != null) {
                claim.useStarted();
            }
        }
        if (session.isEnded()) {
            // It ended a moment ago, so perhaps nobody saw the waiter.
            waiter.result.complete(describeOutcome("ended", null));
        }

        ThreadClaims.Claim usedClaim = claim;
        Future<?> timer = GuestExecutor.schedule(() -> waiter.result.complete(describeOutcome("timeout", null)), timeoutMs);
        waiter.result.whenComplete((value, error) -> {
            timer.cancel(false);
            synchronized (session.lock) {
                session.stops.removeWaiter(waiter);
                if (usedClaim != null) {
                    usedClaim.useEnded(System.currentTimeMillis());
                }
            }
        });
        return waiter.result;
    }

    /**
     * Describes how waiting for a stop ended.
     *
     * @param stop the stop that was waited for, or null if it did not come
     */
    Object describeOutcome(String outcome, StopTracker.Stop stop) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("outcome", outcome);
        synchronized (session.lock) {
            if (stop != null) {
                body.put("stop", session.describeStop(stop));
            }
            body.put("stoppedThreads", session.describeStops());
        }
        body.put("exitCode", session.getExitCode());
        return body;
    }

    // -------------------------------------------------------------------------------------------------------- claims

    Object claim(Guest guest, GuestArguments arguments) throws GuestException {
        long threadId = arguments.requireLong("threadId");
        String label = arguments.getString("label");
        long ttlMillis = arguments.getInt("ttlSeconds", 600, 1, MAX_CLAIM_SECONDS) * 1000L;
        if (session.suspendsAllThreads()) {
            throw new GuestException(GuestException.NOT_ALLOWED, "This session stops and continues all threads together, because the setting "
                    + "'suspendAllThreads' is on. A claim on one thread would be of no use.");
        }
        findThread(threadId);
        ThreadClaims.Claim claim;
        synchronized (session.lock) {
            checkNotBusy(threadId);
            ThreadClaims.Claim other = session.claims.get(threadId);
            if (other != null) {
                throw createClaimedException(other);
            }
            claim = session.claims.add(guest, threadId, label, ttlMillis, System.currentTimeMillis());
        }
        scheduleExpiry(claim, ttlMillis);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("claimId", claim.id);
        body.put("expiresInSeconds", ttlMillis / 1000);
        return body;
    }

    /**
     * Ends a claim that is not used any more. Its holder probably no longer exists, so the thread continues.
     */
    private void scheduleExpiry(ThreadClaims.Claim claim, long delayMillis) {
        GuestExecutor.schedule(() -> {
            long millisLeft;
            StopTracker.Stop stop = null;
            synchronized (session.lock) {
                if (session.claims.get(claim.threadId) != claim) {
                    return;
                }
                millisLeft = claim.millisLeft(System.currentTimeMillis());
                if (millisLeft == 0) {
                    session.claims.remove(claim.threadId,
                            String.format("It expired because it was not used for %d seconds, and the thread was continued.", claim.ttlMillis / 1000));
                    stop = session.stops.get(claim.threadId);
                }
            }
            if (millisLeft > 0) {
                scheduleExpiry(claim, millisLeft);
            } else if (stop != null) {
                session.resumeLater(claim.threadId, stop.stopId);
            }
        }, delayMillis);
    }

    Object release(GuestArguments arguments) throws GuestException {
        String claimId = arguments.requireString("claimId");
        synchronized (session.lock) {
            session.claims.remove(requireClaim(claimId).threadId, "It was released.");
        }
        return Collections.singletonMap("released", true);
    }

    private ThreadClaims.Claim requireClaim(String claimId) throws GuestException {
        ThreadClaims.Claim claim = session.claims.find(claimId);
        if (claim == null) {
            throw new GuestException(GuestException.NO_SUCH_CLAIM, String.format("The claim '%s' does not exist. %s", claimId,
                    StringUtils.defaultString(session.claims.whyEnded(claimId))).trim());
        }
        return claim;
    }

    /**
     * Checks that no other agent has claimed a thread. The caller holds the lock.
     *
     * @param claimId the claim of the agent that asks, or null
     */
    void checkClaim(long threadId, String claimId) throws GuestException {
        if (claimId != null) {
            requireClaim(claimId).touch(System.currentTimeMillis());
        }
        if (session.claims.isClaimedByOther(threadId, claimId)) {
            throw createClaimedException(session.claims.get(threadId));
        }
    }

    private static GuestException createClaimedException(ThreadClaims.Claim claim) {
        return new GuestException(GuestException.CLAIMED, String.format("Thread %d is claimed by %s. Work on another thread, or wait until the claim ends.",
                claim.threadId, claim.label == null ? "another agent" : "'" + claim.label + "'"));
    }

    // -------------------------------------------------------------------------------------------------------- checks

    /**
     * Gets a thread that exists. The debug adapter must never see the id of another one, because it would act on the whole program instead.
     */
    ThreadReference findThread(long threadId) throws GuestException {
        ThreadCache cache = session.context.getThreadCache();
        ThreadReference thread = cache.getThread(threadId);
        if (thread == null) {
            thread = DebugUtility.getThread(session.context.getDebugSession(), threadId);
        }
        if (thread == null || cache.isDeathThread(threadId)) {
            throw createNoThreadException(threadId);
        }
        return thread;
    }

    /**
     * Checks that there is or was such a thread. A virtual thread can't be found while it is running, but its name is known if it stopped before.
     */
    private void checkKnown(long threadId) throws GuestException {
        ThreadCache cache = session.context.getThreadCache();
        if (session.context.getDebugSession() != null && !cache.isDeathThread(threadId) && cache.getThreadName(threadId) == null) {
            findThread(threadId);
        }
    }

    /**
     * Gets the stop of a thread that can be inspected or continued. The caller holds the lock.
     */
    StopTracker.Stop requireStop(long threadId) throws GuestException {
        checkNotBusy(threadId);
        StopTracker.Stop stop = session.stops.get(threadId);
        if (stop == null) {
            throw new GuestException(GuestException.THREAD_RUNNING,
                    String.format("Thread %d is running. That is only possible while it is stopped.", threadId));
        }
        return stop;
    }

    /**
     * Gets the stop of a thread that somebody wants to continue.
     *
     * @param stopId the stop that the guest knows, or null
     */
    private void requireStop(long threadId, Long stopId) throws GuestException {
        StopTracker.Stop stop = requireStop(threadId);
        if (stopId != null && stopId != stop.stopId) {
            throw new GuestException(GuestException.STALE_STOP, String.format("Thread %d is not at stop %d any more. Somebody else continued it, and it "
                    + "stopped again. Look at stop %d before you go on.", threadId, stopId, stop.stopId));
        }
    }

    private void checkNotBusy(long threadId) throws GuestException {
        if (session.isBusy(threadId)) {
            throw new GuestException(GuestException.THREAD_BUSY, String.format("An earlier evaluation still runs in thread %d. The thread can't be used "
                    + "until it is finished. It may wait for something that another stopped thread holds.", threadId));
        }
    }

    private static GuestException createNoThreadException(long threadId) {
        return new GuestException(GuestException.NO_SUCH_THREAD, String.format("There is no thread %d, or it has ended.", threadId));
    }

    private static JsonObject toArguments(long threadId) {
        JsonObject arguments = new JsonObject();
        arguments.addProperty("threadId", threadId);
        return arguments;
    }
}
