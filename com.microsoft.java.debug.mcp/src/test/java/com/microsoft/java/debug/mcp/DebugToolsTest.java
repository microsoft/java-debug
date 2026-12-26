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
import static org.junit.Assert.assertTrue;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.junit.Test;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/**
 * Tests what a client gets to know about the tools.
 */
public class DebugToolsTest {
    private static final List<String> NAMES = Arrays.asList("list_sessions", "launch", "attach", "end_session", "get_state", "wait_for_stop", "get_output",
            "get_exception_info", "list_threads", "get_stack", "get_variables", "evaluate", "set_variable", "set_breakpoint", "remove_breakpoint", "list_breakpoints",
            "set_exception_breakpoints", "continue", "step", "pause", "claim_thread", "release_thread");
    private static final Set<String> READ_ONLY = Set.of("list_sessions", "get_state", "wait_for_stop", "get_output", "get_exception_info", "list_threads", "get_stack",
            "get_variables", "list_breakpoints");
    private static final Set<String> TYPES = Set.of("string", "integer", "boolean", "array", "object");

    private final List<JsonObject> tools;

    public DebugToolsTest() {
        WorkingFolder workingFolder = new WorkingFolder(Path.of("."));
        tools = DebugTools.create(new EndpointDirectory(Path.of("."), workingFolder), workingFolder).stream().map(Tool::toJson).collect(Collectors.toList());
    }

    @Test
    public void testNames() {
        List<String> names = tools.stream().map(tool -> tool.get("name").getAsString()).sorted().collect(Collectors.toList());
        assertEquals(NAMES.stream().sorted().collect(Collectors.toList()), names);
        // Claude Code puts "mcp__<server>__" in front and allows 128 characters.
        names.forEach(name -> assertTrue(name, name.matches("[a-z_]{1,64}")));
    }

    @Test
    public void testDescriptions() {
        for (JsonObject tool : tools) {
            String description = tool.get("description").getAsString();
            assertTrue(description, description.length() > 50 && description.length() < 500 && description.endsWith("."));
        }
    }

    @Test
    public void testSchemas() {
        tools.forEach(tool -> checkSchema(tool.get("name").getAsString(), tool.getAsJsonObject("inputSchema")));
    }

    private static void checkSchema(String place, JsonObject schema) {
        assertEquals(place, "object", schema.get("type").getAsString());
        assertFalse(place, schema.get("additionalProperties").getAsBoolean());
        JsonObject properties = schema.getAsJsonObject("properties");
        for (String name : properties.keySet()) {
            String property = place + "." + name;
            assertTrue(property, name.matches("[a-zA-Z]{1,64}"));
            JsonObject definition = properties.getAsJsonObject(name);
            String description = definition.get("description").getAsString();
            assertTrue(property + ": " + description, description.length() > 10 && description.length() < 300 && description.endsWith("."));
            String type = definition.get("type").getAsString();
            assertTrue(property, TYPES.contains(type));
            if (type.equals("array")) {
                checkSchema(property, definition.getAsJsonObject("items"));
            } else if (type.equals("object")) {
                assertEquals(property, "string", definition.getAsJsonObject("additionalProperties").get("type").getAsString());
            }
        }
        if (schema.has("required")) {
            assertTrue(place, schema.getAsJsonArray("required").size() > 0);
            for (JsonElement name : schema.getAsJsonArray("required")) {
                assertTrue(place, properties.has(name.getAsString()));
            }
        }
    }

    @Test
    public void testAnnotations() {
        for (JsonObject tool : tools) {
            String name = tool.get("name").getAsString();
            JsonObject annotations = tool.getAsJsonObject("annotations");
            assertEquals(name, READ_ONLY.contains(name), annotations.get("readOnlyHint").getAsBoolean());
            assertEquals(name, name.equals("end_session"), annotations.get("destructiveHint").getAsBoolean());
            assertFalse(name, annotations.get("openWorldHint").getAsBoolean());
        }
    }

    @Test
    public void testInstructions() {
        assertTrue(DebugTools.INSTRUCTIONS.length() + " characters", DebugTools.INSTRUCTIONS.length() < 2_048);
        for (String name : List.of("get_state", "set_breakpoint", "wait_for_stop", "launch", "evaluate", "get_variables", "get_stack", "step", "continue",
                "set_variable", "claim_thread")) {
            assertTrue(name, NAMES.contains(name) && DebugTools.INSTRUCTIONS.contains(name));
        }
    }

    @Test
    public void testToolsInTextsExist() {
        checkToolNames(DebugTools.INSTRUCTIONS);
        tools.forEach(tool -> checkToolNames(tool.toString()));
    }

    /**
     * Checks that a text names no tool that does not exist, because that would lead the language model astray.
     */
    static void checkToolNames(String text) {
        Matcher matcher = Pattern.compile("[a-z]+(_[a-z]+)+").matcher(text.replace("transport=dt_socket", ""));
        while (matcher.find()) {
            assertTrue(matcher.group() + " in " + text, NAMES.contains(matcher.group()));
        }
    }

    /**
     * An agent can only mind the others if it can say which stop, thread and claim it means.
     */
    @Test
    public void testArgumentsForSeveralAgents() {
        for (JsonObject tool : tools) {
            String name = tool.get("name").getAsString();
            Set<String> arguments = tool.getAsJsonObject("inputSchema").getAsJsonObject("properties").keySet();
            assertEquals(name, Set.of("continue", "step").contains(name), arguments.contains("stopId"));
            assertEquals(name, Set.of("continue", "step", "pause", "evaluate", "set_variable", "wait_for_stop", "release_thread").contains(name),
                    arguments.contains("claimId"));
            assertEquals(name, Set.of("launch", "attach", "set_breakpoint", "remove_breakpoint", "claim_thread").contains(name), arguments.contains("label"));
        }
    }
}
