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

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.eclipse.jdi.internal.VirtualMachineManagerImpl;
import org.eclipse.jdi.internal.connect.SocketListeningConnectorImpl;
import org.junit.Test;

import com.microsoft.java.debug.core.DebugUtility;
import com.microsoft.java.debug.core.LaunchException;
import com.sun.jdi.VirtualMachine;
import com.sun.jdi.connect.Connector;
import com.sun.jdi.connect.IllegalConnectorArgumentsException;
import com.sun.jdi.connect.ListeningConnector;
import com.sun.jdi.connect.TransportTimeoutException;
import com.sun.jdi.connect.spi.ClosedConnectionException;

public class LoopbackSocketListeningConnectorTest {

    @Test
    public void defaultListeningConnectorIsLoopbackOnlyAndRejectsWildcardAddresses() throws Exception {
        AdvancedVirtualMachineManager vmManager = new AdvancedVirtualMachineManager();
        ListeningConnector connector = vmManager.listeningConnectors().get(0);
        assertTrue(connector instanceof LoopbackSocketListeningConnector);

        Map<String, Connector.Argument> badArgs = connector.defaultArguments();
        badArgs.get(LoopbackSocketListeningConnector.ARG_LOCAL_ADDRESS).setValue("0.0.0.0");
        try {
            connector.startListening(badArgs);
            fail("Expected IllegalConnectorArgumentsException for wildcard 0.0.0.0 bind address.");
        } catch (IllegalConnectorArgumentsException expected) {
            assertTrue(expected.argumentNames().contains(LoopbackSocketListeningConnector.ARG_LOCAL_ADDRESS));
        }

        Map<String, Connector.Argument> args = connector.defaultArguments();
        ((Connector.IntegerArgument) args.get(LoopbackSocketListeningConnector.ARG_TIMEOUT)).setValue(150);
        String address = connector.startListening(args);
        try {
            assertTrue("Expected 127.0.0.1:<port>, got: " + address, address.startsWith("127.0.0.1:"));
            int port = Integer.parseInt(address.substring("127.0.0.1:".length()));

            InetAddress localHost = InetAddress.getLocalHost();
            if (!localHost.isLoopbackAddress()) {
                try (Socket externalSocket = new Socket()) {
                    externalSocket.connect(new InetSocketAddress(localHost, port), 200);
                    fail("Loopback JDI listener must not accept connections on non-loopback NIC " + localHost);
                } catch (Exception expected) {
                    // Expected connection refusal / timeout on non-loopback interface
                }
            }

            try {
                connector.accept(args);
                fail("Expected TransportTimeoutException when no debuggee connects.");
            } catch (TransportTimeoutException expected) {
                // Expected timeout contract required by LaunchWithDebuggingDelegate
            }
        } finally {
            connector.stopListening(args);
        }
    }

    @Test
    public void acceptsRealDebuggeeJvmOverLoopbackAndClosesCleanly() throws Exception {
        AdvancedVirtualMachineManager vmManager = new AdvancedVirtualMachineManager();
        LoopbackSocketListeningConnector connector = new LoopbackSocketListeningConnector(vmManager);
        Map<String, Connector.Argument> args = connector.defaultArguments();
        ((Connector.IntegerArgument) args.get(LoopbackSocketListeningConnector.ARG_TIMEOUT)).setValue(10_000);

        String listenAddress = connector.startListening(args);
        Process debuggee = null;
        VirtualMachine vm = null;
        try {
            CompletableFuture<VirtualMachine> vmFuture = CompletableFuture.supplyAsync(() -> {
                try {
                    return connector.accept(args);
                } catch (Exception ex) {
                    throw new RuntimeException(ex);
                }
            });

            String javaBin = Paths.get(System.getProperty("java.home"), "bin",
                    File.separatorChar == '\\' ? "java.exe" : "java").toString();
            ProcessBuilder pb = new ProcessBuilder(
                    javaBin,
                    "-agentlib:jdwp=transport=dt_socket,server=n,suspend=y,address=" + listenAddress,
                    "-version");
            pb.redirectErrorStream(true);
            debuggee = pb.start();

            vm = vmFuture.get(10, TimeUnit.SECONDS);
            assertNotNull(vm);
            assertNotNull(vm.version());
            connector.stopListening(args);
            vm.resume();
            assertTrue(debuggee.waitFor(10, TimeUnit.SECONDS));
        } finally {
            connector.stopListening(args);
            if (vm != null) {
                try {
                    vm.dispose();
                } catch (Exception ignore) {
                    // Debuggee may have already exited after resume()
                }
            }
            if (debuggee != null && debuggee.isAlive()) {
                debuggee.destroyForcibly();
            }
        }
    }

