/*******************************************************************************
 * Copyright (c) 2017 Microsoft Corporation and others.
 * All rights reserved. This program and the accompanying materials
 * are made available under the terms of the Eclipse Public License v1.0
 * which accompanies this distribution, and is available at
 * http://www.eclipse.org/legal/epl-v10.html
 *
 * Contributors:
 *     Microsoft Corporation - initial API and implementation
 *******************************************************************************/

package com.microsoft.java.debug.core.adapter;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.logging.Level;
import java.util.logging.Logger;

import com.google.gson.JsonObject;
import com.microsoft.java.debug.core.Configuration;
import com.microsoft.java.debug.core.adapter.handler.AttachRequestHandler;
import com.microsoft.java.debug.core.adapter.handler.BreakpointLocationsRequestHander;
import com.microsoft.java.debug.core.adapter.handler.CompletionsHandler;
import com.microsoft.java.debug.core.adapter.handler.ConfigurationDoneRequestHandler;
import com.microsoft.java.debug.core.adapter.handler.DataBreakpointInfoRequestHandler;
import com.microsoft.java.debug.core.adapter.handler.DisconnectRequestHandler;
import com.microsoft.java.debug.core.adapter.handler.DisconnectRequestWithoutDebuggingHandler;
import com.microsoft.java.debug.core.adapter.handler.EvaluateRequestHandler;
import com.microsoft.java.debug.core.adapter.handler.ExceptionInfoRequestHandler;
import com.microsoft.java.debug.core.adapter.handler.HotCodeReplaceHandler;
import com.microsoft.java.debug.core.adapter.handler.InitializeRequestHandler;
import com.microsoft.java.debug.core.adapter.handler.InlineValuesRequestHandler;
import com.microsoft.java.debug.core.adapter.handler.LaunchRequestHandler;
import com.microsoft.java.debug.core.adapter.handler.ProcessIdHandler;
import com.microsoft.java.debug.core.adapter.handler.RefreshFramesHandler;
import com.microsoft.java.debug.core.adapter.handler.RefreshVariablesHandler;
import com.microsoft.java.debug.core.adapter.handler.RestartFrameHandler;
import com.microsoft.java.debug.core.adapter.handler.ScopesRequestHandler;
import com.microsoft.java.debug.core.adapter.handler.SetBreakpointsRequestHandler;
import com.microsoft.java.debug.core.adapter.handler.SetDataBreakpointsRequestHandler;
import com.microsoft.java.debug.core.adapter.handler.SetExceptionBreakpointsRequestHandler;
import com.microsoft.java.debug.core.adapter.handler.SetFunctionBreakpointsRequestHandler;
import com.microsoft.java.debug.core.adapter.handler.SetVariableRequestHandler;
import com.microsoft.java.debug.core.adapter.handler.SourceRequestHandler;
import com.microsoft.java.debug.core.adapter.handler.StackTraceRequestHandler;
import com.microsoft.java.debug.core.adapter.handler.StepInTargetsRequestHandler;
import com.microsoft.java.debug.core.adapter.handler.StepRequestHandler;
import com.microsoft.java.debug.core.adapter.handler.TerminateRequestHandler;
import com.microsoft.java.debug.core.adapter.handler.ThreadsRequestHandler;
import com.microsoft.java.debug.core.adapter.handler.VariablesRequestHandler;
import com.microsoft.java.debug.core.protocol.IProtocolServer;
import com.microsoft.java.debug.core.protocol.JsonUtils;
import com.microsoft.java.debug.core.protocol.Messages;
import com.microsoft.java.debug.core.protocol.Requests.Arguments;
import com.microsoft.java.debug.core.protocol.Requests.Command;

public class DebugAdapter implements IDebugAdapter {
    private static final Logger logger = Logger.getLogger(Configuration.LOGGER_NAME);

    private IDebugAdapterContext debugContext = null;
    private Map<Command, List<IDebugRequestHandler>> requestHandlersForDebug = null;
    private Map<Command, List<IDebugRequestHandler>> requestHandlersForNoDebug = null;

    /**
     * Constructor.
     */
    public DebugAdapter(IProtocolServer server, IProviderContext providerContext) {
        this.debugContext = new DebugAdapterContext(server, providerContext);
        requestHandlersForDebug = new HashMap<>();
        requestHandlersForNoDebug = new HashMap<>();
        initialize();
    }

    /**
     * Gets the state of the debug session that this adapter serves.
     */
    public IDebugAdapterContext getDebugContext() {
        return debugContext;
    }

