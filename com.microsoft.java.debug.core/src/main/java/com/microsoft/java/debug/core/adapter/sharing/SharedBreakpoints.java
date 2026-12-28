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
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.apache.commons.lang3.StringUtils;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.microsoft.java.debug.core.protocol.Types;

/**
 * Combines the breakpoints of the primary client with those of the guests.
 *
 * <p>The primary client always sends all breakpoints of a source, and they replace the earlier ones. A client that is told about a
 * guest's breakpoint adopts it: from then on it is in the lists of the client, though without its condition, and when it is missing
 * there, the user removed it. A guest's breakpoint that the client was not told about must be added to each of its lists.</p>
 *
 * <p>The client can send a list just when it is told about a change. To see which changes it knew, each one gets a revision number.
 * It is part of the data that a client has to send along whenever it mentions the source, see {@link Types.Source#adapterData}.</p>
 *
 * <p>There can only be one breakpoint in a place. If the user wants one where a guest has one, the guest's is gone.</p>
 *
 * <p>The class is guarded by the lock of the session. Lines are numbered as the primary client numbers them.</p>
 */
final class SharedBreakpoints {
    /** For a breakpoint that the primary client doesn't have. */
    static final int NO_ID = 0;
    private static final int MAX_REMEMBERED = 50;
    private static final String SESSION_PROPERTY = "javaDebugSession";
    private static final String REVISION_PROPERTY = "revision";

    /** Tells the data of this session from that of an earlier one, which a client may have stored. */
    private final String sessionToken = UUID.randomUUID().toString();
    private final Map<String, SourceBreakpoints> sources = new LinkedHashMap<>();
    private final List<RemovedByUser> removedByUser = new ArrayList<>();
    /** Whose breakpoints they were. A thread can still stop at one that has just been removed. */
    private final Map<Integer, Set<Guest>> formerOwners = new LinkedHashMap<Integer, Set<Guest>>() {
        private static final long serialVersionUID = 1L;

        @Override
        protected boolean removeEldestEntry(Map.Entry<Integer, Set<Guest>> eldest) {
            return size() > MAX_REMEMBERED;
        }
    };
    private long lastRevision;

    /**
     * Gets the breakpoints of a source, or starts an empty list for it.
     *
     * @param key    identifies the file
     * @param source the source as it is sent to the debug adapter. The first one is used from then on, because the adapter takes
     *               another spelling of the same path for another file.
     */
    SourceBreakpoints getOrCreateSource(String key, JsonObject source) {
        return sources.computeIfAbsent(key, absent -> new SourceBreakpoints(source));
    }

    List<SourceBreakpoints> getSources() {
        return new ArrayList<>(sources.values());
    }

    List<Entry> getEntries() {
        List<Entry> result = new ArrayList<>();
        for (SourceBreakpoints source : sources.values()) {
            result.addAll(source.entries);
        }
        return result;
    }

    /**
     * Finds a guest's breakpoint.
     *
     * @return the breakpoint, or null if there is none or it is the user's
     */
    Entry findEntry(int breakpointId) {
        for (SourceBreakpoints source : sources.values()) {
            for (Entry entry : source.entries) {
                if (entry.id == breakpointId) {
                    return entry;
                }
            }
        }
        return null;
    }

    boolean isUserBreakpoint(int breakpointId) {
        return sources.values().stream().anyMatch(source -> source.findUserBreakpoint(breakpointId) != null);
    }

    /**
     * Finds the guests that set a breakpoint, even if it was removed recently.
     *
     * @return the guests, or an empty set if it is the user's
     */
    Set<Guest> findGuests(int breakpointId) {
        if (isUserBreakpoint(breakpointId)) {
            return Collections.emptySet();
        }
        Entry entry = findEntry(breakpointId);
        return entry != null ? entry.getGuests() : formerOwners.getOrDefault(breakpointId, Collections.emptySet());
    }

    /**
     * Notes that the primary client is being told about a breakpoint, or where it is now.
     *
     * @return the source for that message
     */
    Types.Source announce(Entry entry) {
        entry.announced = true;
        entry.noteClientKnows();
        entry.source.primary.tellPlace(entry, ++lastRevision);
        return describeSource(entry.source);
    }

    /**
     * Notes that the primary client is being told that a breakpoint is gone.
     */
    void retract(Entry entry) {
        entry.announced = false;
        entry.source.primary.tellRemoved(entry, ++lastRevision);
    }

