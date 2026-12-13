"""Media of the web site from the films and renders: python site.py <promo data> <takes> <site>/public
  <promo data>: the folder with microfilm/, measured/, tech/ (the outputs of microfilm.py, promo.py, tech.py) and
                stills/spectralgi/renders/<name>/final.png (the offline stills) and stills/tiles-cavern.txt
  <takes>:      the real-time takes (01-dawn for the loop behind the page's first screen)
Writes films/*.mp4 (H.264 and AV1 copies, 1080p) with posters, films/hero-loop.mp4, img/hero.webp, img/og.jpg,
img/r/<name>.webp and <name>-s.webp with img/r/index.json (the gallery: only stills that were rendered) and
img/tiles.json (the Adaptive card: the tile decisions of the cavern render). What is missing is reported and skipped.
"""
import json
import shutil
import sys
from pathlib import Path

from PIL import Image

import cut

FILMS = {   # site name: (folder, master name, second of the poster frame)
    "Where-the-Light-Reaches": ("microfilm", "SpectralGI-Where-the-Light-Reaches", 9.5),
    "Measured-Light": ("measured", "SpectralGI-Measured-Light", 12.5),
    "How-Light-Travels-zh": ("tech", "SpectralGI-How-Light-Travels-zh", 4.75),
    "How-Light-Travels-en": ("tech", "SpectralGI-How-Light-Travels-en", 4.75),
}
STILLS = ["kelp", "cavern", "portalroom", "dawn", "cherry", "village", "gate", "nether", "forest", "home"]
# on the site before (img/*.jpg): the stills of the repository's README, 1280 x 720, 30 minutes each
OLDER = ["aquarium-cat", "lantern-cellar", "underwater-reef", "coast-113400", "forest-lake", "cherry-grove"]


def webp(src, dst, size=None, quality=82):
    image = Image.open(src).convert("RGB")
    if size and image.size != size:
        image = image.resize(size, Image.Resampling.LANCZOS)
    dst.parent.mkdir(parents=True, exist_ok=True)
    image.save(dst, "WEBP", quality=quality, method=6)


def frame(video, second, dst):
    cut.run([cut.FFMPEG, "-hide_banner", "-loglevel", "error", "-y", "-ss", f"{second:.3f}", "-i", video, "-frames:v", "1", dst])


def films(data, public):
    for name, (folder, master, poster) in FILMS.items():
        for suffix in (".mp4", ".av1.mp4"):
            src = data / folder / f"{master}-1080p{suffix}"
            if src.exists():
                shutil.copy2(src, public / "films" / f"{name}{suffix}")
            else:
                print("missing:", src)
        src = data / folder / f"{master}.mp4"
        if src.exists():
            still = public / "films" / f"{name}.png"
            frame(src, poster, still)
            webp(still, public / "films" / f"{name}.webp", (1920, 1080), 80)
            still.unlink()


