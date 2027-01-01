"""Compare pre-history live rendering at matched GPU times.

The independent observations here are windows for estimation purposes.
Adjacent windows can remain correlated. Runs reverse scene order, keep
each build's clock fixed and use different warm-ups for the second pair.
Results describe temporal noise, not spectral accuracy or a ground truth.
"""
import argparse
import csv
import json
import os
from pathlib import Path
import re
import subprocess
import time

import numpy as np

from packets import ROOT, inspect_gpu, sha256

RUNS = ("A1", "B1", "B2", "A2")


def options(value):
    key, sep, setting = value.partition("=")
    if not sep or not re.fullmatch("SPECTRALGI_[A-Z0-9_]+", key) or not re.fullmatch("-?[0-9]+", setting):
        raise argparse.ArgumentTypeError("Expected SPECTRALGI_NAME=integer")
    return key, setting


def read(folder, config, trial):
    expected = config["scenes"]
    if trial.endswith("2"):
        expected = expected[::-1]
    out = {}
    w, h = config["size"]
    base = folder / trial
    next_frame = 0
    with (base / "windows.csv").open(encoding="utf-8") as f:
        rows = list(csv.DictReader(f))
    if len(rows) != len(expected) * config["count"]:
        raise ValueError(f"Missing windows in {trial}")
    for i, scene in enumerate(expected):
        next_frame += config["warmup"][trial[-1]]
        for k in range(config["count"]):
            row = rows[i * config["count"] + k]
            file = f"{i:03d}-{k:03d}.f32"
            params = ("scene", "window", "w", "h", "flags", "depth", "targetMs", "first")
            if [int(row[p]) for p in params] != [
                i, k, w, h, config["flags"], config["depth"], config["ms"], next_frame
            ] or row["file"] != file:
                raise ValueError(f"Unexpected settings in {base / file}")
            frames = int(row["frames"])
            ms, last = float(row["gpuMs"]), float(row["lastMs"])
            if not (frames >= 2 and 0 < last < ms < float("inf")
                    and ms - last < config["ms"] + 1e-5 <= ms + 1e-5):
                raise ValueError(f"Bad time window in {base / file}")
            next_frame += frames
            out.setdefault(scene["name"], []).append((base / file, frames, ms))
    return out


def measure(windows, size):
    """Per-pixel Welford moments for Y, B-G and R-G. No radiance clamping."""
    w, h = size
    mean = np.zeros((3, h, w))
    m2 = np.zeros_like(mean)
    for i, (file, _, _) in enumerate(windows, start=1):
        if file.stat().st_size != w * h * 12:
            raise ValueError(f"Wrong file size {file}")
        r, g, b = np.fromfile(file, "<f4").reshape(h, w, 3).transpose(2, 0, 1).astype(float)
        if not np.isfinite(r + g + b).all():
            raise ValueError(f"Invalid radiance {file}")
        x = np.array([.2126 * r + .7152 * g + .0722 * b, b - g, r - g])
        delta = x - mean
        mean += delta / i
        m2 += delta * (x - mean)
    y, u, v = m2 / (len(windows) - 1)
    return mean[0], y, u + v