    /**
     * Removes a guest's breakpoint. The primary client may still have to be told about it.
     */
    void remove(Entry entry) {
        formerOwners.put(entry.id, entry.getGuests());
        entry.source.entries.remove(entry);
    }

    /**
     * Gets the ids of all breakpoints of guests that the primary client may still have, and forgets that it has them.
     */
    List<Integer> retractAll() {
        List<Integer> ids = new ArrayList<>();
        for (Entry entry : getEntries()) {
            if (entry.announced) {
                ids.add(entry.clientId);
                retract(entry);
            }
        }
        return ids;
    }

    /**
     * Describes a source for a message to the primary client. The client then knows all changes up to now.
     */
    Types.Source describeSource(SourceBreakpoints source) {
        JsonObject data = new JsonObject();
        data.addProperty(SESSION_PROPERTY, sessionToken);
        data.addProperty(REVISION_PROPERTY, lastRevision);
        Types.Source result = new Types.Source(getString(source.source, "name"), source.clientPath, 0);
        result.adapterData = data;
        return result;
    }

    long getLastRevision() {
        return lastRevision;
    }

    /**
     * Gets the last change that the primary client knew when it sent a source.
     */
    long getKnownRevision(JsonObject source) {
        JsonElement data = source.get("adapterData");
        if (data == null || !data.isJsonObject() || !sessionToken.equals(getString(data.getAsJsonObject(), SESSION_PROPERTY))) {
            return 0;
        }
        return data.getAsJsonObject().get(REVISION_PROPERTY).getAsLong();
    }

    /**
     * Notes that the user removed a guest's breakpoint, or replaced it.
     */
    void rememberRemovedByUser(Entry entry, SharedTypes.BreakpointInfo info) {
        if (!isUserBreakpoint(entry.id)) {
            formerOwners.put(entry.id, entry.getGuests());
        }
        removedByUser.add(new RemovedByUser(entry.getGuests(), info));
        if (removedByUser.size() > MAX_REMEMBERED) {
            removedByUser.remove(0);
        }
    }

    /**
     * Gets the breakpoints of a guest that the user removed or replaced.
     */
    List<SharedTypes.BreakpointInfo> getRemovedByUser(Guest guest) {
        return removedByUser.stream().filter(removed -> removed.guests.contains(guest)).map(removed -> removed.info).collect(Collectors.toList());
    }

    /** Whether a file has another text now. */
    private static boolean isOutdated(SourceText text, SourceText newText) {
        return text != null && newText != null && !text.isSame(newText);
    }

    private static String getString(JsonObject object, String name) {
        JsonElement value = object.get(name);
        return value == null || !value.isJsonPrimitive() ? null : value.getAsString();
    }

    private static int getInt(JsonObject object, String name) {
        JsonElement value = object.get(name);
        return value == null || !value.isJsonPrimitive() ? -1 : value.getAsInt();
    }

    /** What a breakpoint does besides stopping. */
    static final class Settings {
        static final Settings NONE = new Settings(null, null, null);

        final String condition;
        final String hitCondition;
        final String logMessage;

        Settings(String condition, String hitCondition, String logMessage) {
            this.condition = StringUtils.trimToNull(condition);
            this.hitCondition = StringUtils.trimToNull(hitCondition);
            this.logMessage = StringUtils.trimToNull(logMessage);
        }

        static Settings of(JsonObject breakpoint) {
            return new Settings(getString(breakpoint, "condition"), getString(breakpoint, "hitCondition"),
                    getString(breakpoint, "logMessage"));
        }

        boolean isEmpty() {
            return condition == null && hitCondition == null && logMessage == null;
        }

        JsonObject toBreakpoint(int line) {
            JsonObject breakpoint = new JsonObject();
            breakpoint.addProperty("line", line);
            if (condition != null) {
                breakpoint.addProperty("condition", condition);
            }
            if (hitCondition != null) {
                breakpoint.addProperty("hitCondition", hitCondition);
            }
            if (logMessage != null) {
                breakpoint.addProperty("logMessage", logMessage);
            }
            return breakpoint;
        }