def hero(takes, public):
    """The sunrise as a loop that starts on the poster frame: its last 2 s, a dissolve, then the take from its start."""
    take = takes / "01-dawn" / "01-dawn.mkv"
    if not take.exists():
        print("missing:", take)
        return
    yuv = "scale=1920:1080:flags=lanczos:out_color_matrix=bt709:out_range=tv,format=yuv420p,setsar=1"
    graph = (f"[0:v]trim=start=9:end=11,setpts=PTS-STARTPTS,{yuv}[a];[0:v]trim=start=0:end=9,setpts=PTS-STARTPTS,{yuv}[b];"
             "[a][b]xfade=transition=fade:duration=1.2:offset=0.8,format=yuv420p[v]")
    cut.run([cut.FFMPEG, "-hide_banner", "-loglevel", "error", "-y", "-i", take, "-filter_complex", graph, "-map", "[v]", "-an",
             "-c:v", "libx264", "-preset", "slow", "-crf", "24", "-pix_fmt", "yuv420p", "-profile:v", "high", "-level", "4.0", "-g", "48", *cut.BT709,
             "-movflags", "+faststart", public / "films" / "hero-loop.mp4"])
    still = public / "img" / "hero.png"
    frame(take, 9.0, still)
    webp(still, public / "img" / "hero.webp", (1920, 1080), 80)
    # the card that links to the site show: the same frame with the name on it
    image = Image.open(still).convert("RGB").resize((1400, 788), Image.Resampling.LANCZOS).crop((0, 96, 1200, 726)).convert("RGBA")
    shade = Image.new("L", (1, 630))
    shade.putdata([round(150 * max(0, (y - 250) / 380) ** 1.4) for y in range(630)])
    image.alpha_composite(Image.merge("RGBA", [Image.new("L", (1200, 630), 6), Image.new("L", (1200, 630), 8), Image.new("L", (1200, 630), 11), shade.resize((1200, 630))]))
    image.alpha_composite(cut.layer((1200, 630), [
        dict(text="SpectralGI", size=.098, weight=760, width=125, tracking=-.012, x=.058, y=.82, anchor="l", color=(245, 243, 238)),
        dict(text="Path tracing for Minecraft", size=.045, weight=400, width=110, tracking=.02, x=.06, y=.9, anchor="l", color=(214, 212, 206)),
    ]))
    image.convert("RGB").save(public / "img" / "og.jpg", quality=88)
    still.unlink()
    print(public / "films" / "hero-loop.mp4", f"{(public / 'films' / 'hero-loop.mp4').stat().st_size / 1e6:.1f} MB")


def gallery(data, public):
    """The offline stills that exist, with img/r/index.json: [id, {w, h, minutes}] from each render's manifest. An image
    of a still that is not rendered (any more) is removed: the gallery shows offline renders and nothing else."""
    folder = public / "img" / "r"
    folder.mkdir(parents=True, exist_ok=True)
    listed = []
    for name in STILLS:
        render = data / "stills" / "spectralgi" / "renders" / name
        if not (render / "final.png").exists() or not (render / "render.txt").exists():
            print("missing:", render / "final.png")
            for stale in (folder / f"{name}.webp", folder / f"{name}-s.webp"):
                stale.unlink(missing_ok=True)
            continue
        manifest = dict(line.split("=", 1) for line in (render / "render.txt").read_text(encoding="utf-8", errors="replace").splitlines() if "=" in line)
        w, h = (int(v) for v in manifest["resolution"].split("x"))
        webp(render / "final.png", folder / f"{name}.webp", None, 84)
        webp(render / "final.png", folder / f"{name}-s.webp", (480, 270), 78)
        listed.append([name, {"w": w, "h": h, "minutes": round(float(manifest["seconds"]) / 60)}])
    for name in OLDER:
        src = public / "img" / f"{name}.jpg"
        if src.exists():
            webp(src, folder / f"{name}.webp", None, 88)
            webp(src, folder / f"{name}-s.webp", (480, 270), 78)
            listed.append([name, {"w": 1280, "h": 720, "minutes": 30}])
    (folder / "index.json").write_text(json.dumps(listed), encoding="utf-8")
    tiles = data / "stills" / "tiles-cavern.txt"
    if tiles.exists() and any(name == "cavern" for name, _ in listed):
        lines = tiles.read_text().splitlines()
        x, y = (int(v) for v in lines[0].split()[1:3])
        rows = ["".join("B" if v == "B" else str(min(9, int(v))) for v in line.split()) for line in lines[1:1 + y]]
        (public / "img" / "tiles.json").write_text(json.dumps({"x": x, "y": y, "rows": rows}), encoding="utf-8")
    else:
        (public / "img" / "tiles.json").unlink(missing_ok=True)
        print("missing:", tiles)


if __name__ == "__main__":
    data, takes, public = (Path(a) for a in sys.argv[1:4])
    (public / "films").mkdir(parents=True, exist_ok=True)
    films(data, public)
    hero(takes, public)
    gallery(data, public)
