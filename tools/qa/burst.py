"""Measure stills, pans and tilts from Benchmark, including the final game composite.

python burst.py <capture directory> [...] [--crop left top right bottom] [--track yaw pitch pan tilt]
Requires NumPy and Pillow. Compare like camera tracks, output sizes and shot lengths.
Track specifies the initial angles in degrees and the two QA rates in degrees/s.
"""
import argparse
import csv
from pathlib import Path

import numpy as np
from PIL import Image


def halfway(image, fov, pitch, angle, tilt):
    if max(abs(angle), abs(tilt)) < 1e-7:
        return np.asarray(image, dtype=np.float32)
    # Both frames are resampled, by half a step in opposite directions. No image
    # registration: changes at a silhouette cannot pull the estimated camera along.
    x, y = image.width / 2, image.height / 2
    k = np.array([[y/fov, 0, x], [0, y/fov, y], [0, 0, 1]])
    def basis(p):
        a, b = np.cos(p), np.sin(p)
        return np.array([[-1, 0, 0], [0, -a, -b], [0, -b, a]])

    c, s = np.cos(angle), np.sin(angle)
    turn = np.array([[c, 0, -s], [0, 1, 0], [s, 0, c]])
    m = k @ basis(pitch).T @ turn @ basis(pitch + tilt) @ np.linalg.inv(k)
    coeff = (m / m[2, 2]).ravel()[:8]
    # Pillow's cubic kernel displaces a linear ramp by 0.239 px for a 0.15 px
    # step. Use the same linear-exact filter in both directions, without 8-bit rounding.
    return np.asarray(image.convert("F").transform(image.size, Image.Transform.PERSPECTIVE, coeff,
                                                   Image.Resampling.BILINEAR))


def measure(folder, crop, track):
    paths = sorted(folder.glob("burst-*.png"))
    summary = dict(s.split("=", 1) for s in (folder / "summary.txt").read_text().split() if "=" in s)
    with (folder / "frames.csv").open(newline="") as f:
        rows = list(csv.DictReader(f))
    if len(rows) != int(summary["frames"]) or len(paths) != int(summary["burst_frames"]) or len(paths) < 2 or any(
            p.name != f"burst-{i:03d}.png" or not p.stat().st_size for i, p in enumerate(paths)):
        raise ValueError(f"{folder}: need a complete consecutive burst")

    def column(key):
        values = np.array([float(r[key]) for r in rows])
        if not np.all(np.isfinite(values)):
            raise ValueError(f"{folder}: non-finite {key}")
        return values

    # A section upload used to pause Benchmark without pausing the renderer.
    if not np.all(np.diff(column("render_frame")) == 1):
        raise ValueError(f"{folder}: gap in rendered frames")
    if np.ptp(column("internal_width")) or np.ptp(column("internal_height")):
        raise ValueError(f"{folder}: resolution changed during the burst")
    yaw = np.unwrap(np.arctan2(-column("forward_x"), column("forward_z")))
    pitch = np.arctan2(-column("forward_y"), np.hypot(column("forward_x"), column("forward_z")))
    # Check the entire trajectory. Checking only the captured suffix accepts a
    # mouse turn before the burst or an apparently still view at the pitch limit.
    for j, (name, angles) in enumerate((("yaw", yaw), ("pitch", pitch))):
        key = name + "_step"
        if track or key in summary:
            step = track[j+2] / 60 if track else float(summary[key])
            origin = track[j] if track else np.degrees(angles[0])
            error = (np.degrees(angles) - origin - np.arange(len(rows))*step + 180) % 360 - 180
            # changeLookDirection updates float angles before matrix reconstruction.
            if not (abs(error[0]) < .002 and np.max(abs(np.diff(error))) < .00025
                    and np.max(abs(error)) < .002 + .00002*len(rows)):
                raise ValueError(f"{folder}: unexpected {name} trajectory")
    rows = rows[-len(paths):]
    yaw, pitch = yaw[-len(paths):], pitch[-len(paths):]
    steps, tilts = np.diff(yaw), np.diff(pitch)
    motion = np.max(np.hypot(steps, tilts))
    fov = column("tan_half_fov")
    if (np.ptp(fov) > 1e-5 or motion > .01 or np.min(fov) <= 0
            or any(np.ptp(column(k)) > .0001 for k in ("eye_x", "eye_y", "eye_z"))):
        raise ValueError(f"{folder}: expected a fixed camera or slow rotation; not a flight")

    prev = Image.open(paths[0]).convert("L")
    x0, y0, x1, y1 = crop or (0, 0, prev.width, prev.height)
    border = int(np.ceil(motion * (prev.height / fov[0] + prev.width))) + 2
    area = np.s_[max(y0, border):min(y1, prev.height-border), max(x0, border):min(x1, prev.width-border)]
    if any(axis.start >= axis.stop for axis in area):
        raise ValueError(f"{folder}: empty crop after excluding the pan border")
    stats = []
    for i, (path, step, tilt) in enumerate(zip(paths[1:], steps, tilts)):
        cur = Image.open(path).convert("L")
        if cur.size != prev.size:
            raise ValueError(f"{folder}: output size changed during the burst")
        a = halfway(prev, fov[0], pitch[i], .5*step, .5*tilt)
        b = halfway(cur, fov[0], pitch[i+1], -.5*step, -.5*tilt)
        mid = .5*(a+b)
        grad = sum(abs(np.roll(mid, 1, axis) - np.roll(mid, -1, axis)) for axis in (0, 1))[area]
        err = abs(b[area] - a[area])
        edges = err[grad > 40]
        stats.append([mid[area].mean(), mid[area].std(), grad.mean(), err.mean(),
                      edges.mean() if edges.size else np.nan, 100*(err > 16).mean()])
        prev = cur
    data = np.asarray(stats)
    print(folder, len(paths), "frames; yaw step (degrees) min/max", np.degrees([steps.min(), steps.max()]).round(5))
    print("  pitch step (degrees) min/max", np.degrees([tilts.min(), tilts.max()]).round(5))
    if "exposure" in rows[0]:
        ev = column("exposure")
        print("  exposure min/max", np.round([ev.min(), ev.max()], 4))
    print("  Y, contrast, gradient, MAD, edge MAD, >16 (%)", data.mean(0).round(4))
    print("  Y range", np.ptp(data[:, 0]).round(4), "worst pair ending at",
          data[:, 3].argmax()+1, "MAD", data[:, 3].max().round(4))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("folders", type=Path, nargs="+")
    parser.add_argument("--crop", type=int, nargs=4)
    parser.add_argument("--track", type=float, nargs=4, metavar=("YAW", "PITCH", "PAN", "TILT"))
    args = parser.parse_args()
    for folder in args.folders:
        measure(folder, args.crop, args.track)
