
package com.quizbattle.gateway;

import com.quizbattle.common.ClientSession;
import com.quizbattle.common.Message;
import com.quizbattle.common.MessageCodec;
import com.quizbattle.common.MessageHandler;
import com.quizbattle.common.MessageType;
import com.quizbattle.common.TokenVerifier;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.CancelledKeyException;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Java NIO Gateway Server for Campus Quiz Battle.
 *
 * Responsibilities:
 * - Accept multiple TCP client connections.
 * - Manage all socket connections using one Selector thread.
 * - Read and write data using non-blocking SocketChannels.
 * - Frame incoming messages using newline delimiters.
 * - Authenticate clients using HELLO tokens.
 * - Handle PING/PONG messages.
 * - Forward game messages to the MessageHandler.
 * - Maintain ordered callbacks for each client session.
 * - Provide thread-safe, non-blocking outgoing message queues.
 */
public final class NioGatewayServer {

    private static final int MAX_LINE_BYTES = 4096;
    private static final int READ_BUFFER_SIZE = 8192;
    private static final int MAX_PENDING_WRITE_BYTES = 1024 * 1024;

    private static final long HELLO_TIMEOUT_MS = 5000;
    private static final long SELECT_TIMEOUT_MS = 500;

    private final int port;
    private final MessageHandler handler;
    private final TokenVerifier tokenVerifier;
    private final Executor handlerExecutor;

    private final ConcurrentLinkedQueue<Runnable> selectorTasks =
            new ConcurrentLinkedQueue<>();

    private volatile boolean running;

    private Selector selector;
    private ServerSocketChannel serverChannel;
    private Thread selectorThread;

    /**
     * Creates the NIO gateway.
     *
     * @param port gateway TCP port
     * @param handler game message handler supplied by M4
     * @param verifier authentication token verifier supplied by M5
     * @param handlerExecutor shared game handler executor supplied by M4
     */
    public NioGatewayServer(
            int port,
            MessageHandler handler,
            TokenVerifier verifier,
            Executor handlerExecutor) {

        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("Invalid port: " + port);
        }

