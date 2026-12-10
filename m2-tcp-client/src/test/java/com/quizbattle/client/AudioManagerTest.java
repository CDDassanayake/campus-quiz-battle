package com.quizbattle.client;

import com.quizbattle.client.ui.audio.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** Event/lifecycle tests use an injected sink; they do not claim audible output. */
class AudioManagerTest {
    @TempDir Path directory;
    private static final class Engine implements AudioEngine {
        final List<String> events = new CopyOnWriteArrayList<>();
        volatile String thread;
        boolean fail;
        java.util.concurrent.CountDownLatch entered;
        java.util.concurrent.CountDownLatch release;
        @Override public void load() { thread = Thread.currentThread().getName(); if (fail) { throw new IllegalArgumentException("Missing media"); } }
        @Override public void play(Sound sound, double gain) {
            events.add(sound.name() + ":" + gain);
            if (sound == Sound.CLICK && entered != null) {
                entered.countDown();
                try { release.await(2, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
        }
        @Override public void stopEffects() { events.add("stop"); }
        @Override public void stopCountdown() { events.add("cancel-tick"); }
        @Override public void music(Music music, double gain) { events.add("music:" + music); }
        @Override public void pulse() { }
        @Override public void close() { events.add("dispose"); }
    }
    private AudioManager manager(Engine engine) throws Exception {
        var manager = new AudioManager(engine, new AudioPreferences(directory.resolve("audio.properties")));
        manager.ready().get(3, TimeUnit.SECONDS); return manager;
    }
    private void close(AudioManager manager) throws Exception { manager.close(); assertTrue(manager.awaitTermination(Duration.ofSeconds(3))); }
    private void await(java.util.function.BooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) { Thread.sleep(5); }
        assertTrue(condition.getAsBoolean());
    }

    @Test void settingsRoundTripAndSafeCorruptFileFallback() throws Exception {
        var path = directory.resolve("audio.properties"); var store = new AudioPreferences(path);
        assertEquals(AudioSettings.DEFAULT, store.load());
        var setting = new AudioSettings(.32, false, true, true); store.save(setting); assertEquals(setting, store.load());
        Files.writeString(path, "volume=not-a-number\n"); assertEquals(AudioSettings.DEFAULT, store.load());
        Files.writeString(path, "volume=NaN\neffects=broken\nmusic=false\n");
        assertEquals(.55, store.load().volume()); assertTrue(store.load().effects());
    }
    @Test void volumeClampsAndMuteOverridesGain() {
        assertEquals(1, new AudioSettings(2, true, true, false).gain());
        assertEquals(0, new AudioSettings(-1, true, true, false).gain());
        assertEquals(0, new AudioSettings(.8, true, true, true).gain());
    }
    @Test void playbackAndDecodingRunOnDedicatedWorkerAndCloseIsIdempotent() throws Exception {
        var engine = new Engine(); var manager = manager(engine);
        manager.play(Sound.CORRECT); await(() -> engine.events.contains("CORRECT:0.55"));
        close(manager); manager.close(); manager.play(Sound.VICTORY);
        assertEquals("quizbattle-audio", engine.thread);
        assertTrue(engine.events.contains("CORRECT:0.55"));
        assertEquals(1, engine.events.stream().filter("dispose"::equals).count());
        assertFalse(engine.events.stream().anyMatch(e -> e.startsWith("VICTORY")));
    }
    @Test void effectsDisabledAndMutePreventPlaybackAndPersistOnClose() throws Exception {
        var engine = new Engine(); var manager = manager(engine);
        manager.settings(new AudioSettings(.8, false, true, false)); manager.play(Sound.CORRECT);
        manager.music(Music.QUIZ); await(() -> engine.events.contains("music:QUIZ"));
        assertFalse(engine.events.stream().anyMatch(e -> e.startsWith("CORRECT")));
        manager.settings(new AudioSettings(.8, true, true, true)); manager.play(Sound.VICTORY);
        manager.stopCountdown(); await(() -> engine.events.contains("cancel-tick"));
        assertFalse(engine.events.stream().anyMatch(e -> e.startsWith("CORRECT") || e.startsWith("VICTORY")));
        close(manager);
        assertTrue(new AudioPreferences(directory.resolve("audio.properties")).load().muted());
    }
    @Test void musicFollowsLatestScreenAndToggleWithCleanup() throws Exception {
        var engine = new Engine(); var manager = manager(engine);
        manager.settings(new AudioSettings(.6, true, true, false)); manager.music(Music.MENU);
        await(() -> engine.events.contains("music:MENU"));
        manager.music(Music.QUIZ); await(() -> engine.events.contains("music:QUIZ"));
        manager.settings(new AudioSettings(.6, true, false, false));
        await(() -> engine.events.get(engine.events.size() - 1).equals("music:NONE"));
        manager.suspend(); close(manager);
        assertTrue(engine.events.contains("cancel-tick")); assertTrue(engine.events.contains("music:NONE"));
        assertEquals("dispose", engine.events.get(engine.events.size() - 1));
    }
    @Test void missingMediaFailsSoftWithoutAffectingCallerOrShutdown() throws Exception {
        var engine = new Engine(); engine.fail = true; var manager = manager(engine);
        assertTrue(manager.status().contains("unavailable")); close(manager);
    }
    @Test void queuedCountdownIsInvalidatedWhenRoundEnds() throws Exception {
        var engine = new Engine(); var manager = manager(engine);
        engine.entered = new java.util.concurrent.CountDownLatch(1); engine.release = new java.util.concurrent.CountDownLatch(1);
        try {
            manager.play(Sound.CLICK); assertTrue(engine.entered.await(2, TimeUnit.SECONDS));
            manager.play(Sound.TICK); manager.stopCountdown(); engine.release.countDown();
            await(() -> engine.events.contains("cancel-tick"));
            assertFalse(engine.events.stream().anyMatch(e -> e.startsWith("TICK:")));
        } finally { engine.release.countDown(); close(manager); }
    }
    @Test void burstOfDifferentCountdownSecondsCannotOverlapSounds() throws Exception {
        var engine = new Engine(); var manager = manager(engine);
        manager.play(Sound.TICK); manager.play(Sound.TICK); manager.play(Sound.CORRECT);
        await(() -> engine.events.contains("CORRECT:0.55")); close(manager);
        assertEquals(1, engine.events.stream().filter(e -> e.startsWith("TICK:")).count());
    }
    @Test void packagedOriginalAssetsAreValidSmallPcmWaves() throws Exception {
        for (String name : List.of("click", "start", "correct", "incorrect", "tick", "time_up", "victory", "menu", "quiz")) {
            try (var resource = getClass().getResourceAsStream("/audio/" + name + ".wav")) {
                assertNotNull(resource, name); var data = resource.readAllBytes();
                assertEquals("RIFF", new String(data, 0, 4, java.nio.charset.StandardCharsets.US_ASCII));
                assertEquals("WAVE", new String(data, 8, 4, java.nio.charset.StandardCharsets.US_ASCII));
                assertTrue(data.length > 1000 && data.length < 500_000, name);
            }
        }
    }
}
