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

import java.util.ArrayList;
import java.util.List;

/**
 * All tools of this server, and what a language model has to know about them as a whole.
 */
final class DebugTools {
    /** Clients load this text at the start and may cut it after 2,048 characters. */
    static final String INSTRUCTIONS = String.join("\n",
            "Debug Java programs together with the user, who works in VS Code: you both see and control the same live debug session. Use these tools to "
                    + "find out what a program really does: stop at a line, look at variables and threads, evaluate expressions, catch an exception, read "
                    + "the output. The user starts a session with F5 in VS Code, or you start one with launch.",
            "",
            "How to work:",
            "1. get_state shows whether a program is being debugged, and where it is stopped.",
            "2. set_breakpoint, then let the program get there: continue a stopped thread, call wait_for_stop, or pass the breakpoints to launch.",
            "3. The stop report has the source lines and variables. evaluate, get_variables and get_stack show more.",
            "4. step and continue wait for the next stop and report it.",
            "",
            "Words:",
            "- threadId: a thread of the program. Threads usually stop one by one while the others go on running.",
            "- stopId: number of a stop. Pass the last one you saw to wait_for_stop as afterStopId, so that you miss none and see none twice. Pass it to "
                    + "continue and step, so that you never continue a stop that you have not seen.",
            "- frame: a method call on the stack of a stopped thread. 0 is the current one, 1 is its caller.",
            "- handle: an object in a list of variables. get_variables shows what is in it.",
            "",
            "Mind the others:",
            "- The user sees your breakpoints and stops, and can continue a thread or remove a breakpoint at any time.",
            "- A program stays stopped until somebody continues it. When you are done, remove your breakpoints and continue the threads that stopped because "
                    + "of you. Leave a stop at the user's breakpoint to the user, unless you were asked to go on.",
            "- evaluate and set_variable change the real program.",
            "- A running program keeps the code it was started with. Restart it to test an edit. Until then, reports can mark a wrong line of an edited file.",
            "- If several agents debug at the same time, each takes a thread of its own with claim_thread, passes that threadId and claimId in every call, and "
                    + "sets its breakpoints with a label of its own.");

    private DebugTools() {
    }

    static List<Tool> create(EndpointDirectory endpoints, WorkingFolder workingFolder) {
        Sessions sessions = new Sessions(endpoints);
        List<Tool> tools = new ArrayList<>();
        tools.addAll(new SessionTools(endpoints, sessions, workingFolder).create());
        tools.addAll(new BreakpointTools(sessions, workingFolder).create());
        tools.addAll(new ThreadTools(sessions).create());
        tools.addAll(new InspectionTools(sessions).create());
        return tools;
    }
}
