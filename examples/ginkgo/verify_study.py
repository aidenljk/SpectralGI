"""Check a pair of Evening Ginkgo macro captures through the production snapshot loader."""
import argparse
import json
import tempfile
from pathlib import Path

import numpy as np
from verify_capture import capture


# Each of four main shoots and nine petioles uses two tapered, closed hexagonal prisms.
JOINTS = [1, 1, 1, 2, 2, 3, 3, 2, 3]
SEGMENTS, PETIOLE = 2, 20
PRISM = 10
BANDS, SECTORS = 4, 12
FAN = BANDS * SECTORS
STEM = 4 * SEGMENTS * PRISM
GROUP = STEM + len(JOINTS) * (PETIOLE + FAN)


def require(ok, message):
    if not ok:
        raise ValueError(message)


def length(v):
    return np.linalg.norm(v, axis=-1)


def stick_joints(sticks):
    """Recover the two embedded joints from a prism. Check actual cap and side edges."""
    sides = sticks[:, :, :6, :, :3]
    bottom, top = sides[..., 0, :], sides[..., 3, :]
    for ring, v in [(bottom, 1), (top, 2)]:
        require(np.array_equal(np.roll(ring, -1, axis=2), sides[..., v, :]), "Open side")
    for k in range(2):
        ids = (np.arange(4) + 3*k) % 6
        require(np.array_equal(sticks[:, :, 6+k, :, :3], bottom[:, :, ids[::-1]]), "Open base")
        require(np.array_equal(sticks[:, :, 8+k, :, :3], top[:, :, ids]), "Open tip")
    a, b = bottom.mean(2), top.mean(2)
    direction = b-a
    r = length(bottom-a[:, :, None]).mean(2)
    s = length(top-b[:, :, None]).mean(2)
    require((length(direction) > (r+s)*.65).all() and min(s.min(), r.min()) > 0, "Collapsed stick")
    axis = direction / length(direction)[..., None]
    # The centre of a fork is 0.65 radii inside both tubes. Each hexagon
    # encloses a disc of radius sqrt(3)/2 in units of the local radius.
    return a+axis*(.65*r)[..., None], b-axis*(.65*s)[..., None], s


