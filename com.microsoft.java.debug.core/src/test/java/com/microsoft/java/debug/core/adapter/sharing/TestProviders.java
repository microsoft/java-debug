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

import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

import com.microsoft.java.debug.core.DebugException;
import com.microsoft.java.debug.core.IEvaluatableBreakpoint;
import com.microsoft.java.debug.core.JavaBreakpointLocation;
import com.microsoft.java.debug.core.adapter.HotCodeReplaceEvent;
import com.microsoft.java.debug.core.adapter.ICompletionsProvider;
import com.microsoft.java.debug.core.adapter.IEvaluationProvider;
import com.microsoft.java.debug.core.adapter.IHotCodeReplaceProvider;
import com.microsoft.java.debug.core.adapter.IProviderContext;
import com.microsoft.java.debug.core.adapter.ISourceLookUpProvider;
import com.microsoft.java.debug.core.adapter.IVirtualMachineManagerProvider;
import com.microsoft.java.debug.core.adapter.ProviderContext;
import com.microsoft.java.debug.core.protocol.Types;
import com.sun.jdi.ClassType;
import com.sun.jdi.LocalVariable;
import com.sun.jdi.ObjectReference;
import com.sun.jdi.StackFrame;
import com.sun.jdi.ThreadReference;
import com.sun.jdi.Value;

import io.reactivex.Observable;

/**
 * What the debug adapter needs from its environment, for programs that consist of one source file without a package.
 */
final class TestProviders {
    private static final String CLASS_NAME = "Workers";

    private TestProviders() {
    }

    /**
     * Creates the providers.
     *
     * @param source the source file of the program
     * @param lines  its lines. A breakpoint is possible on those that have code and a comment at the end.
     */
    static IProviderContext create(Path source, List<String> lines) {
        ProviderContext context = new ProviderContext();
        context.registerProvider(IVirtualMachineManagerProvider.class, (IVirtualMachineManagerProvider) SocketLauncher::createManager);
        context.registerProvider(ISourceLookUpProvider.class, new SourceLookUp(source, lines));
        context.registerProvider(IEvaluationProvider.class, new Evaluation());
        context.registerProvider(IHotCodeReplaceProvider.class, new HotCodeReplace());
        context.registerProvider(ICompletionsProvider.class, (ICompletionsProvider) (frame, snippet, line, column) -> Collections.emptyList());
        return context;
    }

    private static final class SourceLookUp implements ISourceLookUpProvider {
        private final Path source;
        private final List<String> lines;

        private SourceLookUp(Path source, List<String> lines) {
            this.source = source;
            this.lines = lines;
        }

        @Override
        public boolean supportsRealtimeBreakpointVerification() {
            return true;
        }

        @Override
        public JavaBreakpointLocation[] getBreakpointLocations(String sourceUri, Types.SourceBreakpoint[] sourceBreakpoints) {
            JavaBreakpointLocation[] locations = new JavaBreakpointLocation[sourceBreakpoints.length];
            for (int i = 0; i < locations.length; i++) {
                int line = sourceBreakpoints[i].line;
                locations[i] = new JavaBreakpointLocation(line, sourceBreakpoints[i].column);
                String text = lines.get(line - 1);
                if (text.contains("; // ") || text.contains("{ // ")) {
                    locations[i].setClassName(text.contains("// count") ? CLASS_NAME + "$Order" : CLASS_NAME);
                }
                if (text.contains("// declaration")) {
                    locations[i].setMethodName("finish");
                    locations[i].setMethodSignature("(I)V");
                } else if (text.contains("// constructor")) {
                    // That is how the source calls it. The JVM has another name.
                    locations[i].setMethodName("Order");
                    locations[i].setMethodSignature("(Ljava/lang/String;I)V");
                }
            }
            return locations;
        }

        @Override
        public String[] getFullyQualifiedName(String uri, int[] sourceLines, int[] columns) {
            throw new UnsupportedOperationException();
        }

        @Override
        public String getSourceFileURI(String fullyQualifiedName, String sourcePath) {
            return fullyQualifiedName.startsWith("java.") ? null : source.toUri().toString();
        }

        @Override
        public String getSourceContents(String uri) {
            return null;
        }