    @Test
    public void rejectsOversizedJdwpPacketAndClosesConnection() throws Exception {
        InetAddress loopback = InetAddress.getByName("127.0.0.1");
        try (ServerSocket server = new ServerSocket(0, 1, loopback);
                Socket peer = new Socket()) {
            peer.connect(new InetSocketAddress(loopback, server.getLocalPort()), 1_000);
            try (Socket accepted = server.accept()) {
                LoopbackSocketListeningConnector.LoopbackSocketConnection connection =
                        new LoopbackSocketListeningConnector.LoopbackSocketConnection(
                                accepted, accepted.getInputStream(), accepted.getOutputStream());
                DataOutputStream out = new DataOutputStream(peer.getOutputStream());
                out.writeInt(Integer.MAX_VALUE);
                out.flush();

                try {
                    connection.readPacket();
                    fail("Expected IOException for oversized JDWP packet length.");
                } catch (IOException expected) {
                    assertTrue(expected.getMessage().contains("exceeds maximum allowed length"));
                }
                assertFalse("Connection must be closed after oversized packet rejection.", connection.isOpen());
            }
        }
    }

    @Test
    public void enforcesAbsoluteHandshakeDeadlineAgainstSlowDripPeer() throws Exception {
        AdvancedVirtualMachineManager vmManager = new AdvancedVirtualMachineManager();
        LoopbackSocketListeningConnector connector = new LoopbackSocketListeningConnector(vmManager);
        Map<String, Connector.Argument> args = connector.defaultArguments();
        ((Connector.IntegerArgument) args.get(LoopbackSocketListeningConnector.ARG_TIMEOUT)).setValue(200);

        String listenAddress = connector.startListening(args);
        int port = Integer.parseInt(listenAddress.substring("127.0.0.1:".length()));
        CompletableFuture<Void> dripClient = CompletableFuture.runAsync(() -> {
            try (Socket slowPeer = new Socket()) {
                slowPeer.connect(new InetSocketAddress("127.0.0.1", port), 1_000);
                byte[] partial = "JDWP-Handshake".getBytes();
                for (byte b : partial) {
                    slowPeer.getOutputStream().write(b);
                    slowPeer.getOutputStream().flush();
                    Thread.sleep(70);
                }
            } catch (Exception ignored) {
                // Expected once server closes socket at absolute deadline.
            }
        });

        long startNanos = System.nanoTime();
        try {
            connector.accept(args);
            fail("Expected TransportTimeoutException for slow-drip JDWP handshake.");
        } catch (TransportTimeoutException expected) {
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            assertTrue("Expected handshake deadline near 200ms, took " + elapsedMs + "ms", elapsedMs < 900);
        } finally {
            connector.stopListening(args);
            dripClient.get(2, TimeUnit.SECONDS);
        }
    }