def verify(jar, source, detailed):
    with tempfile.TemporaryDirectory() as tmp:
        a = Path(tmp)/"source.bin"
        b = Path(tmp)/"detailed.bin"
        was, now = [], []
        original, dims, before = capture(jar, source, a, whole=True, tints=was)
        final, grid, after = capture(jar, detailed, b, whole=True, tints=now)
        was, now = np.concatenate(was), np.concatenate(now)
        require(dims == grid and b.stat().st_size > a.stat().st_size, "Changed texture coordinates")
        require(a.read_bytes() == b.read_bytes()[:a.stat().st_size], "Changed original colours")
        texels = np.fromfile(b, "<u4").reshape(-1, dims[0])
        top = a.stat().st_size // (4*dims[0])
        columns = min(4, dims[0] // 256)
        for t in range(4):
            x, y = (t % columns)*256, top + (t // columns)*192
            alpha = (texels[y:y+192, x:x+256] >> 24).astype(int)
            # Polar UVs. Any surviving texel must be able to follow
            # its own radial column continuously back to the petiole.
            require((alpha[-1] == 255).all() and (alpha[0] == 0).all(), "Open hinge or clipped tip")
            require((np.diff(alpha, axis=0) >= 0).all(), "Detached patch of leaf mask")

    smooth = (after & 0x00fffffb) == 0x006e6000
    change = np.diff(np.r_[False, smooth, False].astype(int))
    starts = np.flatnonzero(change == 1)
    lengths = np.flatnonzero(change == -1) - starts
    ids = starts[lengths == STEM + PETIOLE]
    count = len(ids)
    require(0 < count <= 96 and len(final)-len(original) == count*(GROUP-1), "Missing sprigs")
    old = ids - (GROUP-1)*np.arange(count)
    require(((before[old] & 0x7ff) == 0x704).all(), "Unexpected source material")
    regions = ids[:, None] + np.arange(GROUP)[None, :]
    keep = np.ones(len(final), bool)
    keep[regions] = False
    keep_original = np.ones(len(original), bool)
    keep_original[old] = False
    require(np.array_equal(original[keep_original], final[keep]), "Unrelated vertex changed")
    require(np.array_equal(before[keep_original], after[keep]), "Unrelated material changed")
    require(np.array_equal(was[keep_original], now[keep]), "Unrelated tint or normal changed")

    groups = final[regions]
    require(np.isfinite(groups).all(), "Non-finite corner")
    v = groups[..., :3]
    area = .5*length(np.cross(v[:, :, [1, 2]]-v[:, :, :1], v[:, :, [2, 3]]-v[:, :, :1]))
    require(area.min() > 1e-11, "Collapsed triangle")

    # Inspect per-corner shading normals, including the caps of the petioles.
    pruned = smooth & ~keep
    packed = now[pruned]
    require((packed >> 30 == 3).all(), "Invalid normal tag")
    n = np.stack([((packed >> shift) & 1023).astype(float)-511 for shift in (0, 10, 20)], axis=-1)
    require((abs(length(n)-511) < .87).all(), "Non-unit packed normal")
    n = n / length(n)[..., None]
    positions = final[pruned, :, :3]
    minimum_dot = 1.
    for edge in (1, 2):
        g = np.cross(positions[:, edge]-positions[:, 0], positions[:, edge+1]-positions[:, 0])
        g = g / length(g)[:, None]
        dot = (n[:, [0, edge, edge+1]] * g[:, None]).sum(-1)
        minimum_dot = min(minimum_dot, float(dot.min()))
    require(minimum_dot > .75, "Reversed or misaligned stick normal")
    tip = groups[:, STEM:].reshape(count, len(JOINTS), PETIOLE+FAN, 4, 5)
    material = after[regions][:, STEM:].reshape(count, len(JOINTS), PETIOLE+FAN)
    require((material[:, :, PETIOLE:] == before[old, None, None]).all(), "Lost foliage optics")
    sticks = np.concatenate([groups[:, :STEM], tip[:, :, :PETIOLE].reshape(count, -1, 4, 5)], axis=1)
    a, b, radius = stick_joints(sticks.reshape(count, -1, PRISM, 4, 5))
    cards = original[old]
    low = cards[..., 4] > cards[..., 4].mean(axis=1, keepdims=True)
    require((low.sum(1) == 2).all(), "Unrecognized leaf orientation")
    pins = cards[..., :3][low].reshape(count, 2, 3).mean(1)
    errors = [
        length(a[:, 0]-pins),
        length(a[:, 1::2]-b[:, ::2]),
        length(a[:, 2:8:2]-b[:, 1:7:2]),
        length(a[:, 8::2]-b[:, np.asarray(JOINTS)*2-1]),
    ]
    error = max(float(e.max()) for e in errors)
    require(error < .00001, "Stem or petiole missed its joint")

    bands = tip[:, :, PETIOLE:].reshape(count, len(JOINTS), BANDS, SECTORS, 4, 5)
    require(np.array_equal(bands[:, :, :, 1:, [0, 3]], bands[:, :, :, :-1, [1, 2]]), "Open pleat")
    require(np.array_equal(bands[:, :, 1:, :, [0, 1]], bands[:, :, :-1, :, [3, 2]]), "Open ring")
    # The blade's inner edge must be opaque and entirely inside its own petiole.
    rim = bands[:, :, 0, :, :2].reshape(count, len(JOINTS), -1, 5)
    px = np.floor(rim[..., 3:5]*dims).astype(int)
    require(((texels[px[..., 1], px[..., 0]] >> 24) == 255).all(), "Transparent hinge")
    r = radius[:, 9::2]
    clearance = .65*r-length(rim[..., :3]-b[:, 9::2, None]).max(-1)
    require(clearance.min() > 0, "A fan is outside its petiole")
    return dict(cards=count, fans=count*len(JOINTS), closedSegments=count*sticks.shape[1]//PRISM,
                addedQuads=len(final)-len(original), addedTriangles=2*(len(final)-len(original)),
                maximumJointError=error, minimumBladeClearance=float(clearance.min()),
                minimumTriangleArea=float(area.min()), minimumStickNormalDot=minimum_dot,
                unchangedFaces=int(keep.sum()))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("jar", type=Path)
    parser.add_argument("source", type=Path)
    parser.add_argument("detailed", type=Path)
    args = parser.parse_args()
    print(json.dumps(verify(args.jar, args.source, args.detailed), indent=2))
