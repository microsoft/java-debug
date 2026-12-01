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
import java.nio.charset.StandardCharsets;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.eclipse.jdi.internal.VirtualMachineManagerImpl;
import org.eclipse.jdi.internal.connect.SocketListeningConnectorImpl;
import org.junit.Test;

import com.microsoft.java.debug.core.Configuration;
import com.microsoft.java.debug.core.DebugUtility;
import com.microsoft.java.debug.core.LaunchException;
import com.microsoft.java.debug.core.UsageDataStore;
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

    @Test
    public void resolvesHandshakeTimeoutFromSystemPropertyWithFallback() {
        try {
            System.clearProperty(LoopbackSocketListeningConnector.HANDSHAKE_TIMEOUT_PROPERTY);
            assertEquals(
                    LoopbackSocketListeningConnector.DEFAULT_HANDSHAKE_TIMEOUT_MS,
                    LoopbackSocketListeningConnector.resolveHandshakeTimeoutMs(0));
            assertEquals(
                    LoopbackSocketListeningConnector.DEFAULT_HANDSHAKE_TIMEOUT_MS,
                    LoopbackSocketListeningConnector.resolveHandshakeTimeoutMs(10_000));
            assertEquals(200, LoopbackSocketListeningConnector.resolveHandshakeTimeoutMs(200));

            System.setProperty(LoopbackSocketListeningConnector.HANDSHAKE_TIMEOUT_PROPERTY, "15000");
            assertEquals(15_000, LoopbackSocketListeningConnector.resolveHandshakeTimeoutMs(10_000));
            assertEquals(15_000, LoopbackSocketListeningConnector.resolveHandshakeTimeoutMs(200));

            System.setProperty(LoopbackSocketListeningConnector.HANDSHAKE_TIMEOUT_PROPERTY, "0");
            assertEquals(
                    LoopbackSocketListeningConnector.DEFAULT_HANDSHAKE_TIMEOUT_MS,
                    LoopbackSocketListeningConnector.resolveHandshakeTimeoutMs(10_000));

            System.setProperty(LoopbackSocketListeningConnector.HANDSHAKE_TIMEOUT_PROPERTY, "-500");
            assertEquals(250, LoopbackSocketListeningConnector.resolveHandshakeTimeoutMs(250));

            System.setProperty(LoopbackSocketListeningConnector.HANDSHAKE_TIMEOUT_PROPERTY, "invalid");
            assertEquals(
                    LoopbackSocketListeningConnector.DEFAULT_HANDSHAKE_TIMEOUT_MS,
                    LoopbackSocketListeningConnector.resolveHandshakeTimeoutMs(0));
        } finally {
            System.clearProperty(LoopbackSocketListeningConnector.HANDSHAKE_TIMEOUT_PROPERTY);
        }
    }

    @Test
    public void recordsUsageTelemetryForJdwpHandshakeOutcomesAndDistinguishesAcceptTimeout() throws Exception {
        Logger usageLogger = Logger.getLogger(Configuration.USAGE_DATA_LOGGER_NAME);
        Level previousLevel = usageLogger.getLevel();
        boolean hasUsageHandler = Arrays.stream(usageLogger.getHandlers())
                .anyMatch(UsageDataLogHandler.class::isInstance);
        UsageDataLogHandler temporaryHandler = hasUsageHandler ? null : new UsageDataLogHandler(Level.ALL);
        if (temporaryHandler != null) {
            usageLogger.setLevel(Level.ALL);
            usageLogger.addHandler(temporaryHandler);
        }
        UsageDataStore.getInstance().fetchAll();

        AdvancedVirtualMachineManager vmManager = new AdvancedVirtualMachineManager();
        LoopbackSocketListeningConnector connector = new LoopbackSocketListeningConnector(vmManager);
        try {
            // 1. accept() timeout without any client must NOT emit a "jdwp handshake" usage entry.
            Map<String, Connector.Argument> acceptTimeoutArgs = connector.defaultArguments();
            ((Connector.IntegerArgument) acceptTimeoutArgs.get(LoopbackSocketListeningConnector.ARG_TIMEOUT)).setValue(100);
            connector.startListening(acceptTimeoutArgs);
            try {
                connector.accept(acceptTimeoutArgs);
                fail("Expected TransportTimeoutException on idle accept().");
            } catch (TransportTimeoutException expected) {
                // expected
            } finally {
                connector.stopListening(acceptTimeoutArgs);
            }
            assertTrue("Idle accept() timeout must not record jdwp handshake usage data.",
                    fetchJdwpHandshakeEntries().isEmpty());

            // 2. Stalled peer triggers handshake timeout and records outcome="timeout".
            Map<String, Connector.Argument> timeoutArgs = connector.defaultArguments();
            ((Connector.IntegerArgument) timeoutArgs.get(LoopbackSocketListeningConnector.ARG_TIMEOUT)).setValue(150);
            String timeoutAddr = connector.startListening(timeoutArgs);
            int timeoutPort = Integer.parseInt(timeoutAddr.substring("127.0.0.1:".length()));
            CompletableFuture<Void> stalledClient = CompletableFuture.runAsync(() -> {
                try (Socket s = new Socket()) {
                    s.connect(new InetSocketAddress("127.0.0.1", timeoutPort), 1_000);
                    Thread.sleep(600);
                } catch (Exception ignored) {
                    // Closed when server handshake times out.
                }
            });
            try {
                connector.accept(timeoutArgs);
                fail("Expected TransportTimeoutException on stalled JDWP peer.");
            } catch (TransportTimeoutException expected) {
                // expected
            } finally {
                connector.stopListening(timeoutArgs);
                stalledClient.get(2, TimeUnit.SECONDS);
            }
            List<Map<?, ?>> timeoutEntries = fetchJdwpHandshakeEntries();
            assertEquals(1, timeoutEntries.size());
            assertEquals("timeout", timeoutEntries.get(0).get("outcome"));
            assertEquals("150", timeoutEntries.get(0).get("timeoutMs"));
            assertTrue(timeoutEntries.get(0).get("duration") instanceof Number);
            assertTrue(((Number) timeoutEntries.get(0).get("duration")).longValue() >= 0L);

            // 3. Invalid handshake payload records outcome="invalid".
            Map<String, Connector.Argument> invalidArgs = connector.defaultArguments();
            ((Connector.IntegerArgument) invalidArgs.get(LoopbackSocketListeningConnector.ARG_TIMEOUT)).setValue(1_000);
            String invalidAddr = connector.startListening(invalidArgs);
            int invalidPort = Integer.parseInt(invalidAddr.substring("127.0.0.1:".length()));
            CompletableFuture<Void> badPeer = CompletableFuture.runAsync(() -> {
                try (Socket s = new Socket()) {
                    s.setSoTimeout(2_000);
                    s.connect(new InetSocketAddress("127.0.0.1", invalidPort), 1_000);
                    s.getOutputStream().write("NOT-A-HANDSHAKE".getBytes(StandardCharsets.US_ASCII));
                    s.getOutputStream().flush();
                    // Keep socket open and drain server bytes until server rejects and closes,
                    // avoiding a Windows TCP RST on close-with-unread-data.
                    byte[] sink = new byte[64];
                    while (s.getInputStream().read(sink) != -1) {
                        // drain
                    }
                } catch (Exception ignored) {
                    // ignore
                }
            });
            try {
                connector.accept(invalidArgs);
                fail("Expected IOException for invalid JDWP handshake.");
            } catch (IOException expected) {
                assertTrue("Unexpected message: " + expected.getMessage(),
                        expected.getMessage().contains("invalid JDWP handshake"));
            } finally {
                connector.stopListening(invalidArgs);
                badPeer.get(2, TimeUnit.SECONDS);
            }
            List<Map<?, ?>> invalidEntries = fetchJdwpHandshakeEntries();
            assertEquals(1, invalidEntries.size());
            assertEquals("invalid", invalidEntries.get(0).get("outcome"));

            // 4. Peer closing immediately records outcome="eof".
            Map<String, Connector.Argument> eofArgs = connector.defaultArguments();
            ((Connector.IntegerArgument) eofArgs.get(LoopbackSocketListeningConnector.ARG_TIMEOUT)).setValue(1_000);
            String eofAddr = connector.startListening(eofArgs);
            int eofPort = Integer.parseInt(eofAddr.substring("127.0.0.1:".length()));
            CompletableFuture<Void> eofPeer = CompletableFuture.runAsync(() -> {
                try (Socket s = new Socket()) {
                    s.setSoTimeout(2_000);
                    s.connect(new InetSocketAddress("127.0.0.1", eofPort), 1_000);
                    s.shutdownOutput();
                    // Drain server handshake bytes until server closes so EOF is not preempted by TCP RST.
                    byte[] sink = new byte[64];
                    while (s.getInputStream().read(sink) != -1) {
                        // drain
                    }
                } catch (Exception ignored) {
                    // ignore
                }
            });
            try {
                connector.accept(eofArgs);
                fail("Expected IOException for EOF during JDWP handshake.");
            } catch (IOException expected) {
                assertTrue("Unexpected message: " + expected.getMessage(),
                        expected.getMessage().contains("EOF"));
            } finally {
                connector.stopListening(eofArgs);
                eofPeer.get(2, TimeUnit.SECONDS);
            }
            List<Map<?, ?>> eofEntries = fetchJdwpHandshakeEntries();
            assertEquals(1, eofEntries.size());
            assertEquals("eof", eofEntries.get(0).get("outcome"));

            // 5. Real debuggee JVM records outcome="success" with non-negative duration.
            Map<String, Connector.Argument> okArgs = connector.defaultArguments();
            ((Connector.IntegerArgument) okArgs.get(LoopbackSocketListeningConnector.ARG_TIMEOUT)).setValue(10_000);
            String okAddr = connector.startListening(okArgs);
            Process debuggee = null;
            VirtualMachine vm = null;
            try {
                CompletableFuture<VirtualMachine> vmFuture = CompletableFuture.supplyAsync(() -> {
                    try {
                        return connector.accept(okArgs);
                    } catch (Exception ex) {
                        throw new RuntimeException(ex);
                    }
                });
                String javaBin = Paths.get(System.getProperty("java.home"), "bin",
                        File.separatorChar == '\\' ? "java.exe" : "java").toString();
                ProcessBuilder pb = new ProcessBuilder(
                        javaBin,
                        "-agentlib:jdwp=transport=dt_socket,server=n,suspend=y,address=" + okAddr,
                        "-version");
                pb.redirectErrorStream(true);
                debuggee = pb.start();
                vm = vmFuture.get(10, TimeUnit.SECONDS);
                connector.stopListening(okArgs);
                vm.resume();
                assertTrue(debuggee.waitFor(10, TimeUnit.SECONDS));
            } finally {
                connector.stopListening(okArgs);
                if (vm != null) {
                    try {
                        vm.dispose();
                    } catch (Exception ignore) {
                        // already exited
                    }
                }
                if (debuggee != null && debuggee.isAlive()) {
                    debuggee.destroyForcibly();
                }
            }
            List<Map<?, ?>> okEntries = fetchJdwpHandshakeEntries();
            assertEquals(1, okEntries.size());
            assertEquals("success", okEntries.get(0).get("outcome"));
            assertTrue(okEntries.get(0).get("duration") instanceof Number);
            assertTrue(((Number) okEntries.get(0).get("duration")).longValue() >= 0L);
        } finally {
            if (temporaryHandler != null) {
                usageLogger.removeHandler(temporaryHandler);
                usageLogger.setLevel(previousLevel);
            }
            UsageDataStore.getInstance().fetchAll();
        }
    }

    private static List<Map<?, ?>> fetchJdwpHandshakeEntries() {
        List<Map<?, ?>> matches = new ArrayList<>();
        for (Object item : UsageDataStore.getInstance().fetchAll()) {
            if (item instanceof Map<?, ?>) {
                Map<?, ?> entry = (Map<?, ?>) item;
                if ("jdwp handshake".equals(entry.get("description"))) {
                    matches.add(entry);
                }
            }
        }
        return matches;
    }
}
