/*******************************************************************************
* Copyright (c) 2017-2022 Microsoft Corporation and others.
* All rights reserved. This program and the accompanying materials
* are made available under the terms of the Eclipse Public License v1.0
* which accompanies this distribution, and is available at
* http://www.eclipse.org/legal/epl-v10.html
*
* Contributors:
*     Microsoft Corporation - initial API and implementation
*******************************************************************************/

package com.microsoft.java.debug.core.protocol;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Timer;
import java.util.TimerTask;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.microsoft.java.debug.core.adapter.AdapterUtils;
import com.microsoft.java.debug.core.adapter.ErrorCode;
import com.microsoft.java.debug.core.protocol.Events.DebugEvent;

import io.reactivex.disposables.Disposable;
import io.reactivex.schedulers.Schedulers;
import io.reactivex.subjects.PublishSubject;

public abstract class AbstractProtocolServer implements IProtocolServer {
    private static final Logger logger = Logger.getLogger("java-debug");
    private static final int BUFFER_SIZE = 4096;
    private static final int COMPACT_THRESHOLD = 64 * 1024;
    static final int MAX_HEADER_LENGTH = 8 * 1024;
    static final int DEFAULT_MAX_CONTENT_LENGTH = 32 * 1024 * 1024;
    private static final String TWO_CRLF = "\r\n\r\n";
    private static final int TWO_CRLF_BYTES = 4;
    private static final Pattern CONTENT_LENGTH_MATCHER = Pattern.compile("Content-Length: (-?\\d+)");
    private static final Charset PROTOCOL_ENCODING = StandardCharsets.UTF_8; // vscode protocol uses UTF-8 as encoding format.

    protected volatile boolean terminateSession = false;

    private InputStream inputStream;
    private OutputStream outputStream;
    private final Object outputLock = new Object();
    private final int maxContentLength;

    private ByteBuffer rawData;
    private int contentLength = -1;
    private AtomicInteger sequenceNumber = new AtomicInteger(1);
    private boolean isValidDAPRequest = true;

    private PublishSubject<Messages.Response> responseSubject = PublishSubject.<Messages.Response>create();
    private PublishSubject<Messages.Request> requestSubject = PublishSubject.<Messages.Request>create();
    private final Object requestLock = new Object();
    private boolean acceptsRequests = true;

    /**
     * Constructs a protocol server instance based on the given input stream and
     * output stream.
     *
     * @param input
     *            the input stream
     * @param output
     *            the output stream
     */
    public AbstractProtocolServer(InputStream input, OutputStream output) {
        this(input, output, DEFAULT_MAX_CONTENT_LENGTH);
    }

    AbstractProtocolServer(InputStream input, OutputStream output, int maxContentLength) {
        this.inputStream = input;
        this.outputStream = new BufferedOutputStream(output);
        this.maxContentLength = maxContentLength;
        this.contentLength = -1;
        this.rawData = new ByteBuffer();

        requestSubject.observeOn(Schedulers.newThread()).subscribe(request -> {
            try {
                this.dispatchRequest(request);
            } catch (Exception | Error e) {
                // Anything that gets past here ends the queue, and then no request is answered any more.
                logger.log(Level.SEVERE, String.format("Dispatch debug protocol error: %s", e.toString()), e);
            }
        });
    }

    /**
     * A while-loop to parse input data and send output data constantly.
     */
    public void run() {
        byte[] buffer = new byte[BUFFER_SIZE];
        try {
            while (!this.terminateSession) {
                int read = this.inputStream.read(buffer, 0, BUFFER_SIZE);
                if (read == -1) {
                    break;
                }

                this.rawData.append(buffer, read);
                this.processData();
            }
        } catch (IOException e) {
            if (!this.terminateSession) {
                logger.log(Level.SEVERE, String.format("Read data from io exception: %s", e.toString()), e);
            }
        }

        completeRequests();
    }

    /**
     * Sets terminateSession flag to true. And the dispatcher loop will be
     * terminated after current dispatching operation finishes.
     */
    public void stop() {
        this.terminateSession = true;
    }

    /**
     * Queues a request behind the ones received earlier. Requests are dispatched one at a time, in this order.
     *
     * <p>It may be called from any thread, so that a request which did not come from the input stream can take its
     * turn as well.</p>
     *
     * @param request
     *            the request.
     * @return false if no more requests are accepted, because the session is over.
     */
    protected boolean enqueueRequest(Messages.Request request) {
        synchronized (this.requestLock) {
            if (!this.acceptsRequests) {
                return false;
            }
            requestSubject.onNext(request);
            return true;
        }
    }

    /**
     * Stops accepting requests. The ones that are already queued are still dispatched.
     */
    protected void completeRequests() {
        synchronized (this.requestLock) {
            this.acceptsRequests = false;
            requestSubject.onComplete();
        }
    }

