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

import java.util.ArrayList;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import com.microsoft.java.debug.core.adapter.sharing.SharedBreakpoints.Entry;
import com.microsoft.java.debug.core.adapter.sharing.SharedBreakpoints.Settings;

/**
 * The breakpoints that the primary client has in one source, with those of guests that it was told about.
 *
 * <p>The client sends a list of all of them whenever the user changes one, and the list doesn't tell which breakpoint is which. This class
 * finds that out. It knows the last list, and which messages about breakpoints of guests the client has handled since then. So it knows what
 * the client had when the user did something.</p>
 */
final class PrimaryBreakpoints {
    /** After this time, a message counts as handled even if the client never says so. */
    private static final long MAX_DELAY = TimeUnit.SECONDS.toNanos(10);

    private List<Item> items = new ArrayList<>();
    /** Whether that is what the client has sent, without anything that it was told since then. */
    private boolean isListed;
    /** What the client had before the changes that the user has made since the file was changed, or since the client heard of a guest's breakpoint. */
    private List<Item> earlierItems = new ArrayList<>();
    /** How many breakpoints the user has added, removed or changed since then. */
    private int changes;
    /** Whether the client has moved breakpoints in an editor with unsaved changes. Then it's not certain any more which breakpoint is which. */
    private boolean isEdited;
    /** Whether a guest's breakpoint counts as removed or as the user's since then, although that was not certain. */
    private boolean hasGivenUp;
    private boolean hasRevised;
    /** Breakpoints of the user that are not in the list any more. The client may still have them, because it doesn't send disabled ones. */
    private final List<Item> absentItems = new ArrayList<>();
    private SourceText text;
    /** What the client was told and may not know yet, in the order of the revisions. */
    private final List<Message> messages = new ArrayList<>();
    /** The last revision before the client got the answer to its list. */
    private long answeredRevision;

    /**
     * Notes that the client is being told about a guest's breakpoint. If it has the breakpoint already, it is told where that is now.
     */
    void tellPlace(Entry entry, long revision) {
        int toldLine = entry.isVerified() ? entry.getLine() : Item.UNKNOWN;
        messages.add(new Message(revision, entry, new Item(entry.getLine(), toldLine, false, Settings.NONE, entry.getText(), entry)));
    }

    /**
     * Notes that the client is being told that a guest's breakpoint is gone.
     */
    void tellRemoved(Entry entry, long revision) {
        messages.add(new Message(revision, entry, null));
    }

    /**
     * Takes note of the messages that the client has handled.
     *
     * @param knownRevision the last one of them
     */
    void noteHandledMessages(long knownRevision) {
        long now = System.nanoTime();
        for (Iterator<Message> iterator = messages.iterator(); iterator.hasNext();) {
            Message message = iterator.next();
            if (message.revision > knownRevision && now - message.time < MAX_DELAY) {
                break;
            }
            iterator.remove();
            isListed = false;
            items.removeIf(item -> item.entry == message.entry);
            if (message.item != null && message.revision <= answeredRevision) {
                // The client has sorted its breakpoints when it did not have the answer yet.
                items.replaceAll(item -> item.withToldLine(Item.UNKNOWN));
            }
            // The client has only one breakpoint in a place, and keeps the one that was there first.
            if (message.item != null && items.stream().noneMatch(item -> item.line == message.item.line && !item.inline)) {
                items.add(isEdited ? message.item.withText(null) : message.item);
                items.sort(Comparator.comparingInt(item -> item.line));
            }
            earlierItems = new ArrayList<>(items);
            changes = 0;
            hasGivenUp = false;
        }
    }

    /** Whether the client has been told something about a breakpoint that it did not know when it sent its last list. */
    boolean isMessageUnderWay(Entry entry) {
        return messages.stream().anyMatch(message -> message.entry == entry);
    }

