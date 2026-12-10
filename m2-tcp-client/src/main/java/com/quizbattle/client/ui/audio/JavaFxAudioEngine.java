package com.quizbattle.client.ui.audio;

import java.net.URL;
import java.util.EnumMap;
import javafx.scene.media.AudioClip;
import javafx.scene.media.Media;
import javafx.scene.media.MediaPlayer;

/** Local WAV loading/decoding, media control and fades all run off the UI thread. */
public final class JavaFxAudioEngine implements AudioEngine {
    private final EnumMap<Sound, AudioClip> clips = new EnumMap<>(Sound.class);
    private final EnumMap<Music, MediaPlayer> tracks = new EnumMap<>(Music.class);
    private Music desired = Music.NONE;
    private double gain;
    private volatile String status = "Preparing local audio...";
    @Override public void load() {
        boolean missing = false;
        for (Sound sound : Sound.values()) {
            try { clips.put(sound, new AudioClip(resource(sound.resource()))); }
            catch (RuntimeException | LinkageError e) { missing = true; }
        }
        for (Music music : new Music[]{Music.MENU, Music.QUIZ}) {
            try {
                MediaPlayer player = new MediaPlayer(new Media(resource(music.resource())));
                player.setCycleCount(MediaPlayer.INDEFINITE); player.setVolume(0);
                player.setOnError(() -> status = "Some audio is unavailable; gameplay continues normally.");
                tracks.put(music, player);
            } catch (RuntimeException | LinkageError e) { missing = true; }
        }
        status = missing ? "Some audio is unavailable; gameplay continues normally." : "Local audio ready";
    }
    private static String resource(String name) {
        URL resource = JavaFxAudioEngine.class.getResource(name);
        if (resource == null) { throw new IllegalArgumentException("Missing local audio"); }
        return resource.toExternalForm();
    }
    @Override public void play(Sound sound, double volume) {
        AudioClip clip = clips.get(sound);
        if (clip != null) {
            // AudioClip otherwise permits simultaneous copies of the same sound.
            clip.stop(); clip.play(volume);
        }
    }
    @Override public void stopEffects() {
        clips.values().forEach(clip -> { try { clip.stop(); } catch (RuntimeException | LinkageError ignored) { /* Continue releasing other clips. */ } });
    }
    @Override public void stopCountdown() { AudioClip tick = clips.get(Sound.TICK); if (tick != null) { tick.stop(); } }
    @Override public void music(Music music, double volume) {
        desired = music; gain = volume * .36;
        // Mute/zero gain is immediate; screen changes and music toggles may fade.
        if (volume == 0) {
            tracks.values().forEach(player -> {
                try { player.setVolume(0); player.stop(); }
                catch (RuntimeException | LinkageError ignored) { /* Continue muting the remaining players. */ }
            });
        }
    }
    @Override public void pulse() {
        tracks.forEach((music, player) -> {
            if (player.getStatus() == MediaPlayer.Status.DISPOSED || player.getError() != null) { return; }
            double target = music == desired ? gain : 0;
            double current = player.getVolume();
            double next = Math.abs(target - current) <= .018 ? target : current + Math.copySign(.018, target - current);
            player.setVolume(next);
            if (target > 0 && (player.getStatus() == MediaPlayer.Status.READY
                    || player.getStatus() == MediaPlayer.Status.STOPPED || player.getStatus() == MediaPlayer.Status.PAUSED)) { player.play(); }
            if (next == 0 && target == 0 && (player.getStatus() == MediaPlayer.Status.PLAYING
                    || player.getStatus() == MediaPlayer.Status.PAUSED)) { player.stop(); }
        });
    }
    @Override public String status() { return status; }
    @Override public void close() {
        stopEffects(); clips.clear();
        tracks.values().forEach(player -> {
            try { player.setOnError(null); player.stop(); }
            catch (RuntimeException | LinkageError ignored) { /* Still attempt disposal. */ }
            finally { try { player.dispose(); } catch (RuntimeException | LinkageError ignored) { /* Release the remaining players too. */ } }
        }); tracks.clear();
    }
}