def summarize(folder):
    config = json.loads((folder / "inputs.json").read_text(encoding="utf-8"))
    data = {trial: read(folder, config, trial) for trial in RUNS}
    rows = []
    for scene in data["A1"]:
        moments = {k: measure(x[scene], config["size"]) for k, x in data.items()}
        common = np.maximum(0, sum(m[0] for m in moments.values()) / len(moments))
        # A shared 1% floor retains the darks while avoiding a divide by zero.
        weight = 1 / np.square(common + max(1e-9, .01 * common.mean()))
        for trial in RUNS:
            mean, y, c = moments[trial]
            counts, times = np.array([t[1:] for t in data[trial][scene]]).T
            rows.append(dict(
                scene=scene, run=trial, frames=int(counts.sum()), gpu_ms=float(times.sum()),
                max_overshoot_ms=float(times.max() - config["ms"]),
                ms_per_frame=float(times.sum() / counts.sum()), mean_y=float(mean.mean()),
                var_y=float(y.mean()), var_c=float(c.mean()),
                relative_var_y=float((y * weight).mean()), relative_var_c=float((c * weight).mean()),
                p999_sd_y=float(np.sqrt(np.quantile(y, .999))),
            ))
    with (folder / "summary.csv").open("x", newline="", encoding="utf-8") as f:
        writer = csv.DictWriter(f, fieldnames=list(rows[0]))
        writer.writeheader()
        writer.writerows(rows)
    return rows


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--baseline", type=Path, required=True)
    p.add_argument("--candidate", type=Path, required=True)
    p.add_argument("--out", type=Path, required=True)
    p.add_argument("--size", default="480x270")
    p.add_argument("--windows", type=int, default=12)
    p.add_argument("--ms", type=int, default=1000)
    p.add_argument("--flags", type=int, default=1807)
    p.add_argument("--depth", type=int, default=5)
    p.add_argument("--a-env", type=options, action="append", default=[])
    p.add_argument("--b-env", type=options, action="append", default=[])
    p.add_argument("scenes", type=Path, nargs="+")
    args = p.parse_args()
    scenes = [s.resolve(strict=True) for s in args.scenes]
    if len({s.stem for s in scenes}) != len(scenes) or any(s.suffix != ".sgscene" for s in scenes):
        p.error("Use distinct scene names and .sgscene files")
    try:
        w, h = map(int, args.size.lower().split("x"))
    except ValueError:
        p.error("Expected width x height")
    if min(w, h) < 8 or w*h > (1 << 24) or args.windows < 2 or min(args.ms, args.depth) < 1:
        p.error("Invalid dimensions, depth or time budget")
    env = {"A": dict(args.a_env), "B": dict(args.b_env)}
    jars = {"A": args.baseline.resolve(strict=True), "B": args.candidate.resolve(strict=True)}
    out = args.out.resolve()
    config = dict(
        gpu=inspect_gpu(), size=[w, h], ms=args.ms, count=args.windows,
        flags=args.flags, depth=args.depth, warmup={"1": 48, "2": 173},
        builds={k: dict(name=v.name, sha256=sha256(v), env=env[k]) for k, v in jars.items()},
        scenes=[dict(name=s.stem, sha256=sha256(s)) for s in scenes],
    )
    out.mkdir(parents=True, exist_ok=False)
    (out / "inputs.json").write_text(json.dumps(config, indent=2) + "\n", encoding="utf-8")
    classes = out / "classes"
    classes.mkdir()
    subprocess.run(["javac", "--release", "21", "-proc:none", "-encoding", "UTF-8",
                    "-cp", jars["B"], "-d", classes, ROOT / "tests" / "LiveWindows.java"], check=True)
    for arm in RUNS:
        key, rep = arm
        location = out / arm
        location.mkdir()
        before = dict(gpu=inspect_gpu(), utc=time.time())
        print("Measuring", arm, flush=True)
        run_env = dict(os.environ)
        run_env.update(env[key])
        run_env["SPECTRALGI_READ_SAMPLE"] = "1"
        warm = config["warmup"][rep]
        command = [
            "java", "--enable-native-access=ALL-UNNAMED",
            "-cp", str(classes) + os.pathsep + str(jars[key]),
            f"-Dwidth={w}", f"-Dheight={h}", f"-Dms={args.ms}", f"-Dwindows={args.windows}",
            f"-Dflags={args.flags}", f"-Dbounces={args.depth}", f"-Dskip={warm}",
            "LiveWindows", *(scenes if rep == "1" else scenes[::-1]),
        ]
        with (location / "driver.log").open("xb") as stream:
            job = subprocess.run(command, cwd=location, env=run_env, stdout=stream, stderr=subprocess.STDOUT)
        (location / "run.json").write_text(json.dumps(dict(
            start=before, end=time.time(), exit=job.returncode,
        ), indent=2) + "\n", encoding="utf-8")
        job.check_returncode()
    for key, jar in jars.items():
        if sha256(jar) != config["builds"][key]["sha256"]:
            raise ValueError(f"Jar changed during replay {jar}")
    for file, entry in zip(scenes, config["scenes"]):
        if sha256(file) != entry["sha256"]:
            raise ValueError(f"Capture changed during replay {file}")
    for row in summarize(out):
        print("{scene} {run}  {ms_per_frame:.2f} ms/frame  Y={mean_y:.6g}  vY={var_y:.6g}  vC={var_c:.6g}"
              .format(**row))


if __name__ == "__main__":
    main()