    /**
     * Send a request/response/event to the DA.
     *
     * @param message
     *            the message.
     */
    private void sendMessage(Messages.ProtocolMessage message) {
        message.seq = this.sequenceNumber.getAndIncrement();

        String jsonMessage = JsonUtils.toJson(message);
        byte[] jsonBytes = jsonMessage.getBytes(PROTOCOL_ENCODING);

        String header = String.format("Content-Length: %d%s", jsonBytes.length, TWO_CRLF);
        byte[] headerBytes = header.getBytes(PROTOCOL_ENCODING);

        try {
            if (logger.isLoggable(Level.FINE)) {
                String utf8Data = header + jsonMessage;
                if (message instanceof Messages.Request) {
                    logger.fine("\n[[REQUEST]]\n" + utf8Data);
                } else if (message instanceof Messages.Event) {
                    logger.fine("\n[[EVENT]]\n" + utf8Data);
                } else {
                    logger.fine("\n[[RESPONSE]]\n" + utf8Data);
                }
            }
            synchronized (this.outputLock) {
                this.outputStream.write(headerBytes);
                this.outputStream.write(jsonBytes);
                this.outputStream.flush();
            }
        } catch (IOException e) {
            logger.log(Level.SEVERE, String.format("Write data to io exception: %s", e.toString()), e);
        }
    }

    @Override
    public void sendEvent(DebugEvent event) {
        sendMessage(new Messages.Event(event.type, event));
    }

    @Override
    public void sendResponse(Messages.Response response) {
        sendMessage(response);
    }

    @Override
    public CompletableFuture<Messages.Response> sendRequest(Messages.Request request) {
        return sendRequest(request, 0);
    }

    @Override
    public CompletableFuture<Messages.Response> sendRequest(Messages.Request request, long timeout) {
        CompletableFuture<Messages.Response> future = new CompletableFuture<>();
        Timer timer = new Timer();
        Disposable[] disposable = new Disposable[1];
        disposable[0] = responseSubject.filter(response -> response.request_seq == request.seq).take(1)
                .observeOn(Schedulers.newThread()).subscribe((response) -> {
                    try {
                        timer.cancel();
                        future.complete(response);
                        if (disposable[0] != null) {
                            disposable[0].dispose();
                        }
                    } catch (Exception e) {
                        logger.log(Level.SEVERE, String.format("Handle response error: %s", e.toString()), e);
                    }
                });
        sendMessage(request);
        if (timeout > 0) {
            try {
                timer.schedule(new TimerTask() {
                    @Override
                    public void run() {
                        if (disposable[0] != null) {
                            disposable[0].dispose();
                        }
                        future.completeExceptionally(new TimeoutException("timeout"));
                    }
                }, timeout);
            } catch (IllegalStateException ex) {
                // if timer or task has been cancelled, do nothing.
            }
        }
        return future;
    }

    private void processData() {
        while (!this.terminateSession) {
            /**
             * In vscode debug protocol, the content length represents the
             * message's byte length with utf8 format.
             */
            if (this.contentLength >= 0) {
                if (this.rawData.length() < this.contentLength) {
                    break;
                }
                byte[] buf = this.rawData.removeFirst(this.contentLength);
                this.contentLength = -1;
                String messageData = new String(buf, PROTOCOL_ENCODING);
                try {
                    Messages.ProtocolMessage message = JsonUtils.fromJson(messageData, Messages.ProtocolMessage.class);
                    if (message == null || message.type == null) {
                        continue;
                    }

                    logger.fine(String.format("\n[%s]\n%s", message.type, messageData));

                    if (message.type.equals("request")) {
                        Messages.Request request = JsonUtils.fromJson(messageData, Messages.Request.class);
                        if (this.isValidDAPRequest) {
                            enqueueRequest(request);
                        } else {
                            Messages.Response response = new Messages.Response(request.seq, request.command);
                            sendResponse(AdapterUtils.setErrorResponse(response,
                                ErrorCode.INVALID_DAP_HEADER,
                                String.format("'%s' request is rejected due to not being a valid DAP message.", request.command)));
                        }
                    } else if (message.type.equals("response")) {
                        Messages.Response response = JsonUtils.fromJson(messageData, Messages.Response.class);
                        responseSubject.onNext(response);
                    }
                } catch (Exception ex) {
                    logger.log(Level.SEVERE, String.format("Error parsing message: %s", ex.toString()), ex);
                }
                continue;
            }

            int idx = this.rawData.indexOfHeaderDelimiter(MAX_HEADER_LENGTH + TWO_CRLF_BYTES);
            if (idx == -1) {
                if (this.rawData.length() > MAX_HEADER_LENGTH) {
                    logger.log(Level.SEVERE, String.format(
                            "DAP header exceeds maximum allowed size (%d bytes).", MAX_HEADER_LENGTH));
                    abortProtocolStream();
                }
                break;
            }

            byte[] headerBytes = this.rawData.removeFirst(idx + TWO_CRLF_BYTES);
            String headerMessage = new String(headerBytes, 0, idx, PROTOCOL_ENCODING);
            Matcher matcher = CONTENT_LENGTH_MATCHER.matcher(headerMessage);
            if (!matcher.find()) {
                logger.log(Level.SEVERE, String.format("Illegal DAP header without Content-Length: %s", headerMessage));
                abortProtocolStream();
                break;
            }

            final String contentLengthText = matcher.group(1);
            final long parsedLength;
            try {
                parsedLength = Long.parseLong(contentLengthText);
            } catch (NumberFormatException ex) {
                logger.log(Level.SEVERE, String.format("Invalid DAP Content-Length: %s", contentLengthText));
                abortProtocolStream();
                break;
            }
            if (parsedLength < 0 || parsedLength > this.maxContentLength) {
                logger.log(Level.SEVERE, String.format(
                        "DAP Content-Length %d is out of allowed bounds [0, %d].", parsedLength, this.maxContentLength));
                abortProtocolStream();
                break;
            }

            this.contentLength = (int) parsedLength;
            int expectedHeaderLength = 16 /* "Content-Length: ".length() */ + contentLengthText.length();
            if (expectedHeaderLength != idx) {
                this.isValidDAPRequest = false;
                logger.log(Level.SEVERE, String.format("Illegal DAP request is detected: %s", headerMessage));
            } else {
                this.isValidDAPRequest = true;
            }
        }
    }