    /**
     * Whether a breakpoint that seems to be new can be one that the client was told to remove and doesn't know that yet. The user may have disabled a
     * guest's breakpoint and enabled it again.
     */
    boolean isBeingRemoved(Item newItem) {
        return !newItem.inline && newItem.settings.isEmpty()
                && messages.stream().anyMatch(message -> message.item == null && message.entry.findPlace(text) == newItem.line);
    }

    boolean contains(Entry entry) {
        return items.stream().anyMatch(item -> item.entry == entry);
    }

    /**
     * Notes that the client is told to leave the breakpoints where its editor has moved them.
     */
    void leaveLinesToClient(SourceText newText) {
        items.replaceAll(item -> item.isOutdated(newText) ? item.withToldLine(Item.UNKNOWN) : item);
    }

    /** Whether it's uncertain which breakpoint is which, until the file is saved. */
    boolean isEdited() {
        return isEdited;
    }

    /**
     * Notes that the user seems to have removed or replaced a guest's breakpoint. If that is not certain, it turns out when the file is saved.
     */
    void giveUp() {
        hasGivenUp = isEdited;
    }

    /**
     * Notes what the client has, after its list was identified.
     *
     * @param lastRevision the last revision that it was told before the answer
     */
    void setItems(List<Item> newItems, long lastRevision) {
        answeredRevision = lastRevision;
        isListed = true;
        // The lines of an editor with unsaved changes don't refer to the text of the file.
        items = newItems.stream().map(item -> isEdited ? item.withText(null) : item).collect(Collectors.toCollection(ArrayList::new));
        if (changes == 0) {
            earlierItems = new ArrayList<>(items);
        }
    }

    /**
     * Finds out which breakpoints the client has sent.
     *
     * <p>In an editor, breakpoints move with their code. If nobody has opened the file, or if the editor doesn't show the new text yet, they are
     * where they were. The list doesn't tell which is the case, so this takes what fits best.</p>
     *
     * @param list          the breakpoints as the client sent them
     * @param isFileChanged whether the client sent them because the file was changed. Otherwise the user did something with a breakpoint.
     * @param newText       the text of the source, or null if it is not known
     * @return for each breakpoint which one it was before, or null if the user has added it
     */
    Item[] identify(List<Item> list, boolean isFileChanged, SourceText newText) {
        if (newText != null) {
            text = newText;
        }
        Matching best;
        if (isFileChanged) {
            best = identifyAfterFileChange(list);
        } else {
            best = identifyAfterUserAction(list);
            findEnabledItems(best);
        }
        return list.stream().map(best.origins::get).toArray(Item[]::new);
    }

    /** Whether the last list has shown which breakpoints the user had removed before the file was saved. */
    boolean hasRevised() {
        return hasRevised;
    }

    private Matching identifyAfterFileChange(List<Item> list) {
        Matching sorted = identifyByOrder(list);
        if (sorted != null) {
            noteSaved();
            return sorted;
        }

        Matching best = findBest(createCandidates(list));
        if (best.getCost() != 0 && items.size() == list.size()) {
            // The editor may have had an older text when they were set, and nobody knows that one. But they are still in the same order.
            Comparator<Item> order = Comparator.comparing(Item::getPosition);
            Matching sameOrder = new Matching(items, text, list);
            sameOrder.matchInOrder(order, false);
            boolean isCertain = isListed && IntStream.range(1, items.size()).allMatch(i -> order.compare(items.get(i - 1), items.get(i)) <= 0);
            if (sameOrder.countChanges() == 0 && (isCertain || isOrderKnown() && sameOrder.countMoves() <= best.countMoves())) {
                best = sameOrder;
            }
        }

        // The editor can have had unsaved changes when the user added or removed breakpoints. If one of a guest doesn't seem to be at its code, that is
        // the more likely explanation, provided that it fits to all of them.
        Matching revised = new Matching(earlierItems, text, list);
        revised.matchExactly();
        if (best.areGuestsAtCode(text)) {
            hasRevised = hasGivenUp && revised.countChanges() == changes;
        } else {
            hasRevised = revised.countChanges() <= changes && (isEdited || revised.containsGuestsOf(best));
        }
        if (hasRevised) {
            best = revised;
        } else {
            best.giveToUser(text);
        }
        noteSaved();
        return best;
    }

