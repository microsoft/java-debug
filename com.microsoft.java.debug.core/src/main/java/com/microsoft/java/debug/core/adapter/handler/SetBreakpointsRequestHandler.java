/*******************************************************************************
* Copyright (c) 2017-2022 Microsoft Corporation and others.
* All rights reserved. This program and the accompanying materials
* are made available under the terms of the Eclipse Public License v1.0
* which accompanies this distribution, and is available at
* http://www.eclipse.org/legal/epl-v10.html
*
* Contributors:
*     Microsoft Corporation - initial API and implementation
*******************************************************************************/

package com.microsoft.java.debug.core.adapter.handler;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.apache.commons.io.FilenameUtils;
import org.apache.commons.lang3.StringUtils;

import com.microsoft.java.debug.core.Configuration;
import com.microsoft.java.debug.core.DebugEvent;
import com.microsoft.java.debug.core.DebugException;
import com.microsoft.java.debug.core.DebugSettings;
import com.microsoft.java.debug.core.DebugSettings.Switch;
import com.microsoft.java.debug.core.IBreakpoint;
import com.microsoft.java.debug.core.IDebugSession;
import com.microsoft.java.debug.core.IEvaluatableBreakpoint;
import com.microsoft.java.debug.core.IMethodBreakpoint;
import com.microsoft.java.debug.core.JavaBreakpointLocation;
import com.microsoft.java.debug.core.adapter.AdapterUtils;
import com.microsoft.java.debug.core.adapter.ErrorCode;
import com.microsoft.java.debug.core.adapter.HotCodeReplaceEvent.EventType;
import com.microsoft.java.debug.core.adapter.IDebugAdapterContext;
import com.microsoft.java.debug.core.adapter.IDebugRequestHandler;
import com.microsoft.java.debug.core.adapter.IEvaluationProvider;
import com.microsoft.java.debug.core.adapter.IHotCodeReplaceProvider;
import com.microsoft.java.debug.core.adapter.ISourceLookUpProvider;
import com.microsoft.java.debug.core.protocol.Events;
import com.microsoft.java.debug.core.protocol.Messages.Response;
import com.microsoft.java.debug.core.protocol.Requests.Arguments;
import com.microsoft.java.debug.core.protocol.Requests.Command;
import com.microsoft.java.debug.core.protocol.Requests.SetBreakpointArguments;
import com.microsoft.java.debug.core.protocol.Responses;
import com.microsoft.java.debug.core.protocol.Types;
import com.sun.jdi.BooleanValue;
import com.sun.jdi.Field;
import com.sun.jdi.ObjectReference;
import com.sun.jdi.ReferenceType;
import com.sun.jdi.StringReference;
import com.sun.jdi.ThreadReference;
import com.sun.jdi.VMDisconnectedException;
import com.sun.jdi.Value;
import com.sun.jdi.event.BreakpointEvent;
import com.sun.jdi.event.Event;
import com.sun.jdi.event.EventSet;
import com.sun.jdi.event.StepEvent;
import com.sun.jdi.request.EventRequest;

public class SetBreakpointsRequestHandler implements IDebugRequestHandler {

    private static final Logger logger = Logger.getLogger(Configuration.LOGGER_NAME);

    private boolean registered = false;

    @Override
    public List<Command> getTargetCommands() {
        return Arrays.asList(Command.SETBREAKPOINTS);
    }

    @Override
    public void initialize(IDebugAdapterContext context) {
        IDebugRequestHandler.super.initialize(context);
        IHotCodeReplaceProvider provider = context.getProvider(IHotCodeReplaceProvider.class);
        provider.getEventHub()
            .filter(event -> event.getEventType() == EventType.END)
            .subscribe(event -> {
                try {
                    List<String> classNames = (List<String>) event.getData();
                    reinstallBreakpoints(context, classNames);
                } catch (Exception e) {
                    logger.severe(e.toString());
                }
            });
    }

