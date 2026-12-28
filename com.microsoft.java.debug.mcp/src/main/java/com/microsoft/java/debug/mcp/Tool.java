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

import java.util.logging.Level;
import java.util.logging.Logger;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

/**
 * A tool: what a language model gets to know about it, and the code that carries it out.
 */
final class Tool {
    private static final Logger logger = Logger.getLogger(Tool.class.getName());

    private final String name;
    private final String description;
    private final Schema schema;
    private final Handler handler;
    private final JsonObject annotations = new JsonObject();

    /** The code of a tool. It returns the text for the language model. */
    interface Handler {
        String call(Arguments arguments) throws ToolException, InterruptedException;
    }

    /**
     * Constructor.
     *
     * @param description what it does and when to use it, for a language model that knows nothing else about it
     */
    Tool(String name, String description, Schema schema, Handler handler) {
        this.name = name;
        this.description = description;
        this.schema = schema;
        this.handler = handler;
        annotations.addProperty("readOnlyHint", false);
        annotations.addProperty("destructiveHint", false);
        annotations.addProperty("openWorldHint", false);
    }

    /**
     * Marks a tool that changes nothing. A client may call it at the same time as others.
     */
    Tool readOnly() {
        annotations.addProperty("readOnlyHint", true);
        return this;
    }

    Tool destructive() {
        annotations.addProperty("destructiveHint", true);
        return this;
    }

    String getName() {
        return name;
    }

    JsonObject toJson() {
        JsonObject json = new JsonObject();
        json.addProperty("name", name);
        json.addProperty("description", description);
        json.add("inputSchema", schema.toJson());
        json.add("annotations", annotations);
        return json;
    }

    /**
     * Carries out a call. A failure is a normal result with a mark, because the language model can often do something about it.
     */
    JsonObject call(JsonObject json) throws InterruptedException {
        String text;
        boolean isError = false;
        try {
            Arguments arguments = new Arguments(json);
            schema.check(arguments);
            text = handler.call(arguments);
        } catch (ToolException e) {
            text = e.getMessage();
            isError = true;
        } catch (RuntimeException | Error e) {
            logger.log(Level.SEVERE, "The tool " + name + " failed.", e);
            text = String.format("The MCP server has a bug: %s. Tell the user about it, and try to do without this call.",
                    Text.oneLine(e.toString(), 1_000));
            isError = true;
        }

        JsonObject block = new JsonObject();
        block.addProperty("type", "text");
        block.addProperty("text", Text.limit(text));
        JsonArray content = new JsonArray();
        content.add(block);
        JsonObject result = new JsonObject();
        result.add("content", content);
        result.addProperty("isError", isError);
        return result;
    }
}
