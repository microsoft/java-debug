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

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * Keeps the most recent output of a session, so that a guest can read what was printed before it asked.
 *
 * <p>A position is the number of characters that were printed before it.</p>
 */
final class OutputBuffer {
    private static final int MAX_CHUNK_LENGTH = 8 * 1024;

    private final int capacity;
    private final Deque<Chunk> chunks = new ArrayDeque<>();
    private long start;
    private long end;

    OutputBuffer(int capacity) {
        this.capacity = capacity;
    }

    synchronized void append(String category, String text) {
        if (text == null || text.isEmpty()) {
            return;
        }

        Chunk last = chunks.peekLast();
        if (last != null && last.category.equals(category) && last.text.length() + text.length() <= MAX_CHUNK_LENGTH) {
            last.text.append(text);
        } else {
            chunks.add(new Chunk(category, text));
        }
        end += text.length();

        while (end - start > capacity) {
            Chunk first = chunks.peekFirst();
            long excess = end - start - capacity;
            if (first.text.length() <= excess) {
                chunks.removeFirst();
                start += first.text.length();
            } else {
                first.text.delete(0, (int) excess);
                start += excess;
            }
        }
    }

    /**
     * Reads at most the given number of characters.
     *
     * @param position where to start, or null for the end of the output
     */
    synchronized Slice read(Long position, int maxChars) {
        Slice slice = new Slice();
        if (position == null) {
            slice.from = Math.max(start, end - maxChars);
        } else {
            slice.from = Math.min(Math.max(start, position), end);
            slice.lostChars = Math.max(0, start - position);
        }

        long offset = start;
        long remaining = Math.min(maxChars, end - slice.from);
        slice.cursor = slice.from + remaining;
        for (Chunk chunk : chunks) {
            if (remaining <= 0) {
                break;
            }
            int skip = (int) Math.max(0, Math.min(chunk.text.length(), slice.from - offset));
            offset += chunk.text.length();
            int length = (int) Math.min(remaining, chunk.text.length() - skip);
            if (length > 0) {
                slice.chunks.add(new SharedTypes.OutputChunk(chunk.category, chunk.text.substring(skip, skip + length)));
                remaining -= length;
            }
        }
        return slice;
    }

    static final class Slice {
        /** Where to go on reading. */
        long cursor;
        /** The position of the first character that was read. */
        long from;
        long lostChars;
        boolean captured;
        final List<SharedTypes.OutputChunk> chunks = new ArrayList<>();
    }

    private static final class Chunk {
        private final String category;
        private final StringBuilder text;

        private Chunk(String category, String text) {
            this.category = category;
            this.text = new StringBuilder(text);
        }
    }
}