    @Override
    public CompletableFuture<Messages.Response> dispatchRequest(Messages.Request request) {
        Messages.Response response = new Messages.Response();
        response.request_seq = request.seq;
        response.command = request.command;
        response.success = true;

        Command command = Command.parse(request.command);

        if (debugContext.isVmTerminated() && command != Command.DISCONNECT) {
            return CompletableFuture.completedFuture(response);
        }
        if (!debugContext.isInitialized()
                && command != Command.INITIALIZE
                && command != Command.DISCONNECT
                && command != Command.UNSUPPORTED) {
            final String errorMessage = String.format(
                    "'%s' request is rejected since the debug session has not been initialized yet.", request.command);
            logger.log(Level.SEVERE, errorMessage);
            ErrorCode errorCode = ErrorCode.SESSION_NOT_INITIALIZED;
            if (command == Command.LAUNCH) {
                errorCode = ErrorCode.LAUNCH_FAILURE;
            } else if (command == Command.ATTACH) {
                errorCode = ErrorCode.ATTACH_FAILURE;
            }
            return AdapterUtils.createAsyncErrorResponse(response, errorCode, errorMessage);
        }
        if (debugContext.isInitialized() && command == Command.INITIALIZE) {
            final String errorMessage = "'initialize' request is rejected since the debug session has already been initialized.";
            logger.log(Level.SEVERE, errorMessage);
            return AdapterUtils.createAsyncErrorResponse(response, ErrorCode.UNKNOWN_FAILURE, errorMessage);
        }
        // Arguments are optional in the protocol. Read a missing or null value as an empty object,
        // so handlers always get an instance with its default field values.
        JsonObject arguments = request.arguments != null ? request.arguments : new JsonObject();
        Arguments cmdArgs = JsonUtils.fromJson(arguments, command.getArgumentType());
        List<IDebugRequestHandler> handlers = this.debugContext.getLaunchMode() == LaunchMode.DEBUG
                ? requestHandlersForDebug.get(command) : requestHandlersForNoDebug.get(command);
        if (handlers != null && !handlers.isEmpty()) {
            CompletableFuture<Messages.Response> future = CompletableFuture.completedFuture(response);
            for (IDebugRequestHandler handler : handlers) {
                future = future.thenCompose((res) -> {
                    return handler.handle(command, cmdArgs, res, debugContext);
                });
            }
            return future;
        } else {
            final String errorMessage = String.format("Unrecognized request: { _request: %s }", request.command);
            logger.log(Level.SEVERE, errorMessage);
            return AdapterUtils.createAsyncErrorResponse(response, ErrorCode.UNRECOGNIZED_REQUEST_FAILURE, errorMessage);
        }
    }

    protected void initialize() {
        // Register request handlers.
        // When there are multiple handlers registered for the same request, follow the rule "first register, first execute".
        registerHandler(new InitializeRequestHandler());
        registerHandler(new LaunchRequestHandler());
        registerHandler(new TerminateRequestHandler());

        // DEBUG mode only
        registerHandlerForDebug(new AttachRequestHandler());
        registerHandlerForDebug(new ConfigurationDoneRequestHandler());
        registerHandlerForDebug(new DisconnectRequestHandler());
        registerHandlerForDebug(new SetBreakpointsRequestHandler());
        registerHandlerForDebug(new SetExceptionBreakpointsRequestHandler());
        registerHandlerForDebug(new SourceRequestHandler());
        registerHandlerForDebug(new ThreadsRequestHandler());
        registerHandlerForDebug(new StepRequestHandler());
        registerHandlerForDebug(new StackTraceRequestHandler());
        registerHandlerForDebug(new ScopesRequestHandler());
        registerHandlerForDebug(new VariablesRequestHandler());
        registerHandlerForDebug(new SetVariableRequestHandler());
        registerHandlerForDebug(new EvaluateRequestHandler());
        registerHandlerForDebug(new HotCodeReplaceHandler());
        registerHandlerForDebug(new RestartFrameHandler());
        registerHandlerForDebug(new CompletionsHandler());
        registerHandlerForDebug(new ExceptionInfoRequestHandler());
        registerHandlerForDebug(new DataBreakpointInfoRequestHandler());
        registerHandlerForDebug(new SetDataBreakpointsRequestHandler());
        registerHandlerForDebug(new InlineValuesRequestHandler());
        registerHandlerForDebug(new RefreshVariablesHandler());
        registerHandlerForDebug(new ProcessIdHandler());
        registerHandlerForDebug(new SetFunctionBreakpointsRequestHandler());
        registerHandlerForDebug(new BreakpointLocationsRequestHander());
        registerHandlerForDebug(new StepInTargetsRequestHandler());
        registerHandlerForDebug(new RefreshFramesHandler());

        // NO_DEBUG mode only
        registerHandlerForNoDebug(new DisconnectRequestWithoutDebuggingHandler());
        registerHandlerForNoDebug(new ProcessIdHandler());
    }

    protected void registerHandlerForDebug(IDebugRequestHandler handler) {
        registerHandler(requestHandlersForDebug, handler);
    }

    protected void registerHandlerForNoDebug(IDebugRequestHandler handler) {
        registerHandler(requestHandlersForNoDebug, handler);
    }

    protected void registerHandler(IDebugRequestHandler handler) {
        registerHandler(requestHandlersForDebug, handler);
        registerHandler(requestHandlersForNoDebug, handler);
    }

    private void registerHandler(Map<Command, List<IDebugRequestHandler>> requestHandlers, IDebugRequestHandler handler) {
        for (Command command : handler.getTargetCommands()) {
            List<IDebugRequestHandler> handlerList = requestHandlers.get(command);
            if (handlerList == null) {
                handlerList = new ArrayList<>();
                requestHandlers.put(command, handlerList);
            }
            handler.initialize(debugContext);
            handlerList.add(handler);
        }
    }

}
