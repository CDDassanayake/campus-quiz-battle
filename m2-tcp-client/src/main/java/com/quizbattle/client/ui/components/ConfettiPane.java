package com.quizbattle.client.ui.components;

import javafx.animation.KeyFrame;
import javafx.animation.KeyValue;
import javafx.animation.Timeline;
import javafx.scene.layout.Pane;
import javafx.scene.paint.Color;
import javafx.scene.shape.Rectangle;
import javafx.util.Duration;

/** One finite, mouse-transparent celebration. Never covers or intercepts actions. */
public final class ConfettiPane extends Pane implements AutoCloseable {
    private Timeline animation;
    public ConfettiPane() { setMouseTransparent(true); setId("winnerConfetti"); setMinHeight(0); }
    public void play() {
        close();
        animation = new Timeline();
        Color[] colors = {Color.web("#A78BFA"), Color.web("#FBBF24"), Color.web("#38BDF8"), Color.web("#34D399")};
        for (int i = 0; i < 40; i++) {
            Rectangle piece = new Rectangle(5 + i % 3, 10, colors[i % colors.length]);
            piece.xProperty().bind(widthProperty().multiply((i + .5) / 40));
            piece.setY(-20); piece.setRotate(i * 17); getChildren().add(piece);
            double delay = i % 8 * .08;
            animation.getKeyFrames().addAll(
                    new KeyFrame(Duration.seconds(delay), new KeyValue(piece.translateYProperty(), 0), new KeyValue(piece.opacityProperty(), 0)),
                    new KeyFrame(Duration.seconds(delay + .15), new KeyValue(piece.opacityProperty(), .85)),
                    new KeyFrame(Duration.seconds(delay + 2.6), new KeyValue(piece.translateYProperty(), 340 + i % 5 * 30),
                            new KeyValue(piece.rotateProperty(), 260 + i * 17), new KeyValue(piece.opacityProperty(), 0)));
        }
        animation.setOnFinished(event -> close()); animation.play();
    }
    @Override public void close() {
        if (animation != null) { animation.stop(); animation = null; }
        getChildren().forEach(node -> ((Rectangle)node).xProperty().unbind()); getChildren().clear();
    }
}
