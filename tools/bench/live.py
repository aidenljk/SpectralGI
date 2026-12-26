"""Summarise headless preview / sequence --output timings CSVs. Standard library only."""
import argparse
import csv
import math
from pathlib import Path
from statistics import fmean, median


def rows(path, phase, first, end):
    file = path / "timings.csv" if path.is_dir() else path
    times, keys = [], []
    with file.open(encoding="utf-8", newline="") as stream:
        for row in csv.DictReader(stream):
            frame = int(row["frame"])
            if row["phase"] != phase or not first <= frame < end:
                continue
            fields = tuple(float(row[k]) for k in ("gpu_ms", "wall_ms", "prepare_ms", "draw_ms", "exposure"))
            if not all(math.isfinite(x) and x >= 0 for x in fields):
                raise ValueError(f"{file} frame {frame}: invalid time or exposure")
            if abs(fields[1] - fields[2] - fields[3]) > 1e-5:
                raise ValueError(f"{file} frame {frame}: inconsistent wall time")
            seconds, medium = float(row["seconds"]), int(row["medium"])
            dims = tuple(int(row[k]) for k in ("in_w", "in_h", "out_w", "out_h"))
            if not math.isfinite(seconds) or not 0 <= medium <= 0xffffffff or min(dims) < 1:
                raise ValueError(f"{file} frame {frame}: invalid time, medium or size")
            keys.append((frame, int(row["pass"]), seconds, *dims))
            times.append((*fields, medium))
    if any(a[:2] >= b[:2] for a, b in zip(keys, keys[1:])):
        raise ValueError(f"{file}: duplicate or out-of-order records")
    return keys, times


def summarize(values):
    ordered = sorted(values)
    # Median with both middle observations. Upper percentiles use nearest rank.
    n = len(ordered)
    return median(ordered), ordered[math.ceil(.95*n)-1], ordered[math.ceil(.99*n)-1], fmean(ordered)


def report(path, keys, times):
    gpu, wall, prep, _, exposure, _ = zip(*times)
    iw, ih, ow, oh = keys[0][3:]
    print(f"{path}   {len(times)} draws   {iw}x{ih} -> {ow}x{oh}   "
          f"mean prepare {fmean(prep):.3f} ms   exposure {min(exposure):.4g}..{max(exposure):.4g}")
    result = {}
    for name, data in (("GPU", gpu), ("wall", wall)):
        p50, p95, p99, mean = summarize(data)
        worst = keys[data.index(max(data))]
        print(f"  {name:4}  p50 {p50:8.3f}   p95 {p95:8.3f}   p99 {p99:8.3f}   "
              f"mean {mean:8.3f}   max {max(data):8.3f} ms at frame {worst[0]} pass {worst[1]}")
        result[name] = p50, mean
    return result


def abba(reports):
    for name in ("GPU", "wall"):
        for field, statistic in enumerate(("p50", "mean")):
            a, b, b2, a2 = (x[name][field] for x in reports)
            if min(a, b, b2, a2) <= 0:
                raise ValueError("Cannot divide by a zero duration")
            print(f"  {name:4} {statistic:4}  B vs A time: {(b/a-1)*100:+.2f}%   "
                  f"{(b2/a2-1)*100:+.2f}%   combined {((b+b2)/(a+a2)-1)*100:+.2f}%")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("files", type=Path, nargs="+", help="timings CSV or sequence directory")
    parser.add_argument("--phase", choices=["advance", "hold", "warmup"],
                        help="defaults to reporting advance and hold separately")
    parser.add_argument("--first-frame", type=int, default=0)
    parser.add_argument("--end-frame", type=int, default=2**31, help="exclusive")
    parser.add_argument("--abba", action="store_true", help="compare four runs in A B B A order")
    parser.add_argument("--verify-history", action="store_true",
                        help="also require identical exposure and camera medium on matching draws")
    args = parser.parse_args()
    if args.verify_history and len(args.files) < 2:
        parser.error("--verify-history requires at least two runs")
    if args.abba and len(args.files) != 4:
        parser.error("--abba requires exactly four runs in A B B A order")
    printed = set()
    try:
        for phase in ([args.phase] if args.phase else ["advance", "hold"]):
            previous, reference, reports = None, None, []
            for path in args.files:
                keys, times = rows(path, phase, args.first_frame, args.end_frame)
                if args.abba or args.verify_history:
                    if previous is not None and keys != previous:
                        raise ValueError(f"{path}: comparison requires matching frame times, passes and sizes")
                    previous = keys
                if args.verify_history:
                    if reference is None:
                        reference = times
                    for key, actual, control in zip(keys, times, reference):
                        if actual[4:] != control[4:]:
                            raise ValueError(f"{path} frame {key[0]} pass {key[1]}: exposure/medium "
                                             f"{actual[4:]} differs from {control[4:]}")
                if not times:
                    continue
                if not reports:
                    print(phase)
                reports.append(report(path, keys, times))
                printed.add(path)
            if args.verify_history and reports:
                print(f"  Exposure and medium match on all {len(reference)} draws in this phase")
            if args.abba and reports:
                abba(reports)
    except (ValueError, OSError, KeyError, TypeError) as e:
        parser.error(str(e))
    if set(args.files) != printed:
        parser.error("no matching draws in " + ", ".join(str(f) for f in args.files if f not in printed))


if __name__ == "__main__":
    main()
