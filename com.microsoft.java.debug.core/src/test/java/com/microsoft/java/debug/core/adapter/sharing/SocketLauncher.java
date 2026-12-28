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

import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import com.microsoft.java.debug.core.DebugUtility;
import com.microsoft.java.debug.core.LaunchException;
import com.sun.jdi.Bootstrap;
import com.sun.jdi.VirtualMachine;
import com.sun.jdi.VirtualMachineManager;
import com.sun.jdi.connect.LaunchingConnector;
import com.sun.jdi.connect.Transport;
import com.sun.jdi.connect.spi.Connection;

/**
 * Starts programs that are connected with the debugger by a socket, like the launching connector in jdt.ls does it.
 *
 * <p>The one of the JDK uses shared memory on Windows. If a program is killed there while it answers the debugger, then the JDK can wait
 * forever when it closes the connection, and with it everybody who still wants something from the program.</p>
 */
final class SocketLauncher implements LaunchingConnector {
    private static final byte[] LOOPBACK = {127, 0, 0, 1};
    private static final byte[] HANDSHAKE = "JDWP-Handshake".getBytes(StandardCharsets.US_ASCII);
    private static final int TIMEOUT_MILLIS = 30_000;
    private final VirtualMachineManager manager;
    private final LaunchingConnector original;

    private SocketLauncher(VirtualMachineManager manager) {
        this.manager = manager;
        this.original = manager.defaultConnector();
    }

    /**
     * Gets what the JDK offers, but with this connector instead of all others that launch a program.
     */
    static VirtualMachineManager createManager() {
        VirtualMachineManager manager = Bootstrap.virtualMachineManager();
        List<LaunchingConnector> launchers = List.of(new SocketLauncher(manager));
        return (VirtualMachineManager) Proxy.newProxyInstance(SocketLauncher.class.getClassLoader(), new Class<?>[]{VirtualMachineManager.class},
                (proxy, method, arguments) -> {
                    try {
                        return "launchingConnectors".equals(method.getName()) ? launchers : method.invoke(manager, arguments);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    @Override
    public VirtualMachine launch(Map<String, ? extends Argument> arguments) throws IOException, LaunchException {
        try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getByAddress(LOOPBACK))) {
            listener.setSoTimeout(TIMEOUT_MILLIS);
            List<String> command = new ArrayList<>();
            command.add(Paths.get(arguments.get(DebugUtility.HOME).value(), "bin", arguments.get(DebugUtility.EXEC).value()).toString());
            command.addAll(DebugUtility.parseArguments(arguments.get(DebugUtility.OPTIONS).value()));
            command.add("-agentlib:jdwp=transport=dt_socket,suspend=y,address=127.0.0.1:" + listener.getLocalPort());
            command.addAll(DebugUtility.parseArguments(arguments.get(DebugUtility.MAIN).value()));
            Process process = new ProcessBuilder(command).start();
            process.onExit().thenRun(() -> stopListening(listener));
            try {
                return manager.createVirtualMachine(new SocketConnection(listener.accept()), process);
            } catch (IOException e) {
                boolean exited = !process.isAlive();
                process.destroy();
                throw new LaunchException("The program did not connect.", process, exited, exited ? process.exitValue() : -1,
                        new String(process.getInputStream().readAllBytes(), Charset.defaultCharset()),
                        new String(process.getErrorStream().readAllBytes(), Charset.defaultCharset()));
            }
        }
    }

    private static void stopListening(ServerSocket listener) {
        try {
            listener.close();
        } catch (IOException e) {
            // Then the launch fails later.
        }
    }

    @Override
    public Map<String, Argument> defaultArguments() {
        return original.defaultArguments();
    }

    @Override
    public String name() {
        return getClass().getName();
    }

    @Override
    public String description() {
        return name();
    }

    @Override
    public Transport transport() {
        return () -> "dt_socket";
    }

    /** Transports the packets of JDWP. Each begins with its length. */
    private static final class SocketConnection extends Connection {
        private final Socket socket;
        private final DataInputStream input;

        private SocketConnection(Socket socket) throws IOException {
            this.socket = socket;
            this.input = new DataInputStream(socket.getInputStream());
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(TIMEOUT_MILLIS);
            socket.getOutputStream().write(HANDSHAKE);
            if (!Arrays.equals(HANDSHAKE, input.readNBytes(HANDSHAKE.length))) {
                throw new IOException("The program is not ready for a debugger.");
            }
            socket.setSoTimeout(0);
        }

        @Override
        public byte[] readPacket() throws IOException {
            int length;
            try {
                length = input.readInt();
            } catch (EOFException e) {
                return new byte[0];
            }
            byte[] packet = new byte[length];
            ByteBuffer.wrap(packet).putInt(length);
            input.readFully(packet, Integer.BYTES, length - Integer.BYTES);
            return packet;
        }

        @Override
        public synchronized void writePacket(byte[] packet) throws IOException {
            socket.getOutputStream().write(packet);
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }

        @Override
        public boolean isOpen() {
            return !socket.isClosed();
        }
    }
}