    /** What the client can have done with its breakpoints when their code moved. */
    private List<Matching> createCandidates(List<Item> list) {
        List<Matching> candidates = new ArrayList<>();
        // Nobody has opened the file, or the editor doesn't show the new text yet.
        Matching unmoved = new Matching(items, null, list);
        unmoved.matchExactly();
        candidates.add(unmoved);

        // An editor moves breakpoints with their code. Only if it replaces a larger part, those in it all go to the end of that part.
        Matching moved = new Matching(items, text, list);
        moved.matchExactly();
        moved.matchInOrder(moved.byNewLine(), false);
        candidates.add(moved);

        // It has moved them, and then the client has put some of them back on the lines that it was told.
        Matching mixed = new Matching(items, text, list);
        mixed.matchUnmoved();
        mixed.matchExactly();
        mixed.matchInOrder(mixed.byNewLine(), false);
        candidates.add(mixed);

        // It keeps only one of those in the same place, and that is the user's if that one was there first.
        List<Item> visibleItems = items.stream().filter(item -> item.entry == null || items.stream().noneMatch(other ->
                other.entry == null && !other.inline && other.findPlace(text) == item.findPlace(text))).collect(Collectors.toList());
        if (visibleItems.size() < items.size()) {
            Matching visible = new Matching(visibleItems, text, list);
            visible.matchInOrder(visible.byNewLine(), false);
            candidates.add(visible);
        }
        return candidates;
    }

    private void noteSaved() {
        changes = 0;
        isEdited = false;
        hasGivenUp = false;
    }

    /**
     * Identifies the breakpoints by their order, if the list shows it. The client sorts them by the lines that it was told last, whenever it adds,
     * changes or moves one. So a list that is not in the order of its own lines tells which ones the client has moved.
     *
     * @return the result, or null if the order doesn't tell
     */
    private Matching identifyByOrder(List<Item> list) {
        if (IntStream.range(1, list.size()).allMatch(i -> list.get(i - 1).line <= list.get(i).line)) {
            return null;
        }
        Matching sorted = new Matching(items, text, list);
        if (items.size() == list.size() && IntStream.range(0, list.size()).allMatch(i -> items.get(i).line == list.get(i).line)) {
            // The client has not moved any of them. So it has not sorted them either since they are in this order.
            IntStream.range(0, list.size()).forEach(i -> sorted.match(items.get(i), list.get(i)));
            return sorted;
        }
        if (!isOrderKnown()) {
            return null;
        }
        return sorted.matchInOrder(Comparator.comparing(item -> item.toldLine), true) ? sorted : null;
    }

    private boolean isOrderKnown() {
        return items.stream().noneMatch(item -> item.toldLine == Item.UNKNOWN);
    }

    private Matching identifyAfterUserAction(List<Item> list) {
        List<Matching> candidates = createCandidates(list);
        // The client leaves its breakpoints in their order when the user removes or disables one.
        Matching inOrder = new Matching(items, text, list);
        inOrder.matchInOrder(null, false);
        candidates.add(inOrder);
        Matching sorted = new Matching(items, text, list);
        sorted.matchInOrder(sorted.byNewLine(), false);
        candidates.add(sorted);
        // Moved breakpoints alone are no reason to send a list, so then the client doesn't have the one that is missing. That happens when the user has
        // one in the same place: the client keeps only that one, and if it is disabled, it is not in the list.
        candidates.removeIf(matching -> matching.hasMoved() && matching.countChanges() == 0);
        Matching byOrder = identifyByOrder(list);
        Matching best = byOrder != null ? byOrder : findBest(candidates);
        changes += best.countChanges();
        isEdited |= best.hasMoved() && items.stream().noneMatch(item -> item.isOutdated(text));
        return best;
    }

