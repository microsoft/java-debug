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

import java.util.List;
import java.util.stream.Collectors;

/**
 * Builds a text line by line and knows how much room is left in it, see {@link Text#MAX_BYTES}.
 */
final class TextBuilder {
    private final StringBuilder text = new StringBuilder();
    private int size;

    /**
     * Adds a line, or several if the text has line breaks.
     */
    TextBuilder add(String line) {
        text.append(line).append('\n');
        size += Text.countBytes(line) + 1;
        return this;
    }

    /**
     * Adds lines of a list as long as the whole text stays within the given size.
     *
     * @param maxSize the size in bytes
     * @return the number of lines that were added
     */
    int addWhileRoom(List<String> lines, int maxSize) {
        int count = 0;
        while (count < lines.size() && size + Text.countBytes(lines.get(count)) < maxSize) {
            add(lines.get(count));
            count++;
        }
        return count;
    }

    /**
     * Adds a list with a line for each item. If there is no room for all of them, the last line says how many are missing.
     *
     * @param maxSize the size in bytes that the whole text may have without that last line
     * @param hint    where to find the missing ones, or an empty string
     */
    TextBuilder addList(List<String> items, int maxSize, String hint) {
        int count = addWhileRoom(items.stream().map(item -> "- " + item).collect(Collectors.toList()), maxSize);
        return count == items.size() ? this : add(String.format("- and %d more%s", items.size() - count, hint));
    }

    int getSize() {
        return size;
    }

    @Override
    public String toString() {
        return text.toString().stripTrailing();
    }
}
