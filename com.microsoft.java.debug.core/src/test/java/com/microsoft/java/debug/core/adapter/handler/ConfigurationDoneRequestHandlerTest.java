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

package com.microsoft.java.debug.core.adapter.handler;

import static org.junit.Assert.assertEquals;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

import org.junit.Test;

public class ConfigurationDoneRequestHandlerTest {

    @Test
    public void exitCodeOfProcessThatFailed() throws IOException {
        String java = System.getProperty("java.home") + File.separator + "bin" + File.separator + "java";
        // The java launcher exits with 1 when it does not recognize an option.
        Process process = new ProcessBuilder(java, "--no-such-option").redirectErrorStream(true).start();

        assertEquals(1, ConfigurationDoneRequestHandler.getExitCode(process, 10_000));
    }

    @Test
    public void exitCodeOfProcessThatIsStillExiting() {
        // The code only becomes available after a delay, like the debuggee when its VM death event arrives.
        assertEquals(3, ConfigurationDoneRequestHandler.getExitCode(new FakeProcess(200, 3), 10_000));
    }

    @Test
    public void zeroWhenTheProcessDoesNotExitInTime() {
        assertEquals(0, ConfigurationDoneRequestHandler.getExitCode(new FakeProcess(Long.MAX_VALUE, 3), 100));
    }

    @Test
    public void zeroWhenThereIsNoProcess() {
        assertEquals(0, ConfigurationDoneRequestHandler.getExitCode(null, 100));
    }

    /** A process that reports its exit code only after the given delay, as exitValue() does for a running one. */
    private static class FakeProcess extends Process {
        private final long exitAtMillis;
        private final int exitCode;

        FakeProcess(long delayMillis, int exitCode) {
            this.exitAtMillis = delayMillis == Long.MAX_VALUE ? Long.MAX_VALUE : System.currentTimeMillis() + delayMillis;
            this.exitCode = exitCode;
        }

        @Override
        public int exitValue() {
            if (System.currentTimeMillis() < exitAtMillis) {
                throw new IllegalThreadStateException();
            }
            return exitCode;
        }

        @Override
        public int waitFor() throws InterruptedException {
            throw new UnsupportedOperationException();
        }

        @Override
        public OutputStream getOutputStream() {
            throw new UnsupportedOperationException();
        }

        @Override
        public InputStream getInputStream() {
            throw new UnsupportedOperationException();
        }

        @Override
        public InputStream getErrorStream() {
            throw new UnsupportedOperationException();
        }

        @Override
        public void destroy() {
        }
    }
}
