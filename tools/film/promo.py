"""The showcase film "Measured Light" (光的刻度): offline renders only, cut to 'Discovery' by Scott Buckley
(CC BY 4.0, www.scottbuckley.com.au).

python promo.py <clips> <stills> <music> <out> [--proxy]
  <clips>:  the graded cinema shots (cathedral-nave.mov, harbor-glide.mov, harbor-village.mov, sakura-stream.mov,
            grotto-push.mov: 2560 x 1440, 24 fps; see docs/validation.md, Earlier film masters)
  <stills>: the folder of the offline stills of the short film's locations (spectralgi/renders/<name>/final.png,
            rendered by tools/promo/PromoRender.java from the snapshots the shot scripts take)
  <music>:  Discovery.mp3 from https://www.scottbuckley.com.au/library/discovery/
The track runs at 120 beats per minute: one bar is 48 frames, and every cut falls on a bar line. The film uses the
first 41 bars (intro, build, first theme) and leaves on the quiet bar after the theme's last chord.
"""
import sys
from pathlib import Path

from PIL import Image, ImageDraw

import cut

BAR = 2.0
FIRST_BEAT = .094          # the track's first downbeat
WHITE, SOFT = (245, 243, 238), (214, 212, 206)
SPECTRUM = [(91, 75, 255), (62, 100, 255), (34, 184, 230), (33, 206, 120), (201, 217, 42), (255, 176, 31), (255, 122, 42), (255, 71, 51)]


def spectrum_line(size, y, half_width, alpha, thick=.0016):
    """A hairline in the colours of the visible spectrum, centred, half_width in fractions of the frame."""
    w, h = size
    image = Image.new("RGBA", size, (0, 0, 0, 0))
    if half_width <= 0 or alpha <= 0:
        return image
    x0, x1 = round(w * (.5 - half_width)), round(w * (.5 + half_width))
    strip = Image.new("RGB", (len(SPECTRUM), 1))
    strip.putdata(SPECTRUM)
    strip = strip.resize((max(2, x1 - x0), max(2, round(thick * h))), Image.Resampling.BICUBIC).convert("RGBA")
    strip.putalpha(round(255 * alpha))
    image.alpha_composite(strip, (x0, round(y * h)))
    return image


def smooth(u):
    u = min(1, max(0, u))
    return u * u * (3 - 2 * u)


def opening(size, fps):
    """The line of light draws from the centre, the title rises out of it."""
    def frame(n, count):
        t = n / fps
        image = spectrum_line(size, .5, .23 * smooth(t / 2.2), 1 - smooth((t - 6.4) / 1.2))
        fade = smooth((t - 1.2) / 1.6) * (1 - smooth((t - 6.2) / 1.2))
        if fade > 0:
            text = cut.layer(size, [
                dict(text="光的刻度", kind="cjk", size=.064, weight=300, tracking=.52, x=.513, y=.455, color=WHITE, alpha=fade),
                dict(text="MEASURED LIGHT", size=.0175, weight=400, width=118, tracking=.66, x=.506, y=.556, color=SOFT, alpha=.92 * fade),
                dict(text="离线光谱渲染    ·    OFFLINE SPECTRAL RENDERS", kind="cjk", size=.0125, weight=400, tracking=.34, x=.5, y=.62, color=SOFT,
                     alpha=.7 * smooth((t - 2.6) / 1.4) * (1 - smooth((t - 6.0) / 1.2))),
            ])
            image.alpha_composite(text)
        return image
    return frame


def caption(start, length, zh, en):
    return dict(start=start + .5, len=length - .9, fade=(.7, .6), items=[
        dict(rule=(.046, .062), y=.9015, alpha=.9, color=WHITE),
        dict(text=zh, kind="cjk", size=.0185, weight=400, tracking=.14, x=.07, y=.908, anchor="l", color=WHITE, alpha=.95),
        dict(text=en, size=.0125, weight=500, width=110, tracking=.26, x=.07, y=.937, anchor="l", color=SOFT, alpha=.8),
    ])


