/*******************************************************************************
 * Copyright (c) 2017-2022 Microsoft Corporation and others.
 * All rights reserved. This program and the accompanying materials
 * are made available under the terms of the Eclipse Public License v1.0
 * which accompanies this distribution, and is available at
 * http://www.eclipse.org/legal/epl-v10.html
 *
 * Contributors:
 *     Microsoft Corporation - initial API and implementation
 *******************************************************************************/

package com.microsoft.java.debug.core.adapter;

import java.util.HashMap;
import java.util.Map;

import com.microsoft.java.debug.core.adapter.variables.StackFrameReference;
import com.sun.jdi.IncompatibleThreadStateException;
import com.sun.jdi.ObjectCollectedException;
import com.sun.jdi.StackFrame;
import com.sun.jdi.ThreadReference;

public class StackFrameManager implements IStackFrameManager {
    private Map<Long, StackFrame[]> threadStackFrameMap = new HashMap<>();

    @Override
    public synchronized StackFrame getStackFrame(StackFrameReference ref) {
        ThreadReference thread = ref.getThread();
        int depth = ref.getDepth();
        StackFrame[] frames = threadStackFrameMap.get(thread.uniqueID());
        if (frames == null || frames.length <= depth || frames[depth] == null) {
            // A stack trace request from the top drops the cached frames and loads only as many as it needs. A caller that got
            // the reference from an earlier, deeper request can still ask for a frame that is no longer cached.
            frames = loadStackFrames(thread, depth + 1);
        }
        return frames == null ? null : frames[depth];
    }

    /**
     * Caches the given number of frames, or returns null if the thread is running or its stack is not that deep.
     */
    private StackFrame[] loadStackFrames(ThreadReference thread, int length) {
        try {
            StackFrame[] frames = thread.frames(0, length).toArray(new StackFrame[0]);
            threadStackFrameMap.put(thread.uniqueID(), frames);
            return frames;
        } catch (IncompatibleThreadStateException | IndexOutOfBoundsException | ObjectCollectedException e) {
            return null;
        }
    }

    @Override
    public synchronized StackFrame[] reloadStackFrames(ThreadReference thread) {
        return reloadStackFrames(thread, true);
    }

    @Override
    public synchronized StackFrame[] reloadStackFrames(ThreadReference thread, boolean force) {
        return threadStackFrameMap.compute(thread.uniqueID(), (key, old) -> {
            try {
                if (old == null || old.length == 0) {
                    if (force) {
                        return thread.frames().toArray(new StackFrame[0]);
                    } else {
                        return new StackFrame[0];
                    }
                } else {
                    return thread.frames(0, old.length).toArray(new StackFrame[0]);
                }
            } catch (IncompatibleThreadStateException e) {
                return new StackFrame[0];
            }
        });
    }

    @Override
    public synchronized StackFrame[] reloadStackFrames(ThreadReference thread, int start, int length) {
        long threadId = thread.uniqueID();
        StackFrame[] old = threadStackFrameMap.get(threadId);
        try {
            StackFrame[] newFrames = thread.frames(start, length).toArray(new StackFrame[0]);
            if (start == 0 && (old == null || length == old.length)) {
                threadStackFrameMap.put(threadId, newFrames);
            } else {
                int oldLength = old == null ? 0 : old.length;
                StackFrame[] totalFrames = new StackFrame[Math.max(oldLength, start + length)];
                if (old != null) {
                    System.arraycopy(old, 0, totalFrames, 0, oldLength);
                }
                System.arraycopy(newFrames, 0, totalFrames, start, length);
                threadStackFrameMap.put(threadId, totalFrames);
            }

            return newFrames;
        } catch (IncompatibleThreadStateException | IndexOutOfBoundsException  e) {
            return new StackFrame[0];
        }
    }

    @Override
    public synchronized void clearStackFrames(ThreadReference thread) {
        threadStackFrameMap.remove(thread.uniqueID());
    }

    @Override
    public synchronized void clearStackFrames() {
        threadStackFrameMap.clear();
    }
}
