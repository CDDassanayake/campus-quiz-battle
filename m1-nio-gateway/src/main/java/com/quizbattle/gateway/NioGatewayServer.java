
package com.quizbattle.gateway;

import com.quizbattle.common.Message;
import com.quizbattle.common.MessageType;
import com.quizbattle.common.MessageHandler;
import com.quizbattle.common.TokenVerifier;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.channels.CancelledKeyException;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.CharacterCodingException;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;

/**
 * Non-blocking TCP gateway for Campus Quiz Battle.
 *
 * A single selector thread owns all socket and SelectionKey operations.
 * ClientConnection handles TCP data transfer and framing.
 * ClientSessionImpl represents each connected client.
 * ClientHandler validates and routes application protocol messages.
 */
public final class NioGatewayServer {

    private static final long HELLO_TIMEOUT_NANOS = 5_000_000_000L;
    private static final long SELECT_TIMEOUT_MILLIS = 500L;

    private final int port;
    private final Executor handlerExecutor;

    private final Queue<Runnable> selectorTasks =
            new ConcurrentLinkedQueue<>();

    private final ClientHandler clientHandler;

    private volatile boolean running;
    private volatile Selector selector;

    private ServerSocketChannel serverChannel;
    private Thread selectorThread;

    public NioGatewayServer(
            int port,
            MessageHandler handler,
            TokenVerifier verifier,
            Executor handlerExecutor) {

        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException(
                    "Invalid gateway port: " + port
            );
        }

        this.port = port;

        this.handlerExecutor = Objects.requireNonNull(
                handlerExecutor, "handlerExecutor"
        );

