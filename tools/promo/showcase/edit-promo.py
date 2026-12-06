"""Intro video edit of the showcase clips: title card, the six shots with cross-fades, end card; burned-in captions
(one cut per language), H.264 at 40 Mbit/s. Runs where the clips are (a render host: static ffmpeg with libass, Noto CJK fonts).

python3 edit-promo.py <clip dir: <shot>.mp4> <out.mp4> <zh|en> [ffmpeg] [fonts dir] [w h]
"""
import re
import subprocess
import sys
from pathlib import Path

SHOTS = [  # order of the cut: afternoon -> afternoon by the water -> night -> under ground
    ("cathedral-nave", "雾中光束 · 彩色玻璃", "Light shafts in fog · stained glass"),
    ("sakura-stream", "水下焦散 · 花间光束", "Caustics under water · shafts through the blossoms"),
    ("harbor-glide", "月夜港湾 · 灯笼与倒影", "Harbour at night · lanterns and reflections"),
    ("harbor-village", "村庄窗光 · 多光源", "Village windows · many lights"),
    ("grotto-push", "冰洞 · 蛙明灯与间接光", "Ice grotto · froglights and indirect light"),
]
TITLE = ("SpectralGI", "当光拥有了形状", "When light takes shape")
END = ("SpectralGI · Minecraft 光谱路径追踪\n全部画面离线渲染 · DLSS 光线重建（DLAA）降噪 · 2560×1440",
       "SpectralGI · spectral path tracing for Minecraft\nAll footage rendered offline\nDenoised with DLSS Ray Reconstruction (DLAA) · 2560×1440")
TITLE_S, END_S, FADE = 3.5, 5.0, 0.8


def duration(ffmpeg, path):
    err = subprocess.run([ffmpeg, "-hide_banner", "-i", str(path)], capture_output=True, text=True).stderr
    h, m, s = re.search(r"Duration: (\d+):(\d+):([\d.]+)", err).groups()
    return int(h) * 3600 + int(m) * 60 + float(s)


def ts(t):
    t = max(0.0, t)
    return f"{int(t // 3600)}:{int(t % 3600 // 60):02d}:{t % 60:05.2f}"


def main():
    src, out, lang = Path(sys.argv[1]), Path(sys.argv[2]), sys.argv[3]
    ffmpeg = sys.argv[4] if len(sys.argv) > 4 else "ffmpeg"
    fonts = sys.argv[5] if len(sys.argv) > 5 else "/usr/share/fonts/opentype/noto"
    w, h = (int(sys.argv[6]), int(sys.argv[7])) if len(sys.argv) > 7 else (2560, 1440)
    zh = lang == "zh"
    clips = [(src / f"{s}.mp4", zh_cap if zh else en_cap) for s, zh_cap, en_cap in SHOTS]
    lengths = [TITLE_S] + [duration(ffmpeg, c) for c, _ in clips] + [END_S]
    starts = [0.0]
    for k in range(1, len(lengths)):
        starts.append(starts[-1] + lengths[k - 1] - FADE)
    total = starts[-1] + lengths[-1]

    font = "Noto Sans CJK SC"
    big, mid, cap = round(h * .085), round(h * .036), round(h * .035)
    ass = [
        "[Script Info]", "ScriptType: v4.00+", f"PlayResX: {w}", f"PlayResY: {h}", "WrapStyle: 2", "",
        "[V4+ Styles]",
        "Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, "
        "Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, "
        "MarginV, Encoding",
        f"Style: Title,{font},{big},&H00FFFFFF,&H00FFFFFF,&H00000000,&H00000000,0,0,0,0,100,100,{round(h * .004)},0,1,0,0,5,0,0,0,1",
        f"Style: Sub,{font},{mid},&H00D8D8D8,&H00FFFFFF,&H00000000,&H00000000,0,0,0,0,100,100,0,0,1,0,0,5,0,0,0,1",
        f"Style: Cap,{font},{cap},&H00FFFFFF,&H00FFFFFF,&H80000000,&H64000000,0,0,0,0,100,100,0,0,1,"
        f"{max(1, round(h * .0012))},{max(1, round(h * .0015))},1,{round(w * .045)},0,{round(h * .07)},1",
        "", "[Events]", "Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text",
    ]
    t0, t1 = .4, TITLE_S - .2
    ass.append(f"Dialogue: 0,{ts(t0)},{ts(t1)},Title,,0,0,0,,{{\\fad(600,500)\\pos({w // 2},{round(h * .45)})}}{TITLE[0]}")
    ass.append(f"Dialogue: 0,{ts(t0 + .3)},{ts(t1)},Sub,,0,0,0,,{{\\fad(600,500)\\pos({w // 2},{round(h * .56)})}}"
               f"{TITLE[1] if zh else TITLE[2]}")
    for k, (_, text) in enumerate(clips):
        a, b = starts[k + 1] + FADE + .3, starts[k + 1] + lengths[k + 1] - FADE - .2
        ass.append(f"Dialogue: 0,{ts(a)},{ts(b)},Cap,,0,0,0,,{{\\fad(500,500)}}{text}")
    end = END[0] if zh else END[1]
    ass.append(f"Dialogue: 0,{ts(starts[-1] + .5)},{ts(total - .3)},Sub,,0,0,0,,{{\\fad(600,600)\\pos({w // 2},{h // 2})}}"
               + end.replace("\n", "\\N"))
    sub = out.with_suffix(".ass")
    sub.write_text("\n".join(ass) + "\n", encoding="utf-8")

    args = [ffmpeg, "-y", "-hide_banner", "-loglevel", "error",
            "-f", "lavfi", "-t", str(TITLE_S), "-i", f"color=black:s={w}x{h}:r=24"]
    for c, _ in clips:
        args += ["-i", str(c)]
    args += ["-f", "lavfi", "-t", str(END_S), "-i", f"color=black:s={w}x{h}:r=24",
             "-f", "lavfi", "-t", f"{total:.3f}", "-i", "anullsrc=r=48000:cl=stereo"]
    n = len(lengths)
    chain = [f"[{k}:v]fps=24,scale={w}:{h}:flags=lanczos,setsar=1,format=yuv444p,settb=AVTB[v{k}]" for k in range(n)]
    last = "v0"
    for k in range(1, n):
        chain.append(f"[{last}][v{k}]xfade=transition=fade:duration={FADE}:offset={starts[k]:.3f}[x{k}]")
        last = f"x{k}"
    chain.append(f"[{last}]subtitles='{sub}':fontsdir='{fonts}',format=yuv420p[out]")
    args += ["-filter_complex", ";".join(chain), "-map", "[out]", "-map", f"{n}:a",
             "-c:v", "libx264", "-preset", "slow", "-b:v", "40M", "-maxrate", "50M", "-bufsize", "80M",
             "-profile:v", "high", "-tune", "film",
             "-c:a", "aac", "-b:a", "128k", "-movflags", "+faststart", "-shortest", str(out)]
    subprocess.run(args, check=True)
    print(f"edit {out}: {total:.1f} s, {len(clips)} shots, {lang}")


if __name__ == "__main__":
    main()
