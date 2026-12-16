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

package com.microsoft.java.debug.core.protocol;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.Test;

import com.google.gson.JsonObject;
import com.google.gson.JsonSyntaxException;
import com.microsoft.java.debug.core.adapter.ErrorCode;
import com.microsoft.java.debug.core.protocol.Messages.Request;
import com.microsoft.java.debug.core.protocol.Messages.Response;

public class AbstractProtocolServerTest {

    @Test
    public void handlesBackToBackMultiByteUtf8FramesAndEmbeddedCrLf() throws Exception {
        String firstBody = "{\"seq\":1,\"type\":\"request\",\"command\":\"evaluate\","
                + "\"arguments\":{\"expression\":\"\u3053\u3093\u306b\u3061\u306f\\r\\n\\r\\n\ud83d\ude80\"}}";
        String secondBody = "{\"seq\":2,\"type\":\"request\",\"command\":\"disconnect\",\"arguments\":{}}";

        byte[] streamBytes = concatFrames(frameDap(firstBody), frameDap(secondBody));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        List<Request> received = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch latch = new CountDownLatch(2);

        AbstractProtocolServer server = new RecordingProtocolServer(
                new ByteArrayInputStream(streamBytes), out, received, latch, 1024 * 1024);
        server.run();

        assertTrue("Expected both framed requests to be dispatched.", latch.await(5, TimeUnit.SECONDS));
        assertEquals(2, received.size());
        assertEquals("evaluate", received.get(0).command);
        JsonObject exprArgs = received.get(0).arguments;
        assertEquals("\u3053\u3093\u306b\u3061\u306f\r\n\r\n\ud83d\ude80", exprArgs.get("expression").getAsString());
        assertEquals("disconnect", received.get(1).command);
    }

    @Test
    public void dispatchesRequestWhoseArgumentsAreNull() throws Exception {
        String body = "{\"seq\":1,\"type\":\"request\",\"command\":\"threads\",\"arguments\":null}";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        List<Request> received = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch latch = new CountDownLatch(1);

        AbstractProtocolServer server = new RecordingProtocolServer(
                new ByteArrayInputStream(frameDap(body)), out, received, latch, 1024 * 1024);
        server.run();

        assertTrue("A request with null arguments should still be dispatched.", latch.await(5, TimeUnit.SECONDS));
        assertEquals(1, received.size());
        assertEquals("threads", received.get(0).command);
        assertEquals(null, received.get(0).arguments);
    }

    @Test(expected = JsonSyntaxException.class)
    public void rejectsArgumentsThatAreNotAnObject() {
        JsonUtils.fromJson("{\"seq\":1,\"type\":\"request\",\"command\":\"threads\",\"arguments\":[]}", Request.class);
    }

    @Test
    public void rejectsHttpCrossProtocolHeaderWithInvalidDapHeaderError() {
        String requestJson = "{\"seq\":1,\"type\":\"request\",\"command\":\"initialize\"}";
        byte[] jsonBytes = requestJson.getBytes(StandardCharsets.UTF_8);
        String httpPayload = "POST / HTTP/1.1\r\nHost: localhost\r\nContent-Length: "
                + jsonBytes.length + "\r\n\r\n" + requestJson;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        List<Request> received = Collections.synchronizedList(new ArrayList<>());

        AbstractProtocolServer server = new RecordingProtocolServer(
                new ByteArrayInputStream(httpPayload.getBytes(StandardCharsets.UTF_8)),
                out,
                received,
                new CountDownLatch(0),
                1024 * 1024);
        server.run();

        assertTrue("HTTP request must not be dispatched as a DAP request.", received.isEmpty());
        String outputText = out.toString(StandardCharsets.UTF_8);
        assertTrue(outputText.contains("\"id\":" + ErrorCode.INVALID_DAP_HEADER.getId()));
    }

    @Test
    public void rejectsOversizedContentLengthBeforeAllocatingPayload() {
        String oversizedFrame = "Content-Length: 999999999\r\n\r\n{\"seq\":1,\"type\":\"request\",\"command\":\"initialize\"}";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        List<Request> received = Collections.synchronizedList(new ArrayList<>());

        RecordingProtocolServer server = new RecordingProtocolServer(
                new ByteArrayInputStream(oversizedFrame.getBytes(StandardCharsets.US_ASCII)),
                out,
                received,
                new CountDownLatch(0),
                4096);
        server.run();

        assertTrue(received.isEmpty());
        assertTrue(server.isTerminated());
        assertEquals(0, out.size());
    }

    @Test
    public void rejectsUnboundedHeaderWithoutTerminator() {
        StringBuilder headerFlood = new StringBuilder("Content-Length: 10");
        while (headerFlood.length() < 10_000) {
            headerFlood.append(' ');
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        List<Request> received = Collections.synchronizedList(new ArrayList<>());

        RecordingProtocolServer server = new RecordingProtocolServer(
                new ByteArrayInputStream(headerFlood.toString().getBytes(StandardCharsets.US_ASCII)),
                out,
                received,
                new CountDownLatch(0),
                4096);
        server.run();

        assertTrue(received.isEmpty());
        assertTrue(server.isTerminated());
        assertEquals(0, out.size());
    }

    private static byte[] frameDap(String json) {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        byte[] header = ("Content-Length: " + body.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
        return concatFrames(header, body);
    }

    private static byte[] concatFrames(byte[] first, byte[] second) {
        byte[] combined = new byte[first.length + second.length];
        System.arraycopy(first, 0, combined, 0, first.length);
        System.arraycopy(second, 0, combined, first.length, second.length);
        return combined;
    }

    private static final class RecordingProtocolServer extends AbstractProtocolServer {
        private final List<Request> recordedRequests;
        private final CountDownLatch latch;

        RecordingProtocolServer(
                ByteArrayInputStream in,
                ByteArrayOutputStream out,
                List<Request> recordedRequests,
                CountDownLatch latch,
                int maxContentLength) {
            super(in, out, maxContentLength);
            this.recordedRequests = recordedRequests;
            this.latch = latch;
        }

        boolean isTerminated() {
            return this.terminateSession;
        }

        @Override
        protected void dispatchRequest(Request request) {
            recordedRequests.add(request);
            sendResponse(new Response(request.seq, request.command, true));
            latch.countDown();
        }
    }
}
