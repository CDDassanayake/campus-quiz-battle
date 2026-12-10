package com.quizbattle.client.ui;

import com.quizbattle.client.model.PlayerScore;
import java.util.List;
import java.util.concurrent.TimeUnit;

public final class RankingPresentation {
    private RankingPresentation() { }
    public static String initials(String username) {
        String[] parts = username.split("_");
        String first = username.substring(0, 1);
        return (parts.length > 1 && !parts[parts.length - 1].isEmpty()
                ? first + parts[parts.length - 1].substring(0, 1) : username.substring(0, Math.min(2, username.length())))
                .toUpperCase(java.util.Locale.ROOT);
    }
    /** Competition rank for live scores; final listing positions remain server-defined. */
    public static int rank(List<PlayerScore> players, int index) {
        int rank = index;
        while (rank > 0 && players.get(rank - 1).score() == players.get(index).score()) { rank--; }
        return rank + 1;
    }
    public static double progress(int score, List<PlayerScore> players) {
        int maximum = players.stream().mapToInt(PlayerScore::score).max().orElse(0);
        return maximum == 0 ? 0 : (double)score / maximum;
    }
    public static String freshness(long revision, long received, long now) {
        if (revision == 0) { return "Waiting for live rankings…"; }
        long seconds = Math.max(0, TimeUnit.NANOSECONDS.toSeconds(now - received));
        return seconds >= 5 ? "No recent feed update · " + seconds + "s ago" : "Latest UDP ranking · " + seconds + "s ago";
    }
    public static String personal(List<PlayerScore> scores, String username) {
        for (int i = 0; i < scores.size(); i++) {
            if (scores.get(i).username().equals(username)) {
                return "Your final score · " + scores.get(i).score() + "   /   Server listing position " + (i + 1);
            }
        }
        return "Your player is not listed in the final standings.";
    }
}