def edit(clips_dir, stills, music, size, work):
    black = work / "black.png"
    Image.new("RGB", (64, 36), (0, 0, 0)).save(black)
    hold = ((1, .5, .5), (1, .5, .5))
    clips, titles = [], []

    def shot(name, bars, zh, en, at=0, **more):
        start = clips[-1]["start"] + clips[-1]["len"] if clips else 0
        clips.append(dict(src=clips_dir / f"{name}.mov", start=start, len=bars * BAR, at=at, **more))
        titles.append(caption(start, bars * BAR, zh, en))

    def still(name, bars, zh, en, move, **more):
        start = clips[-1]["start"] + clips[-1]["len"]
        clips.append(dict(src=stills / "spectralgi" / "renders" / name / "final.png", start=start, len=bars * BAR, move=move, **more))
        titles.append(caption(start, bars * BAR, zh, en))

    cinema = "2560 × 1440  ·  {} S PER FRAME  ·  RTX 4070 SUPER"
    adaptive = "2560 × 1440  ·  ADAPTIVE  ·  {} MIN  ·  RTX 5060 LAPTOP"
    clips.append(dict(src=black, start=0, len=4 * BAR, move=hold))
    shot("cathedral-nave", 4, "教堂 · 雾中的光柱", cinema.format(256), fade_in=1.2)
    shot("harbor-glide", 4, "港湾 · 月光与灯影", cinema.format(256))
    shot("harbor-village", 4, "村落 · 每一扇亮着的窗", cinema.format(256))
    shot("sakura-stream", 5, "樱花溪 · 从水底到水面", cinema.format(480))
    still("kelp", 1.5, "海带林 · 水的吸收与散射", adaptive.format(9), ((1.0, .5, .5), (1.22, .56, .5)))
    still("dawn", 1.5, "日出 · 海面上的光路", adaptive.format(5), ((1.18, .62, .5), (1.0, .5, .5)))
    shot("grotto-push", 5, "冰窟 · 冰、岩浆与天光", cinema.format(512))
    still("cavern", 2, "熔岩洞窟 · 岩浆的光漫过岩壁", adaptive.format(9), ((1.0, .5, .5), (1.3, .42, .52)), dissolve=.6)
    still("portalroom", 2, "末地传送门 · 岩浆与火把", adaptive.format(8), ((1.25, .58, .56), (1.0, .5, .5)))
    still("cherry", 2, "樱花坡 · 透过花叶的阳光", adaptive.format(5), ((1.0, .5, .5), (1.22, .62, .42)))
    still("village", 1.5, "黄昏 · 天光与灯光的交界", adaptive.format(6), ((1.2, .4, .5), (1.0, .5, .5)))
    still("gate", 1.5, "传送门 · 发光的表面照亮一切", adaptive.format(6), ((1.0, .5, .5), (1.2, .52, .46)))
    still("home", 2, "落日 · 回到出发的山坡", adaptive.format(5), ((1.16, .5, .46), (1.0, .5, .5)), fade_out=.5)
    tail = clips[-1]["start"] + clips[-1]["len"]
    clips.append(dict(src=black, start=tail, len=3 * BAR, move=hold))
    titles.insert(0, dict(start=0, len=4 * BAR, fade=0, frames=opening(size, 24)))
    titles.append(dict(start=tail + .05, len=3 * BAR - .1, fade=(.5, 1.6), items=[
        dict(text="SpectralGI", size=.058, weight=760, width=125, tracking=-.01, x=.5, y=.468, color=WHITE),
        dict(text="为 Minecraft 带来路径追踪    ·    PATH TRACING FOR MINECRAFT", kind="cjk", size=.0165, weight=400, tracking=.2, x=.5, y=.528, color=SOFT, alpha=.9),
        dict(text="spectralgi.logicneko.com", size=.0145, weight=450, width=108, tracking=.14, x=.5, y=.574, color=SOFT, alpha=.75),
        dict(text="Offline renders: cinema shots colour graded, stills as rendered. Music: 'Discovery' by Scott Buckley · CC BY 4.0 · www.scottbuckley.com.au", size=.0135, weight=400, width=104, tracking=.08, x=.5, y=.862, color=SOFT, alpha=.8),
        dict(text="Not an official Minecraft product. Not approved by or associated with Mojang or Microsoft.", size=.0115, weight=400, width=104, tracking=.06, x=.5, y=.893, color=SOFT, alpha=.62),
    ]))
    total = tail + 3 * BAR
    return dict(size=size, fps=24, bars=None, clips=clips, titles=titles, look="noise=alls=3:allf=t",
                music=dict(file=music, at=FIRST_BEAT, gain=1.5, fade_out=3.6, len=total))      # the track's quiet first third: about -16.5 LUFS


if __name__ == "__main__":
    clips_dir, stills, music, out = (Path(a) for a in sys.argv[1:5])
    proxy = "--proxy" in sys.argv
    (out / "work").mkdir(parents=True, exist_ok=True)
    name = "promo-proxy" if proxy else "SpectralGI-Measured-Light"
    master = cut.render(edit(clips_dir, stills, music, (1280, 720) if proxy else (2560, 1440), out / "work"), out, name, web=not proxy)
    cut.sheet(master, out / f"{name}-sheet.jpg")