        @Override
        public String toString() {
            List<String> parts = new ArrayList<>();
            if (condition != null) {
                parts.add("condition: " + condition);
            }
            if (hitCondition != null) {
                parts.add("hit count: " + hitCondition);
            }
            if (logMessage != null) {
                parts.add("log message: " + logMessage);
            }
            return parts.isEmpty() ? "no condition" : String.join(", ", parts);
        }

        @Override
        public int hashCode() {
            return Objects.hash(condition, hitCondition, logMessage);
        }

        @Override
        public boolean equals(Object obj) {
            if (!(obj instanceof Settings)) {
                return false;
            }
            Settings other = (Settings) obj;
            return Objects.equals(condition, other.condition) && Objects.equals(hitCondition, other.hitCondition)
                    && Objects.equals(logMessage, other.logMessage);
        }
    }

    /** Somebody who wants a breakpoint: a guest, or one of several agents that share a guest connection. */
    static final class Owner {
        final Guest guest;
        final String label;

        Owner(Guest guest, String label) {
            this.guest = guest;
            this.label = StringUtils.trimToNull(label);
        }

        @Override
        public int hashCode() {
            return Objects.hash(System.identityHashCode(guest), label);
        }

        @Override
        public boolean equals(Object obj) {
            return obj instanceof Owner && ((Owner) obj).guest == guest && Objects.equals(((Owner) obj).label, label);
        }

        @Override
        public String toString() {
            return label == null ? guest.getName() : String.format("%s '%s'", guest.getName(), label);
        }
    }

    /** A breakpoint that a guest set. */
    static final class Entry {
        final SourceBreakpoints source;
        final Set<Owner> owners = new LinkedHashSet<>();
        private Settings settings;
        /** The line that the guest asked for. */
        private int requestedLine;
        private int id;
        private boolean verified;
        /** The line where the debug adapter put it. */
        private int line;
        /** What the number of the line refers to, or null if it is not known. */
        private SourceText text;
        /** Whether the primary client was told about it, and not that it is gone. */
        private boolean announced;
        /** The id that the primary client has for it, or NO_ID. */
        private int clientId = NO_ID;
        /** What the line refers to that the primary client was told, or null if it was not told one. */
        private SourceText clientText;

        Entry(SourceBreakpoints source, Owner owner) {
            this.source = source;
            this.owners.add(owner);
        }

        /**
         * Takes over what a guest wants, after the debug adapter accepted it.
         */
        void set(int newRequestedLine, Settings newSettings, Types.Breakpoint result, SourceText newText) {
            requestedLine = newRequestedLine;
            settings = newSettings;
            update(result, newText);
        }

        private void update(Types.Breakpoint result, SourceText newText) {
            id = result.id;
            verified = result.verified;
            line = result.line;
            text = newText;
        }

        int getId() {
            return id;
        }

        int getLine() {
            return line;
        }

        int getRequestedLine() {
            return requestedLine;
        }

        Settings getSettings() {
            return settings;
        }

        SourceText getText() {
            return text;
        }

        boolean isVerified() {
            return verified;
        }

        boolean isAnnounced() {
            return announced;
        }

        int getClientId() {
            return clientId;
        }

        private void noteClientKnows() {
            clientId = id;
            clientText = text;
        }

        /**
         * Finds the code of the breakpoint.
         *
         * @param clientLine where the primary client has the breakpoint. It is right if the code is there, or if the code was changed.
         */
        int findCode(int clientLine, SourceText newText) {
            String code = text == null || newText == null ? null : text.getCode(line);
            if (code == null || code.equals(newText.getCode(clientLine))) {
                return clientLine;
            }
            int newLine = newText.getMovesSince(text).find(line);
            return newLine < 0 ? clientLine : newLine;
        }

        /** Finds the line where the code of the breakpoint is now, or where it was if the code is gone. */
        int findPlace(SourceText newText) {
            return isOutdated(text, newText) ? newText.getMovesSince(text).findPlace(line) : line;
        }

        String getLabel() {
            return owners.stream().map(owner -> owner.label).filter(Objects::nonNull).findFirst().orElse(null);
        }

        Set<Guest> getGuests() {
            return owners.stream().map(owner -> owner.guest).collect(Collectors.toCollection(LinkedHashSet::new));
        }

        String describeOwners() {
            return owners.stream().map(Owner::toString).collect(Collectors.joining(", "));
        }

        /** Describes it for the primary client, which can't show the settings in another way. */
        Types.Breakpoint toClientBreakpoint() {
            return new Types.Breakpoint(id, verified, line, toString());
        }