        @Override
        public List<MethodInvocation> findMethodInvocations(String uri, int line) {
            if (!lines.get(line - 1).contains("// total")) {
                return Collections.emptyList();
            }
            MethodInvocation invocation = new MethodInvocation();
            invocation.expression = "order.getTotal()";
            invocation.methodName = "getTotal";
            invocation.methodSignature = "()I";
            invocation.declaringTypeName = CLASS_NAME + "$Order";
            invocation.lineStart = line;
            invocation.lineEnd = line;
            return Collections.singletonList(invocation);
        }
    }

    /**
     * Evaluates the name of a local variable, a call of a static method without arguments, and the comparison of a variable with a number.
     * A log message is taken as it is. The expression "fail()" ends with an error, not with an exception.
     */
    private static final class Evaluation implements IEvaluationProvider {
        private final Set<Long> busyThreads = ConcurrentHashMap.newKeySet();

        @Override
        public boolean isInEvaluation(ThreadReference thread) {
            return busyThreads.contains(thread.uniqueID());
        }

        @Override
        public CompletableFuture<Value> evaluate(String expression, ThreadReference thread, int depth) {
            prepare(thread);
            return run(thread, () -> evaluateNow(expression, thread, depth));
        }

        /**
         * Makes sure that a stopped thread can run methods. The JVM resumes it only once for that.
         */
        private static void prepare(ThreadReference thread) {
            while (thread.suspendCount() > 1) {
                thread.resume();
            }
        }

        private static Value evaluateNow(String expression, ThreadReference thread, int depth) throws Exception {
            if ("fail()".equals(expression)) {
                throw new NoSuchMethodError("The host is older than expected");
            }
            StackFrame frame = thread.frame(depth);
            if (expression.endsWith("()")) {
                ClassType type = (ClassType) thread.virtualMachine().classesByName(CLASS_NAME).get(0);
                return type.invokeMethod(thread, type.methodsByName(expression.substring(0, expression.length() - 2)).get(0),
                        Collections.emptyList(), ObjectReference.INVOKE_SINGLE_THREADED);
            }
            String[] sides = expression.split("==");
            LocalVariable variable = frame.visibleVariableByName(sides[0].trim());
            if (variable == null) {
                throw new DebugException(sides[0].trim() + " cannot be resolved to a variable");
            }
            Value value = frame.getValue(variable);
            return sides.length == 1 ? value : thread.virtualMachine().mirrorOf(value.toString().equals(sides[1].trim()));
        }

        @Override
        public CompletableFuture<Value> evaluate(String expression, ObjectReference thisContext, ThreadReference thread) {
            throw new UnsupportedOperationException();
        }

        @Override
        public CompletableFuture<Value> evaluateForBreakpoint(IEvaluatableBreakpoint breakpoint, ThreadReference thread) {
            if (breakpoint.containsLogpointExpression()) {
                return CompletableFuture.completedFuture(thread.virtualMachine().mirrorOf(breakpoint.getLogMessage()));
            }
            return run(thread, () -> evaluateNow(breakpoint.getCondition(), thread, 0));
        }

        @Override
        public CompletableFuture<Value> invokeMethod(ObjectReference thisContext, String methodName, String methodSignature, Value[] args,
                ThreadReference thread, boolean invokeSuper) {
            prepare(thread);
            return run(thread, () -> thisContext.invokeMethod(thread, thisContext.referenceType().methodsByName(methodName, methodSignature).get(0),
                    args == null ? Collections.emptyList() : List.of(args), ObjectReference.INVOKE_SINGLE_THREADED));
        }

        private CompletableFuture<Value> run(ThreadReference thread, Evaluator evaluator) {
            busyThreads.add(thread.uniqueID());
            try {
                return CompletableFuture.completedFuture(evaluator.evaluate());
            } catch (Exception e) {
                return CompletableFuture.failedFuture(e);
            } finally {
                busyThreads.remove(thread.uniqueID());
            }
        }

        @Override
        public void clearState(ThreadReference thread) {
            // It has none.
        }

        private interface Evaluator {
            Value evaluate() throws Exception;
        }
    }

    private static final class HotCodeReplace implements IHotCodeReplaceProvider {
        @Override
        public void onClassRedefined(Consumer<List<String>> consumer) {
            // It never happens.
        }

        @Override
        public CompletableFuture<List<String>> redefineClasses() {
            return CompletableFuture.completedFuture(Collections.emptyList());
        }

        @Override
        public Observable<HotCodeReplaceEvent> getEventHub() {
            return Observable.empty();
        }
    }
}
