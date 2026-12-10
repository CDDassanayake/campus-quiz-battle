package com.quizbattle.client.ui.audio;

public enum Sound {
    CLICK, START, CORRECT, INCORRECT, TICK, TIME_UP, VICTORY;
    public String resource() { return "/audio/" + name().toLowerCase(java.util.Locale.ROOT) + ".wav"; }
}
