"""The micro-film "Where the Light Reaches" (光之所及): in-game third-person takes of the real-time renderer, cut to
'Precipice' by Scott Buckley (CC BY 4.0, www.scottbuckley.com.au).

python microfilm.py <takes> <music> <out> [--proxy]
  <takes>: one folder per shot of shots/*.shot with its video (as tools/film/shoot.py writes them)
  <music>: Precipice.mp3 from https://www.scottbuckley.com.au/library/precipice/
  --proxy: 1280 x 720, for checking the cut
The cut follows the music (it starts .5 s into the film): the gate lights on its first peak (48.2 s of the track),
the End portal opens on the swell at 64.6 s, the dragon's light breaks out where the finale begins (77.9 s).
"""
import sys
from pathlib import Path

from PIL import Image

import cut

MUSIC_AT = .5
#        shot            start   len   into the take   y (which part the 2.39:1 bars keep)   grade
CUT = [
    ("01-dawn",          1.5,  11.0,  0.0,  .50, None),
    ("02-cherry",       12.5,   7.2,  0.6,  .35, None),
    ("04-forest",       19.7,   4.6,  0.0,  .40, None),
    ("03-kelp",         24.3,   6.3,  2.2,  .55, None),
    ("05-village",      30.6,   5.8,  1.0,  .35, None),
    ("08-cavern",       36.4,   4.5,  1.5,  .50, None),
    ("08b-diamonds",    40.9,   4.0,  0.8,  .45, None),
    ("09-portal",       44.9,   8.0,  0.0,  .45, None),
    ("10-nether",       52.9,   6.95, 0.0,  .50, None),
    ("11-stronghold",   59.85,  8.5,  0.0,  .50, None),
    ("12-end",          68.35,  6.5,  0.0,  .50, None),
    ("13-bow",          74.85,  3.55, 0.2,  .40, None),
    ("14-fall",         78.4,   9.5,  0.0,  .50, None),
    ("15-egg",          87.9,   4.5,  1.0,  .45, None),
    ("16-home",         92.4,  15.0,  0.0,  .45, None),
]
END = 119.6


def edit(takes, music, size, work):
    black = work / "black.png"
    Image.new("RGB", (64, 36), (0, 0, 0)).save(black)
    clips = [dict(src=black, start=0, len=CUT[0][1], move=((1, .5, .5), (1, .5, .5)))]
    for name, start, length, at, y, grade in CUT:
        clips.append(dict(src=takes / name / f"{name}.mkv", start=start, len=length, at=at, y=y, grade=grade))
    clips[1]["fade_in"] = 2.5
    clips[-1]["fade_out"] = 2.2
    tail = clips[-1]["start"] + clips[-1]["len"]
    clips.append(dict(src=black, start=tail, len=END - tail, move=((1, .5, .5), (1, .5, .5))))
    white, soft = (245, 243, 238), (214, 212, 206)
    titles = [
        # the claim, early and small: what follows is the game, as played
        dict(start=4.6, len=5.4, fade=(1.2, 1.2), items=[
            dict(text="实时路径追踪 · 游戏内实机录制", kind="cjk", size=.026, weight=400, tracking=.32, x=.5, y=.765, color=white, alpha=.92),
            dict(text="PATH TRACED IN REAL TIME · CAPTURED IN GAME", size=.0125, weight=500, width=112, tracking=.42, x=.5, y=.797, color=soft, alpha=.8),
        ]),
        dict(start=99.2, len=7.4, fade=(1.6, 1.4), items=[
            dict(text="光之所及", kind="cjk", size=.082, weight=300, tracking=.5, x=.512, y=.47, color=white),
            dict(rule=(.445, .555), y=.512, alpha=.55, color=white),
            dict(text="WHERE THE LIGHT REACHES", size=.0185, weight=400, width=118, tracking=.62, x=.506, y=.556, color=soft, alpha=.92),
        ]),
        dict(start=108.4, len=10.4, fade=(1.2, 2.2), items=[
            dict(text="SpectralGI", size=.058, weight=760, width=125, tracking=-.01, x=.5, y=.468, color=white),
            dict(text="为 Minecraft 带来路径追踪    ·    PATH TRACING FOR MINECRAFT", kind="cjk", size=.0165, weight=400, tracking=.2, x=.5, y=.528, color=soft, alpha=.9),
            dict(text="spectralgi.logicneko.com", size=.0145, weight=450, width=108, tracking=.14, x=.5, y=.574, color=soft, alpha=.75),
            dict(text="Music: 'Precipice' by Scott Buckley · CC BY 4.0 · www.scottbuckley.com.au", size=.0135, weight=400, width=104, tracking=.08, x=.5, y=.862, color=soft, alpha=.8),
            dict(text="Not an official Minecraft product. Not approved by or associated with Mojang or Microsoft.", size=.0115, weight=400, width=104, tracking=.06, x=.5, y=.893, color=soft, alpha=.62),
        ]),
    ]
    return dict(size=size, fps=24, bars=2.39, clips=clips, titles=titles,
                # a little grain keeps the dark scenes from banding; the frame's corners fall off slightly
                look="vignette=angle=PI/7,noise=alls=4:allf=t",
                music=dict(file=music, start=MUSIC_AT, gain=-1.0, fade_out=1.5))


if __name__ == "__main__":
    takes, music, out = Path(sys.argv[1]), Path(sys.argv[2]), Path(sys.argv[3])
    proxy = "--proxy" in sys.argv
    (out / "work").mkdir(parents=True, exist_ok=True)
    name = "microfilm-proxy" if proxy else "SpectralGI-Where-the-Light-Reaches"
    master = cut.render(edit(takes, music, (1280, 720) if proxy else (2560, 1440), out / "work"), out, name, web=not proxy)
    cut.sheet(master, out / f"{name}-sheet.jpg")
