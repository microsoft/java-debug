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

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.apache.commons.lang3.StringUtils;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.microsoft.java.debug.core.Configuration;
import com.microsoft.java.debug.core.JdiExceptionReference;
import com.microsoft.java.debug.core.adapter.DebugAdapter;
import com.microsoft.java.debug.core.adapter.IDebugAdapterContext;
import com.microsoft.java.debug.core.adapter.variables.StackFrameReference;
import com.microsoft.java.debug.core.adapter.variables.VariableProxy;
import com.microsoft.java.debug.core.protocol.Events;
import com.microsoft.java.debug.core.protocol.Events.DebugEvent;
import com.microsoft.java.debug.core.protocol.Events.StoppedEvent;
import com.microsoft.java.debug.core.protocol.JsonUtils;
import com.microsoft.java.debug.core.protocol.Messages;
import com.microsoft.java.debug.core.protocol.Requests.AttachArguments;
import com.microsoft.java.debug.core.protocol.Requests.CONSOLE;
import com.microsoft.java.debug.core.protocol.Requests.Command;
import com.microsoft.java.debug.core.protocol.Requests.LaunchArguments;
import com.microsoft.java.debug.core.protocol.Requests.LaunchBaseArguments;
import com.microsoft.java.debug.core.protocol.Responses;
import com.sun.jdi.ObjectCollectedException;
import com.sun.jdi.ThreadReference;
import com.sun.jdi.VMDisconnectedException;

/**
 * A debug session that one primary client and any number of guests use at the same time.
 *
 * <p>These rules keep them out of each other's way:</p>
 * <ul>
 * <li>All requests go through the request queue of the {@link SharedProtocolServer}, one after the other.</li>
 * <li>When a guest changes something, the primary client gets the event that tells it. When the primary client changes something, guests
 * see it in the state that is kept here.</li>
 * <li>A guest never makes the primary client wait for long, see {@link #MAX_HOLD_MS}.</li>
 * <li>When a guest leaves, nothing stands still because of it.</li>
 * </ul>
 */
public final class SharedSession {
    /** How long work for a guest may keep the primary client waiting. */
    private static final long MAX_HOLD_MS = 1_000;
    private static final long PAUSE_INTERVAL_MS = 50;
    /** Enough for a thread that hardly does anything but evaluate the condition of a breakpoint. Everybody else's requests are carried out in between. */
    private static final int PAUSE_ATTEMPTS = 60;
    private static final Logger logger = Logger.getLogger(Configuration.LOGGER_NAME);
    private static final int OUTPUT_CAPACITY = 256 * 1024;
    private static final long START_TIMEOUT_MS = 15_000;
    private static final long QUEUE_TIMEOUT_MS = 30_000;
    private static final long KILL_DELAY_MS = 5_000;
    private static final long EXIT_CODE_TIMEOUT_MS = 1_000;
    private static final int MAX_ERROR_OUTPUT = 2_000;
    private static final Set<Command> RESUMING_COMMANDS = EnumSet.of(Command.CONTINUE, Command.NEXT, Command.STEPIN, Command.STEPOUT);

    /** Guards the small state of the session. Nothing is called while it is held that could block or call back. */
    final Object lock = new Object();
    final StopTracker stops = new StopTracker(this::isStepPending);
    final ThreadClaims claims = new ThreadClaims();
    final AdapterClient adapter;
    final IDebugAdapterContext context;

    private final SharedProtocolServer server;
    private final boolean headless;
    private final ThreadOperations threadOperations = new ThreadOperations(this);
    private final InspectOperations inspectOperations = new InspectOperations(this);
    private final BreakpointOperations breakpointOperations = new BreakpointOperations(this);
    private final OutputBuffer output = new OutputBuffer(OUTPUT_CAPACITY);
    /** Done when the program can be inspected. It fails if that will never be possible. */
    private final CompletableFuture<Void> ready = new CompletableFuture<>();
    private final Map<Long, BusyThread> busyThreads = new HashMap<>();
    private final Set<GuestJob> jobs = new LinkedHashSet<>();
    /** Requests of guests that wait for the earlier ones, so that the primary client never has to wait for more than one of them. */
    private final Queue<GuestJob> waitingJobs = new ArrayDeque<>();
    private boolean isGuestsTurn;
    /** What went wrong with the condition of a guest's breakpoint, for the stop that follows. */
    private final Map<Integer, String> breakpointErrors = new HashMap<>();
    private final List<Runnable> endCallbacks = new ArrayList<>();
    /** What is known about the program that is being debugged. */
    private final SharedTypes.SessionInfo program = new SharedTypes.SessionInfo();
    private Guest owner;
    /** The thread that the user looks at, as far as one can tell. */
    private Long viewedThreadId;
    private boolean supportsInvalidatedEvent;
    private boolean ended;

    SharedSession(SharedProtocolServer server, DebugAdapter debugAdapter, boolean headless) {
        this.server = server;
        this.headless = headless;
        this.adapter = new AdapterClient(debugAdapter);
        this.context = debugAdapter.getDebugContext();
        this.program.kind = "unknown";
        this.program.inspectable = true;
    }