    @Override
    public CompletableFuture<Response> handle(Command command, Arguments arguments, Response response, IDebugAdapterContext context) {
        if (context.getDebugSession() == null) {
            return AdapterUtils.createAsyncErrorResponse(response, ErrorCode.EMPTY_DEBUG_SESSION, "Empty debug session.");
        }

        if (!registered) {
            registered = true;
            registerBreakpointHandler(context);
        }

        SetBreakpointArguments bpArguments = (SetBreakpointArguments) arguments;
        String sourcePath = normalizeSourcePath(bpArguments.source, context);
        // When breakpoint source path is null or an invalid file path, send an ErrorResponse back.
        if (StringUtils.isBlank(sourcePath)) {
            throw AdapterUtils.createCompletionException(
                String.format("Failed to setBreakpoint. Reason: '%s' is an invalid path.", bpArguments.source.path),
                ErrorCode.SET_BREAKPOINT_FAILURE);
        }

        try {
            List<Types.Breakpoint> res = new ArrayList<>();
            IBreakpoint[] toAdds = this.convertClientBreakpointsToDebugger(sourcePath, bpArguments.breakpoints, context);
            // See the VSCode bug https://github.com/Microsoft/vscode/issues/36471.
            // The source uri sometimes is encoded by VSCode, the debugger will decode it to keep the uri consistent.
            String breakpointSource = AdapterUtils.decodeURIComponent(sourcePath);
            IBreakpoint[] added = bpArguments.addOnly
                    ? context.getBreakpointManager().addBreakpoints(breakpointSource, toAdds)
                    : context.getBreakpointManager().setBreakpoints(breakpointSource, toAdds, bpArguments.sourceModified);
            for (int i = 0; i < bpArguments.breakpoints.length; i++) {
                added[i].setAsync(context.asyncJDWP());
                // For newly added breakpoint, should install it to debuggee first.
                if (toAdds[i] == added[i] && added[i].className() != null) {
                    added[i].install().thenAccept(bp -> {
                        Events.BreakpointEvent bpEvent = new Events.BreakpointEvent("changed", this.convertDebuggerBreakpointToClient(bp, context));
                        context.getProtocolServer().sendEvent(bpEvent);
                    });
                } else if (added[i].className() != null && !bpArguments.addOnly) {
                    if (toAdds[i].getHitCount() != added[i].getHitCount()) {
                        // Update hitCount condition.
                        added[i].setHitCount(toAdds[i].getHitCount());
                    }

                    if (!StringUtils.equals(toAdds[i].getLogMessage(), added[i].getLogMessage())) {
                        added[i].setLogMessage(toAdds[i].getLogMessage());
                    }

                    if (!StringUtils.equals(toAdds[i].getCondition(), added[i].getCondition())) {
                        added[i].setCondition(toAdds[i].getCondition());
                    }

                }
                res.add(this.convertDebuggerBreakpointToClient(added[i], context));
            }
            response.body = new Responses.SetBreakpointsResponseBody(res);
            return CompletableFuture.completedFuture(response);
        } catch (DebugException e) {
            throw AdapterUtils.createCompletionException(
                String.format("Failed to setBreakpoint. Reason: '%s'", e.toString()),
                ErrorCode.SET_BREAKPOINT_FAILURE);
        }
    }