    private void abortProtocolStream() {
        this.terminateSession = true;
        this.contentLength = -1;
        this.rawData.clear();
    }

    protected abstract void dispatchRequest(Messages.Request request);

    static class ByteBuffer {
        private byte[] buffer;
        private int start;
        private int end;

        public ByteBuffer() {
            this.buffer = new byte[BUFFER_SIZE];
            this.start = 0;
            this.end = 0;
        }

        public int length() {
            return this.end - this.start;
        }

        public String getString(Charset cs) {
            return new String(this.buffer, this.start, length(), cs);
        }

        public void clear() {
            this.buffer = new byte[0];
            this.start = 0;
            this.end = 0;
        }

        public void append(byte[] b) {
            append(b, b.length);
        }

        public void append(byte[] b, int length) {
            if (length <= 0) {
                return;
            }
            ensureCapacity(length);
            System.arraycopy(b, 0, this.buffer, this.end, length);
            this.end += length;
        }

        public int indexOfHeaderDelimiter(int maxScanBytes) {
            int available = length();
            int scanLimit = Math.min(available, maxScanBytes);
            if (scanLimit < TWO_CRLF_BYTES) {
                return -1;
            }
            int lastStart = this.start + scanLimit - TWO_CRLF_BYTES;
            for (int i = this.start; i <= lastStart; i++) {
                if (this.buffer[i] == '\r'
                        && this.buffer[i + 1] == '\n'
                        && this.buffer[i + 2] == '\r'
                        && this.buffer[i + 3] == '\n') {
                    return i - this.start;
                }
            }
            return -1;
        }

        public byte[] removeFirst(int n) {
            byte[] b = new byte[n];
            System.arraycopy(this.buffer, this.start, b, 0, n);
            this.start += n;
            if (this.start == this.end) {
                this.start = 0;
                this.end = 0;
                if (this.buffer.length > COMPACT_THRESHOLD) {
                    this.buffer = new byte[BUFFER_SIZE];
                }
            } else if (this.start >= COMPACT_THRESHOLD && this.start >= length()) {
                int remaining = length();
                System.arraycopy(this.buffer, this.start, this.buffer, 0, remaining);
                this.start = 0;
                this.end = remaining;
            }
            return b;
        }

        private void ensureCapacity(int additional) {
            if (this.end + additional <= this.buffer.length) {
                return;
            }
            int currentLength = length();
            if (this.start > 0 && currentLength + additional <= this.buffer.length) {
                System.arraycopy(this.buffer, this.start, this.buffer, 0, currentLength);
                this.start = 0;
                this.end = currentLength;
                return;
            }
            int minCapacity = currentLength + additional;
            int doubled = this.buffer.length == 0 ? BUFFER_SIZE : this.buffer.length * 2;
            if (doubled < 0) {
                doubled = minCapacity;
            }
            int newCapacity = Math.max(Math.max(BUFFER_SIZE, doubled), minCapacity);
            byte[] newBuffer = new byte[newCapacity];
            if (currentLength > 0) {
                System.arraycopy(this.buffer, this.start, newBuffer, 0, currentLength);
            }
            this.buffer = newBuffer;
            this.start = 0;
            this.end = currentLength;
        }
    }
}
