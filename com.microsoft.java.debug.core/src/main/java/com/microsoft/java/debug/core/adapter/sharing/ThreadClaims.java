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

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Which agent works on which thread. Several agents often share one guest connection, so a claim is held by whoever knows
 * its id.
 *
 * <p>It is guarded by the lock of the session.</p>
 */
final class ThreadClaims {
    private static final int MAX_REMEMBERED = 100;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final Map<Long, Claim> claimsByThread = new HashMap<>();
    /** Why a claim is gone, to tell its holder. */
    private final Map<String, String> endedClaims = new LinkedHashMap<String, String>() {
        private static final long serialVersionUID = 1L;

        @Override
        protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
            return size() > MAX_REMEMBERED;
        }
    };

    Claim add(Guest guest, long threadId, String label, long ttlMillis, long now) {
        Claim claim = new Claim(guest, threadId, label, ttlMillis);
        claim.touch(now);
        claimsByThread.put(threadId, claim);
        return claim;
    }

    Claim get(long threadId) {
        return claimsByThread.get(threadId);
    }

    Claim find(String claimId) {
        for (Claim claim : claimsByThread.values()) {
            if (claim.id.equals(claimId)) {
                return claim;
            }
        }
        return null;
    }

    /**
     * Ends the claim on a thread, if there is one.
     */
    Claim remove(long threadId, String reason) {
        Claim claim = claimsByThread.remove(threadId);
        if (claim != null) {
            endedClaims.put(claim.id, reason);
        }
        return claim;
    }

    List<Claim> removeAll(Guest guest, String reason) {
        List<Claim> removed = new ArrayList<>();
        for (Claim claim : new ArrayList<>(claimsByThread.values())) {
            if (claim.guest == guest) {
                removed.add(remove(claim.threadId, reason));
            }
        }
        return removed;
    }

    void removeAll(String reason) {
        removeAllExcept(null, reason);
    }

    /**
     * Ends all claims but the one on a certain thread.
     *
     * @param exceptThreadId that thread, or null if there is none
     */
    void removeAllExcept(Long exceptThreadId, String reason) {
        for (Long threadId : new ArrayList<>(claimsByThread.keySet())) {
            if (!threadId.equals(exceptThreadId)) {
                remove(threadId, reason);
            }
        }
    }

    /**
     * Whether somebody else than the holder of the given claim has claimed the thread.
     */
    boolean isClaimedByOther(long threadId, String claimId) {
        Claim claim = claimsByThread.get(threadId);
        return claim != null && !claim.id.equals(claimId);
    }

    String whyEnded(String claimId) {
        return endedClaims.get(claimId);
    }

    static final class Claim {
        final String id;
        final Guest guest;
        final long threadId;
        final String label;
        final long ttlMillis;
        private long expiresAt;
        private int unfinishedUses;

        private Claim(Guest guest, long threadId, String label, long ttlMillis) {
            this.id = String.format("claim-%08x", RANDOM.nextInt());
            this.guest = guest;
            this.threadId = threadId;
            this.label = label;
            this.ttlMillis = ttlMillis;
        }

        /** Every use of a claim makes it last longer. */
        void touch(long now) {
            expiresAt = now + ttlMillis;
        }

        /**
         * Notes that something has begun that takes a while, for example that its holder waits for a stop. The claim does not expire until then.
         */
        void useStarted() {
            unfinishedUses++;
        }

        void useEnded(long now) {
            unfinishedUses--;
            touch(now);
        }

        long millisLeft(long now) {
            return unfinishedUses > 0 ? ttlMillis : Math.max(0, expiresAt - now);
        }
    }
}