    /**
     * Finds breakpoints that the user has enabled again. If a guest has set one in the same place in the meantime, the client has kept only the one of the
     * user. So the list looks as if nothing had happened, but what seems to be the guest's is the user's.
     */
    private void findEnabledItems(Matching best) {
        if (best.getCost() == 0 || best.after.stream().anyMatch(this::wasAbsent)) {
            best.origins.entrySet().removeIf(origin -> origin.getValue().entry != null && wasAbsent(origin.getKey()));
        }
        absentItems.removeIf(item -> best.isUsersPlace(item.findPlace(text)));
        best.before.stream().filter(item -> item.entry == null).forEach(absentItems::add);
    }

    private boolean wasAbsent(Item newItem) {
        return !newItem.inline && absentItems.stream().anyMatch(item -> !item.inline && item.findPlace(text) == newItem.line);
    }

    private static Matching findBest(List<Matching> candidates) {
        Matching best = null;
        for (Matching candidate : candidates) {
            best = best == null || candidate.getCost() < best.getCost() ? candidate : best;
        }
        return best;
    }

    /** A breakpoint of the client. */
    static final class Item {
        /** If the client was not told a line, it goes by the line where its editor has the breakpoint. */
        static final int UNKNOWN = -1;

        final int line;
        /** The line that the client was told last, or UNKNOWN. The client sorts its breakpoints by it. */
        private final int toldLine;
        /** Whether it is inside a line. Guests don't have such ones. */
        final boolean inline;
        final Settings settings;
        /** What the number of the line refers to, or null if it is not known. */
        private final SourceText text;
        /** The guest's breakpoint, or null if it is the user's. */
        final Entry entry;

        Item(int line, int toldLine, boolean inline, Settings settings, SourceText text, Entry entry) {
            this.line = line;
            this.toldLine = toldLine;
            this.inline = inline;
            this.settings = settings;
            this.text = text;
            this.entry = entry;
        }

        private boolean isOutdated(SourceText newText) {
            return text != null && newText != null && !text.isSame(newText);
        }

        /** Finds the line where the code of the breakpoint is now, or where it was if the code is gone. */
        private int findPlace(SourceText newText) {
            return isOutdated(newText) ? newText.getMovesSince(text).findPlace(line) : line;
        }

        /** Gets the number by which the client sorts it. */
        private int getPosition() {
            return toldLine == UNKNOWN ? line : toldLine;
        }

        private Item withText(SourceText newText) {
            return new Item(line, toldLine, inline, settings, newText, entry);
        }

        private Item withToldLine(int newToldLine) {
            return new Item(line, newToldLine, inline, settings, text, entry);
        }
    }

    /** Something that the client was told about a guest's breakpoint. */
    private static final class Message {
        private final long revision;
        private final long time = System.nanoTime();
        private final Entry entry;
        /** What the client has then, or null if it removes the breakpoint. */
        private final Item item;

        private Message(long revision, Entry entry, Item item) {
            this.revision = revision;
            this.entry = entry;
            this.item = item;
        }
    }

    /**
     * An assumption about how one list of breakpoints became the next one.
     */
    private static final class Matching {
        /** What it costs to assume that a breakpoint was added, removed or changed. All moves together cost less. */
        private static final long CHANGE = 1L << 40;
        /** What it costs to assume that a breakpoint moved by one line. */
        private static final long MOVE = 4;
        private static final long IMPOSSIBLE = 1L << 52;
        /** Lines that are farther apart than this count as if they were not. */
        private static final int MAX_DISTANCE = 1 << 20;

        private final SourceText text;
        /** The breakpoints that were there before and are not found yet. */
        private final List<Item> before;
        /** Where they are expected now. */
        private final Map<Item, Integer> newLines = new IdentityHashMap<>();
        private final List<Item> newItems;
        /** Those of them that are not identified yet. */
        private final List<Item> after;
        /** For each breakpoint of the new list which one it was. */
        private final Map<Item, Item> origins = new IdentityHashMap<>();

