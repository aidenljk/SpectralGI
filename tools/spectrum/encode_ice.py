"""Finite-disc ice-cloud profiles from the projected-area prism walk in ice.cpp."""
import argparse
from pathlib import Path
from phase_table import np, export, factor

# Match icePosition and iceDegrees in native/cloud_angles.h.
THETA = np.deg2rad(np.r_[0:4:1/32, 4:18:1/4, 18:26:1/32, 26:40:1/4,
                         40:50:1/16, 50:178:1/4, 178:180.01:1/8])
BINS = np.linspace(0, np.pi, 7201)
DISC = 1.105e-5  # 1 - cos(angular radius) from dome.cuh
KNOTS = np.r_[360:480:2.5, 480:590:5, 590:831:10]
assert THETA.size == 1185 and KNOTS.size == 95


def area(t):
    """Exact solid-angle integral of each linear basis function."""
    mid = np.diff(np.sin(t)) / np.diff(t)
    a = np.zeros_like(t)
    a[:-1] += np.cos(t[:-1]) - mid
    a[1:] += mid - np.cos(t[1:])
    return a * (2*np.pi)


def normalize(table, angles=THETA):
    if not np.all(np.isfinite(table) & (table >= 0)):
        raise ValueError("invalid phase data")
    return table / (table @ area(angles))[..., None]


def encircled_tail(x):
    """J0(x)^2 + J1(x)^2, the fraction of Airy power outside x.
    Use azimuthal quadrature up to six periods and the large-argument
    expansion beyond, with the same phase for both Bessel orders."""
    result = np.empty_like(x)
    small = x < 12*np.pi
    t = np.pi * (np.arange(64)+.5)/64
    d = np.sin(t)
    a = x[small, None]*d
    j0 = np.cos(a).mean(axis=1)
    j1 = np.sin(a) @ d / 64
    result[small] = j0*j0 + j1*j1
    b = x[~small]
    phase = b - .25*np.pi
    c, s = np.cos(phase), np.sin(phase)
    u = 1/(b*b)
    p0 = 1 + (-9/128 + 11025/98304*u)*u
    q0 = (-1/8 + 225/3072*u)/b
    p1 = 1 + (15/128 - 14175/98304*u)*u
    q1 = (3/8 - 315/3072*u)/b
    result[~small] = 2/(np.pi*b)*((p0*c - q0*s)**2 + (p1*s + q1*c)**2)
    return result


def diffraction(nm):
    """Log-uniform mixture by projected area over equivalent radii
    25..64 um. Integrate r^2 * (2 J1(ar)/(ar))^2 against dr/r using
    d(J0^2+J1^2)/dx = -2 J1^2/x. Obliquity damps the far wings."""
    lo, hi = 25., 64.
    t = 2*np.sin(.5*BINS[1:])
    a = (2*np.pi*1000/nm[:, None])*t
    result = np.empty((len(nm), len(BINS)))
    result[:, 0] = .5*(hi*hi-lo*lo)
    result[:, 1:] = 2*(encircled_tail(a*lo)-encircled_tail(a*hi))/(a*a)
    result *= (.5+.5*np.cos(BINS))**2
    return normalize(result, BINS)*area(BINS)


def source_disc(mass):
    """A ray leaving at a given deflection has uniform azimuth. Intersect
    this ring with the illuminating disc, including axial delta events."""
    result = np.zeros_like(mass)
    step = int(np.ceil(np.arccos(1-DISC)/BINS[1]))
    for k in range(-step, step+1):
        i = np.arange(max(0, -k), len(BINS)-max(0, k))
        j = i+k
        s = np.sin(BINS[i])*np.sin(BINS[j])
        c = 1-DISC-np.cos(BINS[i])*np.cos(BINS[j])
        fraction = np.arccos(np.clip(c/np.maximum(s, 1e-25), -1, 1))/np.pi
        result[:, i] += mass[:, j]*fraction
    return normalize(result/(2*np.pi*DISC), BINS)


