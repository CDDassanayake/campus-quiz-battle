
package com.quizbattle.gateway;

import com.quizbattle.common.ClientSession;
import com.quizbattle.common.Message;
import com.quizbattle.common.MessageCodec;

import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.Optional;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;

final class ClientSessionImpl implements ClientSession {

    private final String id = UUID.randomUUID().toString();

    private final ClientConnection connection;
    private final SerialExecutor serialExecutor;

    private final AtomicBoolean open = new AtomicBoolean(true);

    // Retained to match the current server constructor integration.
    private final Queue<Runnable> selectorTasks;

    private final Runnable selectorWakeup;
    private final Runnable closeRequest;

    private volatile String username;
    private volatile boolean closeAfterWrite;

    ClientSessionImpl(
            ClientConnection connection,
            Executor handlerExecutor,
            Queue<Runnable> selectorTasks,
            Runnable selectorWakeup,
            Runnable closeRequest) {

        this.connection = Objects.requireNonNull(
                connection, "connection"
        );

        this.selectorTasks = Objects.requireNonNull(
                selectorTasks, "selectorTasks"
        );

        this.selectorWakeup = Objects.requireNonNull(
                selectorWakeup, "selectorWakeup"
        );

        this.closeRequest = Objects.requireNonNull(
                closeRequest, "closeRequest"
        );

        this.serialExecutor = new SerialExecutor(
                handlerExecutor,
                this::close
        );
    }

    @Override
    public String id() {
        return id;
    }

    @Override
    public Optional<String> username() {
        return Optional.ofNullable(username);
    }

    @Override
    public SocketAddress remoteAddress() {
        return connection.remoteAddress();
    }

    /**
     * Thread-safe, non-blocking send.
     * Actual socket writes are performed by the selector thread.
     */
    @Override
    public void send(Message message) {

        Objects.requireNonNull(message, "message");

        final byte[] data;

        try {
            String encoded = MessageCodec.encode(message) + "\n";
            data = encoded.getBytes(StandardCharsets.UTF_8);

        } catch (RuntimeException exception) {
            close();
            return;
        }

        boolean overflow;

        synchronized (this) {

            if (!open.get() || closeAfterWrite) {
                return;
            }

            overflow = !connection.enqueue(data);
        }

        if (overflow) {
            close();
            return;
        }

        selectorWakeup.run();
    }

    @Override
    public void close() {

        if (!open.get()) {
            return;
        }

        closeRequest.run();
    }

    /**
     * Called by the selector thread when disconnecting.
     */
    synchronized void markClosed() {
        open.set(false);
    }

    boolean isOpen() {
        return open.get();
    }

    boolean isAuthenticated() {
        return username != null;
    }

    void setUsername(String username) {
        this.username = username;
    }

    void dispatch(Runnable callback) {
        serialExecutor.execute(callback);
    }

    ClientConnection connection() {
        return connection;
    }

    boolean shouldCloseAfterWrite() {
        return closeAfterWrite;
    }

    void closeAfterFlush() {

        synchronized (this) {
            if (!open.get()) {
                return;
            }

            closeAfterWrite = true;
        }

        selectorWakeup.run();
    }
}
