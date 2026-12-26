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

package com.microsoft.java.debug.plugin.internal;

import com.microsoft.java.debug.core.adapter.sharing.GuestException;

/**
 * A request to the {@link McpEndpoint} failed for a reason that has nothing to do with a debug session. It has one of the codes below, and
 * sometimes a list that helps the client to do better.
 */
final class McpException extends GuestException {
    static final String UNSUPPORTED_VERSION = "unsupportedVersion";
    static final String NO_SUCH_SESSION = "noSuchSession";
    static final String NO_SUCH_PROJECT = "noSuchProject";
    static final String CANCELLED = "cancelled";
    /** It has the list "candidates". */
    static final String AMBIGUOUS = "ambiguous";
    /** It has the list "problems". */
    static final String BUILD_FAILED = "buildFailed";

    private static final long serialVersionUID = 1L;

    private final String listName;
    private final transient Object list;

    McpException(String code, String message) {
        this(code, message, null, null);
    }

    McpException(String code, String message, String listName, Object list) {
        super(code, message);
        this.listName = listName;
        this.list = list;
    }

    String getListName() {
        return listName;
    }

    Object getList() {
        return list;
    }
}
