package com.quizbattle.app;

import com.quizbattle.client.service.GameClientService;
import com.quizbattle.client.ui.ConsoleClient;
import com.quizbattle.client.ui.GuiLauncher;
import com.quizbattle.common.AppConfig;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Production client launcher for Campus Quiz Battle.
 * Starts the JavaFX GUI by default (wired via {@link AppGuiServiceProvider}),
 * or the interactive console client when {@code --console} is passed.
 */
public final class ClientMain {

    private static final String DEFAULT_CONFIG_PATH = "config/client.properties";

    private ClientMain() {
    }

    public static void main(String[] args) throws IOException {
        boolean consoleMode = false;
        String configPath = DEFAULT_CONFIG_PATH;
        for (String arg : args) {
            if ("--console".equalsIgnoreCase(arg)) {
                consoleMode = true;
            } else if (!arg.startsWith("-")) {
                configPath = arg;
            }
        }

        if (!consoleMode) {
            GuiLauncher.main(args);
            return;
        }

        String resolvedPath = resolveConfigPath(configPath);
        AppConfig config = AppConfig.load(resolvedPath);
        try (GameClientService service = new AppGuiServiceProvider().create(config);
             ConsoleClient console = ConsoleClient.system(service, config)) {
            console.run();
        }
    }

    static String resolveConfigPath(String requested) {
        if (Files.exists(Path.of(requested))) {
            return requested;
        }
        Path parent = Path.of("..", requested);
        if (Files.exists(parent)) {
            return parent.toString();
        }
        return requested;
    }
}
