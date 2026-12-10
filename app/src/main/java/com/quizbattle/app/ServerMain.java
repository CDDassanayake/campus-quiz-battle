package com.quizbattle.app;

import com.quizbattle.common.AppConfig;
import com.quizbattle.common.ServerInfo;
import com.quizbattle.game.RoomManager;
import com.quizbattle.gateway.NioGatewayServer;
import com.quizbattle.security.HmacTokenService;
import com.quizbattle.security.TlsAuthServer;
import com.quizbattle.security.UserStore;
import com.quizbattle.udp.UdpLiveFeedPublisher;
import com.quizbattle.udp.UdpServerAnnouncer;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;

/**
 * Production server entry point for Campus Quiz Battle.
 * Wires configuration, M5 TLS auth and HMAC token service, M3 UDP discovery and live feed,
 * M4 RoomManager, and M1 NIO Gateway, with orderly shutdown cleanup.
 */
public final class ServerMain implements AutoCloseable {

    private static final String DEFAULT_CONFIG_PATH = "config/server.properties";

    private final TlsAuthServer tlsAuthServer;
    private final UdpLiveFeedPublisher liveFeedPublisher;
    private final RoomManager roomManager;
    private final NioGatewayServer gatewayServer;
    private final UdpServerAnnouncer serverAnnouncer;
    private final AppConfig config;
    private boolean closed;

    private ServerMain(
            AppConfig config,
            TlsAuthServer tlsAuthServer,
            UdpLiveFeedPublisher liveFeedPublisher,
            RoomManager roomManager,
            NioGatewayServer gatewayServer,
            UdpServerAnnouncer serverAnnouncer) {
        this.config = config;
        this.tlsAuthServer = tlsAuthServer;
        this.liveFeedPublisher = liveFeedPublisher;
        this.roomManager = roomManager;
        this.gatewayServer = gatewayServer;
        this.serverAnnouncer = serverAnnouncer;
    }

    public static ServerMain start(AppConfig config) throws IOException {
        Objects.requireNonNull(config, "config");

        String tokenSecret = resolveSecret("QB_TOKEN_SECRET", config.getString("qb.token.secret"));
        if (tokenSecret == null || tokenSecret.isBlank()) {
            throw new IllegalStateException(
                    "QB_TOKEN_SECRET environment variable is not set. "
                    + "Set a random secret (32+ characters) before starting the server.");
        }

        String keystorePassword = resolveSecret("QB_KEYSTORE_PASSWORD", config.getString("qb.keystore.password"));
        if (keystorePassword == null || keystorePassword.isBlank()) {
            throw new IllegalStateException(
                    "QB_KEYSTORE_PASSWORD environment variable is not set. "
                    + "Set the PKCS12 keystore password before starting the server.");
        }

        String keystorePath = config.getString("security.keystore.path", "secrets/keystore.p12");
        if (!Files.isRegularFile(Path.of(keystorePath))) {
            throw new IllegalStateException(
                    "Server keystore not found at '" + Path.of(keystorePath).toAbsolutePath() + "'. "
                    + "Generate it first using scripts\\generate-keystore.bat (Windows) or scripts/generate-keystore.sh (Linux/macOS).");
        }

        String serverName = config.getString("server.name", "Quiz Battle Server");
        int gatewayPort = config.getInt("gateway.port", 5050);
        int tlsPort = config.getInt("tls.auth.port", 5443);
        int discoveryPort = config.getInt("udp.discovery.port", 5051);
        int feedPort = config.getInt("udp.feed.port", 5052);
        String feedMode = config.getString("udp.feed.mode", "broadcast");
        long tokenTtlMinutes = config.getInt("security.token.ttl.minutes", 60);

        UserStore userStore = new UserStore();
        HmacTokenService tokenService = new HmacTokenService(tokenSecret, tokenTtlMinutes);

        TlsAuthServer tlsAuthServer = null;
        UdpLiveFeedPublisher liveFeedPublisher = null;
        RoomManager roomManager = null;
        NioGatewayServer gatewayServer = null;
        UdpServerAnnouncer serverAnnouncer = null;

        try {
            tlsAuthServer = new TlsAuthServer(config, userStore, tokenService);
            tlsAuthServer.start();

            liveFeedPublisher = new UdpLiveFeedPublisher(config);
            roomManager = new RoomManager(config, liveFeedPublisher);
            gatewayServer = new NioGatewayServer(
                    gatewayPort,
                    roomManager,
                    tokenService,
                    roomManager.executor());
            gatewayServer.start();

            serverAnnouncer = new UdpServerAnnouncer(config);
            serverAnnouncer.start(new ServerInfo(serverName, "0.0.0.0", gatewayPort, tlsPort));

            System.out.println("====================================================");
            System.out.println("Campus Quiz Battle Server started: " + serverName);
            System.out.println("  TCP NIO Gateway : " + gatewayPort);
            System.out.println("  TLS Auth Server : " + tlsPort);
            System.out.println("  UDP Discovery   : " + discoveryPort);
            System.out.println("  UDP Live Feed   : " + feedPort + " (" + feedMode + ")");
            System.out.println("====================================================");

            return new ServerMain(
                    config,
                    tlsAuthServer,
                    liveFeedPublisher,
                    roomManager,
                    gatewayServer,
                    serverAnnouncer);
        } catch (IOException | RuntimeException e) {
            closeQuietly(serverAnnouncer);
            closeQuietly(tlsAuthServer);
            if (gatewayServer != null) {
                gatewayServer.stop();
            }
            closeQuietly(roomManager);
            closeQuietly(liveFeedPublisher);
            throw e;
        }
    }

    public boolean isRunning() {
        return !closed && gatewayServer.isRunning();
    }

    public AppConfig config() {
        return config;
    }

    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        System.out.println("Shutting down Campus Quiz Battle Server...");
        closeQuietly(serverAnnouncer);
        closeQuietly(tlsAuthServer);
        gatewayServer.stop();
        closeQuietly(roomManager);
        closeQuietly(liveFeedPublisher);
        System.out.println("Campus Quiz Battle Server stopped.");
    }

    private static void closeQuietly(AutoCloseable closeable) {
        if (closeable != null) {
            try {
                closeable.close();
            } catch (Exception ignored) {
            }
        }
    }

    private static String resolveSecret(String envName, String configFallback) {
        String value = System.getenv(envName);
        if (value != null && !value.isBlank()) {
            return value;
        }
        return configFallback;
    }

    public static void main(String[] args) {
        String requestedPath = args.length > 0 ? args[0] : DEFAULT_CONFIG_PATH;
        String resolvedPath = ClientMain.resolveConfigPath(requestedPath);

        try {
            AppConfig config = AppConfig.load(resolvedPath);
            ServerMain server = start(config);
            Runtime.getRuntime().addShutdownHook(new Thread(server::close, "quiz-battle-shutdown"));
        } catch (Exception e) {
            System.err.println("Failed to start Campus Quiz Battle Server: " + e.getMessage());
            System.exit(1);
        }
    }
}
