"""Evening Ginkgo. Build a branch tip for Java Edition 1.21.1.

python canopy.py --size 512 --out Evening-Ginkgo.zip
Place an oak leaf block on top of an upright log or use --pond with garden.py.
The pack is ordinary JSON and PNG, with optional LabPBR maps. No game assets.
"""

import argparse
import io
import math
import json
from pathlib import Path
from zipfile import ZIP_DEFLATED, ZipFile, ZipInfo

import numpy as np
from PIL import Image

from branches import write_models


def spray(size, late, *, anatomy=None):
    """Paint a twig from the stem outward, with a tangent normal for each vein."""
    y, x = (np.indices((size, size), dtype=np.float32) + 0.5) / size
    colour = np.zeros((size, size, 4), np.uint8)
    gloss, normal = colour.copy(), colour.copy()
    gloss[:] = [70, 10, 128, 255]
    normal[:] = [128, 128, 255, 128]

    def twig(ax, ay, bx, by, width):
        vx, vy = bx - ax, by - ay
        t = np.clip(((x - ax) * vx + (y - ay) * vy) / (vx * vx + vy * vy), 0, 1)
        # A little sag keeps the side shoots from looking like a grid.
        bend = 4 * t * (1 - t)
        # Bend strictly perpendicular to the chord. A tangential
        # displacement at fixed t creates empty slices on sloped shoots.
        flex = math.copysign(.073, vx) * bend
        d = np.hypot(x - ax - t * vx + vy * flex, y - ay - t * vy - vx * flex)
        taper = np.maximum(1.05 / size, width * (1.10 - 0.33 * t))
        colour[d < taper] = [119, 64, 21, 255]
        colour[d < 0.62 * taper] = [177, 112, 46, 255]

    branch = [(0.50, 1.01), (0.46, 0.81), (0.53, 0.56), (0.46, 0.33), (0.51, 0.18)]
    for i, (a, b) in enumerate(zip(branch, branch[1:])):
        twig(*a, *b, 0.021 - i * 0.003)

    # Joint, base position, angle from vertical, radius, half angle,
    # autumn colour in each row. Keep the drawing in UV units.
    fans = [
        (1, 0.247, 0.794, -112, 0.200, 49, 0.47),
        (1, 0.72, 0.815, 98, 0.220, 40, 0.87),
        (1, 0.47, 0.76, 8, 0.224, 51, 0.61),
        (2, 0.261, 0.60, -77, 0.249, 47, 0.79),
        (2, 0.72, 0.64, 70, 0.257, 49, 0.38),
        (3, 0.24, 0.319, -41, 0.221, 53, 0.87),
        (3, 0.68, 0.32, 48, 0.286, 46, 0.49),
        (2, 0.50, 0.48, -8, 0.207, 47, 0.97),
        (3, 0.465, 0.255, -6, 0.218, 50, 0.68),
    ]
    for i, (joint, cx, cy, angle, radius, opening, tint) in enumerate(fans):
        twig(*branch[joint], cx, cy, 0.011)
    if anatomy is not None:
        # Optional inspection channels before the blades cover their petioles.
        # The pack itself always receives the same three finished planes.
        structure = np.zeros((size, size, 3), np.uint8)
        structure[:, :, 0] = colour[:, :, 3]
        structure[:, :, 1] = np.where(colour[:, :, 0] == 177, 255, 0)
        structure[:, :, 2] = 255
    for i, (_, cx, cy, angle, radius, opening, tint) in enumerate(fans):
        inside = (abs(x - cx) < 1.06 * radius) & (abs(y - cy) < 1.06 * radius)
        dx, dy = (x[inside] - cx) / radius, (y[inside] - cy) / radius
        r = np.hypot(dx, dy)
        theta = np.arctan2(dx, -dy)
        a = theta - np.deg2rad(angle + (6 if late else 0))
        u = np.arctan2(np.sin(a), np.cos(a)) / np.deg2rad(opening)
        u += 0.073 * np.sin(i + r * 4)
        # Two lobes, a central notch, and a gently scalloped rim.
        edge = (
            0.986
            - 0.133 * u * u
            - 0.36 * np.exp(-abs(u) * 16)
            + 0.027 * np.sin(18 * u + i)
            + 0.014 * np.cos(41 * u - i)
            - 0.073 * np.exp(-abs(u - 0.49) * 26)
        )
        mask = (r < edge) & (abs(u) < 1 - 0.21 * (1 - r) ** 2)
        yy, xx = np.nonzero(inside)
        at = yy[mask], xx[mask]
        r, u, theta = r[mask], u[mask], theta[mask]
        if anatomy is not None:
            # Keep the stemward-most overlap as the inspection radius grows.
            structure[at[0], at[1], 2] = np.minimum(structure[at[0], at[1], 2], np.clip(r*240, 1, 254))
        vein = 51 * u + 0.9 * np.sin(6 * u + r)
        fold = np.sin(vein) + 0.44 * np.sin(vein * 2)
        rim = np.exp(-35 * (edge[mask] - r))
        grain = 0.025 * np.sin(982 * r + 94 * u + i) * np.cos(156 * u - 12 * r)
        fibre = np.cos(vein * 1.96 + 0.7 * r) + 0.8 * np.cos(vein * 3.98 - 2 * r)
        value = 0.56 * tint + 0.44 * r - late * 0.235 + 0.041 * fold + grain + 0.12 * rim + 0.023 * fibre
        colour[at] = np.clip(
            np.stack(
                [166 + 129 * value, 53 + 177 * value, 13 + 42 * value + 21 * rim, r * 0 + 255], -1
            ),
            0,
            255,
        )
        gloss[at] = np.stack([76 + 28 * fold, r * 0 + 10, 149 + 38 * r, r * 0 + 255], -1)
        # Slope in the radial and tangential directions. Analytic normals
        # avoid a dark border where a silhouette meets transparent pixels.
        curve = 0.27 * (r - 0.5) + 0.10 * rim
        ridge = 0.23 * u + 0.109 * fold + 0.030 * fibre
        nx = np.sin(theta) * curve + np.cos(theta) * ridge
        ny = -np.cos(theta) * curve + np.sin(theta) * ridge
        normal[at] = np.stack(
            [128 + 127 * nx, 128 + 127 * ny, r * 0 + 255, 102 + 26 * r + 7 * fold], -1
        )
    if late:
        colour, gloss = colour[:, ::-1], gloss[:, ::-1]
        normal = normal[:, ::-1].copy()
        normal[..., 0] = np.clip(256 - normal[..., 0].astype(np.int16), 0, 255)
    if anatomy is not None:
        # A sampled fan tip can arrive one step before all four adjoining
        # texels. Delay it until its earliest neighbour appears. Only the
        # inspector reads the reveal channel. The pack has no such channel.
        r = structure[:, :, 2]
        stem = structure[:, :, 0] != 0
        d = np.pad(np.where(stem, 0, r), 1, constant_values=255)
        first = np.minimum.reduce((d[:-2, 1:-1], d[2:, 1:-1], d[1:-1, :-2], d[1:-1, 2:]))
        np.maximum(r, first, out=r, where=~stem)
        anatomy.update(mask=structure[:, ::-1] if late else structure, blades=len(fans))
    return colour, gloss, normal


