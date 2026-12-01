
package com.quizbattle.gateway;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.SocketChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Queue;
import java.util.function.Consumer;

final class ClientConnection {

    static final int MAX_LINE_BYTES = 4096;
    static final int MAX_PENDING_WRITE_BYTES = 1024 * 1024;

    private static final int READ_BUFFER_SIZE = 8192;

    private final SocketChannel channel;
    private final SocketAddress remoteAddress;

    private final long connectedAtNanos = System.nanoTime();

    private final ByteBuffer readBuffer =
            ByteBuffer.allocate(READ_BUFFER_SIZE);

    private final ByteArrayOutputStream inputLine =
            new ByteArrayOutputStream();

    private final Queue<ByteBuffer> writeQueue =
            new ArrayDeque<>();

    private SelectionKey key;
    private int pendingWriteBytes;

    ClientConnection(SocketChannel channel) throws IOException {
        this.channel = channel;
        this.remoteAddress = channel.getRemoteAddress();
    }

    SocketChannel channel() {
        return channel;
    }

    SocketAddress remoteAddress() {
        return remoteAddress;
    }

    long connectedAtNanos() {
        return connectedAtNanos;
    }

    void setKey(SelectionKey key) {
        this.key = key;
    }

    SelectionKey key() {
        return key;
    }

    /**
     * Reads available bytes and delivers complete UTF-8 lines.
     * Incomplete lines are retained for the next read operation.
     */
    int readLines(Consumer<String> lineConsumer) throws IOException {

        int bytesRead = channel.read(readBuffer);

        if (bytesRead <= 0) {
            return bytesRead;
        }

        readBuffer.flip();

        try {
            while (readBuffer.hasRemaining()) {

                byte current = readBuffer.get();

                if (current == '\n') {
                    lineConsumer.accept(finishLine());
                } else {

                    if (inputLine.size() >= MAX_LINE_BYTES) {
                        throw new MessageTooLongException();
                    }

                    inputLine.write(current);
                }
            }

        } finally {
            // Preserve any unread bytes for the next read operation.
            readBuffer.compact();
        }

        return bytesRead;
    }

    private String finishLine() throws CharacterCodingException {

        byte[] data = inputLine.toByteArray();
        inputLine.reset();

        int length = data.length;

        // Accept both LF and CRLF line endings.
        if (length > 0 && data[length - 1] == '\r') {
            length--;
        }

        return StandardCharsets.UTF_8
                .newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(data, 0, length))
                .toString();
    }

    /**
     * Adds outgoing data to the queue.
     * Safe to call from multiple threads.
     *
     * @return false if the pending-write limit would be exceeded
     */
    boolean enqueue(byte[] data) {

        synchronized (writeQueue) {

            if (data.length > MAX_PENDING_WRITE_BYTES
                    || pendingWriteBytes
                    > MAX_PENDING_WRITE_BYTES - data.length) {
                return false;
            }

            writeQueue.offer(ByteBuffer.wrap(data));
            pendingWriteBytes += data.length;

            return true;
        }
    }

    /**
     * Writes queued data without blocking.
     * Must only be called by the selector thread.
     */
    void writePending() throws IOException {

        synchronized (writeQueue) {

            while (!writeQueue.isEmpty()) {

                ByteBuffer buffer = writeQueue.peek();

                int beforeWrite = buffer.remaining();

                channel.write(buffer);

                int written = beforeWrite - buffer.remaining();
                pendingWriteBytes -= written;

                if (buffer.hasRemaining()) {
                    break;
                }

                writeQueue.poll();
            }
        }
    }

    boolean hasPendingWrites() {
        synchronized (writeQueue) {
            return !writeQueue.isEmpty();
        }
    }

    void clearPendingWrites() {
        synchronized (writeQueue) {
            writeQueue.clear();
            pendingWriteBytes = 0;
        }
    }

    void close() {

        if (key != null) {
            key.cancel();
        }

        try {
            channel.close();
        } catch (IOException ignored) {
            // Continue cleanup.
        }

        clearPendingWrites();
    }

    static final class MessageTooLongException extends IOException {

        MessageTooLongException() {
            super("Incoming message exceeds maximum length");
        }
    }
}
