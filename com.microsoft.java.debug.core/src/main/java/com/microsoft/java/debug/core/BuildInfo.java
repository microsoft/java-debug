/*******************************************************************************
 * Copyright (c) 2017-2022 Microsoft Corporation and others.
 * All rights reserved. This program and the accompanying materials
 * are made available under the terms of the Eclipse Public License v1.0
 * which accompanies this distribution, and is available at
 * http://www.eclipse.org/legal/epl-v10.html
 *
 * Contributors:
 *     Microsoft Corporation - initial API and implementation
 *******************************************************************************/

package com.microsoft.java.debug.core;

import java.io.IOException;
import java.io.InputStream;
import java.util.Properties;

/**
 * Identifies which build of the debugger is running.
 */
public final class BuildInfo {
    private static final Properties PROPERTIES = readProperties();

    private BuildInfo() {
    }

    /**
     * The line that every debug session prints first in the debug console. It shows which build is installed, and whether AI agents can join.
     */
    public static String getBanner() {
        return String.format("[Custom Java Debugger] version %s, build %s, MCP server support %s%n",
            PROPERTIES.getProperty("version", "unknown"),
            PROPERTIES.getProperty("buildTime", "unknown"),
            Boolean.getBoolean("java.debug.mcp.enabled") ? "ON" : "OFF");
    }

    private static Properties readProperties() {
        Properties properties = new Properties();
        try (InputStream in = BuildInfo.class.getResourceAsStream("/java-debug-build.properties")) {
            if (in != null) {
                properties.load(in);
            }
        } catch (IOException e) {
            // Fall through, the banner must never break a debug session.
        }
        return properties;
    }
}