        @Override
        public String toString() {
            return String.format(settings.isEmpty() ? "Set by %s" : "Set by %s (%s)", describeOwners(), settings);
        }
    }

    /** A breakpoint that the user set, or one of a guest that the user changed. */
    static final class UserBreakpoint {
        final SourceBreakpoints source;
        final Settings settings;
        final Types.Breakpoint result;
        /** The line that the primary client asked for. */
        final int requestedLine;
        private final boolean inline;
        /** What the line refers to that the primary client was told, or null if it was not told one. */
        private SourceText clientText;

        private UserBreakpoint(SourceBreakpoints source, PrimaryBreakpoints.Item item, Types.Breakpoint result, SourceText text) {
            this.source = source;
            this.settings = item.settings;
            this.result = result;
            this.requestedLine = item.line;
            this.inline = item.inline;
            this.clientText = text;
        }

        private boolean isInSamePlace(Types.Breakpoint other) {
            return result.id == other.id || result.line == other.line && !inline;
        }
    }

    private static final class RemovedByUser {
        private final Set<Guest> guests;
        private final SharedTypes.BreakpointInfo info;

        private RemovedByUser(Set<Guest> guests, SharedTypes.BreakpointInfo info) {
            this.guests = guests;
            this.info = info;
        }
    }

    /** All breakpoints of one source. */
    static final class SourceBreakpoints {
        /** The source as the debug adapter gets it. */
        final JsonObject source;
        private String clientPath;
        private List<Entry> entries = new ArrayList<>();
        private List<UserBreakpoint> userBreakpoints = new ArrayList<>();
        private final PrimaryBreakpoints primary = new PrimaryBreakpoints();
        private SourceText lastText;

        private SourceBreakpoints(JsonObject source) {
            this.source = source;
            this.clientPath = getString(source, "path");
        }

        /** The path in the form that the primary client uses. */
        String getPath() {
            return clientPath;
        }

        void setPath(String path) {
            clientPath = path;
        }

        /**
         * Gets the object to use for a text that was just read. It is the earlier one if the file is still the same, because all breakpoints remember a
         * text, and the file can be large.
         */
        SourceText keepText(SourceText text) {
            if (text != null && (lastText == null || !lastText.isSame(text))) {
                lastText = text;
            }
            return text == null ? null : lastText;
        }

        List<UserBreakpoint> getUserBreakpoints() {
            return new ArrayList<>(userBreakpoints);
        }

        UserBreakpoint findUserBreakpoint(int breakpointId) {
            return userBreakpoints.stream().filter(breakpoint -> breakpoint.result.id == breakpointId).findFirst().orElse(null);
        }

        /**
         * Adds a guest's breakpoint that the debug adapter has accepted.
         */
        void add(Entry entry) {
            entries.add(entry);
        }

        /**
         * Finds the breakpoints that the primary client may have moved with their code since it was told where they are. Each one is found once.
         *
         * @return the texts that belong to the breakpoints, by the ids that the client has
         */
        Map<Integer, String> takeMoved(SourceText text) {
            primary.leaveLinesToClient(text);
            Map<Integer, String> moved = new LinkedHashMap<>();
            for (UserBreakpoint breakpoint : userBreakpoints) {
                if (isOutdated(breakpoint.clientText, text)) {
                    breakpoint.clientText = null;
                    moved.put(breakpoint.result.id, breakpoint.result.message);
                }
            }
            for (Entry entry : entries) {
                if (entry.announced && isOutdated(entry.clientText, text)) {
                    entry.clientText = null;
                    moved.put(entry.clientId, entry.toString());
                }
            }
            return moved;
        }

