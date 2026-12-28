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

import java.util.ArrayList;
import java.util.List;

/**
 * Shows what a program printed. Each line of it is marked, so that nobody takes it for a message of this server.
 */
final class OutputReport {
    private OutputReport() {
    }

    /**
     * Adds output to a text.
     *
     * @param cursor  where to start, or null for the end of the output
     * @param maxSize the size that the text may have then
     * @return where to go on reading
     */
    static long add(TextBuilder text, Session session, Long cursor, int maxChars, int maxSize) throws EndpointException, InterruptedException {
        int maxBytes = maxSize - text.getSize();
        int count = Math.min(maxChars, maxBytes);
        EndpointTypes.Output output = load(session, cursor, count);
        String content = format(output);
        while (Text.countBytes(content) > maxBytes) {
            // Some characters take more than one byte.
            count = (int) ((long) count * maxBytes / Text.countBytes(content));
            output = load(session, cursor, count);
            content = format(output);
        }

        if (!output.captured) {
            text.add("What the program prints can't be read here, because it runs in a terminal, or the debugger was only attached to it. There are only "
                    + "messages of the debugger.");
        } else if (content.isEmpty()) {
            text.add(cursor == null ? "Nothing was printed." : "Nothing was printed since then.");
        }
        if (output.lostChars > 0) {
            text.add(String.format("%d characters after the cursor are lost, because only the latest output is kept.", output.lostChars));
        }
        if (cursor == null && output.from > 0) {
            text.add(String.format("This is the end of the output. %d characters came before it: get_output with cursor=0 starts at the beginning.",
                    output.from));
        }
        if (!content.isEmpty()) {
            text.add(content);
        }
        return output.cursor;
    }

    private static EndpointTypes.Output load(Session session, Long cursor, int maxChars) throws EndpointException, InterruptedException {
        return session.request(EndpointTypes.Output.class, "output", "cursor", cursor, "maxChars", maxChars);
    }

    private static String format(EndpointTypes.Output output) {
        List<String> parts = new ArrayList<>();
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < output.chunks.length; i++) {
            String category = output.chunks[i].category;
            text.append(output.chunks[i].text);
            // A chunk can end in the middle of a line.
            if (i + 1 == output.chunks.length || !category.equals(output.chunks[i + 1].category)) {
                String mark = "stdout".equals(category) ? "out| " : "stderr".equals(category) ? "err| " : "log| ";
                // What is too long is not cut here, because less of it can be loaded.
                parts.add(mark + Text.clean(text.toString(), Integer.MAX_VALUE).stripTrailing().replace("\n", '\n' + mark));
                text.setLength(0);
            }
        }
        return String.join("\n", parts);
    }
}
