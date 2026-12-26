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

import org.apache.commons.lang3.StringUtils;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/**
 * Reads the arguments of a guest's request. A missing or wrong argument is an error with the code
 * {@link GuestException#INVALID_REQUEST}.
 */
public final class GuestArguments {
    private final JsonObject arguments;

    public GuestArguments(JsonObject arguments) {
        this.arguments = arguments == null ? new JsonObject() : arguments;
    }

    public boolean has(String name) {
        JsonElement value = arguments.get(name);
        return value != null && !value.isJsonNull();
    }

    /**
     * Gets a string, or null if it is missing or blank.
     */
    public String getString(String name) throws GuestException {
        if (!has(name)) {
            return null;
        }
        if (!arguments.get(name).isJsonPrimitive()) {
            throw invalid("'" + name + "' must be a string.");
        }
        String value = arguments.get(name).getAsString();
        return StringUtils.isBlank(value) ? null : value;
    }

    /**
     * Gets a string that must be there.
     */
    public String requireString(String name) throws GuestException {
        String value = getString(name);
        if (value == null) {
            throw missing(name);
        }
        return value;
    }

    /**
     * Gets a number, or null if it is missing.
     */
    public Long getLong(String name) throws GuestException {
        if (!has(name)) {
            return null;
        }
        try {
            return arguments.get(name).getAsLong();
        } catch (NumberFormatException | UnsupportedOperationException | IllegalStateException e) {
            throw invalid("'" + name + "' must be a whole number.");
        }
    }

    /**
     * Gets a number that must be there.
     */
    public long requireLong(String name) throws GuestException {
        Long value = getLong(name);
        if (value == null) {
            throw missing(name);
        }
        return value;
    }

    /**
     * Gets a number in a range.
     *
     * @param defaultValue the value if it is missing
     */
    public int getInt(String name, int defaultValue, int min, int max) throws GuestException {
        Long value = getLong(name);
        if (value == null) {
            return defaultValue;
        }
        if (value < min || value > max) {
            throw invalid(String.format("'%s' must be between %d and %d.", name, min, max));
        }
        return value.intValue();
    }

    /**
     * Gets a boolean.
     *
     * @param defaultValue the value if it is missing
     */
    public boolean getBoolean(String name, boolean defaultValue) throws GuestException {
        if (!has(name)) {
            return defaultValue;
        }
        JsonElement value = arguments.get(name);
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean()) {
            throw invalid("'" + name + "' must be true or false.");
        }
        return value.getAsBoolean();
    }

    /**
     * Gets a list of objects. It is empty if the argument is missing.
     */
    public JsonObject[] getObjects(String name) throws GuestException {
        if (!has(name)) {
            return new JsonObject[0];
        }
        if (!arguments.get(name).isJsonArray()) {
            throw invalid("'" + name + "' must be a list.");
        }
        JsonArray array = arguments.getAsJsonArray(name);
        JsonObject[] objects = new JsonObject[array.size()];
        for (int i = 0; i < objects.length; i++) {
            if (!array.get(i).isJsonObject()) {
                throw invalid("'" + name + "' must be a list of objects.");
            }
            objects[i] = array.get(i).getAsJsonObject();
        }
        return objects;
    }

    private static GuestException missing(String name) {
        return invalid("'" + name + "' is missing.");
    }

    private static GuestException invalid(String message) {
        return new GuestException(GuestException.INVALID_REQUEST, message);
    }
}
