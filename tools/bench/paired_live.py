"""Replay matched scenes against two builds in A B B A order.

Needs a JDK 21+, NumPy, Pillow, a DLSS-capable GPU and an idle machine.
One process per arm. The clock changes at 60 Hz unless the case is static.
Retain per-call timers and the last display buffer outside the timed loop.
"""

import argparse
import csv
import json
import math
import os
import re
from pathlib import Path
import statistics
import subprocess
import time

import numpy as np
from PIL import Image

from packets import ROOT, inspect_gpu, sha256


FIELDS = (
    "row scene case repeat w h flags depth grid p50 p90 p99 wall50 wall90 prepare maxWall exposure".split()
)
ARMS = ("A1", "B1", "B2", "A2")


def stats(path):
    table = {}
    with path.open(encoding="utf-8", errors="replace") as stream:
        lines = (line for line in stream if line.startswith("SCAN,"))
        for i, row in enumerate(csv.DictReader(lines, fieldnames=FIELDS)):
            if set(row) != set(FIELDS) or None in row.values():
                raise ValueError(f"Incomplete statistics in {path}")
            key = row["scene"], row["case"]
            if key in table or row["repeat"] != "0":
                raise ValueError(f"Duplicate measurement {key} in {path}")
            row.update((k, float(row[k])) for k in FIELDS[4:])
            if not all(math.isfinite(row[k]) and row[k] >= 0 for k in FIELDS[4:]):
                raise ValueError(f"Invalid timer or exposure for {key}")
            if not 0 < row["p50"] <= row["p90"] <= row["p99"] or not 0 < row["wall50"] <= row["wall90"]:
                raise ValueError(f"Invalid quantiles for {key}")
            row["index"] = f"{i:03d}"
            table[key] = row
    return table


