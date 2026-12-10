package com.quizbattle.client;

import com.quizbattle.client.model.ClientGameState;
import com.quizbattle.client.model.PlayerScore;
import com.quizbattle.client.ui.GameExperience;
import com.quizbattle.client.ui.RankingPresentation;
import com.quizbattle.client.ui.audio.Sound;
import com.quizbattle.common.MessageCodec;
import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

class GameExperienceTest {
    private final ClientGameState state = new ClientGameState();
    private final GameExperience experience = new GameExperience();
    private final List<Sound> sounds = new ArrayList<>();
    private void receive(String message) { assertTrue(state.receive(MessageCodec.decode(message))); observe(); }
    private GameExperience.Events observe() { var events = experience.accept(state.snapshot()); sounds.addAll(events.sounds()); return events; }
    private void begin() { receive("WELCOME|alice"); receive("JOINED|r1|Networks|true"); }
    private void question(int number) { receive("QUESTION|q" + number + "|" + number + "|3|Question|A|B|C|D|15"); }
    private long count(Sound sound) { return sounds.stream().filter(s -> s == sound).count(); }

    @Test void duplicateSnapshotsAndFeedUpdatesDoNotReplayStart() {
        begin(); question(1); observe(); state.notification("Unrelated"); observe();
        state.leaderboard("r1", Map.of("alice", 0)); observe(); question(1);
        assertEquals(1, count(Sound.START));
    }
    @Test void finalFiveTicksAreOncePerReceivedSecondAndNeverCatchUp() {
        begin(); question(1);
        for (int seconds : new int[]{5, 5, 4, 4, 2, 2, 1, 0, 0}) { state.countdown("r1", seconds); observe(); }
        assertEquals(4, count(Sound.TICK)); assertEquals(1, count(Sound.TIME_UP));
        assertTrue(observe().stopCountdown());
    }
    @Test void outOfOrderCountdownAndWrongRoomCannotReplayWarnings() {
        begin(); question(1); state.countdown("r1", 4); observe();
        state.countdown("r1", 5); observe(); state.countdown("other", 3); observe();
        assertEquals(1, count(Sound.TICK)); assertEquals(4, state.snapshot().remainingSeconds());
    }
    @Test void roundLeaveAndDisconnectCancelCountdown() {
        begin(); question(1); state.countdown("r1", 3); observe();
        receive("RESULT|q1|1|0|0"); assertTrue(observe().stopCountdown());
        state.countdown("r1", 2); observe(); assertEquals(1, count(Sound.TICK));
        state.leaveLocally(); assertTrue(observe().stopCountdown());
        state.disconnected("Closed"); assertTrue(observe().stopCountdown());
    }
    @Test void confirmedResultsProduceAccuratePartialStatisticsAndAuthoritativeScore() {
        begin(); question(1); state.answerSubmitted("q1", 1); observe();
        receive("RESULT|q1|1|127|127"); receive("RESULT|q1|1|127|127");
        question(2); state.answerSubmitted("q2", 3); observe(); receive("RESULT|q2|0|0|127");
        question(3); receive("RESULT|q3|2|0|127");
        receive("GAME_OVER|bob|bob:999;alice:130");
        var summary = experience.summary();
        assertEquals(1, summary.correct()); assertEquals(1, summary.incorrect()); assertEquals(1, summary.unanswered());
        assertEquals(3, summary.confirmed()); assertEquals(100.0 / 3, summary.accuracy(), .001);
        assertEquals(130, summary.finalScore()); assertEquals(1, count(Sound.CORRECT)); assertEquals(1, count(Sound.INCORRECT));
    }
    @Test void missingResultsAreNotInventedAsUnanswered() {
        begin(); question(1); question(2); receive("RESULT|q2|0|0|0");
        receive("GAME_OVER|alice|alice:0");
        assertEquals(1, experience.summary().confirmed()); assertEquals(1, experience.summary().unanswered());
    }
    @Test void noResultsHasNoClaimedAccuracy() {
        begin(); question(1); receive("GAME_OVER|alice|alice:0");
        assertTrue(experience.summary().text().contains("Accuracy unavailable"));
    }
    @Test void missingFinalPlayerCannotFabricateAFinalScore() {
        begin(); question(1); receive("RESULT|q1|0|0|0"); receive("GAME_OVER|bob|bob:100");
        assertNull(experience.summary().finalScore()); assertEquals(0, experience.summary().lastConfirmedScore());
        assertTrue(experience.summary().text().contains("Final score unavailable; last confirmed total: 0"));
    }
    @Test void repeatedGameOverAndSettingsReentryCannotReplayVictory() {
        begin(); question(1); receive("GAME_OVER|alice|alice:100");
        receive("GAME_OVER|alice|alice:100"); state.notification("Still finished"); observe();
        assertEquals(1, count(Sound.VICTORY));
    }
    @Test void newRoomResetsStatisticsAndAllowsNextGameWithReusedIds() {
        begin(); question(1); state.answerSubmitted("q1", 1); observe(); receive("RESULT|q1|1|100|100");
        receive("GAME_OVER|alice|alice:100"); state.leaveLocally(); observe();
        receive("JOINED|r1|Networks|true"); assertEquals(0, experience.summary().confirmed());
        question(1); receive("RESULT|q1|0|0|0"); receive("GAME_OVER|alice|alice:0");
        assertEquals(2, count(Sound.START)); assertEquals(2, count(Sound.VICTORY));
        assertEquals(1, experience.summary().unanswered()); assertEquals(0, experience.summary().correct());
    }
    @Test void reusedQuestionIdsWithDifferentRoundNumbersAreDistinct() {
        begin(); question(1); receive("RESULT|q1|0|0|0");
        receive("QUESTION|q1|2|3|Next|A|B|C|D|15"); receive("RESULT|q1|0|0|0");
        assertEquals(2, experience.summary().confirmed());
    }
    @Test void liveTiesShareRankAndProgressUsesOnlyProvidedScores() {
        var players = List.of(new PlayerScore("alice", 120), new PlayerScore("bob", 120), new PlayerScore("charlie", 30));
        assertEquals(1, RankingPresentation.rank(players, 0)); assertEquals(1, RankingPresentation.rank(players, 1));
        assertEquals(3, RankingPresentation.rank(players, 2)); assertEquals(.25, RankingPresentation.progress(30, players));
        assertEquals(0, RankingPresentation.progress(0, List.of(new PlayerScore("alice", 0))));
        assertEquals("CP", RankingPresentation.initials("campus_player"));
    }
}