        this.clientHandler = new ClientHandler(
                Objects.requireNonNull(handler, "handler"),
                Objects.requireNonNull(verifier, "verifier")
        );
    }

    // ---------------------------------------------------------
    // Lifecycle
    // ---------------------------------------------------------

    /**
     * Opens the server socket and starts the selector thread.
     */
    public synchronized void start() throws IOException {

        if (running) {
            return;
        }

        Selector newSelector = Selector.open();
        ServerSocketChannel newServerChannel = null;

        try {
            newServerChannel = ServerSocketChannel.open();
            newServerChannel.configureBlocking(false);
            newServerChannel.bind(new InetSocketAddress(port));

            newServerChannel.register(
                    newSelector,
                    SelectionKey.OP_ACCEPT
            );

            selector = newSelector;
            serverChannel = newServerChannel;
            running = true;

            selectorThread = new Thread(
                    this::runSelectorLoop,
                    "quiz-battle-nio-selector"
            );

            selectorThread.start();

            System.out.println(
                    "NIO Gateway started on port " + port
            );

        } catch (IOException | RuntimeException exception) {

            running = false;

            if (newServerChannel != null) {
                try {
                    newServerChannel.close();
                } catch (IOException ignored) {
                    // Preserve the original startup exception.
                }
            }

            try {
                newSelector.close();
            } catch (IOException ignored) {
                // Preserve the original startup exception.
            }

            selector = null;
            serverChannel = null;

            throw exception;
        }
    }

    /**
     * Requests selector-loop shutdown and waits for cleanup.
     */
    public synchronized void stop() {

        if (!running) {
            return;
        }

        running = false;

        Selector currentSelector = selector;

        if (currentSelector != null && currentSelector.isOpen()) {
            currentSelector.wakeup();
        }

        Thread currentThread = selectorThread;

        if (currentThread != null
                && currentThread != Thread.currentThread()) {

            try {
                currentThread.join();
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
        }

        selectorThread = null;
    }

    public boolean isRunning() {
        return running;
    }

    // ---------------------------------------------------------
    // Selector loop
    // ---------------------------------------------------------

    private void runSelectorLoop() {

        try {
            while (running) {

                Selector currentSelector = selector;

                if (currentSelector == null
                        || !currentSelector.isOpen()) {
                    break;
                }

                currentSelector.select(SELECT_TIMEOUT_MILLIS);

                processSelectorTasks();

                Iterator<SelectionKey> iterator =
                        currentSelector.selectedKeys().iterator();

                while (iterator.hasNext()) {

                    SelectionKey key = iterator.next();
                    iterator.remove();

                    if (!key.isValid()) {
                        continue;
                    }

                    try {
                        if (key.isAcceptable()) {
                            acceptConnections();
                        }

                        if (key.isValid() && key.isReadable()) {
                            readFromClient(key);
                        }

                        if (key.isValid() && key.isWritable()) {
                            writeToClient(key);
                        }

                    } catch (IOException | RuntimeException exception) {

                        Object attachment = key.attachment();

                        if (attachment instanceof ConnectionState state) {
                            disconnect(state.session());
                        } else {
                            System.err.println(
                                    "Gateway channel event failed: "
                                            + exception.getMessage()
                            );
                        }
                    }
                }

                processSelectorTasks();
                updateWriteInterests();
                checkHelloTimeouts();
            }

        } catch (IOException exception) {

            if (running) {
                System.err.println(
                        "NIO selector failed: " + exception.getMessage()
                );
            }

        } finally {

            running = false;

            closeAllConnections();

            if (serverChannel != null) {
                try {
                    serverChannel.close();
                } catch (IOException ignored) {
                    // Continue cleanup.
                }
            }

            Selector currentSelector = selector;

            if (currentSelector != null) {
                try {
                    currentSelector.close();
                } catch (IOException ignored) {
                    // Continue cleanup.
                }
            }

            selector = null;
            serverChannel = null;

            System.out.println("NIO Gateway stopped");
        }
    }

    private void processSelectorTasks() {

        Runnable task;

        while ((task = selectorTasks.poll()) != null) {
            try {
                task.run();
            } catch (RuntimeException exception) {
                System.err.println(
                        "Selector task failed: " + exception.getMessage()
                );
            }
        }
    }

    // ---------------------------------------------------------
    // Accept connections
    // ---------------------------------------------------------

    private void acceptConnections() throws IOException {

        SocketChannel channel;

        while ((channel = serverChannel.accept()) != null) {

            try {
                channel.configureBlocking(false);

                ClientConnection connection =
                        new ClientConnection(channel);

                ClientSessionImpl[] sessionReference =
                        new ClientSessionImpl[1];

                ClientSessionImpl session = new ClientSessionImpl(
                        connection,
                        handlerExecutor,
                        selectorTasks,
                        this::wakeupSelector,
                        () -> requestDisconnect(sessionReference[0])
                );

                sessionReference[0] = session;

                ConnectionState state =
                        new ConnectionState(connection, session);

                SelectionKey key = channel.register(
                        selector,
                        SelectionKey.OP_READ,
                        state
                );

                connection.setKey(key);

                System.out.println(
                        "Client connected: " + connection.remoteAddress()
                );

            } catch (IOException | RuntimeException exception) {

                try {
                    channel.close();
                } catch (IOException ignored) {
                    // Continue accepting other clients.
                }

                System.err.println(
                        "Could not initialize client connection: "
                                + exception.getMessage()
                );
            }
        }
    }

    // ---------------------------------------------------------
    // Read incoming messages
    // ---------------------------------------------------------

    private void readFromClient(SelectionKey key) throws IOException {

        ConnectionState state =
                (ConnectionState) key.attachment();

        ClientConnection connection = state.connection();
        ClientSessionImpl session = state.session();

        try {
            int bytesRead = connection.readLines(
                    line -> clientHandler.handleLine(session, line)
            );

            if (bytesRead == -1) {
                disconnect(session);
            }

        } catch (CharacterCodingException exception) {

            rejectMalformedMessage(
                    session,
                    "Invalid UTF-8 message"
            );


        } catch (ClientConnection.MessageTooLongException exception) {

            rejectMalformedMessage(
                    session,
                    "Message exceeds maximum length"
            );

        } catch (IOException exception) {
            throw exception;
        }


    }


    private void rejectMalformedMessage(
            ClientSessionImpl session,
            String description) {

        if (!session.isOpen()
                || session.shouldCloseAfterWrite()) {
            return;
        }

        session.send(
                new Message(
                        MessageType.ERROR,
                        List.of("BAD_MESSAGE", description)
                )
        );

        session.closeAfterFlush();

        SelectionKey key = session.connection().key();

        if (key != null && key.isValid()) {
            key.interestOps(
                    key.interestOps() & ~SelectionKey.OP_READ
            );
        }
    }


    // ---------------------------------------------------------
    // Write outgoing messages
    // ---------------------------------------------------------

    private void writeToClient(SelectionKey key) throws IOException {

        ConnectionState state =
                (ConnectionState) key.attachment();

        ClientConnection connection = state.connection();
        ClientSessionImpl session = state.session();

        connection.writePending();

        if (!connection.hasPendingWrites()) {

            if (session.shouldCloseAfterWrite()) {
                disconnect(session);
                return;
            }

            if (key.isValid()) {
                key.interestOps(
                        key.interestOps() & ~SelectionKey.OP_WRITE
                );
            }
        }
    }

    /**
     * Updates OP_WRITE based on queued outgoing data.
     * Called only by the selector thread.
     */
    private void updateWriteInterests() {

        Selector currentSelector = selector;

        if (currentSelector == null || !currentSelector.isOpen()) {
            return;
        }

        Iterator<SelectionKey> iterator;

        try {
            iterator = currentSelector.keys().iterator();
        } catch (RuntimeException exception) {
            return;
        }

        while (iterator.hasNext()) {

            SelectionKey key = iterator.next();

            if (!key.isValid()) {
                continue;
            }

            Object attachment = key.attachment();

            if (!(attachment instanceof ConnectionState state)) {
                continue;
            }

            try {
                ClientConnection connection = state.connection();
                ClientSessionImpl session = state.session();

                if (connection.hasPendingWrites()) {

                    key.interestOps(
                            key.interestOps() | SelectionKey.OP_WRITE
                    );

                } else {

                    key.interestOps(
                            key.interestOps() & ~SelectionKey.OP_WRITE
                    );

                    if (session.shouldCloseAfterWrite()) {
                        disconnect(session);
                    }
                }

            } catch (CancelledKeyException ignored) {
                // Connection was closed during cleanup.
            }
        }
    }

    // ---------------------------------------------------------
    // HELLO timeout
    // ---------------------------------------------------------

    private void checkHelloTimeouts() {

        Selector currentSelector = selector;

        if (currentSelector == null || !currentSelector.isOpen()) {
            return;
        }

        long now = System.nanoTime();

        Iterator<SelectionKey> iterator;

        try {
            iterator = currentSelector.keys().iterator();
        } catch (RuntimeException exception) {
            return;
        }

        while (iterator.hasNext()) {

            SelectionKey key = iterator.next();

            if (!key.isValid()) {
                continue;
            }

            Object attachment = key.attachment();

            if (attachment instanceof ConnectionState state) {

                ClientSessionImpl session = state.session();

                if (!session.isAuthenticated()
                        && now - state.connection().connectedAtNanos()
                        > HELLO_TIMEOUT_NANOS) {

                    disconnect(session);
                }
            }
        }
    }

    // ---------------------------------------------------------
    // Disconnect and cleanup
    // ---------------------------------------------------------

    private void requestDisconnect(ClientSessionImpl session) {

        if (session == null) {
            return;
        }

        selectorTasks.offer(() -> disconnect(session));
        wakeupSelector();
    }

    /**
     * Closes a session once. Called by the selector thread.
     */
    private void disconnect(ClientSessionImpl session) {

        if (session == null || !session.isOpen()) {
            return;
        }

        session.markClosed();

        session.connection().close();

        // SerialExecutor preserves callback order.
        clientHandler.disconnected(session);

        System.out.println(
                "Client disconnected: " + session.remoteAddress()
        );
    }

    private void closeAllConnections() {

        Selector currentSelector = selector;

        if (currentSelector == null || !currentSelector.isOpen()) {
            return;
        }

        try {
            Iterator<SelectionKey> iterator =
                    currentSelector.keys().iterator();

            while (iterator.hasNext()) {

                SelectionKey key = iterator.next();
                Object attachment = key.attachment();

                if (attachment instanceof ConnectionState state) {
                    disconnect(state.session());
                }
            }

        } catch (RuntimeException ignored) {
            // Selector shutdown is already in progress.
        }
    }

    // ---------------------------------------------------------
    // Selector wakeup
    // ---------------------------------------------------------

    private void wakeupSelector() {

        Selector currentSelector = selector;

        if (currentSelector != null && currentSelector.isOpen()) {
            currentSelector.wakeup();
        }
    }

    /**
     * Holds the connection and its public ClientSession implementation
     * as the SelectionKey attachment.
     */
    private record ConnectionState(
            ClientConnection connection,
            ClientSessionImpl session) {
    }
}