    public static String normalizeSourcePath(Types.Source source, IDebugAdapterContext context) {
        String clientPath = source.path;
        if (AdapterUtils.isWindows()) {
            // VSCode may send drive letters with inconsistent casing which will mess up the key
            // in the BreakpointManager. See https://github.com/Microsoft/vscode/issues/6268
            // Normalize the drive letter casing. Note that drive letters
            // are not localized so invariant is safe here.
            String drivePrefix = FilenameUtils.getPrefix(clientPath);
            if (drivePrefix != null && drivePrefix.length() >= 2
                    && Character.isLowerCase(drivePrefix.charAt(0)) && drivePrefix.charAt(1) == ':') {
                drivePrefix = drivePrefix.substring(0, 2); // d:\ is an illegal regex string, convert it to d:
                clientPath = clientPath.replaceFirst(drivePrefix, drivePrefix.toUpperCase());
            }
        }
        String sourcePath = clientPath;
        if (source.sourceReference != 0 && context.getSourceUri(source.sourceReference) != null) {
            sourcePath = context.getSourceUri(source.sourceReference);
        } else if (StringUtils.isNotBlank(clientPath)) {
            // See the bug https://github.com/Microsoft/vscode/issues/30996
            // Source.path in the SetBreakpointArguments could be a file system path or uri.
            sourcePath = AdapterUtils.convertPath(clientPath, AdapterUtils.isUri(clientPath), context.isDebuggerPathsAreUri());
        }

        return sourcePath;
    }

    private void registerBreakpointHandler(IDebugAdapterContext context) {
        IDebugSession debugSession = context.getDebugSession();
        if (debugSession != null) {
            debugSession.getEventHub().events().filter(debugEvent -> debugEvent.event instanceof BreakpointEvent).subscribe(debugEvent -> {
                try {
                    handleBreakpointEvent(context, debugEvent);
                } catch (VMDisconnectedException e) {
                    // The program has ended.
                } catch (RuntimeException e) {
                    // If it got out of here, this subscriber would never be called again.
                    logger.log(Level.SEVERE, String.format("Failed to handle a breakpoint event: %s", e.toString()), e);
                    debugEvent.shouldResume = true;
                }
            });
        }
    }

    private void handleBreakpointEvent(IDebugAdapterContext context, DebugEvent debugEvent) {
        Event event = debugEvent.event;
        if (debugEvent.eventSet.size() > 1 && debugEvent.eventSet.stream().anyMatch(t -> t instanceof StepEvent)) {
            // The StepEvent and BreakpointEvent are grouped in the same event set only if they occurs at the same location and in the same thread.
            // In order to avoid two duplicated StoppedEvents, the debugger will skip the BreakpointEvent.
        } else {
            ThreadReference bpThread = ((BreakpointEvent) event).thread();
            IEvaluationProvider engine = context.getProvider(IEvaluationProvider.class);
            if (engine.isInEvaluation(bpThread)) {
                return;
            }

            List<Event> breakpointEvents = debugEvent.eventSet.stream().filter(t -> t instanceof BreakpointEvent).collect(Collectors.toList());
            if (breakpointEvents.get(0) != event) {
                // It is handled together with the first one.
                return;
            }

            List<EventRequest> hits = debugEvent.eventSet.stream()
                    .filter(t -> t instanceof BreakpointEvent || SetFunctionBreakpointsRequestHandler.isStop(context, t))
                    .map(Event::request).filter(Objects::nonNull).collect(Collectors.toList());
            if (hits.isEmpty()) {
                // The breakpoint was removed while the event was on its way here, so nobody wants the thread to stop.
                return;
            }

            debugEvent.shouldResume = false;
            handleHits(context, debugEvent, bpThread, hits);
        }
    }

    /**
     * Decides whether a thread stops where it hit breakpoints.
     *
     * <p>There can be more than one, because different lines may be the same place for the JVM, for example the declaration of a method and its
     * first statement. The thread stops once if any of them wants that.</p>
     */
    private void handleHits(IDebugAdapterContext context, DebugEvent debugEvent, ThreadReference thread, List<EventRequest> hits) {
        EventSet eventSet = debugEvent.eventSet;
        // The event of a function breakpoint comes first, but the line is what the user should hear about.
        EventRequest unconditional = hits.stream().filter(hit -> !containsExpression(hit)).reduce((first, second) -> second).orElse(null);

        // Conditions make no difference if the thread stops anyway, but messages are logged nevertheless. So they come before the conditions.
        Deque<EventRequest> toEvaluate = hits.stream().filter(hit -> containsExpression(hit) && (unconditional == null || isLogpoint(hit)))
                .sorted(Comparator.comparing(hit -> !isLogpoint(hit)))
                .collect(Collectors.toCollection(ArrayDeque::new));
        if (toEvaluate.isEmpty()) {
            stop(context, eventSet, thread, unconditional, hits);
        } else {
            // A step that is under way must have noticed the breakpoint before code runs in the thread.
            debugEvent.afterEventSet = () -> CompletableFuture.runAsync(
                () -> evaluateHits(context, eventSet, thread, unconditional, hits, toEvaluate));
        }
    }

