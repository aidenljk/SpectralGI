"""After dusk and How light travels. Original stereo score, no recorded samples."""
import wave

import numpy as np


SR = 48000
FPS = 24
BEAT = 12  # frames, 120 bpm


def score(path, duration, tech, launch=False):
    rng = np.random.default_rng(301 if tech else 211)
    n = duration * SR
    mix = np.zeros((n, 2), np.float32)

    def add(frame, voice, pan=.5):
        i = round(frame * SR / FPS)
        z = voice[max(0, -i):n-i]
        i = max(0, i)
        mix[i:i+len(z), 0] += z * np.sqrt(1-pan)
        mix[i:i+len(z), 1] += z * np.sqrt(pan)

    def note(frame, pitch, amp, dur, mode, pan=.5):
        f = 440 * 2**((pitch-69)/12)
        t = np.arange(round(SR*dur))/SR
        q = 2*np.pi*t*f
        if mode == 'key':
            body = (np.sin(q)+.43*np.sin(q*1.0017)+.38*np.sin(q*2.001)*np.exp(-1.2*t)
                    +.17*np.sin(3.004*q)*np.exp(-2.4*t)+.05*np.sin(6.015*q)*np.exp(-7*t))
            sig = body * (1-np.exp(-160*t)) * np.exp(-(1.4+f/1200)*t)
        elif mode == 'bow':
            sig = (np.sin(q+.6*np.sin(t*3))+.55*np.sin(.997*q)+.24*np.sin(2.001*q)
                   +.11*np.sin(3.004*q)) * np.sin(np.pi*t/dur)**2
        elif mode == 'glass':
            # The four-note signature is first heard as individual attacks,
            # then as a single chord when the four rays meet at the end.
            sig = (np.sin(q+.7*np.sin(2.82*q)*np.exp(-9*t)) + .22*np.sin(3.99*q))
            sig *= (1-np.exp(-365*t))*np.exp(-2.1*t)
        else:
            sig = (np.sin(q)+.24*np.sin(2*q)+.09*np.sin(3*q))*(1-np.exp(-31*t))*np.exp(-.93*t)
        add(frame, sig*amp*np.minimum(1, (dur-t)*12), pan)

    def swell(frame, length, level):
        for pan in (.12, .88):
            t = np.arange(round(length * SR/FPS))/SR
            z = np.cumsum(rng.standard_normal(len(t)))
            z = (z-np.roll(z, 42))/6.5 - (z-np.roll(z, 650))/100
            add(frame-length/2, level*z*np.sin(np.pi*t*FPS/length)**2, pan)

    def pulse(frame, level):
        t = np.arange(SR//2)/SR
        add(frame, level*np.sin(2*np.pi*(49*t+1.33*(1-np.exp(-41*t))))*np.exp(-11*t))

    chords = [(38, 57, 62, 64, 69), (34, 53, 57, 62, 65), (41, 57, 60, 65, 67), (36, 55, 60, 64, 67),
              (31, 50, 57, 58, 65), (34, 53, 60, 62, 69), (38, 52, 57, 62, 65), (36, 55, 60, 62, 67)]
    # Leave the opening slits and the dive free of percussion. Accelerate
    # the figure in the ice gallery without changing the underlying clock.
    film = [0, 0, 1, 2, 3, 4, 5, 6, 0, 1, 3, 6, 7, 2, 3]
    guide = [2, 3, 0, 4, 5, 7, 0, 1, 2, 3, 4, 0, 5, 6, 3, 4, 1, 2, 3, 0, 7]
    # One sustained bar across the title, then four more bars for the in-game comparisons.
    sequence = film + [6] + guide + [5, 2, 3, 6] if launch else guide if tech else film
    guide_at = 32*FPS if launch else 0
    for bar, idx in enumerate(sequence):
        ch = chords[idx]
        start = bar*4*BEAT
        measured = tech and start >= guide_at
        for j, p in enumerate(ch[1:]):
            note(start-24+j*.8, p, .033 if measured else .045, 4, 'bow', [.2, .7, .36, .84][j])
        note(start, ch[0], .112, 3.55, 'bass')
        pattern = [(0, 1), (1.5, 3), (2, 4), (3.5, 2)] if measured else [(0, 4), (1.5, 3), (2.5, 1)]
        if not measured and 7 <= bar <= 9:
            pattern = [(0, 1), (.5, 2), (1, 3), (1.5, 4), (2.5, 3), (3, 2), (3.5, 3)]
        if not measured and bar in (0, 10, 14, 15):
            pattern = [(0, 1)]
        for k, (delay, j) in enumerate(pattern):
            note(start+BEAT*delay, ch[j]+(12 if k == 1 and bar % 3 == 1 else 0),
                 .072 if k else .124, 3, 'key', .32+.11*j)
        if measured or 1 <= bar <= 9 or bar == 13:
            pulse(start, .085)
            if 7 <= bar <= 9 or measured:
                pulse(start+2*BEAT, .062)
            swell(start+BEAT, 6, .007)
            swell(start+3*BEAT, 6, .006)

    mark = duration*FPS - 72
    if tech:
        for second in ([0, 6, 12, 18, 23, 30, 35] + ([41, 45] if launch else [])):
            f = guide_at + second*FPS
            swell(f, 40, .012)
            note(f, 81, .044, 1.6, 'glass', .65)
    if not tech or launch:
        for f, p, pan in [(0, 74, .25), (24, 81, .7), (36, 76, .4), (48, 86, .56)]:
            note(f, p, .13, 2.8, 'glass', pan)
        for f in (48, 156, 240, 360, 432, 468, 504, 604):
            swell(f, 54 if f in (240, 504, 604) else 30, .028 if f in (360, 504, 604) else .019)
            pulse(f, .126)
        for j, f in enumerate((516, 534, 546, 579, 596, 606, 612, 624)):
            note(f, [76, 81, 74, 76, 79, 84, 88, 91][j], .079, 2, 'glass', rng.uniform(.17, .83))
    if launch:
        swell(29*FPS+8, 46, .018)
        for j, pitch in enumerate((74, 81, 76, 86)):
            note(29*FPS+j*3, pitch, .080, 2.5, 'glass', .16+.22*j)

    swell(mark+8, 46, .021)
    for j, pitch in enumerate((74, 81, 76, 86)):
        note(mark+j*3, pitch, .096, 2.5, 'glass', .16+.22*j)
    note(mark+24, 38, .155, 2, 'bass')
    for pitch in (57, 62, 66, 69):
        note(mark+24, pitch, .089, 2, 'key')
    for delay, decay in [(.037, .11), (.081, .085), (.139, .09), (.257, .095), (.50, .133), (.75, .108), (1, .084)]:
        a = int(delay*SR)
        mix[a:] += mix[:-a, ::-1]*decay
    if not tech or launch:
        # Muffle the mix during the dive; let the upper partials break
        # through at the moving waterline, frame 604.
        a, b = 492*SR//FPS, 613*SR//FPS
        wet = mix[a:b].copy()
        for _ in range(2):
            integral = np.pad(wet, ((24, 24), (0, 0))).cumsum(axis=0, dtype=float)
            wet = (integral[48:]-integral[:-48])/48
        amount = np.interp(np.arange(b-a)*FPS/SR, [0, 12, 103, 121], [0, .88, .88, 0])
        mix[a:b] += amount[:, None]*(wet-mix[a:b])

    mix *= np.minimum(1, np.arange(n)/(.016*SR))[:, None]
    mix *= np.minimum(1, np.arange(n)[::-1]/(1.15*SR))[:, None]
    mix = np.tanh(mix*(.145/max(.005, mix.std())))
    mix *= .87/np.max(np.abs(mix))
    with wave.open(str(path), 'wb') as f:
        f.setparams((2, 2, SR, 0, 'NONE', ''))
        f.writeframes((mix * 32767).astype('<i2').tobytes())