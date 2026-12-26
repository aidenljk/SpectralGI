"""Compare two LiveNoise logs in the same scene order. No image dependencies."""
import argparse
import csv
import math
from pathlib import Path
import re
from statistics import geometric_mean, median


def read(path, timings=None):
    lines = path.read_text(encoding="utf-8-sig").splitlines()
    settings = re.compile(r"# \d+ frames at \d+x\d+, flags \d+, \d+ bounces(?:, display (?:DLSS Quality|classic) warmup 48)?")
    header = "frames,mean_Y,var_Y,var_RGB,rel_Y,rel_RGB,rel_RGB_p95"
    setup = ""
    runs = {}
    name = None
    measured = {}
    for line in lines:
        if settings.fullmatch(line):
            if setup:
                raise ValueError(f"{path} has multiple runs")
            setup = line
        elif line.startswith(("# region ", "# fog ", "# fogVolumes ", "# bubbles ", "# bubbleVolumes ", "# skip ")):
            key = line.split(maxsplit=2)[1]
            if not setup or name is not None or f"\n# {key} " in setup:
                raise ValueError(f"{path} invalid or duplicate {key}")
            setup += "\n" + line
        elif line.startswith("# gpu_ms "):
            parts = line.split()
            if (name is None or name in measured or len(parts) != 8 or
                    parts[2::2] != ["mean", "p50", "p95"]):
                raise ValueError(f"{path} invalid or duplicate GPU timing")
            values = tuple(map(float, parts[3::2]))
            if not all(math.isfinite(x) and x > 0 for x in values) or values[2] < values[1]:
                raise ValueError(f"{path} invalid GPU duration")
            measured[name] = values
        elif line.startswith("# ") and not line.startswith("# peak "):
            name = line[2:]
            if name in runs:
                raise ValueError(f"{path} repeats {name}")
            runs[name] = {}
        elif re.match(r"^\d+,", line):
            n, *fields = next(csv.reader([line]))
            row = tuple(map(float, fields))
            if name is None or n in runs[name] or len(row) != 6 or not all(math.isfinite(x) and x > 0 for x in row):
                raise ValueError(f"{path} invalid or zero measurement: {line}")
            runs[name][n] = row
    if (not setup or header not in lines or not runs or
            any(list(levels) != ["1", "2", "4", "8"] for levels in runs.values())):
        raise ValueError(f"{path} incomplete report")
    if measured and measured.keys() != runs.keys():
        raise ValueError(f"{path} missing GPU timings")
    if timings is not None:
        timings.update(measured)
    return setup, runs


def compare(first, second):
    a_times, b_times = {}, {}
    settings, before = read(first, a_times)
    other, after = read(second, b_times)
    if settings != other or list(before) != list(after):
        raise ValueError("Match output, sample count, skip, dimensions, flags, bounces, region, medium and scene order")
    print(settings)
    if bool(a_times) != bool(b_times):
        raise ValueError("Enable GPU timing in both runs or neither")
    if a_times:
        print("candidate / baseline, GPU ms and 8-frame variance times mean GPU ms")
        print("    mean       p50       p95   var_RGB   rel_RGB")
        for name in before:
            ratio = tuple(b/a for a, b in zip(a_times[name], b_times[name]))
            costs = tuple(ratio[0]*after[name]["8"][i]/before[name]["8"][i] for i in (2, 4))
            print(" ".join(f"{x:9.4g}" for x in (*ratio, *costs)), name)
    print("candidate / baseline by scene and frame group")
    print("  n  mean_Y     var_Y   var_RGB     rel_Y   rel_RGB    p95_RGB")
    for n in ("1", "2", "4", "8"):
        ratios = []
        for name, levels in before.items():
            row = tuple(b/a for a, b in zip(levels[n], after[name][n]))
            ratios.append(row)
            print(f"{n:>3} " + " ".join(f"{x:9.4g}" for x in row), name)
        columns = list(zip(*ratios))
        for title, average in (("median", median), ("geometric mean", geometric_mean)):
            print(f"{n:>3} " + " ".join(f"{average(c):9.4g}" for c in columns), title)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("baseline", type=Path)
    parser.add_argument("candidate", type=Path)
    args = parser.parse_args()
    compare(args.baseline, args.candidate)
