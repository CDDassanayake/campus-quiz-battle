# Interactive game experience update

Publication update: the user authorized publication of the complete working
project. Its real M3/app wiring and existing common/M5 corrections are now included.
The integration limitations and reactor failure below describe the earlier
enhancement-only checkout; consult the final publication test results and root
README for the integrated application.

This update extends the existing application inside M2. It preserves networking,
authentication, game state contracts, server scoring, existing screens, shortcuts
and explicit mock mode. No protocol or shared/server source was changed. No
commit or push is part of this request.

## Behaviour

- Seven original offline effects: button activation, game start, correct and
  incorrect selection, final-five countdown tick, time up and victory.
- Optional original menu/lobby and quiz music loops with short crossfades.
  Obsolete tracks stop after fading. Music defaults off; effects default on.
- Settings include master volume, effects, music and mute. Preferences are stored
  at `%USERPROFILE%\.campus-quiz-battle\audio.properties`, written asynchronously
  through a temporary file and atomic replacement where supported. Invalid or
  absent files fall back to safe defaults; unwritable storage does not break play.
- The last five **received** countdown values turn the ring red, show “Time
  running out!” and add a reduced-motion-aware pulse. Ticks are deduplicated by
  question/second and rate-limited against bursts. Missing UDP packets do not
  manufacture ticks or client-side deadlines; the last reported time stays visible.
- Live standings retain every supplied player in a virtualized list, with rank,
  initials, username, self highlighting, server score and relative score bars.
  Score and row changes animate briefly. Equal live scores share a competition
  rank; final standings preserve the server's exact order. Missing updates keep
  the last data with the existing visible stale-feed message. No unknown player
  score or roster is invented.
- Existing RESULT feedback still highlights the correct answer and recorded
  selection, animates the actual awarded points and shows the server total. Its
  sound is emitted once per confirmed round, even if equivalent RESULTs repeat.
  An unanswered round does not play a misleading correct/incorrect effect.
- GAME_OVER announces the supplied winner, reveals the complete podium/standings,
  animates the trophy and shows finite confetti. The particle layer cannot
  intercept input. Victory audio occurs once per game. Reduced motion cancels
  the celebration immediately; sound remains independently controllable.
- The personal summary counts correct/incorrect recorded selections and
  unanswered questions **only when matching RESULT messages were received**.
  Accuracy uses that confirmed subset, including unanswered results. Missing
  results are not counted as unanswered. Final score comes from the player's
  final standing; if absent, it is marked unavailable and the last confirmed
  RESULT total is shown separately. New room/game/session boundaries reset data.

## Implementation and media dependency

`GameExperience` is a presentation ledger over immutable snapshots, independent
of the JavaFX toolkit. It identifies rounds by number plus wire ID, retains a
per-game result set and suppresses repeated start/tick/result/victory events.
`SceneManager` applies this before rendering, so navigating to Settings and back
does not replay sounds. Existing feed coalescing preserves result/game boundaries.

`AudioManager` owns one dedicated worker. Asset lookup/loading/decoding, media
control and preference I/O happen there, with no socket operations or waiting
on the FX thread. Very old queued effects expire. Ending a round, leaving or
disconnecting invalidates queued ticks and stops the playing tick. Native media
failures are isolated and status is shown in Settings. Shutdown stops effects,
stops/disposes music players, releases clip references, saves pending settings
and terminates the worker; launchers verify this off the FX thread.

Added dependency: optional `org.openjfx:javafx-media:17.0.18`, matching the existing
controls/FXML version. No parent/root POM change or permanent concrete M1/M3/M5
dependency was introduced. Launches must include `javafx.media` in `--add-modules`.
The PowerShell launcher does so automatically. Java 17 release bytecode is retained.

