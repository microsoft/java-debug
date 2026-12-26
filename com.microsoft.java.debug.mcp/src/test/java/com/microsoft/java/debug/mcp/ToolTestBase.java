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
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.rules.TemporaryFolder;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/**
 * Calls tools that talk to a {@link FakeEndpoint}. It has one session with one stopped thread, as long as a test does not change that.
 */
public abstract class ToolTestBase {
    static final String STOP = "{'stopId':5,'threadId':28,'threadName':'worker-counter','reason':'breakpoint','allThreadsStopped':false,'causedBy':'mcp',"
            + "'hitBreakpointIds':[3]}";
    static final String OTHER_STOP = "{'stopId':4,'threadId':29,'threadName':'worker-mailer','reason':'step','allThreadsStopped':false,'causedBy':'user',"
            + "'hitBreakpointIds':[]}";
    static final String RUNNING = "'state':'running','stoppedThreads':[]";
    static final String STOPPED = "'state':'stopped','stoppedThreads':[" + STOP + "]";

    @Rule
    public final TemporaryFolder root = new TemporaryFolder();

    FakeEndpoint endpoint;
    Path files;
    Path project;
    Path source;
    private final Map<String, Tool> tools = new HashMap<>();

    @Before
    public void startEndpoint() throws Exception {
        files = root.newFolder("endpoints").toPath();
        project = root.newFolder("project").toPath();
        source = Files.createDirectories(project.resolve("src")).resolve("Counter.java");
        Files.write(source, String.join("\r\n", "package demo;", "", "class Counter {", "\tint count;", "", "\tvoid run() {", "\t\tint next = count + 1;",
                "\t\tcount = next;", "\t}", "}").getBytes(StandardCharsets.UTF_8));
        WorkingFolder workingFolder = new WorkingFolder(project);
        DebugTools.create(new EndpointDirectory(files, workingFolder), workingFolder).forEach(tool -> tools.put(tool.getName(), tool));

        endpoint = new FakeEndpoint(files, project.toString());
        endpoint.answer("listSessions", sessions(session("7-1", STOPPED)));
        endpoint.answer("listBreakpoints", "{'breakpoints':[" + breakpoint(3, "'owner':'mcp','mine':true") + "]}");
        endpoint.answer("stackTrace", "{'stopId':5,'threadName':'worker-counter','totalFrames':2,'frames':[" + frame(0, "Counter.run()", 7) + ","
                + "{'index':1,'name':'Thread.run()','line':833,'source':{'name':'Thread.java','path':'jdt://contents/java.base/Thread.class'}}]}");
        endpoint.answer("variables", "{'stopId':5,'start':0,'total':2,'variables':[{'name':'this','type':'Counter','value':'Counter@33','handle':'28.5.1.0'},"
                + "{'name':'next','type':'int','value':'12'}]}");
        endpoint.answer("output", "{'cursor':3,'from':0,'lostChars':0,'captured':true,'chunks':[{'category':'stdout','text':'ok\\n'}]}");
    }

    @After
    public void stopEndpoint() throws Exception {
        endpoint.close();
    }

    static String sessions(String... sessions) {
        return "{'sessions':[" + String.join(",", sessions) + "]}";
    }

    /**
     * Describes a program that the user started in VS Code.
     *
     * @param state the fields that say what it is doing
     */
    static String session(String id, String state) {
        return "{'sessionId':'" + id + "','kind':'launch','startedBy':'user','mine':false,'mainClass':'demo.WorkersMain','projectName':'sample',"
                + "'inspectable':true," + state + "}";
    }

    String breakpoint(int id, String details) {
        return "{'id':" + id + ",'path':" + quote(source) + ",'line':7,'state':'active'," + details + "}";
    }

    String frame(int index, String name, int line) {
        return "{'index':" + index + ",'name':'" + name + "','line':" + line + ",'source':{'name':'Counter.java','path':" + quote(source) + "}}";
    }

    static String quote(Object text) {
        return new Gson().toJson(text.toString());
    }

    /**
     * Calls a tool that is expected to do its work.
     */
    String call(String tool, String arguments) throws Exception {
        return call(tool, arguments, false);
    }

    /**
     * Calls a tool that is expected to fail.
     */
    String callAndFail(String tool, String arguments) throws Exception {
        return call(tool, arguments, true);
    }

    private String call(String tool, String arguments, boolean mustFail) throws Exception {
        JsonObject result = tools.get(tool).call(JsonParser.parseString("{" + arguments + "}").getAsJsonObject());
        String text = result.getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString();
        assertEquals(text, mustFail, result.get("isError").getAsBoolean());
        return text;
    }

    /**
     * Gets the arguments of the only request with a command.
     */
    JsonObject getRequest(String command) {
        List<JsonObject> requests = endpoint.getRequests(command);
        assertEquals(requests.toString(), 1, requests.size());
        return requests.get(0);
    }

    static void assertRequest(String expected, JsonObject request) {
        assertEquals(JsonParser.parseString(expected), request);
    }

    static void assertContains(String text, String part) {
        assertTrue(text, text.contains(part));
    }
}
