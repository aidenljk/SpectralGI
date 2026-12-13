"""A small edit on ffmpeg: cuts, dissolves, grades, moves over stills, titles, music and a voice.

An edit is a dict (see microfilm.py, promo.py, tech.py):
  size (w, h), fps, bars (picture aspect inside the frame, e.g. 2.39, or None), look (ffmpeg filters over the
  whole picture, e.g. grain), clips, titles, music, voice.
A clip: src (video or still image), start (s, in the film; clips are laid out in this order and must not leave
  gaps), len (s), at (s into the source), dissolve (s: cross-fade from the clip before it), fade_in / fade_out (s,
  from / to black), grade (ffmpeg filters), y (0..1: which part of the height the bars keep, default .5), speed
  (source seconds per film second), and for stills move = ((zoom, cx, cy), (zoom, cx, cy)): the view at the start
  and the end, zoom 1 = the whole image wide, centre in 0..1.
A title: start, len, fade (s) or (in, out), items = [text items of text()]; frames (optional): a function
  (frame index, frames) -> RGBA image for animated graphics instead of items; video (optional): a file with alpha.
music: file, at (s into the file), gain (dB), fade_in, fade_out, len (default: the film), or segments: a list of
  such dicts with "start" (s in the film) that are mixed, for music edits.
voice (optional): file, start (s), gain (dB), duck (how hard the music gives way: a compressor ratio).

Needs ffmpeg / ffprobe (FFMPEG, or <deps>/tools/ffmpeg) and Pillow. Fonts: FILM_FONTS or <site>/tools/fonts
(Archivo.ttf, NotoSansSC.ttf: variable fonts).
"""
import hashlib
import json
import os
import subprocess
import sys
from pathlib import Path

from PIL import Image, ImageDraw, ImageFont

REPO = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO / "tools"))
import sgienv  # noqa: E402


def _ffmpeg_dir():
    if os.environ.get("FFMPEG"):
        return Path(os.environ["FFMPEG"]).parent
    for found in sorted((sgienv.deps() / "tools" / "ffmpeg").glob("*/bin/ffmpeg.exe")):
        return found.parent
    return None


_DIR = _ffmpeg_dir()
FFMPEG = str(_DIR / "ffmpeg") if _DIR else "ffmpeg"
FFPROBE = str(_DIR / "ffprobe") if _DIR else "ffprobe"
FONTS = Path(os.environ.get("FILM_FONTS", REPO.parent / "site" / "tools" / "fonts"))
IMAGES = {".png", ".jpg", ".jpeg", ".webp", ".exr"}
BT709 = ["-color_primaries", "bt709", "-color_trc", "bt709", "-colorspace", "bt709", "-color_range", "tv"]
# Every step from RGB to YUV names the matrix: ffmpeg's default is BT.601, and a file tagged BT.709 afterwards plays
# with greens too dark and reds too strong.
TO_YUV = "scale=out_color_matrix=bt709:out_range=tv,format=yuv444p"
WEB_BYTES = 25.4e6          # a file of the site's asset bundle may have 25 MiB


def run(args, **kw):
    result = subprocess.run([str(a) for a in args], capture_output=True, **kw)
    if result.returncode:
        sys.stderr.write(result.stderr.decode("utf-8", "replace")[-3000:])
        raise SystemExit(f"{Path(str(args[0])).name} failed ({result.returncode})")
    return result


def duration(path):
    out = run([FFPROBE, "-v", "error", "-show_entries", "format=duration", "-of", "csv=p=0", path]).stdout
    return float(out.decode().strip())


# ---- text

def font(kind, size, weight=400, width=100):
    """kind: "latin" (Archivo: weight 100..900, width 62..125) or "cjk" (Noto Sans SC: weight 100..900)."""
    f = ImageFont.truetype(str(FONTS / ("Archivo.ttf" if kind == "latin" else "NotoSansSC.ttf")), size)
    f.set_variation_by_axes([weight, width] if kind == "latin" else [weight])
    return f


