"""The walkthrough film "How Light Travels" (光如何传播): motion graphics drawn in a browser (tech/tech.js, scenes.js),
cut to the narration of tech/script.json, over 'Aphelion' by Scott Buckley (CC BY 4.0, www.scottbuckley.com.au).

python tech.py <renders> <stills> <takes> <music> <out> [--lang zh|en] [--proxy] [--no-subs] [--voice FILE] [--assets-only]
python tech.py --script <out>          narration.zh-CN.md, narration.en.md and .srt files from tech/script.json
  <renders>: the folder of the figure renders (tech/figures.ps1: spectralgi/renders/<id>/final.png for the
             convergence series conv-N and the reconnection runs, reconnection.log)
  <stills>:  the folder of the offline stills (spectralgi/renders/{kelp,cavern}/final.png and tiles-cavern.txt, the
             tile decisions of that cavern render)
  <takes>:   the real-time takes t1-raw and t1-rr (shots/t1-*.shot: the same walk without a denoiser and with DLSS
             Ray Reconstruction)
  <music>:   Aphelion.mp3 from https://www.scottbuckley.com.au/library/aphelion/
  --voice:   a recording of the narration (it starts at the film's first frame); the music gives way to it
  --no-subs: without the narration as subtitles (for a version that is spoken)
Without a voice the film carries its narration as subtitles and the music alone: the picture leaves the time each
sentence needs, so a voice recorded to narration.*.md fits without a new cut.

Needs node with playwright-core (NODE, NODE_PATH) and Chrome (CHROME), ffmpeg and Pillow (see cut.py).
"""
import json
import os
import re
import subprocess
import sys
from pathlib import Path

from PIL import Image

import cut

HERE = Path(__file__).resolve().parent / "tech"
SCRIPT = json.loads((HERE / "script.json").read_text(encoding="utf-8"))


def stamp(t, srt=False):
    m, s = divmod(t, 60)
    return f"{0:02d}:{int(m):02d}:{s:06.3f}".replace(".", ",") if srt else f"{int(m)}:{s:04.1f}"


def write_script(out):
    """The narration with its times, and the same lines as subtitles."""
    out.mkdir(parents=True, exist_ok=True)
    for lang, name, head in (("zh", "zh-CN", "《光如何传播》旁白稿"), ("en", "en", "Narration of 'How Light Travels'")):
        intro = ("每句话后面是它在影片中的起止时间（分:秒）。画面按这些时间剪好了：照着念，录成一条从影片第一帧开始的音轨，"
                 "用 `python tech.py … --voice 录音.wav --no-subs` 混进去即可，配乐会自动为人声让路。"
                 if lang == "zh" else
                 "Each sentence is followed by its start and end in the film (min:s). The picture is cut to these times: read "
                 "along, record one track that starts at the film's first frame, and mix it in with "
                 "`python tech.py … --voice take.wav --no-subs`; the music gives way to the voice.")
        rows, chapter = [f"# {head}", "", intro, ""], 0
        for line in SCRIPT["lines"]:
            while chapter < len(SCRIPT["chapters"]) and line["t"][0] >= SCRIPT["chapters"][chapter]["at"]:
                c = SCRIPT["chapters"][chapter]
                rows += ["", f"## {stamp(c['at'])}  {c[lang]}", ""]
                chapter += 1
            rows.append(f"- `{stamp(line['t'][0])} – {stamp(line['t'][1])}`  {line[lang]}")
        (out / f"narration.{name}.md").write_text("\n".join(rows) + "\n", encoding="utf-8", newline="\n")
        srt = [f"{i + 1}\n{stamp(l['t'][0], True)} --> {stamp(l['t'][1], True)}\n{l[lang]}\n" for i, l in enumerate(SCRIPT["lines"])]
        (out / f"How-Light-Travels.{name}.srt").write_text("\n".join(srt), encoding="utf-8", newline="\n")
        print(out / f"narration.{name}.md")


