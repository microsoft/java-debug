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
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * The folder that the client works in. It decides which of the running debuggers is meant, and relative paths start there.
 */
final class WorkingFolder {
    private final Path path;
    /** The same folder without links, for comparisons. */
    private final Path canonicalPath;

    WorkingFolder(Path path) {
        this.path = path.toAbsolutePath().normalize();
        this.canonicalPath = canonicalize(path);
    }

    private static Path canonicalize(Path folder) {
        try {
            return folder.toRealPath();
        } catch (IOException e) {
            // There is no such folder, but messages can still name it.
            return folder.toAbsolutePath().normalize();
        }
    }

    /**
     * Gets the full path of a file. A URI stays as it is.
     */
    String resolve(String file) throws ToolException {
        if (isUri(file)) {
            return file;
        }
        try {
            return path.resolve(file).normalize().toString();
        } catch (InvalidPathException e) {
            throw new ToolException(String.format("%s is not a valid path. Pass the path of a file, either complete or relative to %s.",
                    Text.quote(file), path));
        }
    }

    /**
     * Tells how far away the nearest of some folders is. Only folders count that contain this folder or lie in it.
     *
     * @return 0 for the same folder, otherwise the number of levels in between, or -1 if none counts
     */
    int distanceTo(String... folders) {
        int nearest = -1;
        for (String folder : folders) {
            Path other = canonicalize(Paths.get(folder));
            // Paths of Windows are compared without case.
            if (canonicalPath.startsWith(other) || other.startsWith(canonicalPath)) {
                int distance = Math.abs(canonicalPath.getNameCount() - other.getNameCount());
                nearest = nearest < 0 ? distance : Math.min(nearest, distance);
            }
        }
        return nearest;
    }

    /**
     * Whether it is something like "jdt://contents/...", which only an editor can open. One letter before the colon would be a drive.
     */
    static boolean isUri(String file) {
        return file.matches("(?s)[a-zA-Z][a-zA-Z0-9+.-]+:.*");
    }

    @Override
    public String toString() {
        return path.toString();
    }
}
