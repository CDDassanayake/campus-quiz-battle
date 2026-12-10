package com.quizbattle.client.ui.audio;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** One bounded set of media resources and one worker; no file I/O on FX/network threads. */
public final class AudioManager implements AutoCloseable {
    private final AudioEngine engine;
    private final AudioPreferences preferences;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "quizbattle-audio"); thread.setDaemon(true); return thread;
    });
    private final AtomicBoolean closed = new AtomicBoolean();
    private final CompletableFuture<Void> ready = new CompletableFuture<>();
    private volatile AudioSettings settings = AudioSettings.DEFAULT;
    private volatile Music desired = Music.NONE;
    private volatile String issue;
    private ScheduledFuture<?> save;
    private boolean dirty;
    private long countdownEpoch;
    private long lastTickNanos = Long.MIN_VALUE;

    public AudioManager() { this(new JavaFxAudioEngine(), new AudioPreferences(AudioPreferences.defaultPath())); }
    public AudioManager(AudioEngine engine, AudioPreferences preferences) {
        this.engine = engine; this.preferences = preferences;
        worker.execute(() -> {
            settings = preferences.load(); safe(engine::load); refreshMusic(); ready.complete(null);
        });
        worker.scheduleAtFixedRate(() -> safe(engine::pulse), 40, 40, TimeUnit.MILLISECONDS);
    }
    public CompletableFuture<Void> ready() { return ready; }
    public AudioSettings settings() { return settings; }
    public String status() { return issue == null ? engine.status() : issue; }
    public void settings(AudioSettings value) {
        settings = value;
        enqueue(() -> {
            dirty = true; if (save != null) { save.cancel(false); }
            save = worker.schedule(this::savePreferences, 250, TimeUnit.MILLISECONDS);
            safe(engine::stopEffects); refreshMusic();
        });
    }
    private void savePreferences() {
        if (!dirty) { return; }
        try { preferences.save(settings); dirty = false; }
        catch (java.io.IOException | SecurityException e) { issue = "Audio works, but preferences could not be saved."; }
    }
    public void music(Music value) { desired = value; enqueue(this::refreshMusic); }
    private void refreshMusic() {
        AudioSettings s = settings;
        safe(() -> engine.music(s.music() && s.gain() > 0 ? desired : Music.NONE, s.gain()));
    }
    public void play(Sound sound) {
        long posted = System.nanoTime();
        // The epoch check invalidates queued ticks after a round or session ends.
        long epoch;
        synchronized (this) { epoch = countdownEpoch; }
        enqueue(() -> {
            if (closed.get()) { return; }
            AudioSettings s = settings;
            synchronized (this) { if (sound == Sound.TICK && epoch != countdownEpoch) { return; } }
            long maximumAge = sound == Sound.TICK ? 600 : 2000;
            if (TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - posted) > maximumAge || !s.effects() || s.gain() == 0) { return; }
            if (sound == Sound.TICK) {
                long now = System.nanoTime();
                if (lastTickNanos != Long.MIN_VALUE && now - lastTickNanos < TimeUnit.MILLISECONDS.toNanos(900)) { return; }
                lastTickNanos = now;
            }
            safe(() -> engine.play(sound, s.gain()));
        });
    }
    public void stopCountdown() {
        synchronized (this) { countdownEpoch++; }
        enqueue(() -> { lastTickNanos = Long.MIN_VALUE; safe(engine::stopCountdown); });
    }
    public void suspend() { stopCountdown(); music(Music.NONE); enqueue(() -> safe(engine::stopEffects)); }
    private void safe(Runnable action) {
        try { action.run(); }
        catch (RuntimeException | LinkageError e) { issue = "Some audio is unavailable; gameplay continues normally."; }
    }
    private void enqueue(Runnable action) {
        if (closed.get()) { return; }
        try { worker.execute(action); } catch (RejectedExecutionException ignored) { /* Shutdown won the race. */ }
    }
    @Override public void close() {
        if (!closed.compareAndSet(false, true)) { return; }
        worker.execute(() -> { if (save != null) { save.cancel(false); } savePreferences(); safe(engine::close); });
        worker.shutdown();
    }
    /** Cleanup verification only; never wait on the FX thread. */
    public boolean awaitTermination(Duration timeout) throws InterruptedException {
        return worker.awaitTermination(timeout.toNanos(), TimeUnit.NANOSECONDS);
    }
}
