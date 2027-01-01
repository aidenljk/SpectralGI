"""Compare the actual budgeted Adaptive estimator with signed, ungraded film.

Run on an idle GPU. Each pair has the same two seeds, then runs in reverse
order with two new seeds. Compare with an independent strict PATH estimate.
Separate setup, time to the first image iteration, variance and agreement
with that estimate. Requires NumPy. No denoiser or display transform.
"""
import argparse
import json
import os
from pathlib import Path
import subprocess

import numpy as np
from packets import ROOT, inspect_gpu, sha256

SEEDS = ((4093, 7), (42, 1009))
CONTROL = (6629, 9287, 10091, 14293)
LUMA = np.array([.2126, .7152, .0722])


def read(folder):
    """Check the iteration counts *in* the image, including interrupted batches."""
    settings = {}
    trials = {}
    for line in (folder / "run.log").read_text(encoding="utf-8", errors="replace").splitlines():
        cols = line.split()
        if line.startswith("benchmark "):
            _, mode, force, w, h, budget, limit, group = cols[:8]
            settings = dict(mode=mode, force=int(force), width=int(w), height=int(h),
                            budget_ms=int(budget), limit=int(limit), group=group)
        elif line.startswith("setup "):
            setup = float(cols[1])
        elif line.startswith("trial "):
            seed, n, steps, it = map(int, cols[1:5])
            wall, gpu, first, low, high = map(float, cols[5:10])
            if seed in trials or not settings or not 0 < steps <= n or not 0 < first <= wall or gpu <= 0:
                raise ValueError(f"{folder} invalid trial {cols}")
            file = folder / f"{seed}.rgba"
            film = np.fromfile(file, "<f4").reshape(settings["height"], settings["width"], 4)
            if low != high or low != steps or np.any(film[..., 3] != steps) or not np.isfinite(film).all():
                raise ValueError(f"{file} iteration count or samples invalid")
            # One image iteration may have multiple weighted camera samples per tile.
            # In the general case this is deliberately not labelled spp.
            trials[seed] = dict(wall_ms=wall, gpu_ms=gpu, setup_ms=setup, first_ms=first,
                                iterations=steps, issued=n, device_iteration=it, digest=sha256(file),
                                rgb=(film[::-1, :, :3] / film[::-1, :, 3:]).astype(np.float64))
    if not settings or not trials:
        raise ValueError(f"No complete runs in {folder}")
    return settings, trials


def stats(runs, ref):
    rgb = np.stack([r["rgb"] for r in runs])
    y = rgb @ LUMA
    yr = ref @ LUMA
    if yr.mean() <= 0:
        raise ValueError("Reference luminance must be positive")
    log = np.log1p(y.clip(0))
    controls = {k: float(np.mean([r[k] for r in runs]))
                for k in ("wall_ms", "gpu_ms", "setup_ms", "first_ms", "iterations")}
    return dict(**controls, Y=float(y.mean()), RGB=rgb.mean(axis=(0, 1, 2)).tolist(),
                delta_Y=float(y.mean()/yr.mean()-1),
                relative_MAE=float(np.mean(np.abs(y-yr)/(np.maximum(0, yr)+.05*yr.mean()))),
                mse_Y=float(np.mean((y-yr)**2)), mse_log_Y=float(np.mean((log-np.log1p(yr.clip(0)))**2)),
                var_Y=float(y.var(0, ddof=1).mean()),
                var_chroma=float((rgb-y[..., None]).var(0, ddof=1).mean()),
                var_log_Y=float(log.var(0, ddof=1).mean()),
                region_Y=[float(a.mean()) for a in y], peak_Y=[float(a.max()) for a in y])


