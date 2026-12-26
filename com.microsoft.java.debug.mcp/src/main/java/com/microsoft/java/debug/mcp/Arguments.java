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

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

/**
 * The arguments of a tool call. A number or a boolean in quotes is fine. Anything else that is wrong is reported so that the language model can
 * correct it.
 */
final class Arguments {
    private final JsonObject values;

    Arguments(JsonObject values) {
        this.values = values;
    }

    Set<String> getNames() {
        return values.keySet();
    }

    /**
     * Whether an argument has a value. A blank string is none.
     */
    boolean has(String name) {
        JsonElement value = values.get(name);
        return value != null && !value.isJsonNull() && !(value.isJsonPrimitive() && value.getAsString().isBlank());
    }

    /**
     * Gets a string, or null if it is missing.
     */
    String getString(String name) throws ToolException {
        return has(name) ? getPrimitive(name, "a string").getAsString() : null;
    }

    /**
     * Gets a whole number, or null if it is missing.
     */
    Long getLong(String name) throws ToolException {
        if (!has(name)) {
            return null;
        }
        try {
            return new BigDecimal(getPrimitive(name, "a whole number").getAsString().trim()).longValueExact();
        } catch (ArithmeticException | NumberFormatException e) {
            throw createTypeException(name, "a whole number");
        }
    }

    /**
     * Gets a whole number that is at least the given minimum.
     *
     * @param defaultValue the value if it is missing
     */
    int getInt(String name, int defaultValue, int min) throws ToolException {
        Long value = getLong(name);
        if (value == null) {
            return defaultValue;
        }
        if (value < min || value > Integer.MAX_VALUE) {
            throw new ToolException(String.format("'%s' must be at least %d, not %d.", name, min, value));
        }
        return value.intValue();
    }

    /**
     * Gets a boolean, or null if it is missing.
     */
    Boolean getBoolean(String name) throws ToolException {
        if (!has(name)) {
            return null;
        }
        String value = getPrimitive(name, "true or false").getAsString();
        if (!value.equalsIgnoreCase("true") && !value.equalsIgnoreCase("false")) {
            throw createTypeException(name, "true or false");
        }
        return Boolean.valueOf(value);
    }

    /**
     * Gets an object whose fields are strings, or null if it is missing.
     */
    JsonObject getStringMap(String name) throws ToolException {
        if (!has(name)) {
            return null;
        }
        if (!values.get(name).isJsonObject()) {
            throw createTypeException(name, "an object with names and strings");
        }
        JsonObject strings = new JsonObject();
        for (Map.Entry<String, JsonElement> entry : values.getAsJsonObject(name).entrySet()) {
            if (!entry.getValue().isJsonPrimitive()) {
                throw createTypeException(name, "an object with names and strings");
            }
            strings.addProperty(entry.getKey(), entry.getValue().getAsString());
        }
        return strings;
    }

    /**
     * Gets a list of objects. It is empty if the argument is missing.
     */
    List<Arguments> getList(String name, Schema itemSchema) throws ToolException {
        List<Arguments> items = new ArrayList<>();
        if (has(name)) {
            if (!values.get(name).isJsonArray()) {
                throw createTypeException(name, "a list of objects");
            }
            for (JsonElement item : values.getAsJsonArray(name)) {
                if (!item.isJsonObject()) {
                    throw createTypeException(name, "a list of objects");
                }
                Arguments arguments = new Arguments(item.getAsJsonObject());
                itemSchema.check(arguments);
                items.add(arguments);
            }
        }
        return items;
    }

    private JsonPrimitive getPrimitive(String name, String expected) throws ToolException {
        if (!values.get(name).isJsonPrimitive()) {
            throw createTypeException(name, expected);
        }
        return values.getAsJsonPrimitive(name);
    }

    private ToolException createTypeException(String name, String expected) {
        return new ToolException(String.format("'%s' must be %s, not %s.", name, expected, Text.oneLine(values.get(name).toString(), 200)));
    }
}
