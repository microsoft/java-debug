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
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;

import org.apache.commons.lang3.StringUtils;

import com.google.gson.JsonObject;
import com.microsoft.java.debug.core.JdiExceptionReference;
import com.microsoft.java.debug.core.adapter.AdapterUtils;
import com.microsoft.java.debug.core.adapter.IEvaluationProvider;
import com.microsoft.java.debug.core.adapter.ThreadCache;
import com.microsoft.java.debug.core.protocol.Events;
import com.microsoft.java.debug.core.protocol.Requests.Command;
import com.microsoft.java.debug.core.protocol.Responses;
import com.microsoft.java.debug.core.protocol.Types;
import com.sun.jdi.ObjectReference;
import com.sun.jdi.StringReference;
import com.sun.jdi.ThreadReference;
import com.sun.jdi.Value;

/**
 * What guests do with a stopped thread: look at its stack and variables, evaluate expressions and change values.
 */
final class InspectOperations {
    private static final int MAX_VALUE_LENGTH = 100_000;
    private static final int MAX_EVALUATION_MS = 600_000;

    private final SharedSession session;

    InspectOperations(SharedSession session) {
        this.session = session;
    }

    Object stackTrace(GuestArguments arguments) throws GuestException {
        long threadId = arguments.requireLong("threadId");
        int startFrame = arguments.getInt("startFrame", 0, 0, Integer.MAX_VALUE);
        StopTracker.Stop stop = requireStop(threadId);
        Responses.StackTraceResponseBody stack = loadStack(threadId, startFrame, arguments.getInt("levels", 20, 1, 1_000));
        List<SharedTypes.FrameInfo> frames = new ArrayList<>();
        for (Types.StackFrame frame : stack.stackFrames) {
            frames.add(describeFrame(frame, startFrame + frames.size()));
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("stopId", stop.stopId);
        body.put("threadName", session.context.getThreadCache().getThreadName(threadId));
        body.put("totalFrames", stack.totalFrames);
        body.put("frames", frames);
        return body;
    }

    private SharedTypes.FrameInfo describeFrame(Types.StackFrame frame, int index) {
        SharedTypes.FrameInfo info = new SharedTypes.FrameInfo();
        info.index = index;
        info.name = frame.name;
        // A frame without a known line has this hint.
        info.line = "subtle".equals(frame.presentationHint) ? 0
                : AdapterUtils.convertLineNumber(frame.line, session.context.isClientLinesStartAt1(), true);
        info.column = AdapterUtils.convertColumnNumber(frame.column, session.context.isClientColumnsStartAt1(), true);
        if (frame.source != null) {
            info.source = new SharedTypes.SourceInfo();
            info.source.name = frame.source.name;
            info.source.path = BreakpointOperations.toFilePath(frame.source.path);
            info.source.sourceReference = frame.source.sourceReference;
        }
        return info;
    }

    private Responses.StackTraceResponseBody loadStack(long threadId, int startFrame, int levels) throws GuestException {
        JsonObject arguments = new JsonObject();
        arguments.addProperty("threadId", threadId);
        arguments.addProperty("startFrame", startFrame);
        arguments.addProperty("levels", levels);
        ThreadCache cache = session.context.getThreadCache();
        Set<String> decompiledClasses = cache.getDecompiledClassesByThread(threadId);
        Responses.StackTraceResponseBody stack = session.adapter.call(Command.STACKTRACE, arguments, Responses.StackTraceResponseBody.class,
                GuestException.INTERNAL_ERROR);
        if (decompiledClasses != null) {
            // The debug adapter only remembers those of the last request, but the primary client may show more frames than we asked for.
            Set<String> allClasses = new HashSet<>(decompiledClasses);
            Set<String> current = cache.getDecompiledClassesByThread(threadId);
            allClasses.addAll(current == null ? Collections.emptySet() : current);
            cache.setDecompiledClassesByThread(threadId, allClasses);
        }
        return stack;
    }

    /**
     * Gets the id by which the debug adapter knows a frame. All frames above it are loaded as well, so that the cached frames of the thread
     * all belong to the current stop.
     */
    private int findFrameId(long threadId, int index) throws GuestException {
        Responses.StackTraceResponseBody stack = loadStack(threadId, 0, index + 1);
        if (stack.stackFrames.length <= index) {
            throw new GuestException(GuestException.NO_SUCH_FRAME, stack.totalFrames == 0 ? String.format("Thread %d has no stack frames.", threadId)
                    : String.format("Thread %d has only %d stack frames. The first one has the index 0.", threadId, stack.totalFrames));
        }
        return stack.stackFrames[index].id;
    }

    CompletableFuture<Object> variables(GuestArguments arguments) throws GuestException {
        int start = arguments.getInt("start", 0, 0, Integer.MAX_VALUE);
        int count = arguments.getInt("count", 100, 1, 1_000);
        Container container = findContainer(arguments);
        // The debug adapter may call size() and toString() of the values.
        return session.runInProgram(container.threadId, () -> {
            boolean isIndexed = container.indexedCount > 0;
            List<Types.Variable> variables = isIndexed ? loadElements(container, start, count) : loadVariables(container.reference, null, null);
            int total = isIndexed ? container.indexedCount : variables.size();
            if (!isIndexed) {
                variables = variables.subList(Math.min(start, total), (int) Math.min((long) start + count, total));
            }
            List<SharedTypes.VariableInfo> infos = new ArrayList<>();
            for (Types.Variable variable : variables) {
                infos.add(describe(container, variable.name, variable.value, variable.type, variable.variablesReference, variable.indexedVariables,
                        variable.evaluateName));
            }
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("stopId", container.stopId);
            body.put("variables", infos);
            body.put("start", start);
            body.put("total", total);
            return body;
        });
    }

    private List<Types.Variable> loadElements(Container container, int start, int count) throws GuestException {
        if (start >= container.indexedCount) {
            return Collections.emptyList();
        }
        List<Types.Variable> elements = loadVariables(container.reference, start, Math.min(count, container.indexedCount - start));
        // Some collections can't be loaded in parts.
        return elements.size() > count ? elements.subList(start, Math.min(start + count, elements.size())) : elements;
    }

    private List<Types.Variable> loadVariables(int reference, Integer start, Integer count) throws GuestException {
        JsonObject arguments = new JsonObject();
        arguments.addProperty("variablesReference", reference);
        if (count != null) {
            arguments.addProperty("start", start);
            arguments.addProperty("count", count);
        }
        Types.Variable[] variables = session.adapter.call(Command.VARIABLES, arguments, Responses.VariablesResponseBody.class,
                GuestException.INTERNAL_ERROR).variables;
        if (variables.length == 1 && variables[0].name.isEmpty() && variables[0].variablesReference > 0) {
            // A value that is loaded lazily takes one more step.
            return loadVariables(variables[0].variablesReference, start, count);
        }
        if (variables.length == 1 && variables[0].type == null && variables[0].variablesReference == 0 && "".equals(variables[0].value)) {
            // It only says that there are no fields.
            return Collections.emptyList();
        }
        return Arrays.asList(variables);
    }

    CompletableFuture<Object> evaluate(GuestArguments arguments) throws GuestException {
        long threadId = arguments.requireLong("threadId");
        int frameIndex = arguments.getInt("frameIndex", 0, 0, Integer.MAX_VALUE - 1);
        String expression = arguments.requireString("expression");
        final int timeoutMs = arguments.getInt("timeoutMs", 30_000, 100, MAX_EVALUATION_MS);
        checkClaim(threadId, arguments);
        StopTracker.Stop stop = requireStop(threadId);
        JsonObject evaluateArguments = new JsonObject();
        evaluateArguments.addProperty("expression", expression);
        evaluateArguments.addProperty("frameId", findFrameId(threadId, frameIndex));
        evaluateArguments.addProperty("context", "repl");

        CompletableFuture<Object> work = session.runInProgram(threadId, () -> {
            Responses.EvaluateResponseBody result = session.adapter.call(Command.EVALUATE, evaluateArguments, Responses.EvaluateResponseBody.class,
                    GuestException.EVALUATION_FAILED);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("stopId", stop.stopId);
            body.put("value", describe(new Container(threadId, stop.stopId, 0, 0), null, result.result, result.type, result.variablesReference,
                    result.indexedVariables, result.variablesReference > 0 ? expression : null));
            return body;
        });
        CompletableFuture<Object> answer = new CompletableFuture<>();
        Future<?> timer = GuestExecutor.schedule(() -> answer.completeExceptionally(new GuestException(GuestException.TIMEOUT, String.format(
                "The expression was not finished after %d ms. It still runs, and thread %d can't be used until it is finished.", timeoutMs, threadId))),
                timeoutMs);
        work.whenComplete((value, error) -> {
            timer.cancel(false);
            if (canChangeState(expression)) {
                refreshVariables(threadId, stop);
            }
            if (error == null) {
                answer.complete(value);
            } else {
                answer.completeExceptionally(explain(error, expression, stop));
            }
        });
        return answer;
    }

    /**
     * Adds what the agent can do about it if an evaluation failed because the thread stopped at a random place.
     */
    private static Throwable explain(Throwable error, String expression, StopTracker.Stop stop) {
        GuestException reason = AdapterClient.toGuestException(error, GuestException.EVALUATION_FAILED);
        if (!GuestException.EVALUATION_FAILED.equals(reason.getCode()) || !"pause".equals(stop.reason) || !expression.contains("(")) {
            return reason;
        }
        return new GuestException(reason.getCode(), String.format("%s Thread %d was paused, and methods can only be called in a thread that stopped at a "
                + "breakpoint or after a step. Do one step out, then try again.", StringUtils.appendIfMissing(reason.getMessage(), ".", "!"), stop.threadId),
                reason);
    }

    /**
     * Whether evaluating an expression can change the program. That takes a call or an assignment.
     */
    private static boolean canChangeState(String expression) {
        return StringUtils.containsAny(expression, '(', '=') || expression.contains("++") || expression.contains("--");
    }

    private void refreshVariables(long threadId, StopTracker.Stop stop) {
        synchronized (session.lock) {
            if (session.stops.get(threadId) != stop) {
                return;
            }
        }
        session.tellPrimaryToRefresh(Events.InvalidatedAreas.VARIABLES, threadId);
    }

    Object setVariable(GuestArguments arguments) throws GuestException {
        String name = arguments.requireString("name");
        final String value = arguments.requireString("value");
        String handle = arguments.getString("handle");
        checkClaim(handle != null ? Container.parse(handle).threadId : arguments.requireLong("threadId"), arguments);
        Container container = findContainer(arguments);
        JsonObject setArguments = new JsonObject();
        setArguments.addProperty("variablesReference", container.reference);
        setArguments.addProperty("name", name);
        setArguments.addProperty("value", value);
        Responses.SetVariablesResponseBody result = session.adapter.call(Command.SETVARIABLE, setArguments, Responses.SetVariablesResponseBody.class,
                GuestException.EVALUATION_FAILED);
        session.tellPrimaryToRefresh(Events.InvalidatedAreas.VARIABLES, container.threadId);
        return Collections.singletonMap("value", describe(container, name, result.value, result.type, result.variablesReference,
                result.indexedVariables, null));
    }

    CompletableFuture<Object> exceptionInfo(GuestArguments arguments) throws GuestException {
        long threadId = arguments.requireLong("threadId");
        requireStop(threadId);
        JdiExceptionReference reference = session.context.getExceptionManager().getException(threadId);
        if (reference == null) {
            throw new GuestException(GuestException.INVALID_REQUEST, String.format("Thread %d did not stop because of an exception.", threadId));
        }
        ThreadReference thread = session.getThreadOperations().findThread(threadId);
        return session.runInProgram(threadId, () -> {
            String className = reference.exception.type().name();
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("exceptionId", className);
            body.put("description", StringUtils.defaultString(callToString(reference.exception, thread), className));
            body.put("uncaught", reference.isUncaught);
            return body;
        });
    }

    /**
     * Calls toString() of an object. The request "exceptionInfo" of the debug adapter does that too, but it gives up after a few seconds while the
     * method goes on, and the thread would stop at breakpoints in it.
     *
     * @return the text, or null if there is none
     */
    private String callToString(ObjectReference object, ThreadReference thread) throws InterruptedException {
        try {
            Value text = session.context.getProvider(IEvaluationProvider.class)
                    .invokeMethod(object, "toString", "()Ljava/lang/String;", null, thread, false).get();
            return text instanceof StringReference ? ((StringReference) text).value() : null;
        } catch (ExecutionException e) {
            return null;
        }
    }

    Object source(GuestArguments arguments) throws GuestException {
        JsonObject sourceArguments = new JsonObject();
        sourceArguments.addProperty("sourceReference", arguments.requireLong("sourceReference"));
        return Collections.singletonMap("content", session.adapter.call(Command.SOURCE, sourceArguments, Responses.SourceResponseBody.class,
                GuestException.INTERNAL_ERROR).content);
    }

    private StopTracker.Stop requireStop(long threadId) throws GuestException {
        ThreadOperations threads = session.getThreadOperations();
        threads.findThread(threadId);
        synchronized (session.lock) {
            return threads.requireStop(threadId);
        }
    }

    private void checkClaim(long threadId, GuestArguments arguments) throws GuestException {
        String claimId = arguments.getString("claimId");
        synchronized (session.lock) {
            session.getThreadOperations().checkClaim(threadId, claimId);
        }
    }

    /**
     * Finds what the variables belong to: either a frame, or the value that a handle stands for.
     */
    private Container findContainer(GuestArguments arguments) throws GuestException {
        String handle = arguments.getString("handle");
        if (handle != null) {
            Container container = Container.parse(handle);
            StopTracker.Stop stop;
            synchronized (session.lock) {
                stop = session.stops.get(container.threadId);
            }
            if (stop == null || stop.stopId != container.stopId) {
                throw new GuestException(GuestException.STALE_HANDLE,
                        "The handle is no longer good, because the thread ran in the meantime. Load the variables of the frame again.");
            }
            requireStop(container.threadId);
            return container;
        }

        long threadId = arguments.requireLong("threadId");
        StopTracker.Stop stop = requireStop(threadId);
        JsonObject scopesArguments = new JsonObject();
        scopesArguments.addProperty("frameId", findFrameId(threadId, arguments.getInt("frameIndex", 0, 0, Integer.MAX_VALUE - 1)));
        Types.Scope[] scopes = session.adapter.call(Command.SCOPES, scopesArguments, Responses.ScopesResponseBody.class,
                GuestException.INTERNAL_ERROR).scopes;
        if (scopes.length == 0) {
            throw new GuestException(GuestException.THREAD_RUNNING, String.format("Thread %d is running.", threadId));
        }
        return new Container(threadId, stop.stopId, scopes[0].variablesReference, 0);
    }

    private static SharedTypes.VariableInfo describe(Container container, String name, String value, String type, int reference, int indexedCount,
            String evaluateName) {
        SharedTypes.VariableInfo info = new SharedTypes.VariableInfo();
        info.name = name;
        info.value = value != null && value.length() > MAX_VALUE_LENGTH
                ? String.format("%s... (%d characters)", value.substring(0, MAX_VALUE_LENGTH), value.length()) : value;
        info.type = StringUtils.trimToNull(type);
        info.handle = reference > 0 ? new Container(container.threadId, container.stopId, reference, indexedCount).toString() : null;
        info.indexedCount = indexedCount > 0 ? (Integer) indexedCount : null;
        info.evaluateName = evaluateName;
        return info;
    }

    /** Something with variables, as it is during one stop of a thread. */
    private static final class Container {
        private final long threadId;
        private final long stopId;
        private final int reference;
        private final int indexedCount;

        private Container(long threadId, long stopId, int reference, int indexedCount) {
            this.threadId = threadId;
            this.stopId = stopId;
            this.reference = reference;
            this.indexedCount = indexedCount;
        }

        private static Container parse(String handle) throws GuestException {
            String[] parts = handle.split("\\.");
            try {
                if (parts.length == 4) {
                    return new Container(Long.parseLong(parts[0]), Long.parseLong(parts[1]), Integer.parseInt(parts[2]), Integer.parseInt(parts[3]));
                }
            } catch (NumberFormatException e) {
                // It is reported below.
            }
            throw new GuestException(GuestException.INVALID_REQUEST, "'handle' must be a value that came with a variable.");
        }

        @Override
        public String toString() {
            return threadId + "." + stopId + "." + reference + "." + indexedCount;
        }
    }
}