def text(draw, frame, item):
    """item: text, x, y (fractions of the frame), size (fraction of the frame height), kind, weight, width,
    tracking (em between letters), anchor ("l", "m", "r"), color (r, g, b), alpha (0..1)."""
    w, h = frame
    size = max(8, round(item["size"] * h))
    f = font(item.get("kind", "latin"), size, item.get("weight", 400), item.get("width", 100))
    gap = item.get("tracking", 0) * size
    widths = [f.getlength(ch) for ch in item["text"]]
    total = sum(widths) + gap * max(0, len(widths) - 1)
    x = item["x"] * w - {"l": 0, "m": total / 2, "r": total}[item.get("anchor", "m")]
    y = item["y"] * h
    color = tuple(item.get("color", (255, 255, 255))) + (round(255 * item.get("alpha", 1)),)
    for ch, advance in zip(item["text"], widths):
        draw.text((x, y), ch, font=f, fill=color, anchor="ls")
        x += advance + gap
    return total


def layer(frame, items):
    image = Image.new("RGBA", frame, (0, 0, 0, 0))
    draw = ImageDraw.Draw(image)
    for item in items:
        if "rule" in item:        # a hairline: rule = (x0, x1) fractions, y, alpha
            x0, x1 = item["rule"]
            y = round(item["y"] * frame[1])
            draw.line([(x0 * frame[0], y), (x1 * frame[0], y)], fill=tuple(item.get("color", (255, 255, 255))) + (round(255 * item.get("alpha", 1)),),
                      width=max(1, round(item.get("thick", .0012) * frame[1])))
        else:
            text(draw, frame, item)
    return image


# ---- clips

def _key(*parts):
    return hashlib.sha256(json.dumps(parts, sort_keys=True, default=str).encode()).hexdigest()[:16]


def _still_frames(clip, size, picture, fps, frames, sink):
    """A move over a still: every frame resampled from the full image (no pixel snapping, no judder)."""
    image = Image.open(clip["src"]).convert("RGB")
    (z0, x0, y0), (z1, x1, y1) = clip.get("move", ((1, .5, .5), (1.04, .5, .5)))
    aspect = picture[0] / picture[1]
    for i in range(frames):
        u = i / max(1, frames - 1)
        u = u * u * (3 - 2 * u) if clip.get("ease", True) else u
        zoom, cx, cy = z0 + (z1 - z0) * u, x0 + (x1 - x0) * u, y0 + (y1 - y0) * u
        vw = image.width / zoom
        vh = vw / aspect
        left = min(max(cx * image.width - vw / 2, 0), image.width - vw)
        top = min(max(cy * image.height - vh / 2, 0), image.height - vh)
        view = image.transform(picture, Image.Transform.AFFINE, (vw / picture[0], 0, left, 0, vh / picture[1], top), Image.Resampling.BICUBIC)
        sink.write(view.tobytes())


def clip_file(clip, edit, work):
    """The clip as its own file: trimmed, cropped to the picture area, graded, faded; with the frames a dissolve needs."""
    w, h = edit["size"]
    fps = edit["fps"]
    picture = (w, 2 * round(w / edit["bars"] / 2)) if edit.get("bars") else (w, h)
    frames = round((clip["len"] + clip.get("dissolve", 0)) * fps)
    src = Path(clip["src"])
    stamp = src.stat().st_mtime_ns
    out = work / f"clip-{_key(clip, edit['size'], edit.get('bars'), fps, stamp)}.mkv"
    if out.exists():
        return out, picture
    filters = []
    still = src.suffix.lower() in IMAGES
    if not still:
        if clip.get("speed", 1) != 1:
            filters.append(f"setpts=PTS/{clip['speed']}")
        filters.append(f"fps={fps}")
        filters.append("tpad=stop_mode=clone:stop_duration=60")     # a take shorter than its slot holds its last frame
        filters.append(f"scale={w}:{h}:flags=lanczos:out_color_matrix=bt709:out_range=tv")
        filters.append("format=yuv444p")
        if picture[1] != h:
            filters.append(f"crop={w}:{picture[1]}:0:{round((h - picture[1]) * clip.get('y', .5))}")
    else:
        filters.append(TO_YUV)
    if clip.get("grade"):
        filters.append(clip["grade"])
    if clip.get("fade_in"):
        filters.append(f"fade=t=in:st=0:d={clip['fade_in']}")
    if clip.get("fade_out"):
        filters.append(f"fade=t=out:st={frames / fps - clip['fade_out']}:d={clip['fade_out']}")
    encode = ["-frames:v", frames, "-an", "-c:v", "libx264", "-preset", "veryfast", "-crf", "9", "-pix_fmt", "yuv444p", *BT709, "-g", fps, out]
    vf = ["-vf", ",".join(filters)]
    if still:
        process = subprocess.Popen([FFMPEG, "-hide_banner", "-loglevel", "error", "-y", "-f", "rawvideo", "-pix_fmt", "rgb24",
                                    "-s", f"{picture[0]}x{picture[1]}", "-r", str(fps), "-i", "-", *vf, *map(str, encode)], stdin=subprocess.PIPE)
        _still_frames(clip, edit["size"], picture, fps, frames, process.stdin)
        process.stdin.close()
        if process.wait():
            raise SystemExit(f"ffmpeg failed on {src.name}")
    else:
        # the source second the clip starts at; with a dissolve it starts that much earlier
        at = max(0, clip.get("at", 0) - clip.get("dissolve", 0) * clip.get("speed", 1))
        run([FFMPEG, "-hide_banner", "-loglevel", "error", "-y", "-ss", f"{at:.4f}", "-i", src, *vf, *encode])
    return out, picture