def score(folders, reference):
    params, controls = read(reference)
    if params["mode"] != "MANUAL" or set(controls) != set(CONTROL):
        raise ValueError("Expected the four independent reference trials")
    ref = np.mean([r["rgb"] for r in controls.values()], 0)
    groups = {}
    meta = []
    budget = None
    if len(folders) != 4:
        raise ValueError("Expected A B B A")
    for slot, folder in enumerate(folders):
        job, trials = read(folder)
        if job["mode"] != "ADAPTIVE" or set(trials) != set(SEEDS[slot//2]):
            raise ValueError(f"{folder} incomplete or wrong seed group")
        if budget is None:
            budget = job["budget_ms"]
        if (job["budget_ms"] != budget or budget <= 0 or job["width"] != params["width"]
                or job["height"] != params["height"]):
            raise ValueError("Unequal geometry or budgets")
        bucket = groups.setdefault(job["group"], {})
        if set(bucket) & set(trials):
            raise ValueError(f"{folder} duplicate seed")
        bucket.update(trials)
        meta.append(dict(**job, run=folder.name))
    if len(groups) != 2 or meta[0]["group"] != meta[3]["group"] or meta[1]["group"] != meta[2]["group"]:
        raise ValueError("Expected A B B A")
    seeds = sum(SEEDS, ())
    result = dict(runs=meta, seeds=seeds, reference=params, reference_Y=float((ref @ LUMA).mean()),
                  reference_Y_sd=float(np.std([(r["rgb"] @ LUMA).mean() for r in controls.values()], ddof=1)))
    result["means"] = {k: stats([rows[s] for s in seeds], ref) for k, rows in groups.items()}
    result["trials"] = {k: {s: {key: val for key, val in r.items() if key != "rgb"}
                            for s, r in rows.items()} for k, rows in groups.items()}
    return result


def verify_options(folder, dispersion, runtime):
    """Validate the settings the process received, including environment overrides."""
    records = [line for line in (folder / "run.log").read_text(encoding="utf-8", errors="replace").splitlines()
               if line.startswith("water-dispersion ")]
    requested = runtime.get("SPECTRALGI_RECONNECT", "default")
    if records != [f"water-dispersion {str(dispersion).lower()} reconnect-override {requested}"]:
        raise ValueError(f"{folder} incorrect water settings {records}")


def options(group, disable_reconnection):
    """Scope a diagnostic override to its own process, leaving the PATH control untouched."""
    if group == disable_reconnection and group in ("A", "B"):
        return {"SPECTRALGI_RECONNECT": "0"}
    return {}


def run(args):
    root = args.out.resolve()
    root.mkdir(parents=True, exist_ok=False)
    scene = args.scene.resolve(strict=True)
    a = args.baseline.resolve(strict=True)
    b = args.candidate.resolve(strict=True)
    env = os.environ.copy()
    # Keep path/caching options. Do not silently mix in sampler overrides.
    overrides = {k: v for k, v in env.items() if k.startswith("SPECTRALGI_")
                 and k not in ("SPECTRALGI_NATIVE_CACHE", "SPECTRALGI_PYTHON", "SPECTRALGI_ENV")}
    if overrides:
        raise SystemExit(f"Run without overrides {sorted(overrides)}")
    gpu = inspect_gpu()
    source = ROOT / "tools/qa/PairBench.java"
    receipt = {"scene": sha256(scene), "baseline": sha256(a), "candidate": sha256(b),
               "driver": sha256(source), "gpu": gpu, "commands": []}
    subprocess.run(["javac", "-proc:none", "-encoding", "UTF-8", "--release", "21", "-cp", str(b),
                    "-d", str(root), str(source)], check=True)

    def batch(key, jar, seeds, code, *extra):
        folder = root / key
        folder.mkdir()
        cmd = ["java", "--enable-native-access=ALL-UNNAMED", "-cp", os.pathsep.join(map(str, (root, jar))),
               f"-Dseeds={','.join(map(str, seeds))}", f"-Dcode={code}", f"-Dw={args.width}",
               f"-Dh={args.height}", f"-Dcfg.waterDispersion={str(args.dispersion).lower()}",
               *extra, "dev.spectralgi.PairBench", str(scene)]
        runtime = options(code, args.disable_reconnection)
        receipt["commands"].append(dict(label=key, cmd=cmd, runtime=runtime, gpu=inspect_gpu()))
        (root/"receipt.json").write_text(json.dumps(receipt, indent=2)+"\n", encoding="utf-8")
        print("Rendering", key, seeds, flush=True)
        with (folder/"run.log").open("wb") as log:
            subprocess.run(cmd, cwd=folder, env={**env, **runtime}, stdout=log, stderr=subprocess.STDOUT, check=True)
        verify_options(folder, args.dispersion, runtime)
        return folder

    ref = batch("reference", b, CONTROL, 0, "-Dmode=MANUAL", f"-Dn={args.reference}", "-Dbatch=8")
    folders = [batch(f"{i}-{label}", a if label == "A" else b, SEEDS[i//2], label,
                     f"-Dms={args.ms}", f"-Dlegacy={str(label == 'A').lower()}",
                     f"-Dforce={args.a_force if label == 'A' else args.b_force}",
                     *[f"-Dcfg.adaptive{feature.title()}=false" for feature in ("water", "canopy")
                       if getattr(args, f"{label.lower()}_no_{feature}")])
               for i, label in enumerate("ABBA")]
    if sha256(a) != receipt["baseline"] or sha256(b) != receipt["candidate"] or sha256(scene) != receipt["scene"]:
        raise RuntimeError("Changed files during benchmark")
    result = score(folders, ref)
    (root/"result.json").write_text(json.dumps(result, indent=2, allow_nan=False)+"\n", encoding="utf-8")
    print(json.dumps(result["means"], indent=2, allow_nan=False))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("scene", type=Path)
    parser.add_argument("--baseline", type=Path, required=True, help="0.5.0 or a budget-aware jar")
    parser.add_argument("--candidate", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True)
    for side in ("a", "b"):
        parser.add_argument(f"--{side}-force", type=int, default=0, choices=(0, 2, 3, 4, 5),
                            help="Override the adaptive technique for this arm only (0 automatic, 5 camera paths)")
        for feature in ("water", "canopy"):
            parser.add_argument(f"--{side}-no-{feature}", action="store_true",
                                help=f"Disable automatic {feature} selection for {side.upper()} only")
    parser.add_argument("--width", type=int, default=480)
    parser.add_argument("--height", type=int, default=270)
    parser.add_argument("--ms", type=int, default=12000, help="Warm per-seed budget after setup, in ms")
    parser.add_argument("--reference", type=int, default=1024, help="PATH spp per control seed")
    parser.add_argument("--dispersion", action="store_true", help="Also disperse water")
    parser.add_argument("--disable-reconnection", choices=("A", "B"),
                        help="Disable water wavelength reconnection on just this arm. Use with --dispersion.")
    args = parser.parse_args()
    if args.disable_reconnection and not args.dispersion:
        parser.error("--disable-reconnection needs --dispersion for the test to have an effect")
    if min(args.width, args.height, args.ms, args.reference) <= 0 or args.width*args.height >= 2**27:
        parser.error("Invalid resolution, reference size or time budget")
    run(args)