        /**
         * Works out what a new list of the primary client means.
         *
         * @param list          the breakpoints as the client sent them
         * @param knownRevision the last change that the client knew when it sent them
         * @param isFileChanged whether the client sent them because the file was changed
         * @param text          the text of the source, or null if it is not known
         */
        Change planPrimaryList(List<JsonObject> list, long knownRevision, boolean isFileChanged, SourceText text) {
            Change change = new Change(this, list, isFileChanged, text);
            primary.noteHandledMessages(knownRevision);
            PrimaryBreakpoints.Item[] matches = primary.identify(change.items, isFileChanged, text);
            Map<Entry, Integer> indexes = new IdentityHashMap<>();
            Set<Entry> replaced = Collections.newSetFromMap(new IdentityHashMap<>());
            for (int i = 0; i < matches.length; i++) {
                Entry entry = matches[i] == null ? null : matches[i].entry;
                if (entry == null) {
                    change.addUserBreakpoint(i);
                    if (matches[i] == null && primary.isBeingRemoved(change.items.get(i))) {
                        change.endangered.add(i);
                    }
                } else if (!entries.contains(entry)) {
                    change.ignored.put(i, entry);
                    if (!primary.isMessageUnderWay(entry)) {
                        // It was taken for one that the user had removed.
                        entry.announced = true;
                        change.retracted.add(entry);
                    }
                } else if (!change.items.get(i).settings.isEmpty() && !primary.isMessageUnderWay(entry)) {
                    // The user has changed it, so it is the user's from now on.
                    change.addUserBreakpoint(i);
                    replaced.add(entry);
                } else {
                    indexes.put(entry, i);
                }
            }

            List<Slot> slots = new ArrayList<>();
            for (Entry entry : entries) {
                if (replaced.contains(entry)) {
                    change.drop(entry, false);
                } else if (indexes.containsKey(entry) || isFileChanged && !primary.hasRevised() || !primary.contains(entry)
                        || primary.isMessageUnderWay(entry)) {
                    slots.add(createSlot(entry, indexes.getOrDefault(entry, -1), change));
                } else {
                    // The user may have only disabled it, which looks the same. It must not come back as one of the user.
                    change.drop(entry, true);
                    primary.giveUp();
                }
            }
            // If two of them are on the same line now, the one stays whose code is there.
            slots.sort(Comparator.comparing(slot -> !slot.hasCode));
            slots.forEach(change::addGuestBreakpoint);
            return change;
        }

        /**
         * Works out where a guest's breakpoint belongs.
         *
         * @param index the position in the list of the primary client, or -1 if it is not there
         */
        private Slot createSlot(Entry entry, int index, Change change) {
            SourceText text = change.text;
            boolean isMessageUnderWay = primary.isMessageUnderWay(entry);
            if (index < 0 || isMessageUnderWay) {
                // Nobody removes a breakpoint by changing the file. But the client keeps only one of those that end up in the same place.
                boolean isMerged = index < 0 && !isMessageUnderWay && primary.contains(entry);
                return new Slot(index, entry, entry.findPlace(text), text, false, isMerged);
            }
            int clientLine = change.items.get(index).line;
            int line = entry.findCode(clientLine, text);
            // If the lines are not the same, the editor may have changes that are not saved. The program doesn't have them either.
            boolean isAdopted = line == clientLine || !change.isFileChanged && !isOutdated(entry.text, text);
            return new Slot(index, entry, line, text, isAdopted, !isAdopted);
        }
    }

    /** A place for a breakpoint of a guest or the user. */
    private static final class Slot {
        /** The position in the list of the primary client, or -1 if it is not there. */
        private final int index;
        /** The guest's breakpoint, or null if it is the user's. */
        private final Entry entry;
        private final int line;
        /** Whether the code of the guest's breakpoint is there. */
        private final boolean hasCode;
        /** Whether the primary client has the guest's breakpoint there. */
        private final boolean isAdopted;
        /** Whether the primary client doesn't have the guest's breakpoint any more, or has it in the wrong place. */
        private final boolean isMisplaced;

        /** Constructs a place for a breakpoint of the user. */
        private Slot(int index, int line) {
            this.index = index;
            this.entry = null;
            this.line = line;
            this.hasCode = true;
            this.isAdopted = true;
            this.isMisplaced = false;
        }

        private Slot(int index, Entry entry, int line, SourceText text, boolean isAdopted, boolean isMisplaced) {
            this.index = index;
            this.entry = entry;
            this.line = line;
            this.hasCode = text == null || entry.text == null || Objects.equals(entry.text.getCode(entry.line), text.getCode(line));
            this.isAdopted = isAdopted;
            this.isMisplaced = isMisplaced;
        }
    }