    /**
     * Describes the session.
     *
     * @param viewer the guest that asks, or null
     */
    public SharedTypes.SessionInfo describe(Guest viewer) {
        SharedTypes.SessionInfo info = new SharedTypes.SessionInfo();
        info.startedBy = headless ? "mcp" : "user";
        info.suspendAllThreads = suspendsAllThreads();
        info.exitCode = getExitCode();
        synchronized (lock) {
            info.name = program.name;
            info.kind = program.kind;
            info.mine = viewer != null && viewer == owner;
            info.mainClass = program.mainClass;
            info.projectName = program.projectName;
            info.hostName = program.hostName;
            info.port = program.port;
            info.inspectable = program.inspectable;
            info.outputCaptured = program.outputCaptured;
            info.stoppedThreads = describeStops();
            if (ended) {
                info.state = "ended";
            } else if (!ready.isDone()) {
                info.state = "starting";
            } else {
                info.state = info.stoppedThreads.length == 0 ? "running" : "stopped";
            }
        }
        return info;
    }

    public boolean isEnded() {
        synchronized (lock) {
            return ended;
        }
    }

    /**
     * Lets somebody take part in the session.
     *
     * @param name who it is, for messages to the user
     */
    public Guest join(String name) {
        return new Guest(this, StringUtils.defaultIfBlank(name, "An AI agent"));
    }

    /**
     * Runs the callback once when the session ends, or now if it has ended already.
     */
    public void onEnded(Runnable callback) {
        synchronized (lock) {
            if (!ended) {
                endCallbacks.add(callback);
                return;
            }
        }
        GuestExecutor.execute(callback);
    }

    // ---------------------------------------------------------------------------------------------- requests of guests

    CompletableFuture<Object> request(Guest guest, String operation, JsonObject json) {
        GuestArguments arguments = new GuestArguments(json);
        try {
            checkPresent(guest);
            switch (operation) {
                case "output":
                    return CompletableFuture.completedFuture(readOutput(arguments));
                case "waitForStop":
                    return threadOperations.waitForStop(guest, arguments);
                case "releaseThread":
                    return CompletableFuture.completedFuture(threadOperations.release(arguments));
                case "pause":
                    return pause(guest, arguments, PAUSE_ATTEMPTS);
                default:
                    return enqueue(guest, operation, createWork(guest, operation, arguments));
            }
        } catch (GuestException e) {
            return CompletableFuture.failedFuture(e);
        }
    }

    private static void checkPresent(Guest guest) throws GuestException {
        if (guest.hasLeft()) {
            throw new GuestException(GuestException.NOT_ALLOWED, "You have left this session.");
        }
    }

    private CompletableFuture<Object> enqueue(Guest guest, String operation, GuestJob.Work work) {
        return enqueueWhenReady(new GuestJob(operation, false, () -> {
            // Whatever it did after it has left would never be undone.
            checkPresent(guest);
            introduce(guest);
            return work.start();
        }));
    }

    /**
     * Pauses a thread. That is not possible while a breakpoint condition is evaluated in it, so it can take several attempts.
     */
    private CompletableFuture<Object> pause(Guest guest, GuestArguments arguments, int attempts) {
        return enqueue(guest, "pause", () -> CompletableFuture.completedFuture(threadOperations.pause(guest, arguments))).thenCompose(answer -> {
            if (answer != null) {
                return CompletableFuture.completedFuture(answer);
            } else if (attempts == 1) {
                return CompletableFuture.failedFuture(new GuestException(GuestException.TIMEOUT, "The thread was not paused, because it is always "
                        + "busy with the condition or log message of a breakpoint. Try again, or set a breakpoint where it should stop."));
            }
            return GuestExecutor.delay(PAUSE_INTERVAL_MS).thenCompose(ignored -> pause(guest, arguments, attempts - 1));
        });
    }

    private GuestJob.Work createWork(Guest guest, String operation, GuestArguments arguments) throws GuestException {
        switch (operation) {
            case "threads":
                return () -> CompletableFuture.completedFuture(threadOperations.list(guest));
            case "continue":
                return () -> CompletableFuture.completedFuture(threadOperations.resume(arguments));
            case "step":
                return () -> CompletableFuture.completedFuture(threadOperations.step(guest, arguments));
            case "claimThread":
                return () -> CompletableFuture.completedFuture(threadOperations.claim(guest, arguments));
            case "stackTrace":
                return () -> CompletableFuture.completedFuture(inspectOperations.stackTrace(arguments));
            case "variables":
                return () -> inspectOperations.variables(arguments);
            case "evaluate":
                return () -> inspectOperations.evaluate(arguments);
            case "setVariable":
                return () -> CompletableFuture.completedFuture(inspectOperations.setVariable(arguments));
            case "exceptionInfo":
                return () -> inspectOperations.exceptionInfo(arguments);
            case "source":
                return () -> CompletableFuture.completedFuture(inspectOperations.source(arguments));
            case "setBreakpoint":
                return () -> CompletableFuture.completedFuture(breakpointOperations.set(guest, arguments, arguments.getString("label")));
            case "removeBreakpoint":
                return () -> CompletableFuture.completedFuture(breakpointOperations.remove(guest, arguments));
            case "listBreakpoints":
                return () -> CompletableFuture.completedFuture(breakpointOperations.list(guest));
            case "setExceptionFilters":
                return () -> CompletableFuture.completedFuture(breakpointOperations.setFilters(guest, arguments));
            default:
                throw new GuestException(GuestException.INVALID_REQUEST, "There is no operation '" + operation + "'.");
        }
    }

    private Object readOutput(GuestArguments arguments) throws GuestException {
        OutputBuffer.Slice slice = output.read(arguments.getLong("cursor"), arguments.getInt("maxChars", 20_000, 1, OUTPUT_CAPACITY));
        synchronized (lock) {
            slice.captured = program.outputCaptured;
        }
        return slice;
    }

