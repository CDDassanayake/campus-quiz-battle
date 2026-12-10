package com.quizbattle.client.ui.audio;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Properties;

/** Called only on the audio worker, never from a controller or state observer. */
public final class AudioPreferences {
    private final Path path;
    public AudioPreferences(Path path) { this.path = path; }
    public static Path defaultPath() {
        return Path.of(System.getProperty("quizbattle.audio.preferences",
                Path.of(System.getProperty("user.home"), ".campus-quiz-battle", "audio.properties").toString()));
    }
    public AudioSettings load() {
        Properties p = new Properties();
        try (var input = Files.newInputStream(path)) {
            p.load(input);
            return new AudioSettings(Double.parseDouble(p.getProperty("volume", ".55")),
                    flag(p, "effects", true), flag(p, "music", false), flag(p, "muted", false));
        } catch (IOException | IllegalArgumentException | SecurityException e) { return AudioSettings.DEFAULT; }
    }
    private static boolean flag(Properties p, String key, boolean fallback) {
        return switch (p.getProperty(key, "")) { case "true" -> true; case "false" -> false; default -> fallback; };
    }
    public void save(AudioSettings settings) throws IOException {
        Path absolute = path.toAbsolutePath(); Files.createDirectories(absolute.getParent());
        Properties p = new Properties(); p.setProperty("volume", Double.toString(settings.volume()));
        p.setProperty("effects", Boolean.toString(settings.effects()));
        p.setProperty("music", Boolean.toString(settings.music())); p.setProperty("muted", Boolean.toString(settings.muted()));
        Path temp = Files.createTempFile(absolute.getParent(), "audio-", ".tmp");
        try {
            try (var output = Files.newOutputStream(temp)) { p.store(output, "Campus Quiz Battle audio preferences"); }
            try { Files.move(temp, absolute, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (java.nio.file.AtomicMoveNotSupportedException e) { Files.move(temp, absolute, StandardCopyOption.REPLACE_EXISTING); }
        } finally { Files.deleteIfExists(temp); }
    }
}
