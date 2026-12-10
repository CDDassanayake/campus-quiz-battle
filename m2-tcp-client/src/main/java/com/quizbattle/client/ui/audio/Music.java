package com.quizbattle.client.ui.audio;

public enum Music {
    NONE, MENU, QUIZ;
    public String resource() { return "/audio/" + name().toLowerCase(java.util.Locale.ROOT) + ".wav"; }
}