def spread(phase, angles, sigma):
    """Integrate an isotropic von Mises-Fisher blur around each ray.
    I0(x)*exp(-x) needs a scaled expansion for small angular widths."""
    k = np.deg2rad(sigma)**-2
    a = area(angles)
    result = np.empty((len(phase), len(THETA)))
    for i, t in enumerate(THETA):
        bounds = np.searchsorted(angles, [t-8/np.sqrt(k), t+8/np.sqrt(k)])
        s = slice(*bounds)
        x = k*np.sin(t)*np.sin(angles[s])
        b = np.empty_like(x)
        u = x < 500
        b[u] = np.i0(x[u])*np.exp(-x[u])
        v = x[~u]
        b[~u] = (1 + (1/8 + 9/(128*v))/v) / np.sqrt(2*np.pi*v)
        weights = a[s]*b*np.exp(-2*k*np.sin(.5*(t-angles[s]))**2)
        result[:, i] = phase[:, s] @ weights / weights.sum()
    return normalize(result)


def project(path, point=False):
    raw = np.fromfile(path, "<f8").reshape(-1, len(BINS))
    if len(raw) not in (95, 188, 189) or not np.all(np.abs(raw.sum(axis=1)-1) < .000006):
        raise ValueError("expected complete ice.cpp output")
    nm = np.arange(361.25, 830, 2.5) if len(raw) == 188 else np.linspace(360, 830, len(raw))
    # The small angle models residual facet spread and regularises
    # caustic edges. The broader lobe is a rough-crystal approximation.
    # The runtime profile has no solar blur. Interpret each binned
    # probability mass as a sample weight for the facet spread kernel.
    def illumination(mass):
        return mass / area(BINS) if point else source_disc(mass)

    smooth = spread(illumination(raw), BINS, .085)
    rough = spread(smooth, THETA, 12)
    aperture = spread(illumination(diffraction(nm)), BINS, .085)
    return .5*(aperture[:, None, :] + np.stack([rough, smooth], axis=1))


def compare(label, estimate, reference):
    err = np.abs(estimate/reference-1)
    relative = np.linalg.norm(estimate-reference)/np.linalg.norm(reference)
    print(label, "relative L2", round(relative, 7), "p95/p99.9/max", np.quantile(err, [.95, .999, 1]))
    return relative, err.max()


def interpolate(table, nm):
    upper = np.clip(np.searchsorted(KNOTS, nm), 1, len(KNOTS)-1)
    t = (nm-KNOTS[upper-1])/(KNOTS[upper]-KNOTS[upper-1])
    return table[upper-1] + t[:, None, None]*(table[upper]-table[upper-1])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("input", type=Path)
    parser.add_argument("--check", type=Path, help="independent 5 nm run")
    parser.add_argument("--midpoints", type=Path, help="188 midpoints for independent interpolation checks")
    parser.add_argument("--point", action="store_true", help="fit the point response for variable lunar discs")
    parser.add_argument("--rank", type=int, choices=range(4, 65))
    parser.add_argument("--output", type=Path)
    args = parser.parse_args()
    name = "ice_source_data" if args.point else "ice_phase_data"
    if args.rank is None:
        args.rank = 48 if args.point else 40
    if args.output is None:
        args.output = Path(__file__).resolve().parents[2] / "native" / (name + ".h")
    data = project(args.input, args.point)
    if len(data) != 189:
        parser.error("expected 189 wavelengths at 2.5 nm spacing")
    nm = np.linspace(360, 830, len(data))
    table = data[np.searchsorted(nm, KNOTS)]
    if args.check:
        independent = project(args.check, args.point)
        if len(independent) != 95:
            parser.error("expected 95 wavelengths at 5 nm spacing for --check")
        compare("repeat", independent, data[::2])
    a = np.log(table.reshape(-1, len(THETA)))
    weights, basis, scales = factor(a, args.rank)
    expanded = (weights.astype(np.float32).T*scales.astype(np.float32)) @ basis.astype(np.float32)
    fitted = normalize(np.exp(expanded).reshape(table.shape))
    l2, worst = compare("reconstruction", fitted, table)
    held = ~np.isin(nm, KNOTS)
    compare("held-out wavelengths", interpolate(fitted, nm[held]), data[held])
    if args.midpoints:
        dense = project(args.midpoints, args.point)
        if len(dense) != 188:
            parser.error("expected 188 wavelengths offset by 1.25 nm for --midpoints")
        compare("midpoints", interpolate(fitted, np.arange(361.25, 830, 2.5)), dense)
    if not (l2 < .0005 and worst < .01):
        raise ValueError("reconstruction error exceeds budget")
    export(args.output, name, "encode_ice.py", weights, basis, scales)


if __name__ == "__main__":
    main()