Short effects use [JavaFX AudioClip](https://openjfx.io/javadoc/17/javafx.media/javafx/scene/media/AudioClip.html);
music uses [MediaPlayer](https://openjfx.io/javadoc/17/javafx.media/javafx/scene/media/MediaPlayer.html).
The nine original PCM WAVs total less than 1 MB and need no runtime internet.
Their source and CC0-1.0 dedication are documented in
[audio/README.md](src/main/resources/audio/README.md).

## Build, launch and manual acceptance

Run from the repository root using a configured JDK and Maven:

```powershell
# M2 tests plus required dependency compilation; this is not a full reactor pass:
mvn -q -pl m2-tcp-client -am test '-Dtest=com.quizbattle.client.**.*Test' '-Dsurefire.failIfNoSpecifiedTests=false'

# Prepare GUI artifacts and runtime jars (separate from test acceptance):
mvn -q -pl m2-tcp-client -am '-DskipTests' package

# Production-service entry: existing GuiServiceProvider must be installed:
& .\m2-tcp-client\scripts\launch-gui.ps1

# Existing explicitly labelled independent demonstration:
& .\m2-tcp-client\scripts\launch-gui.ps1 -Mock

# Real windows, graphical interaction and screenshot capture; exits itself:
& .\m2-tcp-client\scripts\launch-gui.ps1 -Smoke

# Separate real M5 TLS verification, with its existing test TCP gateway:
& .\m2-tcp-client\scripts\verify-real-security.ps1 -UseWorkingTree -Revision HEAD
```

For an app-owned launch, use:

```text
java --module-path <resolved JavaFX jars> --add-modules javafx.controls,javafx.fxml,javafx.media -cp <application classpath> <real application entry point>
```

To select a preference file without touching normal user settings, pass
`-Dquizbattle.audio.preferences=<absolute file path>` to Java. `-Smoke` already
selects `m2-tcp-client/target/gui-smoke/audio.properties`.

Manual audio acceptance requires a person with working speakers/headphones:

1. Open Settings. Change volume, enable music, toggle effects and mute; check
   actual listening volume, not only control state. Close/reopen and verify save.
2. In the labelled demo, play all three rounds. Listen for start, matching result
   effects, final-five ticks, time up and one victory effect. Use the real system
   once its provider/server is available; demo authentication/feed are explicit
   fixtures and do not establish production integration.
3. In the integrated environment, repeat UDP values, omit some updates and leave
   or disconnect during the final five seconds. Confirm no duplicate/backlogged
   ticks, no tick continuing after the round and no delayed answer transmission.
4. Repeat a game. Verify the summary resets and the next game can celebrate once.
   Switch reduced motion during celebration, and test at 960x640 and fullscreen.
5. Temporarily make an audio resource unavailable in a disposable build and run
   without an audio device. Gameplay must continue; missing media should report
   unavailable. This native missing-file/device scenario remains a manual check;
   automated tests exercise the failure contract through an injected audio sink.

## Verification and limits

| Executed check | Result |
|---|---|
| Original M2 regression baseline | 281 tests pass before changes |
| Enhanced M2 suite | 302 tests pass, zero failures/errors/skips |
| Graphical regression | 320 checks pass, preserving all prior 308 checks |
| Native media preparation in GUI | Reports “Local audio ready”; not personal audible verification |
| Real M5 TLS probe | 18 checks pass; existing explicit test gateway, not real NIO gameplay |
| All-module artifact preparation | `mvn -q '-DskipTests' package` succeeds; not a test pass |
| Unmodified full Maven reactor | Fails at existing `MessageCodecTest.testDecodeComplexEscaping` (42 common tests, one failure) |
| Production ServerMain / ClientMain attempts | Exit 1: configured classes absent |
| Java compatibility | Major version 61; executed with Microsoft JDK 21.0.8; actual JDK 17 unavailable locally |

The 21 new headless cases cover duplicate/late snapshots, per-second warnings,
round/leave/disconnect cancellation, repeated games and IDs, partial/missing
results and scores, tied ranking, preference persistence/corruption, gain/mute,
music switching, queued-tick invalidation, burst suppression, missing-media failure
isolation, original WAV packaging and idempotent worker/media cleanup. These use
an injected sink for audio event assertions; they cannot establish speaker output.

The graphical suite exercises the actual sliders/toggles, native backend setup,
warning, server-fed score rows including zero, confetti, summary, reduced motion,
all existing gameplay interactions and bounded list cells at four viewport sizes
plus fullscreen. Its complete game uses the preserved explicit TCP fixture with
fake authentication/feed; production services were not replaced.

Contrary to the request's assumption of a complete integrated system, this checkout
at `581c35d` has real M1/M4/M5 sources, but M3 and app only have package-info/POM
files. No GuiServiceProvider is installed. M4 requires a non-null M3 publisher.
The attempted production entry points do not exist. Consequently complete real
multiplayer, real UDP and physical-device LAN acceptance cannot be performed here.
No replacement implementation was added to conceal that dependency. Previously
reported M5 owner-test issues are not fixed or reclassified by the passing TLS
probe. Actual listening and native missing-device/file behaviour remain manual.

## Server question duration

M4's `RoomManager` reads `game.question.time.seconds`, defaults to 15 and clamps
the value to 1..3600 seconds. The checked-in `config/server.properties` currently
sets 15. Recommend that the server owner change it to:

```properties
game.question.time.seconds=30
```

Alternatively set `QB_GAME_QUESTION_TIME_SECONDS=30` in the **server process**
environment before loading AppConfig. Restart/recreate the RoomManager so it
reads the change. M4 then sends that actual duration in QUESTION and enforces
its own deadlines; M2 displays that value without alteration. No M4 source or
shared configuration file has been modified in this update.

## Files created and modified

All paths below are relative to `m2-tcp-client/`.

Created:

- `ENHANCEMENTS.md`, `scripts/generate-audio.py`.
- `src/main/java/com/quizbattle/client/ui/GameExperience.java`.
- `src/main/java/com/quizbattle/client/ui/audio/`: AudioManager.java,
  AudioEngine.java, JavaFxAudioEngine.java, AudioPreferences.java,
  AudioSettings.java, Sound.java and Music.java.
- `src/main/java/com/quizbattle/client/ui/components/ConfettiPane.java`.
- `src/main/resources/audio/README.md` and the nine WAVs: click, start, correct,
  incorrect, tick, time_up, victory, menu and quiz.
- `src/test/java/com/quizbattle/client/AudioManagerTest.java`, GameExperienceTest.java.
- Four actual captures in `docs/screenshots/enhanced/`: audio-settings.png,
  countdown-and-rankings.png, winner-celebration.png and performance-summary.png.

Modified:

- `pom.xml`, `README.md`, `INTEGRATION.md` (media launch instructions), `scripts/launch-gui.ps1`.
- UI classes: UiContext.java, SceneManager.java and RankingPresentation.java.
- Components: CountdownRing.java and LeaderboardView.java.
- Controllers: SettingsController.java, QuizController.java and FinalResultsController.java.
- Resources: fxml/settings.fxml, fxml/quiz.fxml, fxml/final-results.fxml and css/gameplay.css.
- Graphical acceptance: GuiSmokeLauncher.java and GuiGameplaySmoke.java.

Existing sources/assets and tests are retained. Generated logs, full screenshot
matrices, temporary certificates and build outputs remain ignored under target/.

## Actual screenshots

These captures are from the running application using the explicitly labelled
test services; they are not design mockups or proof of production LAN integration.

![Saved sound controls](docs/screenshots/enhanced/audio-settings.png)
![Received five-second warning and live scores](docs/screenshots/enhanced/countdown-and-rankings.png)
![Winner celebration](docs/screenshots/enhanced/winner-celebration.png)
![Confirmed personal performance](docs/screenshots/enhanced/performance-summary.png)
