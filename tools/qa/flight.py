"""Compare the same stretch of create_flight.py runs, not the same number of frames.

python flight.py <capture directory> [...] [--ticks START END]
Requires NumPy. START is inclusive, END exclusive. The first ten ticks clear the initial turn.
"""
import argparse
from pathlib import Path

import numpy as np


def segment(folder, start, end):
    summary = dict(s.split('=', 1) for s in (folder / 'summary.txt').read_text().split() if '=' in s)
    rows = np.genfromtxt(folder / 'frames.csv', delimiter=',', names=True, ndmin=1)
    if ('flight_distance_blocks' not in summary or 'quads' in rows.dtype.names
            or len(rows) != int(summary['frames']) or not np.all(np.diff(rows['render_frame']) == 1)):
        raise ValueError(f'{folder}: need a continuous flight without a screenshot burst')

    # The spectator is teleported 0.8 blocks along -Z on each server tick.
    # Repeated positions are real rendered frames; a slow frame can miss a tick.
    origin = rows['eye_z'][0]
    travel = (origin - rows['eye_z']) / .8
    ticks = np.rint(travel)
    if (not np.all(np.abs(ticks - travel) < .001) or np.any(np.diff(ticks) < 0)
            or start not in ticks or end not in ticks):
        raise ValueError(f'{folder}: invalid route or missing interval boundary')
    inside = (ticks >= start) & (ticks < end)
    view = np.column_stack([rows[key][inside] for key in (
        'eye_x', 'eye_y', 'forward_x', 'forward_y', 'forward_z', 'tan_half_fov')])
    if not np.allclose(view, view[0], rtol=0, atol=.0001):
        raise ValueError(f'{folder}: camera moved off the route')
    sample = rows[inside]
    for key in ('wall_ms', 'optix_ms', 'internal_width', 'internal_height'):
        if not np.all(np.isfinite(sample[key]) & (sample[key] > 0)):
            raise ValueError(f'{folder}: invalid {key}')
    missed = end - start - len(np.unique(ticks[inside]))
    return (summary['display'], summary['transfer']), np.append(view[0], origin), sample, missed


def compare(folders, start, end):
    if not 0 < start < end:
        raise ValueError('Expected 0 < START < END')
    runs = [segment(p, start, end) for p in folders]
    mode, camera = runs[0][:2]
    if any(m != mode or not np.allclose(c, camera, rtol=0, atol=.0001) for m, c, _, _ in runs):
        raise ValueError('Different displays, transfer modes or camera tracks')
    print(*mode, f'ticks [{start}, {end}), {.8*(end-start):g} blocks')
    for folder, (_, _, rows, missed) in zip(folders, runs):
        ms = rows['wall_ms']
        widths, counts = np.unique(rows['internal_width'].astype(int), return_counts=True)
        sizes = ', '.join(f'{w}px: {n}' for w, n in zip(widths, counts))
        print(f'{folder}: {len(ms)} frames, {ms.sum()/1000:.3f} s, {1000/ms.mean():.2f} FPS, '
              f'{missed} missed ticks; {sizes}')
        for key in ('wall_ms', 'optix_ms'):
            p50, p95 = np.percentile(rows[key], [50, 95], method='inverted_cdf')
            print(f'  {key} p50/p95: {p50:.2f} / {p95:.2f}')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('folders', nargs='+', type=Path)
    parser.add_argument('--ticks', type=int, nargs=2, default=(10, 210), metavar=('START', 'END'))
    args = parser.parse_args()
    compare(args.folders, *args.ticks)