    @Test
    public void distinguishesCleanEofFromTruncatedPacketAndClosedConnection() throws Exception {
        InetAddress loopback = InetAddress.getByName("127.0.0.1");

        // 1. Clean EOF between packets throws ClosedConnectionException required by Eclipse JDT PacketReceiveManager.
        try (ServerSocket server = new ServerSocket(0, 1, loopback);
                Socket peer = new Socket()) {
            peer.connect(new InetSocketAddress(loopback, server.getLocalPort()), 1_000);
            try (Socket accepted = server.accept()) {
                LoopbackSocketListeningConnector.LoopbackSocketConnection connection =
                        new LoopbackSocketListeningConnector.LoopbackSocketConnection(
                                accepted, accepted.getInputStream(), accepted.getOutputStream());
                peer.shutdownOutput();
                try {
                    connection.readPacket();
                    fail("Expected ClosedConnectionException on clean packet-boundary EOF for Eclipse JDT.");
                } catch (ClosedConnectionException expected) {
                    assertTrue(connection.isOpen());
                }

                connection.close();
                try {
                    connection.readPacket();
                    fail("Expected ClosedConnectionException after local close().");
                } catch (ClosedConnectionException expected) {
                    assertFalse(connection.isOpen());
                }
            }
        }

        // 2. Truncated 2-byte header throws EOFException (not ClosedConnectionException).
        try (ServerSocket server = new ServerSocket(0, 1, loopback);
                Socket peer = new Socket()) {
            peer.connect(new InetSocketAddress(loopback, server.getLocalPort()), 1_000);
            try (Socket accepted = server.accept()) {
                LoopbackSocketListeningConnector.LoopbackSocketConnection connection =
                        new LoopbackSocketListeningConnector.LoopbackSocketConnection(
                                accepted, accepted.getInputStream(), accepted.getOutputStream());
                peer.getOutputStream().write(new byte[] {0, 0});
                peer.shutdownOutput();
                try {
                    connection.readPacket();
                    fail("Expected EOFException for truncated JDWP header.");
                } catch (EOFException expected) {
                    assertTrue(connection.isOpen());
                }
            }
        }

        // 3. Truncated body throws EOFException (not ClosedConnectionException).
        try (ServerSocket server = new ServerSocket(0, 1, loopback);
                Socket peer = new Socket()) {
            peer.connect(new InetSocketAddress(loopback, server.getLocalPort()), 1_000);
            try (Socket accepted = server.accept()) {
                LoopbackSocketListeningConnector.LoopbackSocketConnection connection =
                        new LoopbackSocketListeningConnector.LoopbackSocketConnection(
                                accepted, accepted.getInputStream(), accepted.getOutputStream());
                DataOutputStream out = new DataOutputStream(peer.getOutputStream());
                out.writeInt(15);
                out.write(new byte[] {1, 2, 3});
                out.flush();
                peer.shutdownOutput();
                try {
                    connection.readPacket();
                    fail("Expected EOFException for truncated JDWP body.");
                } catch (EOFException expected) {
                    assertTrue(connection.isOpen());
                }
            }
        }
    }

    @Test
    public void serializesConcurrentPacketReadsWithoutCorruptingStream() throws Exception {
        InetAddress loopback = InetAddress.getByName("127.0.0.1");
        try (ServerSocket server = new ServerSocket(0, 1, loopback);
                Socket peer = new Socket()) {
            peer.connect(new InetSocketAddress(loopback, server.getLocalPort()), 1_000);
            try (Socket accepted = server.accept()) {
                LoopbackSocketListeningConnector.LoopbackSocketConnection connection =
                        new LoopbackSocketListeningConnector.LoopbackSocketConnection(
                                accepted, accepted.getInputStream(), accepted.getOutputStream());

                byte[] packetA = new byte[15];
                packetA[3] = 15;
                Arrays.fill(packetA, 4, 15, (byte) 0x2A);

                byte[] packetB = new byte[15];
                packetB[3] = 15;
                Arrays.fill(packetB, 4, 15, (byte) 0x5B);

                CountDownLatch readersReady = new CountDownLatch(2);
                CompletableFuture<byte[]> firstRead = CompletableFuture.supplyAsync(() -> {
                    readersReady.countDown();
                    try {
                        return connection.readPacket();
                    } catch (IOException ex) {
                        throw new RuntimeException(ex);
                    }
                });
                CompletableFuture<byte[]> secondRead = CompletableFuture.supplyAsync(() -> {
                    readersReady.countDown();
                    try {
                        return connection.readPacket();
                    } catch (IOException ex) {
                        throw new RuntimeException(ex);
                    }
                });

                assertTrue(readersReady.await(2, TimeUnit.SECONDS));
                for (byte b : packetA) {
                    peer.getOutputStream().write(b);
                    peer.getOutputStream().flush();
                }
                for (byte b : packetB) {
                    peer.getOutputStream().write(b);
                    peer.getOutputStream().flush();
                }

                List<byte[]> received = Arrays.asList(
                        firstRead.get(2, TimeUnit.SECONDS),
                        secondRead.get(2, TimeUnit.SECONDS));
                if (Arrays.equals(packetA, received.get(0))) {
                    assertArrayEquals(packetB, received.get(1));
                } else {
                    assertArrayEquals(packetB, received.get(0));
                    assertArrayEquals(packetA, received.get(1));
                }
            }
        }
    }

