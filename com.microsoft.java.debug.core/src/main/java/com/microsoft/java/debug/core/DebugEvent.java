/*******************************************************************************
* Copyright (c) 2017 Microsoft Corporation and others.
* All rights reserved. This program and the accompanying materials
* are made available under the terms of the Eclipse Public License v1.0
* which accompanies this distribution, and is available at
* http://www.eclipse.org/legal/epl-v10.html
*
* Contributors:
*     Microsoft Corporation - initial API and implementation
*******************************************************************************/

package com.microsoft.java.debug.core;

import com.sun.jdi.event.Event;
import com.sun.jdi.event.EventSet;

public class DebugEvent {
    public Event event = null;
    public EventSet eventSet = null;
    public boolean shouldResume = true;
    /**
     * Is called after everybody has seen all events of the set, but before the set is resumed. It is for whoever has to know what the other events
     * led to. Null if nobody has.
     */
    public Runnable afterEventSet = null;
}
