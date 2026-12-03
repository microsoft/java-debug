/*******************************************************************************
 * Copyright (c) 2017-2021 Microsoft Corporation and others.
 * All rights reserved. This program and the accompanying materials
 * are made available under the terms of the Eclipse Public License v1.0
 * which accompanies this distribution, and is available at
 * http://www.eclipse.org/legal/epl-v10.html
 *
 * Contributors:
 *     Microsoft Corporation - initial API and implementation
*******************************************************************************/

package com.microsoft.java.debug.plugin.internal;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import org.eclipse.jdi.internal.VirtualMachineImpl;
import org.eclipse.jdi.internal.VirtualMachineManagerImpl;
import org.eclipse.jdi.internal.connect.SocketLaunchingConnectorImpl;
import org.eclipse.jdi.internal.connect.SocketListeningConnectorImpl;

import com.microsoft.java.debug.core.DebugUtility;
import com.microsoft.java.debug.core.LaunchException;
import com.sun.jdi.VirtualMachine;
import com.sun.jdi.connect.Connector;
import com.sun.jdi.connect.IllegalConnectorArgumentsException;
import com.sun.jdi.connect.LaunchingConnector;
import com.sun.jdi.connect.VMStartException;

/**
 * An advanced launching connector that supports cwd and enviroment variables.
 *
 */
public class AdvancedLaunchingConnector extends SocketLaunchingConnectorImpl implements LaunchingConnector {
    private static final int ACCEPT_TIMEOUT = 10 * 1000;
    private static final long PROCESS_TERMINATE_TIMEOUT_MS = 2_000L;
    private static final long PROCESS_FORCE_TERMINATE_TIMEOUT_MS = 2_000L;
    private static final long STREAM_DRAIN_TIMEOUT_MS = 2_000L;
    private static final int MAX_DIAGNOSTIC_BYTES = 64 * 1024;

    public AdvancedLaunchingConnector(VirtualMachineManagerImpl virtualMachineManager) {
        super(virtualMachineManager);
    }

    @Override
    public Map<String, Argument> defaultArguments() {
        Map<String, Argument> defaultArgs = super.defaultArguments();

        Argument cwdArg = new JDIStringArgumentImpl(DebugUtility.CWD, "Current working directory", DebugUtility.CWD, false);
        cwdArg.setValue(null);
        defaultArgs.put(DebugUtility.CWD, cwdArg);

        Argument envArg = new JDIStringArgumentImpl(DebugUtility.ENV, "Environment variables", DebugUtility.ENV, false);
        envArg.setValue(null);
        defaultArgs.put(DebugUtility.ENV, envArg);

        return defaultArgs;
    }

    @Override
    public String name() {
        return "com.microsoft.java.debug.AdvancedLaunchingConnector";
    }