def collect(renders, stills_dir, takes, assets):
    """Everything the page loads, and data.json: the numbers and the tile decisions the scenes show."""
    done = renders / "spectralgi" / "renders"
    stills = stills_dir / "spectralgi" / "renders"
    def copy(src, dst, size=None, quality=None):
        if not src.exists():
            print("missing:", src)
            return False
        dst.parent.mkdir(parents=True, exist_ok=True)
        if dst.exists() and dst.stat().st_mtime >= src.stat().st_mtime:
            return True
        image = Image.open(src).convert("RGB")
        if size and image.size != size:
            image = image.resize(size, Image.Resampling.LANCZOS)
        image.save(dst, **({"quality": quality} if quality else {}))
        return True

    for n in (1, 4, 16, 64, 256, 1024):
        copy(done / f"conv-{n}" / "final.png", assets / "conv" / f"{n}.png")
    copy(stills / "cavern" / "final.png", assets / "adaptive" / "final.png", (1920, 1080))
    copy(stills / "kelp" / "final.png", assets / "kelp.jpg", (1920, 1080), 93)
    for name in ("reef-control.png", "reef-beam.png"):
        copy(cut.REPO.parent / "site" / "public" / "img" / name, assets / name)
    data = {}
    frames = 0
    for seq in ("raw", "rr"):                   # the two takes as frames the page can ask for one by one
        video, folder = takes / f"t1-{seq}" / f"t1-{seq}.mkv", assets / f"rt-{seq}"
        if not video.exists():
            print("missing:", video)
            continue
        folder.mkdir(parents=True, exist_ok=True)
        if not (folder / "0000.jpg").exists() or (folder / "0000.jpg").stat().st_mtime < video.stat().st_mtime:
            cut.run([cut.FFMPEG, "-hide_banner", "-loglevel", "error", "-y", "-i", video, "-start_number", "0", "-q:v", "2", folder / "%04d.jpg"])
        frames = len(list(folder.glob("*.jpg")))
    if frames:
        data["rt"] = {"frames": frames}
    # Wavelength reconnection off / on at equal time (figures.ps1 writes reconnection.log): every pair of runs (ids
    # ending in the same number) with its estimated relMSE. The reference program's ratios are those of
    # PRISM/bench/results/recon_ref.txt (its first scene).
    protocol = (renders / "reconnection.log").read_text(encoding="utf-8-sig", errors="replace") if (renders / "reconnection.log").exists() else ""
    runs = {}
    matches = re.findall(r"(\S+) start \(reconnect (\d), \S+, (\d+)x(\d+)\)", protocol)
    for job, mode, w, h in matches:
        found = re.search(rf"PROMO RENDER {re.escape(job)} done in (\d+) s \(noise [\d.]+ relMSE ([\d.eE+-]+)", protocol)
        if found:
            runs.setdefault((int(w), int(h)), {}).setdefault(job.rsplit("-", 1)[-1], {})[mode] = float(found.group(2))
    rows = [{"size": f"{w} × {h}", "pairs": [[p["0"], p["1"]] for _, p in sorted(pairs.items()) if "0" in p and "1" in p]}
            for (w, h), pairs in sorted(runs.items())]
    rows = [row for row in rows if row["pairs"]]
    if rows:
        data["recon"] = {"rows": rows, "seconds": 60, "ref": {"variance": 4.27, "cost": 11.9}, "crop": {"zoom": 2.4, "cx": .5, "cy": .62}}
        shown = next((job for job, mode, w, h in matches if mode == "0" and int(w) == 1280), None)     # the raw render the scene shows
        if shown:
            copy(done / shown / "final.png", assets / "recon" / "off.png")
    tiles = stills_dir / "tiles-cavern.txt"      # written by the render of the still the scene shows
    if tiles.exists():
        lines = tiles.read_text().split("\n")
        x, y = (int(v) for v in lines[0].split()[1:3])
        rows = [[v if v == "B" else int(v) for v in line.split()] for line in lines[1:1 + y]]
        flat = [v for row in rows for v in row]
        # where the film moves in: the half-size window with the most bidirectional tiles
        best, focus = -1, (.5, .5)
        for j in range(0, y - y // 2 + 1, 2):
            for i in range(0, x - x // 2 + 1, 2):
                count = sum(row[i:i + x // 2].count("B") for row in rows[j:j + y // 2])
                if count > best:
                    best, focus = count, ((i + x / 4) / x, (j + y / 4) / y)
        data["tiles"] = {"x": x, "y": y, "rows": rows, "kmax": max([v for v in flat if v != "B"] or [1]), "focus": {"cx": focus[0], "cy": focus[1]},
                         "bidir": flat.count("B"), "pt": len(flat) - flat.count("B"),
                         "note": {"zh": f"这张渲染图最终的分块决定 · {x} × {y} 个 16 像素分块", "en": f"the final tile decisions of this render · {x} × {y} tiles of 16 pixels"}}
    (assets / "data.json").write_text(json.dumps(data, ensure_ascii=False), encoding="utf-8")
    print("assets:", ", ".join(f"{k}" for k in data) or "none of the measured ones yet")


def capture(lang, width, assets, video, subs=True):
    node = os.environ.get("NODE", "node")
    args = [node, HERE / "capture.cjs", "--lang", lang, "--w", width, "--assets", assets, "--video", video, "--ffmpeg", cut.FFMPEG,
            "--fonts", cut.FONTS, "--subs", "1" if subs else "0", "--no-gpu"]      # software drawing: the same on every machine
    if subprocess.run([str(a) for a in args]).returncode:
        raise SystemExit("capture failed")


if __name__ == "__main__":
    args = sys.argv[1:]
    if args and args[0] == "--script":
        write_script(Path(args[1]))
        raise SystemExit
    renders, stills, takes, music, out = (Path(a) for a in args[:5])
    option = lambda name, default=None: args[args.index(name) + 1] if name in args else default
    lang, proxy, subs, voice = option("--lang", "zh"), "--proxy" in args, "--no-subs" not in args, option("--voice")
    assets = out / "assets"
    collect(renders, stills, takes, assets)
    if "--assets-only" in args:
        raise SystemExit
    (out / "work").mkdir(parents=True, exist_ok=True)
    size = (1280, 720) if proxy else (2560, 1440)
    name = f"tech-proxy-{lang}" if proxy else f"SpectralGI-How-Light-Travels-{lang}" + ("" if subs else "-spoken")
    picture = out / "work" / f"{name}-canvas.mkv"
    capture(lang, size[0], assets, picture, subs)
    total = SCRIPT["duration"]
    edit = dict(size=size, fps=24, bars=None, look=None, clips=[dict(src=picture, start=0, len=total)], titles=[],
                music=dict(file=music, at=0, gain=-8.0 if voice else -1.5, fade_in=1.5, fade_out=5.0, len=total))
    if voice:
        edit["voice"] = dict(file=voice, start=0, gain=0, duck=6)
    master = cut.render(edit, out, name, web=not proxy)
    cut.sheet(master, out / f"{name}-sheet.jpg")
    write_script(out)