    /**
     * Evaluates conditions and log messages one after the other, until one of the conditions is met.
     */
    private void evaluateHits(IDebugAdapterContext context, EventSet eventSet, ThreadReference thread, EventRequest unconditional,
            List<EventRequest> hits, Deque<EventRequest> toEvaluate) {
        IEvaluationProvider engine = context.getProvider(IEvaluationProvider.class);
        EventRequest hit = toEvaluate.poll();
        IEvaluatableBreakpoint breakpoint = (IEvaluatableBreakpoint) getBreakpoint(hit);
        CompletableFuture<Value> evaluation;
        try {
            evaluation = engine.evaluateForBreakpoint(breakpoint, thread);
        } catch (RuntimeException | Error e) {
            // For example, the user has just removed the condition. Without a decision the thread would be suspended for ever.
            evaluation = CompletableFuture.failedFuture(e);
        }
        evaluation.whenComplete((value, ex) -> {
            boolean resume = handleEvaluationResult(context, thread, breakpoint, value, ex);
            // Clear the evaluation environment caused by above evaluation.
            engine.clearState(thread);

            if (!resume) {
                if (!isDisconnected(ex)) {
                    stop(context, eventSet, thread, hit, hits);
                }
                return;
            }

            hits.remove(hit);
            if (!toEvaluate.isEmpty()) {
                evaluateHits(context, eventSet, thread, unconditional, hits, toEvaluate);
            } else if (unconditional != null) {
                stop(context, eventSet, thread, unconditional, hits);
            } else {
                eventSet.resume();
            }
        });
    }

    /**
     * Reports that a thread stopped.
     *
     * @param cause
     *              the breakpoint that decided it.
     * @param hits
     *              all breakpoints that wanted it, or may have wanted it.
     */
    private void stop(IDebugAdapterContext context, EventSet eventSet, ThreadReference thread, EventRequest cause, List<EventRequest> hits) {
        String breakpointName = computeBreakpointName(cause);
        context.getStepResultManager().cancelPendingStep(thread.uniqueID());
        boolean allThreadsStopped = eventSet.suspendPolicy() == EventRequest.SUSPEND_ALL;
        context.getThreadCache().addEventThread(thread, breakpointName, allThreadsStopped);
        Events.StoppedEvent stoppedEvent = new Events.StoppedEvent(breakpointName, thread.uniqueID(), allThreadsStopped);
        stoppedEvent.hitBreakpointIds = hits.stream().mapToInt(hit -> getId(getBreakpoint(hit))).distinct().toArray();
        context.getProtocolServer().sendEvent(stoppedEvent);
    }

    /** Gets the breakpoint, which can also be a function breakpoint. */
    private static Object getBreakpoint(EventRequest request) {
        return request.getProperty(IBreakpoint.REQUEST_BREAKPOINT);
    }

    private static boolean containsExpression(EventRequest request) {
        Object breakpoint = getBreakpoint(request);
        return breakpoint instanceof IEvaluatableBreakpoint && ((IEvaluatableBreakpoint) breakpoint).containsEvaluatableExpression();
    }

    private static boolean isLogpoint(EventRequest request) {
        return ((IEvaluatableBreakpoint) getBreakpoint(request)).containsLogpointExpression();
    }