    /**
     * A list of the primary client with the breakpoints of guests, and what to remember when the debug adapter accepted it.
     */
    static final class Change {
        private final SourceBreakpoints target;
        private final List<JsonObject> primaryList;
        private final List<PrimaryBreakpoints.Item> items;
        private final boolean isFileChanged;
        private final SourceText text;
        /** The user's own breakpoints come last. If two of the list are in the same place, the last one wins. */
        private final List<Slot> guestSlots = new ArrayList<>();
        private final List<Slot> userSlots = new ArrayList<>();
        /** What the debug adapter doesn't get, because the primary client is about to remove it. */
        private final Map<Integer, Entry> ignored = new HashMap<>();
        private final List<Entry> dropped = new ArrayList<>();
        private final Set<Integer> leftovers = new LinkedHashSet<>();
        private final List<Entry> retracted = new ArrayList<>();
        private final List<Entry> moved = new ArrayList<>();
        /** The positions of the user's breakpoints that the primary client may be about to remove. */
        private final List<Integer> endangered = new ArrayList<>();
        private final List<Types.Breakpoint> restored = new ArrayList<>();

        private Change(SourceBreakpoints target, List<JsonObject> primaryList, boolean isFileChanged, SourceText text) {
            this.target = target;
            this.primaryList = primaryList;
            this.items = primaryList.stream().map(breakpoint -> createItem(breakpoint, getInt(breakpoint, "line"), null, text)).collect(Collectors.toList());
            this.isFileChanged = isFileChanged;
            this.text = text;
        }

        private static PrimaryBreakpoints.Item createItem(JsonObject breakpoint, int toldLine, Entry entry, SourceText text) {
            return new PrimaryBreakpoints.Item(getInt(breakpoint, "line"), toldLine, getInt(breakpoint, "column") > 1, Settings.of(breakpoint), text, entry);
        }

        private void addUserBreakpoint(int index) {
            userSlots.add(new Slot(index, items.get(index).line));
        }

        /** Adds a guest's breakpoint, unless there is another one on the line. */
        private void addGuestBreakpoint(Slot slot) {
            boolean isTaken = guestSlots.stream().anyMatch(other -> other.line == slot.line)
                    || userSlots.stream().anyMatch(other -> other.line == slot.line && !items.get(other.index).inline);
            if (isTaken && slot.isAdopted && !isFileChanged && target.primary.isEdited()) {
                // It could be one of the user after all. That turns out when the file is saved, and until then the client must not remove it.
                target.primary.giveUp();
                addUserBreakpoint(slot.index);
                drop(slot.entry, false);
                return;
            }
            if (slot.index >= 0 && (isTaken || !slot.isAdopted)) {
                ignored.put(slot.index, slot.entry);
            }
            if (isTaken) {
                drop(slot.entry, true);
            } else {
                guestSlots.add(slot);
            }
        }

        private void drop(Entry entry, boolean mustTell) {
            dropped.add(entry);
            if (mustTell) {
                retracted.add(entry);
            } else {
                entry.announced = false;
            }
        }

        /** Whether the debug adapter should get something else than what the primary client sent. */
        boolean hasPartOfGuests() {
            return !guestSlots.isEmpty() || !ignored.isEmpty();
        }

        /** The breakpoints of guests that the debug adapter has to put on another line. */
        List<Entry> getMoving() {
            return guestSlots.stream().filter(slot -> slot.line != slot.entry.line).map(slot -> slot.entry).collect(Collectors.toList());
        }

        /** The breakpoints for the debug adapter. */
        JsonArray getBreakpoints() {
            JsonArray breakpoints = new JsonArray();
            guestSlots.forEach(slot -> breakpoints.add(slot.entry.settings.toBreakpoint(slot.line)));
            userSlots.forEach(slot -> breakpoints.add(primaryList.get(slot.index)));
            return breakpoints;
        }

