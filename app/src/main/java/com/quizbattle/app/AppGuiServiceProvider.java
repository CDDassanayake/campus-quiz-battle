package com.quizbattle.app;

import com.quizbattle.client.ClientTimeouts;
import com.quizbattle.client.service.GameClientService;
import com.quizbattle.client.ui.GuiServiceProvider;
import com.quizbattle.common.AppConfig;
import com.quizbattle.common.LiveFeedReceiver;
import com.quizbattle.common.SecureLoginClient;
import com.quizbattle.common.ServerFinder;
import com.quizbattle.security.TlsSecureLoginClient;
import com.quizbattle.udp.UdpLiveFeedReceiver;
import com.quizbattle.udp.UdpServerFinder;

import java.io.IOException;
import java.util.function.Supplier;

/**
 * ServiceLoader provider that wires the M2 JavaFX client to M3 UDP discovery/feed
 * and M5 TLS authentication.
 */
public final class AppGuiServiceProvider implements GuiServiceProvider {

    @Override
    public GameClientService create(AppConfig config) throws IOException {
        AppConfig effective = config == null ? AppConfig.load("config/client.properties") : config;
        String certPath = effective.getString("security.server.cert.path", "secrets/server-cert.pem");
        if (certPath == null || certPath.isBlank()) {
            throw new IOException("Configure security.server.cert.path in config/client.properties.");
        }

        ServerFinder finder = new UdpServerFinder(effective);
        SecureLoginClient loginClient = new TlsSecureLoginClient(certPath);
        Supplier<LiveFeedReceiver> receiverFactory = () -> new UdpLiveFeedReceiver(effective);
        return new GameClientService(
                finder,
                loginClient,
                receiverFactory,
                ClientTimeouts.fromConfig(effective));
    }
}
