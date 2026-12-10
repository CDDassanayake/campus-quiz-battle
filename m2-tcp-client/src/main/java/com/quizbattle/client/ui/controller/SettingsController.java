package com.quizbattle.client.ui.controller;

import com.quizbattle.client.ui.SceneManager;
import com.quizbattle.client.ui.UiContext;
import javafx.beans.value.ChangeListener;
import javafx.fxml.FXML;
import javafx.scene.control.CheckBox;
import javafx.scene.control.Label;
import javafx.scene.control.Slider;
import javafx.application.Platform;
import com.quizbattle.client.ui.audio.AudioSettings;

public final class SettingsController implements ViewController {
    private final UiContext context;
    private final SceneManager scenes;
    private final ChangeListener<Boolean> fullscreenListener;
    @FXML private CheckBox reducedMotion;
    @FXML private CheckBox fullscreen;
    @FXML private CheckBox soundEffects, backgroundMusic, muteAll;
    @FXML private Slider masterVolume;
    @FXML private Label volumeValue, audioStatus;
    private boolean loading = true;
    private boolean closed;
    private final ChangeListener<Number> volumeListener = (p, old, value) -> saveAudio();
    public SettingsController(UiContext context, SceneManager scenes) {
        this.context = context; this.scenes = scenes;
        fullscreenListener = (value, old, active) -> fullscreen.setSelected(active);
    }
    @FXML private void initialize() {
        reducedMotion.selectedProperty().bindBidirectional(context.reducedMotionProperty());
        fullscreen.setSelected(scenes.stage().isFullScreen());
        scenes.stage().fullScreenProperty().addListener(fullscreenListener);
        audioDisabled(true);
        masterVolume.valueProperty().addListener(volumeListener);
        context.audio().ready().thenRun(() -> Platform.runLater(() -> {
            if (closed) { return; }
            AudioSettings settings = context.audio().settings();
            masterVolume.setValue(settings.volume() * 100); soundEffects.setSelected(settings.effects());
            backgroundMusic.setSelected(settings.music()); muteAll.setSelected(settings.muted());
            loading = false; audioDisabled(false); volumeValue.setText(Math.round(masterVolume.getValue()) + "%");
            audioStatus.setText(context.audio().status() + ". Preferences are saved on this device.");
        }));
    }
    private void audioDisabled(boolean disabled) {
        masterVolume.setDisable(disabled); soundEffects.setDisable(disabled);
        backgroundMusic.setDisable(disabled); muteAll.setDisable(disabled);
    }
    @FXML private void saveAudio() {
        if (loading || closed) { return; }
        volumeValue.setText(Math.round(masterVolume.getValue()) + "%");
        context.audio().settings(new AudioSettings(masterVolume.getValue() / 100,
                soundEffects.isSelected(), backgroundMusic.isSelected(), muteAll.isSelected()));
    }
    @FXML private void toggleFullscreen() { scenes.stage().setFullScreen(fullscreen.isSelected()); }
    @FXML private void back() { scenes.back(); }
    @Override public void close() {
        closed = true; masterVolume.valueProperty().removeListener(volumeListener);
        reducedMotion.selectedProperty().unbindBidirectional(context.reducedMotionProperty());
        scenes.stage().fullScreenProperty().removeListener(fullscreenListener);
    }
}