    @Override
    public VirtualMachine launch(Map<String, ? extends Argument> connectionArgs)
            throws IOException, IllegalConnectorArgumentsException, VMStartException {
        String cwd = connectionArgs.get(DebugUtility.CWD).value();
        File workingDir = null;
        if (cwd != null && Files.isDirectory(Paths.get(cwd))) {
            workingDir = new File(cwd);
        }

        String[] envVars = null;
        try {
            envVars = DebugUtility.decodeArrayArgument(connectionArgs.get(DebugUtility.ENV).value());
        } catch (IllegalArgumentException e) {
            // do nothing.
        }

        SocketListeningConnectorImpl listenConnector = createListeningConnector();
        Map<String, Connector.Argument> args = listenConnector.defaultArguments();
        ((Connector.IntegerArgument) args.get("timeout")).setValue(ACCEPT_TIMEOUT); //$NON-NLS-1$
        String address = listenConnector.startListening(args);

        String[] cmds = constructLaunchCommand(connectionArgs, address);

        /* Launch the Java process */
        final Process process;
        try {
            process = Runtime.getRuntime().exec(cmds, envVars, workingDir);
        } catch (IOException | RuntimeException ex) {
            stopListeningQuietly(listenConnector, args);
            throw ex;
        }

        /* A Future that will be completed if we successfully connect to the launched process, or
           will fail with an Exception if we do not.
         */
        final CompletableFuture<VirtualMachineImpl> result = new CompletableFuture<>();
        final AtomicBoolean outcomeClaimed = new AtomicBoolean(false);

        /* Listen for the debug connection from the Java process */
        Thread acceptThread = new Thread(() -> {
            try {
                VirtualMachineImpl vm = (VirtualMachineImpl) listenConnector.accept(args);
                vm.setLaunchedProcess(process);
                if (outcomeClaimed.compareAndSet(false, true)) {
                    result.complete(vm);
                } else {
                    try {
                        vm.dispose();
                    } catch (RuntimeException ignored) {
                        // Process exit handler already claimed launch failure.
                    }
                }
            } catch (IOException e) {
                stopListeningQuietly(listenConnector, args);
                if (!outcomeClaimed.compareAndSet(false, true)) {
                    /* The result Future is already being completed by the Process onExit hook */
                    return;
                }
                try {
                    CompletableFuture<String> stdoutFuture =
                            drainStreamAsync(process.getInputStream(), "JavaDebug-LaunchStdoutDrain");
                    CompletableFuture<String> stderrFuture =
                            drainStreamAsync(process.getErrorStream(), "JavaDebug-LaunchStderrDrain");

                    terminateProcessBounded(process);

                    final String stdout = awaitBoundedOutput(stdoutFuture, process.getInputStream());
                    final String stderr = awaitBoundedOutput(stderrFuture, process.getErrorStream());

                    LaunchException launchEx = new LaunchException(
                        String.format("VM did not connect within given time: %d ms", ACCEPT_TIMEOUT),
                        process,
                        false,
                        -1,
                        stdout,
                        stderr
                    );
                    launchEx.initCause(e);
                    result.completeExceptionally(launchEx);
                } catch (Throwable t) {
                    result.completeExceptionally(t);
                }
            } catch (IllegalConnectorArgumentsException | RuntimeException e) {
                stopListeningQuietly(listenConnector, args);
                if (outcomeClaimed.compareAndSet(false, true)) {
                    try {
                        terminateProcessBounded(process);
                        closeStreamQuietly(process.getInputStream());
                        closeStreamQuietly(process.getErrorStream());
                    } finally {
                        result.completeExceptionally(e);
                    }
                }
            } finally {
                stopListeningQuietly(listenConnector, args);
            }
        }, "JavaDebug-LaunchAccept");
        acceptThread.setDaemon(true);
        acceptThread.start();

        /* Wait for the Java process to exit; if it exits before the debug connection is made, report it as an error. */
        process.onExit().thenAcceptAsync(theProcess -> {
            if (!outcomeClaimed.compareAndSet(false, true)) {
                /* The result Future has already been claimed by the accept handler */
                return;
            }
            try {
                stopListeningQuietly(listenConnector, args);

                final int exitStatus = theProcess.exitValue();
                CompletableFuture<String> stdoutFuture =
                        drainStreamAsync(theProcess.getInputStream(), "JavaDebug-ExitStdoutDrain");
                CompletableFuture<String> stderrFuture =
                        drainStreamAsync(theProcess.getErrorStream(), "JavaDebug-ExitStderrDrain");
                final String stdout = awaitBoundedOutput(stdoutFuture, theProcess.getInputStream());
                final String stderr = awaitBoundedOutput(stderrFuture, theProcess.getErrorStream());

                result.completeExceptionally(new LaunchException(
                    String.format("VM exited with status %d", exitStatus),
                    theProcess,
                    true,
                    exitStatus,
                    stdout,
                    stderr
                ));
            } catch (Throwable t) {
                result.completeExceptionally(t);
            }
        });

        try {
            return result.get();
        } catch (ExecutionException e) {
            if (e.getCause() instanceof IOException) {
                throw (IOException) e.getCause();
            } else if (e.getCause() instanceof IllegalConnectorArgumentsException) {
                throw (IllegalConnectorArgumentsException) e.getCause();
            } else if (e.getCause() instanceof VMStartException) {
                throw (VMStartException) e.getCause();
            } else if (e.getCause() instanceof RuntimeException) {
                throw (RuntimeException) e.getCause();
            } else {
                throw new IllegalStateException("Unexpected exception thrown when launching VM", e.getCause());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            stopListeningQuietly(listenConnector, args);
            terminateProcessBounded(process);
            closeStreamQuietly(process.getInputStream());
            closeStreamQuietly(process.getErrorStream());
            throw new VMStartException("VM start interrupted", process);
        }
    }

    SocketListeningConnectorImpl createListeningConnector() {
        return new LoopbackSocketListeningConnector(virtualMachineManager());
    }

    private static void stopListeningQuietly(
            SocketListeningConnectorImpl listenConnector, Map<String, Connector.Argument> args) {
        try {
            listenConnector.stopListening(args);
        } catch (IOException ignored) {
            // Ignore cleanup failure
        }
    }

    private static void terminateProcessBounded(Process process) {
        if (process == null || !process.isAlive()) {
            return;
        }
        process.destroy();
        try {
            if (!process.waitFor(PROCESS_TERMINATE_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
                process.waitFor(PROCESS_FORCE_TERMINATE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            }
        } catch (InterruptedException ie) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
        }
    }

    private static CompletableFuture<String> drainStreamAsync(final InputStream inputStream, final String threadName) {
        CompletableFuture<String> future = new CompletableFuture<>();
        Thread reader = new Thread(() -> {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            try {
                byte[] chunk = new byte[4096];
                int read;
                while ((read = inputStream.read(chunk)) != -1) {
                    int remaining = MAX_DIAGNOSTIC_BYTES - buffer.size();
                    if (remaining > 0) {
                        buffer.write(chunk, 0, Math.min(read, remaining));
                    }
                }
                future.complete(buffer.toString(StandardCharsets.UTF_8));
            } catch (IOException ioe) {
                future.complete(buffer.size() > 0 ? buffer.toString(StandardCharsets.UTF_8) : null);
            }
        }, threadName);
        reader.setDaemon(true);
        reader.start();
        return future;
    }

    private static String awaitBoundedOutput(CompletableFuture<String> future, InputStream stream) {
        try {
            return future.get(STREAM_DRAIN_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (TimeoutException te) {
            closeStreamQuietly(stream);
            try {
                return future.get(200L, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return null;
            } catch (ExecutionException | TimeoutException ignored) {
                return null;
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            closeStreamQuietly(stream);
            return null;
        } catch (ExecutionException ee) {
            return null;
        }
    }

    private static void closeStreamQuietly(InputStream stream) {
        if (stream == null) {
            return;
        }
        try {
            stream.close();
        } catch (IOException ignored) {
            // Ignore stream close failure
        }
    }

    private static String[] constructLaunchCommand(Map<String, ? extends Argument> launchingOptions, String address) {
        final String javaHome = launchingOptions.get(DebugUtility.HOME).value();
        final String javaExec = launchingOptions.get(DebugUtility.EXEC).value();
        final String slash = System.getProperty("file.separator");
        boolean suspend = Boolean.valueOf(launchingOptions.get(DebugUtility.SUSPEND).value());
        final String javaOptions = launchingOptions.get(DebugUtility.OPTIONS).value();
        final String main = launchingOptions.get(DebugUtility.MAIN).value();

        StringBuilder execString = new StringBuilder();
        execString.append("\"" + javaHome + slash + "bin" + slash + javaExec + "\"");
        execString.append(" -Xrunjdwp:transport=dt_socket,address=" + address + ",server=n,suspend=" + (suspend ? "y" : "n"));
        if (javaOptions != null) {
            execString.append(" " + javaOptions);
        }
        execString.append(" " + main);

        return DebugUtility.parseArguments(execString.toString()).toArray(new String[0]);
    }

    abstract class JDIArgumentImpl implements Argument {
        private static final long serialVersionUID = 8850533280769854833L;
        private String name;
        private String description;
        private String label;
        private boolean mustSpecify;

        protected JDIArgumentImpl(String name, String description, String label, boolean mustSpecify) {
            this.name = name;
            this.description = description;
            this.label = label;
            this.mustSpecify = mustSpecify;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public String description() {
            return description;
        }

        @Override
        public String label() {
            return label;
        }

        @Override
        public boolean mustSpecify() {
            return mustSpecify;
        }

        @Override
        public abstract String value();

        @Override
        public abstract void setValue(String value);

        @Override
        public abstract boolean isValid(String value);

        @Override
        public abstract String toString();
    }

    class JDIStringArgumentImpl extends JDIArgumentImpl implements StringArgument {
        private static final long serialVersionUID = 6009335074727417445L;
        private String value;

        protected JDIStringArgumentImpl(String name, String description, String label, boolean mustSpecify) {
            super(name, description, label, mustSpecify);
        }

        @Override
        public String value() {
            return value;
        }

        @Override
        public void setValue(String value) {
            this.value = value;
        }

        @Override
        public boolean isValid(String value) {
            return true;
        }

        @Override
        public String toString() {
            return value;
        }
    }
}
