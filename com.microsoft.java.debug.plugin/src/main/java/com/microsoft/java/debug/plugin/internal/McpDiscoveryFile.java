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

package com.microsoft.java.debug.plugin.internal;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryFlag;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.commons.lang3.StringUtils;

/**
 * The file that tells MCP servers how to reach the {@link McpEndpoint} of this process:
 * {@code <directory>/java-debug-<pid>-<start time>.json}. It contains the token, so only the user may read it.
 */
final class McpDiscoveryFile {
    private static final Pattern FILE_NAME = Pattern.compile("java-debug-(\\d{1,18})-(\\d{1,18})\\.json(\\.tmp)?");
    /** Hardly any language server runs that long. */
    private static final long MAX_AGE_MS = TimeUnit.DAYS.toMillis(30);
    private static final boolean IS_POSIX = FileSystems.getDefault().supportedFileAttributeViews().contains("posix");

    private final Path directory;
    private final Path file;

    McpDiscoveryFile(Path directory, long startTime) {
        this.directory = directory;
        this.file = directory.resolve("java-debug-" + ProcessHandle.current().pid() + "-" + startTime + ".json");
    }

    /**
     * Gets the directory where MCP servers look for these files.
     */
    static Path getDefaultDirectory() {
        String directory = StringUtils.defaultIfBlank(System.getProperty("java.debug.mcp.dir"), System.getenv("JAVA_DEBUG_MCP_DIR"));
        return StringUtils.isBlank(directory) ? Path.of(System.getProperty("user.home"), ".java-debug-mcp") : Path.of(directory);
    }

    /**
     * Writes the file. Nobody sees it before it is complete.
     */
    void write(String content) throws IOException {
        createDirectory();
        deleteStaleFiles();
        Path temporaryFile = directory.resolve(file.getFileName() + ".tmp");
        Files.deleteIfExists(temporaryFile);
        if (IS_POSIX) {
            Files.createFile(temporaryFile, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        } else {
            Files.createFile(temporaryFile);
            allowUserOnly(temporaryFile, Set.of());
        }
        Files.writeString(temporaryFile, content);
        Files.move(temporaryFile, file, StandardCopyOption.ATOMIC_MOVE);
    }

    void delete() {
        deleteQuietly(file);
    }

    /**
     * Creates the directory. One that exists keeps its permissions, because the user may have chosen a directory that has another purpose too.
     */
    private void createDirectory() throws IOException {
        if (Files.isDirectory(directory)) {
            return;
        }
        if (IS_POSIX) {
            Files.createDirectories(directory, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        } else {
            Files.createDirectories(directory);
            allowUserOnly(directory, EnumSet.of(AclEntryFlag.FILE_INHERIT, AclEntryFlag.DIRECTORY_INHERIT));
        }
    }

    /**
     * Replaces the access control list, including what was inherited from the parent directory.
     */
    private static void allowUserOnly(Path path, Set<AclEntryFlag> flags) throws IOException {
        AclFileAttributeView view = Files.getFileAttributeView(path, AclFileAttributeView.class);
        AclEntry entry = AclEntry.newBuilder()
                .setType(AclEntryType.ALLOW)
                .setPrincipal(findUser(view))
                .setPermissions(EnumSet.allOf(AclEntryPermission.class))
                .setFlags(flags)
                .build();
        view.setAcl(List.of(entry));
    }

    /**
     * Gets the user of this process. If it runs as administrator, what it creates belongs to the group of the administrators instead.
     */
    private static UserPrincipal findUser(AclFileAttributeView view) throws IOException {
        String user = ProcessHandle.current().info().user().orElse(null);
        if (user != null) {
            try {
                return FileSystems.getDefault().getUserPrincipalLookupService().lookupPrincipalByName(user);
            } catch (IOException e) {
                // The computer that knows the accounts can't be reached.
            }
        }
        return view.getOwner();
    }

    /**
     * Deletes what processes left behind that were killed. If other computers have the same home directory, their processes can't be seen here,
     * so only the age tells that a file is not needed any more.
     */
    private void deleteStaleFiles() throws IOException {
        long latestStartTime = System.currentTimeMillis() - MAX_AGE_MS;
        try (DirectoryStream<Path> files = Files.newDirectoryStream(directory)) {
            for (Path candidate : files) {
                Matcher matcher = FILE_NAME.matcher(candidate.getFileName().toString());
                if (matcher.matches() && Long.parseLong(matcher.group(2)) < latestStartTime
                        && ProcessHandle.of(Long.parseLong(matcher.group(1))).isEmpty()) {
                    deleteQuietly(candidate);
                }
            }
        }
    }

    private static void deleteQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException e) {
            // A reader has it open. Readers check whether the process lives, so it does no harm.
        }
    }
}
