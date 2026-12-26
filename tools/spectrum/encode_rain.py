"""Factor a tabulated solar-disc integral. Used only to refresh rain_data.h."""
import argparse
from pathlib import Path

from phase_table import export, factor
import numpy as np

ANGLES, PROFILES, WAVELENGTHS = 641, 3, 95


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("input", type=Path)
    parser.add_argument("--output", type=Path,
                        default=Path(__file__).resolve().parents[2] / "native/rain_data.h")
    parser.add_argument("--rank", default=24, type=int, choices=range(4, 65))
    args = parser.parse_args()
    samples = np.fromfile(args.input, "<f8").reshape(-1, PROFILES, ANGLES)
    if len(samples) not in (WAVELENGTHS, 2*WAVELENGTHS-1):
        parser.error("expected 360 to 830 nm sampled every 2.5 or 5 nm")
    if not (np.all(np.isfinite(samples)) and np.all(samples > 0)):
        parser.error("invalid phase function")
    table = samples[::1 if len(samples) == WAVELENGTHS else 2].reshape(-1, ANGLES)
    # Fit amplitude for positive reconstruction and a balanced peak.
    weights, basis, scales = factor(np.sqrt(table), args.rank)
    fitted = ((weights.astype(np.float32).T * scales.astype(np.float32)) @ basis.astype(np.float32))**2
    diff = np.abs(fitted / table - 1)
    rel = np.linalg.norm(fitted-table) / np.linalg.norm(table)
    print(f"relative L2 {rel:.6g}, relative error quantiles", np.quantile(diff, [.5, .95, .999, 1]))
    if np.min(fitted) <= 0 or not np.isfinite(rel) or rel > .005:
        raise ValueError("reconstruction lost support or exceeded 0.5% relative L2")
    if len(samples) > WAVELENGTHS:
        train = fitted.reshape(WAVELENGTHS, PROFILES, ANGLES)
        held = samples[1::2]
        interp = .5 * (train[:-1] + train[1:])
        print("held-out wavelengths, relative L2", np.linalg.norm(interp-held)/np.linalg.norm(held))
    export(args.output, "rain_data", "encode_rain.py", weights, basis, scales)


if __name__ == "__main__":
    main()