    private CompletableFuture<Object> enqueueWhenReady(GuestJob job) {
        if (!ready.isDone()) {
            limitWait(job, START_TIMEOUT_MS, new GuestException(GuestException.SESSION_STARTING,
                    "The debug session is still starting. Try again in a few seconds."));
        }
        ready.whenComplete((ignored, error) -> {
            if (error == null) {
                enqueueJob(job);
            } else {
                job.finish(null, AdapterClient.toGuestException(error, GuestException.INTERNAL_ERROR));
            }
        });
        return job.result;
    }

    private void enqueueJob(GuestJob job) {
        synchronized (lock) {
            jobs.add(job);
        }
        job.result.whenComplete((value, error) -> {
            synchronized (lock) {
                jobs.remove(job);
            }
        });
        if (job.internal) {
            if (!server.enqueue(job)) {
                job.abandon(createEndedException());
            }
            return;
        }
        limitWait(job, QUEUE_TIMEOUT_MS, new GuestException(GuestException.BUSY,
                "The debugger is busy with another request, probably an evaluation that takes long. Nothing was done."));
        synchronized (lock) {
            waitingJobs.add(job);
        }
        enqueueWaitingJob();
    }

    /**
     * Puts the next request of a guest into the queue of the session, unless one is there already.
     */
    private void enqueueWaitingJob() {
        while (true) {
            GuestJob job;
            synchronized (lock) {
                job = isGuestsTurn ? null : waitingJobs.poll();
                if (job == null) {
                    return;
                }
                isGuestsTurn = true;
            }
            if (server.enqueue(job)) {
                return;
            }
            job.abandon(createEndedException());
            synchronized (lock) {
                isGuestsTurn = false;
            }
        }
    }

    private static void limitWait(GuestJob job, long millis, GuestException reason) {
        Future<?> timer = GuestExecutor.schedule(() -> job.abandon(reason), millis);
        job.result.whenComplete((value, error) -> timer.cancel(false));
    }

    /**
     * Runs a job when it is its turn. It is called by the request thread.
     *
     * @return the work, which may go on elsewhere
     */
    CompletableFuture<Object> run(GuestJob job) {
        if (!job.take()) {
            return CompletableFuture.completedFuture(null);
        }

        CompletableFuture<Object> work;
        try {
            if (isEnded() && !job.internal) {
                throw createEndedException();
            }
            work = job.start();
        } catch (GuestException e) {
            work = CompletableFuture.failedFuture(e);
        } catch (RuntimeException | Error e) {
            GuestException error = AdapterClient.toGuestException(e, GuestException.INTERNAL_ERROR);
            if (GuestException.INTERNAL_ERROR.equals(error.getCode())) {
                logger.log(Level.WARNING, String.format("The operation '%s' of a guest failed: %s", job.command, e), e);
            }
            work = CompletableFuture.failedFuture(error);
        }
        work.whenComplete((value, error) ->
                job.finish(value, error == null ? null : AdapterClient.toGuestException(error, GuestException.INTERNAL_ERROR)));
        return work;
    }

