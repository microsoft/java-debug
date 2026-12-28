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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import com.google.gson.Gson;
import com.google.gson.JsonParseException;

/**
 * Finds the debuggers of the VS Code windows that have the working folder open, and keeps the connections to them.
 *
 * <p>Each debugger puts a file with its port and a token into a folder of the user. The file can outlive the debugger, so only an answer
 * proves that it is there. Debuggers come and go at any time, so the folder is read at every call.</p>
 */
final class EndpointDirectory {
    /** How long a debugger that hangs is left alone if there is another one. Each attempt takes some seconds. */
    private static final long RETRY_DELAY_NANOS = TimeUnit.SECONDS.toNanos(30);
    private static final int MAX_ITEM_BYTES = 700;
    // The sizes that a message may have after these lists.
    private static final int SIZE_WITH_FAILURES = 4_000;
    private static final int SIZE_WITH_LISTS = 7_000;
    private static final Gson GSON = new Gson();

    private final Path folder;
    private final WorkingFolder workingFolder;
    private final List<EndpointConnection> connections = new ArrayList<>();
    /** When debuggers did not answer, by token. */
    private final Map<String, Long> silentSince = new HashMap<>();
    // These are not guarded by the lock, because making a connection can take seconds.
    private volatile String clientName;
    private volatile String clientVersion;

    EndpointDirectory(Path folder, WorkingFolder workingFolder) {
        this.folder = folder;
        this.workingFolder = workingFolder;
    }

    /**
     * Sets who uses this server. The debugger tells it to the user.
     */
    void setClient(String name, String version) {
        clientName = name;
        clientVersion = version;
    }

    /**
     * Connects to all debuggers that belong to the working folder.
     *
     * @return the connections, the one whose folder is nearest first. There is at least one.
     */
    synchronized List<EndpointConnection> connect() throws ToolException, InterruptedException {
        List<String> otherWindows = new ArrayList<>();
        List<String> failures = new ArrayList<>();
        connections.removeIf(EndpointConnection::isClosed);
        List<EndpointTypes.EndpointInfo> infos = readFiles(failures);
        // Those that will hardly answer come last, because they only matter if there is no other.
        infos.sort(Comparator.comparing(this::isDoubtful));
        for (EndpointTypes.EndpointInfo info : infos) {
            if (connections.stream().anyMatch(connection -> connection.getInfo().token.equals(info.token)) || !connections.isEmpty() && isDoubtful(info)) {
                continue;
            }
            try {
                EndpointConnection connection = EndpointConnection.open(info, clientName, clientVersion);
                silentSince.remove(info.token);
                if (getDistance(connection) >= 0) {
                    connections.add(connection);
                } else {
                    // A debugger accepts only a few connections, so leave them to others.
                    connection.close();
                    String folders = String.join(", ", connection.getWorkspaceFolders());
                    otherWindows.add(folders.isEmpty() ? "a window without a folder" : folders);
                }
            } catch (IOException e) {
                if (!info.isOutdated) {
                    failures.add(String.format("The debugger of process %d can't be reached: %s", info.pid, e.getMessage()));
                }
            } catch (EndpointException e) {
                if (e.getCode().equals(EndpointException.NO_ANSWER)) {
                    silentSince.put(info.token, System.nanoTime());
                }
                failures.add(String.format("The debugger of process %d refused the connection: %s", info.pid, e.getMessage().replace('\n', ' ')));
            }
        }
        if (connections.isEmpty()) {
            throw otherWindows.isEmpty() ? createNotFoundException(failures) : createOtherFolderException(otherWindows, failures);
        }
        // After a reload of the window, the old debugger can live on for a minute.
        connections.sort(Comparator.comparingInt(this::getDistance)
                .thenComparing(connection -> connection.getInfo().startedAt, Comparator.reverseOrder()));
        return new ArrayList<>(connections);
    }

    private boolean isDoubtful(EndpointTypes.EndpointInfo info) {
        Long since = silentSince.get(info.token);
        return info.isOutdated || since != null && System.nanoTime() - since < RETRY_DELAY_NANOS;
    }