# ---- the film

def _picture(edit, files, picture, look, path):
    """Cuts and dissolves (a dissolving clip brings its own lead-in frames), the look, the bars."""
    w, h = edit["size"]
    fps = edit["fps"]
    clips = edit["clips"]
    total = clips[-1]["start"] + clips[-1]["len"]
    inputs, graph, current, length = [], [], "[0:v]", clips[0]["len"]
    for file in files:
        inputs += ["-i", file]
    for i in range(1, len(files)):
        d = clips[i].get("dissolve", 0)
        if d:
            # xfade wants one time base on both inputs (concat leaves 1/1000000, a file 1/1000)
            graph.append(f"{current}settb=AVTB[a{i}];[{i}:v]settb=AVTB[b{i}];[a{i}][b{i}]xfade=transition=fade:duration={d}:offset={length - d:.4f}[x{i}]")
        else:
            graph.append(f"{current}[{i}:v]concat=n=2:v=1:a=0[x{i}]")
        current = f"[x{i}]"
        length += clips[i]["len"]
    chain = [look] if look else []
    if picture[1] != h:
        chain.append(f"pad={w}:{h}:0:{(h - picture[1]) // 2}:black")
    chain.append("format=yuv444p")
    graph.append(f"{current}{','.join(chain)}[pic]")
    run([FFMPEG, "-hide_banner", "-loglevel", "error", "-y", *inputs, "-filter_complex", ";".join(graph), "-map", "[pic]",
         "-frames:v", round(total * fps), "-c:v", "libx264", "-preset", "veryfast", "-crf", "9", "-pix_fmt", "yuv444p", *BT709, path])


