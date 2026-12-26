"""Convert a measured spectrum or a published CIE illuminant to a standalone .sgi file.

Python standard library, offline by default. See docs/colour.md for examples.
"""
import argparse
from bisect import bisect_right
import csv
import hashlib
import math
from pathlib import Path
import sys
import urllib.request

import observer


ROOT = Path(__file__).resolve().parents[2]
DATA = "https://files.cie.co.at/Publications-datasets/"
CATALOGUE = {
    "LEDs": ("vgssnyfg", "6147313bd1ec570ef308df222e1fe1e58115fde1ad0a7d4ba91fb9dcb776b267",
             "Relative spectral power distributions of illuminants representing typical LED lamps",
             "LED-B1 LED-B2 LED-B3 LED-B4 LED-B5 LED-BH1 LED-RGB1 LED-V1 LED-V2".split()),
    "FLs": ("ukaymjdn", "24303adacbfee5e19b2123ea2c3208a993577a054abaf55ea7e19517f98e4d55",
            "Relative spectral power distributions of illuminants representing typical fluorescent lamps",
            [f"FL{i}" for i in range(1, 13)] + [f"FL3.{i}" for i in range(1, 16)]),
    "HPs": ("f6rvvnev", "035e09d62b27f4b1e362ff1ba99a50235f0d7886c2781c50d49851b6e4bb4552",
            "Relative spectral power distributions of high pressure discharge lamp illuminants",
            [f"HP{i}" for i in range(1, 6)]),
}
NAMES = {label: key for key, (_, _, _, columns) in CATALOGUE.items() for label in columns}
EXAMPLES = ("LED-B3", "FL11", "HP1")


def published(label, folder, fetch):
    group = NAMES[label]
    doi, digest, title, names = CATALOGUE[group]
    path = folder / f"CIE_illum_{group}.csv"
    if path.exists():
        raw = path.read_bytes()
    elif fetch:
        with urllib.request.urlopen(DATA + path.name, timeout=40) as response:
            raw = response.read(1_000_000)
    else:
        raise ValueError(f"Missing {path}. Supply the source file or add --fetch.")
    if hashlib.sha256(raw).hexdigest() != digest:
        raise ValueError(f"Digest mismatch in {path.name}. Verify the edition against CIE metadata.")
    if not path.exists():
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(raw)
    rows = list(csv.reader(raw.decode("ascii").splitlines()))
    if ([int(row[0]) for row in rows] != list(range(380, 781, 5))
            or any(len(row) != len(names) + 1 for row in rows)):
        raise ValueError("Invalid CIE table")
    column = names.index(label) + 1
    credit = (f"# CIE (2018). {title}.\n"
              f"# https://doi.org/10.25039/CIE.DS.{doi}\n"
              "# Data and adaptation under CC BY-SA 4.0 https://creativecommons.org/licenses/by-sa/4.0/\n"
              f"# tools/spectrum/curves.py selected {label} and normalized it to unit renderer luminance.\n")
    return [(float(row[0]), float(row[column])) for row in rows], credit


def measured(path):
    """Read two columns. Do not infer units, sort, bridge missing records or average duplicates."""
    rows = []
    header = False
    with path.open(encoding="utf-8-sig", newline="") as source:
        for i, row in enumerate(csv.reader(source), 1):
            if not row or row[0].lstrip().startswith("#"):
                continue
            if len(row) != 2:
                raise ValueError(f"{path}:{i} expected wavelength_nm,value")
            if not header and not rows and row[0].strip().lower() in ("nm", "wavelength_nm"):
                header = True
                continue
            x, v = map(float, row)
            if not math.isfinite(x) or not math.isfinite(v) or v < 0 or (rows and x <= rows[-1][0]):
                raise ValueError(f"{path}:{i} expected increasing finite wavelengths and nonnegative data")
            rows.append((x, v))
    return rows


def lookup(xs, ys, x):
    i = max(0, min(len(xs) - 2, bisect_right(xs, x) - 1))
    return ys[i] + (ys[i + 1] - ys[i]) * ((x - xs[i]) / (xs[i + 1] - xs[i]))


def uniform(rows, step):
    if len(rows) < 2 or not (360 <= rows[0][0] < rows[-1][0] <= 830):
        raise ValueError("Need at least two wavelengths inside [360,830] nm")
    xs, ys = zip(*rows)
    span = xs[-1] - xs[0]
    if step is None:
        step = span / (len(xs) - 1)
        if any(abs(x - (xs[0] + i * step)) > 1e-7 for i, x in enumerate(xs)):
            raise ValueError("Nonuniform wavelengths. Use --step to explicitly request linear resampling.")
    if not math.isfinite(step) or step < .0001 or span / step > 8047.000001:
        raise ValueError("Invalid spacing or too many ordinates")
    n = round(span / step)
    if n < 1 or abs(n * step - span) > 1e-7:
        raise ValueError("--step must divide the wavelength interval exactly")
    samples = [lookup(xs, ys, xs[0] + i * step) for i in range(1, n)]
    return xs[0], step, [ys[0]] + samples + [ys[-1]]


