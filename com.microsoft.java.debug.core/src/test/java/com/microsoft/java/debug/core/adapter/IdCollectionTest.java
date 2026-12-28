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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

public class IdCollectionTest {
    @Test
    public void idIsNeverUsedForAnotherObject() {
        IdCollection<String> collection = new IdCollection<>();
        int first = collection.create("first");
        assertEquals(first, collection.create("first"));
        assertEquals("first", collection.get(first));

        collection.reset();
        assertNull(collection.get(first));
        int second = collection.create("second");
        assertNotEquals("Somebody may still know the old id", first, second);
        assertNull(collection.get(first));
        assertEquals("second", collection.get(second));
    }
}
