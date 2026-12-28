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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.stream.Collectors;

/**
 * The code of a source file at some time, line by line. It tells where a breakpoint belongs after somebody edited the file.
 */
final class SourceText {
    /** Lines that differ are only compared if that takes no more steps than this. */
    private static final long MAX_COMPARISONS = 4_000_000;

    private final List<String> lines;
    private final int hash;
    private final int firstLine;
    /** It does not keep the earlier texts. */
    private final Map<SourceText, Moves> comparisons = new WeakHashMap<>();

    /**
     * Constructor.
     *
     * @param firstLine the number of the first line, 0 or 1
     */
    SourceText(List<String> lines, int firstLine) {
        this.lines = lines.stream().map(String::trim).collect(Collectors.toList());
        this.hash = this.lines.hashCode();
        this.firstLine = firstLine;
    }

    /**
     * Reads a file.
     *
     * @return the text, or null if the file can't be read
     */
    static SourceText read(String file, int firstLine) {
        try {
            // In this charset every byte is a character. So it can't fail, and it is good enough to compare lines.
            return new SourceText(Files.readAllLines(Paths.get(file), StandardCharsets.ISO_8859_1), firstLine);
        } catch (IOException | InvalidPathException | SecurityException e) {
            return null;
        }
    }

    /** Gets the code on a line, or null if there is no such line. */
    String getCode(int line) {
        int index = line - firstLine;
        return index < 0 || index >= lines.size() ? null : lines.get(index);
    }

    boolean isSame(SourceText other) {
        return this == other || hash == other.hash && lines.equals(other.lines);
    }

    /**
     * Finds out where the lines of an earlier text are now.
     */
    Moves getMovesSince(SourceText earlier) {
        return comparisons.computeIfAbsent(earlier, text -> new Moves(text, this));
    }

    /** Where the lines of a text are in a later one. */
    static final class Moves {
        private final int firstLine;
        /** The new index of each line, or -1 if the line was changed, removed, or moved past others. */
        private final int[] indexes;
        /** The new indexes of lines that were moved past others. */
        private final Map<Integer, Integer> movedIndexes = new HashMap<>();

        private Moves(SourceText before, SourceText after) {
            firstLine = before.firstLine;
            indexes = new int[before.lines.size()];
            Arrays.fill(indexes, -1);

            int start = 0;
            int endBefore = before.lines.size();
            int endAfter = after.lines.size();
            while (start < endBefore && start < endAfter && before.lines.get(start).equals(after.lines.get(start))) {
                indexes[start] = start;
                start++;
            }
            while (endBefore > start && endAfter > start && before.lines.get(endBefore - 1).equals(after.lines.get(endAfter - 1))) {
                indexes[--endBefore] = --endAfter;
            }
            if ((long) (endBefore - start) * (endAfter - start) <= MAX_COMPARISONS) {
                compareMiddle(before.lines.subList(start, endBefore), after.lines.subList(start, endAfter), start);
            }

            Map<String, Integer> uniqueBefore = findUniqueLines(before.lines);
            Map<String, Integer> uniqueAfter = findUniqueLines(after.lines);
            uniqueBefore.forEach((code, index) -> {
                if (index >= 0 && indexes[index] < 0 && uniqueAfter.getOrDefault(code, -1) >= 0) {
                    movedIndexes.put(index, uniqueAfter.get(code));
                }
            });
        }

        /** Finds the index of each line, or -1 if there is another one like it. */
        private static Map<String, Integer> findUniqueLines(List<String> lines) {
            Map<String, Integer> result = new HashMap<>();
            for (int i = 0; i < lines.size(); i++) {
                result.merge(lines.get(i), i, (first, second) -> -1);
            }
            return result;
        }

        /** Finds the longest list of lines that are in both parts in the same order. */
        private void compareMiddle(List<String> before, List<String> after, int start) {
            int[][] lengths = new int[before.size() + 1][after.size() + 1];
            for (int i = before.size() - 1; i >= 0; i--) {
                for (int j = after.size() - 1; j >= 0; j--) {
                    lengths[i][j] = before.get(i).equals(after.get(j)) ? lengths[i + 1][j + 1] + 1 : Math.max(lengths[i + 1][j], lengths[i][j + 1]);
                }
            }
            int i = 0;
            int j = 0;
            while (i < before.size() && j < after.size()) {
                if (before.get(i).equals(after.get(j))) {
                    indexes[start + i++] = start + j++;
                } else if (lengths[i + 1][j] >= lengths[i][j + 1]) {
                    i++;
                } else {
                    j++;
                }
            }
        }

        /**
         * Finds a line in the later text.
         *
         * @return the line, or -1 if it was changed or removed
         */
        int find(int line) {
            int newLine = findInOrder(line);
            Integer movedIndex = movedIndexes.get(line - firstLine);
            return newLine >= 0 || movedIndex == null ? newLine : movedIndex + firstLine;
        }

        private int findInOrder(int line) {
            int index = line - firstLine;
            return index < 0 || index >= indexes.length || indexes[index] < 0 ? -1 : indexes[index] + firstLine;
        }

        /**
         * Finds a line in the later text, or if it was changed or removed, the place where it was.
         */
        int findPlace(int line) {
            int newLine = find(line);
            if (newLine >= 0) {
                return newLine;
            }
            for (int distance = 1; distance <= indexes.length; distance++) {
                int above = findInOrder(line - distance);
                if (above >= 0) {
                    return above + distance;
                }
                int below = findInOrder(line + distance);
                if (below >= 0) {
                    return Math.max(below - distance, firstLine);
                }
            }
            return line;
        }
    }
}
