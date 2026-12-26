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
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.junit.Test;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.microsoft.java.debug.core.protocol.Types;

/**
 * What the lists of VS Code mean. The lists are those that VS Code really sends, including the ones that one would not expect.
 *
 * <p>The file has 30 lines with different code. In the lists, a breakpoint is a line number, and for example "12 x" has the condition "x".</p>
 */
public class SharedBreakpointsTest {
    private final SharedBreakpoints breakpoints = new SharedBreakpoints();
    private final SharedBreakpoints.SourceBreakpoints source =
            breakpoints.getOrCreateSource("foo", PrimaryClient.json("name", "Foo.java", "path", "/Foo.java"));
    private final Guest guest = new Guest(null, "Claude Code");
    private final List<String> file = IntStream.rangeClosed(1, 30).mapToObj(line -> "code " + line).collect(Collectors.toList());
    /** What the debug adapter has: the breakpoints by the lines that it was asked for. */
    private final Map<Integer, Types.Breakpoint> installed = new TreeMap<>();
    /** Where the debug adapter puts breakpoints instead. */
    private final Map<Integer, Integer> linesWithoutCode = new HashMap<>();
    private int lastId;
    private SharedBreakpoints.Change change;
    private Types.Breakpoint[] answer;

    // ------------------------------------------------------------------------------------------------------- the user's lists

    @Test
    public void listFromBeforeTheClientKnewKeepsBreakpointOfGuest() {
        long before = breakpoints.getLastRevision();
        guestSets(12, "x");
        userSends(before, "5");
        assertBreakpoints("5 user", "12 mcp x");
        assertEquals("The client gets what it asked for", 1, answer.length);

        userSends("5", "12");
        assertBreakpoints("5 user", "12 mcp x");
        assertTrue(change.getDropped().isEmpty());
    }

    @Test
    public void userRemovesBreakpointOfGuest() {
        SharedBreakpoints.Entry entry = guestSets(12, "x");
        userSends("5", "12");
        userSends("5");

        assertBreakpoints("5 user");
        assertEquals(Collections.singletonList(entry), change.getDropped());
        assertEquals("The client still has it if it is only disabled", Collections.singletonList(entry), change.getRetracted());
    }

    @Test
    public void settingsOfTheUserMakeItTheUsers() {
        guestSets(12, "x");
        userSends("12");
        assertBreakpoints("12 mcp x");
        userSends("12 y");

        assertBreakpoints("12 user y");
        assertEquals(1, change.getDropped().size());
        assertTrue("The client must keep it", change.getRetracted().isEmpty());
    }

    @Test
    public void userEnablesOwnBreakpointWhereGuestHasOne() {
        userSends("12");
        userSends();
        guestSets(12, "x");
        userSends("12");

        assertBreakpoints("12 user");
        assertEquals(1, change.getDropped().size());
    }

    @Test
    public void unchangedListLeavesBreakpointOfGuest() {
        userSends("5");
        userSends();
        guestSets(12, "x");
        userSends("12");

        assertBreakpoints("12 mcp x");
    }

    @Test
    public void clientThatHidesBreakpointOfGuestCanHaveOnlyADisabledOne() {
        guestSets(12, "x");
        userSends("20");

        assertBreakpoints("20 user");
        assertEquals(1, change.getRetracted().size());
    }

    @Test
    public void breakpointIsRestoredThatTheClientIsAboutToRemove() {
        SharedBreakpoints.Entry entry = guestSets(12, "x");
        long known = breakpoints.getLastRevision();
        userSends("12");
        // The user disables it, and enables it again before the client is told to remove it.
        userSends("5");
        breakpoints.retract(entry);
        userSends(known, "5", "12");

        assertBreakpoints("5 user", "12 user");
        assertEquals(Collections.singletonList(answer[1]), change.getRestored());

        userSends("5", "12", "20");
        assertTrue("The client has heard it", change.getRestored().isEmpty());
    }

