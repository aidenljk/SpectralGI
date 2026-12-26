"""Paired independent raw-film comparisons. Each A/B pair uses the same
seeds, the second pair uses fresh seeds and reverses the render order.
Reserve the machine for the experiment. Use --samples to compare fixed work.
"""
import argparse
import hashlib
import json
import math
import os
from pathlib import Path
import re
import shutil
import statistics
import subprocess
import struct
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[2]
TILE_MODES = {"unbiased": 0, "merged": 1, "pt-merged": 2, "bpt": 3, "vcm": 4, "pt": 5}
ARMS = {
    "builds": (None, None, None),
    "water-beam": ("SPECTRALGI_PTC_OFF", 16, 0),
    "secondary-beam": ("SPECTRALGI_PTC_OFF", 32, 0),
    "sun-prior": ("SPECTRALGI_DISC_PRIOR", 0, 1),
    "glints": ("SPECTRALGI_PTC_OFF", 64, 0),
    "packets": ("SPECTRALGI_PACKETS", 0, 1),
    "lamps": ("SPECTRALGI_LIGHT_PROBES", 0, 1),
    "equiangular": ("SPECTRALGI_EQUI", 0, 1),
    "adaptive-distance": ("SPECTRALGI_EQUI", 1, 2),
    "solar": ("SPECTRALGI_WATER_GUIDE", 1, 2),
    "partition": ("SPECTRALGI_WATER_GUIDE", 2, 3),
    "concentrate": ("SPECTRALGI_WATER_GUIDE", 3, 4),
    "displacement": ("SPECTRALGI_WATER_GUIDE", 4, 5),
    "fold": ("SPECTRALGI_WATER_GUIDE", 4, 6),
    "fold-mesh": ("SPECTRALGI_WATER_GUIDE", 4, 7),
    "fold-only": ("SPECTRALGI_WATER_GUIDE", 5, 7),
    "distant-mist": ("SPECTRALGI_WATER_GUIDE", 7, 8),
    "water-image": ("SPECTRALGI_WATER_GUIDE", 8, 9),
    "wavelengths": ("SPECTRALGI_WAVE_SPLIT", 1, 2),
    "split": ("SPECTRALGI_CAMERA_SPLIT", 0, 2),
    "primary": ("SPECTRALGI_CAMERA_SPLIT", 0, 1),
}


def sha256(file):
    h = hashlib.sha256()
    with file.open("rb") as src:
        for block in iter(lambda: src.read(1 << 20), b""):
            h.update(block)
    return h.hexdigest()


def inspect_gpu():
    if sys.platform == "win32":
        check = "Get-Process java,javaw,ffmpeg,blender -ErrorAction SilentlyContinue | Select-Object Name,Id"
        other = subprocess.check_output(["powershell", "-NoProfile", "-Command", check + "; exit 0"])
        if other.strip():
            raise SystemExit(f"Timing interrupted. Another renderer or JVM is active.\n{other.decode(errors='replace')}")
    if not shutil.which("nvidia-smi"):
        return None
    return subprocess.check_output([
        "nvidia-smi", "--query-gpu=name,driver_version,utilization.gpu,memory.used,clocks.gr,power.draw,temperature.gpu",
        "--format=csv,noheader"], text=True).strip()


