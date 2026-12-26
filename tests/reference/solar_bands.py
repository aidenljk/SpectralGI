"""Independent reference coefficients for sky_walk. Uses the original measurements."""
import argparse
from bisect import bisect_right
from csv import reader
from math import fsum
from pathlib import Path


def interpolate(x, y, wavelength):
    i = min(len(x) - 2, bisect_right(x, wavelength) - 1)
    f = (wavelength - x[i]) / (x[i + 1] - x[i])
    return (1 - f) * y[i] + f * y[i + 1]


def sources(directory):
    with (directory / "tsis1_hsrs_p1nm.csv").open(encoding="ascii") as f:
        rows = reader(f)
        next(rows)
        x, y = zip(*[(float(r[0]), float(r[1])) for r in rows if 360 <= float(r[0]) <= 830])
    with (directory / "SerdyuchenkoGorshelev5digits_latest.dat").open(encoding="ascii") as f:
        for _ in range(45):
            next(f)
        a, b = zip(*[(float(r[0]), float(r[7])) for r in map(str.split, f) if r])
    # Integrate the original solar measurements with the published CIE table.
    source = Path(__file__).resolve().parents[2]/"src/main/resources/assets/spectralgi/CIE_xyz_1931_2deg.csv"
    with source.open(encoding="ascii") as f:
        mu, response = zip(*((int(row[0]), float(row[2])) for row in reader(f)))
    y_integral = fsum((v + w) / 2 for v, w in zip(response, response[1:]))
    raw = [s * interpolate(mu, response, t) for t, s in zip(x, y)]
    integral = fsum((raw[i] + raw[i - 1]) * (x[i] - x[i - 1]) / 2 for i in range(1, len(x)))
    return x, y, a, b, 14.7 * y_integral / integral


def medium(nm, a, b):
    q = (nm / 1000) ** 2
    ray = .002152 * (1.0455996 - 341.29061 / q - .90230850 * q) / (1 + .0027059889 / q - 85.968563 * q)
    # Evaluate the measured cross section at this wavelength, without fitting sky knots.
    absorption = max(0., interpolate(a, b, nm)) * 300 * 2.687e16 / 15
    soil = interpolate([360, 440, 550, 680, 830], [.1, .1, .14, .12, .12], nm)
    return ray / 8, .0044 * (550 / nm) ** 1.3, absorption, soil


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path, help="The two raw inputs used by tools/spectrum/daylight.py")
    parser.add_argument("output", type=Path)
    parser.add_argument("wavelengths", type=float, nargs="*", default=[400, 450, 515, 550, 602, 656.46, 710])
    args = parser.parse_args()
    x, y, a, b, scale = sources(args.directory)
    with args.output.open("w", encoding="ascii") as out:
        for nm in args.wavelengths:
            if not 360 <= nm <= 830:
                parser.error("Outside [360, 830] nm")
            flux = scale * interpolate(x, y, nm)
            print(nm, *medium(nm, a, b), flux, file=out)


if __name__ == "__main__":
    main()