def _finish(edit, picture_file, work, name, last="format=yuv420p"):
    """What lays titles and sound over a picture: (ffmpeg inputs, filter graph ending in [v] and [a], has audio)."""
    w, h = edit["size"]
    fps = edit["fps"]
    clips = edit["clips"]
    total = clips[-1]["start"] + clips[-1]["len"]
    inputs, graph, current = ["-i", picture_file], [], "[0:v]"
    for i, title in enumerate(edit.get("titles", [])):
        fade = title.get("fade", .6)
        fade_in, fade_out = fade if isinstance(fade, (tuple, list)) else (fade, fade)
        count = round(title["len"] * fps)
        if "video" in title:            # frames with alpha rendered elsewhere (tech.py: a browser)
            inputs += ["-i", title["video"]]
        elif "frames" in title:
            folder = work / f"title-{name}-{i}"
            folder.mkdir(exist_ok=True)
            for n in range(count):
                file = folder / f"{n:05d}.png"
                if not file.exists():
                    title["frames"](n, count).save(file, compress_level=1)
            inputs += ["-framerate", fps, "-i", folder / "%05d.png"]
        else:
            file = work / f"title-{name}-{i}.png"
            layer((w, h), title["items"]).save(file)
            inputs += ["-loop", "1", "-framerate", fps, "-t", f"{title['len']:.4f}", "-i", file]
        steps = ["format=rgba"]
        if fade_in:
            steps.append(f"fade=t=in:st=0:d={fade_in}:alpha=1")
        if fade_out:
            steps.append(f"fade=t=out:st={title['len'] - fade_out:.4f}:d={fade_out}:alpha=1")
        steps += ["scale=out_color_matrix=bt709:out_range=tv", "format=yuva444p", f"setpts=PTS+{title['start']:.4f}/TB"]
        graph.append(f"[{i + 1}:v]{','.join(steps)}[t{i}]")
        graph.append(f"{current}[t{i}]overlay=eof_action=pass:format=yuv444[o{i}]")
        current = f"[o{i}]"
    graph.append(f"{current}setparams=color_primaries=bt709:color_trc=bt709:colorspace=bt709,{last}[v]")
    # music, and a voice that the music makes room for
    music, voice = edit.get("music"), edit.get("voice")
    names = []

    def index():
        return sum(1 for a in inputs if a == "-i")

    if music:
        for j, seg in enumerate(music.get("segments", [music])):
            start = seg.get("start", 0)
            span = seg.get("len", total - start)
            at = index()
            inputs += ["-ss", f"{seg.get('at', 0):.4f}", "-t", f"{span:.4f}", "-i", seg["file"]]
            steps = ["aresample=48000", "aformat=channel_layouts=stereo", f"volume={seg.get('gain', 0)}dB"]
            if seg.get("fade_in"):
                steps.append(f"afade=t=in:st=0:d={seg['fade_in']}")
            if seg.get("fade_out"):
                steps.append(f"afade=t=out:st={span - seg['fade_out']:.4f}:d={seg['fade_out']}")
            steps.append(f"adelay={round(start * 1000)}:all=1")
            graph.append(f"[{at}:a]{','.join(steps)}[m{j}]")
            names.append(f"[m{j}]")
        graph.append(f"{''.join(names)}amix=inputs={len(names)}:normalize=0[music]" if len(names) > 1 else f"{names[0]}anull[music]")
    if voice:
        at = index()
        inputs += ["-i", voice["file"]]
        graph.append(f"[{at}:a]aresample=48000,aformat=channel_layouts=stereo,volume={voice.get('gain', 0)}dB,"
                     f"adelay={round(voice.get('start', 0) * 1000)}:all=1,apad=whole_dur={total:.4f},asplit[voice][key]")
        if music:
            graph.append(f"[music][key]sidechaincompress=threshold=0.02:ratio={voice.get('duck', 6)}:attack=40:release=700[bed]")
            graph.append("[bed][voice]amix=inputs=2:normalize=0[mix]")
        else:
            graph.append("[voice][key]amix=inputs=2:weights=1 0:normalize=0[mix]")
    elif music:
        graph.append("[music]anull[mix]")
    if music or voice:
        graph.append(f"[mix]alimiter=limit=0.89:level=false,apad=whole_dur={total:.4f},atrim=0:{total:.4f}[a]")
    return inputs, graph, bool(music or voice)


def _fit(source, out, codec, seconds, fps, crf, limit, audio_kbps, work):
    """Constant quality, or two passes at the bit rate that fills `limit` bytes when that came out larger."""
    common = ["-hide_banner", "-loglevel", "error", "-y", "-i", source, "-pix_fmt", "yuv420p", "-g", fps * 2, "-keyint_min", fps, *BT709]
    sound = ["-c:a", "aac", "-b:a", f"{audio_kbps}k", "-movflags", "+faststart"]
    if codec == "h264":
        video = ["-c:v", "libx264", "-preset", "slow", "-profile:v", "high", "-level", "4.0"]
        quality = ["-crf", crf]
    else:
        video = ["-c:v", "libaom-av1", "-cpu-used", "6", "-row-mt", "1", "-tiles", "2x2", "-threads", "16", "-lag-in-frames", "25"]
        quality = ["-crf", crf, "-b:v", "0"]
    run([FFMPEG, *common, *video, *quality, *sound, out])
    if out.stat().st_size > limit:
        kbps = int((limit * 8 / seconds / 1000 - audio_kbps) * .965)
        log = work / f"{out.stem}-2pass"
        rate = ["-b:v", f"{kbps}k"] + (["-maxrate", f"{kbps * 2}k", "-bufsize", f"{kbps * 4}k"] if codec == "h264" else [])
        run([FFMPEG, *common, *video, *rate, "-pass", "1", "-passlogfile", log, "-an", "-f", "null", "-"])
        run([FFMPEG, *common, *video, *rate, "-pass", "2", "-passlogfile", log, *sound, out])
    print(out, f"{out.stat().st_size / 1e6:.1f} MB", flush=True)