    private static boolean isDisconnected(Throwable error) {
        return error != null && (error instanceof VMDisconnectedException || error.getCause() instanceof VMDisconnectedException);
    }

    private String computeBreakpointName(EventRequest request) {
        switch ((int) request.getProperty(IBreakpoint.REQUEST_TYPE)) {
            case IBreakpoint.REQUEST_TYPE_LAMBDA:
                return "lambda breakpoint";
            case IBreakpoint.REQUEST_TYPE_METHOD:
                return "function breakpoint";
            default:
                return "breakpoint";
        }
    }

    /**
     * Check whether the condition expression is satisfied, and return a boolean value to determine to resume the thread or not.
     */
    public static boolean handleEvaluationResult(IDebugAdapterContext context, ThreadReference bpThread, IEvaluatableBreakpoint breakpoint,
        Value value, Throwable ex) {
        if (StringUtils.isNotBlank(breakpoint.getLogMessage())) {
            if (ex != null) {
                logger.log(Level.SEVERE, String.format("[Logpoint]: %s", ex.getMessage() != null ? ex.getMessage() : ex.toString()), ex);
                context.getProtocolServer().sendEvent(new Events.UserNotificationEvent(
                    Events.UserNotificationEvent.NotificationType.ERROR,
                    String.format("[Logpoint] Log message '%s' error: %s", breakpoint.getLogMessage(), ex.getMessage()),
                    getId(breakpoint)));
            } else if (value != null) {
                if (value instanceof StringReference) {
                    String message = ((StringReference) value).value();
                    context.getProtocolServer().sendEvent(Events.OutputEvent.createConsoleOutput(
                        message + System.lineSeparator()));
                }
            }
            return true;
        } else {
            boolean resume = false;
            boolean resultNotBoolean = false;
            if (value != null && ex == null) {
                if (value instanceof BooleanValue) {
                    resume = !((BooleanValue) value).booleanValue();
                } else if (value instanceof ObjectReference
                        && ((ObjectReference) value).type().name().equals("java.lang.Boolean")) {
                    // get boolean value from java.lang.Boolean object
                    Field field = ((ReferenceType) ((ObjectReference) value).type()).fieldByName("value");
                    resume = !((BooleanValue) ((ObjectReference) value).getValue(field)).booleanValue();
                } else {
                    resultNotBoolean = true;
                }
            }
            if (resume) {
                return true;
            } else {
                if (context.isVmTerminated()) {
                    // do nothing
                } else if (ex != null) {
                    if (!isDisconnected(ex)) {
                        logger.log(Level.SEVERE, String.format("[ConditionalBreakpoint]: %s", ex.getMessage() != null ? ex.getMessage() : ex.toString()), ex);
                        context.getProtocolServer().sendEvent(new Events.UserNotificationEvent(
                                Events.UserNotificationEvent.NotificationType.ERROR,
                                String.format("Breakpoint condition '%s' error: %s", breakpoint.getCondition(), ex.getMessage()),
                                getId(breakpoint)));
                    }
                } else if (value == null || resultNotBoolean) {
                    context.getProtocolServer().sendEvent(new Events.UserNotificationEvent(
                            Events.UserNotificationEvent.NotificationType.WARNING,
                            String.format("Result of breakpoint condition '%s' is not a boolean, please correct your expression.", breakpoint.getCondition()),
                            getId(breakpoint)));
                }
                return false;
            }
        }
    }

    private static Integer getId(Object breakpoint) {
        if (breakpoint instanceof IMethodBreakpoint) {
            return (Integer) ((IMethodBreakpoint) breakpoint).getProperty("id");
        }
        return breakpoint instanceof IBreakpoint ? (Integer) ((IBreakpoint) breakpoint).getProperty("id") : null;
    }

