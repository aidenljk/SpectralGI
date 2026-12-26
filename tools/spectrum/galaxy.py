"""Build the relative distribution of unresolved light in equatorial coordinates.

Requires OpenImageIO and numpy. No downloads during generation, builds or play.
See tools/spectrum/README.md for the input and its credits.
"""
import argparse
import hashlib
import struct
from pathlib import Path

import numpy as np
import OpenImageIO as oi

TARGET = Path(__file__).resolve().parents[2] / "src/main/resources/assets/spectralgi/galaxy.bin"
DIGEST = "69b841cd048c2ef35543eb1c5819b322530e78aa4b0cab97ec1de3ef56a4ddcd"
# La Palma 1.3 estimates 100 S10 of integrated starlight. Reserve 23.4
# for the separate bright catalogue. A common milky-way distribution
# sets the relative flux of the rest, with compressed bright peaks.
MEAN = 76.6


def luminance(rgb):
    # Images, 4x4 blocks and rings have different ranks. Colour is
    # always the final axis, never one of the spatial sample axes.
    return 0.2126 * rgb[..., 0] + 0.7152 * rgb[..., 1] + 0.0722 * rgb[..., 2]


def diffuse_sky(x):
    # A very bright star in the input occupies several cells. Sample an
    # annulus roughly one degree away in true angle. Estimate the local
    # background and spread, and reject isolated high outliers. The
    # optical catalogue and its magnitudes are not used in this fit.
    h, w = x.shape[:2]
    ring = []
    for j in range(12):
        angle = 2 * np.pi * j / 12
        y = np.arange(h) + round(3 * np.sin(angle))
        turn = (y < 0) | (y >= h)
        yy = np.where(y < 0, -y - 1, np.where(y >= h, 2 * h - 1 - y, y))
        length = np.maximum(0.02, np.sin(np.pi * (yy + 0.5) / h))
        step = np.rint(3 * np.cos(angle) / length).astype(int) + turn * (w // 2)
        xx = (np.arange(w)[None, :] + step[:, None]) % w
        ring.append(x[yy[:, None], xx])
    ring = np.stack(ring, axis=2)
    base = np.median(ring, axis=2)
    v = luminance(base)
    samples = luminance(ring)
    if samples.shape != (h, w, 12):
        raise ValueError("A sky ring requires twelve luminance samples")
    spread = np.median(np.abs(samples - v[:, :, None]), axis=2)
    excess = (luminance(x) - v) / np.maximum(0.55 * v + 3 * spread, 1e-8)
    t = np.clip(excess - 1, 0, 1)
    return x + (base - x) * (t * t * (3 - 2 * t))[:, :, None]


def reduce_sky(p):
    h, w = p.shape[:2]
    blocks = (p.reshape(h // 4, 4, w // 4, 4, 3)
              .transpose(0, 2, 1, 3, 4).reshape(h // 4, w // 4, 16, 3))
    order = np.argsort(luminance(blocks), axis=2, kind="stable")
    keep = np.take_along_axis(blocks, order[:, :, 1:13, None], axis=2)
    x = diffuse_sky(np.mean(keep, axis=2, dtype=np.float64))
    # Periodic across the prime meridian. Turn 180 degrees at either pole.
    x = 0.25 * (np.roll(x, 1, 1) + np.roll(x, -1, 1) + 2 * x)
    top = np.roll(x[:1], w // 8, 1)
    bottom = np.roll(x[-1:], w // 8, 1)
    y = np.concatenate([top, x, bottom], axis=0)
    x = 0.25 * (y[2:] + y[:-2] + 2 * x)
    x[0] = x[0].mean(axis=0)
    x[-1] = x[-1].mean(axis=0)
    return x


def sky_mean(c):
    h = c.shape[0]
    area = np.sin(np.pi * (np.arange(h) + 0.5) / h)
    return np.average(luminance(c).mean(axis=1), weights=area)


def encode(path):
    if hashlib.sha256(path.read_bytes()).hexdigest() != DIGEST:
        raise ValueError("Unexpected revision of the Deep Star Maps 2020 data")
    source = oi.ImageInput.open(str(path))
    if not source:
        raise ValueError(oi.geterror())
    try:
        spec = source.spec()
        if (spec.width, spec.height, tuple(spec.channelnames)) != (4096, 2048, ("R", "G", "B")):
            raise ValueError("Expected the 4k equatorial RGB grid")
        grid = reduce_sky(source.read_image())
    finally:
        source.close()
    grid *= MEAN / sky_mean(grid)
    # Use fourth roots for a compact representation of the long upper tail.
    q = np.rint(32 * np.sqrt(np.sqrt(grid)))
    if not (np.isfinite(q).all() and q.min() >= 0 and q.max() <= 255):
        raise ValueError("Diffuse sky outside the encodable range")
    mean = sky_mean((q / 32) ** 4)
    if abs(mean - MEAN) > 0.01:
        raise ValueError("Mean starlight changed")
    print(f"Mean unresolved light {mean:.5f} S10")
    return struct.pack("<4sIII", b"SGMW", 1, grid.shape[1], grid.shape[0]) + q.astype(np.uint8).tobytes()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path)
    action = parser.add_mutually_exclusive_group(required=True)
    action.add_argument("--write", action="store_true")
    action.add_argument("--check", action="store_true")
    args = parser.parse_args()
    data = encode(args.directory / "starmap_2020_4k.exr")
    if args.write:
        TARGET.write_bytes(data)
    elif TARGET.read_bytes() != data:
        raise ValueError(f"Different data in {TARGET}")
    print(f"{len(data)} bytes SHA-256 {hashlib.sha256(data).hexdigest()}")


if __name__ == "__main__":
    main()
