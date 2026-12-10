"""Generate original, offline PCM WAV assets. No recordings, samples or dependencies.
All generated compositions and this generator are dedicated under CC0-1.0.
Run from any directory: python m2-tcp-client/scripts/generate-audio.py
"""
from pathlib import Path
import math
import struct
import wave

ROOT = Path(__file__).resolve().parents[1] / 'src/main/resources/audio'
RATE = 22050

def render(name, length, notes):
    samples = [0.0] * int(RATE * length)
    for start, duration, frequency, amplitude in notes:
        for i in range(int(RATE * duration)):
            index = int(start * RATE) + i
            if index >= len(samples):
                break
            t = i / RATE
            envelope = min(1, t / .008) * max(0, 1 - t / duration) ** 2
            tone = math.sin(2 * math.pi * frequency * t) + .16 * math.sin(4 * math.pi * frequency * t)
            samples[index] += amplitude * envelope * tone
    ROOT.mkdir(parents=True, exist_ok=True)
    with wave.open(str(ROOT / (name + '.wav')), 'wb') as file:
        file.setparams((1, 2, RATE, 0, 'NONE', 'not compressed'))
        file.writeframes(b''.join(struct.pack('<h', int(max(-.9, min(.9, sample)) * 32767)) for sample in samples))

render('click', .07, [(0, .055, 740, .25)])
render('tick', .10, [(0, .065, 1046.5, .22)])
render('start', .7, [(0, .22, 392, .26), (.16, .22, 523.25, .26), (.32, .32, 783.99, .3)])
render('correct', .55, [(0, .25, 659.25, .25), (.17, .33, 987.77, .3)])
render('incorrect', .45, [(0, .22, 246.94, .24), (.15, .25, 196, .22)])
render('time_up', .65, [(0, .18, 523.25, .22), (.2, .18, 392, .22), (.4, .22, 261.63, .22)])
render('victory', 1.8, [(i * .19, .45, pitch, .2) for i, pitch in enumerate([523.25, 659.25, 783.99, 1046.5, 783.99, 987.77, 1046.5])])
for name, beat, melody, bass in [
    ('menu', .5, [523.25, 659.25, 783.99, 659.25, 440, 523.25, 659.25, 523.25, 349.23, 440, 523.25, 440, 392, 493.88, 587.33, 493.88], [130.81, 110, 87.31, 98]),
    ('quiz', .4, [392, 523.25, 587.33, 783.99, 659.25, 523.25, 440, 659.25, 349.23, 523.25, 698.46, 523.25, 392, 587.33, 783.99, 587.33], [130.81, 110, 87.31, 98]),
]:
    notes = [(i * beat, beat * .8, pitch, .12) for i, pitch in enumerate(melody)]
    notes += [(i * beat * 4, beat * 3.5, pitch, .13) for i, pitch in enumerate(bass)]
    render(name, 16 * beat, notes)
print('Generated nine original local WAV assets in', ROOT)
