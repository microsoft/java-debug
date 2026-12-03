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

package com.microsoft.java.debug.plugin.internal;

import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.apache.commons.lang3.StringUtils;
import org.eclipse.jdi.internal.VirtualMachineManagerImpl;
import org.eclipse.jdi.internal.connect.SocketListeningConnectorImpl;

import com.microsoft.java.debug.core.UsageDataSession;
import com.sun.jdi.VirtualMachine;
import com.sun.jdi.connect.Connector;
import com.sun.jdi.connect.IllegalConnectorArgumentsException;
import com.sun.jdi.connect.TransportTimeoutException;
import com.sun.jdi.connect.spi.ClosedConnectionException;
import com.sun.jdi.connect.spi.Connection;

/**
 * A JDI {@link com.sun.jdi.connect.ListeningConnector} backed by Eclipse JDT's
 * {@link VirtualMachineManagerImpl} that strictly binds its listening socket to
 * the local loopback interface ({@code 127.0.0.1}) rather than {@code 0.0.0.0}.
 */
public class LoopbackSocketListeningConnector extends SocketListeningConnectorImpl {
    public static final String ARG_PORT = "port";
    public static final String ARG_TIMEOUT = "timeout";
    public static final String ARG_LOCAL_ADDRESS = "localAddress";
    public static final String MAX_JDWP_PACKET_PROPERTY = "java.debug.jdwp.maxPacketBytes";
    public static final String HANDSHAKE_TIMEOUT_PROPERTY = "java.debug.jdwp.handshakeTimeoutMs";
    static final int DEFAULT_MAX_JDWP_PACKET_LENGTH = 64 * 1024 * 1024;
    static final int DEFAULT_HANDSHAKE_TIMEOUT_MS = 5000;
    private static final String DEFAULT_LOOPBACK_ADDRESS = "127.0.0.1";
    private static final byte[] JDWP_HANDSHAKE = "JDWP-Handshake".getBytes(StandardCharsets.US_ASCII);
    private static final int MIN_JDWP_PACKET_LENGTH = 11;

    private final Object socketLock = new Object();
    private ServerSocket serverSocket;
    private volatile int boundPort = -1;

    public LoopbackSocketListeningConnector(VirtualMachineManagerImpl virtualMachineManager) {
        super(virtualMachineManager);
    }

    @Override
    public String name() {
        return "com.microsoft.java.debug.LoopbackSocketListen";
    }

    @Override
    public Map<String, Connector.Argument> defaultArguments() {
        Map<String, Connector.Argument> arguments = super.defaultArguments();
        LocalAddressArgument localAddress = new LocalAddressArgument(
                ARG_LOCAL_ADDRESS,
                "Local loopback address to bind",
                "Local address",
                false);
        localAddress.setValue(DEFAULT_LOOPBACK_ADDRESS);
        arguments.put(localAddress.name(), localAddress);
        return arguments;
    }

    @Override
    public String startListening(Map<String, ? extends Connector.Argument> connectionArgs)
            throws IOException, IllegalConnectorArgumentsException {
        int port = parseIntegerArgument(connectionArgs, ARG_PORT, 0, 0, 65535);
        InetAddress bindAddress = resolveLoopbackBindAddress(connectionArgs);

        synchronized (socketLock) {
            closeServerSocketLocked();
            this.serverSocket = new ServerSocket(port, 1, bindAddress);
            this.boundPort = this.serverSocket.getLocalPort();
            return bindAddress.getHostAddress() + ":" + this.boundPort;
        }
    }

    @Override
    public void stopListening(Map<String, ? extends Connector.Argument> connectionArgs) throws IOException {
        ServerSocket toClose;
        synchronized (socketLock) {
            toClose = this.serverSocket;
            this.serverSocket = null;
            this.boundPort = -1;
        }
        if (toClose != null) {
            toClose.close();
        }
    }

