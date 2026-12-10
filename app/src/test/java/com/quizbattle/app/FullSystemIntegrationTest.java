package com.quizbattle.app;

import com.quizbattle.client.model.ClientGameState.Snapshot;
import com.quizbattle.client.model.GameStatus;
import com.quizbattle.client.model.RoomInfo;
import com.quizbattle.client.service.GameClientService;
import com.quizbattle.client.ui.GuiServiceProvider;
import com.quizbattle.common.AppConfig;
import com.quizbattle.common.Message;
import com.quizbattle.common.MessageCodec;
import com.quizbattle.common.MessageType;
import com.quizbattle.common.ServerInfo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.DatagramSocket;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.ServiceLoader;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end integration tests exercising real M1 NIO Gateway, M2 GameClientService,
 * M3 UDP Discovery & Live Feed, M4 RoomManager, and M5 TLS Auth + HMAC tokens.
 */
class FullSystemIntegrationTest {

    @TempDir
    Path tempDir;

    @Test
    void serviceLoaderRegistersAppGuiServiceProvider() {
        var providers = ServiceLoader.load(GuiServiceProvider.class).stream()
                .map(ServiceLoader.Provider::get)
                .toList();
        assertFalse(providers.isEmpty(), "GuiServiceProvider must be registered via ServiceLoader");
        assertTrue(providers.stream().anyMatch(AppGuiServiceProvider.class::isInstance));
    }