    /**
     * Waits a moment for work that goes on elsewhere, and lets others have their turn then. Most evaluations are finished at once, so they don't
     * overlap with the next request.
     */
    void finishTurn(GuestJob job, CompletableFuture<Object> work) {
        try {
            work.get(MAX_HOLD_MS, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            logger.fine(String.format("The operation '%s' of a guest goes on while other requests are handled.", job.command));
        } catch (ExecutionException | CancellationException e) {
            // The guest has been told.
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (!job.internal) {
            synchronized (lock) {
                isGuestsTurn = false;
            }
            enqueueWaitingJob();
        }
    }

    /**
     * Runs work that makes a stopped thread execute code of the program. That may take any time, for example if the code waits for a lock.
     * Until it is done nobody can use the thread, but the rest of the session goes on.
     */
    CompletableFuture<Object> runInProgram(long threadId, Callable<Object> work) {
        BusyThread busy = new BusyThread();
        ThreadClaims.Claim claim;
        synchronized (lock) {
            busyThreads.put(threadId, busy);
            claim = claims.get(threadId);
            if (claim != null) {
                claim.useStarted();
            }
        }
        CompletableFuture<Object> result = new CompletableFuture<>();
        GuestExecutor.execute(() -> {
            Object value = null;
            Throwable failure = null;
            try {
                value = work.call();
            } catch (Exception | Error e) {
                failure = e;
            } finally {
                synchronized (lock) {
                    busyThreads.remove(threadId, busy);
                    if (claim != null) {
                        claim.useEnded(System.currentTimeMillis());
                    }
                }
                catchUp(threadId, busy);
            }
            if (failure == null) {
                result.complete(value);
            } else {
                result.completeExceptionally(failure);
            }
        });
        return result;
    }

    /**
     * Does what had to wait until a thread was no longer busy.
     */
    private void catchUp(long threadId, BusyThread busy) {
        if (busy.resumeWhenDone) {
            enqueueInternal("continue", () -> threadOperations.resumeAfterEvaluation(threadId));
        } else if (busy.refusedStack) {
            enqueueInternal("showStop", () -> showStopAgain(threadId));
        } else if (busy.refusedRequest) {
            tellPrimaryToRefresh(Events.InvalidatedAreas.VARIABLES, threadId);
        }
    }

    /**
     * Makes the primary client load the stack of a stopped thread again.
     */
    private void showStopAgain(long threadId) {
        StoppedEvent event;
        synchronized (lock) {
            StopTracker.Stop stop = stops.get(threadId);
            if (stop == null) {
                return;
            }
            event = new StoppedEvent(stop.reason, threadId, stop.isAllThreadsStopped(), stop.description, stop.text);
            avoidFocus(event);
        }
        tellPrimary(event);
    }

    /**
     * Notes that the user paused all threads. Those that were stopped before get no event of their own. The caller holds the lock.
     *
     * @param exceptThreadId a thread to which that does not apply, or null
     */
    private void keepForUser(Long exceptThreadId) {
        claims.removeAllExcept(exceptThreadId, "The user paused this thread.");
        stops.keepForUser(exceptThreadId);
    }

    private boolean isStepPending(long threadId) {
        return context.getStepResultManager().hasPendingStep(threadId);
    }

    /**
     * Makes sure that a stop does not take the user away from another stopped thread. The caller holds the lock.
     */
    private void avoidFocus(StoppedEvent event) {
        boolean isViewed = viewedThreadId != null && viewedThreadId == event.threadId;
        if (!isViewed && stops.isUserStoppedElsewhere(event.threadId)) {
            event.preserveFocusHint = true;
        }
    }

    /**
     * Whether an evaluation still runs in a thread. The caller holds the lock.
     */
    boolean isBusy(long threadId) {
        return busyThreads.containsKey(threadId);
    }

    /**
     * Continues a thread as soon as its evaluation is done. The caller holds the lock.
     *
     * @return false if nothing is evaluated in the thread
     */
    boolean resumeWhenDone(long threadId) {
        BusyThread busy = busyThreads.get(threadId);
        if (busy != null) {
            busy.resumeWhenDone = true;
        }
        return busy != null;
    }

    /**
     * Continues all threads in which something is evaluated as soon as that is done. The caller holds the lock.
     */
    void resumeAllWhenDone() {
        busyThreads.keySet().forEach(this::resumeWhenDone);
    }

    /**
     * Continues a thread later, unless somebody else took care of it by then.
     *
     * @param stopId the stop that nobody is interested in
     */
    void resumeLater(long threadId, long stopId) {
        enqueueInternal("continue", () -> {
            StopTracker.Stop stop;
            synchronized (lock) {
                stop = claims.get(threadId) == null ? stops.get(threadId) : null;
            }
            if (stop != null && stop.stopId == stopId) {
                threadOperations.resumeForNobody(threadId);
            }
        });
    }

    private CompletableFuture<Object> enqueueInternal(String name, Runnable work) {
        GuestJob job = new GuestJob(name, true, () -> {
            work.run();
            return CompletableFuture.completedFuture(null);
        });
        enqueueJob(job);
        return job.result;
    }

    // ------------------------------------------------------------------------------------------- arrival and departure

    private void introduce(Guest guest) {
        if (guest.introduce()) {
            tellUser(guest.getName() + " joined this debug session.");
        }
    }

    CompletableFuture<Void> leave(Guest guest) {
        if (!guest.markLeft()) {
            return CompletableFuture.completedFuture(null);
        }
        List<StopTracker.Waiter> waiters;
        boolean isOwner;
        synchronized (lock) {
            waiters = stops.removeWaiters(guest);
            isOwner = guest == owner;
        }
        waiters.forEach(waiter -> waiter.result.cancel(false));
        CompletableFuture<Object> departure = isOwner ? end(guest) : enqueueInternal("leave", () -> cleanUpAfter(guest));
        return departure.handle((value, error) -> null);
    }

    private void cleanUpAfter(Guest guest) {
        if (isEnded()) {
            return;
        }
        Set<Long> threadIds = new LinkedHashSet<>();
        synchronized (lock) {
            for (ThreadClaims.Claim claim : claims.removeAll(guest, "Its holder left the session.")) {
                threadIds.add(claim.threadId);
            }
            for (StopTracker.Stop stop : stops.getAll()) {
                if (stop.cause.removeGuest(guest)) {
                    threadIds.add(stop.threadId);
                }
            }
            threadIds.removeIf(threadId -> claims.get(threadId) != null);
        }
        int removedBreakpoints = breakpointOperations.removeAll(guest);
        int resumedThreads = 0;
        for (long threadId : threadIds) {
            if (threadOperations.resumeForNobody(threadId)) {
                resumedThreads++;
            }
        }
        if (guest.isIntroduced()) {
            tellUser(String.format("%s left this debug session. Breakpoints removed: %d, threads continued: %d.", guest.getName(),
                    removedBreakpoints, resumedThreads));
        }
    }

    // ---------------------------------------------------------------------------------- sessions without a primary client

    CompletableFuture<Object> start(Guest guest, String command, JsonObject dapArguments, JsonObject options) {
        synchronized (lock) {
            if (!headless || owner != null) {
                return CompletableFuture.failedFuture(
                        new GuestException(GuestException.NOT_ALLOWED, "The program of this session has been started already."));
            }
            owner = guest;
        }
        GuestJob job = new GuestJob(command, true, () ->
                CompletableFuture.completedFuture(startProgram(guest, Command.parse(command), dapArguments, new GuestArguments(options))));
        enqueueJob(job);
        return job.result;
    }

    private Object startProgram(Guest guest, Command command, JsonObject dapArguments, GuestArguments options) throws GuestException {
        String failure = command == Command.ATTACH ? GuestException.ATTACH_FAILED : GuestException.LAUNCH_FAILED;
        List<SharedTypes.BreakpointInfo> breakpoints = new ArrayList<>();
        try {
            JsonObject clientInfo = new JsonObject();
            clientInfo.addProperty("clientID", "java-debug-guest");
            clientInfo.addProperty("adapterID", "java");
            clientInfo.addProperty("pathFormat", "path");
            clientInfo.addProperty("linesStartAt1", true);
            clientInfo.addProperty("columnsStartAt1", true);
            adapter.call(Command.INITIALIZE, clientInfo, failure);
            describeProgram(command, dapArguments);
            adapter.call(command, dapArguments, failure);
            for (JsonObject breakpoint : options.getObjects("breakpoints")) {
                breakpoints.add(breakpointOperations.set(guest, new GuestArguments(breakpoint), options.getString("label")).breakpoint);
            }
            if (options.getBoolean("caught", false) || options.getBoolean("uncaught", false)) {
                breakpointOperations.setFilters(guest, options);
            }
            adapter.call(Command.CONFIGURATIONDONE, new JsonObject(), failure);
        } catch (GuestException e) {
            disconnect();
            throw addOutput(e);
        }
        ready.complete(null);
        return Collections.singletonMap("breakpoints", breakpoints);
    }

    /**
     * Adds to a failure what the program printed, because that often is the reason.
     */
    private GuestException addOutput(GuestException error) {
        StringBuilder text = new StringBuilder();
        for (SharedTypes.OutputChunk chunk : output.read(null, MAX_ERROR_OUTPUT).chunks) {
            if (!"console".equals(chunk.category)) {
                text.append(chunk.text);
            }
        }
        return StringUtils.isBlank(text) ? error
                : new GuestException(error.getCode(), error.getMessage() + "\nOutput of the program:\n" + text.toString().trim(), error);
    }

    CompletableFuture<Object> end(Guest guest) {
        synchronized (lock) {
            if (!headless || guest != owner) {
                return CompletableFuture.failedFuture(
                        new GuestException(GuestException.NOT_ALLOWED, "Only a session that you started yourself can be ended."));
            }
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ended", true);
        body.put("how", context.isAttached() ? "detached" : "terminated");
        if (isEnded()) {
            return CompletableFuture.completedFuture(body);
        }
        GuestExecutor.schedule(this::killProgram, KILL_DELAY_MS);
        return enqueueInternal("disconnect", this::disconnect).thenApply(ignored -> body);
    }

    private void disconnect() {
        JsonObject arguments = new JsonObject();
        arguments.addProperty("terminateDebuggee", !context.isAttached());
        try {
            adapter.call(Command.DISCONNECT, arguments, GuestException.INTERNAL_ERROR);
        } catch (GuestException e) {
            logger.log(Level.WARNING, "Failed to end the debug session of a guest: " + e.getMessage(), e);
        }
        close();
        server.closeQueue();
    }

    private void killProgram() {
        Process process = context.getDebuggeeProcess();
        if (process != null && process.isAlive()) {
            process.destroyForcibly();
        }
        close();
    }

    // --------------------------------------------------------------------------------- traffic of the primary client

    /**
     * Answers a request about a thread with which guests did something that the debug adapter can't know, or can't cope with.
     *
     * @return the answer, or null if the debug adapter should handle the request
     */
    Messages.Response answerForGuests(Messages.Request request) {
        Command command = Command.parse(request.command);
        Long threadId = findThread(request.arguments);
        if (threadId == null || command == Command.CONTINUE && suspendsAllThreads() || command == Command.CONTINUEALL
                || command == Command.CONTINUEOTHERS || command == Command.PAUSEALL || command == Command.PAUSEOTHERS) {
            return null;
        }

        Messages.Response response = new Messages.Response(request.seq, request.command, true);
        synchronized (lock) {
            if (stops.isContinuedByGuest(threadId) && RESUMING_COMMANDS.contains(command)) {
                // The user was a moment too late. The thread runs already, as the user wants it.
                response.body = command == Command.CONTINUE ? new Responses.ContinueResponseBody(false) : null;
                return response;
            }
            BusyThread busy = busyThreads.get(threadId);
            if (busy == null || command == Command.PAUSE && busy.resumeWhenDone) {
                return null;
            }
            if (command == Command.CONTINUE) {
                noteResumed(threadId, false, "The user continued this thread.");
                response.body = new Responses.ContinueResponseBody(false);
            } else if (command != Command.PAUSE) {
                busy.refusedStack |= command == Command.STACKTRACE;
                busy.refusedRequest = true;
                response.success = false;
                response.message = "An AI agent evaluates an expression in this thread, which is not finished yet.";
            }
        }
        return response;
    }

    /**
     * Finds the thread that a request is about.
     */
    private Long findThread(JsonObject arguments) {
        if (arguments == null) {
            return null;
        }
        if (arguments.has("threadId")) {
            return getLong(arguments, "threadId");
        }
        Long id = arguments.has("frameId") ? getLong(arguments, "frameId") : getLong(arguments, "variablesReference");
        Object object = id == null ? null : context.getRecyclableIdPool().getObjectById(id.intValue());
        if (object instanceof StackFrameReference) {
            return ((StackFrameReference) object).getThread().uniqueID();
        }
        return object instanceof VariableProxy ? (Long) ((VariableProxy) object).getThreadId() : null;
    }

    private static Long getLong(JsonObject object, String name) {
        try {
            JsonElement value = object.get(name);
            return value == null || value.isJsonNull() ? null : (Long) value.getAsLong();
        } catch (NumberFormatException | UnsupportedOperationException | IllegalStateException e) {
            return null;
        }
    }

    /**
     * Notes that the primary client has sent a request, which may have to wait for others.
     */
    void onPrimaryRequestArrived(Messages.Request request) {
        try {
            if (Command.parse(request.command) == Command.SETBREAKPOINTS) {
                breakpointOperations.noteArrival(request);
            }
        } catch (RuntimeException e) {
            logger.log(Level.WARNING, String.format("Failed to note the arrival of '%s' for guests: %s", request.command, e), e);
        }
    }

    /**
     * Notes what the primary client wants.
     *
     * @return the request that the debug adapter should get. It is the same object unless guests have a part in it.
     */
    Messages.Request beforePrimaryRequest(Messages.Request request) {
        try {
            Command command = Command.parse(request.command);
            switch (command) {
                case INITIALIZE:
                    synchronized (lock) {
                        supportsInvalidatedEvent = JsonUtils.getBoolean(request.arguments, "supportsInvalidatedEvent", false);
                    }
                    breakpointOperations.setPrimaryClient(JsonUtils.getString(request.arguments, "clientID", null));
                    break;
                case LAUNCH:
                case ATTACH:
                    describeProgram(command, request.arguments);
                    break;
                case SCOPES:
                    // It asks for the variables of the stack frame that the user selected.
                    Long threadId = findThread(request.arguments);
                    synchronized (lock) {
                        viewedThreadId = threadId;
                    }
                    break;
                case SETBREAKPOINTS:
                    return breakpointOperations.mergePrimaryBreakpoints(request);
                case SETEXCEPTIONBREAKPOINTS:
                    return breakpointOperations.mergePrimaryFilters(request);
                case DISCONNECT:
                case TERMINATE:
                    breakpointOperations.retractAll();
                    break;
                default:
                    break;
            }
        } catch (RuntimeException e) {
            logger.log(Level.WARNING, String.format("Failed to note the request '%s' for guests: %s", request.command, e), e);
        }
        return request;
    }

    /**
     * Notes what the debug adapter did for the primary client. It is called before the primary client gets the response.
     */
    void onPrimaryResponse(Messages.Request request, Messages.Response response) {
        try {
            Command command = Command.parse(request.command);
            if (command == Command.SETBREAKPOINTS) {
                breakpointOperations.commitPrimaryBreakpoints(response);
            }
            Long threadId = request.arguments == null ? null : getLong(request.arguments, "threadId");
            if (!response.success || threadId == null) {
                return;
            }
            synchronized (lock) {
                switch (command) {
                    case CONTINUE:
                        noteResumed(threadId, !(response.body instanceof Responses.ContinueResponseBody)
                                || ((Responses.ContinueResponseBody) response.body).allThreadsContinued, "The user continued this thread.");
                        break;
                    case NEXT:
                    case STEPIN:
                    case STEPOUT:
                        noteResumed(threadId, false, "The user stepped this thread.");
                        stops.stepStarted(threadId, null, null);
                        break;
                    case PAUSE:
                        claims.remove(threadId, "The user paused this thread.");
                        break;
                    case PAUSEOTHERS:
                        keepForUser(threadId);
                        break;
                    case CONTINUEOTHERS:
                        for (long busyThreadId : new ArrayList<>(busyThreads.keySet())) {
                            if (busyThreadId != threadId) {
                                noteResumed(busyThreadId, false, "The user continued this thread.");
                            }
                        }
                        break;
                    default:
                        break;
                }
            }
        } catch (RuntimeException e) {
            logger.log(Level.WARNING, String.format("Failed to note the response to '%s' for guests: %s", request.command, e), e);
        }
    }

    /**
     * Notes how the session goes on. It is called after the primary client got the response.
     */
    void afterPrimaryRequest(Messages.Request request) {
        switch (Command.parse(request.command)) {
            case CONFIGURATIONDONE:
                if (context.getDebugSession() != null) {
                    ready.complete(null);
                }
                break;
            case SETBREAKPOINTS:
                breakpointOperations.tellPrimaryOfChanges();
                break;
            case DISCONNECT:
                close();
                break;
            default:
                break;
        }
    }

    /**
     * Notes that a thread runs again, but not because of a guest. The caller holds the lock.
     */
    private void noteResumed(long threadId, boolean allThreads, String reason) {
        stops.resumed(threadId, allThreads);
        if (allThreads) {
            claims.removeAll(reason);
            resumeAllWhenDone();
        } else {
            claims.remove(threadId, reason);
            resumeWhenDone(threadId);
        }
    }

    private void describeProgram(Command command, JsonObject arguments) {
        LaunchBaseArguments base;
        synchronized (lock) {
            if (command == Command.ATTACH) {
                AttachArguments attach = JsonUtils.fromJson(arguments, AttachArguments.class);
                base = attach;
                program.kind = "attach";
                program.hostName = attach.hostName;
                program.port = attach.port;
            } else {
                LaunchArguments launch = JsonUtils.fromJson(arguments, LaunchArguments.class);
                base = launch;
                program.kind = "launch";
                program.mainClass = launch.mainClass;
                program.inspectable = !launch.noDebug;
                program.outputCaptured = launch.console == CONSOLE.internalConsole || !context.supportsRunInTerminalRequest();
            }
            program.name = base.name;
            program.projectName = base.projectName;
            if (program.inspectable) {
                return;
            }
        }
        ready.completeExceptionally(new GuestException(GuestException.NOT_INSPECTABLE,
                "The program was started without debugging. Only its output can be read. Start it with debugging to inspect it."));
    }

    // -------------------------------------------------------------------------------------------------------- events

    /**
     * Checks whether a notification is about a breakpoint that only guests want. The user did not write its condition, so nothing should pop up.
     */
    boolean isForGuestsOnly(Events.UserNotificationEvent event) {
        if (event.breakpointId == null) {
            return false;
        }
        synchronized (lock) {
            if (breakpointOperations.findGuestsForBreakpoints(new int[]{event.breakpointId}).isEmpty()) {
                return false;
            }
            breakpointErrors.put(event.breakpointId, event.message);
            return true;
        }
    }

    /**
     * Notes an event before the primary client gets it.
     *
     * @return the stop that it reports, if any
     */
    StopTracker.Stop beforeEvent(DebugEvent event) {
        try {
            if (event instanceof StoppedEvent) {
                return recordStop((StoppedEvent) event);
            } else if (event instanceof Events.ContinuedEvent && !AdapterClient.isActive()) {
                Events.ContinuedEvent continued = (Events.ContinuedEvent) event;
                synchronized (lock) {
                    noteResumed(continued.threadId, continued.allThreadsContinued, "The user continued this thread.");
                }
            } else if (event instanceof Events.BreakpointEvent) {
                breakpointOperations.beforeEvent((Events.BreakpointEvent) event);
            } else if (event instanceof Events.TerminatedEvent) {
                breakpointOperations.retractAll();
            }
        } catch (RuntimeException e) {
            logger.log(Level.WARNING, String.format("Failed to note the event '%s' for guests: %s", event.type, e), e);
        }
        return null;
    }

    /**
     * Tells guests about an event after the primary client got it.
     */
    void afterEvent(DebugEvent event, StopTracker.Stop stop) {
        try {
            if (stop != null) {
                publish(stop);
            } else if (event instanceof Events.OutputEvent) {
                Events.OutputEvent outputEvent = (Events.OutputEvent) event;
                if (outputEvent.category != Events.OutputEvent.Category.telemetry) {
                    output.append(String.valueOf(outputEvent.category), outputEvent.output);
                }
            } else if (event instanceof Events.UserNotificationEvent) {
                output.append("console", ((Events.UserNotificationEvent) event).message + System.lineSeparator());
            } else if (event instanceof Events.HotCodeReplaceEvent) {
                String message = ((Events.HotCodeReplaceEvent) event).message;
                output.append("console", StringUtils.isBlank(message) ? null : "Hot code replace: " + message + System.lineSeparator());
            } else if (event instanceof Events.ThreadEvent && "exited".equals(((Events.ThreadEvent) event).reason)) {
                threadExited(((Events.ThreadEvent) event).threadId);
            } else if (event instanceof Events.TerminatedEvent) {
                close();
                if (headless) {
                    enqueueInternal("disconnect", this::disconnect);
                }
            }
        } catch (RuntimeException e) {
            logger.log(Level.WARNING, String.format("Failed to tell guests about the event '%s': %s", event.type, e), e);
        }
    }

    private StopTracker.Stop recordStop(StoppedEvent event) {
        if (Boolean.TRUE.equals(event.preserveFocusHint)) {
            // The thread was stopped before. The event only makes the primary client load the stack again.
            return null;
        }
        JdiExceptionReference exception = context.getExceptionManager().getException(event.threadId);
        List<Long> frozenThreadIds = new ArrayList<>();
        StopTracker.Stop stop;
        synchronized (lock) {
            StopTracker.Cause cause = findCause(event, exception);
            if (!cause.isByUser()) {
                avoidFocus(event);
            }
            if (event.hitBreakpointIds != null) {
                for (int breakpointId : event.hitBreakpointIds) {
                    event.text = StringUtils.defaultString(breakpointErrors.remove(breakpointId), event.text);
                }
            }
            boolean isPause = "pause".equals(event.reason);
            for (long threadId : busyThreads.keySet()) {
                // A thread that met a breakpoint itself must stay where it is.
                if (threadId == event.threadId ? isPause : event.allThreadsStopped) {
                    frozenThreadIds.add(threadId);
                }
            }
            // They stay stopped after their evaluations, even if somebody wanted to continue them before.
            frozenThreadIds.forEach(threadId -> busyThreads.get(threadId).resumeWhenDone = false);
            if (isPause && event.allThreadsStopped && cause.isByUser()) {
                keepForUser(null);
            }
            stop = stops.record(event, cause);
        }
        frozenThreadIds.forEach(this::goOnEvaluating);
        return stop;
    }

    /**
     * Continues an evaluation that was just suspended together with other threads. When it is finished, its thread is suspended anyway.
     */
    private void goOnEvaluating(long threadId) {
        try {
            threadOperations.findThread(threadId).resume();
        } catch (GuestException e) {
            // It has ended.
        }
    }

    private StopTracker.Cause findCause(StoppedEvent event, JdiExceptionReference exception) {
        StopTracker.Stepper stepper = stops.takeStepper(event.threadId);
        Guest pauser = stops.removePauser(event.threadId);
        boolean userSteps = stepper != null && stepper.guest == null;
        Set<Guest> guests = new LinkedHashSet<>();
        String label = null;
        switch (String.valueOf(event.reason)) {
            case "step":
                break;
            case "pause":
                if (pauser != null) {
                    guests.add(pauser);
                }
                break;
            case "exception":
                if (exception != null && !userSteps) {
                    guests.addAll(breakpointOperations.findGuestsForException(exception.isUncaught));
                }
                break;
            default:
                if (event.hitBreakpointIds != null && !userSteps) {
                    guests.addAll(breakpointOperations.findGuestsForBreakpoints(event.hitBreakpointIds));
                    label = breakpointOperations.findLabel(event.hitBreakpointIds);
                }
                break;
        }
        if (stepper != null && stepper.guest != null && ("step".equals(event.reason) || !guests.isEmpty())) {
            guests.add(stepper.guest);
            label = StringUtils.defaultString(label, stepper.label);
        }
        if (guests.isEmpty() && headless) {
            guests.add(owner);
        }
        return guests.isEmpty() ? StopTracker.Cause.user() : StopTracker.Cause.guests(guests, label);
    }

    private void publish(StopTracker.Stop stop) {
        List<StopTracker.Waiter> waiters;
        boolean abandoned;
        synchronized (lock) {
            waiters = stops.publish(stop);
            abandoned = stop.cause.isAbandoned() && claims.get(stop.threadId) == null;
        }
        if (abandoned && !headless) {
            // For example a breakpoint that was hit while the guest that set it left.
            resumeLater(stop.threadId, stop.stopId);
        }
        GuestExecutor.execute(() -> {
            loadThreadName(stop.threadId);
            waiters.forEach(waiter -> waiter.result.complete(threadOperations.describeOutcome("stopped", stop)));
        });
    }

    private void threadExited(long threadId) {
        // The debug adapter only notes that after the event.
        context.getThreadCache().addDeathThread(threadId);
        List<StopTracker.Waiter> waiters;
        synchronized (lock) {
            stops.threadEnded(threadId);
            claims.remove(threadId, "The thread has ended.");
            waiters = stops.removeWaitersFor(threadId);
        }
        if (!waiters.isEmpty()) {
            GuestExecutor.execute(() ->
                    waiters.forEach(waiter -> waiter.result.complete(threadOperations.describeOutcome("threadEnded", null))));
        }
    }

    /**
     * Ends the session for guests. Its output and exit code can still be read.
     */
    void close() {
        List<StopTracker.Waiter> waiters;
        List<GuestJob> unfinishedJobs;
        List<Runnable> callbacks;
        synchronized (lock) {
            if (ended) {
                return;
            }
            ended = true;
            waiters = stops.removeAllWaiters();
            stops.resumed(0, true);
            claims.removeAll("The debug session has ended.");
            unfinishedJobs = new ArrayList<>(jobs);
            waitingJobs.clear();
            callbacks = new ArrayList<>(endCallbacks);
            endCallbacks.clear();
        }
        ready.completeExceptionally(createEndedException());
        for (GuestJob job : unfinishedJobs) {
            if (!job.internal) {
                job.finish(null, createEndedException());
            }
        }
        callbacks.forEach(GuestExecutor::execute);
        GuestExecutor.execute(() -> {
            waitForExitCode();
            waiters.forEach(waiter -> waiter.result.complete(threadOperations.describeOutcome("ended", null)));
        });
    }

    // ------------------------------------------------------------------------------------------------------ messages

    /**
     * Tells the primary client about something that a guest did.
     */
    void tellPrimary(DebugEvent event) {
        if (!isEnded()) {
            server.sendToPrimary(event);
        }
    }

    /**
     * Makes the primary client load something again that a guest may have changed.
     */
    void tellPrimaryToRefresh(Events.InvalidatedAreas area, long threadId) {
        synchronized (lock) {
            if (!supportsInvalidatedEvent) {
                return;
            }
        }
        tellPrimary(new Events.InvalidatedEvent(area, threadId));
    }

    /**
     * Writes a line in the debug console of the user.
     */
    void tellUser(String message) {
        tellPrimary(Events.OutputEvent.createConsoleOutput("[MCP] " + message + System.lineSeparator()));
    }

    // --------------------------------------------------------------------------------------------------------- state

    ThreadOperations getThreadOperations() {
        return threadOperations;
    }

    boolean suspendsAllThreads() {
        return context.getDebugSession() != null && context.getDebugSession().shouldSuspendAllThreads();
    }

    /**
     * Describes all threads that are stopped. The caller holds the lock.
     */
    SharedTypes.StopInfo[] describeStops() {
        return stops.getAll().stream().map(this::describeStop).toArray(SharedTypes.StopInfo[]::new);
    }

    /**
     * Describes why a thread is stopped. The caller holds the lock.
     */
    SharedTypes.StopInfo describeStop(StopTracker.Stop stop) {
        SharedTypes.StopInfo info = new SharedTypes.StopInfo();
        info.stopId = stop.stopId;
        info.threadId = stop.threadId;
        info.threadName = context.getThreadCache().getThreadName(stop.threadId);
        info.reason = stop.reason;
        info.description = stop.description;
        info.text = stop.text;
        info.allThreadsStopped = stop.isAllThreadsStopped();
        info.causedBy = stop.cause.isByUser() ? "user" : "mcp";
        info.label = stop.cause.getLabel();
        info.hitBreakpointIds = Arrays.copyOf(stop.hitBreakpointIds, stop.hitBreakpointIds.length);
        return info;
    }

    private void loadThreadName(long threadId) {
        ThreadReference thread = context.getThreadCache().getThread(threadId);
        if (thread != null && context.getThreadCache().getThreadName(threadId) == null) {
            try {
                context.getThreadCache().setThreadName(threadId, thread.name());
            } catch (ObjectCollectedException | VMDisconnectedException e) {
                // It has just ended, so nobody needs the name.
            }
        }
    }

    /**
     * Gets the exit code of the program, or null if it still runs or was not started by the debugger itself.
     */
    Integer getExitCode() {
        Process process = context.getDebuggeeProcess();
        return process == null || process.isAlive() ? null : (Integer) process.exitValue();
    }

    private void waitForExitCode() {
        Process process = context.getDebuggeeProcess();
        if (process != null) {
            try {
                process.waitFor(EXIT_CODE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    static GuestException createEndedException() {
        return new GuestException(GuestException.SESSION_ENDED, "The program or its debug session has ended.");
    }

    /** A thread that executes code for a guest, for example an expression or a toString method. */
    private static final class BusyThread {
        private volatile boolean resumeWhenDone;
        /** The primary client asked in vain for the stack, or for something else. */
        private volatile boolean refusedStack;
        private volatile boolean refusedRequest;
    }
}
