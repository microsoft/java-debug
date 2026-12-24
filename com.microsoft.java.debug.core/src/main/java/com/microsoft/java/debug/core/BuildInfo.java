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
    private static final String BUILD_TIME = readBuildTime();

    private BuildInfo() {
    }

    public static String getBanner() {
        return String.format("[Custom Java Debugger] build %s%n", BUILD_TIME);
    }

    private static String readBuildTime() {
        try (InputStream in = BuildInfo.class.getResourceAsStream("/java-debug-build.properties")) {
            if (in != null) {
                Properties properties = new Properties();
                properties.load(in);
                return properties.getProperty("buildTime", "unknown");
            }
        } catch (IOException e) {
            // Fall through, the banner must never break a debug session.
        }
        return "unknown";
    }
}