        /**
         * Remembers the change after the debug adapter accepted it.
         *
         * @param results      what the adapter answered, one for each breakpoint
         * @param lastRevision the last change that the primary client was told
         * @return the answer for the primary client, one for each breakpoint of its list
         */
        Types.Breakpoint[] commit(Types.Breakpoint[] results, long lastRevision) {
            Types.Breakpoint[] answer = new Types.Breakpoint[items.size()];
            Entry[] owners = new Entry[items.size()];
            ignored.forEach((index, entry) -> {
                owners[index] = entry;
                answer[index] = ignore(index, entry);
            });

            List<UserBreakpoint> userBreakpoints = new ArrayList<>();
            for (int i = 0; i < userSlots.size(); i++) {
                int index = userSlots.get(i).index;
                answer[index] = results[guestSlots.size() + i];
                userBreakpoints.removeIf(breakpoint -> breakpoint.result.id == answer[index].id);
                userBreakpoints.add(new UserBreakpoint(target, items.get(index), answer[index], text));
            }
            target.userBreakpoints = userBreakpoints;
            endangered.forEach(index -> restored.add(answer[index]));

            List<Entry> entries = new ArrayList<>();
            for (int i = 0; i < guestSlots.size(); i++) {
                Slot slot = guestSlots.get(i);
                Entry entry = slot.entry;
                Types.Breakpoint result = results[i];
                if (slot.isAdopted) {
                    owners[slot.index] = entry;
                }
                // The debug adapter can put it on another line than it was told.
                boolean isTaken = entries.stream().anyMatch(other -> other.id == result.id || other.line == result.line)
                        || userBreakpoints.stream().anyMatch(breakpoint -> breakpoint.isInSamePlace(result));
                if (isTaken) {
                    drop(entry, true);
                    if (slot.isAdopted) {
                        answer[slot.index] = ignore(slot.index, entry);
                    }
                    if (target.findUserBreakpoint(result.id) == null && entries.stream().noneMatch(other -> other.id == result.id)) {
                        leftovers.add(result.id);
                    }
                    continue;
                }
                final boolean hasMoved = slot.isMisplaced || entry.id != result.id || entry.line != result.line;
                entry.update(result, text == null ? entry.text : text);
                entries.add(entry);
                if (slot.isAdopted) {
                    answer[slot.index] = entry.toClientBreakpoint();
                    entry.noteClientKnows();
                } else if (entry.announced && hasMoved) {
                    moved.add(entry);
                }
            }
            target.entries = entries;
            target.primary.setItems(IntStream.range(0, owners.length).mapToObj(index -> createItem(primaryList.get(index),
                    answer[index].verified ? answer[index].line : PrimaryBreakpoints.Item.UNKNOWN, owners[index], text)).collect(Collectors.toList()),
                    lastRevision);
            return answer;
        }

        /** Gives a breakpoint of the client an id that no other one has. By that id, the client is told to remove it. */
        private Types.Breakpoint ignore(int index, Entry entry) {
            int id = -1 - index;
            // Otherwise the client hears about a new one before it gets this answer.
            if (!target.primary.isMessageUnderWay(entry)) {
                entry.clientId = id;
            }
            return new Types.Breakpoint(id, false, items.get(index).line, "");
        }

        /**
         * Finds the breakpoints that the primary client must remove before it gets the answer, because the answer gives their ids to others.
         * The client has them if they are disabled, or if it was told about them after it sent the list. It removes all others after the answer:
         * then an id can't belong to one of the list that was taken for another one.
         *
         * @return the ids that the client has for them
         */
        List<Integer> takeRemovedBeforeAnswer(Types.Breakpoint[] answer) {
            List<Integer> ids = new ArrayList<>();
            for (Entry entry : Stream.concat(retracted.stream(), moved.stream()).toArray(Entry[]::new)) {
                boolean isInAnswer = Arrays.stream(answer).anyMatch(breakpoint -> breakpoint.id == entry.clientId);
                if (!entry.announced || entry.clientId <= 0 || !isInAnswer) {
                    continue;
                }
                // If the file was changed, the client has merged two breakpoints, and the answer gives the one that it has kept a new id.
                if (!isFileChanged || target.primary.isMessageUnderWay(entry)) {
                    ids.add(entry.clientId);
                }
                entry.clientId = NO_ID;
            }
            return ids;
        }

        /** The breakpoints of guests that the user removed or replaced. */
        List<Entry> getDropped() {
            return dropped;
        }

        /**
         * The ids of breakpoints that turned out to be in the same place as one of the user. The debug adapter still has them.
         */
        Set<Integer> getLeftovers() {
            return leftovers;
        }

        /** The breakpoints that the primary client must remove, if it has them. */
        List<Entry> getRetracted() {
            return retracted;
        }

        /**
         * The breakpoints of the user that the primary client may have removed, because it can't tell them from one of a guest. It has to be told that
         * they are there.
         */
        List<Types.Breakpoint> getRestored() {
            return restored;
        }

        SourceBreakpoints getSource() {
            return target;
        }

        /** The breakpoints that are not what the primary client was told. */
        List<Entry> getMoved() {
            return moved;
        }
    }
}
