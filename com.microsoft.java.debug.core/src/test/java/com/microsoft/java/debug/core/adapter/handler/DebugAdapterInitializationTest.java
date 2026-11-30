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

package com.microsoft.java.debug.core.adapter.handler;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import org.easymock.EasyMock;
import org.junit.Test;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.microsoft.java.debug.core.adapter.DebugAdapter;
import com.microsoft.java.debug.core.adapter.DebugAdapterContext;
import com.microsoft.java.debug.core.adapter.ICompletionsProvider;
import com.microsoft.java.debug.core.adapter.IEvaluationProvider;
import com.microsoft.java.debug.core.adapter.IHotCodeReplaceProvider;
import com.microsoft.java.debug.core.adapter.IProviderContext;
import com.microsoft.java.debug.core.adapter.ISourceLookUpProvider;
import com.microsoft.java.debug.core.adapter.IVirtualMachineManagerProvider;
import com.microsoft.java.debug.core.adapter.ProviderContext;
import com.microsoft.java.debug.core.protocol.Events.DebugEvent;
import com.microsoft.java.debug.core.protocol.IProtocolServer;
import com.microsoft.java.debug.core.protocol.Messages.Request;
import com.microsoft.java.debug.core.protocol.Messages.Response;
import com.microsoft.java.debug.core.protocol.Requests.AttachArguments;
import com.microsoft.java.debug.core.protocol.Requests.Command;

import io.reactivex.subjects.PublishSubject;

public class DebugAdapterInitializationTest {

    @Test
    public void rejectsCommandsBeforeInitializeExceptDisconnect() {
        StubProtocolServer protocolServer = new StubProtocolServer();
        DebugAdapter adapter = new DebugAdapter(protocolServer, createMinimalProviderContext());

        String[] gatedCommands = new String[] {
            "launch", "attach", "terminate", "evaluate", "threads", "setBreakpoints", "redefineClasses"
        };
        for (String command : gatedCommands) {
            Response response = adapter.dispatchRequest(new Request(1, command, new JsonObject())).join();
            assertFalse("Command '" + command + "' must be rejected before initialize.", response.success);
            assertNotNull(response.body);
        }

        JsonObject malformedLaunchArgs = new JsonObject();
        malformedLaunchArgs.add("args", new JsonArray());
        Response malformedPreInit = adapter.dispatchRequest(new Request(2, "launch", malformedLaunchArgs)).join();
        assertFalse("Malformed launch arguments before initialize must still be rejected cleanly.", malformedPreInit.success);

        Response disconnectResponse = adapter.dispatchRequest(new Request(3, "disconnect", new JsonObject())).join();
        assertTrue("Disconnect before initialize must remain permitted for clean teardown.", disconnectResponse.success);
    }

    @Test
    public void allowsInitializeOnceAndRejectsDuplicateInitialize() {
        StubProtocolServer protocolServer = new StubProtocolServer();
        DebugAdapter adapter = new DebugAdapter(protocolServer, createMinimalProviderContext());

        Response firstInit = adapter.dispatchRequest(new Request(1, "initialize", new JsonObject())).join();
        assertTrue(firstInit.success);

        Response duplicateInit = adapter.dispatchRequest(new Request(2, "initialize", new JsonObject())).join();
        assertFalse("Duplicate initialize on an already initialized session must be rejected.", duplicateInit.success);
    }

    @Test
    public void attachHandlerRejectsUninitializedContextDirectly() {
        DebugAdapterContext uninitializedContext = new DebugAdapterContext(
                new StubProtocolServer(), createMinimalProviderContext());
        AttachRequestHandler handler = new AttachRequestHandler();
        Response response = handler.handle(
                Command.ATTACH, new AttachArguments(), new Response(1, "attach"), uninitializedContext).join();
        assertFalse("Uninitialized attach request must fail.", response.success);
        assertNotNull(response.body);
    }

    @Test
    public void debuggeeProcessHelperDoesNotTerminateCurrentJvmProcess() {
        long selfPid = ProcessHandle.current().pid();
        DebugAdapterContext context = new DebugAdapterContext(new StubProtocolServer(), createMinimalProviderContext());
        context.setProcessId(selfPid);
        DebuggeeProcessHelper.terminate(context);
        assertTrue("Current JVM process must remain alive.", ProcessHandle.current().isAlive());
    }

    private static IProviderContext createMinimalProviderContext() {
        ProviderContext context = new ProviderContext();
        ISourceLookUpProvider sourceProvider = EasyMock.createNiceMock(ISourceLookUpProvider.class);
        IVirtualMachineManagerProvider vmProvider = EasyMock.createNiceMock(IVirtualMachineManagerProvider.class);
        IHotCodeReplaceProvider hcrProvider = EasyMock.createNiceMock(IHotCodeReplaceProvider.class);
        EasyMock.expect(hcrProvider.getEventHub()).andReturn(PublishSubject.create()).anyTimes();
        ICompletionsProvider completionsProvider = EasyMock.createNiceMock(ICompletionsProvider.class);
        IEvaluationProvider evaluationProvider = EasyMock.createNiceMock(IEvaluationProvider.class);
        EasyMock.replay(sourceProvider, vmProvider, hcrProvider, completionsProvider, evaluationProvider);

        context.registerProvider(ISourceLookUpProvider.class, sourceProvider);
        context.registerProvider(IVirtualMachineManagerProvider.class, vmProvider);
        context.registerProvider(IHotCodeReplaceProvider.class, hcrProvider);
        context.registerProvider(ICompletionsProvider.class, completionsProvider);
        context.registerProvider(IEvaluationProvider.class, evaluationProvider);
        return context;
    }

    private static final class StubProtocolServer implements IProtocolServer {
        private final List<DebugEvent> events = new ArrayList<>();

        @Override
        public void sendResponse(Response response) {
        }

        @Override
        public void sendEvent(DebugEvent event) {
            events.add(event);
        }

        @Override
        public CompletableFuture<Response> sendRequest(Request request) {
            return CompletableFuture.completedFuture(new Response(request.seq, request.command, true));
        }

        @Override
        public CompletableFuture<Response> sendRequest(Request request, long timeout) {
            return CompletableFuture.completedFuture(new Response(request.seq, request.command, true));
        }
    }
}