def brightness(start, step, values):
    """Integrate the product of two piecewise linear functions exactly on each common segment."""
    cie = observer.samples()
    y, white = observer.constants(cie)
    luma = [.2126, .7152, .0722]
    weights = [math.fsum(luma[i] * observer.WEIGHTS[i][j] / white[i] for i in range(3)) / y
               for j in range(3)]
    response = [math.fsum(v * w for v, w in zip(row, weights)) for row in cie]
    nodes = range(360, 831)
    wave = [start + step * i for i in range(len(values))]
    knots = sorted(set(wave) | {x for x in nodes if wave[0] < x < wave[-1]})
    r = [lookup(nodes, response, x) for x in knots]
    s = [lookup(wave, values, x) for x in knots]
    return math.fsum((b - a) / 6 * (r[i] * (2 * s[i] + s[i+1]) + r[i+1] * (s[i] + 2 * s[i+1]))
                     for i, (a, b) in enumerate(zip(knots, knots[1:])))


def pack(rows, kind, credit="", step=None, tag=None, guide=False):
    start, dx, samples = uniform(rows, step)
    if kind == "reflectance":
        if any(value > 1 for _, value in rows):
            raise ValueError("Reflectance must be a fraction in [0,1]")
    else:
        power = brightness(start, dx, samples)
        if not power > 0 or not math.isfinite(power):
            raise ValueError("No positive visible power")
        samples = [v / power for v in samples]
        if max(samples) > 1e4:
            raise ValueError("Light exceeds the illuminant stage limit")
    if tag is not None and (kind != "reflectance" or not 0 <= tag <= 255):
        raise ValueError("--tag selects an existing material tag from 0 to 255")
    if guide and kind == "reflectance":
        raise ValueError("--guide is for light sources")
    # Each reference to a binding is a separate copy in the compact archive.
    extra = (4 if tag is None else 12) if kind == "reflectance" else 8
    if extra + (1 + int(guide)) * ((len(samples) + 3) // 4) + (5 if guide else 0) > 2016:
        raise ValueError("Curve and stages exceed the camera extension. Use a coarser grid.")
    table = ",".join(format(x, ".9g") for x in [start, dx] + samples)
    text = "spectralgi 1\n" + credit + "let measured=curve(lambda," + table + ")\n"
    if kind == "reflectance":
        if tag is None:
            text += "reflectance=measured\n"
        else:
            text += f"reflectance=mix(measured,value,step(.5,abs(tag-{tag})))\n"
    else:
        channel = {"key": "x", "sky": "y", "lamp": "z"}[kind]
        text += f"illuminant=mix(value,measured,source.{channel})\n"
        if guide:
            text += "wavelength=.25+measured\n"
    if len(text.encode("utf-8")) > 65536:
        raise ValueError("Pack exceeds 64 KiB. Use a coarser grid.")
    return text


def save(path, text, check):
    if path is None:
        sys.stdout.write(text)
    elif check:
        if path.read_text(encoding="utf-8") != text:
            raise ValueError(f"Generated spectrum differs from {path}")
        print("verified", path)
    else:
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text, encoding="utf-8", newline="\n")
        print(path)


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    source = cli.add_mutually_exclusive_group(required=True)
    source.add_argument("--csv", type=Path, help="two columns: wavelength_nm,value")
    source.add_argument("--cie", choices=sorted(NAMES))
    source.add_argument("--examples", action="store_true", help="regenerate the three CIE packs in examples/packs")
    cli.add_argument("--kind", choices=("lamp", "sky", "key", "reflectance"), default="lamp")
    cli.add_argument("--tag", type=int, help="apply only to a material tag in the reflectance stage")
    cli.add_argument("--guide", action="store_true", help="guide wavelength sampling toward this light")
    cli.add_argument("--step", type=float, help="resample input CSV at this interval in nm")
    cli.add_argument("--cache", type=Path, help="folder for original CIE .csv files")
    cli.add_argument("--fetch", action="store_true", help="download missing CIE .csv files and verify SHA-256")
    cli.add_argument("--output", type=Path, help="write a pack to this file (default stdout)")
    cli.add_argument("--check", action="store_true", help="compare against existing outputs")
    args = cli.parse_args()
    if not args.csv and args.cache is None:
        cli.error("provide --cache for the CIE source files")
    if args.csv and (args.fetch or args.cache):
        cli.error("--cache and --fetch are for CIE source files")
    if not args.csv and (args.step is not None or args.kind == "reflectance"):
        cli.error("use the published grid and an illuminant stage for a CIE lamp")
    if args.examples and (args.kind != "lamp" or args.output or args.tag is not None or args.guide):
        cli.error("--examples has its own output paths and stage selection")
    if args.check and not (args.examples or args.output):
        cli.error("--check needs --examples or --output")
    if args.csv and args.output and args.csv.resolve() == args.output.resolve():
        cli.error("choose an output separate from your input")
    try:
        if args.csv:
            text = pack(measured(args.csv), args.kind, step=args.step, tag=args.tag, guide=args.guide)
            save(args.output, text, args.check)
        else:
            for label in EXAMPLES if args.examples else (args.cie,):
                rows, credit = published(label, args.cache, args.fetch)
                path = args.output
                if args.examples:
                    path = ROOT / "examples/packs" / f"cie-{label.lower()}.sgi"
                if path and path.resolve() == (args.cache / f"CIE_illum_{NAMES[label]}.csv").resolve():
                    cli.error("keep the CIE source separate from the generated pack")
                text = pack(rows, args.kind, credit, tag=args.tag, guide=args.guide or args.examples)
                save(path, text, args.check)
    except (ValueError, OSError, csv.Error) as error:
        cli.error(str(error))


if __name__ == "__main__":
    main()
