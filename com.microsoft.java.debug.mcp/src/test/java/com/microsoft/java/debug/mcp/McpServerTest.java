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

package com.microsoft.java.debug.mcp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

public class McpServerTest {
    private static final String META = "'_meta':{'io.modelcontextprotocol/protocolVersion':'2026-07-28','io.modelcontextprotocol/clientCapabilities':{},"
            + "'io.modelcontextprotocol/clientInfo':{'name':'claude-code','title':'Claude Code','version':'2.1'}}";

    private final PipedOutputStream input = new PipedOutputStream();
    private final BlockingQueue<String> lines = new LinkedBlockingQueue<>();
    private final List<String> clients = new ArrayList<>();
    private final CountDownLatch blockedCall = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private final CountDownLatch interrupted = new CountDownLatch(1);
    private Thread server;

    @Before
    public void startServer() throws Exception {
        List<Tool> tools = Arrays.asList(
                new Tool("echo", "Returns the text.", new Schema().string("text", "The text.").integer("count", "A number.").require("text"),
                        arguments -> arguments.getString("text")),
                new Tool("block", "Waits.", new Schema(), arguments -> block()),
                new Tool("fail", "Fails.", new Schema(), arguments -> {
                    throw new ToolException("Do something else.");
                }),
                new Tool("crash", "Has a bug.", new Schema(), arguments -> {
                    throw new IllegalStateException("bug");
                }));
        PipedOutputStream output = new PipedOutputStream();
        PipedInputStream serverInput = new PipedInputStream(input, 1_000_000);
        BufferedReader reader = new BufferedReader(new InputStreamReader(new PipedInputStream(output, 1_000_000), StandardCharsets.UTF_8));
        McpServer mcpServer = new McpServer(serverInput, output, "1.2.3", "How to use it.", tools, (name, version) -> clients.add(name + " " + version));
        server = startThread(mcpServer::run);
        startThread(() -> {
            for (String line = reader.readLine(); line != null; line = reader.readLine()) {
                lines.add(line);
            }
        });
    }

    private interface Task {
        void run() throws IOException;
    }