    @Override
    public VirtualMachine accept(Map<String, ? extends Connector.Argument> connectionArgs)
            throws IOException, IllegalConnectorArgumentsException {
        int timeout = parseIntegerArgument(connectionArgs, ARG_TIMEOUT, 0, 0, Integer.MAX_VALUE);
        ServerSocket currentServerSocket;
        synchronized (socketLock) {
            currentServerSocket = this.serverSocket;
        }
        if (currentServerSocket == null || currentServerSocket.isClosed()) {
            throw new IOException("JDI listening connector is not currently listening.");
        }

        currentServerSocket.setSoTimeout(timeout);
        Socket clientSocket = null;
        boolean succeeded = false;
        try {
            try {
                clientSocket = currentServerSocket.accept();
            } catch (SocketTimeoutException e) {
                throw new TransportTimeoutException(e.getMessage());
            }

            if (clientSocket.getInetAddress() == null || !clientSocket.getInetAddress().isLoopbackAddress()) {
                throw new IOException("Rejected non-loopback JDWP connection from " + clientSocket.getInetAddress());
            }

            clientSocket.setTcpNoDelay(true);
            int handshakeTimeout = resolveHandshakeTimeoutMs(timeout);
            performJdwpHandshake(clientSocket, handshakeTimeout);

            Connection connection = new LoopbackSocketConnection(
                    clientSocket, clientSocket.getInputStream(), clientSocket.getOutputStream());
            VirtualMachine vm = establishedConnection(connection);
            succeeded = true;
            return vm;
        } finally {
            if (!succeeded && clientSocket != null) {
                try {
                    clientSocket.close();
                } catch (IOException ex) {
                    // ignore cleanup error
                }
            }
        }
    }

    @Override
    public boolean supportsMultipleConnections() {
        return false;
    }

    @Override
    public int listeningPort() {
        return this.boundPort;
    }

    private void closeServerSocketLocked() {
        if (this.serverSocket != null) {
            try {
                this.serverSocket.close();
            } catch (IOException ex) {
                // ignore prior socket close failure
            } finally {
                this.serverSocket = null;
                this.boundPort = -1;
            }
        }
    }

    private static InetAddress resolveLoopbackBindAddress(
            Map<String, ? extends Connector.Argument> connectionArgs)
            throws IOException, IllegalConnectorArgumentsException {
        if (connectionArgs == null) {
            return InetAddress.getByName(DEFAULT_LOOPBACK_ADDRESS);
        }
        Connector.Argument localAddrArg = connectionArgs.get(ARG_LOCAL_ADDRESS);
        String value = localAddrArg != null ? localAddrArg.value() : null;
        if (StringUtils.isBlank(value)) {
            return InetAddress.getByName(DEFAULT_LOOPBACK_ADDRESS);
        }
        InetAddress resolved = InetAddress.getByName(value.trim());
        if (!resolved.isLoopbackAddress()) {
            throw new IllegalConnectorArgumentsException(
                    "Only loopback addresses are permitted for JDI listening sockets.", ARG_LOCAL_ADDRESS);
        }
        return resolved;
    }

    private static int parseIntegerArgument(
            Map<String, ? extends Connector.Argument> connectionArgs,
            String argName,
            int defaultValue,
            int minValue,
            int maxValue) throws IllegalConnectorArgumentsException {
        if (connectionArgs == null) {
            return defaultValue;
        }
        Connector.Argument arg = connectionArgs.get(argName);
        if (arg == null || StringUtils.isBlank(arg.value())) {
            return defaultValue;
        }
        try {
            int parsed = (arg instanceof Connector.IntegerArgument)
                    ? ((Connector.IntegerArgument) arg).intValue()
                    : Integer.parseInt(arg.value().trim());
            if (parsed < minValue || parsed > maxValue) {
                throw new IllegalConnectorArgumentsException(
                        String.format("Connector argument '%s' out of range: %d", argName, parsed), argName);
            }
            return parsed;
        } catch (NumberFormatException ex) {
            throw new IllegalConnectorArgumentsException(
                    String.format("Connector argument '%s' is not an integer.", argName), argName);
        }
    }

