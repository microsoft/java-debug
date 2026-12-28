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

import java.util.Arrays;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/**
 * The arguments that a tool takes. The client gets it as a JSON schema, and calls are checked with it.
 */
final class Schema {
    private final JsonObject properties = new JsonObject();
    private final JsonArray required = new JsonArray();

    Schema string(String name, String description) {
        return add(name, "string", description);
    }

    Schema integer(String name, String description) {
        return add(name, "integer", description);
    }

    Schema flag(String name, String description) {
        return add(name, "boolean", description);
    }

    /**
     * Adds an argument that is one of a few words.
     */
    Schema choice(String name, String description, String... words) {
        JsonArray values = new JsonArray();
        Arrays.stream(words).forEach(values::add);
        add(name, "string", description);
        properties.getAsJsonObject(name).add("enum", values);
        return this;
    }

    /**
     * Adds an argument that is an object with any names, each with a string.
     */
    Schema stringMap(String name, String description) {
        JsonObject value = new JsonObject();
        value.addProperty("type", "string");
        add(name, "object", description);
        properties.getAsJsonObject(name).add("additionalProperties", value);
        return this;
    }

    Schema list(String name, String description, Schema items) {
        add(name, "array", description);
        properties.getAsJsonObject(name).add("items", items.toJson());
        return this;
    }

    private Schema add(String name, String type, String description) {
        JsonObject property = new JsonObject();
        property.addProperty("type", type);
        property.addProperty("description", description);
        properties.add(name, property);
        return this;
    }

    /**
     * Marks arguments as required. The others are optional.
     */
    Schema require(String... names) {
        Arrays.stream(names).forEach(required::add);
        return this;
    }

    JsonObject toJson() {
        JsonObject json = new JsonObject();
        json.addProperty("type", "object");
        json.add("properties", properties);
        if (required.size() > 0) {
            json.add("required", required);
        }
        json.addProperty("additionalProperties", false);
        return json;
    }

    /**
     * Checks that all required arguments are there. An unknown one is an error, because the caller would think that it has an effect. Only a tool
     * without any arguments doesn't mind.
     */
    void check(Arguments arguments) throws ToolException {
        for (String name : arguments.getNames()) {
            if (properties.size() > 0 && !properties.has(name)) {
                throw new ToolException(String.format("There is no argument %s. Use only these: %s.", Text.quote(name),
                        String.join(", ", properties.keySet())));
            }
        }
        for (JsonElement name : required) {
            if (!arguments.has(name.getAsString())) {
                throw new ToolException(String.format("The argument '%s' is missing. %s", name.getAsString(),
                        properties.getAsJsonObject(name.getAsString()).get("description").getAsString()));
            }
        }
    }
}
