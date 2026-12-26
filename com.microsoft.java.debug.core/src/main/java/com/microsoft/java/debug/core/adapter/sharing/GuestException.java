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

/**
 * A guest's request could not be carried out. The message is a sentence for a person, the code is for a program.
 */
public class GuestException extends Exception {
    public static final String INVALID_REQUEST = "invalidRequest";
    public static final String SESSION_STARTING = "sessionStarting";
    public static final String SESSION_ENDED = "sessionEnded";
    public static final String NOT_INSPECTABLE = "notInspectable";
    public static final String NO_SUCH_THREAD = "noSuchThread";
    public static final String THREAD_RUNNING = "threadRunning";
    public static final String THREAD_BUSY = "threadBusy";
    public static final String CLAIMED = "claimed";
    public static final String NO_SUCH_CLAIM = "noSuchClaim";
    public static final String STALE_HANDLE = "staleHandle";
    public static final String STALE_STOP = "staleStop";
    public static final String NO_SUCH_FRAME = "noSuchFrame";
    public static final String NO_SUCH_BREAKPOINT = "noSuchBreakpoint";
    public static final String BREAKPOINT_CONFLICT = "breakpointConflict";
    public static final String BREAKPOINT_INVALID = "breakpointInvalid";
    public static final String EVALUATION_FAILED = "evaluationFailed";
    public static final String TIMEOUT = "timeout";
    public static final String BUSY = "busy";
    public static final String LAUNCH_FAILED = "launchFailed";
    public static final String ATTACH_FAILED = "attachFailed";
    public static final String NOT_ALLOWED = "notAllowed";
    public static final String INTERNAL_ERROR = "internalError";

    private static final long serialVersionUID = 1L;

    private final String code;

    /**
     * Constructor.
     * @param code one of the constants of this class, or another code that the guest understands
     * @param message what went wrong and, if possible, what to do about it
     */
    public GuestException(String code, String message) {
        super(message);
        this.code = code;
    }

    public GuestException(String code, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
    }

    public String getCode() {
        return code;
    }
}