    private Types.Breakpoint convertDebuggerBreakpointToClient(IBreakpoint breakpoint, IDebugAdapterContext context) {
        int id = (int) breakpoint.getProperty("id");
        boolean verified = breakpoint.getProperty("verified") != null && (boolean) breakpoint.getProperty("verified");
        int lineNumber = AdapterUtils.convertLineNumber(breakpoint.sourceLocation().lineNumberInSourceFile(),
                                            context.isDebuggerLinesStartAt1(), context.isClientLinesStartAt1());
        return new Types.Breakpoint(id, verified, lineNumber, "");
    }

    private IBreakpoint[] convertClientBreakpointsToDebugger(String sourceFile, Types.SourceBreakpoint[] sourceBreakpoints, IDebugAdapterContext context)
            throws DebugException {
        Types.SourceBreakpoint[] debugSourceBreakpoints = Stream.of(sourceBreakpoints).map(sourceBreakpoint -> {
            int line = AdapterUtils.convertLineNumber(sourceBreakpoint.line, context.isClientLinesStartAt1(), context.isDebuggerLinesStartAt1());
            int column = AdapterUtils.convertColumnNumber(sourceBreakpoint.column, context.isClientColumnsStartAt1(), context.isDebuggerColumnsStartAt1());
            return new Types.SourceBreakpoint(line, column);
        }).toArray(Types.SourceBreakpoint[]::new);

        ISourceLookUpProvider sourceProvider = context.getProvider(ISourceLookUpProvider.class);
        JavaBreakpointLocation[] locations = sourceProvider.getBreakpointLocations(sourceFile, debugSourceBreakpoints);
        IBreakpoint[] breakpoints = new IBreakpoint[locations.length];
        for (int i = 0; i < locations.length; i++) {
            int hitCount = 0;
            try {
                hitCount = Integer.parseInt(sourceBreakpoints[i].hitCondition);
            } catch (NumberFormatException e) {
                hitCount = 0; // If hitCount is an illegal number, ignore hitCount condition.
            }

            if (DebugSettings.getCurrent().debugSupportOnDecompiledSource == Switch.ON) {
                // Align the decompiled line with the original line.
                int[] lineMappings = sourceProvider.getDecompiledLineMappings(sourceFile);
                if (locations[i] != null && lineMappings != null) {
                    int lineNumberInSourceFile = locations[i].lineNumber();
                    int[] originalLines = AdapterUtils.binarySearchMappedLines(lineMappings, lineNumberInSourceFile);
                    if (originalLines != null && originalLines.length > 0) {
                        locations[i].setLineNumberInSourceFile(lineNumberInSourceFile);
                        locations[i].setLineNumber(originalLines[0]);
                    }
                }
            }
            breakpoints[i] = context.getDebugSession().createBreakpoint(locations[i], hitCount, sourceBreakpoints[i].condition,
                sourceBreakpoints[i].logMessage);
            if (sourceProvider.supportsRealtimeBreakpointVerification() && StringUtils.isNotBlank(locations[i].className())) {
                breakpoints[i].putProperty("verified", true);
            }
        }
        return breakpoints;
    }

    private void reinstallBreakpoints(IDebugAdapterContext context, List<String> typenames) {
        if (typenames == null || typenames.isEmpty()) {
            return;
        }
        IBreakpoint[] breakpoints = context.getBreakpointManager().getBreakpoints();

        for (IBreakpoint breakpoint : breakpoints) {
            if (typenames.contains(breakpoint.className())) {
                try {
                    breakpoint.close();
                    breakpoint.install().thenAccept(bp -> {
                        Events.BreakpointEvent bpEvent = new Events.BreakpointEvent("new", this.convertDebuggerBreakpointToClient(bp, context));
                        context.getProtocolServer().sendEvent(bpEvent);
                    });
                } catch (Exception e) {
                    logger.log(Level.SEVERE, String.format("Remove breakpoint exception: %s", e.toString()), e);
                }
            }
        }
    }
}
