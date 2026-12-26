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

import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Locale;

/**
 * Starts the MCP server. The client talks to it through its standard streams.
 */
public final class Main {
    private static final String USAGE = String.join(System.lineSeparator(),
            "Gives an AI agent such as Claude Code tools to debug Java programs, together with the user of VS Code.",
            "The agent starts this program itself and talks to it through its standard streams.",
            "",
            "Usage: java -jar com.microsoft.java.debug.mcp.jar [options]",
            "  --workspace <folder>     The folder of the project. Default: CLAUDE_PROJECT_DIR, else the current folder.",
            "  --endpoint-dir <folder>  Where the debuggers make themselves known. Default: JAVA_DEBUG_MCP_DIR, else ~/.java-debug-mcp.",
            "  --version                Prints the version.",
            "  --help                   Prints this text.",
            "",
            "In VS Code, the setting java.jdt.ls.vmargs has to contain -Djava.debug.mcp.enabled=true.");

    private Main() {
    }

    /**
     * Runs until the client closes the standard input.
     */
    public static void main(String[] args) throws IOException {
        // Only messages may get to the client, and this program writes them in another way. Whatever else is printed goes to the log.
        System.setOut(System.err);
        // In some languages, numbers would get digits that the client does not understand.
        Locale.setDefault(Locale.ROOT);

        String workspace = getEnvironment("CLAUDE_PROJECT_DIR", System.getProperty("user.dir"));
        String endpointFolder = getEnvironment("JAVA_DEBUG_MCP_DIR", Paths.get(System.getProperty("user.home"), ".java-debug-mcp").toString());
        for (int i = 0; i < args.length; i++) {
            boolean hasValue = i + 1 < args.length;
            if (args[i].equals("--workspace") && hasValue) {
                workspace = args[++i];
            } else if (args[i].equals("--endpoint-dir") && hasValue) {
                endpointFolder = args[++i];
            } else if (args[i].equals("--version")) {
                exit(getVersion(), 0);
            } else if (args[i].equals("--help")) {
                exit(USAGE, 0);
            } else {
                exit(String.format("The option '%s' is unknown or has no value.%n%n%s", args[i], USAGE), 2);
            }
        }

        WorkingFolder workingFolder = null;
        EndpointDirectory endpoints = null;
        try {
            workingFolder = new WorkingFolder(Path.of(workspace));
            endpoints = new EndpointDirectory(Path.of(endpointFolder), workingFolder);
        } catch (InvalidPathException e) {
            exit("This is not a folder: " + e.getMessage(), 2);
        }
        new McpServer(System.in, new FileOutputStream(FileDescriptor.out), getVersion(), DebugTools.INSTRUCTIONS,
                DebugTools.create(endpoints, workingFolder), endpoints::setClient).run();
        // The debugger cleans up when the connection breaks. Any delay here would only make the client kill this process.
        System.exit(0);
    }

    private static void exit(String message, int code) {
        System.err.println(message);
        System.exit(code);
    }

    private static String getEnvironment(String name, String defaultValue) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? defaultValue : value;
    }

    private static String getVersion() {
        String version = Main.class.getPackage().getImplementationVersion();
        return version == null ? "unknown" : version;
    }
}
