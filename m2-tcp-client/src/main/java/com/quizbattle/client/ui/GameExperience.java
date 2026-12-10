package com.quizbattle.client.ui;

import com.quizbattle.client.model.ClientGameState.Snapshot;
import com.quizbattle.client.model.GameStatus;
import com.quizbattle.client.ui.audio.Sound;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/** Presentation-only event ledger. It never changes protocol state, scores or eligibility. */
public final class GameExperience {
    public record Events(List<Sound> sounds, boolean stopCountdown) {
        public Events { sounds = List.copyOf(sounds); }
    }
    public record Summary(int correct, int incorrect, int unanswered, Integer finalScore, Integer lastConfirmedScore) {
        public int confirmed() { return correct + incorrect + unanswered; }
        public double accuracy() { return confirmed() == 0 ? 0 : 100.0 * correct / confirmed(); }
        public String text() {
            String score = finalScore != null ? "Final score: " + finalScore + " server points"
                    : lastConfirmedScore != null ? "Final score unavailable; last confirmed total: " + lastConfirmedScore
                    : "Final score unavailable";
            if (confirmed() == 0) { return "No confirmed round results received. Accuracy unavailable. " + score + "."; }
            return String.format(java.util.Locale.ROOT,
                    "%d correct  ·  %d incorrect  ·  %d unanswered%n%.0f%% accuracy across %d confirmed results%n%s",
                    correct, incorrect, unanswered, accuracy(), confirmed(), score);
        }
    }
    private String room;
    private String player;
    private String question;
    private GameStatus previous;
    private final Set<String> results = new HashSet<>();
    private int correct, incorrect, unanswered;
    private Integer score, finalScore;
    private int lastSecond = Integer.MAX_VALUE;
    private boolean started, completed;

    public Events accept(Snapshot s) {
        if (!Objects.equals(room, s.roomId()) || !Objects.equals(player, s.username())
                || (s.status() == GameStatus.WAITING_ROOM && previous != GameStatus.WAITING_ROOM)) {
            reset(); room = s.roomId(); player = s.username();
        }
        previous = s.status();
        if (s.roundResult() != null) { score = s.roundResult().totalScore(); }
        if (s.finalResult() != null) {
            finalScore = s.finalResult().standings().stream().filter(p -> p.username().equals(s.username()))
                    .map(com.quizbattle.client.model.PlayerScore::score).findFirst().orElse(null);
        }
        List<Sound> events = new ArrayList<>();
        boolean active = s.authenticated() && s.connected() && s.roomId() != null
                && (s.status() == GameStatus.QUESTION_ACTIVE || s.status() == GameStatus.ANSWER_SUBMITTED);
        boolean changed = false;
        if (active && s.question() != null) {
            String key = s.question().number() + ":" + s.question().id();
            if (!key.equals(question)) {
                question = key; lastSecond = Integer.MAX_VALUE; changed = true;
                if (!started) { events.add(Sound.START); started = true; }
            }
            int seconds = s.remainingSeconds() == null ? s.question().timeLimitSeconds() : s.remainingSeconds();
            if (seconds < lastSecond) {
                lastSecond = seconds;
                if (seconds > 0 && seconds <= 5) { events.add(Sound.TICK); }
                else if (seconds == 0) { events.add(Sound.TIME_UP); }
            }
        }
        if (s.roundResult() != null && s.question() != null && s.status() == GameStatus.ROUND_RESULT) {
            String key = s.question().number() + ":" + s.question().id();
            if (results.add(key)) {
                if (s.selectedAnswer() == null) { unanswered++; }
                else if (s.selectedAnswer() == s.roundResult().correctIndex()) { correct++; events.add(Sound.CORRECT); }
                else { incorrect++; events.add(Sound.INCORRECT); }
            }
        }
        if (s.status() == GameStatus.GAME_OVER && s.finalResult() != null && !completed) {
            completed = true; events.add(Sound.VICTORY);
        }
        return new Events(events, !active || changed || lastSecond == 0);
    }
    public Summary summary() { return new Summary(correct, incorrect, unanswered, finalScore, score); }
    private void reset() {
        question = null; results.clear(); correct = incorrect = unanswered = 0; score = finalScore = null;
        started = completed = false; lastSecond = Integer.MAX_VALUE;
    }
}
