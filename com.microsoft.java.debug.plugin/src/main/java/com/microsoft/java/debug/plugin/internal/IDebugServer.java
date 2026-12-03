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

package com.microsoft.java.debug.plugin.internal;

import java.io.IOException;
import java.util.Map;

public interface IDebugServer {
    Map<String, Object> startDebugSession() throws IOException;

    int startLegacyLoopbackSession() throws IOException;

    int getPort();

    void start();

    void stop();
}