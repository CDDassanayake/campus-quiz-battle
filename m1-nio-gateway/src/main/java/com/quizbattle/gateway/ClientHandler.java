
package com.quizbattle.gateway;

import com.quizbattle.common.Message;
import com.quizbattle.common.MessageCodec;
import com.quizbattle.common.MessageHandler;
import com.quizbattle.common.MessageType;
import com.quizbattle.common.TokenVerifier;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

final class ClientHandler {

    private final MessageHandler gameHandler;
    private final TokenVerifier tokenVerifier;

    ClientHandler(
            MessageHandler gameHandler,
            TokenVerifier tokenVerifier) {

        this.gameHandler = Objects.requireNonNull(
                gameHandler, "gameHandler"
        );

        this.tokenVerifier = Objects.requireNonNull(
                tokenVerifier, "tokenVerifier"
        );
    }

    /**
     * Decodes and processes one complete message line.
     */
    void handleLine(
            ClientSessionImpl session,
            String line) {

        if (!session.isOpen()
                || session.shouldCloseAfterWrite()) {
            return;
        }

        final Message message;

        try {
            message = MessageCodec.decode(line);

        } catch (RuntimeException exception) {
            reject(
                    session,
                    "BAD_MESSAGE",
                    "Invalid protocol message"
            );
            return;
        }

        if (!session.isAuthenticated()) {
            authenticate(session, message);
            return;
        }

        if (message.type() == MessageType.HELLO) {
            reject(
                    session,
                    "BAD_MESSAGE",
                    "HELLO has already been received"
            );
            return;
        }

        if (message.type() == MessageType.PING) {
            if (message.fieldCount() != 0) {
                reject(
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

        if (!isPermittedGameMessage(message)) {
            reject(
                    session,
                    "BAD_MESSAGE",
                    "Message type is not permitted from a client"
            );
            return;
        }

        if (!hasValidFieldCount(message)) {
            reject(
                    session,
                    "BAD_MESSAGE",
                    "Incorrect number of message fields"
            );
            return;
        }

        // Game logic is never executed on the selector thread.
        session.dispatch(
                () -> gameHandler.onMessage(session, message)
        );
    }

    private void authenticate(
            ClientSessionImpl session,
            Message message) {

        if (message.type() != MessageType.HELLO
                || message.fieldCount() != 1) {

            reject(
                    session,
                    "NOT_AUTHENTICATED",
                    "HELLO must be the first message"
            );
            return;
        }

        String token = message.getField(0);

        if (token == null || token.isBlank()) {
            reject(
                    session,
                    "BAD_TOKEN",
                    "Authentication token is missing"
            );
            return;
        }

        final Optional<String> username;

        try {
            username = tokenVerifier.verify(token);

        } catch (RuntimeException exception) {
            reject(
                    session,
                    "BAD_TOKEN",
                    "Invalid or expired token"
            );
            return;
        }

        if (username == null
                || username.isEmpty()
                || username.get().isBlank()) {

            reject(
                    session,
                    "BAD_TOKEN",
                    "Invalid or expired token"
            );
            return;
        }

        //added
        String authenticatedUsername = username.get();

        if (!authenticatedUsername.matches("[A-Za-z0-9_]{3,16}")) {
            reject(
                    session,
                    "BAD_TOKEN",
                    "Authenticated username has an invalid format"
            );
            return;
        }

        session.setUsername(authenticatedUsername);


        // Queue WELCOME before the game-core onConnect callback.
        session.send(
                new Message(
                        MessageType.WELCOME,
                        List.of(authenticatedUsername)
                )
        );

        session.dispatch(
                () -> gameHandler.onConnect(session)
        );
    }

    private boolean isPermittedGameMessage(Message message) {
        return switch (message.type()) {
            case LIST_ROOMS,
                 CREATE_ROOM,
                 JOIN,
                 LEAVE,
                 START,
                 ANSWER -> true;

            default -> false;
        };
    }

    private boolean hasValidFieldCount(Message message) {
        return switch (message.type()) {
            case LIST_ROOMS, LEAVE, START ->
                    message.fieldCount() == 0;

            case CREATE_ROOM, ANSWER ->
                    message.fieldCount() == 2;

            case JOIN ->
                    message.fieldCount() == 1;

            default -> false;
        };
    }

    private void reject(
            ClientSessionImpl session,
            String errorCode,
            String description) {

        if (!session.isOpen()
                || session.shouldCloseAfterWrite()) {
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

    void disconnected(ClientSessionImpl session) {
        if (session.isAuthenticated()) {
            session.dispatch(
                    () -> gameHandler.onDisconnect(session)
            );
        }
    }
}