def bark():
    """Periodic furrows with small islands of paler, broken bark."""
    rng = np.random.default_rng(742)
    y, x = (np.indices((128, 128), dtype=np.float32) + .5) / 128

    def grain(nx, ny, u=x, v=y):
        a = rng.uniform(-1, 1, (ny, nx))
        def axis(t, n):
            i = np.floor(t*n).astype(int)
            f = t*n-i
            return i % n, (i+1) % n, f*f*(3-2*f)
        i, j, tx = axis(u, nx)
        p, q, ty = axis(v, ny)
        return ((1-ty) * ((1-tx)*a[p,i] + tx*a[p,j]) +
                ty * ((1-tx)*a[q,i] + tx*a[q,j]))

    flow = x + .021*grain(4, 4) + .011*grain(13, 7) + .004*grain(31, 18)
    crest = grain(17, 3, flow)
    fibres = grain(46, 11, flow)
    scale = grain(30, 5, flow) + .4*grain(74, 23, flow)
    split = np.clip((.22 - np.abs(crest + .18*fibres))*5, 0, 1)
    flake = np.clip(5*(scale - .16), 0, 1)
    fine = rng.normal(0, .063, x.shape)
    height = .38 + .14*crest + .105*scale - .38*split + .13*flake + fine
    dye = .74 + .77*height + .12*fibres
    dust = 12*np.maximum(0, grain(7, 6) + .5*flake)
    bark = np.stack((97*dye + dust, 73*dye + dust, 54*dye + .82*dust, 255+0*x), -1)

    def slope(a):
        return 128 + 61*(np.roll(height, 1, a)-np.roll(height, -1, a))

    normal = np.stack((slope(1), slope(0), 255+0*x, 128+96*height), -1)
    gloss = np.stack((59-20*height, 8+0*x, 0*x, 255+0*x), -1)
    return tuple(np.clip(a, 0, 255).astype(np.uint8) for a in (bark, gloss, normal))

