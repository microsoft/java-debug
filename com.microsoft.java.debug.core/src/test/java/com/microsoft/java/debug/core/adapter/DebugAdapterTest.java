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

package com.microsoft.java.debug.core.adapter;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.util.concurrent.TimeUnit;

import io.reactivex.Observable;
import org.easymock.EasyMock;
import org.junit.Test;

import com.microsoft.java.debug.core.protocol.IProtocolServer;
import com.microsoft.java.debug.core.protocol.Messages.Request;
import com.microsoft.java.debug.core.protocol.Messages.Response;

public class DebugAdapterTest {

    @Test
    public void dispatchesRequestWhoseArgumentsAreNull() throws Exception {
        IHotCodeReplaceProvider hcrProvider = EasyMock.createNiceMock(IHotCodeReplaceProvider.class);
        EasyMock.expect(hcrProvider.getEventHub()).andStubReturn(Observable.empty());
        EasyMock.replay(hcrProvider);
        ProviderContext providers = new ProviderContext();
        providers.registerProvider(IHotCodeReplaceProvider.class, hcrProvider);
        DebugAdapter adapter = new DebugAdapter(EasyMock.createNiceMock(IProtocolServer.class), providers);

        Response response = adapter.dispatchRequest(new Request(1, "initialize", null)).get(5, TimeUnit.SECONDS);

        assertTrue(response.success);
        assertNotNull("initialize should answer with the adapter's capabilities", response.body);
    }
}