def render(edit, out, name, web=True, keep_picture=False, av1=True):
    """The master <name>.mp4 at the edit's size and, with web, 1080p copies for the site: <name>-1080p.mp4 (H.264) and
    <name>-1080p.av1.mp4, without the grain of the look (it would take most of a small file's bits), WEB_BYTES at most."""
    out = Path(out)
    work = out / "work"
    work.mkdir(parents=True, exist_ok=True)
    fps = edit["fps"]
    clips = edit["clips"]
    total = clips[-1]["start"] + clips[-1]["len"]
    for a, b in zip(clips, clips[1:]):
        if abs(a["start"] + a["len"] - b["start"]) > .5 / fps:
            raise SystemExit(f"gap or overlap at {b['start']} s ({Path(b['src']).name})")
    files = []
    for i, clip in enumerate(clips):
        path, picture = clip_file(clip, edit, work)
        files.append(path)
        print(f"clip {i + 1}/{len(clips)} {Path(clip['src']).name} at {clip['start']:.2f} s", flush=True)
    look = edit.get("look")
    picture_file = work / f"{name}-picture.mkv"
    _picture(edit, files, picture, look, picture_file)
    print("picture assembled", flush=True)
    frames = ["-frames:v", round(total * fps)]
    inputs, graph, audio = _finish(edit, picture_file, work, name)
    sound = ["-map", "[a]", "-c:a", "aac", "-b:a", "320k", "-ar", "48000"] if audio else []
    master = out / f"{name}.mp4"
    run([FFMPEG, "-hide_banner", "-loglevel", "error", "-y", *inputs, "-filter_complex", ";".join(graph), "-map", "[v]", *sound, *frames,
         "-c:v", "libx264", "-preset", "slow", "-crf", edit.get("crf", 15), "-pix_fmt", "yuv420p", *BT709, "-movflags", "+faststart", master])
    print(master, f"{total:.2f} s, {master.stat().st_size / 1e6:.0f} MB", flush=True)
    if web:
        clean = ",".join(f for f in (look or "").split(",") if f and not f.startswith("noise")) or None
        web_picture = picture_file
        if clean != look:
            web_picture = work / f"{name}-picture-web.mkv"
            _picture(edit, files, picture, clean, web_picture)
        inputs, graph, audio = _finish(edit, web_picture, work, name, "scale=1920:1080:flags=lanczos,format=yuv420p")
        sound = ["-map", "[a]", "-c:a", "aac", "-b:a", "256k", "-ar", "48000"] if audio else []
        mezzanine = work / f"{name}-web.mkv"
        run([FFMPEG, "-hide_banner", "-loglevel", "error", "-y", *inputs, "-filter_complex", ";".join(graph), "-map", "[v]", *sound, *frames,
             "-c:v", "libx264", "-preset", "veryfast", "-crf", "10", "-pix_fmt", "yuv420p", *BT709, mezzanine])
        limit = edit.get("web_bytes", WEB_BYTES)
        _fit(mezzanine, out / f"{name}-1080p.mp4", "h264", total, fps, edit.get("web_crf", 20), limit, 160, work)
        if av1:
            _fit(mezzanine, out / f"{name}-1080p.av1.mp4", "av1", total, fps, edit.get("av1_crf", 30), limit, 160, work)
        mezzanine.unlink()
        if web_picture != picture_file:
            web_picture.unlink()
    if not keep_picture:
        picture_file.unlink()
    return master


def sheet(video, out, columns=6, rows=4, width=640):
    """Contact sheet of a film for review."""
    seconds = duration(video)
    step = seconds / (columns * rows)
    run([FFMPEG, "-hide_banner", "-loglevel", "error", "-y", "-i", video, "-vf",
         f"fps=1/{step:.4f},scale={width}:-1,tile={columns}x{rows}", "-frames:v", "1", "-q:v", "3", out])
