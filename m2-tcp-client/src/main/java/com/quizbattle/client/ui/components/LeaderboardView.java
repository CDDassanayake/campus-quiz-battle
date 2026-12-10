package com.quizbattle.client.ui.components;

import com.quizbattle.client.model.ClientGameState.Snapshot;
import com.quizbattle.client.model.PlayerScore;
import com.quizbattle.client.ui.RankingPresentation;
import com.quizbattle.client.ui.UiContext;
import javafx.animation.FadeTransition;
import javafx.animation.KeyFrame;
import javafx.animation.Timeline;
import javafx.scene.control.Label;
import javafx.scene.control.ListView;
import javafx.scene.control.ListCell;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import javafx.util.Duration;
import java.util.List;
import java.util.Objects;

public final class LeaderboardView extends VBox implements AutoCloseable {
    private final Label freshness = new Label();
    private final ListView<PlayerScore> rows = new ListView<>();
    private final UiContext context;
    private final Timeline age;
    private final javafx.beans.value.ChangeListener<Boolean> reduced;
    private FadeTransition motion;
    private Snapshot snapshot;
    private List<PlayerScore> rendered;
    private String username;
    private final boolean authoritative;
    private final java.util.Set<RankingCell> cells = java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>());
    private java.util.Map<String, Integer> previousScores = java.util.Map.of();
    private java.util.Map<String, Integer> previousPositions = java.util.Map.of();
    public LeaderboardView(UiContext context, boolean authoritative) {
        this.context = context; this.authoritative = authoritative; setSpacing(12);
        getStyleClass().addAll("content-card", "ranking-panel"); setMinWidth(0);
        Label heading = new Label(authoritative ? "Complete standings" : "Live rankings"); heading.getStyleClass().add("section-title");
        freshness.getStyleClass().add("supporting-text"); freshness.setWrapText(true); freshness.setId("rankingFreshness");
        Label rule = new Label(authoritative ? "Server listing order. Equal scores do not define a client tie-break." : "Informational UDP feed. Equal scores share a rank; names order tied rows.");
        rule.setWrapText(true); rule.getStyleClass().add("supporting-text");
        getChildren().addAll(heading, freshness, rows, rule);
        rows.setId("rankingList"); rows.getStyleClass().add("ranking-list"); rows.setFixedCellSize(60);
        rows.setMinWidth(0); rows.setMinHeight(62); rows.setMaxHeight(362);
        Label empty = new Label(authoritative ? "No standings were supplied." : "Waiting for live rankings…");
        empty.setWrapText(true); rows.setPlaceholder(empty);
        rows.setAccessibleText(authoritative ? "Final server standings" : "Informational live rankings");
        rows.setCellFactory(list -> new RankingCell());
        age = new Timeline(new KeyFrame(Duration.seconds(1), e -> refreshAge())); age.setCycleCount(Timeline.INDEFINITE);
        if (!authoritative) { age.play(); }
        reduced = (p, old, value) -> { if (value) { if (motion != null) { motion.stop(); } rows.setOpacity(1); cells.forEach(RankingCell::settle); } };
        context.reducedMotionProperty().addListener(reduced);
    }
    public void update(Snapshot value) {
        snapshot = value; refreshAge();
        List<PlayerScore> values = authoritative && value.finalResult() != null ? value.finalResult().standings() : value.leaderboard();
        if (values.equals(rendered) && Objects.equals(username, value.username())) { return; }
        previousScores = new java.util.HashMap<>(); previousPositions = new java.util.HashMap<>();
        if (rendered != null) {
            for (int i = 0; i < rendered.size(); i++) {
                previousScores.put(rendered.get(i).username(), rendered.get(i).score());
                previousPositions.put(rendered.get(i).username(), i);
            }
        }
        rendered = values; username = value.username(); rows.getItems().setAll(values);
        rows.setPrefHeight(Math.max(1, Math.min(6, values.size())) * 60 + 2);
        rows.refresh();
        if (motion != null) { motion.stop(); } rows.setOpacity(1);
        if (!context.reducedMotion()) { motion = new FadeTransition(Duration.millis(140), rows); motion.setFromValue(.65); motion.setToValue(1); motion.play(); }
    }
    /** Reuses visible rows rather than building thousands of nodes on every feed update. */
    private final class RankingCell extends ListCell<PlayerScore> {
        private final Label rank = new Label();
        private final Label avatar = new Label();
        private final Label name = new Label();
        private final Label score = new Label();
        private final javafx.scene.control.ProgressBar progress = new javafx.scene.control.ProgressBar();
        private final VBox identity = new VBox(4, name, progress);
        private final HBox row = new HBox(8, rank, avatar, identity, score);
        private final javafx.beans.property.DoubleProperty displayedScore = new javafx.beans.property.SimpleDoubleProperty();
        private Timeline change;
        private int targetScore;
        private double targetProgress;
        RankingCell() {
            cells.add(this); setMinWidth(0); setPrefWidth(0); row.getStyleClass().add("ranking-row");
            row.setAlignment(javafx.geometry.Pos.CENTER_LEFT);
            rank.setMinWidth(22); avatar.getStyleClass().add("ranking-avatar"); avatar.setMinWidth(28);
            avatar.setAlignment(javafx.geometry.Pos.CENTER);
            identity.setMinWidth(0); identity.setMaxWidth(Double.MAX_VALUE); HBox.setHgrow(identity, Priority.ALWAYS);
            name.setWrapText(true); name.setMinWidth(0); name.setMaxWidth(Double.MAX_VALUE);
            progress.setMaxWidth(Double.MAX_VALUE); progress.getStyleClass().add("score-progress");
            score.getStyleClass().add("ranking-score");
            displayedScore.addListener((p, old, value) -> score.setText(Long.toString(Math.round(value.doubleValue()))));
            indexProperty().addListener((p, old, index) -> updateRank());
        }
        private void updateRank() {
            int index = getIndex();
            int position = authoritative || rendered == null || index < 0 || index >= rendered.size()
                    ? index + 1 : RankingPresentation.rank(rendered, index);
            rank.setText(String.format("%02d", position)); rank.getStyleClass().setAll(position == 1 ? "rank-gold" : "rank-number");
        }
        private void settle() {
            if (change != null) { change.stop(); change = null; }
            row.setTranslateY(0); displayedScore.set(targetScore); score.setText(Integer.toString(targetScore));
            progress.setProgress(targetProgress);
        }
        @Override protected void updateItem(PlayerScore player, boolean empty) {
            super.updateItem(player, empty); settle();
            if (empty || player == null) { setGraphic(null); setAccessibleText(null); return; }
            updateRank(); boolean self = player.username().equals(username);
            name.setText(player.username() + (self ? "  · YOU" : ""));
            avatar.setText(RankingPresentation.initials(player.username()));
            targetScore = player.score(); targetProgress = RankingPresentation.progress(player.score(), rendered);
            settle();
            row.getStyleClass().remove("ranking-self"); if (self) { row.getStyleClass().add("ranking-self"); }
            setAccessibleText("Position " + (getIndex() + 1) + ", " + player.username() + (self ? ", you" : "") + ", " + player.score() + " points");
            setGraphic(row);
            Integer oldScore = previousScores.get(player.username());
            Integer oldPosition = previousPositions.get(player.username());
            if (!context.reducedMotion() && oldScore != null && (oldScore != targetScore || oldPosition != getIndex())) {
                displayedScore.set(oldScore); progress.setProgress(RankingPresentation.progress(oldScore, rendered));
                row.setTranslateY(oldPosition == getIndex() ? 0 : oldPosition > getIndex() ? 6 : -6);
                change = new Timeline(new KeyFrame(Duration.millis(260),
                        new javafx.animation.KeyValue(displayedScore, targetScore),
                        new javafx.animation.KeyValue(progress.progressProperty(), targetProgress),
                        new javafx.animation.KeyValue(row.translateYProperty(), 0)));
                change.play();
            }
        }
    }
    private void refreshAge() {
        if (snapshot == null) { return; }
        freshness.setText(authoritative ? "Final · authoritative TCP result" : RankingPresentation.freshness(snapshot.leaderboardRevision(), snapshot.leaderboardReceivedNanos(), System.nanoTime()));
    }
    @Override public void close() { age.stop(); cells.forEach(RankingCell::settle); if (motion != null) { motion.stop(); } context.reducedMotionProperty().removeListener(reduced); }
}