    @Test
    public void breakpointWithSettingsIsNotTheOneThatTheClientIsAboutToRemove() {
        SharedBreakpoints.Entry entry = guestSets(12, "x");
        long known = breakpoints.getLastRevision();
        userSends("12");
        userSends("5");
        breakpoints.retract(entry);
        userSends(known, "5", "12 y");

        assertBreakpoints("5 user", "12 user y");
        assertTrue(change.getRestored().isEmpty());
    }

    // ------------------------------------------------------------------------------------------------- after the file was changed

    @Test
    public void breakpointsMoveWithTheirCode() {
        guestSets(12, "x");
        userSends("12", "20");
        insert(3, 2);
        fileChanged("14", "22");

        assertBreakpoints("14 mcp x", "22 user");
        assertTrue(change.getMoved().isEmpty());
    }

    @Test
    public void breakpointOfGuestIsMovedIfNoEditorHasTheFile() {
        guestSets(12, "x");
        userSends("12", "20");
        insert(3, 2);
        fileChanged("12", "20");

        assertBreakpoints("14 mcp x", "20 user");
        assertEquals("The client has to hear where it is", 1, change.getMoved().size());
    }

    @Test
    public void breakpointsThatTheClientDoesNotHaveMoveToo() {
        long before = breakpoints.getLastRevision();
        guestSets(12, "x");
        insert(3, 2);
        userSends(before, "5");

        assertBreakpoints("5 user", "14 mcp x");
        assertEquals("The client was told another line", 1, change.getMoved().size());
    }

    @Test
    public void nobodyRemovesBreakpointsByChangingTheFile() {
        guestSets(12, "x");
        userSends("12", "13");
        remove(12, 1);
        fileChanged("12");

        assertBreakpoints("12 user");
        assertEquals("There can only be one on a line, and the user's wins", 1, change.getDropped().size());

        guestSets(20, "x");
        userSends("12", "20");
        insert(3, 1);
        fileChanged("13");
        assertBreakpoints("13 user", "21 mcp x");
    }

    @Test
    public void ofTwoGuestsOnOneLineTheOneStaysWhoseCodeIsThere() {
        guestSets(12, "x");
        guestSets(13, "y");
        userSends("12", "13");
        remove(12, 1);
        fileChanged("12", "12");

        assertBreakpoints("12 mcp y");
    }

    @Test
    public void breakpointOfGuestIsRemovedIfTheAdapterPutsItWhereTheUserHasOne() {
        guestSets(12, "x");
        userSends("12", "13");
        file.set(11, "");
        linesWithoutCode.put(12, 13);
        fileChanged("12", "13");

        assertBreakpoints("13 user");
        assertEquals("The client has to remove it", 1, change.getRetracted().size());
        assertEquals("The debug adapter has to remove it as well", 1, change.getLeftovers().size());
    }

    @Test
    public void breakpointThatMovesToTheFormerLineOfAnotherOneIsNotTakenForIt() {
        guestSets(13, "x");
        guestSets(14, "y");
        userSends("13", "14", "17", "18");
        // The code of both breakpoints of the guest is gone, and the client has only one of them left.
        remove(13, 2);
        insert(16, 1);
        fileChanged("13", "15", "17");

        assertBreakpoints("12 mcp y", "13 mcp x", "15 user", "17 user");
    }

    @Test
    public void swappedLinesTakeTheirBreakpointsAlong() {
        guestSets(12, "x");
        userSends("12", "13");
        Collections.swap(file, 11, 12);
        fileChanged("12", "13");

        assertBreakpoints("12 user", "13 mcp x");
    }

