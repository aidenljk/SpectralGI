"""Integrate a TSIS-1 direct spectrum and the sky_walk unit-flux spectral estimates."""
import argparse
from csv import reader, DictReader
from math import exp, fsum, sqrt
from pathlib import Path

from solar_bands import interpolate, medium, sources


def columns():
    # Independent spherical slant path quadrature for SolarSpectrumTest's
    # standard case. Distances in km, centred at 25 m above sea level.
    radius, height, cos_sun = 6360, .025, .5
    r = radius + height
    d = r * cos_sun
    n = 131072
    step = (sqrt(d*d + (radius + 100 - r)*(radius + 100 + r)) - d) / n
    x = [step * i for i in range(n + 1)]
    alt = [sqrt(r*r + t*(2*d + t)) - radius for t in x]

    def integrate(profile):
        return step * (fsum(map(profile, alt)) - (profile(alt[0])+profile(alt[-1]))/2)
    return (integrate(lambda h: exp(-h/8)), integrate(lambda h: exp(-h/1.2)),
            integrate(lambda h: max(0, 1-abs(h-25)/15)))


def detector():
    path = Path(__file__).resolve().parents[2]/"src/main/resources/assets/spectralgi/CIE_xyz_1931_2deg.csv"
    with path.open(encoding="ascii") as f:
        data = [tuple(map(float, row)) for row in reader(f)]
    weights = [(3.2404542, -1.5371385, -.4985314), (-.969266, 1.8760108, .041556),
               (.0556434, -.2040259, 1.0572252)]
    result = []
    for a, b, c in weights:
        y = [a*x + b*v + c*z for _, x, v, z in data]
        integral = fsum(y) - (y[0]+y[-1])/2
        result.append([s/integral for s in y])
    return [row[0] for row in data], result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path, help="Original TSIS-1 and ozone measurements")
    parser.add_argument("output", type=Path, help="Unit-flux spectral bands for sky_walk")
    parser.add_argument("--width", type=int, choices=(1, 2, 5, 10), default=1, help="Sky transfer band width in nm")
    parser.add_argument("--estimates", type=Path, help="sky_walk stdout for view 0")
    args = parser.parse_args()
    x, y, a, b, scale = sources(args.directory)
    detector_nm, response = detector()
    centres = [i + .5*args.width for i in range(360, 830, args.width)]
    with args.output.open("w", encoding="ascii") as out:
        for nm in centres:
            print(nm, *medium(nm, a, b), 1, file=out)
    data = {}
    if args.estimates:
        with args.estimates.open(encoding="utf-8-sig") as f:
            data = {float(r["nm"]): (float(r["total"]), float(r["stderr"])) for r in DictReader(f)
                    if int(r["case"]) == 0}
        if sorted(data) != centres:
            raise ValueError("Unexpected wavelengths in sky walk")
    # At the original .025 nm solar nodes, integrate the full detector
    # power for each band. Only the indirect transfer is spectrally binned.
    mol, aerosols, ozone = columns()
    transmission = []
    for nm in x:
        m, h, o, _ = medium(nm, a, b)
        transmission.append(exp(-mol*m - aerosols*1.5*h - ozone*o))
    for name, channel in zip("RGB", response):
        weights = [0.0]*len(centres)
        power = [scale*s*interpolate(detector_nm, channel, t) for t, s in zip(x, y)]
        beam = 0.
        for i in range(1, len(x)):
            w = (x[i]-x[i-1])/2
            j = int((.5*(x[i]+x[i-1])-360)/args.width)
            weights[j] += w*(power[i-1]+power[i])
            beam += w*(power[i-1]*transmission[i-1]+power[i]*transmission[i])
        print(f"{name} beam {beam:.9f}", end="")
        if data:
            sky = fsum(w*data[nm][0] for w, nm in zip(weights, centres))
            se = sqrt(fsum((w*data[nm][1])**2 for w, nm in zip(weights, centres)))
            print(f"   zenith {sky:.9f} +/- {se:.9f} (SE {se/sky:.4%})", end="")
        print()


if __name__ == "__main__":
    main()
