"""Compare spectral RayScene probes against independent path estimates."""
import argparse
import csv
from math import isfinite
from pathlib import Path


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("reference", type=Path, help="sky_walk stdout with solar_bands.py input")
    parser.add_argument("probes", type=Path, help="SolarSpectrumTest -Dprobes=true stdout")
    args = parser.parse_args()
    with args.reference.open(encoding="utf-8-sig", newline="") as f:
        rows = {(int(r["case"]), float(r["nm"])): r for r in csv.DictReader(f)}
    seen = set()
    worst = 0.
    failed = False
    for line in args.probes.read_text(encoding="utf-8-sig").splitlines():
        if not line.startswith("probe,"):
            continue
        _, case, nm, value = line.split(",")
        key = int(case), float(nm)
        if key in seen:
            raise ValueError(f"Duplicate probe {key}")
        seen.add(key)
        r = rows[key]
        ref = float(r["total"])
        delta = float(value) / ref - 1
        noise = float(r["stderr"]) / ref
        worst = max(worst, abs(delta))
        # Allow finite quadrature and 4 standard errors of MC noise.
        if not isfinite(delta) or not isfinite(noise) or abs(delta) > .003 + 4 * noise:
            failed = True
        print(f"case {case} {nm:>6} nm   delta {delta:+8.3%}   reference SE {noise:.3%}")
    if seen != {(i, v) for i in (0, 1, 2, 3, 7, 8) for v in (400, 450, 515, 550, 602, 656.46, 710)}:
        raise ValueError("Expected all 42 daylight directional probes")
    print(f"{len(seen)} probes, largest relative difference {worst:.4%}")
    if failed:
        raise SystemExit("Sky probe outside tolerance")
    print("PASS sky walk comparison")


if __name__ == "__main__":
    main()