    @Test
    public void launchTerminatesRunningDebuggeePromptlyAfterAcceptHandshakeFailure() throws Exception {
        VirtualMachineManagerImpl vmManager = new AdvancedVirtualMachineManager();
        AtomicBoolean listenerStopped = new AtomicBoolean(false);
        Socket[] heldSocketRef = new Socket[1];

        AdvancedLaunchingConnector connector = new AdvancedLaunchingConnector(vmManager) {
            @Override
            SocketListeningConnectorImpl createListeningConnector() {
                return new SocketListeningConnectorImpl(vmManager) {
                    private ServerSocket serverSocket;

                    @Override
                    public String startListening(Map<String, ? extends Connector.Argument> args) throws IOException {
                        this.serverSocket = new ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"));
                        return "127.0.0.1:" + this.serverSocket.getLocalPort();
                    }

                    @Override
                    public VirtualMachine accept(Map<String, ? extends Connector.Argument> args) throws IOException {
                        this.serverSocket.setSoTimeout(10_000);
                        // Hold the debuggee's socket open past stopListening() so the launched JVM stays alive
                        // with open stdout/stderr pipes unless terminateProcessBounded() kills it.
                        heldSocketRef[0] = this.serverSocket.accept();
                        throw new IOException("Simulated malformed JDWP handshake");
                    }

                    @Override
                    public void stopListening(Map<String, ? extends Connector.Argument> args) throws IOException {
                        listenerStopped.set(true);
                        if (this.serverSocket != null) {
                            this.serverSocket.close();
                        }
                    }
                };
            }
        };

        Map<String, Connector.Argument> launchArgs = connector.defaultArguments();
        launchArgs.get(DebugUtility.HOME).setValue(System.getProperty("java.home"));
        launchArgs.get(DebugUtility.EXEC).setValue(File.separatorChar == '\\' ? "java.exe" : "java");
        launchArgs.get(DebugUtility.SUSPEND).setValue("true");
        launchArgs.get(DebugUtility.MAIN).setValue("-version");

        try {
            CompletableFuture<LaunchException> failureFuture = CompletableFuture.supplyAsync(() -> {
                try {
                    connector.launch(launchArgs);
                    throw new AssertionError("Expected LaunchException when accept() fails");
                } catch (LaunchException expected) {
                    return expected;
                } catch (Exception unexpected) {
                    throw new RuntimeException(unexpected);
                }
            });

            LaunchException launchEx = failureFuture.get(10, TimeUnit.SECONDS);
            assertNotNull(launchEx.getCause());
            assertTrue(listenerStopped.get());
            assertNotNull(launchEx.process());
            assertFalse("Launched process should be terminated on handshake failure", launchEx.process().isAlive());
        } finally {
            if (heldSocketRef[0] != null) {
                heldSocketRef[0].close();
            }
        }
    }
}