    /** If several parts of an open file change at once, VS Code moves all breakpoints between them to the end. */
    @Test
    public void orderTellsWhichOneTheEditorHasMovedTooFar() {
        guestSets(12, "x");
        insert(3, 2);
        insert(24, 1);
        // The client sorts its list by the lines that it was told: 12 for the one that is on line 25 now, and 20 for the new one.
        userSends("25", "20");

        assertBreakpoints("14 mcp x", "20 user");
        assertEquals("The client has it in the wrong place", 1, change.getMoved().size());

        fileChanged("20", "14");
        assertBreakpoints("14 mcp x", "20 user");
    }

    @Test
    public void listThatDidNotChangeIsInTheSameOrder() {
        userSends("5", "16");
        guestSets(18, "x");
        insert(10, 2);
        insert(26, 1);
        // The editor has moved the user's too far. Then the user adds one, and the client sorts them by the lines that it was told: 16 and 18.
        userSends("5", "12", "27", "20");
        assertBreakpoints("5 user", "12 user", "20 mcp x", "27 user");

        // Now the client was told that they are on the lines 27 and 20, but it has not sorted them again.
        insert(29, 1);
        fileChanged("5", "12", "27", "20");
        assertBreakpoints("5 user", "12 user", "20 mcp x", "27 user");
    }

    @Test
    public void orderTellsWhichOneTheEditorHasMovedLate() {
        // Somebody changes the file, and the user sets a breakpoint on the code of line 20 before the editor shows that.
        insert(3, 1);
        userSends("20");
        guestSets(21, null);
        // Now the editor moves both.
        fileChanged("21", "22");

        assertBreakpoints("21 user");
        assertEquals(1, change.getDropped().size());
    }

    @Test
    public void breakpointCanBeBackWhereTheClientWasToldThatItIs() {
        userSends("9");
        insert(3, 2);
        guestSets(12, "x");
        remove(11, 1);
        // The answer came late, and so the client has put the user's back on line 9. The code of both is on line 11.
        fileChanged("9", "11");

        assertBreakpoints("9 user", "11 mcp x");
    }

    @Test
    public void breakpointThatWasSetAfterTheChangeIsWhereTheClientWasTold() {
        userSends("9");
        insert(3, 3);
        guestSets(12, "x");
        // The editor has moved the user's too far, and the user adds one below that of the guest.
        userSends("12", "13", "26");

        assertBreakpoints("12 mcp x", "13 user", "26 user");
        assertTrue(change.getDropped().isEmpty());
    }

    @Test
    public void clientDoesNotShowBreakpointOfGuestWhereItHasOneOfTheUser() {
        userSends("13");
        remove(3, 2);
        guestSets(11, null);
        userSends("11", "16");

        assertBreakpoints("11 user", "16 user");
        assertEquals("There can only be one on a line, and the user's wins", 1, change.getDropped().size());
    }

    @Test
    public void breakpointThatWasSetInAnUnsavedFileIsWhereTheClientWasTold() {
        userSends("8");
        // The user has inserted two lines above, so the guest's is not at its code in the editor, but the user's is.
        guestSets(9, "x");
        insert(3, 2);
        fileChanged("9", "10");

        assertBreakpoints("10 user", "11 mcp x");
        assertEquals("The client has it in the wrong place", 1, change.getMoved().size());
    }

    @Test
    public void breakpointsStayInTheirOrderBetweenTwoLists() {
        guestSets(19, "x");
        fileChanged("12", "19", "20", "24");
        // The file had its new text when that list came, but the editor did not show it yet.
        fileChanged("11", "18", "19", "23");

        assertBreakpoints("11 user", "19 user", "23 user");
    }

    // ------------------------------------------------------------------------------------------------- unsaved changes in the editor

    @Test
    public void whatHappenedInAnUnsavedFileTurnsOutWhenItIsSaved() {
        guestSets(13, "x");
        // The user inserts two lines above and sets one on line 12. It looks as if the guest's had moved there.
        userSends("12", "15");
        insert(3, 2);
        fileChanged("12", "15");

        assertBreakpoints("12 user", "15 mcp x");
    }