def check_calls(path, n, row):
    with path.open(encoding="ascii") as stream:
        lines = list(csv.DictReader(stream))
    if len(lines) != n or any(
        int(d["call"]) != i or d["warmup"] != str(i < n // 3).lower() for i, d in enumerate(lines)
    ):
        raise ValueError(f"Unexpected draw order or warmup in {path}")
    for field, labels in (("reported_gpu_ms", (50, 90, 99)), ("wall_ms", (50, 90))):
        times = sorted(float(d[field]) for d in lines[n // 3 :])
        if not all(math.isfinite(t) and t > 0 for t in times):
            raise ValueError(f"Invalid time in {path}")
        for q in labels:
            key = ("p" if field.startswith("reported") else "wall") + str(q)
            if abs(row[key] - times[len(times) * q // 100]) > 5.1e-5:
                raise ValueError(f"Stored samples disagree with {key} in {path}")


def image_delta(left, right, size):
    with Image.open(left) as a, Image.open(right) as b:
        if a.size != size or b.size != size or a.mode != "RGB" or b.mode != "RGB":
            raise ValueError(f"Unexpected display output in {left} or {right}")
        u, v = np.asarray(a), np.asarray(b)
        if not u.any() or not v.any():
            raise ValueError(f"Black output in {left} or {right}")
        delta = np.abs(u.astype(np.int16) - v)
        return float(delta.mean()), float(np.percentile(delta, 99.9)), int(delta.max())


def panel_allocations(path, names):
    """Frames can include several builds. Retain the terminal byte counts per PBR upload."""
    entries = []
    current = pending = terminal = None

    def close_scene():
        if terminal is None or pending is not None:
            raise ValueError(f"Missing geometry report in {path}")
        entries.append({**current, **terminal})

    def values(line, fields):
        found = {k: int(v) for k, v in re.findall(r"\b(\w+)=(\d+)\b", line)}
        if not set(fields) <= found.keys():
            raise ValueError(f"Incomplete geometry report in {path}")
        return {k: found[k] for k in fields}

    with path.open(encoding="utf-8", errors="replace") as stream:
        for line in stream:
            if "[SpectralGI] Materials " in line:
                if current is not None:
                    close_scene()
                m = re.search(r"Materials (\d+)x(\d+) \+(\d+) rows, spec (\d+) normal (\d+) dense (\d+) bytes", line)
                if m is None:
                    raise ValueError(f"Invalid material record in {path}")
                w, h, extra, spec, normal, dense = map(int, m.groups())
                if dense != w*(h+extra)*8:
                    raise ValueError(f"Inconsistent material dimensions in {path}")
                current = dict(atlas_w=w, atlas_h=h, extra=extra, maps=spec+normal, dense=dense, builds=0)
                terminal = None
            elif "[SpectralGI] Panels " in line:
                if current is None or pending is not None:
                    raise ValueError(f"Unexpected panel record in {path}")
                pending = values(line, ("instances", "faces", "models", "descriptors", "ias", "opacity"))
            elif "[SpectralGI] Geometry sections=" in line:
                if pending is None:
                    raise ValueError(f"Unpaired geometry in {path}")
                terminal = {**pending, **values(line, ("sections", "quads", "gas"))}
                terminal["geometry_bytes"] = sum(terminal[k] for k in ("descriptors", "ias", "opacity", "quads", "gas"))
                current["builds"] += 1
                pending = None
    if current is not None:
        close_scene()
    if len(entries) != len(names):
        raise ValueError(f"Expected one material upload per scene in {path}")
    return dict(zip(names, entries))


def panel_report(folder, data):
    if data["builds"]["A"]["sha256"] != data["builds"]["B"]["sha256"]:
        raise ValueError("Use the same build when comparing instancing")
    records = []
    scenes = [x["name"] for x in data["scenes"]]
    for arm in ARMS:
        path = folder / arm / "allocations.log"
        alloc = panel_allocations(path, scenes[::-1] if arm.endswith("2") else scenes)
        for scene in scenes:
            row = alloc[scene]
            if arm.startswith("A") and (row["instances"] or row["faces"] or row["models"]):
                raise ValueError("Instancing changed the unshared control")
            records.append(dict(arm=arm, scene=scene, **row))
    for scene in scenes:
        same = [r for r in records if r["scene"] == scene]
        if len({(r["maps"], r["dense"], r["sections"]) for r in same}) != 1:
            raise ValueError(f"Scene contents differ across arms for {scene}")
        if any(same[1][k] != same[2][k] for k in ("instances", "faces", "models")):
            raise ValueError(f"Panel counts differ on the repeat of {scene}")
    with (folder / "memory.csv").open("x", newline="", encoding="utf-8") as handle:
        writer = csv.DictWriter(handle, fieldnames=list(records[0]))
        writer.writeheader()
        writer.writerows(records)
    return records


def report(folder):
    data = json.loads((folder / "inputs.json").read_text(encoding="utf-8"))
    expected = [(scene["name"], case) for scene in data["scenes"] for case in data["cases"]]
    rows = {}
    for arm in ARMS:
        order = data["scenes"][::-1] if arm.endswith("2") else data["scenes"]
        table = stats(folder / arm / "driver.log")
        if list(table) != [(x["name"], c) for x in order for c in data["cases"]]:
            raise ValueError(f"Missing or mismatched cases for {arm}")
        for row in table.values():
            check_calls(folder / arm / (row["index"] + ".csv"), data["frames"], row)
        rows[arm] = table

    result = []
    for key in expected:
        timing = {tag: rows[tag][key] for tag in ARMS}
        settings = {tuple(row[k] for k in ("w", "h", "flags", "depth", "grid")) for row in timing.values()}
        if len(settings) != 1:
            raise ValueError(f"Unmatched settings for {key}")
        w, h, flags, depth, grid = next(iter(settings))
        r = dict(
            scene=key[0],
            case=key[1],
            width=int(w),
            height=int(h),
            flags=int(flags),
            bounces=int(depth),
            grid=int(grid),
        )
        for arm, t in timing.items():
            r[arm + "_proof"] = arm + "/" + t["index"] + ".png"
            for field in FIELDS[9:]:
                r[arm + "_" + field] = t[field]
        for field in ("p50", "p90", "p99", "wall50", "wall90"):
            for letter in "AB":
                r[letter + "_" + field] = statistics.median(r[letter + str(i) + "_" + field] for i in (1, 2))
            r[field + "_change_percent"] = 100 * (r["B_" + field] / r["A_" + field] - 1)
        for pair in ("1", "2"):
            a, b = "A" + pair, "B" + pair
            r["pair" + pair + "_percent"] = 100 * (timing[b]["p50"] / timing[a]["p50"] - 1)
            diff = image_delta(folder / r[a + "_proof"], folder / r[b + "_proof"], tuple(data["output_size"]))
            for field, value in zip(("mean", "p999", "max"), diff):
                r["pair" + pair + "_abs_" + field] = value
        # Between-build changes can be Monte Carlo or reconstruction noise.
        # Record the same-build difference with the same pixels and metric.
        for arm in "AB":
            proof1, proof2 = (folder / r[arm + i + "_proof"] for i in "12")
            diff = image_delta(proof1, proof2, tuple(data["output_size"]))
            for field, value in zip(("mean", "p999", "max"), diff):
                r[arm + "_repeat_abs_" + field] = value
        result.append(r)
        print(
            *key,
            "GPU p50 %.3f -> %.3f ms (%+.2f%%), pairs %+.1f%% %+.1f%%, display MAE %.3f %.3f"
            % (
                r["A_p50"],
                r["B_p50"],
                r["p50_change_percent"],
                r["pair1_percent"],
                r["pair2_percent"],
                r["pair1_abs_mean"],
                r["pair2_abs_mean"],
            ),
        )
    if data.get("compare_panels"):
        panel_report(folder, data)
    with (folder / "summary.csv").open("x", newline="", encoding="utf-8") as handle:
        writer = csv.DictWriter(handle, fieldnames=list(result[0]))
        writer.writeheader()
        writer.writerows(result)
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--baseline", type=Path, required=True)
    parser.add_argument("--candidate", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True, help="A new results directory")
    parser.add_argument("--compare-panels", action="store_true",
                        help="With identical jars, disable panel instances for A and record memory for both")
    parser.add_argument("--size", default="1920x1080")
    parser.add_argument("--frames", type=int, default=240)
    parser.add_argument("--cases", default="full", help="Comma-separated, for example full,glide,static")
    parser.add_argument("scenes", type=Path, nargs="+")
    args = parser.parse_args()
    try:
        width, height = map(int, args.size.lower().split("x"))
    except ValueError:
        parser.error("Expected width x height")
    if args.frames < 12 or min(width, height) < 4:
        parser.error("Expected 12 or more frames and a positive viewport")
    cases = args.cases.split(",")
    if len(set(cases)) != len(cases) or not all(cases):
        parser.error("Use unique, nonempty cases")
    scenes = [p.resolve(strict=True) for p in args.scenes]
    if len(set(s.stem for s in scenes)) != len(scenes) or any(
        s.suffix != ".sgscene" or any(c in s.stem for c in ",\r\n") for s in scenes
    ):
        parser.error("Supply .sgscene files with distinct names and no commas")
    jars = {"A": args.baseline.resolve(strict=True), "B": args.candidate.resolve(strict=True)}
    if args.compare_panels and sha256(jars["A"]) != sha256(jars["B"]):
        parser.error("--compare-panels expects the same build for both arms")
    gpu = inspect_gpu()
    folder = args.out.resolve()
    folder.mkdir(parents=True, exist_ok=False)
    inputs = dict(
        gpu=gpu,
        compare_panels=args.compare_panels,
        frames=args.frames,
        cases=cases,
        output_size=[width, height],
        builds={a: dict(name=p.name, sha256=sha256(p)) for a, p in jars.items()},
        scenes=[dict(name=s.stem, sha256=sha256(s)) for s in scenes],
    )
    (folder / "inputs.json").write_text(json.dumps(inputs, indent=2) + "\n", encoding="utf-8")
    classes = folder / "classes"
    classes.mkdir()
    subprocess.run(
        [
            "javac",
            "--release",
            "21",
            "-proc:none",
            "-encoding",
            "UTF-8",
            "-cp",
            jars["B"],
            "-d",
            classes,
            ROOT / "tools" / "qa" / "StageScan.java",
        ],
        check=True,
    )
    for arm in ARMS:
        order = scenes[::-1] if arm.endswith("2") else scenes
        current = folder / arm
        current.mkdir()
        start = dict(gpu=inspect_gpu(), utc=time.time())
        print("Running", arm, flush=True)
        command = [
            "java",
            "--enable-native-access=ALL-UNNAMED",
            "-cp",
            os.pathsep.join(map(str, (classes, jars[arm[0]]))),
            "-Dstdout.encoding=UTF-8",
            "-Dproofs=true",
            f"-Dframes={args.frames}",
            f"-Dwidth={width}",
            f"-Dheight={height}",
            f"-Dcases={args.cases}",
            "StageScan",
            *order,
        ]
        with (current / "driver.log").open("xb") as out:
            if args.compare_panels:
                options = dict(os.environ, SPECTRALGI_PANEL_INSTANCES="0" if arm.startswith("A") else "262144",
                               SPECTRALGI_GAS_LOG="1", SPECTRALGI_MATERIAL_LOG="1")
                # A single stream for the two C++ records preserves their order.
                # Java timing output can interleave with a delayed stderr flush.
                with (current / "allocations.log").open("xb") as memory:
                    job = subprocess.run(command, cwd=current, stdout=out, stderr=memory, env=options)
            else:
                job = subprocess.run(command, cwd=current, stdout=out, stderr=subprocess.STDOUT)
        (current / "run.json").write_text(
            json.dumps(dict(start=start, end=time.time(), exit=job.returncode), indent=2) + "\n",
            encoding="utf-8",
        )
        job.check_returncode()
    for a, jar in jars.items():
        if sha256(jar) != inputs["builds"][a]["sha256"]:
            raise RuntimeError(f"Build changed during the run: {jar}")
    for s, info in zip(scenes, inputs["scenes"]):
        if sha256(s) != info["sha256"]:
            raise RuntimeError(f"Capture changed during the run: {s}")
    report(folder)


if __name__ == "__main__":
    main()
