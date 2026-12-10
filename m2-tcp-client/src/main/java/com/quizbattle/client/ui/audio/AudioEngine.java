package com.quizbattle.client.ui.audio;

/** All calls are confined to AudioManager's worker. Injectable for event tests. */
public interface AudioEngine extends AutoCloseable {
    void load();
    void play(Sound sound, double volume);
    void stopEffects();
    void stopCountdown();
    void music(Music music, double volume);
    void pulse();
    default String status() { return "Local audio ready"; }
    @Override void close();
}
