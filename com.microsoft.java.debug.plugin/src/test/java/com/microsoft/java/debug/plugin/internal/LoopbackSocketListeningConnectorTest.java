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

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Paths;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.Test;

import com.sun.jdi.VirtualMachine;
import com.sun.jdi.connect.Connector;
import com.sun.jdi.connect.IllegalConnectorArgumentsException;
import com.sun.jdi.connect.ListeningConnector;
import com.sun.jdi.connect.TransportTimeoutException;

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
}
