"""Measure a full moon in the final, displayed 1080p captures of shots-moon-scale.txt.

Use the stock day-zero full moon, camera path tilt 0 degrees and 70 degrees
vertical FOV. This measures connected contrast contours in display values.
It includes the effects of reconstruction, filtering, glare and the look.
The geometric footprint is a separate function of diameter and projection.
"""
import argparse
import csv
import math
from pathlib import Path

import numpy as np
from PIL import Image


def component(mask, x, y):
    """Four-connected component containing the bright central seed."""
    mask = mask.copy()
    stack = [(x, y)]
    lo_x = hi_x = x
    lo_y = hi_y = y
    area = 0
    while stack:
        x, y = stack.pop()
        if not mask[y, x]:
            continue
        if x in (0, mask.shape[1]-1) or y in (0, mask.shape[0]-1):
            raise ValueError("Contour clipped. Check framing, weather and exposure.")
        mask[y, x] = False
        lo_x, hi_x = min(x, lo_x), max(x, hi_x)
        lo_y, hi_y = min(y, lo_y), max(y, hi_y)
        area += 1
        stack.extend(((x+1, y), (x-1, y), (x, y+1), (x, y-1)))
    return hi_x-lo_x+1, hi_y-lo_y+1, area


def measure(path, tilt):
    focal = 540 / math.tan(math.radians(35))
    x = 960
    y = round(540 - focal*math.tan(math.radians(tilt)))
    with Image.open(path) as img:
        if img.size != (1920, 1080):
            raise ValueError(f"Expected a 1920 by 1080 screenshot: {path}")
        crop = img.crop((x-160, y-160, x+160, y+160)).convert("RGB")
        luma = np.asarray(crop, dtype=np.float64) @ np.array([.2126, .7152, .0722])
    yy, xx = np.mgrid[:320, :320]
    radius = np.hypot(xx-159.5, yy-159.5)
    bg = np.median(luma[(radius > 130) & (radius < 155)])
    peak = np.max(luma[radius <= 5])
    if peak < bg+12:
        raise ValueError(f"Centre too dark. Check moon phase and camera: {path}")
    cy, cx = np.unravel_index(np.where(radius <= 2, luma, -1).argmax(), luma.shape)
    row = dict(run=path.parent.name, image=path.name, offset_degrees=tilt,
               background=round(float(bg), 4), peak=round(float(peak), 4))
    for percent in (10, 25, 50, 75):
        size = component(luma >= bg + (peak-bg)*percent*.01, cx, cy)
        if percent == 50 and not size[2]:
            raise ValueError(f"No connected central disc: {path}")
        for name, value in zip(("width", "height", "pixels"), size):
            row[f"{name}{percent}"] = int(value)
    return row


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("runs", nargs="+", type=Path)
    parser.add_argument("--csv", type=Path)
    opt = parser.parse_args()
    rows = []
    for run in opt.runs:
        for shot, tilt in (("zenith", 0), ("edge", 22)):
            for variant in ("off", "rt"):
                row = measure(run / f"{shot}-{variant}.png", tilt)
                rows.append(row)
                print(run.name, row["image"], f"{row['width50']} x {row['height50']},",
                      row["pixels50"], "pixels at half contrast")
    if opt.csv:
        with opt.csv.open("x", newline="", encoding="utf-8") as file:
            writer = csv.DictWriter(file, fieldnames=list(rows[0]))
            writer.writeheader()
            writer.writerows(rows)


if __name__ == "__main__":
    main()