def drifting(petal, x, z, angle, height=.2):
    # One fan from the tip of the same twig. Reuse both LabPBR maps.
    # Offset from the collision surface by the thickness of a lily pad.
    u, v = (4.69, 9.59) if petal == "#a" else (6.41, 11.31)
    return {
        "from": [x - 2.65, height, z - 2.1],
        "to": [x + 2.65, height, z + 2.1],
        "rotation": {"origin": [x, height, z], "axis": "y", "angle": angle},
        "faces": {
            "up": {"texture": petal, "uv": [u, 0.26, v, 4.13]},
            "down": {"texture": petal, "uv": [u, 4.13, v, 0.26]},
        },
    }


def ground_fans(add):
    # Reserve just the densest petal state in the garden. Keep the
    # ordinary flowers at all three earlier stages.
    directions = ("north", "east", "south", "west")
    parts = []
    for i, facing in enumerate(directions):
        for n in range(1, 4):
            parts.append({
                "apply": {"model": f"minecraft:block/pink_petals_{n}", "y": 90*i},
                "when": {"facing": facing, "flower_amount": "|".join(map(str, range(n, 4)))}
            })
        parts.append({"apply": {"model": "ginkgo:block/fallen", "y": 90*i},
                      "when": {"facing": facing, "flower_amount": "4"}})
    add("assets/minecraft/blockstates/pink_petals.json", {"multipart": parts})
    add("assets/ginkgo/models/block/fallen.json", {
        "ambientocclusion": False,
        "textures": {"particle": "#a", "a": "ginkgo:block/gold", "b": "ginkgo:block/amber"},
        "elements": [drifting(petal, x, z, angle, .028+i*.008)
                     for i, (petal,x,z,angle) in enumerate([
                         ("#b", 3, 4, -22.5), ("#a", 8, 8, 45),
                         ("#a", 4, 12, -45), ("#b", 13, 13, 22.5),
                         ("#a", 11, 4, -45)])],
    })


def build(path, size, pond=False):
    with ZipFile(path, "x") as pack:

        def add(key, data):
            entry = ZipInfo(key)
            entry.compress_type = ZIP_DEFLATED
            pack.writestr(entry, data if isinstance(data, bytes) else json.dumps(data, indent=2))

        add("pack.mcmeta", {"pack": {"pack_format": 34, "description": f"Evening Ginkgo / {'Garden' if pond else 'Twig'} / {size} px"}})
        root = "assets/ginkgo/"
        for name in ("gold", "amber"):
            for suffix, texture in zip(("", "_s", "_n"), spray(size, name == "amber")):
                buffer = io.BytesIO()
                Image.fromarray(texture).save(buffer, "PNG", compress_level=3)
                add(f"{root}textures/block/{name}{suffix}.png", buffer.getvalue())
        for suffix, texture in zip(("", "_s", "_n"), bark()):
            buffer = io.BytesIO()
            Image.fromarray(texture).save(buffer, "PNG", compress_level=3)
            add(f"{root}textures/block/rind{suffix}.png", buffer.getvalue())
        write_models(add, pond)
        if pond:
            ground_fans(add)
            add(
                "assets/minecraft/models/block/lily_pad.json",
                {
                    "ambientocclusion": False,
                    "textures": {"particle": "#a", "a": "ginkgo:block/gold", "b": "ginkgo:block/amber"},
                    "elements": [drifting("#a", 4, 6, 22.5), drifting("#b", 12, 11, -45)],
                },
            )

if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--size", type=int, choices=(128, 256, 512, 1024), default=512)
    parser.add_argument("--out", type=Path)
    parser.add_argument("--pond", action="store_true", help="Include connected limbs, persistent leaf sockets and floating fans for the garden")
    args = parser.parse_args()
    path = args.out or Path(f"Evening-Ginkgo-{args.size}.zip")
    build(path, args.size, args.pond)
    print(path.resolve())