    private static void performJdwpHandshake(Socket socket, int timeoutMs) throws IOException {
        int boundedTimeoutMs = Math.max(1, timeoutMs);
        long startNanos = System.nanoTime();
        long deadlineNanos = startNanos + TimeUnit.MILLISECONDS.toNanos(boundedTimeoutMs);
        String outcome = "io_error";
        try {
            socket.setSoTimeout(boundedTimeoutMs);
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();
            // Per the JDWP specification, the debugger side always sends "JDWP-Handshake"
            // first (even when acting as the TCP listening server), and the target VM replies.
            out.write(JDWP_HANDSHAKE);
            out.flush();
            byte[] received = new byte[JDWP_HANDSHAKE.length];
            int offset = 0;
            try {
                while (offset < received.length) {
                    long remainingNanos = deadlineNanos - System.nanoTime();
                    if (remainingNanos <= 0) {
                        outcome = "timeout";
                        throw new TransportTimeoutException("Timed out waiting for JDWP handshake.");
                    }
                    int remainingMs = (int) Math.max(
                            1L,
                            Math.min(Integer.MAX_VALUE, TimeUnit.NANOSECONDS.toMillis(remainingNanos)));
                    socket.setSoTimeout(remainingMs);
                    int read = in.read(received, offset, received.length - offset);
                    if (read < 0) {
                        outcome = "eof";
                        throw new IOException("Unexpected EOF during JDWP handshake.");
                    }
                    offset += read;
                }
            } catch (SocketTimeoutException e) {
                outcome = "timeout";
                throw new TransportTimeoutException("Timed out waiting for JDWP handshake.");
            }
            if (!Arrays.equals(JDWP_HANDSHAKE, received)) {
                outcome = "invalid";
                throw new IOException("Received invalid JDWP handshake.");
            }
            socket.setSoTimeout(0);
            outcome = "success";
        } finally {
            long durationMs = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
            recordJdwpHandshakeUsage(outcome, durationMs, boundedTimeoutMs);
        }
    }

    private static void recordJdwpHandshakeUsage(String outcome, long durationMs, int timeoutMs) {
        try {
            Map<String, Object> data = new HashMap<>();
            data.put("outcome", outcome);
            data.put("duration", durationMs);
            data.put("timeoutMs", String.valueOf(timeoutMs));
            UsageDataSession.recordInfo("jdwp handshake", data);
        } catch (RuntimeException ex) {
            // Telemetry must never interfere with JDWP handshake execution.
        }
    }

    static int resolveHandshakeTimeoutMs(int acceptTimeoutMs) {
        Integer configured = Integer.getInteger(HANDSHAKE_TIMEOUT_PROPERTY);
        if (configured != null && configured > 0) {
            return configured;
        }
        return acceptTimeoutMs > 0
                ? Math.min(acceptTimeoutMs, DEFAULT_HANDSHAKE_TIMEOUT_MS)
                : DEFAULT_HANDSHAKE_TIMEOUT_MS;
    }

    static int resolveMaxJdwpPacketLength() {
        Integer configured = Integer.getInteger(MAX_JDWP_PACKET_PROPERTY);
        if (configured != null && configured >= MIN_JDWP_PACKET_LENGTH) {
            return configured;
        }
        return DEFAULT_MAX_JDWP_PACKET_LENGTH;
    }

    static final class LoopbackSocketConnection extends Connection {
        private final Object readLock = new Object();
        private final Object writeLock = new Object();
        private Socket socket;
        private final DataInputStream dataInput;
        private final OutputStream output;

        LoopbackSocketConnection(Socket socket, InputStream input, OutputStream output) {
            this.socket = socket;
            this.dataInput = new DataInputStream(input);
            this.output = output;
        }

        @Override
        public synchronized void close() throws IOException {
            if (this.socket == null) {
                return;
            }
            try {
                this.socket.close();
            } finally {
                this.socket = null;
            }
        }

        @Override
        public synchronized boolean isOpen() {
            return this.socket != null && !this.socket.isClosed();
        }

