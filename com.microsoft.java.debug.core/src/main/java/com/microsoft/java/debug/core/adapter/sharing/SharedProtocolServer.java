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

import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.CompletableFuture;

import com.microsoft.java.debug.core.adapter.DebugAdapter;
import com.microsoft.java.debug.core.adapter.IDebugAdapter;
import com.microsoft.java.debug.core.adapter.IDebugAdapterFactory;
import com.microsoft.java.debug.core.adapter.IProviderContext;
import com.microsoft.java.debug.core.adapter.ProtocolServer;
import com.microsoft.java.debug.core.protocol.Events.BreakpointEvent;
import com.microsoft.java.debug.core.protocol.Events.DebugEvent;
import com.microsoft.java.debug.core.protocol.Events.TelemetryEvent;
import com.microsoft.java.debug.core.protocol.Events.UserNotificationEvent;
import com.microsoft.java.debug.core.protocol.IProtocolServer;
import com.microsoft.java.debug.core.protocol.Messages;

/**
 * A protocol server whose debug session can be shared. The client on the other end of the stream, called the primary client, owns the
 * session. Others in this process can join it as guests, see {@link #getSession()}.
 *
 * <p>Requests of guests wait in the same queue as those of the primary client, so the debug adapter still sees one request after the other.
 * As long as no guest does anything, the primary client gets exactly what a {@link ProtocolServer} would send.</p>
 */
public class SharedProtocolServer extends ProtocolServer {
    private final SharedSession session;
    private final boolean headless;
    /** The request of the primary client that is being handled, in the form that the debug adapter gets. */
    private volatile Messages.Request primaryRequest;

    /**
     * Constructs a server for a client that is connected through the given streams.
     */
    public SharedProtocolServer(InputStream input, OutputStream output, IProviderContext providers) {
        this(input, output, new AdapterFactory(providers), false);
    }

    private SharedProtocolServer(InputStream input, OutputStream output, AdapterFactory factory, boolean headless) {
        super(input, output, factory);
        this.headless = headless;
        this.session = new SharedSession(this, factory.adapter, headless);
    }

    /**
     * Creates a server without a primary client. A guest starts the program with {@link Guest#start} and owns the session. There is no stream
     * to read, so {@link #run()} must not be called.
     */
    public static SharedProtocolServer createHeadless(IProviderContext providers) {
        return new SharedProtocolServer(InputStream.nullInputStream(), OutputStream.nullOutputStream(), new AdapterFactory(providers), true);
    }

    public SharedSession getSession() {
        return session;
    }

    @Override
    public void run() {
        try {
            super.run();
        } finally {
            session.close();
        }
    }

    @Override
    protected boolean enqueueRequest(Messages.Request request) {
        if (!(request instanceof GuestJob)) {
            session.onPrimaryRequestArrived(request);
        }
        return super.enqueueRequest(request);
    }

    @Override
    protected void dispatchRequest(Messages.Request request) {
        if (request instanceof GuestJob) {
            GuestJob job = (GuestJob) request;
            CompletableFuture<Object> work;
            beginDispatch();
            try {
                work = session.run(job);
            } finally {
                endDispatch();
            }
            // If it is an evaluation that takes longer, the stops of other threads are reported in the meantime.
            session.finishTurn(job, work);
            return;
        }

        beginDispatch();
        try {
            Messages.Response answer = session.answerForGuests(request);
            if (answer != null) {
                sendResponse(answer);
                return;
            }
        } finally {
            endDispatch();
        }

        Messages.Request effectiveRequest = session.beforePrimaryRequest(request);
        primaryRequest = effectiveRequest;
        try {
            super.dispatchRequest(effectiveRequest);
        } finally {
            primaryRequest = null;
        }
        session.afterPrimaryRequest(effectiveRequest);
    }

    @Override
    public void sendResponse(Messages.Response response) {
        Messages.Request request = primaryRequest;
        if (request != null && request.seq == response.request_seq) {
            session.onPrimaryResponse(request, response);
        }
        super.sendResponse(response);
    }

    @Override
    protected void deliverEvent(DebugEvent event) {
        if ((event instanceof TelemetryEvent || event instanceof BreakpointEvent) && AdapterClient.isActive()) {
            // It is about a request that the primary client did not send, or a breakpoint that it does not know yet.
            return;
        }
        if (event instanceof UserNotificationEvent && session.isForGuestsOnly((UserNotificationEvent) event)) {
            session.afterEvent(event, null);
            return;
        }
        StopTracker.Stop stop = session.beforeEvent(event);
        sendToPrimary(event);
        session.afterEvent(event, stop);
    }

    /**
     * Sends an event about something that a guest did, and that the session knows already.
     */
    void sendToPrimary(DebugEvent event) {
        if (!headless) {
            super.deliverEvent(event);
        }
    }

    /**
     * Puts a job at the end of the request queue.
     *
     * @return false if the queue is closed
     */
    boolean enqueue(GuestJob job) {
        return enqueueRequest(job);
    }

    void closeQueue() {
        completeRequests();
    }

    /** Keeps the debug adapter, which is created while the super class is constructed. */
    private static final class AdapterFactory implements IDebugAdapterFactory {
        private final IProviderContext providers;
        private DebugAdapter adapter;

        private AdapterFactory(IProviderContext providers) {
            this.providers = providers;
        }

        @Override
        public IDebugAdapter create(IProtocolServer server) {
            adapter = new DebugAdapter(server, providers);
            return adapter;
        }
    }
}
