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
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import org.apache.commons.lang3.StringUtils;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.microsoft.java.debug.core.IBreakpoint;
import com.microsoft.java.debug.core.adapter.AdapterUtils;
import com.microsoft.java.debug.core.adapter.handler.SetBreakpointsRequestHandler;
import com.microsoft.java.debug.core.protocol.Events;
import com.microsoft.java.debug.core.protocol.JsonUtils;
import com.microsoft.java.debug.core.protocol.Messages;
import com.microsoft.java.debug.core.protocol.Requests.Command;
import com.microsoft.java.debug.core.protocol.Responses;
import com.microsoft.java.debug.core.protocol.Types;
import com.sun.jdi.request.BreakpointRequest;
import com.sun.jdi.request.EventRequest;

/**
 * What guests do with breakpoints, and what the primary client sees of it.
 */
final class BreakpointOperations {
    private static final String CAUGHT = Types.ExceptionBreakpointFilter.CAUGHT_EXCEPTION_FILTER_NAME;
    private static final String UNCAUGHT = Types.ExceptionBreakpointFilter.UNCAUGHT_EXCEPTION_FILTER_NAME;
    private static final long MAX_INSTALLATION_MS = 1000;

    private final SharedSession session;
    private final SharedBreakpoints breakpoints = new SharedBreakpoints();
    private final Map<Guest, Set<String>> guestFilters = new LinkedHashMap<>();
    /** Who was the last one to give up a filter. An exception that was thrown before may still arrive. */
    private final Map<String, Guest> formerFilterOwners = new HashMap<>();
    /** Not one of the special empty sets of the JDK: they can't be turned into JSON unless the JVM opens java.util. */
    private Set<String> primaryFilters = new LinkedHashSet<>();
    private boolean primaryAdoptsBreakpoints;
    /** What the lines of waiting requests of the primary client refer to. */
    private final Map<Messages.Request, SourceText> arrivedTexts = new IdentityHashMap<>();
    /** What the debug adapter is working on for the primary client. Only the request thread uses it. */
    private SharedBreakpoints.Change pendingChange;
    /** What the primary client still has to be told about it. Only the request thread uses it. */
    private SharedBreakpoints.Change committedChange;

    BreakpointOperations(SharedSession session) {
        this.session = session;
    }

    // ------------------------------------------------------------------------------------------------- requests of guests

    /**
     * Sets a breakpoint.
     *
     * @param label the agent that wants it, if several agents share the guest
     */
    SetResult set(Guest guest, GuestArguments arguments, String label) throws GuestException {
        SharedBreakpoints.SourceBreakpoints source = findSource(createSource(arguments.requireString("path")));
        arguments.requireLong("line");
        int line = AdapterUtils.convertLineNumber(arguments.getInt("line", 1, 1, Integer.MAX_VALUE), true, session.context.isClientLinesStartAt1());
        int hitCount = arguments.getInt("hitCount", 0, 1, Integer.MAX_VALUE);
        SharedBreakpoints.Settings settings = new SharedBreakpoints.Settings(arguments.getString("condition"),
                hitCount == 0 ? null : String.valueOf(hitCount), arguments.getString("logMessage"));
        SharedBreakpoints.Owner owner = new SharedBreakpoints.Owner(guest, label);

        Types.Breakpoint result = install(source, line, settings);
        SharedBreakpoints.Entry former;
        synchronized (session.lock) {
            SharedBreakpoints.UserBreakpoint userBreakpoint = source.findUserBreakpoint(result.id);
            if (userBreakpoint != null) {
                if (!userBreakpoint.settings.equals(settings)) {
                    throw new GuestException(GuestException.BREAKPOINT_CONFLICT, String.format("The user has a breakpoint on line %d with other settings "
                            + "(%s). There can only be one on a line. Use that one, or choose another line.", toGuestLine(userBreakpoint.result.line),
                            userBreakpoint.settings));
                }
                return new SetResult(describe(userBreakpoint), true);
            }
            former = breakpoints.findEntry(result.id);
            if (former != null) {
                if (former.getSettings().equals(settings)) {
                    former.owners.add(owner);
                    return new SetResult(describe(former, guest), true);
                } else if (!former.owners.equals(Collections.singleton(owner))) {
                    throw new GuestException(GuestException.BREAKPOINT_CONFLICT, String.format("%s has a breakpoint on line %d with other settings (%s). "
                            + "There can only be one on a line. Choose another line.", former.describeOwners(), toGuestLine(former.getLine()),
                            former.getSettings()));
                }
            }
        }
        if (former != null) {
            // A hit count can't be changed, so other settings take a new breakpoint.
            uninstall(Collections.singletonList(former));
            result = install(source, line, settings);
        }

        SharedBreakpoints.Entry entry = former != null ? former : new SharedBreakpoints.Entry(source, owner);
        SourceText text = readText(source);
        synchronized (session.lock) {
            entry.set(line, settings, result, text);
            source.add(entry);
        }
        announce(entry);
        String hint = findHint(findInstalled(result.id));
        synchronized (session.lock) {
            SetResult answer = new SetResult(describe(entry, guest), false);
            answer.breakpoint.hint = hint;
            return answer;
        }
    }