def run(args, folder, arm, index, profiles):
    name, old, new = ARMS[args.test]
    jar = args.candidate if arm == "B" and args.candidate else args.jar
    env = dict(os.environ)
    env.setdefault("SPECTRALGI_NATIVE_CACHE", str(folder / "native-cache"))
    if args.mode == 7:
        env["SPECTRALGI_ADAPT_KFORCE"] = str(args.tile_samples or 1)
    if name:
        env[name] = str(old if arm == "A" else new)
    gpu = inspect_gpu()
    fog = [f"-DfogDensity={args.fog_density}", f"-DfogFalloff={args.fog_falloff}", f"-DfogG={args.fog_g}"]
    if args.fog_height is not None:
        fog.append(f"-DfogHeight={args.fog_height}")
    if profiles:
        fog.append(f"-DprofilePrefix={profiles / str(index)}-")
    lens = [f"-D{k}={v}" for k, v in zip(("focus", "fNumber", "sensor", "blades", "rotation", "squeeze"),
                                         args.lens or ())]
    cmd = ["java", "--enable-native-access=ALL-UNNAMED", "-cp", os.pathsep.join(map(str, (jar, folder))),
           f"-DimageIterations={args.image_iterations}", f"-DadaptiveMode={TILE_MODES[args.adaptive]}",
           *lens, f"-DfilterRadius={args.filter_radius}", f"-DwaterDispersion={args.water_dispersion == 'on'}",
           f"-Dgeometry={args.geometry}", f"-Dmode={args.mode}", f"-Dms={args.ms}", f"-Dspp={args.samples}", f"-Druns={args.runs}",
           f"-Dfirst={args.first + (index // 2) * args.runs}", f"-Dw={args.width}", f"-Dh={args.height}",
           *fog, "-Dmoments=true", "-Dpaired=true", "PacketBench", *map(str, args.scene)]
    log = folder / f"{index}-{arm}.log"
    # C stdio can flush a partial diagnostic in the middle of a Java row.
    # Never share the machine-readable stream with driver or training logs.
    diagnostic = log.with_suffix(".stderr.log")
    with log.open("wb") as sink, diagnostic.open("wb") as errors:
        result = subprocess.run(cmd, env=env, cwd=folder, stdout=sink, stderr=errors)
    if result.returncode:
        raise SystemExit(f"PacketBench failed. See {log} and {diagnostic}")
    rows, moments = [], None
    for line in log.read_text(encoding="utf8", errors="replace").splitlines():
        if not line.startswith(("MEASURE ", "MOMENTS ")):
            continue
        fields = re.findall(r"(\w+)=([+0-9.eE,-]+)", line)
        row = {k: float(v) if "," not in v else list(map(float, v.split(","))) for k, v in fields}
        if not all(math.isfinite(x) for v in row.values() for x in (v if isinstance(v, list) else [v])):
            raise ValueError(f"Non-finite statistic in {log}")
        if line.startswith("MOMENTS "):
            moments = row
            continue
        if moments is None or not {"varY", "peak", "se"} <= moments.keys():
            raise ValueError(f"Missing independent-film variance in {log}")
        if (not isinstance(moments.get("frames"), list) or len(moments["frames"]) != args.runs or
                row.get("runs") != args.runs or row.get("start") != args.first + (index // 2) * args.runs):
            raise ValueError(f"Missing or mismatched per-seed frame means in {log}")
        if not {"ms", "it", "Y", "relY", "relRGB", "relChroma", "regions"} <= row.keys() or len(row["regions"]) != 12:
            raise ValueError(f"Incomplete film statistics in {log}")
        rows.append({**row, **moments})
        moments = None
    if len(rows) != len(args.scene):
        raise ValueError(f"Missing measurements in {log}")
    variant = f"{name}={env[name]}" if name else jar.name
    print(f"Finished {index} {arm} {variant}", flush=True)
    return {"gpu": gpu, "arm": arm, "measurements": rows}


PIXEL = struct.Struct("<4d")


def read_stats(path, count):
    if path.stat().st_size != count * PIXEL.size:
        raise ValueError(f"Incomplete statistics file at {path}")
    with path.open("rb") as source:
        for block in iter(lambda: source.read(2048 * PIXEL.size), b""):
            yield from PIXEL.iter_unpack(block)


def shared_scale(data, profiles, count):
    # The two arms in a pair share their seeds. Scale them using the mean
    # of the *other* pair. Neither a firefly nor a missed caustic in the
    # pair under test can set the denominator of its own noise metric.
    for i in range(len(data["scenes"])):
        rows = [run["measurements"][i] for run in data["runs"]]
        floors = [.025 * (rows[k]["mean"] + rows[k+1]["mean"]) for k in (2, 0)]
        if not all(value > 0 for value in floors):
            raise ValueError("A positive frame mean is required for relative noise.")
        streams = [read_stats(profiles / f"{j}-{i}.bin", count) for j in range(4)]
        sums = [[0., 0., 0.] for _ in range(4)]
        for pixels in zip(*streams, strict=True):
            for k, j in ((0, 2), (2, 0)):
                scale = 1 / max(floors[k//2], .5 * (pixels[j][0] + pixels[j+1][0]))
                for arm in (k, k+1):
                    _, var_y, var_rgb, gap = pixels[arm]
                    sums[arm][0] += scale * scale * var_y
                    sums[arm][1] += scale * scale * var_rgb
                    sums[arm][2] += scale * gap
        for row, values in zip(rows, sums):
            if not all(math.isfinite(x) and x >= 0 for x in values):
                raise ValueError("Invalid paired noise statistics")
            row.update(zip(("sharedY", "sharedRGB", "sharedGap"), (x / count for x in values)))


def paired_energy(data):
    # Photons and light splats can affect many pixels at once. Compare whole
    # frames at matched seeds and only then estimate a standard error.
    if [run["arm"] for run in data["runs"]] != list("ABBA"):
        raise ValueError("Expected ABBA order")
    result = []
    for i in range(len(data["scenes"])):
        values = [run["measurements"][i] for run in data["runs"]]
        delta, starts = [], []
        for a, b in ((0, 1), (3, 2)):
            x, y = values[a], values[b]
            if (x["start"] != y["start"] or x["runs"] != y["runs"] or
                    len(x["frames"]) != x["runs"] or len(y["frames"]) != y["runs"]):
                raise ValueError("Unmatched film seeds")
            starts.append(x["start"])
            delta.extend(v - u for u, v in zip(x["frames"], y["frames"], strict=True))
        if starts[1] < starts[0] + values[0]["runs"]:
            raise ValueError("Repeated film seeds")
        result.append({"pairs": len(delta), "delta": statistics.fmean(delta),
                       "se": statistics.stdev(delta) / math.sqrt(len(delta))})
    return result


def change(a, b):
    return f"{100*(b/a-1):+.2f}%" if a > 0 else "n/a"


def report(path):
    data = json.loads(path.read_text(encoding="utf8"))
    for i, scene in enumerate(data["scenes"]):
        print(f"\n{scene}")
        if "paired" in data:
            p = data["paired"][i]
            print(f"  paired frame Y over {p['pairs']} seeds, B - A = {p['delta']:+.6g} (SE {p['se']:.6g})")
        for a, b in ((0, 1), (3, 2)):
            x, y = [data["runs"][k]["measurements"][i] for k in (a, b)]
            print(f"  pair {1 if a == 0 else 2}  A -> B")
            for key in ("ms", "it", "images", "Y", "top10Y", "p999Y", "relY", "relRGB", "relChroma", "varY", "se", "peak",
                        "sharedY", "sharedRGB", "sharedGap"):
                if key not in x or key not in y:
                    continue
                print(f"    {key:10} {x[key]:10.6g}  {y[key]:10.6g}  {change(x[key], y[key])}")
            regions = [(d/c-1)*100 for c, d in zip(x["regions"], y["regions"]) if c > .05*x["Y"]]
            if regions:
                print(f"    regional Y changes {min(regions):+.2f}% to {max(regions):+.2f}%")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("scene", type=Path, nargs="+")
    parser.add_argument("--jar", type=Path, default=ROOT / "build/libs/spectralgi-0.5.0.jar")
    parser.add_argument("--out", type=Path, required=True, help="a new scratch directory")
    parser.add_argument("--test", choices=ARMS)
    parser.add_argument("--candidate", type=Path, help="Compare a second jar with --jar, without changing sampler flags")
    parser.add_argument("--filter-radius", type=float, default=.5, help="0.5 for box, up to 3 for truncated Gaussian")
    parser.add_argument("--water-dispersion", choices=("on", "off"), default="on")
    parser.add_argument("--lens", nargs=6, metavar=("FOCUS", "STOP", "SENSOR", "BLADES", "ANGLE", "SQUEEZE"),
                        help="Distance in blocks, f-number, width in mm, blade count, degrees and squeeze")
    parser.add_argument("--mode", type=int, choices=range(8), default=0)
    budget = parser.add_mutually_exclusive_group()
    budget.add_argument("--ms", type=int, default=800)
    budget.add_argument("--samples", type=int, default=0)
    budget.add_argument("--image-iterations", type=int, default=0,
                        help="Mode 7. Count only contributions to the film. Timing includes all pilot work.")
    parser.add_argument("--adaptive", choices=TILE_MODES, default="unbiased",
                        help="Mode 7. Normal scheduler (unbiased or merged), or a single forced estimator.")
    parser.add_argument("--tile-samples", type=int, choices=range(1,9),
                        help="PT samples per image iteration in pt or pt-merged mode")
    parser.add_argument("--first", type=int, default=0)
    parser.add_argument("--runs", type=int, default=6)
    parser.add_argument("--width", type=int, default=320)
    parser.add_argument("--height", type=int, default=180)
    parser.add_argument("--geometry", type=int, default=-1, choices=(-1, 0, 1, 2),
                        help="Override captured water mesh for both arms (-1 keeps the scene)")
    parser.add_argument("--fog-density", type=float, default=0., help="Scattering per block below the fog base")
    parser.add_argument("--fog-height", type=float, help="Base Y in blocks, defaults to the captured eye")
    parser.add_argument("--fog-falloff", type=float, default=5., help="Exponential scale height above the base")
    parser.add_argument("--fog-g", type=float, default=.5, help="Phase function mean cosine")
    parser.add_argument("--shared-scale", action="store_true",
                        help="Normalize both arms by a common independent pixel mean (128 temporary bytes per pixel and scene)")
    args = parser.parse_args()
    if args.test is None:
        args.test = "builds" if args.candidate else "packets"
    if bool(args.candidate) != (args.test == "builds"):
        parser.error("A two-build comparison needs --candidate and cannot also change sampler flags.")
    if args.candidate:
        args.candidate = args.candidate.resolve(strict=True)
    if not .5 <= args.filter_radius <= 3:
        parser.error("Expected filter radius between 0.5 and 3.")
    if args.lens:
        try:
            focus, stop, mm, blades, rotation, squeeze = args.lens
            args.lens = [float(focus),float(stop),float(mm),int(blades),float(rotation),float(squeeze)]
        except ValueError:
            parser.error("Expecting numbers and an integer blade count.")
        focus, stop, mm, blades, rotation, squeeze = args.lens
        if not (.01 <= focus <= 1e6 and .1 <= stop <= 128 and 1 <= mm <= 300 and
                (blades == 0 or 3 <= blades <= 16) and -360 <= rotation <= 360 and .125 <= squeeze <= 8):
            parser.error("Invalid aperture. Omit --lens for a pinhole.")
    if not (4 <= args.width <= 16384 and 3 <= args.height <= 16384 and args.width * args.height < 1 << 27):
        parser.error("Invalid dimensions for a raw JVM film and its 4 by 3 regions.")
    if args.first + 2 * args.runs > 1 << 24:
        parser.error("The two independent pairs must fit in the 24-bit seed range.")
    if args.test in ("lamps", "equiangular", "adaptive-distance") and args.mode not in (0, 1, 7):
        parser.error("The local and distance samplers run in PT, branched PT and Adaptive camera tiles.")
    if not (0 <= args.fog_density <= 10 and .01 <= args.fog_falloff <= 1e6 and -.98 <= args.fog_g <= .98
            and (args.fog_height is None or abs(args.fog_height) <= 1e6)):
        parser.error("Fog parameters are outside the medium settings range.")
    if args.test in ("split", "primary") and args.mode > 1:
        parser.error("Primary-branch tests use PT or branched PT.")
    if args.ms < 1 or args.samples < 0 or args.runs < 2 or args.first < 0:
        parser.error("Use positive budgets and at least two seeds per arm.")
    if (not 0 <= args.image_iterations < (1 << 24) or
            (args.image_iterations or args.adaptive != "unbiased") and args.mode != 7):
        parser.error("Use mode 7 for adaptive controls and an image budget below 2^24.")
    if args.tile_samples and args.adaptive not in ("pt", "pt-merged"):
        parser.error("--tile-samples requires forced pt or pt-merged.")
    if args.test in ("water-beam", "secondary-beam") and args.adaptive not in ("merged", "pt-merged"):
        parser.error(f"Use mode 7 with --adaptive merged or pt-merged for {args.test}.")
    if args.test == "sun-prior" and (args.mode != 7 or args.adaptive == "pt"):
        parser.error("Use mode 7 with photon or bidirectional sampling for the sun proposal.")
    if args.test == "glints" and (args.mode != 7 or args.adaptive not in ("unbiased", "merged", "pt", "pt-merged")):
        parser.error("Use mode 7 with Adaptive or forced path-traced tiles for glints.")
    if args.mode < 2 and args.samples % 8:
        parser.error("Use a multiple of eight PT samples.")
    args.jar = args.jar.resolve(strict=True)
    args.scene = [path.resolve(strict=True) for path in args.scene]
    if len(set(args.scene)) != len(args.scene):
        parser.error("Supply each scene only once so its measurements have a unique key.")
    folder = args.out.resolve()
    folder.mkdir(parents=True, exist_ok=False)
    data = {"args": vars(args), "jar": sha256(args.jar), "scenes": {str(p): sha256(p) for p in args.scene},
            "env": {k: v for k, v in os.environ.items() if k in {x[0] for x in ARMS.values()}},
            "runs": []}
    if args.candidate:
        data["candidate"] = sha256(args.candidate)
    subprocess.run(["javac", "-proc:none", "-encoding", "UTF-8", "--release", "21", "-cp", str(args.jar),
                    "-d", str(folder), str(ROOT / "tests/PacketBench.java")], check=True)
    summary = folder / "summary.json"
    with tempfile.TemporaryDirectory(prefix="statistics-", dir=folder) as scratch:
        profiles = Path(scratch) if args.shared_scale else None
        for i, arm in enumerate("ABBA"):
            data["runs"].append(run(args, folder, arm, i, profiles))
            summary.write_text(json.dumps(data, default=str, indent=2), encoding="utf8")
        if profiles:
            shared_scale(data, profiles, args.width * args.height)
        data["paired"] = paired_energy(data)
        summary.write_text(json.dumps(data, default=str, indent=2), encoding="utf8")
    report(summary)


if __name__ == "__main__":
    main()