    private static Thread startThread(Task task) {
        Thread thread = new Thread(() -> {
            try {
                task.run();
            } catch (IOException e) {
                // The test is over.
            }
        });
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private String block() throws InterruptedException {
        blockedCall.countDown();
        try {
            release.await();
        } catch (InterruptedException e) {
            interrupted.countDown();
            throw e;
        }
        return "released";
    }

    /**
     * The server must end with its input, and nothing may have been printed that the test did not expect.
     */
    @After
    public void stopServer() throws Exception {
        try {
            input.close();
            server.join(FakeEndpoint.TIMEOUT_MS);
            assertFalse("The server still runs", server.isAlive());
            assertEquals(Collections.emptyList(), new ArrayList<>(lines));
        } finally {
            // Not earlier, because a call that is still running would be answered then.
            release.countDown();
        }
    }

    private void sendLine(String line) throws IOException {
        input.write((line + "\n").getBytes(StandardCharsets.UTF_8));
        input.flush();
    }

    private void send(String message) throws IOException {
        sendLine(JsonParser.parseString(message).toString());
    }

    private void sendRequest(int id, String method, String params) throws IOException {
        send(String.format("{'jsonrpc':'2.0','id':%d,'method':'%s','params':{%s}}", id, method, params));
    }

    private JsonObject receive() throws InterruptedException {
        String line = lines.poll(FakeEndpoint.TIMEOUT_MS, TimeUnit.MILLISECONDS);
        assertNotNull("There was no answer", line);
        JsonObject message = JsonParser.parseString(line).getAsJsonObject();
        assertEquals("2.0", message.get("jsonrpc").getAsString());
        return message;
    }

    private JsonObject receiveResult(int id) throws InterruptedException {
        JsonObject message = receive();
        assertEquals(message.toString(), id, message.get("id").getAsInt());
        assertTrue(message.toString(), message.has("result"));
        return message.getAsJsonObject("result");
    }

    private JsonObject receiveError(int code) throws InterruptedException {
        JsonObject message = receive();
        assertTrue(message.toString(), message.has("error") && message.has("id"));
        assertEquals(message.toString(), code, message.getAsJsonObject("error").get("code").getAsInt());
        return message;
    }

    private void initialize(String revision) throws Exception {
        sendRequest(0, "initialize", "'protocolVersion':'" + revision + "','capabilities':{},'clientInfo':{'name':'old-client','version':'1'}");
        receiveResult(0);
        send("{'jsonrpc':'2.0','method':'notifications/initialized'}");
    }

    private static String getText(JsonObject result) {
        JsonArray content = result.getAsJsonArray("content");
        assertEquals(1, content.size());
        assertEquals("text", content.get(0).getAsJsonObject().get("type").getAsString());
        return content.get(0).getAsJsonObject().get("text").getAsString();
    }

    private static JsonObject parse(String json) {
        return JsonParser.parseString(json).getAsJsonObject();
    }

    @Test
    public void testInitializeKeepsKnownRevision() throws Exception {
        for (String revision : Arrays.asList("2025-11-25", "2025-06-18", "2025-03-26", "2024-11-05")) {
            sendRequest(1, "initialize", "'protocolVersion':'" + revision + "','capabilities':{},'clientInfo':{'name':'old-client','version':'1'}");
            assertEquals(parse("{'protocolVersion':'" + revision + "','serverInfo':{'name':'java-debug','version':'1.2.3'},'capabilities':{'tools':{}},"
                    + "'instructions':'How to use it.'}"), receiveResult(1));
        }
        assertEquals("old-client 1", clients.get(0));
    }

    @Test
    public void testInitializeOffersLatestOldRevision() throws Exception {
        // The new revision has no "initialize", so it must never be the answer.
        for (String revision : Arrays.asList("2026-07-28", "2099-01-01", "1.0")) {
            sendRequest(1, "initialize", "'protocolVersion':'" + revision + "'");
            assertEquals("2025-11-25", receiveResult(1).get("protocolVersion").getAsString());
        }
        sendRequest(1, "initialize", "");
        assertEquals("2025-11-25", receiveResult(1).get("protocolVersion").getAsString());
        assertEquals("null null", clients.get(3));
    }

    @Test
    public void testOldStyle() throws Exception {
        initialize("2025-11-25");
        sendRequest(1, "ping", "");
        assertEquals(new JsonObject(), receiveResult(1));
        sendRequest(2, "tools/list", "");
        JsonObject list = receiveResult(2);
        assertEquals(Collections.singleton("tools"), list.keySet());
        assertEquals(parse("{'name':'echo','description':'Returns the text.','inputSchema':{'type':'object','properties':{"
                + "'text':{'type':'string','description':'The text.'},'count':{'type':'integer','description':'A number.'}},'required':['text'],"
                + "'additionalProperties':false},'annotations':{'readOnlyHint':false,'destructiveHint':false,'openWorldHint':false}}"),
                list.getAsJsonArray("tools").get(0));
        sendRequest(3, "tools/call", "'name':'echo','arguments':{'text':'hello'}");
        assertEquals(parse("{'content':[{'type':'text','text':'hello'}],'isError':false}"), receiveResult(3));
        sendRequest(4, "server/discover", "");
        receiveError(-32601);
    }

    @Test
    public void testNewStyle() throws Exception {
        sendRequest(1, "server/discover", META);
        assertEquals(parse("{'resultType':'complete','supportedVersions':['2026-07-28'],'capabilities':{'tools':{}},'instructions':'How to use it.','ttlMs':0,"
                + "'cacheScope':'private','_meta':{'io.modelcontextprotocol/serverInfo':{'name':'java-debug','version':'1.2.3'}}}"), receiveResult(1));
        sendRequest(2, "tools/list", META);
        JsonObject list = receiveResult(2);
        assertEquals("complete", list.get("resultType").getAsString());
        assertEquals(0, list.get("ttlMs").getAsInt());
        assertEquals("private", list.get("cacheScope").getAsString());
        assertEquals(4, list.getAsJsonArray("tools").size());
        sendRequest(3, "tools/call", "'name':'echo','arguments':{'text':'hello'}," + META);
        assertEquals(parse("{'content':[{'type':'text','text':'hello'}],'isError':false,'resultType':'complete'}"), receiveResult(3));
        sendRequest(4, "ping", META);
        receiveError(-32601);
        assertEquals("Claude Code 2.1", clients.get(0));
    }

    @Test
    public void testNewStyleNeedsMeta() throws Exception {
        sendRequest(1, "tools/list", "");
        receiveError(-32602);
        sendRequest(2, "server/discover", "'_meta':{'io.modelcontextprotocol/protocolVersion':'2026-07-28'}");
        receiveError(-32602);
        sendRequest(3, "tools/call", "'name':'echo','_meta':{'io.modelcontextprotocol/clientCapabilities':{}}");
        receiveError(-32602);
        // The old style has the ping already before "initialize".
        sendRequest(4, "ping", "");
        assertEquals(new JsonObject(), receiveResult(4));
    }

    @Test
    public void testNewStyleRefusesOtherRevisions() throws Exception {
        sendRequest(1, "server/discover", META.replace("2026-07-28", "2027-03-30"));
        assertEquals(parse("{'supported':['2026-07-28'],'requested':'2027-03-30'}"), receiveError(-32022).getAsJsonObject("error").getAsJsonObject("data"));
    }

    @Test
    public void testBothStylesInOneProcess() throws Exception {
        sendRequest(1, "server/discover", META);
        receiveResult(1);
        initialize("2025-11-25");
        sendRequest(2, "tools/call", "'name':'echo','arguments':{'text':'a'}");
        assertFalse(receiveResult(2).has("resultType"));
        sendRequest(3, "tools/call", "'name':'echo','arguments':{'text':'a'}," + META);
        assertTrue(receiveResult(3).has("resultType"));
    }

    @Test
    public void testIdsComeBackUnchanged() throws Exception {
        initialize("2025-11-25");
        for (String id : Arrays.asList("0", "7", "\"abc\"", "\"7\"", "12345678901234567890", "1.5")) {
            sendLine("{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"method\":\"tools/call\",\"params\":{\"name\":\"echo\",\"arguments\":{\"text\":\"a\"}}}");
            assertEquals(id, receive().get("id").toString());
        }
    }

    @Test
    public void testWaitingCallHoldsUpNobody() throws Exception {
        initialize("2025-11-25");
        sendRequest(1, "tools/call", "'name':'block'");
        assertTrue(blockedCall.await(FakeEndpoint.TIMEOUT_MS, TimeUnit.MILLISECONDS));
        sendRequest(2, "ping", "");
        receiveResult(2);
        sendRequest(3, "tools/call", "'name':'echo','arguments':{'text':'a'}");
        assertEquals("a", getText(receiveResult(3)));
        release.countDown();
        assertEquals("released", getText(receiveResult(1)));
    }

    @Test
    public void testManyCallsAtOnce() throws Exception {
        initialize("2025-11-25");
        StringBuilder batch = new StringBuilder();
        for (int i = 0; i < 200; i++) {
            batch.append(String.format("{\"jsonrpc\":\"2.0\",\"id\":%1$d,\"method\":\"tools/call\",\"params\":{\"name\":\"echo\",\"arguments\":{\"text\":\"t%1$d\"}}}%n",
                    i));
        }
        input.write(batch.toString().getBytes(StandardCharsets.UTF_8));
        input.flush();
        boolean[] answered = new boolean[200];
        for (int i = 0; i < 200; i++) {
            JsonObject message = receive();
            int id = message.get("id").getAsInt();
            assertFalse(answered[id]);
            answered[id] = true;
            assertEquals("t" + id, getText(message.getAsJsonObject("result")));
        }
    }

    @Test
    public void testCancelledCallGetsNoAnswer() throws Exception {
        sendRequest(5, "tools/call", "'name':'block'," + META);
        assertTrue(blockedCall.await(FakeEndpoint.TIMEOUT_MS, TimeUnit.MILLISECONDS));
        // The id of a call is a number here, so the string is another one.
        send("{'jsonrpc':'2.0','method':'notifications/cancelled','params':{'requestId':'5'}}");
        assertFalse(interrupted.await(100, TimeUnit.MILLISECONDS));
        send("{'jsonrpc':'2.0','method':'notifications/cancelled','params':{'requestId':5,'reason':'The user pressed Escape.'}}");
        assertTrue(interrupted.await(FakeEndpoint.TIMEOUT_MS, TimeUnit.MILLISECONDS));
        sendRequest(6, "tools/call", "'name':'echo','arguments':{'text':'a'}," + META);
        // The end of the test checks that nothing else comes.
        receiveResult(6);
    }

    @Test
    public void testStrangeCancellationsAreIgnored() throws Exception {
        for (String params : Arrays.asList("{'requestId':99}", "{'requestId':null}", "{'requestId':{}}", "{}", "[]", "null", "7")) {
            send("{'jsonrpc':'2.0','method':'notifications/cancelled','params':" + params + "}");
        }
        send("{'jsonrpc':'2.0','method':'notifications/cancelled'}");
        sendRequest(1, "ping", "");
        receiveResult(1);
    }

    @Test
    public void testEndOfInputDuringCall() throws Exception {
        initialize("2025-11-25");
        sendRequest(1, "tools/call", "'name':'block'");
        assertTrue(blockedCall.await(FakeEndpoint.TIMEOUT_MS, TimeUnit.MILLISECONDS));
        input.close();
        server.join(FakeEndpoint.TIMEOUT_MS);
        assertFalse(server.isAlive());
    }

    @Test
    public void testLastLineWithoutLineBreak() throws Exception {
        input.write("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}".getBytes(StandardCharsets.UTF_8));
        input.close();
        receiveResult(1);
    }

    @Test
    public void testInvalidJson() throws Exception {
        for (String line : Arrays.asList("hello", "{", "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"} x", "{'id':1}", "{\"id\":1,}", "[1,", "\"\\u12x4\"",
                "{\"a\":1}{\"a\":1}", "[".repeat(100_000))) {
            sendLine(line);
            assertTrue(receiveError(-32700).get("id").isJsonNull());
        }
        sendRequest(1, "ping", "");
        receiveResult(1);
    }

    @Test
    public void testInvalidRequests() throws Exception {
        for (String message : Arrays.asList("{}", "[]", "7", "null", "'text'", "{'jsonrpc':'2.0','id':1}", "{'jsonrpc':'2.0','id':1,'method':7}",
                "{'jsonrpc':'2.0','id':{},'method':'ping'}", "{'jsonrpc':'2.0','id':null,'method':'ping'}", "{'jsonrpc':'2.0','id':true,'method':'ping'}")) {
            send(message);
            receiveError(-32600);
        }
        for (String params : Arrays.asList("[]", "7", "'text'")) {
            send("{'jsonrpc':'2.0','id':2,'method':'ping','params':" + params + "}");
            assertEquals(2, receiveError(-32602).get("id").getAsInt());
        }
    }

    @Test
    public void testBlankLinesAnswersAndUnknownNotificationsAreIgnored() throws Exception {
        sendLine("");
        sendLine("  \r");
        send("{'jsonrpc':'2.0','id':1,'result':{}}");
        send("{'jsonrpc':'2.0','id':1,'error':{'code':1,'message':'no'}}");
        send("{'jsonrpc':'2.0','method':'notifications/unknown','params':[]}");
        sendRequest(1, "ping", "");
        receiveResult(1);
    }

    @Test
    public void testUnknownMethodAndTool() throws Exception {
        initialize("2025-11-25");
        sendRequest(1, "resources/list", "");
        assertEquals("Method not found: resources/list", receiveError(-32601).getAsJsonObject("error").get("message").getAsString());
        sendRequest(2, "tools/call", "'name':'nothing'");
        assertEquals("Unknown tool: nothing", receiveError(-32602).getAsJsonObject("error").get("message").getAsString());
        sendRequest(3, "tools/call", "");
        receiveError(-32602);
        sendRequest(4, "tools/call", "'name':'echo','arguments':[]");
        receiveError(-32602);
    }

    @Test
    public void testSeveralMessagesInOneLine() throws Exception {
        initialize("2025-03-26");
        send("[{'jsonrpc':'2.0','id':1,'method':'ping'},{'jsonrpc':'2.0','method':'notifications/initialized'},{'jsonrpc':'2.0','id':2,'method':'ping'}]");
        receiveResult(1);
        receiveResult(2);
    }

    @Test
    public void testFailuresOfToolsAreResults() throws Exception {
        initialize("2025-11-25");
        sendRequest(1, "tools/call", "'name':'fail'");
        assertEquals(parse("{'content':[{'type':'text','text':'Do something else.'}],'isError':true}"), receiveResult(1));
        sendRequest(2, "tools/call", "'name':'crash'");
        JsonObject result = receiveResult(2);
        assertTrue(result.get("isError").getAsBoolean());
        assertTrue(getText(result), getText(result).contains("IllegalStateException: bug"));
    }

    @Test
    public void testWrongArgumentsAreResults() throws Exception {
        initialize("2025-11-25");
        sendRequest(1, "tools/call", "'name':'echo'");
        assertEquals("The argument 'text' is missing. The text.", receiveFailure(1));
        sendRequest(2, "tools/call", "'name':'echo','arguments':null");
        assertEquals("The argument 'text' is missing. The text.", receiveFailure(2));
        sendRequest(3, "tools/call", "'name':'echo','arguments':{'text':'a','size':1}");
        assertEquals("There is no argument \"size\". Use only these: text, count.", receiveFailure(3));
        sendRequest(4, "tools/call", "'name':'echo','arguments':{'text':{'a':1}}");
        assertEquals("'text' must be a string, not {\"a\":1}.", receiveFailure(4));
    }

    private String receiveFailure(int id) throws InterruptedException {
        JsonObject result = receiveResult(id);
        assertTrue(result.toString(), result.get("isError").getAsBoolean());
        return getText(result);
    }

    @Test
    public void testTextOutsideAscii() throws Exception {
        initialize("2025-11-25");
        String text = "Größe \u00e9 \u4e2d\u6587 \ud83d\ude00 \u2028 \u0000 \"\\ \t";
        JsonObject arguments = new JsonObject();
        arguments.addProperty("text", text);
        JsonObject params = new JsonObject();
        params.addProperty("name", "echo");
        params.add("arguments", arguments);
        JsonObject request = parse("{'jsonrpc':'2.0','id':1,'method':'tools/call'}");
        request.add("params", params);
        sendLine(request.toString());
        assertEquals(text, getText(receiveResult(1)));
    }

    @Test
    public void testLongResultIsCut() throws Exception {
        initialize("2025-11-25");
        sendRequest(1, "tools/call", "'name':'echo','arguments':{'text':'" + "\u4e2d".repeat(100_000) + "'}");
        String text = getText(receiveResult(1));
        assertTrue(text.length() + " characters", Text.countBytes(text) <= Text.MAX_BYTES && text.length() > 3_000);
        assertTrue(text, text.matches("\u4e2d+\n... \\(cut, because it is too long\\)"));
    }
}