    @Test
    void fullMultiClientGameplayWithDiscoveryTlsNioAndUdpFeed() throws Exception {
        TestEnv env = createTestEnv();

        try (ServerMain server = ServerMain.start(env.serverConfig())) {
            assertTrue(server.isRunning());

            GuiServiceProvider provider = ServiceLoader.load(GuiServiceProvider.class)
                    .findFirst()
                    .orElseThrow();

            try (GameClientService alice = provider.create(env.clientConfig());
                 GameClientService bob = provider.create(env.clientConfig())) {

                // 1. UDP server discovery
                List<ServerInfo> discovered = alice.discoverServers(Duration.ofSeconds(2))
                        .get(5, TimeUnit.SECONDS);
                ServerInfo target = discovered.stream()
                        .filter(s -> s.gatewayPort() == env.gatewayPort() && s.tlsPort() == env.tlsPort())
                        .findFirst()
                        .orElseThrow(() -> new AssertionError("Server not discovered via UDP: " + discovered));
                assertEquals("Integration Quiz Server", target.name());

                // 2. TLS registration & login + NIO TCP HELLO/WELCOME
                alice.register(target, "alice", "secret123".toCharArray()).get(10, TimeUnit.SECONDS);
                bob.register(target, "bob", "secret456".toCharArray()).get(10, TimeUnit.SECONDS);

                alice.login(target, "alice", "secret123".toCharArray()).get(10, TimeUnit.SECONDS);
                bob.login(target, "bob", "secret456".toCharArray()).get(10, TimeUnit.SECONDS);

                assertTrue(alice.state().snapshot().authenticated());
                assertEquals("alice", alice.state().snapshot().username());
                assertTrue(bob.state().snapshot().authenticated());
                assertEquals("bob", bob.state().snapshot().username());

                // 3. Tampered token is rejected by NIO gateway
                try (GameClientService intruder = provider.create(env.clientConfig())) {
                    assertThrows(Exception.class, () ->
                            intruder.connect(target, "invalid.tampered.token").get(5, TimeUnit.SECONDS));
                }

                // 4. Unauthenticated TCP message without HELLO is rejected with ERROR|NOT_AUTHENTICATED
                try (Socket raw = new Socket("127.0.0.1", env.gatewayPort());
                     BufferedWriter out = new BufferedWriter(new OutputStreamWriter(raw.getOutputStream(), StandardCharsets.UTF_8));
                     BufferedReader in = new BufferedReader(new InputStreamReader(raw.getInputStream(), StandardCharsets.UTF_8))) {
                    raw.setSoTimeout(3000);
                    out.write(MessageCodec.encode(new Message(MessageType.LIST_ROOMS, List.of())) + "\n");
                    out.flush();
                    String line = in.readLine();
                    assertNotNull(line);
                    Message decoded = MessageCodec.decode(line);
                    assertEquals(MessageType.ERROR, decoded.type());
                    assertEquals("NOT_AUTHENTICATED", decoded.getField(0));
                }

                // 5. Room creation, listing, joining, and start
                assertTrue(alice.refreshRooms().get(5, TimeUnit.SECONDS).isEmpty());
                alice.createRoom("Campus Battle", 2).get(5, TimeUnit.SECONDS);
                Snapshot aliceWaiting = awaitState(alice, s -> s.status() == GameStatus.WAITING_ROOM);
                assertTrue(aliceWaiting.host());

                List<RoomInfo> rooms = bob.refreshRooms().get(5, TimeUnit.SECONDS);
                assertEquals(1, rooms.size());
                assertEquals("Campus Battle", rooms.get(0).name());

                bob.joinRoom(rooms.get(0).id()).get(5, TimeUnit.SECONDS);
                awaitState(bob, s -> s.status() == GameStatus.WAITING_ROOM && !s.host());
                awaitState(alice, s -> s.knownPlayers().contains("bob"));

                alice.startGame().get(5, TimeUnit.SECONDS);

                // 6. Question 1 + UDP countdown + answers + round result + UDP leaderboard
                Snapshot q1Alice = awaitState(alice, s ->
                        s.status() == GameStatus.QUESTION_ACTIVE && s.question() != null && s.question().number() == 1);
                Snapshot q1Bob = awaitState(bob, s ->
                        s.status() == GameStatus.QUESTION_ACTIVE && s.question() != null && s.question().number() == 1);

                // Wait until at least one UDP countdown tick is processed or remainingSeconds <= limit
                awaitState(alice, s -> s.remainingSeconds() != null && s.remainingSeconds() <= 5);

                alice.submitAnswer(q1Alice.question(), 0).get(5, TimeUnit.SECONDS);
                bob.submitAnswer(q1Bob.question(), 1).get(5, TimeUnit.SECONDS);

                awaitState(alice, s -> s.status() == GameStatus.ROUND_RESULT);
                awaitState(bob, s -> s.status() == GameStatus.ROUND_RESULT);

                // Verify UDP live leaderboard update was received (on at least one client)
                awaitState(alice, s -> !s.leaderboard().isEmpty() && s.leaderboardRevision() > 0);

                // 7. Question 2 -> GAME_OVER
                Snapshot q2Alice = awaitState(alice, s ->
                        s.status() == GameStatus.QUESTION_ACTIVE && s.question() != null && s.question().number() == 2);
                Snapshot q2Bob = awaitState(bob, s ->
                        s.status() == GameStatus.QUESTION_ACTIVE && s.question() != null && s.question().number() == 2);

                alice.submitAnswer(q2Alice.question(), 2).get(5, TimeUnit.SECONDS);
                bob.submitAnswer(q2Bob.question(), 3).get(5, TimeUnit.SECONDS);

                Snapshot finalAlice = awaitState(alice, s -> s.status() == GameStatus.GAME_OVER);
                Snapshot finalBob = awaitState(bob, s -> s.status() == GameStatus.GAME_OVER);
                assertNotNull(finalAlice.finalResult());
                assertEquals(2, finalAlice.finalResult().standings().size());
                assertEquals(finalAlice.finalResult().winner(), finalBob.finalResult().winner());

                // 8. Client disconnect does not crash server
                bob.disconnect().get(5, TimeUnit.SECONDS);
                alice.ping().get(5, TimeUnit.SECONDS);
                awaitState(alice, s -> s.lastPong() != null);
            }
        }
    }

    @Test
    void midGameDisconnectDoesNotStallRemainingPlayer() throws Exception {
        TestEnv env = createTestEnv();

        try (ServerMain server = ServerMain.start(env.serverConfig())) {
            GuiServiceProvider provider = ServiceLoader.load(GuiServiceProvider.class)
                    .findFirst()
                    .orElseThrow();

            try (GameClientService alice = provider.create(env.clientConfig());
                 GameClientService bob = provider.create(env.clientConfig())) {

                ServerInfo target = new ServerInfo("Local", "127.0.0.1", env.gatewayPort(), env.tlsPort());
                alice.register(target, "alice", "pass1234".toCharArray()).get(10, TimeUnit.SECONDS);
                bob.register(target, "bob", "pass1234".toCharArray()).get(10, TimeUnit.SECONDS);
                alice.login(target, "alice", "pass1234".toCharArray()).get(10, TimeUnit.SECONDS);
                bob.login(target, "bob", "pass1234".toCharArray()).get(10, TimeUnit.SECONDS);

                alice.createRoom("Disconnect Room", 1).get(5, TimeUnit.SECONDS);
                awaitState(alice, s -> s.status() == GameStatus.WAITING_ROOM);

                List<RoomInfo> rooms = bob.refreshRooms().get(5, TimeUnit.SECONDS);
                bob.joinRoom(rooms.get(0).id()).get(5, TimeUnit.SECONDS);
                awaitState(bob, s -> s.status() == GameStatus.WAITING_ROOM);

                alice.startGame().get(5, TimeUnit.SECONDS);
                Snapshot q1Alice = awaitState(alice, s ->
                        s.status() == GameStatus.QUESTION_ACTIVE && s.question() != null);
                awaitState(bob, s -> s.status() == GameStatus.QUESTION_ACTIVE && s.question() != null);

                // Alice answers, Bob disconnects abruptly mid-round
                alice.submitAnswer(q1Alice.question(), 0).get(5, TimeUnit.SECONDS);
                bob.close();

                // Server closes the round early for the remaining player and finishes the game
                Snapshot finalAlice = awaitState(alice, s -> s.status() == GameStatus.GAME_OVER);
                assertEquals("alice", finalAlice.finalResult().winner());
            }
        }
    }