        @Override
        public byte[] readPacket() throws IOException {
            if (!isOpen()) {
                throw new ClosedConnectionException();
            }
            synchronized (this.readLock) {
                if (!isOpen()) {
                    throw new ClosedConnectionException();
                }
                int b0;
                int b1;
                int b2;
                int b3;
                try {
                    b0 = this.dataInput.read();
                    if (b0 < 0) {
                        // Eclipse JDT's PacketReceiveManager passes readPacket() directly to JdwpPacket.build(),
                        // which throws ArrayIndexOutOfBoundsException on empty arrays; it expects ClosedConnectionException
                        // on a clean packet-boundary EOF to trigger normal VMDisconnectEvent dispatch.
                        throw new ClosedConnectionException();
                    }
                    b1 = this.dataInput.read();
                    b2 = this.dataInput.read();
                    b3 = this.dataInput.read();
                } catch (ClosedConnectionException closedEx) {
                    throw closedEx;
                } catch (IOException ioEx) {
                    if (!isOpen()) {
                        throw new ClosedConnectionException();
                    }
                    throw ioEx;
                }
                if ((b1 | b2 | b3) < 0) {
                    throw new EOFException("Unexpected EOF in JDWP packet header");
                }
                int packetLength = ((b0 & 0xFF) << 24)
                        | ((b1 & 0xFF) << 16)
                        | ((b2 & 0xFF) << 8)
                        | (b3 & 0xFF);
                if (packetLength < MIN_JDWP_PACKET_LENGTH) {
                    close();
                    throw new IOException("JDWP Packet under 11 bytes");
                }
                if (packetLength > resolveMaxJdwpPacketLength()) {
                    close();
                    throw new IOException("JDWP Packet exceeds maximum allowed length: " + packetLength);
                }
                byte[] packet = new byte[packetLength];
                packet[0] = (byte) b0;
                packet[1] = (byte) b1;
                packet[2] = (byte) b2;
                packet[3] = (byte) b3;
                try {
                    this.dataInput.readFully(packet, 4, packetLength - 4);
                } catch (IOException ioEx) {
                    if (!isOpen()) {
                        throw new ClosedConnectionException();
                    }
                    throw ioEx;
                }
                return packet;
            }
        }

        @Override
        public void writePacket(byte[] packet) throws IOException {
            if (!isOpen()) {
                throw new ClosedConnectionException();
            }
            if (packet == null) {
                throw new IllegalArgumentException("Invalid JDWP Packet, packet cannot be null");
            }
            if (packet.length < MIN_JDWP_PACKET_LENGTH) {
                throw new IllegalArgumentException("Invalid JDWP Packet, must be at least 11 bytes: " + packet.length);
            }
            int packetLength = getPacketLength(packet);
            if (packetLength < MIN_JDWP_PACKET_LENGTH) {
                throw new IllegalArgumentException("Invalid JDWP Packet length: " + packetLength);
            }
            if (packetLength > packet.length) {
                throw new IllegalArgumentException("Invalid JDWP packet: Specified length is greater than actual length");
            }
            synchronized (this.writeLock) {
                if (!isOpen()) {
                    throw new ClosedConnectionException();
                }
                try {
                    this.output.write(packet, 0, packetLength);
                    this.output.flush();
                } catch (IOException ioEx) {
                    if (!isOpen()) {
                        throw new ClosedConnectionException();
                    }
                    throw ioEx;
                }
            }
        }

        private static int getPacketLength(byte[] packet) {
            return ((packet[0] & 0xFF) << 24)
                    | ((packet[1] & 0xFF) << 16)
                    | ((packet[2] & 0xFF) << 8)
                    | (packet[3] & 0xFF);
        }
    }

    private static final class LocalAddressArgument implements Connector.StringArgument {
        private static final long serialVersionUID = 1L;

        private final String name;
        private final String description;
        private final String label;
        private final boolean mustSpecify;
        private String value;

        LocalAddressArgument(String name, String description, String label, boolean mustSpecify) {
            this.name = name;
            this.description = description;
            this.label = label;
            this.mustSpecify = mustSpecify;
        }

        @Override
        public String name() {
            return this.name;
        }

        @Override
        public String label() {
            return this.label;
        }

        @Override
        public String description() {
            return this.description;
        }

        @Override
        public String value() {
            return this.value;
        }

        @Override
        public void setValue(String value) {
            this.value = value;
        }

        @Override
        public boolean isValid(String candidate) {
            if (StringUtils.isBlank(candidate)) {
                return !this.mustSpecify;
            }
            try {
                return InetAddress.getByName(candidate.trim()).isLoopbackAddress();
            } catch (IOException ex) {
                return false;
            }
        }

        @Override
        public boolean mustSpecify() {
            return this.mustSpecify;
        }
    }
}