        this.port = port;
        this.handler = java.util.Objects.requireNonNull(handler);
        this.tokenVerifier = java.util.Objects.requireNonNull(verifier);
        this.handlerExecutor =
                java.util.Objects.requireNonNull(handlerExecutor);
    }

    // =========================================================
    // SERVER LIFECYCLE
    // =========================================================

    /**
     * Starts the NIO server and selector thread.
     */
    public synchronized void start() throws IOException {

        if (running) {
            return;
        }

        selector = Selector.open();

        try {

            serverChannel = ServerSocketChannel.open();

            serverChannel.configureBlocking(false);

            serverChannel.bind(new InetSocketAddress(port));

            serverChannel.register(
                    selector,
                    SelectionKey.OP_ACCEPT
            );

            running = true;

            selectorThread = new Thread(
                    this::runSelectorLoop,
                    "quiz-battle-nio-selector"
            );

            selectorThread.start();

            System.out.println(
                    "NIO Gateway started on port " + port
            );

        } catch (IOException | RuntimeException e) {

            running = false;

            if (serverChannel != null) {
                try {
                    serverChannel.close();
                } catch (IOException ignored) {
                }
            }

            try {
                selector.close();
            } catch (IOException ignored) {
            }

            throw e;
        }
    }

    /**
     * Stops the server and closes active client connections.
     */
    public synchronized void stop() {

        if (!running) {
            return;
        }

        running = false;

        if (selector != null) {
            selector.wakeup();
        }

        if (selectorThread != null
                && Thread.currentThread() != selectorThread) {

            try {
                selectorThread.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    public boolean isRunning() {
        return running;
    }

    // =========================================================
    // SELECTOR LOOP
    // =========================================================

    /**
     * Main NIO event loop.
     *
     * A single thread handles all client socket events.
     */
    private void runSelectorLoop() {

        try {

            while (running) {

                selector.select(SELECT_TIMEOUT_MS);

                processSelectorTasks();

                Iterator<SelectionKey> iterator =
                        selector.selectedKeys().iterator();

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

                    } catch (IOException | RuntimeException e) {

                        Object attachment = key.attachment();

                        if (attachment instanceof Session session) {
                            disconnect(session);
                        }
                    }
                }

                updateWriteInterests();

                checkHelloTimeouts();
            }

        } catch (IOException e) {

            if (running) {
                System.err.println(
                        "NIO selector failed: " + e.getMessage()
                );
            }

        } finally {

            running = false;

            closeAllConnections();

            try {

                if (serverChannel != null) {
                    serverChannel.close();
                }

                if (selector != null) {
                    selector.close();
                }

            } catch (IOException ignored) {
            }

            System.out.println("NIO Gateway stopped");
        }
    }

    /**
     * Processes tasks submitted by other threads.
     *
     * SocketChannel and SelectionKey operations remain
     * controlled by the selector thread.
     */
    private void processSelectorTasks() {

        Runnable task;

        while ((task = selectorTasks.poll()) != null) {

            try {
                task.run();
            } catch (RuntimeException e) {
                System.err.println(
                        "Selector task failed: " + e.getMessage()
                );
            }
        }
    }

    // =========================================================
    // CONNECTION ACCEPTANCE
    // =========================================================

    /**
     * Accepts incoming TCP client connections.
     */
    private void acceptConnections() throws IOException {

        SocketChannel client;

        while ((client = serverChannel.accept()) != null) {

            client.configureBlocking(false);

            Session session = new Session(client);

            SelectionKey key = client.register(
                    selector,
                    SelectionKey.OP_READ,
                    session
            );

            session.key = key;

            System.out.println(
                    "Client connected: " + session.remoteAddress()
            );
        }
    }

    // =========================================================
    // CLIENT READING AND MESSAGE FRAMING
    // =========================================================

    /**
     * Reads incoming bytes from a client.
     *
     * TCP is a stream protocol, so one read operation
     * does not necessarily contain one complete message.
     */
    private void readFromClient(SelectionKey key) throws IOException {

        Session session = (Session) key.attachment();

        ByteBuffer buffer = ByteBuffer.allocate(READ_BUFFER_SIZE);

        int bytesRead = session.channel.read(buffer);

        if (bytesRead == -1) {
            disconnect(session);
            return;
        }

        if (bytesRead == 0) {
            return;
        }

        buffer.flip();

        while (buffer.hasRemaining()) {

            byte current = buffer.get();

            if (current == '\n') {

                String line;

                try {

                    line = session.finishLine();

                } catch (CharacterCodingException e) {

                    rejectSession(
                            session,
                            "BAD_MESSAGE",
                            "Invalid UTF-8 message"
                    );

                    return;
                }

                processIncomingMessage(session, line);

                if (!session.isOpen() || session.closeAfterWrite) {
                    return;
                }

            } else {

                if (!session.appendByte(current)) {

                    rejectSession(
                            session,
                            "BAD_MESSAGE",
                            "Message exceeds maximum length"
                    );

                    return;
                }
            }
        }
    }

    // =========================================================
    // MESSAGE PROCESSING
    // =========================================================

    /**
     * Decodes and processes a complete incoming protocol message.
     */
    private void processIncomingMessage(
            Session session,
            String line) {

        try {

            Message message = MessageCodec.decode(line);

            // First message must be HELLO.
            if (!session.isAuthenticated()) {
                authenticate(session, message);
                return;
            }

            // HELLO cannot be repeated.
            if (message.type() == MessageType.HELLO) {

                rejectSession(
                        session,
                        "BAD_MESSAGE",
                        "HELLO has already been received"
                );

                return;
            }

            // PING is handled directly by the gateway.
            if (message.type() == MessageType.PING) {

                if (message.fieldCount() != 0) {

                    rejectSession(
                            session,
                            "BAD_MESSAGE",
                            "PING must not contain fields"
                    );

                    return;
                }

                session.send(
                        new Message(MessageType.PONG, List.of())
                );

                return;
            }

            // All other valid messages are handled by M4.
            session.dispatch(
                    () -> handler.onMessage(session, message)
            );

        } catch (RuntimeException e) {

            rejectSession(
                    session,
                    "BAD_MESSAGE",
                    "Invalid protocol message"
            );
        }
    }

    // =========================================================
    // HELLO AUTHENTICATION
    // =========================================================

    /**
     * Authenticates a newly connected client.
     */
    private void authenticate(
            Session session,
            Message message) {

        if (message.type() != MessageType.HELLO
                || message.fieldCount() != 1) {

            rejectSession(
                    session,
                    "NOT_AUTHENTICATED",
                    "HELLO must be the first message"
            );

            return;
        }

        String token = message.getField(0);

        Optional<String> username;

        try {

            username = tokenVerifier.verify(token);

        } catch (RuntimeException e) {

            username = Optional.empty();
        }

        if (username.isEmpty()) {

            rejectSession(
                    session,
                    "BAD_TOKEN",
                    "Invalid or expired token"
            );

            return;
        }

        session.setUsername(username.get());

        // WELCOME is enqueued before game callbacks can send messages.
        session.send(
                new Message(
                        MessageType.WELCOME,
                        List.of(username.get())
                )
        );

        // Per-session executor preserves callback order.
        session.dispatch(
                () -> handler.onConnect(session)
        );

        System.out.println(
                "Client authenticated: " + username.get()
        );
    }

    /**
     * Sends an error and closes the connection after queued
     * output has been written.
     */
    private void rejectSession(
            Session session,
            String errorCode,
            String description) {

        if (!session.isOpen()) {
            return;
        }

        session.send(
                new Message(
                        MessageType.ERROR,
                        List.of(errorCode, description)
                )
        );

        session.closeAfterFlush();
    }

    // =========================================================
    // OUTGOING MESSAGE HANDLING
    // =========================================================

    /**
     * Writes pending outgoing messages to a client.
     *
     * Partial writes are handled by keeping the remaining
     * ByteBuffer in the session's outgoing queue.
     */
    private void writeToClient(SelectionKey key) throws IOException {

        Session session = (Session) key.attachment();

        synchronized (session.writeQueue) {

            while (!session.writeQueue.isEmpty()) {

                ByteBuffer buffer = session.writeQueue.peek();

                int before = buffer.remaining();

                session.channel.write(buffer);

                int written = before - buffer.remaining();

                session.pendingWriteBytes -= written;

                if (buffer.hasRemaining()) {
                    break;
                }

                session.writeQueue.poll();
            }

            if (session.writeQueue.isEmpty()) {

                if (session.closeAfterWrite) {
                    disconnect(session);
                    return;
                }

                key.interestOps(
                        key.interestOps() & ~SelectionKey.OP_WRITE
                );
            }
        }
    }

    /**
     * Enables OP_WRITE when a client has pending outgoing data.
     */
    private void updateWriteInterests() {

        for (SelectionKey key : selector.keys()) {

            if (!key.isValid()) {
                continue;
            }

            Object attachment = key.attachment();

            if (!(attachment instanceof Session session)) {
                continue;
            }

            try {

                synchronized (session.writeQueue) {

                    if (!key.isValid()) {
                        continue;
                    }

                    if (!session.writeQueue.isEmpty()) {

                        key.interestOps(
                                key.interestOps() | SelectionKey.OP_WRITE
                        );

                    } else {

                        key.interestOps(
                                key.interestOps() & ~SelectionKey.OP_WRITE
                        );

                        if (session.closeAfterWrite) {
                            disconnect(session);
                        }
                    }
                }

            } catch (CancelledKeyException ignored) {
            }
        }
    }

    // =========================================================
    // TIMEOUT MANAGEMENT
    // =========================================================

    /**
     * Disconnects clients that do not authenticate within
     * the allowed HELLO timeout.
     */
    private void checkHelloTimeouts() {

        long now = System.currentTimeMillis();

        for (SelectionKey key : selector.keys()) {

            if (!key.isValid()) {
                continue;
            }

            Object attachment = key.attachment();

            if (attachment instanceof Session session) {

                if (!session.isAuthenticated()
                        && now - session.connectedAt > HELLO_TIMEOUT_MS) {

                    disconnect(session);
                }
            }
        }
    }

    // =========================================================
    // DISCONNECTION AND CLEANUP
    // =========================================================

    /**
     * Disconnects a client exactly once.
     */
    private void disconnect(Session session) {

        if (!session.open.compareAndSet(true, false)) {
            return;
        }

        if (session.key != null) {
            session.key.cancel();
        }

        try {
            session.channel.close();
        } catch (IOException ignored) {
        }

        synchronized (session.writeQueue) {

            session.writeQueue.clear();

            session.pendingWriteBytes = 0;
        }

        // onDisconnect is queued after previously submitted callbacks.
        if (session.isAuthenticated()) {

            session.dispatch(
                    () -> handler.onDisconnect(session)
            );
        }

        System.out.println(
                "Client disconnected: " + session.remoteAddress()
        );
    }

    /**
     * Closes every active client during server shutdown.
     */
    private void closeAllConnections() {

        if (selector == null || !selector.isOpen()) {
            return;
        }

        try {

            for (SelectionKey key : selector.keys()) {

                Object attachment = key.attachment();

                if (attachment instanceof Session session) {
                    disconnect(session);
                }
            }

        } catch (java.nio.channels.ClosedSelectorException ignored) {
        }
    }

    // =========================================================
    // CLIENT SESSION IMPLEMENTATION
    // =========================================================

    /**
     * Represents one connected client.
     *
     * Each client has independent input and output buffers,
     * authentication information and callback ordering.
     */
    private final class Session implements ClientSession {

        private final String id = UUID.randomUUID().toString();

        private final SocketChannel channel;

        private final SocketAddress remoteAddress;

        private final long connectedAt = System.currentTimeMillis();

        private final AtomicBoolean open = new AtomicBoolean(true);

        private final ByteArrayOutputStream inputLine =
                new ByteArrayOutputStream();

        private final Queue<ByteBuffer> writeQueue =
                new ArrayDeque<>();

        private final SerialExecutor serialExecutor =
                new SerialExecutor(handlerExecutor);

        private volatile String username;

        private volatile boolean closeAfterWrite;

        private SelectionKey key;

        // Accessed only while synchronized on writeQueue.
        private int pendingWriteBytes;

        private Session(SocketChannel channel) throws IOException {

            this.channel = channel;

            this.remoteAddress = channel.getRemoteAddress();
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
            return remoteAddress;
        }

        /**
         * Thread-safe, non-blocking send operation.
         *
         * Messages are added to the outgoing queue and written
         * later by the selector thread.
         */
        @Override
        public void send(Message message) {

            if (!isOpen() || closeAfterWrite) {
                return;
            }

            final byte[] data;

            try {

                String encoded = MessageCodec.encode(message) + "\n";

                data = encoded.getBytes(StandardCharsets.UTF_8);

            } catch (RuntimeException e) {

                close();
                return;
            }

            boolean queueOverflow = false;

            synchronized (writeQueue) {

                if (!isOpen() || closeAfterWrite) {
                    return;
                }

                if (pendingWriteBytes + data.length
                        > MAX_PENDING_WRITE_BYTES) {

                    queueOverflow = true;

                } else {

                    writeQueue.offer(ByteBuffer.wrap(data));

                    pendingWriteBytes += data.length;
                }
            }

            if (queueOverflow) {
                close();
                return;
            }

            wakeupSelector();
        }

        /**
         * Requests that the selector thread close this session.
         */
        @Override
        public void close() {

            selectorTasks.offer(() -> disconnect(this));

            wakeupSelector();
        }

        /**
         * Marks the session to close after all queued messages
         * have been successfully written.
         *
         * Called by the selector thread.
         */
        private void closeAfterFlush() {

            closeAfterWrite = true;

            wakeupSelector();
        }

        private boolean isOpen() {
            return open.get();
        }

        private boolean isAuthenticated() {
            return username != null;
        }

        private void setUsername(String username) {
            this.username = username;
        }

        /**
         * Adds one incoming byte to the current message.
         */
        private boolean appendByte(byte value) {

            if (inputLine.size() >= MAX_LINE_BYTES) {
                return false;
            }

            inputLine.write(value);

            return true;
        }

        /**
         * Completes the current line and converts it from UTF-8.
         */
        private String finishLine()
                throws CharacterCodingException {

            byte[] data = inputLine.toByteArray();

            inputLine.reset();

            int length = data.length;

            // Remove CR from CRLF line endings.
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
         * Submits a callback to this session's serial executor.
         */
        private void dispatch(Runnable callback) {

            serialExecutor.execute(callback);
        }

        private void wakeupSelector() {

            Selector currentSelector = selector;

            if (currentSelector != null && currentSelector.isOpen()) {
                currentSelector.wakeup();
            }
        }
    }

    // =========================================================
    // SERIAL EXECUTOR
    // =========================================================

    /**
     * Guarantees sequential execution of callbacks belonging
     * to one client session.
     *
     * Different sessions use the shared executor concurrently.
     */
    private static final class SerialExecutor implements Executor {

        private final Executor executor;

        private final Queue<Runnable> tasks = new ArrayDeque<>();

        private Runnable active;

        private SerialExecutor(Executor executor) {
            this.executor = executor;
        }

        @Override
        public synchronized void execute(Runnable command) {

            tasks.offer(() -> {

                try {

                    command.run();

                } finally {

                    scheduleNext();
                }
            });

            if (active == null) {
                scheduleNext();
            }
        }

        private synchronized void scheduleNext() {

            active = tasks.poll();

            if (active == null) {
                return;
            }

            try {

                executor.execute(active);

            } catch (RejectedExecutionException e) {

                // Never execute game logic on the selector thread.
                active = null;

                tasks.clear();

                System.err.println(
                        "Handler executor rejected a callback"
                );
            }
        }
    }
}