    private record TestEnv(
            AppConfig serverConfig,
            AppConfig clientConfig,
            int gatewayPort,
            int tlsPort) {
    }

    private TestEnv createTestEnv() throws Exception {
        String keystorePassword = "test-keystore-pass-" + UUID.randomUUID();
        String tokenSecret = "test-token-secret-32-chars-" + UUID.randomUUID();

        Path keystorePath = tempDir.resolve("keystore.p12");
        Path certPath = tempDir.resolve("server-cert.pem");

        runKeytool(
                "keytool", "-genkeypair",
                "-alias", "quizserver",
                "-keyalg", "RSA",
                "-keysize", "2048",
                "-storetype", "PKCS12",
                "-keystore", keystorePath.toString(),
                "-storepass", keystorePassword,
                "-validity", "2",
                "-dname", "CN=localhost, OU=QuizBattle, O=Campus, C=LK",
                "-ext", "SAN=dns:localhost,ip:127.0.0.1");

        runKeytool(
                "keytool", "-exportcert",
                "-alias", "quizserver",
                "-keystore", keystorePath.toString(),
                "-storepass", keystorePassword,
                "-rfc",
                "-file", certPath.toString());

        int gatewayPort = freeTcpPort();
        int tlsPort = freeTcpPort();
        int discoveryPort = freeUdpPort();
        int feedPort = freeUdpPort();

        Path serverProps = tempDir.resolve("server.properties");
        Files.writeString(serverProps, String.join("\n",
                "server.name=Integration Quiz Server",
                "gateway.port=" + gatewayPort,
                "tls.auth.port=" + tlsPort,
                "security.keystore.path=" + keystorePath.toString().replace("\\", "/"),
                "security.token.ttl.minutes=10",
                "qb.keystore.password=" + keystorePassword,
                "qb.token.secret=" + tokenSecret,
                "udp.discovery.port=" + discoveryPort,
                "udp.feed.port=" + feedPort,
                "udp.feed.mode=broadcast",
                "udp.multicast.group=230.0.0.1",
                "game.handler.pool.size=4",
                "game.question.time.seconds=5",
                "game.round.gap.millis=150",
                "game.questions.file=questions/sample-questions.csv"));

        Path clientProps = tempDir.resolve("client.properties");
        Files.writeString(clientProps, String.join("\n",
                "client.server.host=",
                "client.gateway.port=" + gatewayPort,
                "client.tls.port=" + tlsPort,
                "udp.discovery.port=" + discoveryPort,
                "udp.feed.port=" + feedPort,
                "udp.feed.mode=broadcast",
                "udp.multicast.group=230.0.0.1",
                "security.server.cert.path=" + certPath.toString().replace("\\", "/")));

        return new TestEnv(
                AppConfig.load(serverProps.toString()),
                AppConfig.load(clientProps.toString()),
                gatewayPort,
                tlsPort);
    }

    private static Snapshot awaitState(GameClientService client, Predicate<Snapshot> condition)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            Snapshot snapshot = client.state().snapshot();
            if (condition.test(snapshot)) {
                return snapshot;
            }
            Thread.sleep(25);
        }
        Snapshot last = client.state().snapshot();
        fail("Timed out waiting for client state; last status=" + last.status()
                + ", notice=" + last.notice() + ", error=" + last.errorCode());
        return last;
    }

    private static void runKeytool(String... command) throws Exception {
        Process process = new ProcessBuilder(command)
                .redirectErrorStream(true)
                .start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int exit = process.waitFor();
        if (exit != 0) {
            throw new IOException("keytool failed (" + exit + "): " + output);
        }
    }

    private static int freeTcpPort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static int freeUdpPort() throws IOException {
        try (DatagramSocket socket = new DatagramSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