        /**
         * Constructor.
         *
         * @param text the text of the source, or null if the breakpoints are expected where they were
         */
        private Matching(List<Item> oldItems, SourceText text, List<Item> newItems) {
            this.text = text;
            this.before = new ArrayList<>(oldItems);
            this.newItems = newItems;
            this.after = new ArrayList<>(newItems);
            for (Item item : oldItems) {
                newLines.put(item, item.findPlace(text));
            }
        }

        /** If two are expected on the same line, the one comes first that was set there after the file was changed. */
        private Comparator<Item> byNewLine() {
            return Comparator.comparing((Item item) -> newLines.get(item)).thenComparing(item -> item.isOutdated(text));
        }

        private void match(Item item, Item newItem) {
            origins.put(newItem, item);
            before.remove(item);
            after.remove(newItem);
        }

        /** Identifies the breakpoints that are where they are expected, in any order. */
        private void matchExactly() {
            // If the client has merged two of them, it's the user's. Otherwise those come first that were set after the change: an editor doesn't
            // always move the others with their code.
            Comparator<Item> byOwner = Comparator.comparing(item -> item.entry != null);
            Comparator<Item> byAge = Comparator.comparing(item -> item.line != newLines.get(item));
            before.sort(before.size() > after.size() ? byOwner.thenComparing(byAge) : byAge.thenComparing(byOwner));
            for (Item newItem : new ArrayList<>(after)) {
                before.stream().filter(item -> getCost(item, newItem) == 0).findFirst().ifPresent(item -> match(item, newItem));
            }
        }

        /** Identifies those that are still where they were, although their code is not there any more. */
        private void matchUnmoved() {
            for (Item newItem : new ArrayList<>(after)) {
                before.stream().filter(item -> item.line == newItem.line && getCost(item, newItem) < MOVE).findFirst().ifPresent(item -> match(item, newItem));
            }
        }

        /**
         * Identifies the others. They stay in the same order, no more of them than necessary were added, removed or changed, and they moved as little
         * as possible.
         *
         * @param order    the order in which they were before, or null if it is known
         * @param isSorted whether the client has sorted them by the lines that it was told. Then a new one must be in the right place.
         * @return whether that is possible
         */
        private boolean matchInOrder(Comparator<Item> order, boolean isSorted) {
            if (order != null) {
                before.sort(order);
            }
            List<Item> from = new ArrayList<>(before);
            List<Item> to = new ArrayList<>(after);
            long[][] costs = new long[from.size() + 1][to.size() + 1];
            for (int i = from.size(); i >= 0; i--) {
                for (int j = to.size(); j >= 0; j--) {
                    long lowest = i == from.size() && j == to.size() ? 0 : Long.MAX_VALUE;
                    if (i < from.size()) {
                        lowest = Math.min(lowest, getRemovalCost(from.get(i)) + costs[i + 1][j]);
                    }
                    if (j < to.size()) {
                        long cost = !isSorted || isBetween(from, i, to.get(j).line) ? CHANGE : IMPOSSIBLE;
                        lowest = Math.min(lowest, cost + costs[i][j + 1]);
                    }
                    if (i < from.size() && j < to.size()) {
                        lowest = Math.min(lowest, getCost(from.get(i), to.get(j)) + costs[i + 1][j + 1]);
                    }
                    costs[i][j] = lowest;
                }
            }
            int i = 0;
            int j = 0;
            while (i < from.size() && j < to.size()) {
                if (costs[i][j] == getCost(from.get(i), to.get(j)) + costs[i + 1][j + 1]) {
                    match(from.get(i++), to.get(j++));
                } else if (costs[i][j] == getRemovalCost(from.get(i)) + costs[i + 1][j]) {
                    i++;
                } else {
                    j++;
                }
            }
            return costs[0][0] < IMPOSSIBLE;
        }

