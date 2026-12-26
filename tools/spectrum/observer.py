"""Bake the standard observer and check its provenance. No dependency for normal builds."""
import argparse
import csv
import hashlib
from math import fsum
from pathlib import Path
import re
import urllib.request


ROOT = Path(__file__).resolve().parents[2]
TABLE = ROOT / "native" / "observer_samples.h"
SOURCE = ROOT / "src/main/resources/assets/spectralgi/CIE_xyz_1931_2deg.csv"
URL = "https://files.cie.co.at/Publications-datasets/CIE_xyz_1931_2deg.csv"
DIGEST = "fa663e3535a7e0763a745993a1f0a192eb0275ac46ad2d1befd7626841e713c1"
WEIGHTS = ((3.2404542, -1.5371385, -.4985314),
           (-.969266, 1.8760108, .041556),
           (.0556434, -.2040259, 1.0572252))


def samples():
    """The same decimal nodes for optional packet fitting, without a network request."""
    rows = re.findall(r"^\s*\{([.0-9]+)f,([.0-9]+)f,([.0-9]+)f\},", TABLE.read_text("ascii"), re.M)
    if len(rows) != 471:
        raise ValueError("Expected one CIE node per nm")
    return [tuple(map(float, row)) for row in rows]


def integral(values):
    return fsum(.5 * (a + b) for a, b in zip(values, values[1:]))


def constants(values):
    xyz = [integral(column) for column in zip(*values)]
    return xyz[1], [fsum(a * b for a, b in zip(row, xyz)) / xyz[1] for row in WEIGHTS]


def generate(content):
    if hashlib.sha256(content).hexdigest() != DIGEST:
        raise ValueError("CIE data revision changed. Check the file against the published metadata.")
    data = list(csv.reader(content.decode("ascii").splitlines()))
    if [int(row[0]) for row in data] != list(range(360, 831)) or any(len(row) != 4 for row in data):
        raise ValueError("Invalid observer grid")
    values = [tuple(map(float, row[1:])) for row in data]
    totals = (106.865469489595, 106.8569171011719, 106.892251278636)
    if any(abs(fsum(column) - expected) > 1e-10 for column, expected in zip(zip(*values), totals)):
        raise ValueError("Observer column checksum failure")
    y, white = constants(values)
    lines = ["#pragma once",
             "// CIE 1931 colour-matching functions, 2 degree observer. CIE (2019).",
             "// https://doi.org/10.25039/CIE.DS.xvudnb9b",
             "// Data under CC BY-SA 4.0 https://creativecommons.org/licenses/by-sa/4.0/",
             "// Converted from CSV to float32 by tools/spectrum/observer.py, with derived integrals.",
             "// 360..830 nm inclusive. Linear interpolation and zero outside the grid.",
             f"constexpr float CIE_Y_INTEGRAL = {y:.10f}f;",
             *[f"constexpr float CIE_WHITE_{name} = {value:.10f}f;" for name, value in zip("RGB", white)],
             "#if defined(__CUDACC__) || defined(__CUDACC_RTC__)",
             "static __device__ const",
             "#else",
             "static constexpr",
             "#endif",
             "float3 cieObserver[471] = {"]
    for row in data:
        lines.append("    {" + ",".join(v + "f" for v in row[1:]) + "},")
    return "\n".join(lines + ["};", ""])


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path, help="Local copy of CIE_xyz_1931_2deg.csv")
    parser.add_argument("--fetch", action="store_true", help="Download a missing file from CIE")
    parser.add_argument("--check", action="store_true", help="Verify the existing table without rewriting it")
    args = parser.parse_args()
    if args.fetch and not args.source.exists():
        with urllib.request.urlopen(URL, timeout=60) as stream:
            raw = stream.read()
        generate(raw)
        args.source.parent.mkdir(exist_ok=True, parents=True)
        args.source.write_bytes(raw)
    output = generate(args.source.read_bytes())
    csv_text = args.source.read_text(encoding="ascii")
    if args.check:
        if SOURCE.read_text(encoding="ascii") != csv_text:
            raise SystemExit(f"Outdated data in {SOURCE}")
        if TABLE.read_text(encoding="ascii") != output:
            raise SystemExit(f"Outdated data in {TABLE}")
    else:
        TABLE.write_text(output, encoding="ascii", newline="\n")
        SOURCE.write_text(csv_text, encoding="ascii", newline="\n")
    print(f"CIE 1931, 471 nodes, Y integral and illuminant E white {constants(samples())}")
