"""Local grade of the showcase EXR frames (RrDenoise -Dexr, fetched by vast/fetch-exr.py) into one mezzanine clip per
shot for edit-promo.py: Grade.java (CPU) -> rgb48le -> ffmpeg ProRes 422 HQ (10-bit 4:2:2), 24 fps.

python grade-promo.py clips <exr root> <clip dir> [ffmpeg] [shot ...]   -> <clip dir>/<shot>.mov (all shots by default)
python grade-promo.py still <exr root> <png> <shot> <frame> [grade]     -> one graded frame (grade check)

The grade of each shot is GRADES below (Grade.java -Dgrade syntax); "" is the renderer's own look. Frames in REPAIR are
replaced in the clip (not in the EXR) by the mean of their graded neighbours.
"""
import subprocess
import sys
from array import array
from pathlib import Path

HERE = Path(__file__).resolve().parent
EXPECTED = {"cathedral-nave": 193, "sakura-stream": 241, "harbor-glide": 193, "harbor-village": 193, "grotto-push": 241}
GRADES = {
    # the haze reads flat at the render's exposure: a little contrast, warmth and an edge falloff
    "cathedral-nave": "exposure=-0.2,contrast=1.15,sat=1.08,vignette=0.3,wb=1.03:1:0.97",
    # under water reads strongly cyan, above it a little dark: slightly brighter, less green and saturation
    "sakura-stream": "exposure=0.15,contrast=1.1,sat=0.95,vignette=0.3,wb=1.03:0.97:0.99",
    # moonlit harbour: the sky reads grey-flat, so cooler, darker and more contrast; the lamps carry the warmth
    "harbor-glide": "exposure=-0.3,contrast=1.2,sat=1.1,vignette=0.35,wb=0.97:1:1.03",
    # dusk village: already well exposed; a touch of contrast and a cooler sky against the warm windows and lanterns
    "harbor-village": "exposure=-0.1,contrast=1.12,sat=1.08,vignette=0.3,wb=0.98:1:1.02",
    # the snow clips near white at exposure 2.5: down 1.3 stops so the froglights and the lit pockets read
    "grotto-push": "exposure=-1.3,contrast=1.15,sat=1.1,vignette=0.4,wb=0.97:1:1.03",
}
# sakura 154 is the first frame of Indonesia's final RR pass (154..240, no history yet): up to 20% brighter in places
# than 153 and 155, a one-frame flash at the California/Indonesia seam
REPAIR = {"sakura-stream": [154]}


def java(grade, *args, png=None):
    cmd = ["java", "-Xmx8g", f"-Dgrade={grade}"]
    if png:
        cmd.append(f"-Dpng={png}")
    return cmd + [str(HERE / "Grade.java"), *map(str, args)]


def clip(root, out_dir, ffmpeg, shot):
    src = root / shot
    n = len(list(src.glob("frame-*.exr")))
    if n < EXPECTED[shot]:
        print(f"{shot}: {n}/{EXPECTED[shot]} frames, skipped")
        return False
    out = out_dir / f"{shot}.mov"
    tmp = out.with_suffix(".part.mov")
    w, h = 2560, 1440
    grader = subprocess.Popen(java(GRADES[shot], src, 0, EXPECTED[shot]), stdout=subprocess.PIPE)
    repair = REPAIR.get(shot, [])
    enc = subprocess.Popen([ffmpeg, "-y", "-hide_banner", "-loglevel", "error", "-f", "rawvideo", "-pix_fmt", "rgb48le",
                            "-s", f"{w}x{h}", "-r", "24", "-i", "-", "-vf", "scale=out_color_matrix=bt709:out_range=tv,"
                            "setparams=color_primaries=bt709:color_trc=bt709:colorspace=bt709:range=tv",
                            "-c:v", "prores_ks", "-profile:v", "3", "-pix_fmt", "yuv422p10le", "-vendor", "apl0", str(tmp)],
                           stdin=grader.stdout if not repair else subprocess.PIPE)
    if repair:
        relay(grader.stdout, enc.stdin, w * h * 6, set(repair))
        enc.stdin.close()
    grader.stdout.close()
    if grader.wait() != 0 or enc.wait() != 0:
        raise SystemExit(f"{shot}: grade or encode failed")
    tmp.replace(out)
    print(f"{shot}: {out} ({EXPECTED[shot]} frames, grade '{GRADES[shot]}')")
    return True


def relay(src, dst, size, repair):
    """Copies rgb48le frames, replacing each frame in repair by the mean of the frames before and after it."""
    prev, held = None, False
    for i in range(1 << 30):
        cur = src.read(size)
        if len(cur) < size:
            break
        if i in repair:
            held = True
            continue
        if held:
            a, b = array("H", prev), array("H", cur)
            dst.write(array("H", [(x + y) >> 1 for x, y in zip(a, b)]).tobytes())
            held = False
        dst.write(cur)
        prev = cur


def main():
    mode = sys.argv[1]
    if mode == "still":
        root, png, shot, frame = Path(sys.argv[2]), sys.argv[3], sys.argv[4], int(sys.argv[5])
        grade = sys.argv[6] if len(sys.argv) > 6 else GRADES[shot]
        subprocess.run(java(grade, root / shot, frame, png=png), check=True)
        return
    root, out_dir = Path(sys.argv[2]), Path(sys.argv[3])
    ffmpeg = sys.argv[4] if len(sys.argv) > 4 else "ffmpeg"
    shots = sys.argv[5:] or list(EXPECTED)
    out_dir.mkdir(parents=True, exist_ok=True)
    done = [s for s in shots if clip(root, out_dir, ffmpeg, s)]
    print(f"graded {len(done)}/{len(shots)} shots")


if __name__ == "__main__":
    main()