    @Test
    public void doubtfulBreakpointIsNotRemovedBeforeTheFileIsSaved() {
        guestSets(13, "x");
        userSends("12", "15");
        // In the program, the guest's is still on line 13, where the user wants one now.
        userSends("12", "13", "15");
        assertBreakpoints("12 user", "13 user", "15 user");
        assertTrue("Nobody knows yet which one it is", change.getRetracted().isEmpty());

        insert(3, 2);
        fileChanged("12", "13", "15");
        assertBreakpoints("12 user", "13 user");
        assertEquals("Now it is clear", 1, change.getRetracted().size());
    }

    @Test
    public void breakpointThatIsTakenForAnotherOneIsNotRemoved() {
        userSends("11");
        int lost = guestSets(9, "x").getClientId();
        guestSets(13, "y");
        fileChanged("9", "11", "13");
        // The user inserts two lines above and removes the own one. It looks as if the first one of the guest was gone.
        userSends("11", "15");
        assertEquals(Collections.emptyList(), change.takeRemovedBeforeAnswer(answer));
        assertTrue("By this id, the client must not find one of the list", Arrays.stream(answer).noneMatch(breakpoint -> breakpoint.id == lost));

        insert(3, 2);
        fileChanged("11", "15");
        assertBreakpoints("15 mcp y");
    }

    // ------------------------------------------------------------------------------------------------------- what the client is told

    @Test
    public void everyBreakpointInTheAnswerHasItsOwnId() {
        guestSets(12, "x");
        guestSets(13, "y");
        guestSets(14, "z");
        userSends("12", "13", "14");
        remove(12, 2);
        fileChanged("12", "12", "12");

        assertBreakpoints("12 mcp z");
        assertEquals(3, Arrays.stream(answer).map(breakpoint -> breakpoint.id).distinct().count());
        assertEquals("Two of them are only there to be removed", 2, Arrays.stream(answer).filter(breakpoint -> breakpoint.id < 0).count());
    }

    @Test
    public void idThatTheAnswerGivesToAnotherOneIsRemovedBefore() {
        SharedBreakpoints.Entry entry = guestSets(12, "x");
        userSends("12");
        int id = entry.getClientId();
        // The user disables it and sets one where the debug adapter puts it on the same line.
        lastId = id - 1;
        userSends("20");

        assertEquals("The answer uses the id again", id, answer[0].id);
        assertEquals(Collections.singletonList(id), change.takeRemovedBeforeAnswer(answer));
        assertEquals("Once is enough", SharedBreakpoints.NO_ID, entry.getClientId());
    }

    @Test
    public void linesAreLeftToTheClientOnceAfterAChange() {
        SharedBreakpoints.Entry entry = guestSets(12, "x");
        userSends("12", "20");
        assertTrue(source.takeMoved(text()).isEmpty());
        insert(3, 2);

        assertEquals(new TreeMap<>(Map.of(entry.getClientId(), entry.toString(), answer[1].id, "")), new TreeMap<>(source.takeMoved(text())));
        assertTrue(source.takeMoved(text()).isEmpty());
    }

    @Test
    public void textIsKeptOnceForAsLongAsItIsTheSame() {
        SourceText text = source.keepText(new SourceText(file, 1));
        assertSame(text, source.keepText(new SourceText(new ArrayList<>(file), 1)));
        assertNull(source.keepText(null));
        assertSame(text, source.keepText(new SourceText(file, 1)));
        file.add("new");
        assertNotSame(text, source.keepText(new SourceText(file, 1)));
    }

    @Test
    public void allBreakpointsOfGuestsAreTakenBackAtTheEnd() {
        SharedBreakpoints.Entry entry = guestSets(12, "x");
        userSends("12", "20");

        assertEquals(Collections.singletonList(entry.getId()), breakpoints.retractAll());
        assertEquals(Collections.emptyList(), breakpoints.retractAll());
    }

