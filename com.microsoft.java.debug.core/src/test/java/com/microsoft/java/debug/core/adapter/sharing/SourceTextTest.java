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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.Test;

public class SourceTextTest {
    @Test
    public void linesMoveWithInsertedAndRemovedOnes() {
        SourceText.Moves moves = text("new", "a", "b", "d", "e").getMovesSince(text("a", "b", "c", "d", "e"));

        assertEquals(2, moves.find(1));
        assertEquals(3, moves.find(2));
        assertEquals("The line was removed", -1, moves.find(3));
        assertEquals(4, moves.find(4));
        assertEquals(5, moves.find(5));
        assertEquals("There is no such line", -1, moves.find(6));
    }

    @Test
    public void placeOfRemovedLineIsBelowTheOneAbove() {
        SourceText.Moves moves = text("new", "a", "b", "changed", "d").getMovesSince(text("a", "b", "c", "d"));

        assertEquals(-1, moves.find(3));
        assertEquals(4, moves.findPlace(3));
        assertEquals(5, moves.findPlace(4));
    }

    @Test
    public void placeIsInTheFileEvenIfNothingIsLeft() {
        assertEquals(1, text("x", "b").getMovesSince(text("a", "b")).findPlace(1));
        assertEquals(1, text("b").getMovesSince(text("a", "b")).findPlace(1));
        assertEquals(3, text("x").getMovesSince(text("a", "b", "c")).findPlace(3));
    }

    @Test
    public void linesThatWereSwappedAreFoundIfThereAreNoOthersLikeThem() {
        SourceText.Moves moves = text("a", "c", "b", "d").getMovesSince(text("a", "b", "c", "d"));
        assertEquals(3, moves.find(2));
        assertEquals(2, moves.find(3));

        moves = text("a", "b", "c", "}", "d", "}").getMovesSince(text("a", "}", "b", "c", "}", "d"));
        assertEquals("It could be either one", -1, moves.find(2));
        assertEquals(4, moves.find(5));
    }

    @Test
    public void indentationMakesNoDifference() {
        SourceText before = text("if (a) {", "b();", "}");
        SourceText after = text("  if (a) {", "\tb();", "  }");

        assertTrue(before.isSame(after));
        assertFalse(before.isSame(text("if (a) {", "c();", "}")));
        assertEquals("b();", after.getCode(2));
    }

    @Test
    public void linesAreCountedFromTheFirstNumber() {
        SourceText before = new SourceText(Arrays.asList("a", "b"), 0);
        SourceText after = new SourceText(Arrays.asList("new", "a", "b"), 0);

        assertEquals("a", before.getCode(0));
        assertNull(before.getCode(2));
        assertNull(before.getCode(-1));
        assertEquals(1, after.getMovesSince(before).find(0));
    }

    @Test
    public void textThatHasNothingInCommonIsNotComparedLineByLine() {
        List<String> before = new ArrayList<>(Collections.nCopies(10_000, "a"));
        List<String> after = new ArrayList<>(Collections.nCopies(10_000, "b"));
        before.set(0, "first");
        after.set(0, "first");
        before.set(5000, "unique");
        after.set(7000, "unique");
        SourceText.Moves moves = new SourceText(after, 1).getMovesSince(new SourceText(before, 1));

        assertEquals(1, moves.find(1));
        assertEquals(7001, moves.find(5001));
        assertEquals(-1, moves.find(5000));
        assertEquals(5000, moves.findPlace(5000));
    }

    @Test
    public void fileThatCannotBeReadHasNoText() {
        assertNull(SourceText.read("/there/is/no/such/File.java", 1));
        assertNull(SourceText.read("jdt://contents/java.base/java.lang/String.class?x=\0", 1));
    }

    private static SourceText text(String... lines) {
        return new SourceText(Arrays.asList(lines), 1);
    }
}
