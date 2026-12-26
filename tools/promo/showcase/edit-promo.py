"""The promo edit: soundtrack (Music.java), picture (Promo.java: transitions, titles, particle logo; zh and en masters in one
pass) and the delivery encode: H.264 at 40 Mbit/s (two passes), AAC 320 kbit/s, BT.709 tags, plus a small 1080p copy.
Clips: <clip dir>/<shot>.mov from grade-promo.py.

python edit-promo.py <clip dir> <work dir> <final dir> [ffmpeg] [--skip-render]
  -> <work dir>/music.wav, master-zh.mov, master-en.mov; <final dir>/spectralgi-promo-{zh,en}.mp4;
     <work dir>/spectralgi-promo-{zh,en}-1080p-small.mp4
"""
import os
import subprocess
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent


def main():
    clips, work, final = (Path(a).resolve() for a in sys.argv[1:4])
    ffmpeg = sys.argv[4] if len(sys.argv) > 4 and not sys.argv[4].startswith("--") else "ffmpeg"
    skip = "--skip-render" in sys.argv
    work.mkdir(parents=True, exist_ok=True)
    final.mkdir(parents=True, exist_ok=True)
    music = work / "music.wav"
    subprocess.run(["java", "Music.java", str(music)], check=True, cwd=HERE)
    if not skip:
        subprocess.run(["java", "-Xmx16g", "Promo.java", str(clips), str(work), ffmpeg], check=True, cwd=HERE)
    null = "NUL" if os.name == "nt" else "/dev/null"
    for lang in ("zh", "en"):
        master, out = work / f"master-{lang}.mov", final / f"spectralgi-promo-{lang}.mp4"
        args = [ffmpeg, "-y", "-hide_banner", "-loglevel", "error", "-i", str(master), "-i", str(music),
                "-map", "0:v", "-map", "1:a", "-vf",
                "scale=out_color_matrix=bt709:out_range=tv,format=yuv420p,"
                "setparams=color_primaries=bt709:color_trc=bt709:colorspace=bt709:range=tv",
                "-c:v", "libx264", "-preset", "slow", "-b:v", "40M", "-maxrate", "50M", "-bufsize", "80M",
                "-profile:v", "high", "-tune", "film", "-passlogfile", str(work / f"x264-{lang}"),
                "-color_primaries", "bt709", "-color_trc", "bt709", "-colorspace", "bt709", "-color_range", "tv"]
        # two passes: one pass at -b:v 40M undershoots (dark title and logo frames cost little)
        subprocess.run(args + ["-pass", "1", "-an", "-f", "null", null], check=True)
        subprocess.run(args + ["-pass", "2", "-c:a", "aac", "-b:a", "320k", "-shortest", "-movflags", "+faststart",
                               str(out)], check=True)
        for f in work.glob(f"x264-{lang}*.log*"):
            f.unlink()
        small = work / f"spectralgi-promo-{lang}-1080p-small.mp4"
        subprocess.run([ffmpeg, "-y", "-hide_banner", "-loglevel", "error", "-i", str(out), "-vf",
                        "scale=1920:1080:flags=lanczos", "-c:v", "libx264", "-preset", "slow", "-crf", "21",
                        "-maxrate", "3M", "-bufsize", "6M", "-c:a", "aac", "-b:a", "192k", "-movflags", "+faststart",
                        str(small)], check=True)
        print(f"edit {out}")


if __name__ == "__main__":
    main()
