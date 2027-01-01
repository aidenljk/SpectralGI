"""Fit the phase of a gamma ensemble of cloud droplets, per steradian."""
import argparse
from pathlib import Path

from phase_table import export, factor
import numpy as np

ANGLES, PROFILES, WAVELENGTHS = 1185, 3, 95


def normalize(a):
    # Integrate the runtime interpolant, linear in theta. Use float64
    # throughout the integral for the narrow polar intervals.
    theta = np.deg2rad(np.r_[np.arange(0, 4, 1/32), np.arange(4, 16, 1/8),
                           np.arange(16, 128, 1/4), np.arange(128, 176, 1/8),
                           np.arange(176, 180.001, 1/32)])
    assert theta.size == ANGLES
    average = np.diff(np.sin(theta)) / np.diff(theta)
    weights = np.zeros_like(theta)
    weights[:-1] += np.cos(theta[:-1]) - average
    weights[1:] += average - np.cos(theta[1:])
    mass = a @ (2 * np.pi * weights)
    if not np.all(np.abs(mass-1) < .002):
        raise ValueError("phase integral differs from unity by more than 0.2%")
    return a / mass[..., None]


def compare(label, test, reference):
    relative = np.abs(test / reference - 1)
    l2 = np.linalg.norm(test-reference) / np.linalg.norm(reference)
    print(f"{label} relative L2 {l2:.6g}, relative error quantiles",
          np.quantile(relative, [.5, .95, .999, 1]))
    return l2, np.max(relative)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("input", type=Path)
    parser.add_argument("--output", type=Path)
    parser.add_argument("--point", action="store_true", help="input uses cloud.cpp with zero angular diameter")
    parser.add_argument("--rank", type=int, choices=range(4, 65))
    args = parser.parse_args()
    name = "cloud_source_data" if args.point else "cloud_phase_data"
    if args.rank is None:
        args.rank = 24 if args.point else 20
    if args.output is None:
        args.output = Path(__file__).resolve().parents[2] / "native" / (name + ".h")
    samples = np.fromfile(args.input, "<f8").reshape(-1, PROFILES, ANGLES)
    if len(samples) not in (WAVELENGTHS, 2*WAVELENGTHS-1):
        parser.error("expected 360 to 830 nm sampled every 2.5 or 5 nm")
    if not (np.all(np.isfinite(samples)) and np.all(samples > 0)):
        parser.error("invalid phase function")
    table = samples[::1 if len(samples) == WAVELENGTHS else 2].reshape(-1, ANGLES)
    # A log fit resolves the very faint cloudbow alongside a forward
    # diffraction lobe more than five orders of magnitude brighter.
    weights, basis, scales = factor(np.log(table), args.rank)
    fit = np.exp((weights.astype(np.float32).T * scales.astype(np.float32)) @ basis.astype(np.float32))
    fitted = normalize(fit)
    l2, peak = compare("reconstruction", fitted, normalize(table))
    if not (l2 < .0005 and peak < .01):
        raise ValueError("reconstruction error exceeds budget")
    if len(samples) > WAVELENGTHS:
        train = fitted.reshape(WAVELENGTHS, PROFILES, ANGLES)
        compare("held-out wavelengths", .5 * (train[:-1] + train[1:]), normalize(samples[1::2]))
    export(args.output, name, "encode_cloud.py", weights, basis, scales)


if __name__ == "__main__":
    main()
