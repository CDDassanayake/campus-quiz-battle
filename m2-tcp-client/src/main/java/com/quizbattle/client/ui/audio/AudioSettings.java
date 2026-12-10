package com.quizbattle.client.ui.audio;

/** Immutable preferences, independent of the JavaFX toolkit. */
public record AudioSettings(double volume, boolean effects, boolean music, boolean muted) {
    public static final AudioSettings DEFAULT = new AudioSettings(.55, true, false, false);
    public AudioSettings {
        volume = Double.isFinite(volume) ? Math.max(0, Math.min(1, volume)) : DEFAULT_VOLUME;
    }
    private static final double DEFAULT_VOLUME = .55;
    public double gain() { return muted ? 0 : volume; }
}