    /**
     * Finds out whether the program may never stop at a new breakpoint, although the source seems to have code there.
     *
     * @return an explanation, or null if everything is as it should be
     */
    private String findHint(IBreakpoint breakpoint) {
        if (breakpoint == null || isActive(breakpoint)) {
            return null;
        } else if (breakpoint.sourceLocation().methodName() != null) {
            return "The line declares a method or a constructor, and the debugger doesn't always find those. Better choose the first statement in the body.";
        } else if (session.context.getDebugSession().getVM().classesByName(breakpoint.className()).isEmpty()) {
            return null;
        }
        // If the debugger works with parallel requests, it looks for the code in the background.
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(MAX_INSTALLATION_MS);
        while (breakpoint.async() && !isActive(breakpoint) && System.nanoTime() < deadline) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));
        }
        return isActive(breakpoint) ? null : String.format("The class %s is loaded, but it has no code on this line. The program can only stop there if the "
                + "line is in an anonymous or local class that is not loaded yet. Otherwise choose a line with a statement.", breakpoint.className());
    }

    /**
     * Installs a breakpoint in addition to those that the source has.
     *
     * @return the breakpoint. If there was one in the same place, it is that one, and it is not changed.
     */
    private Types.Breakpoint install(SharedBreakpoints.SourceBreakpoints source, int line, SharedBreakpoints.Settings settings) throws GuestException {
        JsonArray list = new JsonArray();
        list.add(settings.toBreakpoint(line));
        JsonObject arguments = new JsonObject();
        arguments.add("source", source.source);
        arguments.add("breakpoints", list);
        arguments.addProperty("addOnly", true);
        Types.Breakpoint result = session.adapter.call(Command.SETBREAKPOINTS, arguments, Responses.SetBreakpointsResponseBody.class,
                GuestException.BREAKPOINT_INVALID).breakpoints[0];

        IBreakpoint installed = findInstalled(result.id);
        if (installed == null || StringUtils.isBlank(installed.className())) {
            boolean isKnown;
            synchronized (session.lock) {
                isKnown = breakpoints.isUserBreakpoint(result.id);
            }
            if (installed != null && !isKnown) {
                session.context.getBreakpointManager().removeBreakpoint(installed);
            }
            throw new GuestException(GuestException.BREAKPOINT_INVALID, String.format("The program can't stop on line %d of %s. Choose a line with code. "
                    + "It can also mean that the file does not belong to a Java project that is open in the editor.", toGuestLine(line), source.getPath()));
        }
        return result;
    }

    Object remove(Guest guest, GuestArguments arguments) throws GuestException {
        arguments.requireLong("breakpointId");
        int breakpointId = arguments.getInt("breakpointId", 0, 0, Integer.MAX_VALUE);
        SharedBreakpoints.Owner owner = new SharedBreakpoints.Owner(guest, arguments.getString("label"));
        SharedBreakpoints.Entry entry;
        String others = null;
        synchronized (session.lock) {
            entry = breakpoints.findEntry(breakpointId);
            if (entry == null && breakpoints.isUserBreakpoint(breakpointId)) {
                throw new GuestException(GuestException.NOT_ALLOWED, String.format("Breakpoint %d is the user's. Only the user can remove it.", breakpointId));
            } else if (entry == null) {
                throw new GuestException(GuestException.NO_SUCH_BREAKPOINT, String.format("There is no breakpoint %d. The list of breakpoints shows the "
                        + "current ids. They change when the file is edited.", breakpointId));
            } else if (!entry.owners.contains(owner)) {
                throw new GuestException(GuestException.NOT_ALLOWED, String.format("Breakpoint %d was set by %s. If that is you, pass the same label "
                        + "as when you set it.", breakpointId, entry.describeOwners()));
            }
            if (entry.owners.size() > 1) {
                entry.owners.remove(owner);
                others = entry.describeOwners();
            }
        }
        if (others == null) {
            uninstall(Collections.singletonList(entry));
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("removed", others == null);
        body.put("keptFor", others);
        return body;
    }

    /**
     * Removes everything that a guest set.
     *
     * @return the number of breakpoints that are gone
     */
    int removeAll(Guest guest) {
        List<SharedBreakpoints.Entry> abandoned = new ArrayList<>();
        boolean hadFilters;
        synchronized (session.lock) {
            for (SharedBreakpoints.Entry entry : breakpoints.getEntries()) {
                if (entry.getGuests().equals(Collections.singleton(guest))) {
                    abandoned.add(entry);
                } else {
                    entry.owners.removeIf(owner -> owner.guest == guest);
                }
            }
            hadFilters = replaceFilters(guest, Collections.emptySet());
        }
        uninstall(abandoned);
        if (hadFilters) {
            try {
                applyFilters();
            } catch (GuestException e) {
                // The program has ended.
            }
        }
        return abandoned.size();
    }

    private void uninstall(Collection<SharedBreakpoints.Entry> entries) {
        for (SharedBreakpoints.Entry entry : entries) {
            synchronized (session.lock) {
                breakpoints.remove(entry);
            }
            removeInstalled(entry.getId());
        }
        tellRemoved(entries);
    }

    private void removeInstalled(int breakpointId) {
        IBreakpoint installed = findInstalled(breakpointId);
        if (installed != null) {
            session.context.getBreakpointManager().removeBreakpoint(installed);
        }
    }

    /**
     * Makes the primary client remove breakpoints of guests, as far as it knows them.
     */
    private void tellRemoved(Collection<SharedBreakpoints.Entry> entries) {
        Set<SharedBreakpoints.SourceBreakpoints> sources = new LinkedHashSet<>();
        for (SharedBreakpoints.Entry entry : entries) {
            synchronized (session.lock) {
                if (!entry.isAnnounced()) {
                    continue;
                }
                breakpoints.retract(entry);
            }
            if (sources.add(entry.source)) {
                leaveLinesToClient(entry.source);
            }
            tellRemoved(entry.getClientId());
        }
        for (SharedBreakpoints.SourceBreakpoints source : sources) {
            // The event about a removed breakpoint has no source, so it can't tell the client which change that was.
            Types.Source clientSource;
            synchronized (session.lock) {
                clientSource = breakpoints.describeSource(source);
            }
            session.tellPrimary(new Events.LoadedSourceEvent("changed", clientSource));
        }
    }

    private void tellRemoved(int clientId) {
        if (clientId != SharedBreakpoints.NO_ID) {
            session.tellPrimary(new Events.BreakpointEvent("removed", new Types.Breakpoint(clientId, false)));
        }
    }

    /**
     * Makes the primary client show the breakpoints of a file where it has moved them when the file was changed. As soon as there is one more or
     * less, it would put them back to the lines that it was told last.
     */
    private void leaveLinesToClient(SharedBreakpoints.SourceBreakpoints source) {
        SourceText text = readText(source);
        Map<Integer, String> moved;
        synchronized (session.lock) {
            moved = source.takeMoved(text);
        }
        moved.forEach((id, message) -> session.tellPrimary(new UnplacedBreakpointEvent(id, isVerified(findInstalled(id)), message)));
    }

    Object list(Guest viewer) {
        List<SharedTypes.BreakpointInfo> infos = new ArrayList<>();
        Map<String, Object> body = new LinkedHashMap<>();
        synchronized (session.lock) {
            for (SharedBreakpoints.SourceBreakpoints source : breakpoints.getSources()) {
                source.getUserBreakpoints().forEach(breakpoint -> infos.add(describe(breakpoint)));
            }
            breakpoints.getEntries().forEach(entry -> infos.add(describe(entry, viewer)));
            infos.sort(Comparator.comparing((SharedTypes.BreakpointInfo info) -> info.path, Comparator.nullsLast(Comparator.naturalOrder()))
                    .thenComparing(info -> info.line));

            Map<String, Object> filters = new LinkedHashMap<>();
            filters.put("user", primaryFilters);
            filters.put("mcp", getGuestFilters());
            body.put("breakpoints", infos);
            body.put("exceptionFilters", filters);
            body.put("removedByUser", breakpoints.getRemovedByUser(viewer));
        }
        return body;
    }

    private SharedTypes.BreakpointInfo describe(SharedBreakpoints.UserBreakpoint breakpoint) {
        SharedTypes.BreakpointInfo info = describe(breakpoint.source, breakpoint.result, breakpoint.requestedLine, breakpoint.settings);
        info.owner = "user";
        return info;
    }

    private SharedTypes.BreakpointInfo describe(SharedBreakpoints.Entry entry, Guest viewer) {
        SharedTypes.BreakpointInfo info = describe(entry.source, entry.toClientBreakpoint(), entry.getRequestedLine(), entry.getSettings());
        info.owner = "mcp";
        info.label = entry.getLabel();
        info.mine = entry.getGuests().contains(viewer);
        return info;
    }

    private SharedTypes.BreakpointInfo describe(SharedBreakpoints.SourceBreakpoints source, Types.Breakpoint breakpoint, int requestedLine,
            SharedBreakpoints.Settings settings) {
        SharedTypes.BreakpointInfo info = new SharedTypes.BreakpointInfo();
        info.id = breakpoint.id;
        info.path = toFilePath(source.getPath());
        info.line = toGuestLine(breakpoint.line);
        info.requestedLine = requestedLine == breakpoint.line ? null : (Integer) toGuestLine(requestedLine);
        IBreakpoint installed = findInstalled(breakpoint.id);
        info.verified = isVerified(installed);
        info.state = isActive(installed) ? "active" : "pending";
        info.condition = settings.condition;
        info.hitCount = StringUtils.isNumeric(settings.hitCondition) ? Integer.valueOf(settings.hitCondition) : null;
        info.logMessage = settings.logMessage;
        return info;
    }

    private static boolean isVerified(IBreakpoint breakpoint) {
        return breakpoint != null && Boolean.TRUE.equals(breakpoint.getProperty("verified"));
    }

    /** Whether the class with the breakpoint is loaded, so that the program can stop there. */
    private static boolean isActive(IBreakpoint breakpoint) {
        if (breakpoint == null) {
            return false;
        }
        for (EventRequest request : breakpoint.requests().toArray(new EventRequest[0])) {
            if (request instanceof BreakpointRequest) {
                return true;
            }
        }
        return false;
    }

    private IBreakpoint findInstalled(int breakpointId) {
        for (IBreakpoint breakpoint : session.context.getBreakpointManager().getBreakpoints()) {
            if (Integer.valueOf(breakpointId).equals(breakpoint.getProperty("id"))) {
                return breakpoint;
            }
        }
        return null;
    }

    private int toGuestLine(int line) {
        return AdapterUtils.convertLineNumber(line, session.context.isClientLinesStartAt1(), true);
    }

    // ----------------------------------------------------------------------------------------------------------- sources

    /**
     * Gets the file that a path of the primary client means. Such a path can also be a URI.
     */
    static String toFilePath(String clientPath) {
        return StringUtils.startsWith(clientPath, "file:") ? StringUtils.defaultString(AdapterUtils.toPath(clientPath), clientPath) : clientPath;
    }

    /** Whether it is something like a class file in a library, which only the editor can show. */
    private static boolean isVirtual(String file) {
        // One letter before the colon is a drive.
        return file.matches("[a-zA-Z][a-zA-Z0-9+.-]+:.*");
    }

    private JsonObject createSource(String path) throws GuestException {
        String file = toFilePath(path);
        String name;
        if (isVirtual(file)) {
            name = StringUtils.substringAfterLast(StringUtils.substringBefore(file, "?"), "/");
        } else {
            try {
                Path realPath = Paths.get(file);
                if (!realPath.isAbsolute()) {
                    throw new GuestException(GuestException.INVALID_REQUEST, String.format("'path' must be the full path of a file, not '%s'.", path));
                }
                // The debug adapter and the editor see two files if the path is spelled in two ways.
                realPath = findKnownPath(realPath.toRealPath(LinkOption.NOFOLLOW_LINKS));
                file = realPath.toString();
                name = realPath.getFileName().toString();
            } catch (IOException | InvalidPathException e) {
                throw new GuestException(GuestException.INVALID_REQUEST, String.format("There is no file '%s'.", path), e);
            }
        }
        JsonObject source = new JsonObject();
        source.addProperty("name", name);
        source.addProperty("path", file);
        return source;
    }

    /**
     * Finds the path under which a file with breakpoints is known already. The user may have opened its folder through a link.
     */
    private Path findKnownPath(Path file) {
        List<SharedBreakpoints.SourceBreakpoints> sources;
        synchronized (session.lock) {
            sources = breakpoints.getSources();
        }
        for (SharedBreakpoints.SourceBreakpoints source : sources) {
            String knownFile = toFilePath(source.getPath());
            try {
                if (!isVirtual(knownFile) && Files.isSameFile(file, Paths.get(knownFile))) {
                    return Paths.get(knownFile);
                }
            } catch (IOException | InvalidPathException e) {
                // It was deleted.
            }
        }
        return file;
    }

    private SharedBreakpoints.SourceBreakpoints findSource(JsonObject source) {
        String key = createKey(source);
        synchronized (session.lock) {
            return breakpoints.getOrCreateSource(key, source);
        }
    }

    /**
     * Identifies the file of a source, no matter how the path is spelled.
     */
    private String createKey(JsonObject source) {
        String path = AdapterUtils.decodeURIComponent(getAdapterPath(source));
        // Two classes in a library can have names that only differ in case.
        boolean isFile = path.startsWith("file:") || !isVirtual(path);
        return isFile && AdapterUtils.isWindows() ? path.toLowerCase(Locale.ROOT) : path;
    }

    private String getAdapterPath(JsonObject source) {
        return SetBreakpointsRequestHandler.normalizeSourcePath(JsonUtils.fromJson(source, Types.Source.class), session.context);
    }

    private SourceText readText(SharedBreakpoints.SourceBreakpoints source) {
        String file = toFilePath(source.getPath());
        SourceText text = isVirtual(file) ? null : SourceText.read(file, session.context.isClientLinesStartAt1() ? 1 : 0);
        synchronized (session.lock) {
            return source.keepText(text);
        }
    }

    // --------------------------------------------------------------------------------------------------- primary client

    /**
     * Notes who the primary client is.
     */
    void setPrimaryClient(String clientId) {
        // Of a client that doesn't adopt the breakpoints, nobody knows what it would do when it is told about one.
        primaryAdoptsBreakpoints = "vscode".equals(clientId);
    }

    /**
     * Makes the user see a breakpoint of a guest.
     */
    private void announce(SharedBreakpoints.Entry entry) {
        String file = toFilePath(entry.source.getPath());
        if (!primaryAdoptsBreakpoints || isVirtual(file)) {
            session.tellUser(String.format("Breakpoint at %s:%d. %s.", file, toGuestLine(entry.getLine()), entry));
            return;
        }
        leaveLinesToClient(entry.source);
        Types.Breakpoint breakpoint;
        synchronized (session.lock) {
            breakpoint = entry.toClientBreakpoint();
            breakpoint.source = breakpoints.announce(entry);
        }
        session.tellPrimary(new Events.BreakpointEvent("new", breakpoint));
    }

    /**
     * Takes all breakpoints of guests away from the primary client, because the session ends. It would keep them for the next one.
     */
    void retractAll() {
        List<Integer> ids;
        synchronized (session.lock) {
            ids = breakpoints.retractAll();
        }
        ids.forEach(this::tellRemoved);
    }

    /**
     * Completes an event for the primary client, which replaces what it knew about a breakpoint.
     */
    void beforeEvent(Events.BreakpointEvent event) {
        synchronized (session.lock) {
            SharedBreakpoints.Entry entry = event.breakpoint == null ? null : breakpoints.findEntry(event.breakpoint.id);
            if (entry != null) {
                event.breakpoint.message = entry.toString();
            }
        }
    }

    /**
     * Notes that the primary client has sent breakpoints. The request may have to wait until an evaluation of a guest ends, and the user can
     * save the file in the meantime.
     */
    void noteArrival(Messages.Request request) {
        if (!hasBreakpoints(request)) {
            return;
        }
        SourceText text = readText(findSource(request.arguments.getAsJsonObject("source")));
        synchronized (session.lock) {
            arrivedTexts.put(request, text);
        }
    }

    private boolean hasBreakpoints(Messages.Request request) {
        JsonObject arguments = request.arguments;
        return arguments != null && arguments.has("source") && arguments.has("breakpoints")
                && StringUtils.isNotBlank(getAdapterPath(arguments.getAsJsonObject("source")));
    }

    /**
     * Completes the breakpoints that the primary client wants with those of guests.
     *
     * @return the request for the debug adapter, which is the same object if guests have no part in it
     */
    Messages.Request mergePrimaryBreakpoints(Messages.Request request) {
        pendingChange = null;
        committedChange = null;
        if (!hasBreakpoints(request)) {
            return request;
        }

        JsonObject arguments = request.arguments;
        JsonObject clientSource = arguments.getAsJsonObject("source");
        List<JsonObject> list = new ArrayList<>();
        for (JsonElement breakpoint : arguments.getAsJsonArray("breakpoints")) {
            list.add(breakpoint.getAsJsonObject());
        }
        SharedBreakpoints.SourceBreakpoints source = findSource(clientSource);
        SharedBreakpoints.Change change;
        synchronized (session.lock) {
            if (clientSource.has("path")) {
                source.setPath(clientSource.get("path").getAsString());
            }
            SourceText text = arrivedTexts.remove(request);
            change = source.planPrimaryList(list, breakpoints.getKnownRevision(clientSource), JsonUtils.getBoolean(arguments, "sourceModified", false), text);
        }
        pendingChange = change;
        // Otherwise a breakpoint of the user in the same place would be the same one for the debug adapter, and get the guest's hit count.
        change.getDropped().forEach(entry -> removeInstalled(entry.getId()));
        change.getMoving().forEach(entry -> removeInstalled(entry.getId()));
        if (!change.hasPartOfGuests() && getAdapterPath(clientSource).equals(getAdapterPath(source.source))) {
            return request;
        }
        JsonObject merged = arguments.deepCopy();
        merged.add("source", source.source);
        merged.add("breakpoints", change.getBreakpoints());
        return new Messages.Request(request.seq, request.command, merged);
    }

    /**
     * Takes note of what the debug adapter did, and reduces the answer to what the primary client asked for.
     */
    void commitPrimaryBreakpoints(Messages.Response response) {
        SharedBreakpoints.Change change = pendingChange;
        pendingChange = null;
        if (change == null || !response.success || !(response.body instanceof Responses.SetBreakpointsResponseBody)) {
            return;
        }

        Responses.SetBreakpointsResponseBody body = (Responses.SetBreakpointsResponseBody) response.body;
        List<Integer> removedIds;
        synchronized (session.lock) {
            body.breakpoints = change.commit(body.breakpoints, breakpoints.getLastRevision());
            removedIds = change.takeRemovedBeforeAnswer(body.breakpoints);
            for (SharedBreakpoints.Entry entry : change.getDropped()) {
                SharedTypes.BreakpointInfo info = describe(entry, null);
                info.mine = true;
                breakpoints.rememberRemovedByUser(entry, info);
            }
        }
        change.getLeftovers().forEach(this::removeInstalled);
        removedIds.forEach(this::tellRemoved);
        committedChange = change;
    }

    /**
     * Tells the primary client what else has changed. It is called after the client got the answer, because that has the ids of the breakpoints.
     */
    void tellPrimaryOfChanges() {
        SharedBreakpoints.Change change = committedChange;
        committedChange = null;
        if (change == null) {
            return;
        }
        tellRemoved(change.getRetracted());
        for (SharedBreakpoints.Entry entry : change.getMoved()) {
            tellRemoved(entry.getClientId());
            announce(entry);
        }
        if (!isListWaiting(change.getSource())) {
            change.getRestored().forEach(breakpoint -> restore(change.getSource(), breakpoint));
        }
    }

    /** Whether the primary client has sent the breakpoints of a source again. */
    private boolean isListWaiting(SharedBreakpoints.SourceBreakpoints source) {
        List<Messages.Request> requests;
        synchronized (session.lock) {
            requests = new ArrayList<>(arrivedTexts.keySet());
        }
        return requests.stream().anyMatch(request -> findSource(request.arguments.getAsJsonObject("source")) == source);
    }

    /**
     * Makes sure that the primary client has a breakpoint of the user once, whether it has removed it or not.
     */
    private void restore(SharedBreakpoints.SourceBreakpoints source, Types.Breakpoint breakpoint) {
        tellRemoved(breakpoint.id);
        Types.Breakpoint restored = new Types.Breakpoint(breakpoint.id, breakpoint.verified, breakpoint.line, breakpoint.message);
        synchronized (session.lock) {
            restored.source = breakpoints.describeSource(source);
        }
        session.tellPrimary(new Events.BreakpointEvent("new", restored));
    }

    // ------------------------------------------------------------------------------------------------ exception breakpoints

    Object setFilters(Guest guest, GuestArguments arguments) throws GuestException {
        Set<String> filters = new LinkedHashSet<>();
        if (arguments.getBoolean("caught", false)) {
            filters.add(CAUGHT);
        }
        if (arguments.getBoolean("uncaught", false)) {
            filters.add(UNCAUGHT);
        }

        Set<String> before;
        Set<String> after;
        Map<String, Object> body = new LinkedHashMap<>();
        synchronized (session.lock) {
            before = getEffectiveFilters();
            replaceFilters(guest, filters);
            after = getEffectiveFilters();
            body.put("effective", after);
            body.put("user", primaryFilters);
            body.put("mcp", getGuestFilters());
        }
        if (!before.equals(after)) {
            applyFilters();
            session.tellUser(String.format("%s changed the exception breakpoints for this session. The program now stops at: %s.", guest.getName(),
                    after.isEmpty() ? "no exceptions" : String.join(" and ", after) + " exceptions"));
        }
        return body;
    }

    /**
     * Notes which filters a guest wants from now on. The caller holds the lock.
     *
     * @return whether it had any before
     */
    private boolean replaceFilters(Guest guest, Set<String> filters) {
        Set<String> former = guestFilters.remove(guest);
        if (!filters.isEmpty()) {
            guestFilters.put(guest, filters);
        }
        if (former != null) {
            former.stream().filter(filter -> !filters.contains(filter)).forEach(filter -> formerFilterOwners.put(filter, guest));
        }
        return former != null;
    }

    private void applyFilters() throws GuestException {
        JsonObject arguments = new JsonObject();
        synchronized (session.lock) {
            arguments.add("filters", toJsonArray(getEffectiveFilters()));
        }
        session.adapter.call(Command.SETEXCEPTIONBREAKPOINTS, arguments, GuestException.INTERNAL_ERROR);
    }

    private Set<String> getGuestFilters() {
        Set<String> filters = new LinkedHashSet<>();
        guestFilters.values().forEach(filters::addAll);
        return filters;
    }

    private Set<String> getEffectiveFilters() {
        Set<String> filters = new LinkedHashSet<>(primaryFilters);
        filters.addAll(getGuestFilters());
        return filters;
    }

    private static JsonArray toJsonArray(Collection<String> strings) {
        JsonArray array = new JsonArray();
        strings.forEach(array::add);
        return array;
    }

    /**
     * Completes the exception filters that the primary client wants with those of guests.
     *
     * @return the request for the debug adapter, which is the same object if guests have no part in it
     */
    Messages.Request mergePrimaryFilters(Messages.Request request) {
        JsonElement filters = request.arguments == null ? null : request.arguments.get("filters");
        synchronized (session.lock) {
            // If one of these arrives late, it is the user who wanted it.
            formerFilterOwners.keySet().removeAll(primaryFilters);
            primaryFilters = new LinkedHashSet<>();
            if (filters != null && filters.isJsonArray()) {
                primaryFilters.addAll(Arrays.asList(JsonUtils.fromJson(filters, String[].class)));
            }
            if (primaryFilters.containsAll(getGuestFilters())) {
                return request;
            }
            JsonObject merged = request.arguments == null ? new JsonObject() : request.arguments.deepCopy();
            merged.add("filters", toJsonArray(getEffectiveFilters()));
            return new Messages.Request(request.seq, request.command, merged);
        }
    }

    // --------------------------------------------------------------------------------------------- who caused a stop

    /**
     * Finds the guests because of whom the program stops at an exception. It is empty if the user wants that too. The caller holds the lock.
     */
    Set<Guest> findGuestsForException(boolean isUncaught) {
        String filter = isUncaught ? UNCAUGHT : CAUGHT;
        Set<Guest> guests = new LinkedHashSet<>();
        if (!primaryFilters.contains(filter)) {
            guestFilters.forEach((guest, filters) -> {
                if (filters.contains(filter)) {
                    guests.add(guest);
                }
            });
            if (guests.isEmpty() && formerFilterOwners.containsKey(filter)) {
                guests.add(formerFilterOwners.get(filter));
            }
        }
        return guests;
    }

    /**
     * Finds the guests that set all of the given breakpoints. It is empty if one of them is the user's. The caller holds the lock.
     */
    Set<Guest> findGuestsForBreakpoints(int[] breakpointIds) {
        Set<Guest> guests = new LinkedHashSet<>();
        for (int breakpointId : breakpointIds) {
            Set<Guest> owners = breakpoints.findGuests(breakpointId);
            if (owners.isEmpty()) {
                return owners;
            }
            guests.addAll(owners);
        }
        return guests;
    }

    /**
     * Finds the agent that set one of the given breakpoints, or null. The caller holds the lock.
     */
    String findLabel(int[] breakpointIds) {
        for (int breakpointId : breakpointIds) {
            SharedBreakpoints.Entry entry = breakpoints.findEntry(breakpointId);
            if (entry != null && entry.getLabel() != null) {
                return entry.getLabel();
            }
        }
        return null;
    }

    /** Describes a breakpoint again, but leaves the line to the client. */
    private static final class UnplacedBreakpointEvent extends Events.DebugEvent {
        public final String reason = "changed";
        public final Map<String, Object> breakpoint = new LinkedHashMap<>();

        private UnplacedBreakpointEvent(int id, boolean verified, String message) {
            super("breakpoint");
            breakpoint.put("id", id);
            breakpoint.put("verified", verified);
            breakpoint.put("message", message);
        }
    }

    /** The answer to a guest that set a breakpoint. */
    static final class SetResult {
        final SharedTypes.BreakpointInfo breakpoint;
        /** There was one with the same settings. */
        final boolean alreadySet;

        private SetResult(SharedTypes.BreakpointInfo breakpoint, boolean alreadySet) {
            this.breakpoint = breakpoint;
            this.alreadySet = alreadySet;
        }
    }
}
