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

package com.microsoft.java.debug.mcp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class ThreadToolsTest extends ToolTestBase {
    private static final String NEXT_STOP = "{'outcome':'stopped','stop':" + STOP + ",'stoppedThreads':[" + STOP + "]}";

    @Test
    public void testWaitForStop() throws Exception {
        endpoint.answer("waitForStop", NEXT_STOP);
        String report = call("wait_for_stop", "");
        assertTrue(report, report.startsWith("Thread 28 \"worker-counter\" stopped at breakpoint 3 (set by an agent of this conversation).\nSession 7-1, stopId 5.\n"));
        assertRequest("{'sessionId':'7-1','afterStopId':0,'timeoutMs':30000}", getRequest("waitForStop"));
        call("wait_for_stop", "'threadId':28,'afterStopId':4,'timeoutSeconds':500,'claimId':'c1'");
        assertRequest("{'sessionId':'7-1','threadId':28,'afterStopId':4,'timeoutMs':100000,'claimId':'c1'}", endpoint.getRequests("waitForStop").get(1));
    }

    @Test
    public void testNobodyStops() throws Exception {
        endpoint.answer("waitForStop", "{'outcome':'timeout','stoppedThreads':[]}");
        assertEquals("There was no new stop within 5 s. The program is still running.\n"
                + "Next: wait_for_stop with afterStopId=0 goes on waiting, pause stops a thread where it is now, and get_output shows what was printed.",
                call("wait_for_stop", "'timeoutSeconds':5"));
        endpoint.answer("waitForStop", "{'outcome':'timeout','stoppedThreads':[" + OTHER_STOP + "]}");
        assertEquals("There was no new stop of thread 28. The program is still running.\n"
                + "Stopped threads:\n- 29 \"worker-mailer\": stopped after a step by the user, stopId 4, Counter.run() at " + source + ":7\n"
                + "Next: wait_for_stop with afterStopId=4, threadId=28, claimId=c1 goes on waiting, pause stops a thread where it is now, and get_output shows "
                + "what was printed.",
                call("wait_for_stop", "'timeoutSeconds':0,'threadId':28,'afterStopId':4,'claimId':'c1'"));
    }

    @Test
    public void testNobodyCanStop() throws Exception {
        endpoint.answer("waitForStop", "{'outcome':'timeout','stoppedThreads':[" + STOP + "]}");
        String text = call("wait_for_stop", "'afterStopId':5,'threadId':28");
        assertContains(text, "There was no new stop of thread 28 within 30 s. The thread is still stopped, so it has to be continued first.\n"
                + "Stopped threads:\n- 28 ");
        assertFalse(text, text.contains("Next:"));
        assertContains(call("wait_for_stop", "'afterStopId':5"), "The program is still running.");
        endpoint.answer("waitForStop", "{'outcome':'timeout','stoppedThreads':[" + STOP.replace("'allThreadsStopped':false", "'allThreadsStopped':true") + "]}");
        assertContains(call("wait_for_stop", "'afterStopId':5"), "All threads are still stopped, so they have to be continued first.\nStopped threads:\n- 28 ");
    }

    @Test
    public void testOnlyClaimedThreadsStop() throws Exception {
        endpoint.answer("waitForStop", "{'outcome':'timeout','stoppedThreads':[" + STOP + "," + OTHER_STOP + "]}");
        assertContains(call("wait_for_stop", "'afterStopId':4"), "The program is still running.\n"
                + "The newer stops below are in threads that an agent has claimed. If it is your claim, pass its claimId.\nStopped threads:\n- 28 ");
        for (String arguments : new String[] {"'afterStopId':5", "'afterStopId':4,'threadId':30"}) {
            String text = call("wait_for_stop", arguments);
            assertFalse(text, text.contains("claimed"));
        }
    }

    @Test
    public void testProgramOrThreadEnds() throws Exception {
        endpoint.answer("waitForStop", "{'outcome':'ended','stoppedThreads':[],'exitCode':0}");
        assertEquals("The program has ended with exit code 0.\nout| ok", call("wait_for_stop", ""));
        endpoint.answer("waitForStop", "{'outcome':'ended','stoppedThreads':[]}");
        assertEquals("The debug session has ended.\nout| ok", call("wait_for_stop", ""));
        endpoint.answer("waitForStop", "{'outcome':'threadEnded','stoppedThreads':[" + OTHER_STOP + "]}");
        assertContains(call("wait_for_stop", "'threadId':28"), "Thread 28 has ended.\nStopped threads:\n- 29 ");
    }

    @Test
    public void testContinue() throws Exception {
        endpoint.answer("continue", "{'allThreadsContinued':false,'afterStopId':4}");
        endpoint.answer("waitForStop", NEXT_STOP);
        String text = call("continue", "'threadId':28");
        assertTrue(text, text.startsWith("Thread 28 continues.\nThread 28 \"worker-counter\" stopped at breakpoint 3 (set by an agent of this conversation).\n"));
        assertRequest("{'sessionId':'7-1','threadId':28}", getRequest("continue"));
        // Any thread counts, and only stops after this one.
        assertRequest("{'sessionId':'7-1','afterStopId':4,'timeoutMs':30000}", getRequest("waitForStop"));
    }

    @Test
    public void testContinueWithClaim() throws Exception {
        endpoint.answer("continue", "{'allThreadsContinued':true,'afterStopId':4}");
        endpoint.answer("waitForStop", "{'outcome':'timeout','stoppedThreads':[]}");
        String text = call("continue", "'threadId':28,'claimId':'c1','waitSeconds':0");
        assertTrue(text, text.startsWith("All threads continue.\nThere was no new stop. The program is still running.\nNext: "));
        assertRequest("{'sessionId':'7-1','threadId':28,'claimId':'c1'}", getRequest("continue"));
        assertRequest("{'sessionId':'7-1','afterStopId':4,'timeoutMs':0,'claimId':'c1'}", getRequest("waitForStop"));
    }

    @Test
    public void testContinueFails() throws Exception {
        endpoint.fail("continue", "claimed", "Thread 28 is claimed by 'other'.");
        assertEquals("Thread 28 is claimed by 'other'.\nIf the claim is yours, pass its claimId. list_threads shows all claims.",
                callAndFail("continue", "'threadId':28"));
        assertEquals("The argument 'threadId' is missing. Id of the thread, from a stop report or list_threads.", callAndFail("continue", ""));
        assertEquals("'threadId' must be a whole number, not \"main\".", callAndFail("continue", "'threadId':'main'"));
    }

    @Test
    public void testStopThatNobodyHasSeen() throws Exception {
        for (String tool : new String[] {"continue", "step"}) {
            endpoint.answer(tool, "{'allThreadsContinued':false,'afterStopId':5}");
            endpoint.answer("waitForStop", "{'outcome':'timeout','stoppedThreads':[]}");
            call(tool, "'threadId':28,'stopId':5");
            assertRequest("{'sessionId':'7-1','threadId':28,'stopId':5}", getRequest(tool));
            int waits = endpoint.getRequests("waitForStop").size();
            endpoint.fail(tool, "staleStop", "Thread 28 is not at stop 5 any more. Look at stop 6 before you go on.");
            assertEquals("Thread 28 is not at stop 5 any more. Look at stop 6 before you go on.\n"
                    + "Call wait_for_stop with this threadId to get the report about the new stop. Then decide whether to continue it, and pass its stopId.",
                    callAndFail(tool, "'threadId':28,'stopId':5"));
            assertEquals(waits, endpoint.getRequests("waitForStop").size());
        }
    }

    @Test
    public void testStep() throws Exception {
        endpoint.answer("step", "{'afterStopId':4}");
        endpoint.answer("waitForStop", NEXT_STOP);
        String text = call("step", "'threadId':28,'kind':'into','claimId':'c1','waitSeconds':10");
        assertTrue(text, text.startsWith("Thread 28 \"worker-counter\" stopped "));
        assertRequest("{'sessionId':'7-1','threadId':28,'kind':'into','claimId':'c1'}", getRequest("step"));
        // Only its own thread counts.
        assertRequest("{'sessionId':'7-1','threadId':28,'afterStopId':4,'timeoutMs':10000,'claimId':'c1'}", getRequest("waitForStop"));
    }

    @Test
    public void testPause() throws Exception {
        endpoint.answer("pause", "{'alreadyStopped':false,'afterStopId':4}");
        endpoint.answer("waitForStop", NEXT_STOP);
        String text = call("pause", "'threadId':28");
        assertTrue(text, text.startsWith("Thread 28 \"worker-counter\" stopped "));
        assertRequest("{'sessionId':'7-1','threadId':28,'afterStopId':4,'timeoutMs':10000}", getRequest("waitForStop"));
        endpoint.answer("pause", "{'alreadyStopped':true,'afterStopId':4}");
        assertContains(call("pause", "'threadId':28"), "Thread 28 was stopped already.\nThread 28 \"worker-counter\" stopped ");
    }

    @Test
    public void testPauseFails() throws Exception {
        endpoint.fail("pause", "timeout", "The thread was not paused, because it is always busy with the condition of a breakpoint.");
        assertEquals("The thread was not paused, because it is always busy with the condition of a breakpoint.\nlist_breakpoints shows the conditions and log "
                + "messages. If it is your breakpoint that keeps the thread busy, remove it first.", callAndFail("pause", "'threadId':28"));
        endpoint.fail("pause", "noSuchThread", "There is no thread 28.");
        assertEquals("There is no thread 28.\nCall list_threads to see which threads there are.", callAndFail("pause", "'threadId':28"));
    }

    @Test
    public void testListThreads() throws Exception {
        endpoint.answer("threads", "{'suspendAllThreads':false,'threads':[{'threadId':1,'name':'main','state':'running'},"
                + "{'threadId':30,'name':'a\\nb','state':'evaluating','claim':{'label':'tester','mine':true,'expiresInSeconds':9}},"
                + "{'threadId':28,'name':'worker-counter','state':'stopped','stop':" + STOP + ",'claim':{'mine':true,'expiresInSeconds':600}},"
                + "{'threadId':31,'name':'x','state':'running','claim':{'mine':false,'expiresInSeconds':5}}]}");
        assertEquals("Session 7-1 has 4 threads.\n"
                + "- 28 \"worker-counter\", claimed by an agent of this conversation for 600 s more: stopped at breakpoint 3 (set by an agent of this "
                + "conversation), stopId 5, "
                + "Counter.run() at " + source + ":7\n"
                + "- 30 \"a\\nb\", claimed by agent \"tester\" for 9 s more: evaluating an expression, can't be used until that is done\n"
                + "- 1 \"main\": running\n"
                + "- 31 \"x\", claimed by another agent for 5 s more: running", call("list_threads", ""));
    }

    @Test
    public void testListThreadsThatStoppedTogether() throws Exception {
        String stop = STOP.replace("'allThreadsStopped':false", "'allThreadsStopped':true");
        endpoint.answer("threads", "{'suspendAllThreads':true,'threads':[{'threadId':1,'name':'main','state':'stopped','stop':" + stop + "},"
                + "{'threadId':28,'name':'worker-counter','state':'stopped','stop':" + stop + "}]}");
        assertEquals("Session 7-1 has 2 threads. When one stops, all stop.\n"
                + "- 28 \"worker-counter\": stopped at breakpoint 3 (set by an agent of this conversation), stopId 5, Counter.run() at " + source + ":7\n"
                + "- 1 \"main\": stopped together with thread 28, stopId 5", call("list_threads", ""));
    }

    @Test
    public void testListOfManyThreads() throws Exception {
        StringBuilder threads = new StringBuilder();
        for (int i = 0; i < 250; i++) {
            threads.append(i == 0 ? "" : ",").append("{'threadId':").append(i).append(",'name':'pool-").append(i).append("','state':'running'}");
        }
        endpoint.answer("threads", "{'threads':[" + threads + "]}");
        String text = call("list_threads", "");
        assertContains(text, "Session 7-1 has 250 threads.\n- 0 \"pool-0\": running\n");
        assertTrue(text, text.endsWith("- 99 \"pool-99\": running\n... 150 more: list_threads with start=100"));
        text = call("list_threads", "'start':200");
        assertContains(text, "threads.\n- 200 \"pool-200\": running\n");
        assertTrue(text, text.endsWith("- 249 \"pool-249\": running"));
    }

    @Test
    public void testClaims() throws Exception {
        endpoint.answer("claimThread", "{'claimId':'c1','expiresInSeconds':60}");
        assertEquals("Thread 28 is reserved for you. claimId: c1\n"
                + "Pass it in every call for this thread. After 60 s without such a call, the claim ends and the thread continues. Call release_thread when "
                + "you are done.", call("claim_thread", "'threadId':28,'label':'tester','ttlSeconds':60"));
        assertRequest("{'sessionId':'7-1','threadId':28,'label':'tester','ttlSeconds':60}", getRequest("claimThread"));
        endpoint.answer("releaseThread", "{'released':true}");
        assertEquals("The claim has ended. If the thread is stopped, it stays stopped until somebody continues it.", call("release_thread", "'claimId':'c1'"));
        assertRequest("{'sessionId':'7-1','claimId':'c1'}", getRequest("releaseThread"));
    }

    @Test
    public void testClaimFails() throws Exception {
        endpoint.fail("claimThread", "notAllowed", "This session stops and continues all threads together.");
        assertEquals("This session stops and continues all threads together.\nGo on without a claim. Whoever continues a thread continues the whole program, so "
                + "pass stopId to continue and step.", callAndFail("claim_thread", "'threadId':28"));
        endpoint.fail("claimThread", "claimed", "Thread 28 is claimed by 'other'.");
        assertContains(callAndFail("claim_thread", "'threadId':28"), "Thread 28 is claimed by 'other'.\nIf the claim is yours, pass its claimId.");
    }
}