        /** Whether a new breakpoint can be in front of the one with an index, if they are sorted by the lines that the client was told. */
        private static boolean isBetween(List<Item> sortedItems, int index, int line) {
            return (index == 0 || sortedItems.get(index - 1).toldLine <= line) && (index == sortedItems.size() || line <= sortedItems.get(index).toldLine);
        }

        /**
         * Corrects the result for a file that was changed. Nobody removed a breakpoint then. If one of the user is missing, the editor has moved it to
         * the same place as another one, and the client keeps only one of them. That one must not be taken for a guest's.
         */
        private void giveToUser(SourceText text) {
            for (Item item : before.toArray(new Item[0])) {
                if (item.entry != null) {
                    continue;
                }
                // It is one that was there when the file was changed, and most likely the next one below.
                origins.entrySet().stream().filter(origin -> origin.getValue().text == null || origin.getValue().isOutdated(text))
                        .min(Comparator.comparing((Map.Entry<Item, Item> origin) -> origin.getKey().line < newLines.get(item))
                                .thenComparing(origin -> getCost(item, origin.getKey())))
                        .filter(origin -> origin.getValue().entry != null)
                        .ifPresent(origin -> origins.put(origin.getKey(), item));
            }
        }

        private boolean isUsersPlace(int line) {
            return newItems.stream().anyMatch(item -> item.line == line && (!origins.containsKey(item) || origins.get(item).entry == null));
        }

        private boolean areGuestsAtCode(SourceText text) {
            return origins.entrySet().stream().allMatch(origin -> origin.getValue().entry == null
                    || origin.getValue().entry.findCode(origin.getKey().line, text) == origin.getKey().line);
        }

        private boolean containsGuestsOf(Matching other) {
            return other.origins.values().stream().filter(item -> item.entry != null)
                    .allMatch(item -> origins.values().stream().anyMatch(candidate -> candidate.entry == item.entry));
        }

        /** What it costs to assume that a breakpoint was removed. If it is not clear which one, it was not the user's: to lose that is worse. */
        private static long getRemovalCost(Item item) {
            return item.entry == null ? CHANGE + MOVE / 2 : CHANGE;
        }

        /** If a breakpoint can have moved up or down, it was down: more often lines are added than removed. */
        private static long getMoveCost(int from, int to) {
            return MOVE * Math.min(Math.abs(to - from), MAX_DISTANCE) + (to < from ? 1 : 0);
        }

        /** What it costs to assume that a breakpoint became one of the new list. */
        private long getCost(Item item, Item newItem) {
            if (item.inline != newItem.inline) {
                return 4 * CHANGE;
            }
            long cost = getMoveCost(newLines.get(item), newItem.line);
            if (item.isOutdated(text)) {
                cost = Math.min(cost, getMoveCost(item.line, newItem.line) + 1);
            } else if (cost > 0 && item.text != null) {
                // That is only possible if the editor has changes that are not saved.
                cost++;
            }
            return item.settings.equals(newItem.settings) ? cost : CHANGE + cost;
        }

        private long getCost() {
            return after.size() * CHANGE + before.stream().mapToLong(Matching::getRemovalCost).sum()
                    + origins.entrySet().stream().mapToLong(origin -> getCost(origin.getValue(), origin.getKey())).sum();
        }

        /** Counts the breakpoints that were added, removed or changed. */
        private int countChanges() {
            return (int) (getCost() / CHANGE);
        }

        /** Counts the lines by which the breakpoints have moved unexpectedly. If one was added, removed or changed, that counts as very many. */
        private long countMoves() {
            return getCost() / MOVE;
        }

        private boolean hasMoved() {
            return origins.entrySet().stream().anyMatch(origin -> getCost(origin.getValue(), origin.getKey()) % CHANGE != 0);
        }
    }
}