    // --------------------------------------------------------------------------------------------------------------------- helpers

    private void insert(int line, int count) {
        for (int i = 0; i < count; i++) {
            file.add(line - 1, "new " + file.size());
        }
    }

    private void remove(int line, int count) {
        file.subList(line - 1, line - 1 + count).clear();
    }

    private SourceText text() {
        return new SourceText(new ArrayList<>(file), 1);
    }

    private SharedBreakpoints.Entry guestSets(int line, String condition) {
        SharedBreakpoints.Entry entry = new SharedBreakpoints.Entry(source, new SharedBreakpoints.Owner(guest, null));
        entry.set(line, new SharedBreakpoints.Settings(condition, null, null), install(line), text());
        source.add(entry);
        breakpoints.announce(entry);
        return entry;
    }

    /** The user has added, removed or changed a breakpoint. */
    private void userSends(String... list) {
        userSends(breakpoints.getLastRevision(), list);
    }

    private void userSends(long knownRevision, String... list) {
        send(false, knownRevision, list);
    }

    /** The file was changed, and the client sends where the breakpoints are now. */
    private void fileChanged(String... list) {
        send(true, breakpoints.getLastRevision(), list);
    }

    private void send(boolean isFileChanged, long knownRevision, String... list) {
        List<JsonObject> clientList = new ArrayList<>();
        for (String breakpoint : list) {
            String[] parts = breakpoint.split(" ");
            clientList.add(new SharedBreakpoints.Settings(parts.length > 1 ? parts[1] : null, null, null).toBreakpoint(Integer.parseInt(parts[0])));
        }
        change = source.planPrimaryList(clientList, knownRevision, isFileChanged, text());
        answer = change.commit(install(isFileChanged), breakpoints.getLastRevision());
        installed.values().removeIf(breakpoint -> change.getLeftovers().contains(breakpoint.id));
        for (int i = 0; i < answer.length; i++) {
            assertTrue("Breakpoint " + i + " has no answer", answer[i] != null);
        }
    }

    /** Does what the debug adapter does with a list: it keeps those that it has, unless the file was changed. */
    private Types.Breakpoint[] install(boolean isFileChanged) {
        Map<Integer, Types.Breakpoint> before = isFileChanged ? Collections.emptyMap() : new TreeMap<>(installed);
        installed.clear();
        List<Types.Breakpoint> results = new ArrayList<>();
        for (JsonElement breakpoint : change.getBreakpoints()) {
            int line = breakpoint.getAsJsonObject().get("line").getAsInt();
            assertTrue("Two breakpoints on line " + line, !installed.containsKey(line));
            if (before.containsKey(line)) {
                installed.put(line, before.get(line));
            } else {
                install(line);
            }
            results.add(installed.get(line));
        }
        return results.toArray(new Types.Breakpoint[0]);
    }

    private Types.Breakpoint install(int line) {
        installed.put(line, new Types.Breakpoint(++lastId, true, linesWithoutCode.getOrDefault(line, line), ""));
        return installed.get(line);
    }

    private void assertBreakpoints(String... expected) {
        Map<Integer, String> actual = new TreeMap<>();
        source.getUserBreakpoints().forEach(breakpoint -> actual.put(breakpoint.result.line, describe("user", breakpoint.settings)));
        breakpoints.getEntries().forEach(entry -> actual.put(entry.getLine(), describe("mcp", entry.getSettings())));
        assertEquals(Arrays.asList(expected), actual.entrySet().stream().map(item -> item.getKey() + " " + item.getValue()).collect(Collectors.toList()));
        assertEquals("The debug adapter has others", new ArrayList<>(actual.keySet()),
                installed.values().stream().map(breakpoint -> breakpoint.line).sorted().collect(Collectors.toList()));
    }

    private static String describe(String owner, SharedBreakpoints.Settings settings) {
        return settings.condition == null ? owner : owner + " " + settings.condition;
    }
}
