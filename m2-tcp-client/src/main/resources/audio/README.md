# Original local audio assets

All nine WAV files are original algorithmic compositions generated specifically
for Campus Quiz Battle. No external recordings, samples, melodies or downloads
were used. The complete reproducible source is
`m2-tcp-client/scripts/generate-audio.py` (Python standard library only).

The generator and generated compositions are dedicated to the public domain
under **CC0-1.0**: https://creativecommons.org/publicdomain/zero/1.0/ .
Attribution is not required. No additional audio licence or runtime connection
is needed. This dedication covers these original audio assets and their
generator, not the remainder of the repository or third-party JavaFX libraries.

| Asset | Use | Approximate duration |
|---|---|---|
| click.wav | Button activation | 0.07s |
| start.wav | First received question of a game | 0.7s |
| correct.wav | Received RESULT matches the recorded selection | 0.55s |
| incorrect.wav | Received RESULT differs from the recorded selection | 0.45s |
| tick.wav | Final five seconds of received countdown data | 0.1s |
| time_up.wav | Received countdown reaches zero | 0.65s |
| victory.wav | First GAME_OVER of a completed game | 1.8s |
| menu.wav | Optional menu/lobby loop | 8s |
| quiz.wav | Optional gameplay loop | 6.4s |

Encoding: mono, 22,050 Hz, signed 16-bit little-endian PCM WAV. Assets total less
than 1 MB. AudioClip preloads short effects; MediaPlayer streams the two music
loops. Loading/decoding and preference file access happen on the audio worker.