    private int getDistance(EndpointConnection connection) {
        return workingFolder.distanceTo(connection.getWorkspaceFolders());
    }

    /**
     * Reads the files of all debuggers whose process lives. One that was killed leaves its file behind.
     */
    private List<EndpointTypes.EndpointInfo> readFiles(List<String> failures) {
        List<EndpointTypes.EndpointInfo> infos = new ArrayList<>();
        try (DirectoryStream<Path> files = Files.newDirectoryStream(folder, "java-debug-*.json")) {
            for (Path file : files) {
                EndpointTypes.EndpointInfo info = readFile(file, failures);
                Optional<ProcessHandle> process = info == null ? Optional.empty() : ProcessHandle.of(info.pid).filter(ProcessHandle::isAlive);
                if (process.isPresent()) {
                    info.isOutdated = process.get().info().startInstant().map(start -> start.toEpochMilli() > info.startedAt).orElse(false);
                    infos.add(info);
                }
            }
        } catch (NoSuchFileException e) {
            // There was no debugger on this machine yet.
        } catch (IOException e) {
            failures.add("The folder can't be read: " + e);
        }
        return infos;
    }

    private static EndpointTypes.EndpointInfo readFile(Path file, List<String> failures) {
        try {
            String content = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
            EndpointTypes.EndpointInfo info = GSON.fromJson(content, EndpointTypes.EndpointInfo.class);
            if (info != null && info.host != null && info.port > 0 && info.token != null) {
                return info;
            }
            failures.add(file + " is not complete.");
        } catch (NoSuchFileException e) {
            // That debugger has just ended.
        } catch (IOException | JsonParseException e) {
            failures.add(String.format("%s can't be read: %s", file, e));
        }
        return null;
    }

    private ToolException createNotFoundException(List<String> failures) {
        TextBuilder text = new TextBuilder();
        if (failures.isEmpty()) {
            text.add("No Java debugger is running for this project. That is normal until a Java program is opened or debugged in VS Code.");
        } else {
            addList(text.add("No Java debugger can be used:"), failures, SIZE_WITH_LISTS);
        }
        text.add("Ask the user to do this in VS Code, then call the tool again:")
                .add("1. Open the project, and in it a Java file with a main method, or press F5 to start debugging. The debugger only starts then.")
                .add("2. If that does not help, check the setting java.jdt.ls.vmargs. It must contain -Djava.debug.mcp.enabled=true, in addition to what "
                        + "is there. The window has to be reloaded after the change.")
                .add("3. If the setting is right, check that the folder is trusted and Java runs in Standard mode, and that the extension Debugger for Java "
                        + "still has the java-debug jar with MCP support. An update of the extension replaces it. After putting it back, run Java: Clean "
                        + "Java Language Server Workspace.")
                .add(String.format("(Working folder: %s. Debuggers are looked up in %s.)", workingFolder, folder));
        return new ToolException(text.toString());
    }

    private ToolException createOtherFolderException(List<String> otherWindows, List<String> failures) {
        TextBuilder text = new TextBuilder();
        if (failures.isEmpty()) {
            text.add("The Java debugger is running, but not for this project.");
        } else {
            text.add("No Java debugger that can be used has this project open.");
            addList(text.add("These could not be used, and one of them may be the right one:"), failures, SIZE_WITH_FAILURES);
        }
        addList(text.add("Working folder: " + workingFolder).add("Folders that are open in VS Code:"), otherWindows, SIZE_WITH_LISTS);
        text.add("Ask the user to open the working folder in VS Code, and in it a Java file with a main method. If one of the folders above is meant, the user "
                + "has to start you in that folder, or give it to this MCP server with the option --workspace.");
        return new ToolException(text.toString());
    }

    private static void addList(TextBuilder text, List<String> items, int maxSize) {
        text.addList(items.stream().map(item -> Text.oneLine(item, MAX_ITEM_BYTES)).collect(Collectors.toList()), maxSize, "");
    }
}
